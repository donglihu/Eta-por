package io.github.mangi.eta.data.repository

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H5 备份加密的纯 JVM 覆盖。
 *
 * Robolectric 没有 AndroidKeyStore 实现，生产包装器在这里起不来；
 * 加密层把密钥源做成可注入的 [EtaBackupCrypto.KeyWrapper]，测试用本地
 * AES 密钥的假包装器跑往返/篡改/截断，Keystore 接线只剩一个薄对象。
 * 自动备份落点判定与 Linux 凭据排除同样是纯逻辑，一并在这里断言，
 * 不依赖 Robolectric（本机 aarch64 上会被静默跳过，等于没测）。
 */
class EtaBackupEncryptionTest {

    /** 本地 AES-GCM 包装器：与 Keystore 版同算法，只差密钥存放位置。 */
    private class LocalKeyWrapper : EtaBackupCrypto.KeyWrapper {
        private val kek = SecretKeySpec(ByteArray(32) { (it * 7 + 1).toByte() }, "AES")

        override fun wrap(dek: ByteArray): EtaBackupCrypto.WrappedKey {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, kek)
            return EtaBackupCrypto.WrappedKey(cipher.doFinal(dek), cipher.iv)
        }

        override fun unwrap(wrapped: ByteArray, iv: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(128, iv))
            return cipher.doFinal(wrapped)
        }
    }

    private val wrapper = LocalKeyWrapper()

    private fun encrypt(plain: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        EtaBackupCrypto.encryptingOutputStream(out, wrapper).use { it.write(plain) }
        return out.toByteArray()
    }

    @Test
    fun encryptedRoundTripRestoresPlaintextAndHidesSecrets() {
        val plain = """{"format":"eta-backup","apiKey":"sk-should-not-appear"}"""
            .toByteArray(Charsets.UTF_8) + ByteArray(200_000) { (it % 251).toByte() }
        val encrypted = encrypt(plain)
        assertTrue(EtaBackupCrypto.hasEncryptedMagic(encrypted))
        assertFalse(
            "密文里不能出现明文 Key",
            encrypted.toString(Charsets.ISO_8859_1).contains("sk-should-not-appear"),
        )
        val restored = EtaBackupCrypto
            .decryptingInputStream(ByteArrayInputStream(encrypted), wrapper)
            .readBytes()
        assertArrayEquals(plain, restored)
    }

    @Test
    fun emptyAndSmallPayloadsRoundTrip() {
        listOf(ByteArray(0), byteArrayOf(1), "x".toByteArray()).forEach { plain ->
            val restored = EtaBackupCrypto
                .decryptingInputStream(ByteArrayInputStream(encrypt(plain)), wrapper)
                .readBytes()
            assertArrayEquals(plain, restored)
        }
    }

    @Test
    fun tamperedCiphertextIsRejected() {
        val encrypted = encrypt("hello backup".toByteArray())
        encrypted[encrypted.size - 1] = (encrypted[encrypted.size - 1] + 1).toByte()
        assertThrows(Exception::class.java) {
            EtaBackupCrypto.decryptingInputStream(ByteArrayInputStream(encrypted), wrapper)
                .readBytes()
        }
    }

    @Test
    fun tamperedHeaderIsRejected() {
        val encrypted = encrypt("hello backup".toByteArray())
        // 改版本号：要么版本校验拒绝，要么 AAD 不匹配被 tag 拒绝，总之不能解出明文。
        encrypted[8] = 99
        assertThrows(Exception::class.java) {
            EtaBackupCrypto.decryptingInputStream(ByteArrayInputStream(encrypted), wrapper)
                .readBytes()
        }
    }

    @Test
    fun truncatedCiphertextIsRejected() {
        val encrypted = encrypt(ByteArray(10_000) { 3 })
        assertThrows(Exception::class.java) {
            EtaBackupCrypto
                .decryptingInputStream(
                    ByteArrayInputStream(encrypted.copyOf(encrypted.size - 20)),
                    wrapper,
                )
                .readBytes()
        }
    }

    @Test
    fun wrongKeyWrapperCannotDecrypt() {
        val encrypted = encrypt("secret".toByteArray())
        val other = object : EtaBackupCrypto.KeyWrapper {
            private val kek = SecretKeySpec(ByteArray(32) { 9 }, "AES")
            override fun wrap(dek: ByteArray): EtaBackupCrypto.WrappedKey =
                error("unused")

            override fun unwrap(wrapped: ByteArray, iv: ByteArray): ByteArray {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(128, iv))
                return cipher.doFinal(wrapped)
            }
        }
        val failure = assertThrows(EtaBackupException::class.java) {
            EtaBackupCrypto.decryptingInputStream(ByteArrayInputStream(encrypted), other)
        }
        assertTrue(failure.message.orEmpty().contains("只能在导出它的本机还原"))
    }

    @Test
    fun legacyPlaintextPassesThroughMaybeDecryptWithFlag() {
        val plain = """{"format":"eta-backup","schemaVersion":5}""".toByteArray()
        var flagged = false
        val stream = EtaBackupCrypto.maybeDecrypt(ByteArrayInputStream(plain), wrapper) {
            flagged = true
        }
        assertTrue("旧明文包必须触发提示回调", flagged)
        assertArrayEquals(plain, stream.readBytes())
    }

    @Test
    fun encryptedInputDoesNotTriggerLegacyFlag() {
        val plain = "payload".toByteArray()
        var flagged = false
        val stream = EtaBackupCrypto.maybeDecrypt(
            ByteArrayInputStream(encrypt(plain)),
            wrapper,
        ) { flagged = true }
        assertFalse(flagged)
        assertArrayEquals(plain, stream.readBytes())
    }

    // ---- 自动备份落点：私有目录明文、共享目录必加密（文件名形态） ----

    @Test
    fun privateDirectoryDetection() {
        val filesDir = File("/data/data/io.github.mangi.eta/files")
        val dataDir = File("/data/data/io.github.mangi.eta")
        val roots = listOf(filesDir, dataDir)
        assertTrue(
            AutoBackupRunner.isPrivateDirectory(File(filesDir, "Eta备份"), roots),
        )
        assertFalse(
            "共享存储上的 Eta备份 不是私有目录，必须加密",
            AutoBackupRunner.isPrivateDirectory(File("/storage/emulated/0/Eta备份"), roots),
        )
        assertFalse(
            "应用专属外部目录仍在共享存储上，必须加密",
            AutoBackupRunner.isPrivateDirectory(
                File("/storage/emulated/0/Android/data/io.github.mangi.eta/files/Eta备份"),
                roots,
            ),
        )
        assertFalse(
            "前缀相近的兄弟目录不能误判私有",
            AutoBackupRunner.isPrivateDirectory(
                File("/data/data/io.github.mangi.eta.evil/files"),
                roots,
            ),
        )
        assertFalse(
            "拿不到私有根时一切按共享处理",
            AutoBackupRunner.isPrivateDirectory(File(filesDir, "Eta备份"), emptyList()),
        )
    }

    @Test
    fun autoBackupNamesCarryEncSuffixOnlyWhenEncrypted() {
        assertEquals(
            "Eta-自动备份-20261229-120000.eta-backup.json",
            AutoBackupRunner.targetName(full = false, stamp = "20261229-120000", encrypted = false),
        )
        assertEquals(
            "Eta-自动备份-20261229-120000.eta-backup.json.enc",
            AutoBackupRunner.targetName(full = false, stamp = "20261229-120000", encrypted = true),
        )
        assertEquals(
            "Eta-全量备份-20261229-120000.eta-fullbackup.zip.enc",
            AutoBackupRunner.targetName(full = true, stamp = "20261229-120000", encrypted = true),
        )
        assertTrue(AutoBackupRunner.isAutoBackupName(
            "Eta-自动备份-20261229-120000.eta-backup.json.enc", full = false,
        ))
        assertTrue(AutoBackupRunner.isEncryptedAutoBackupName(
            "Eta-全量备份-20261229-120000.eta-fullbackup.zip.enc", full = true,
        ))
        assertFalse(AutoBackupRunner.isEncryptedAutoBackupName(
            "Eta-全量备份-20261229-120000.eta-fullbackup.zip", full = true,
        ))
        assertFalse(AutoBackupRunner.isAutoBackupName("other.json.enc", full = false))
    }

    // ---- Linux 凭据文件排除 ----

    @Test
    fun linuxCredentialFilesAreExcludedEvenWithLinuxEnvironment() {
        listOf(
            "files/terminal/home/.git-credentials",
            "files/terminal-user/home/.config/gh/hosts.yml",
            "files/terminal/home/.ssh/id_ed25519",
            "files/terminal/home/.ssh/id_rsa",
            "files/terminal/home/.netrc",
            "files/terminal/home/.aws/credentials",
            "files/terminal/home/.docker/config.json",
            "files/terminal/home/.gnupg/private-keys-v1.d/ABC.key",
        ).forEach { relative ->
            assertTrue("$relative 必须识别为凭据文件", EtaFullBackupArchive.isLinuxCredentialPath(relative))
            assertFalse(
                "$relative 不能进全量包",
                EtaFullBackupArchive.shouldExport(relative, includeLinuxEnvironment = true),
            )
            assertEquals(
                "$relative 还原时必须丢弃",
                EtaFullBackupArchive.RestoreDecision.DROP_OTHER,
                EtaFullBackupArchive.restoreDecision(relative, includeLinuxEnvironment = true),
            )
        }
    }

    @Test
    fun ordinaryLinuxFilesStillExport() {
        listOf(
            "files/terminal/home/.ssh/id_ed25519.pub",
            "files/terminal/home/project/main.kt",
            "files/terminal/home/.config/gh/config.yml",
            "files/draft.txt",
        ).forEach { relative ->
            assertFalse("$relative 不是凭据文件", EtaFullBackupArchive.isLinuxCredentialPath(relative))
            assertTrue(
                "$relative 应正常进包",
                EtaFullBackupArchive.shouldExport(relative, includeLinuxEnvironment = true),
            )
        }
    }

    @Test
    fun secretPreferencesExcludedOnlyInExcludeMode() {
        val relative = "shared_prefs/eta_provider_secrets.xml"
        assertTrue(EtaFullBackupArchive.isSecretPreferencePath(relative))
        assertFalse(
            EtaFullBackupArchive.shouldExport(
                relative,
                secrets = BackupSecretInclusion.EXCLUDE,
            ),
        )
        assertTrue(
            EtaFullBackupArchive.shouldExport(
                relative,
                secrets = BackupSecretInclusion.ENCRYPTED_SNAPSHOT,
            ),
        )
        assertTrue(
            EtaFullBackupArchive.shouldExport(
                "shared_prefs/eta_settings.xml",
                secrets = BackupSecretInclusion.EXCLUDE,
            ),
        )
    }
}
