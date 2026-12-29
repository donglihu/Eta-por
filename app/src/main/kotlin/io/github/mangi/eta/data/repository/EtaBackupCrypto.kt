package io.github.mangi.eta.data.repository

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份包外层信封加密（H5）。
 *
 * 为什么需要它：逻辑 JSON 里的 Provider / MCP 凭据自 schema 6 起只带 Keystore
 * 密文快照，但全量包 `private/`（数据库原文件、shared_prefs、草稿、技能、快照，
 * 以及含 Linux 环境时的容器文件）与会话正文仍是明文。自动备份每 10 分钟把这样
 * 一份包写进共享目录，等于把全部隐私与（迁移失败时残留的）明文 Key 长期暴露给
 * 任何能读共享存储的应用。外层加密后，共享目录里只剩密文。
 *
 * 格式（大端，流式，不整包进内存，几个 GB 的全量包也能边写边加密）：
 * ```
 * magic "ETABKENC" (8) | version (1) | alg (1) |
 * wrappedDekIvLen (1) | wrappedDekIv | wrappedDekLen (2) | wrappedDek |
 * payloadIv (12) | AES-256-GCM 密文（含 16 字节 tag）
 * ```
 * - alg 1 = AES-256-GCM 载荷 + Android Keystore AES-GCM 包装 DEK；
 * - DEK 每包随机生成、只在内存里短暂存在，包装密钥（KEK）不出 Keystore；
 * - 整个文件头作为 GCM AAD，改版本/算法/包装密文都会在解密时被 tag 拒绝；
 * - 代价：KEK 绑本机 Keystore，加密包只能在本机（同签名、未清 Keystore）还原，
 *   换设备请用「不含密钥」的普通导出再重填 Key。界面文案必须把这点说清。
 *
 * 密钥源可注入：Robolectric 没有 AndroidKeyStore 实现，单测用本地 AES 密钥的
 * 假包装器跑往返，生产默认走 [AndroidKeystoreBackupKeyWrapper]。
 */
internal object EtaBackupCrypto {

    /** 加密包后缀：拼在原后缀之后，如 `.eta-backup.json.enc` / `.eta-fullbackup.zip.enc`。 */
    const val ENCRYPTED_SUFFIX = ".enc"

    private val MAGIC = "ETABKENC".toByteArray(Charsets.US_ASCII)
    private const val FORMAT_VERSION = 1
    private const val ALG_AES256_GCM_KEYSTORE_WRAPPED_DEK = 1
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val DEK_BYTES = 32
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val MAX_WRAPPED_DEK_BYTES = 512

    /** 小于这个字节数的文件不可能是完整加密包（头 + tag 的下限）。 */
    const val MIN_ENCRYPTED_BYTES = 8 + 1 + 1 + 1 + GCM_IV_BYTES + 2 + DEK_BYTES + GCM_IV_BYTES + 16

    /** DEK 包装结果：包装密文与其 IV。 */
    internal data class WrappedKey(val wrapped: ByteArray, val iv: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is WrappedKey && wrapped.contentEquals(other.wrapped) && iv.contentEquals(other.iv)

        override fun hashCode(): Int = 31 * wrapped.contentHashCode() + iv.contentHashCode()
    }

    /** DEK 包装器：生产用 Android Keystore，测试注入本地密钥实现。 */
    internal interface KeyWrapper {
        fun wrap(dek: ByteArray): WrappedKey
        fun unwrap(wrapped: ByteArray, iv: ByteArray): ByteArray
    }

    fun isEncryptedName(name: String): Boolean =
        name.endsWith(ENCRYPTED_SUFFIX, ignoreCase = true)

    /** 只看文件头魔数判断是否加密包；[head] 不足 8 字节时为 false。 */
    fun hasEncryptedMagic(head: ByteArray): Boolean =
        head.size >= MAGIC.size && MAGIC.indices.all { head[it] == MAGIC[it] }

    /**
     * 包一层加密输出流：先写文件头，之后写入的字节全部加密。
     * 必须 close（或 [EncryptingOutputStream.finish]）才会写出 GCM tag；
     * close 同时关闭底层流，调用方原有的 `use {}` 语义不变。
     */
    fun encryptingOutputStream(
        raw: OutputStream,
        wrapper: KeyWrapper = AndroidKeystoreBackupKeyWrapper,
    ): OutputStream {
        val dek = ByteArray(DEK_BYTES).also { SecureRandom().nextBytes(it) }
        try {
            val wrapped = wrapper.wrap(dek)
            require(wrapped.iv.isNotEmpty() && wrapped.iv.size <= 255) { "备份包装 IV 长度无效" }
            require(wrapped.wrapped.isNotEmpty() && wrapped.wrapped.size <= MAX_WRAPPED_DEK_BYTES) {
                "备份包装密钥长度无效"
            }
            val payloadIv = ByteArray(GCM_IV_BYTES).also { SecureRandom().nextBytes(it) }
            val header = buildHeader(wrapped, payloadIv)
            raw.write(header)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(dek, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, payloadIv),
            )
            cipher.updateAAD(header)
            return EncryptingOutputStream(raw, cipher)
        } finally {
            dek.fill(0)
        }
    }

    /**
     * 包一层解密输入流：读并校验文件头后流式解密。
     * GCM tag 在读到 EOF 时校验，篡改/截断会在最后一次 read 抛
     * [javax.crypto.AEADBadTagException]；调用方必须把流读完（或丢弃整包），
     * 不能只读一部分就当还原成功。
     */
    fun decryptingInputStream(
        raw: InputStream,
        wrapper: KeyWrapper = AndroidKeystoreBackupKeyWrapper,
    ): InputStream {
        val headerBytes = ArrayList<Byte>(128)
        fun readExact(count: Int, what: String): ByteArray {
            val buffer = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = raw.read(buffer, offset, count - offset)
                if (read < 0) throw EtaBackupException("加密备份文件头不完整（$what）")
                if (read == 0) {
                    // 某些流对非零长度 read 返回 0：退化单字节读，仍为 0 则报错，防零进展自旋。
                    val single = raw.read()
                    if (single < 0) throw EtaBackupException("加密备份文件头不完整（$what）")
                    buffer[offset] = single.toByte()
                    offset += 1
                } else {
                    offset += read
                }
            }
            buffer.forEach { headerBytes += it }
            return buffer
        }
        val magic = readExact(MAGIC.size, "magic")
        if (!hasEncryptedMagic(magic)) throw EtaBackupException("这不是 Eta 加密备份文件")
        val version = readExact(1, "version")[0].toInt() and 0xFF
        if (version != FORMAT_VERSION) throw EtaBackupException("不支持的加密备份版本：$version")
        val alg = readExact(1, "alg")[0].toInt() and 0xFF
        if (alg != ALG_AES256_GCM_KEYSTORE_WRAPPED_DEK) {
            throw EtaBackupException("不支持的加密备份算法：$alg")
        }
        val wrappedIvLength = readExact(1, "wrappedIvLength")[0].toInt() and 0xFF
        if (wrappedIvLength == 0) throw EtaBackupException("加密备份文件头无效（包装 IV 为空）")
        val wrappedIv = readExact(wrappedIvLength, "wrappedIv")
        val wrappedLengthBytes = readExact(2, "wrappedLength")
        val wrappedLength =
            ((wrappedLengthBytes[0].toInt() and 0xFF) shl 8) or (wrappedLengthBytes[1].toInt() and 0xFF)
        if (wrappedLength == 0 || wrappedLength > MAX_WRAPPED_DEK_BYTES) {
            throw EtaBackupException("加密备份文件头无效（包装密钥长度 $wrappedLength）")
        }
        val wrapped = readExact(wrappedLength, "wrappedDek")
        val payloadIv = readExact(GCM_IV_BYTES, "payloadIv")
        val dek = try {
            wrapper.unwrap(wrapped, wrappedIv)
        } catch (error: Exception) {
            // 换设备/重装后 Keystore 密钥已不存在，解不开是预期内的失败模式，
            // 给可操作的说明，而不是把底层异常原样抛给用户。
            throw EtaBackupException(
                "无法解密这份加密备份：它只能在导出它的本机还原（密钥在系统 Keystore 里，" +
                    "换设备或重装后不存在）。换设备请改用不含密钥的普通导出，再重新填写 API Key。",
                error,
            )
        }
        try {
            require(dek.size == DEK_BYTES) { "备份 DEK 长度无效" }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(dek, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, payloadIv),
            )
            cipher.updateAAD(headerBytes.toByteArray())
            return DecryptingInputStream(raw, cipher)
        } finally {
            dek.fill(0)
        }
    }

    /**
     * 导入侧统一入口：加密包返回解密流，旧明文包原样返回（兼容导入）。
     * [legacyPlaintext] 回调在确认为明文时触发，调用方据此在导入后提示用户。
     */
    fun maybeDecrypt(
        input: InputStream,
        wrapper: KeyWrapper = AndroidKeystoreBackupKeyWrapper,
        onLegacyPlaintext: () -> Unit = {},
    ): InputStream {
        val buffered = if (input is BufferedInputStream) input else BufferedInputStream(input)
        buffered.mark(MAGIC.size)
        val head = ByteArray(MAGIC.size)
        var read = 0
        while (read < head.size) {
            val count = buffered.read(head, read, head.size - read)
            if (count < 0) break
            if (count == 0) {
                val single = buffered.read()
                if (single < 0) break
                head[read] = single.toByte()
                read += 1
            } else {
                read += count
            }
        }
        buffered.reset()
        return if (read == MAGIC.size && hasEncryptedMagic(head)) {
            decryptingInputStream(buffered, wrapper)
        } else {
            onLegacyPlaintext()
            buffered
        }
    }

    private fun buildHeader(wrapped: WrappedKey, payloadIv: ByteArray): ByteArray {
        val header = ByteArray(
            MAGIC.size + 1 + 1 + 1 + wrapped.iv.size + 2 + wrapped.wrapped.size + payloadIv.size,
        )
        var offset = 0
        fun put(bytes: ByteArray) {
            bytes.copyInto(header, offset)
            offset += bytes.size
        }
        put(MAGIC)
        header[offset++] = FORMAT_VERSION.toByte()
        header[offset++] = ALG_AES256_GCM_KEYSTORE_WRAPPED_DEK.toByte()
        header[offset++] = wrapped.iv.size.toByte()
        put(wrapped.iv)
        header[offset++] = (wrapped.wrapped.size ushr 8).toByte()
        header[offset++] = wrapped.wrapped.size.toByte()
        put(wrapped.wrapped)
        put(payloadIv)
        return header
    }

    private fun ArrayList<Byte>.toByteArray(): ByteArray = ByteArray(size) { this[it] }

    /**
     * 流式加密输出。不用 CipherOutputStream：它在 close 时吞加密异常，
     * 截断的包会被当成写成功；这里 doFinal 失败必须抛给调用方。
     */
    private class EncryptingOutputStream(
        raw: OutputStream,
        private val cipher: Cipher,
    ) : FilterOutputStream(raw) {
        private var finished = false

        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            check(!finished) { "加密备份流已结束" }
            val encrypted = cipher.update(buffer, offset, length)
            if (encrypted != null && encrypted.isNotEmpty()) out.write(encrypted)
        }

        /** 写出 GCM tag 并 flush，但不关底层流。 */
        fun finish() {
            if (finished) return
            finished = true
            val tail = cipher.doFinal()
            if (tail.isNotEmpty()) out.write(tail)
            out.flush()
        }

        override fun close() {
            try {
                finish()
            } finally {
                out.close()
            }
        }
    }

    /** 流式解密输入：EOF 时 doFinal 校验 tag，失败抛 AEADBadTagException。 */
    private class DecryptingInputStream(
        raw: InputStream,
        private val cipher: Cipher,
    ) : FilterInputStream(raw) {
        private var plain: ByteArray = ByteArray(0)
        private var plainOffset = 0
        private var inputExhausted = false
        private var tagVerified = false

        override fun read(): Int {
            val single = ByteArray(1)
            val count = read(single, 0, 1)
            return if (count < 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            while (plainOffset >= plain.size) {
                if (tagVerified) return -1
                fill()
                if (plain.isEmpty() && tagVerified) return -1
            }
            val count = minOf(length, plain.size - plainOffset)
            plain.copyInto(buffer, offset, plainOffset, plainOffset + count)
            plainOffset += count
            return count
        }

        private fun fill() {
            plain = ByteArray(0)
            plainOffset = 0
            if (inputExhausted) {
                // doFinal 在这里校验 tag；截断/篡改在此抛错，调用方整包丢弃。
                plain = cipher.doFinal()
                tagVerified = true
                return
            }
            val chunk = ByteArray(64 * 1024)
            val count = `in`.read(chunk)
            if (count < 0) {
                inputExhausted = true
                plain = cipher.doFinal()
                tagVerified = true
            } else if (count > 0) {
                plain = cipher.update(chunk, 0, count) ?: ByteArray(0)
            } else {
                // 底层流返回 0：退化单字节读，仍为 0 抛错，防 read() while 零进展自旋挂死。
                val single = `in`.read()
                if (single < 0) {
                    inputExhausted = true
                    plain = cipher.doFinal()
                    tagVerified = true
                } else {
                    plain = cipher.update(byteArrayOf(single.toByte())) ?: ByteArray(0)
                }
            }
        }

        override fun available(): Int = plain.size - plainOffset
    }
}

/**
 * 生产包装器：KEK 是 Android Keystore 里的 AES-GCM 密钥，永不离开 Keystore，
 * 与 Provider/MCP 凭据存储同机制、独立别名（清掉凭据密钥不影响备份，反之亦然）。
 */
internal object AndroidKeystoreBackupKeyWrapper : EtaBackupCrypto.KeyWrapper {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "eta_backup_wrap_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    override fun wrap(dek: ByteArray): EtaBackupCrypto.WrappedKey {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        return EtaBackupCrypto.WrappedKey(cipher.doFinal(dek), cipher.iv)
    }

    override fun unwrap(wrapped: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(wrapped)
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
}
