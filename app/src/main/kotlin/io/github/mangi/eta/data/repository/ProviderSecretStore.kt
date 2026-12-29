package io.github.mangi.eta.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 主 Provider 凭据（API Key 与自定义请求头）只以 Android Keystore 密文保存在 App 私有偏好中。
 *
 * 与 [McpSecretStore] 同一套 AES-GCM 机制、独立别名与偏好文件：Room 的
 * `model_providers.api_key` / `custom_headers_json`（含模型级）列只保留作旧明文迁移暂存，
 * 迁移成功后立即清空，正常读写一律走这里。请求头以原始 JSON 字符串存放，
 * 编解码仍归 `ProviderJson`，本类不理解其结构。
 */
internal class ProviderSecretStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    @Synchronized
    fun apiKey(providerId: String): String? =
        read(apiKeyKey(providerId))?.takeIf(String::isNotBlank)

    /** 写失败抛异常：调用方据此保留 Room 旧列明文，下次读取再重试迁移，绝不丢 key。 */
    @Synchronized
    fun setApiKey(providerId: String, apiKey: String) {
        val normalized = apiKey.trim()
        if (normalized.isBlank()) {
            remove(apiKeyKey(providerId))
            return
        }
        write(apiKeyKey(providerId), normalized)
    }

    @Synchronized
    fun providerHeadersJson(providerId: String): String? =
        read(providerHeadersKey(providerId))?.takeIf { it.isNotBlank() && it != EMPTY_JSON_ARRAY }

    @Synchronized
    fun setProviderHeadersJson(providerId: String, headersJson: String) {
        if (headersJson.isBlank() || headersJson == EMPTY_JSON_ARRAY) {
            remove(providerHeadersKey(providerId))
            return
        }
        write(providerHeadersKey(providerId), headersJson)
    }

    @Synchronized
    fun modelHeadersJson(modelId: String): String? =
        read(modelHeadersKey(modelId))?.takeIf { it.isNotBlank() && it != EMPTY_JSON_ARRAY }

    @Synchronized
    fun setModelHeadersJson(modelId: String, headersJson: String) {
        if (headersJson.isBlank() || headersJson == EMPTY_JSON_ARRAY) {
            remove(modelHeadersKey(modelId))
            return
        }
        write(modelHeadersKey(modelId), headersJson)
    }

    /** 删除 Provider 时连同其模型级请求头一起清。 */
    @Synchronized
    fun clearProvider(providerId: String, modelIds: Collection<String> = emptyList()) {
        val editor = preferences.edit()
        editor.remove(apiKeyKey(providerId))
        editor.remove(providerHeadersKey(providerId))
        modelIds.forEach { editor.remove(modelHeadersKey(it)) }
        check(editor.commit()) { "Provider 凭据删除失败" }
    }

    @Synchronized
    fun clearModelHeaders(modelIds: Collection<String>) {
        if (modelIds.isEmpty()) return
        val editor = preferences.edit()
        modelIds.forEach { editor.remove(modelHeadersKey(it)) }
        check(editor.commit()) { "模型请求头凭据删除失败" }
    }

    /**
     * 备份用：偏好里所有凭据键值的只读快照（密文原样，不解密），与 MCP 凭据同口径。
     *
     * 明文 key 不落备份文件；密文由 Android Keystore 加密，同设备还原可解密，
     * 换设备/重装后密钥丢失会按「未配置」处理，不会把坏密文当明文用。
     */
    @Synchronized
    fun snapshotEncrypted(): Map<String, String> =
        preferences.all.mapNotNull { (key, value) ->
            val text = value as? String ?: return@mapNotNull null
            if (key.startsWith(PREFIX_API_KEY) ||
                key.startsWith(PREFIX_PROVIDER_HEADERS) ||
                key.startsWith(PREFIX_MODEL_HEADERS)
            ) {
                key to text
            } else {
                null
            }
        }.toMap()

    /**
     * 旧明文列已清、但旧页可能还留在 freelist/WAL 里：标记待 VACUUM，
     * 进程在 VACUUM 前被杀时下次启动仍能补做，而不是误以为已清理干净。
     */
    @Synchronized
    fun markLegacyMigrationPendingVacuum() {
        preferences.edit().putBoolean(KEY_PENDING_VACUUM, true).commit()
    }

    @Synchronized
    fun legacyMigrationPendingVacuum(): Boolean =
        preferences.getBoolean(KEY_PENDING_VACUUM, false)

    @Synchronized
    fun clearLegacyMigrationPendingVacuum() {
        if (preferences.contains(KEY_PENDING_VACUUM)) {
            preferences.edit().remove(KEY_PENDING_VACUUM).commit()
        }
    }

    /**
     * 还原时写回备份里的凭据键值，并清掉被替换掉的旧 Provider / 模型 id 对应的凭据。
     *
     * 只接受本类三类前缀的键，避免备份文件塞进任意偏好项。
     */
    @Synchronized
    fun restoreEncrypted(
        entries: Map<String, String>,
        replacedProviderIds: Collection<String>,
        replacedModelIds: Collection<String>,
    ) {
        val editor = preferences.edit()
        replacedProviderIds.forEach { id ->
            editor.remove(apiKeyKey(id))
            editor.remove(providerHeadersKey(id))
        }
        replacedModelIds.forEach { editor.remove(modelHeadersKey(it)) }
        entries.forEach { (key, value) ->
            if (key.startsWith(PREFIX_API_KEY) ||
                key.startsWith(PREFIX_PROVIDER_HEADERS) ||
                key.startsWith(PREFIX_MODEL_HEADERS)
            ) {
                editor.putString(key, value)
            }
        }
        check(editor.commit()) { "Provider 凭据还原失败" }
    }

    private fun read(key: String): String? {
        val encoded = preferences.getString(key, null) ?: return null
        return runCatching {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            require(payload.size > GCM_IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(GCM_TAG_BITS, payload, 0, GCM_IV_BYTES),
            )
            cipher.doFinal(payload, GCM_IV_BYTES, payload.size - GCM_IV_BYTES)
                .toString(Charsets.UTF_8)
        }.getOrNull()
    }

    private fun write(key: String, plain: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val payload = cipher.iv + encrypted
        check(
            preferences.edit()
                .putString(key, Base64.encodeToString(payload, Base64.NO_WRAP))
                .commit()
        ) { "Provider 凭据保存失败" }
    }

    private fun remove(key: String) {
        if (!preferences.contains(key)) return
        check(preferences.edit().remove(key).commit()) { "Provider 凭据删除失败" }
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
            generateKey()
        }
    }

    private fun apiKeyKey(providerId: String): String = "$PREFIX_API_KEY$providerId"

    private fun providerHeadersKey(providerId: String): String = "$PREFIX_PROVIDER_HEADERS$providerId"

    private fun modelHeadersKey(modelId: String): String = "$PREFIX_MODEL_HEADERS$modelId"

    internal companion object {
        const val PREFIX_API_KEY = "api_key_"
        const val PREFIX_PROVIDER_HEADERS = "provider_headers_"
        const val PREFIX_MODEL_HEADERS = "model_headers_"
        const val PREFERENCES_NAME = "eta_provider_secrets"
        private const val EMPTY_JSON_ARRAY = "[]"
        private const val KEY_PENDING_VACUUM = "legacy_migration_pending_vacuum"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "eta_provider_api_credentials_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
    }
}
