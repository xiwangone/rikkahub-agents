package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 独立配置段编解码与逻辑域接线的纯逻辑契约：往返保真、缺字段回落默认、
 * 非法段不静默当空配置、勾 SETTINGS/DATABASE 自动补齐且恢复侧对称过滤。
 */
class AppConfigBackupTest {

    @Test
    fun `app config round-trip keeps telegram browser termux and skill entries`() {
        val backup =
            AppConfigBackup(
                telegram = TelegramConfigBackup(
                    botToken = "123:abc",
                    enabled = true,
                    defaultChatId = 42L,
                    whitelist = listOf(7L, 7L, 9L),
                    customCommands = listOf("status|show status"),
                    apiBaseUrl = "https://tg.example.invalid",
                    proxyEnabled = true,
                    proxyHost = "127.0.0.1",
                    proxyPort = 1080,
                    proxyPassword = "pw",
                ),
                vaultAuditCap = 800,
                vaultAuditRetentionDays = 45,
                vaultAuditRollupMinutes = 15,
                browserToolEnabled = mapOf("browser_open" to true, "browser_eval_js" to false),
                browserPerToolTimeoutMs = 45_000L,
                browserSingleTaskTimeoutMs = 600_000L,
                browserSearchEngineId = "bing",
                termux = TermuxConfigBackup(commandTimeoutMs = 90_000L, aptWrapEnabled = false),
                notificationWhitelist = listOf("com.example.mail", "com.example.mail"),
                skillStoreSources = listOf(
                    SkillStoreSourceBackup(id = "s1", name = "Store", url = "https://example.invalid/c.json"),
                    SkillStoreSourceBackup(id = "s2", name = "Dup", url = "https://example.invalid/c.json"),
                ),
                skillSecrets = listOf(
                    SkillSecretBackup(skillName = "weather", secretName = "api_key", value = "k1"),
                    SkillSecretBackup(skillName = "weather", secretName = "api_key", value = "k2"),
                ),
                appLocaleTag = "zh-CN",
                autoTask = AutoTaskConfigBackup(message = "continue", dailyTimes = listOf("09:00")),
                collapsedProviderIds = listOf("p1", "p1"),
            )
        val parsed = parseAppConfigBackup(encodeAppConfigBackup(backup))

        assertEquals("123:abc", parsed?.telegram?.botToken)
        assertEquals(true, parsed?.telegram?.enabled)
        assertEquals(listOf(7L, 9L), parsed?.telegram?.whitelist)
        assertEquals("pw", parsed?.telegram?.proxyPassword)
        assertEquals(800, parsed?.vaultAuditCap)
        assertEquals(false, parsed?.browserToolEnabled?.get("browser_eval_js"))
        assertEquals(90_000L, parsed?.termux?.commandTimeoutMs)
        assertEquals(listOf("com.example.mail"), parsed?.notificationWhitelist)
        assertEquals(1, parsed?.skillStoreSources?.size)
        assertEquals(1, parsed?.skillSecrets?.size)
        assertEquals("zh-CN", parsed?.appLocaleTag)
        assertEquals(listOf("p1"), parsed?.collapsedProviderIds)
    }

    @Test
    fun `app config with missing fields falls back to defaults`() {
        val parsed = parseAppConfigBackup("""{"appLocaleTag":"ja"}""")

        assertEquals("ja", parsed?.appLocaleTag)
        assertEquals("", parsed?.telegram?.botToken)
        assertEquals(500, parsed?.vaultAuditCap)
        assertEquals(300_000L, parsed?.browserSingleTaskTimeoutMs)
        assertEquals(60_000L, parsed?.termux?.commandTimeoutMs)
        assertEquals(true, parsed?.uiPreferences?.createNewConversationOnStart)
    }

    @Test
    fun `invalid app config section is not treated as empty config`() {
        assertNull(parseAppConfigBackup("this is not json"))
    }

    @Test
    fun `app config counts as logical and expands from settings and database`() {
        assertTrue(LogicalDomains.anySelected(listOf(LogicalDomains.APP_CONFIG)))
        assertTrue(
            LogicalDomains.APP_CONFIG in
                LogicalDomains.expandImpliedForEncryptedBackup(listOf("SETTINGS")),
        )
        assertTrue(
            LogicalDomains.APP_CONFIG in
                LogicalDomains.expandImpliedForEncryptedBackup(listOf("DATABASE")),
        )
        assertTrue(
            LogicalDomains.shouldRestoreEntry(
                "${MigrationPackage.DIR}/${MigrationPackage.APP_CONFIG_NAME}",
                setOf("APP_CONFIG"),
            ),
        )
        assertTrue(
            LogicalDomains.shouldRestoreEntry(
                "${MigrationPackage.DIR}/${MigrationPackage.APP_CONFIG_NAME}",
                setOf("SETTINGS"),
            ),
        )
        assertFalse(
            LogicalDomains.shouldRestoreEntry(
                "${MigrationPackage.DIR}/${MigrationPackage.APP_CONFIG_NAME}",
                setOf("AVATARS"),
            ),
        )
        assertTrue(
            MigrationPackage.hasLogicalPayload(listOf("migration/app_config.json")),
        )
    }

    @Test
    fun `manifest v4 is current and older manifests still parse`() {
        assertEquals(4, MigrationPackage.CURRENT_VERSION)
        val v3 = """{"version":3,"exportedAt":1,"items":[],"encryption":"password"}"""
        assertEquals(3, MigrationPackage.parseManifest(v3)?.version)
        val v5 = """{"version":5,"exportedAt":1,"items":[],"encryption":"password"}"""
        assertNull(MigrationPackage.parseManifest(v5))
    }
}
