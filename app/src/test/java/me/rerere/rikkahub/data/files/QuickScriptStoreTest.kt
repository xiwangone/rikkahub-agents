package me.rerere.rikkahub.data.files

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickScriptStoreTest {

    private fun tempStore(): QuickScriptStore =
        QuickScriptStore(Files.createTempDirectory("quick-scripts").toFile())

    @Test
    fun `save update backup and delete`() {
        val store = tempStore()
        val meta = store.save(null, "体检", "echo v1", "paste", now = 1000)
        assertEquals(1, meta.version)
        assertEquals("echo v1", store.readContent(meta.id))

        val updated = store.save(meta.id, "体检", "echo v2", "assistant", now = 2000)
        assertEquals(2, updated.version)
        assertEquals("echo v2", store.readContent(meta.id))
        assertEquals(1, store.backups(meta.id).size)
        assertEquals("echo v1", store.backups(meta.id).first().readText())

        assertTrue(store.delete(meta.id, now = 3000))
        assertNull(store.get(meta.id))
        assertFalse(store.delete(meta.id, now = 4000))
        // 删除前备份保留，可找回
        assertTrue(store.backups(meta.id).isNotEmpty())
    }

    @Test
    fun `validation rejects blank and oversize`() {
        val store = tempStore()
        assertTrue(runCatching { store.save(null, "", "echo", "paste") }.isFailure)
        assertTrue(runCatching { store.save(null, "x", " ", "paste") }.isFailure)
        assertTrue(
            runCatching {
                store.save(null, "x", "a".repeat(QuickScriptStore.MAX_BYTES + 1), "paste")
            }.isFailure,
        )
    }

    @Test
    fun `history caps at max entries`() {
        val root = Files.createTempDirectory("quick-history").toFile()
        val history = QuickCommandHistoryStore(root)
        repeat(QuickCommandHistoryStore.MAX_ENTRIES + 5) { i ->
            history.append(QuickCommandHistoryEntry("h", "label$i", null, i.toLong(), "sent"))
        }
        val list = history.list()
        assertEquals(QuickCommandHistoryStore.MAX_ENTRIES, list.size)
        assertEquals("label5", list.first().label)
        assertTrue(File(root, "history.jsonl").isFile)
    }

    @Test
    fun `package export import round trip with sha check`() {
        val a = tempStore()
        val meta = a.save(null, "体检", "echo hi", "paste", now = 1000)
        val commands = listOf(
            me.rerere.rikkahub.data.model.TerminalQuickCommand("体检", "@script:" + meta.id, "运维"),
        )
        val bytes = a.exportPackage(commands)
        val b = tempStore()
        val (count, imported) = b.importPackage(bytes)
        assertEquals(1, count)
        assertEquals(1, imported.size)
        val newId = imported.first().command.removePrefix("@script:")
        assertEquals("echo hi", b.readContent(newId))
        assertTrue(runCatching { b.importPackage(byteArrayOf(1, 2, 3)) }.isFailure)
    }

    @Test
    fun `traversal ids never read outside the store`() {
        val root = Files.createTempDirectory("quick-scripts").toFile()
        val outside = File(root.parentFile, "outside-secret.sh")
        outside.writeText("echo outside")
        try {
            val store = QuickScriptStore(root)
            assertNull(store.readContent("../outside-secret"))
            assertNull(store.readContent("/etc/passwd"))
            assertTrue(store.backups("../outside-secret").isEmpty())
            assertFalse(QuickScriptStore.isValidId("../x"))
            assertTrue(QuickScriptStore.isValidId("check-1234abcd"))
        } finally {
            outside.delete()
        }
    }

    @Test
    fun `package import drops unknown script references and bounds expansion`() {
        val a = tempStore()
        val meta = a.save(null, "check", "echo hi", "paste", now = 1000)
        val commands = listOf(
            me.rerere.rikkahub.data.model.TerminalQuickCommand("ok", "@script:" + meta.id),
            me.rerere.rikkahub.data.model.TerminalQuickCommand("evil", "@script:../../outside"),
            me.rerere.rikkahub.data.model.TerminalQuickCommand("plain", "ls -la"),
        )
        val b = tempStore()
        val (_, imported) = b.importPackage(a.exportPackage(commands))
        assertEquals(listOf("ok", "plain"), imported.map { it.label })

        // A script entry expanding past the per-script cap is rejected even
        // though the compressed package is far below the package size cap.
        val manifest = QuickScriptPackage(
            scripts = listOf(
                QuickScriptMeta("big-1234abcd", "big", "package", 0, 0),
            ),
        )
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
            zip.write(
                kotlinx.serialization.json.Json.encodeToString(
                    QuickScriptPackage.serializer(), manifest,
                ).toByteArray(),
            )
            zip.closeEntry()
            zip.putNextEntry(java.util.zip.ZipEntry("scripts/big-1234abcd.sh"))
            zip.write(ByteArray(QuickScriptStore.MAX_BYTES + 1) { 'a'.code.toByte() })
            zip.closeEntry()
        }
        assertTrue(runCatching { tempStore().importPackage(out.toByteArray()) }.isFailure)
    }
}
