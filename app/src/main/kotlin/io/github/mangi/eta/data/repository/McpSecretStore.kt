package io.github.mangi.eta.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.mangi.eta.data.model.McpOAuthCredential
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject

/**
 * MCP 凭据（Bearer Token 与自定义请求头）只以 Android Keystore 密文保存在 App 私有偏好中。
 *
 * 两类凭据分键存放：Bearer Token 参与 [io.github.mangi.eta.data.model.McpServerSetting.authorizationType]
 * 的状态机，自定义请求头只是 HTTP 附加上下文，两者的清空时机不同（改 Token 不该顺手把
 * 用户配的 Basic 头抹掉），合存会耦合出难以排查的「改了个 Token 授权就失灵」。
 */
internal class McpSecretStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )
    private val oauthJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Synchronized
    fun bearerToken(serverId: String): String? =
        read(tokenKey(serverId))?.takeIf(String::isNotBlank)

    @Synchronized
    fun setBearerToken(serverId: String, token: String) {
        val normalized = token.trim()
        if (normalized.isBlank()) {
            remove(tokenKey(serverId))
            return
        }
        write(tokenKey(serverId), normalized)
    }

    /** 自定义请求头；损坏或不可解密一律按「没有配置」处理，不让坏数据卡死整个连接流程。 */
    @Synchronized
    fun headers(serverId: String): Map<String, String> {
        val raw = read(headersKey(serverId)) ?: return emptyMap()
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        return buildMap {
            json.keys().forEach { name ->
                val value = json.opt(name) as? String ?: return@forEach
                if (value.isNotBlank()) put(name, value)
            }
        }
    }

    @Synchronized
    fun setHeaders(serverId: String, headers: Map<String, String>) {
        val normalized = headers.filterValues(String::isNotBlank)
        if (normalized.isEmpty()) {
            remove(headersKey(serverId))
            return
        }
        val json = JSONObject()
        normalized.forEach { (name, value) -> json.put(name, value) }
        write(headersKey(serverId), json.toString())
    }

    /** OAuth 2.1 凭据快照：整包 JSON 加密后单键存放，字段增删不需要动偏好结构。 */
    @Synchronized
    fun oauthCredential(serverId: String): McpOAuthCredential? =
        read(oauthKey(serverId))?.let { plaintext ->
            runCatching { oauthJson.decodeFromString<McpOAuthCredential>(plaintext) }.getOrNull()
        }

    @Synchronized
    fun setOAuthCredential(serverId: String, credential: McpOAuthCredential) {
        write(oauthKey(serverId), oauthJson.encodeToString(credential))
    }

    @Synchronized
    fun clearOAuthCredential(serverId: String) {
        remove(oauthKey(serverId))
    }

    /** 只清 Bearer Token：切到「无认证」或改 Token 时用。 */
    @Synchronized
    fun clear(serverId: String) {
        remove(tokenKey(serverId))
    }

    /** 删除服务器时两类凭据一起清。 */
    @Synchronized
    fun clearAll(serverId: String) {
        remove(tokenKey(serverId))
        remove(headersKey(serverId))
        remove(oauthKey(serverId))
    }

    /**
     * 备份用：偏好里所有凭据键值的只读快照（密文原样，不解密）。
     *
     * 明文 token 不落备份文件；密文由 Android Keystore 的 `eta_mcp_credentials_v1` 加密，
     * 同设备还原可解密，换设备/重装后密钥丢失会按「未配置」处理，不会把坏密文当明文用。
     */
    @Synchronized
    fun snapshotEncrypted(): Map<String, String> =
        preferences.all.mapNotNull { (key, value) -> (value as? String)?.let { key to it } }.toMap()

    /**
     * 还原时写回备份里的凭据键值，并清掉被替换掉的旧服务器 id 对应的凭据。
     *
     * 只接受 bearer_/headers_/oauth_ 前缀的键，避免备份文件塞进任意偏好项。
     */
    @Synchronized
    fun restoreEncrypted(entries: Map<String, String>, replacedServerIds: Collection<String>) {
        val editor = preferences.edit()
        replacedServerIds.forEach { id ->
            editor.remove(tokenKey(id))
            editor.remove(headersKey(id))
            editor.remove(oauthKey(id))
        }
        entries.forEach { (key, value) ->
            if (key.startsWith(PREFIX_BEARER) || key.startsWith(PREFIX_HEADERS) || key.startsWith(PREFIX_OAUTH)) {
                editor.putString(key, value)
            }
        }
        check(editor.commit()) { "MCP 凭据还原失败" }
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
        ) { "MCP 凭据保存失败" }
    }

    private fun remove(key: String) {
        if (!preferences.contains(key)) return
        check(preferences.edit().remove(key).commit()) { "MCP 凭据删除失败" }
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

    private fun tokenKey(serverId: String): String = "$PREFIX_BEARER$serverId"

    private fun headersKey(serverId: String): String = "$PREFIX_HEADERS$serverId"

    private fun oauthKey(serverId: String): String = "$PREFIX_OAUTH$serverId"

    private companion object {
        const val PREFIX_BEARER = "bearer_"
        const val PREFIX_HEADERS = "headers_"
        const val PREFIX_OAUTH = "oauth_"
        const val PREFERENCES_NAME = "eta_mcp_secrets"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "eta_mcp_credentials_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}
