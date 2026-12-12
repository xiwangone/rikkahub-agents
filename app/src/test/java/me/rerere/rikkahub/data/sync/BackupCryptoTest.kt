package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class BackupCryptoTest {

    private val testIter = 2_000

    @Test
    fun `encrypt and decrypt empty and multi-chunk payloads roundtrip cleanly`() {
        val dir = Files.createTempDirectory("backup_crypto_test").toFile()
        try {
            val sizes = listOf(0, 1, 1024, 4096, 4097, 12_345, 32 * 1024 + 7)
            val random = SecureRandom()
            for (size in sizes) {
                val plainBytes = ByteArray(size).also { random.nextBytes(it) }
                val plainFile = File(dir, "plain_$size.bin").apply { writeBytes(plainBytes) }
                val encFile = File(dir, "enc_$size.bin")
                val decFile = File(dir, "dec_$size.bin")

                BackupCrypto.encryptFile(
                    plainFile = plainFile,
                    encFile = encFile,
                    password = "correct-horse-battery-staple",
                    iterations = testIter,
                    chunkSize = 4096,
                )
                assertTrue(BackupCrypto.isEncrypted(encFile))
                assertFalse(BackupCrypto.isEncrypted(plainFile))

                BackupCrypto.decryptFile(encFile, decFile, "correct-horse-battery-staple")
                assertArrayEquals("Size $size roundtrip mismatch", plainBytes, decFile.readBytes())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `wrong password or tampered ciphertext or truncated chunk throws IllegalArgumentException`() {
        val dir = Files.createTempDirectory("backup_crypto_tamper").toFile()
        try {
            val plainBytes = ByteArray(10_000) { (it * 31).toByte() }
            val plainFile = File(dir, "plain.bin").apply { writeBytes(plainBytes) }
            val encFile = File(dir, "enc.bin")
            val decFile = File(dir, "dec.bin")

            BackupCrypto.encryptFile(
                plainFile = plainFile,
                encFile = encFile,
                password = "secret-password",
                iterations = testIter,
                chunkSize = 4096,
            )

            // 1. Wrong password
            try {
                BackupCrypto.decryptFile(encFile, decFile, "wrong-password")
                fail("Expected IllegalArgumentException for wrong password")
            } catch (_: IllegalArgumentException) {
                assertFalse("Failed decrypt must clean up partial output", decFile.exists())
            }

            // 2. Tamper 1 byte in ciphertext
            val tamperedFile = File(dir, "tampered.bin")
            val encBytes = encFile.readBytes()
            encBytes[encBytes.size - 10] = (encBytes[encBytes.size - 10].toInt() xor 0x55).toByte()
            tamperedFile.writeBytes(encBytes)
            try {
                BackupCrypto.decryptFile(tamperedFile, decFile, "secret-password")
                fail("Expected IllegalArgumentException for tampered ciphertext")
            } catch (_: IllegalArgumentException) {
                assertFalse(decFile.exists())
            }

            // 3. Truncate last chunk (simulate incomplete file / dropped final chunk)
            val truncatedFile = File(dir, "truncated.bin")
            // Header is 37 bytes; first chunk is 4(len)+1(flag)+4096+16 = 4117 bytes -> 4154 bytes
            truncatedFile.writeBytes(encFile.readBytes().copyOf(37 + 4117))
            try {
                BackupCrypto.decryptFile(truncatedFile, decFile, "secret-password")
                fail("Expected IllegalArgumentException for truncated multi-chunk stream")
            } catch (_: IllegalArgumentException) {
                assertFalse(decFile.exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `structural damage throws BackupCorruptException while wrong password stays plain IllegalArgumentException`() {
        val dir = Files.createTempDirectory("backup_crypto_corrupt").toFile()
        try {
            val plainBytes = ByteArray(10_000) { (it * 31).toByte() }
            val plainFile = File(dir, "plain.bin").apply { writeBytes(plainBytes) }
            val encFile = File(dir, "enc.bin")
            val decFile = File(dir, "dec.bin")

            BackupCrypto.encryptFile(
                plainFile = plainFile,
                encFile = encFile,
                password = "secret-password",
                iterations = testIter,
                chunkSize = 4096,
            )
            val encBytes = encFile.readBytes()

            // 1. Truncated stream (missing final chunk): structural, password-independent.
            val truncatedFile = File(dir, "truncated.bin")
            truncatedFile.writeBytes(encBytes.copyOf(37 + 4117))
            try {
                BackupCrypto.decryptFile(truncatedFile, decFile, "secret-password")
                fail("Expected BackupCorruptException for truncated stream")
            } catch (e: BackupCorruptException) {
                assertFalse(decFile.exists())
            }

            // 2. Oversized chunk length (first chunk claims 17 MiB > 16 MiB cap).
            val oversizedFile = File(dir, "oversized.bin")
            val oversizedBytes = encBytes.copyOf()
            val lenBytes = ByteBuffer.allocate(4).putInt(17 * 1024 * 1024).array()
            lenBytes.copyInto(oversizedBytes, destinationOffset = 37)
            oversizedFile.writeBytes(oversizedBytes)
            try {
                BackupCrypto.decryptFile(oversizedFile, decFile, "secret-password")
                fail("Expected BackupCorruptException for oversized chunk length")
            } catch (e: BackupCorruptException) {
                assertFalse(decFile.exists())
            }

            // 3. Bad magic: not a BackupCrypto file at all.
            val badMagicFile = File(dir, "bad_magic.bin")
            val badMagicBytes = encBytes.copyOf()
            "XXXX".toByteArray(Charsets.US_ASCII).copyInto(badMagicBytes, destinationOffset = 0)
            badMagicFile.writeBytes(badMagicBytes)
            try {
                BackupCrypto.decryptFile(badMagicFile, decFile, "secret-password")
                fail("Expected BackupCorruptException for bad magic")
            } catch (e: BackupCorruptException) {
                assertFalse(decFile.exists())
            }

            // 4. Wrong password: still plain IllegalArgumentException, NOT corruption.
            try {
                BackupCrypto.decryptFile(encFile, decFile, "wrong-password")
                fail("Expected IllegalArgumentException for wrong password")
            } catch (e: IllegalArgumentException) {
                assertFalse("wrong password must not be classified as corruption", e is BackupCorruptException)
                assertFalse(decFile.exists())
            }

            // 5. Tampered ciphertext (GCM tag failure): genuinely ambiguous, stays plain.
            val tamperedFile = File(dir, "tampered.bin")
            val tamperedBytes = encBytes.copyOf()
            tamperedBytes[tamperedBytes.size - 10] =
                (tamperedBytes[tamperedBytes.size - 10].toInt() xor 0x55).toByte()
            tamperedFile.writeBytes(tamperedBytes)
            try {
                BackupCrypto.decryptFile(tamperedFile, decFile, "secret-password")
                fail("Expected IllegalArgumentException for tampered ciphertext")
            } catch (e: IllegalArgumentException) {
                assertFalse("tampered ciphertext must not be classified as corruption", e is BackupCorruptException)
                assertFalse(decFile.exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `isZipArchive accepts real and empty zips and rejects bad magic and short files`() {
        val dir = Files.createTempDirectory("backup_zip_magic").toFile()
        try {
            // Real zip: local file header PK\x03\x04.
            val zipFile = File(dir, "real.zip")
            ZipOutputStream(FileOutputStream(zipFile)).use { zipOut ->
                zipOut.putNextEntry(ZipEntry("settings.json"))
                zipOut.write("{}".toByteArray(Charsets.UTF_8))
                zipOut.closeEntry()
            }
            assertTrue(BackupCrypto.isZipArchive(zipFile))

            // Empty zip: only the end-of-central-directory record PK\x05\x06.
            val emptyZip = File(dir, "empty.zip")
            ZipOutputStream(FileOutputStream(emptyZip)).use { }
            assertTrue(BackupCrypto.isZipArchive(emptyZip))

            // Bad magic: neither a zip nor an encrypted container.
            val badMagic = File(dir, "bad_magic.bin").apply {
                writeBytes("XXXX".toByteArray(Charsets.US_ASCII) + ByteArray(100))
            }
            assertFalse(BackupCrypto.isZipArchive(badMagic))

            // Short file: fewer than 4 bytes, cannot hold a signature.
            val short = File(dir, "short.bin").apply { writeBytes(byteArrayOf(0x50, 0x4B)) }
            assertFalse(BackupCrypto.isZipArchive(short))

            // Encrypted container is not a zip.
            val plainFile = File(dir, "plain.bin").apply { writeBytes(ByteArray(100) { 7 }) }
            val encFile = File(dir, "enc.bin")
            BackupCrypto.encryptFile(
                plainFile = plainFile,
                encFile = encFile,
                password = "secret-password",
                iterations = testIter,
                chunkSize = 4096,
            )
            assertTrue(BackupCrypto.isEncrypted(encFile))
            assertFalse(BackupCrypto.isZipArchive(encFile))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `decrypt rejects KDF iteration counts above the cap before deriving the key`() {
        val dir = Files.createTempDirectory("backup_crypto_iter_cap").toFile()
        try {
            // 只写头部：MAGIC + 版本 + iter；上限校验在读盐/派生密钥之前触发，
            // 因此超大 iter 应立刻被拒，而不是先跑几百万轮 PBKDF2 再失败。
            fun headerWithIter(iter: Int): File {
                val buf = ByteBuffer.allocate(4 + 1 + 4)
                buf.put("RHBE".toByteArray(Charsets.US_ASCII))
                buf.put(2)
                buf.putInt(iter)
                return File(dir, "header_$iter.enc").apply { writeBytes(buf.array()) }
            }

            for (badIter in listOf(0, -1, 2_000_001, Int.MAX_VALUE)) {
                val encFile = headerWithIter(badIter)
                val decFile = File(dir, "dec_$badIter.bin")
                val startMs = System.currentTimeMillis()
                try {
                    BackupCrypto.decryptFile(encFile, decFile, "password")
                    fail("Expected IllegalArgumentException for iter=$badIter")
                } catch (e: IllegalArgumentException) {
                    assertTrue(
                        "iter=$badIter must be rejected by the iteration cap, got: ${e.message}",
                        e.message?.contains("KDF iteration count") == true,
                    )
                }
                val elapsedMs = System.currentTimeMillis() - startMs
                assertTrue(
                    "iter=$badIter must be rejected before key derivation, took ${elapsedMs}ms",
                    elapsedMs < 5_000,
                )
                assertFalse("Failed decrypt must clean up partial output", decFile.exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `encrypt and decrypt roundtrip at the maximum allowed iteration count`() {
        val dir = Files.createTempDirectory("backup_crypto_max_iter").toFile()
        try {
            val plainBytes = "max-iter-backup-payload".toByteArray()
            val plainFile = File(dir, "plain.bin").apply { writeBytes(plainBytes) }
            val encFile = File(dir, "enc.bin")
            val decFile = File(dir, "dec.bin")

            // 上限本身必须可用：2_000_000 轮能正常加解密（只多花几秒 KDF 时间）。
            BackupCrypto.encryptFile(
                plainFile = plainFile,
                encFile = encFile,
                password = "correct-horse-battery-staple",
                iterations = 2_000_000,
            )
            BackupCrypto.decryptFile(encFile, decFile, "correct-horse-battery-staple")
            assertArrayEquals(plainBytes, decFile.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `decryptFile maintains backward compatibility with legacy V1 format`() {
        val dir = Files.createTempDirectory("backup_crypto_v1").toFile()
        try {
            val plainBytes = "legacy-v1-encrypted-backup-payload".repeat(100).toByteArray()
            val v1EncFile = File(dir, "v1.enc")
            val decFile = File(dir, "v1.dec")
            val password = "legacy-password"
            val salt = ByteArray(16) { (it + 1).toByte() }
            val iv = ByteArray(12) { (it + 17).toByte() }

            val spec = PBEKeySpec(password.toCharArray(), salt, testIter, 256)
            val keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            val key = SecretKeySpec(keyBytes, "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))

            FileOutputStream(v1EncFile).use { out ->
                out.write("RHBE".toByteArray(Charsets.US_ASCII))
                out.write(1) // VERSION_V1 = 1
                out.write(
                    byteArrayOf(
                        (testIter ushr 24).toByte(),
                        (testIter ushr 16).toByte(),
                        (testIter ushr 8).toByte(),
                        testIter.toByte(),
                    ),
                )
                out.write(salt)
                out.write(iv)
                CipherOutputStream(out, cipher).use { cos ->
                    cos.write(plainBytes)
                }
            }

            BackupCrypto.decryptFile(v1EncFile, decFile, password)
            assertEquals(plainBytes.size, decFile.length().toInt())
            assertArrayEquals(plainBytes, decFile.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `decrypt enforces actual plaintext output limit and removes partial file`() {
        val dir = Files.createTempDirectory("backup_crypto_plain_limit").toFile()
        try {
            val plainFile = File(dir, "plain.bin").apply { writeBytes(ByteArray(10_000) { 7 }) }
            val encFile = File(dir, "enc.bin")
            val decFile = File(dir, "dec.bin")
            BackupCrypto.encryptFile(
                plainFile = plainFile,
                encFile = encFile,
                password = "limit-test-password",
                iterations = testIter,
                chunkSize = 4096,
            )

            try {
                BackupCrypto.decryptFile(encFile, decFile, "limit-test-password", maxPlainBytes = 9_999)
                fail("Expected BackupCorruptException for plaintext over the limit")
            } catch (_: BackupCorruptException) {
                assertFalse("Failed decrypt must remove partial output", decFile.exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

}
