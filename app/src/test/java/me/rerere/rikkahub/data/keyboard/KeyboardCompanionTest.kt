package me.rerere.rikkahub.data.keyboard

import dev.patrickgold.florisboard.api.IKeyboardApi
import me.rerere.rikkahub.utils.UpdateDownload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardCompanionTest {
    private fun probe(
        variant: KeyboardVariant,
        installed: Boolean = true,
        permissionGranted: Boolean = false,
        sameSigner: Boolean = false,
        enabledAsIme: Boolean = false,
        activeIme: Boolean = false,
        certVerdict: KeyboardCertVerdict = KeyboardCertVerdict.UNKNOWN,
    ): KeyboardProbe {
        val target = KeyboardCompanion.TARGETS.first { it.variant == variant }
        return KeyboardProbe(
            target = target,
            installed = installed,
            permissionGranted = permissionGranted,
            sameSigner = sameSigner,
            enabledAsIme = enabledAsIme,
            activeIme = activeIme,
            certVerdict = certVerdict,
        )
    }

    @Test
    fun targetsAreCompanionFirstWithMatchingPermissionAndBindAction() {
        assertEquals(
            listOf(
                "wo.yao.keyboard",
                "dev.patrickgold.florisboard",
                "dev.patrickgold.florisboard.beta",
            ),
            KeyboardCompanion.TARGETS.map { it.packageName },
        )
        KeyboardCompanion.TARGETS.forEach { target ->
            assertEquals(
                "${target.packageName}.permission.AGENT_KEYBOARD_API",
                target.permissionName,
            )
            assertEquals("${target.packageName}.api.action.BIND", target.bindAction)
        }
    }

    @Test
    fun detectedButDifferentlySignedIsNotUsable() {
        val detected = probe(KeyboardVariant.AGENT_KEYBOARD, activeIme = true)
        assertFalse(detected.usable)
        assertEquals(detected, KeyboardCompanion.select(listOf(detected)))
        assertEquals(
            KeyboardGuideAction.DOWNLOAD_COMPANION,
            resolveKeyboardGuideAction(detected),
        )
    }

    @Test
    fun companionNeedsSameSignerEvenWhenGranted() {
        // 配套版也不例外：权限已授予但不同签名，不可用
        val companion = probe(KeyboardVariant.COMPANION, permissionGranted = true)
        assertFalse(companion.usable)
        assertTrue(
            probe(
                KeyboardVariant.COMPANION,
                permissionGranted = true,
                sameSigner = true,
            ).usable,
        )
    }

    @Test
    fun legacyNeedsGrantAndSameSigner() {
        assertFalse(
            probe(KeyboardVariant.AGENT_KEYBOARD, permissionGranted = true).usable,
        )
        assertTrue(
            probe(
                KeyboardVariant.AGENT_KEYBOARD,
                permissionGranted = true,
                sameSigner = true,
            ).usable,
        )
    }

    @Test
    fun usableCompanionBeatsUsableLegacy() {
        val companion = probe(
            KeyboardVariant.COMPANION,
            permissionGranted = true,
            sameSigner = true,
        )
        val legacy = probe(
            KeyboardVariant.AGENT_KEYBOARD,
            permissionGranted = true,
            sameSigner = true,
            activeIme = true,
        )
        assertEquals(companion, KeyboardCompanion.select(listOf(companion, legacy)))
    }

    @Test
    fun usableLegacyBeatsIncompatibleCompanion() {
        val companion = probe(KeyboardVariant.COMPANION)
        val legacy = probe(
            KeyboardVariant.AGENT_KEYBOARD,
            permissionGranted = true,
            sameSigner = true,
            activeIme = true,
        )
        assertEquals(legacy, KeyboardCompanion.select(listOf(companion, legacy)))
    }

    @Test
    fun nothingInstalledSelectsNullAndGuidesDownload() {
        val probes = KeyboardCompanion.TARGETS.map {
            probe(it.variant, installed = false)
        }
        assertNull(KeyboardCompanion.select(probes))
        assertEquals(
            KeyboardGuideAction.DOWNLOAD_COMPANION,
            resolveKeyboardGuideAction(null),
        )
    }

    @Test
    fun guideActionsFollowEnableThenSwitchThenReady() {
        val notEnabled = probe(
            KeyboardVariant.COMPANION,
            permissionGranted = true,
            sameSigner = true,
        )
        assertEquals(
            KeyboardGuideAction.OPEN_IME_SETTINGS,
            resolveKeyboardGuideAction(notEnabled),
        )
        val notActive = notEnabled.copy(enabledAsIme = true)
        assertEquals(
            KeyboardGuideAction.SHOW_IME_PICKER,
            resolveKeyboardGuideAction(notActive),
        )
        val ready = notActive.copy(activeIme = true)
        assertEquals(KeyboardGuideAction.NONE, resolveKeyboardGuideAction(ready))
    }

    @Test
    fun backgroundModeGuideStopsAtEnabled() {
        val notEnabled = probe(
            KeyboardVariant.COMPANION,
            permissionGranted = true,
            sameSigner = true,
        )
        // 后台模式未启用仍引导去系统设置启用
        assertEquals(
            KeyboardGuideAction.OPEN_IME_SETTINGS,
            resolveKeyboardGuideAction(notEnabled, foregroundMode = false),
        )
        // 后台模式已启用未设默认即就绪，不催切换默认输入法
        val enabledNotActive = notEnabled.copy(enabledAsIme = true)
        assertEquals(
            KeyboardGuideAction.NONE,
            resolveKeyboardGuideAction(enabledNotActive, foregroundMode = false),
        )
        // 前台模式同状态仍引导切换
        assertEquals(
            KeyboardGuideAction.SHOW_IME_PICKER,
            resolveKeyboardGuideAction(enabledNotActive, foregroundMode = true),
        )
    }

    @Test
    fun apiVersionVerdictNamesTheSideToUpgrade() {
        // v1 旧键盘基础工具仍兼容，只有 v2 新功能明示需升级键盘
        assertEquals(2, KeyboardCompanion.EXPECTED_API_VERSION)
        assertEquals(1, KeyboardCompanion.MIN_SUPPORTED_API_VERSION)
        assertEquals(2, KeyboardCompanion.SETTINGS_API_VERSION)
        assertEquals(
            KeyboardApiVersionVerdict.KEYBOARD_TOO_OLD,
            resolveKeyboardApiVersionVerdict(
                KeyboardCompanion.MIN_SUPPORTED_API_VERSION - 1,
            ),
        )
        assertEquals(
            KeyboardApiVersionVerdict.COMPATIBLE,
            resolveKeyboardApiVersionVerdict(KeyboardCompanion.MIN_SUPPORTED_API_VERSION),
        )
        assertEquals(
            KeyboardApiVersionVerdict.COMPATIBLE,
            resolveKeyboardApiVersionVerdict(KeyboardCompanion.EXPECTED_API_VERSION),
        )
        assertEquals(
            KeyboardApiVersionVerdict.APP_TOO_OLD,
            resolveKeyboardApiVersionVerdict(KeyboardCompanion.EXPECTED_API_VERSION + 1),
        )
    }

    @Test
    fun themeModeValuesMatchContract() {
        assertEquals(0, KeyboardThemeMode.SYSTEM.value)
        assertEquals(1, KeyboardThemeMode.LIGHT.value)
        assertEquals(2, KeyboardThemeMode.DARK.value)
    }

    private fun releaseDownloads(): List<UpdateDownload> = listOf(
        UpdateDownload("rikkahub-agents-3.0.13.apk", "https://example.invalid/app.apk", "1"),
        UpdateDownload(
            "Yao-Keyboard-3.0.13-release.apk",
            "https://example.invalid/kb.apk",
            "1",
        ),
        UpdateDownload("Yao-Keyboard-3.0.13-SHA256SUMS.txt", "https://example.invalid/s", "1"),
    )

    @Test
    fun keyboardUpdateAvailableWhenReleaseIsNewer() {
        val check = resolveKeyboardUpdate("3.0.12", "3.0.13", releaseDownloads())
        assertEquals(KeyboardUpdateStatus.UPDATE_AVAILABLE, check.status)
        assertEquals("3.0.12", check.installedVersion)
        assertEquals("3.0.13", check.latestVersion)
        assertEquals("Yao-Keyboard-3.0.13-release.apk", check.asset?.name)
    }

    @Test
    fun keyboardUpToDateWhenInstalledMatchesOrIsNewer() {
        assertEquals(
            KeyboardUpdateStatus.UP_TO_DATE,
            resolveKeyboardUpdate("3.0.13", "3.0.13", releaseDownloads()).status,
        )
        assertEquals(
            KeyboardUpdateStatus.UP_TO_DATE,
            resolveKeyboardUpdate("3.0.14", "3.0.13", releaseDownloads()).status,
        )
        // 出包指纹后缀不算旧版
        assertEquals(
            KeyboardUpdateStatus.UP_TO_DATE,
            resolveKeyboardUpdate("3.0.13-297bd64b5", "3.0.13", releaseDownloads()).status,
        )
    }

    @Test
    fun keyboardUpdateNotInstalledAndNoAssetAreExplicit() {
        val notInstalled = resolveKeyboardUpdate(null, "3.0.13", releaseDownloads())
        assertEquals(KeyboardUpdateStatus.NOT_INSTALLED, notInstalled.status)
        assertNull(notInstalled.installedVersion)
        assertEquals("Yao-Keyboard-3.0.13-release.apk", notInstalled.asset?.name)

        val noAsset = resolveKeyboardUpdate(
            "3.0.12",
            "3.0.13",
            releaseDownloads().take(1),
        )
        assertEquals(KeyboardUpdateStatus.NO_ASSET, noAsset.status)
        assertNull(noAsset.asset)
        assertEquals("3.0.13", noAsset.latestVersion)
    }

    @Test
    fun keyboardAssetVersionParsedFromAssetName() {
        assertEquals(
            "3.0.13",
            parseKeyboardAssetVersion("Yao-Keyboard-3.0.13-release.apk"),
        )
        assertEquals(
            "3.1.0-beta2",
            parseKeyboardAssetVersion("Yao-Keyboard-v3.1.0-beta2-release.apk"),
        )
        assertNull(parseKeyboardAssetVersion("Yao-Keyboard-release.apk"))
        // 附件名无版本号时回退 release tag 比较
        val check = resolveKeyboardUpdate(
            "3.0.12",
            "v3.0.13",
            listOf(
                UpdateDownload(
                    "Yao-Keyboard-release.apk",
                    "https://example.invalid/kb.apk",
                    "1",
                ),
            ),
        )
        assertEquals(KeyboardUpdateStatus.UPDATE_AVAILABLE, check.status)
        assertEquals("3.0.13", check.latestVersion)
    }

    @Test
    fun picksKeyboardApkAssetFromReleaseDownloads() {
        val downloads = listOf(
            UpdateDownload("rikkahub-agents-3.0.13.apk", "https://example.invalid/app.apk", "1"),
            UpdateDownload("rikkahub-keyboard-3.0.13.apk", "https://example.invalid/kb.apk", "1"),
            UpdateDownload("keyboard-notes.txt", "https://example.invalid/n.txt", "1"),
        )
        assertEquals(
            "rikkahub-keyboard-3.0.13.apk",
            pickKeyboardCompanionAsset(downloads)?.name,
        )
        assertNull(pickKeyboardCompanionAsset(downloads.take(1)))
    }

    @Test
    fun releasePageUrlDerivedFromUpdateApiUrl() {
        assertEquals(
            "https://github.com/xiwangone/rikkahub-agents/releases/latest",
            keyboardReleasePageUrl(
                "https://api.github.com/repos/xiwangone/rikkahub-agents/releases/latest",
            ),
        )
        assertEquals("", keyboardReleasePageUrl(""))
        assertEquals(
            "https://example.invalid/releases",
            keyboardReleasePageUrl("https://example.invalid/releases"),
        )
    }

    @Test
    fun certVerdictSameSignerOnFingerprintIntersection() {
        assertEquals(
            KeyboardCertVerdict.SAME_SIGNER,
            resolveKeyboardCertVerdict(
                variant = KeyboardVariant.COMPANION,
                installed = true,
                ownFingerprints = setOf("aaaa", "bbbb"),
                keyboardFingerprints = setOf("bbbb"),
            ),
        )
    }

    @Test
    fun certVerdictCompanionMismatchWithoutGrant() {
        // 配套包名对上、证书对不上、权限未授予：疑似同包名冒充，单列明示
        assertEquals(
            KeyboardCertVerdict.CERT_MISMATCH,
            resolveKeyboardCertVerdict(
                variant = KeyboardVariant.COMPANION,
                installed = true,
                ownFingerprints = setOf("aaaa"),
                keyboardFingerprints = setOf("cccc"),
            ),
        )
        val impostor = probe(
            KeyboardVariant.COMPANION,
            activeIme = true,
            certVerdict = KeyboardCertVerdict.CERT_MISMATCH,
        )
        assertTrue(impostor.certMismatch)
        assertFalse(impostor.usable)
        assertEquals(
            KeyboardGuideAction.DOWNLOAD_COMPANION,
            resolveKeyboardGuideAction(impostor),
        )
    }

    @Test
    fun certVerdictGrantedCompanionWithoutIntersectionIsMismatch() {
        // 已授予 + 指纹无交集：授予不作豁免，仍判证书不符且不可用
        assertEquals(
            KeyboardCertVerdict.CERT_MISMATCH,
            resolveKeyboardCertVerdict(
                variant = KeyboardVariant.COMPANION,
                installed = true,
                ownFingerprints = setOf("aaaa"),
                keyboardFingerprints = setOf("cccc"),
            ),
        )
    }

    @Test
    fun grantedCompanionCertMismatchIsNotUsableAndSelectsFirst() {
        val impostor = probe(
            KeyboardVariant.COMPANION,
            permissionGranted = true,
            activeIme = true,
            certVerdict = KeyboardCertVerdict.CERT_MISMATCH,
        )
        assertFalse(impostor.usable)
        // 任一检出证书不符，select 优先明示，不被其它可用项盖过去
        val legacy = probe(
            KeyboardVariant.AGENT_KEYBOARD,
            permissionGranted = true,
            sameSigner = true,
            activeIme = true,
        )
        assertTrue(legacy.usable)
        assertEquals(impostor, KeyboardCompanion.select(listOf(impostor, legacy)))
        assertEquals(impostor, KeyboardCompanion.select(listOf(legacy, impostor)))
    }

    @Test
    fun certVerdictLegacyDifferentSignerAndUnknownCases() {
        assertEquals(
            KeyboardCertVerdict.DIFFERENT_SIGNER,
            resolveKeyboardCertVerdict(
                variant = KeyboardVariant.AGENT_KEYBOARD,
                installed = true,
                ownFingerprints = setOf("aaaa"),
                keyboardFingerprints = setOf("cccc"),
            ),
        )
        assertEquals(
            KeyboardCertVerdict.NOT_INSTALLED,
            resolveKeyboardCertVerdict(
                variant = KeyboardVariant.COMPANION,
                installed = false,
                ownFingerprints = setOf("aaaa"),
                keyboardFingerprints = emptySet(),
            ),
        )
        // 指纹读不到不下结论，不凭空判冒充
        assertEquals(
            KeyboardCertVerdict.UNKNOWN,
            resolveKeyboardCertVerdict(
                variant = KeyboardVariant.COMPANION,
                installed = true,
                ownFingerprints = setOf("aaaa"),
                keyboardFingerprints = emptySet(),
            ),
        )
        assertEquals(
            KeyboardCertVerdict.UNKNOWN,
            resolveKeyboardCertVerdict(
                variant = KeyboardVariant.COMPANION,
                installed = true,
                ownFingerprints = emptySet(),
                keyboardFingerprints = setOf("cccc"),
            ),
        )
    }

    @Test
    fun knownHostPackagesCoverThreeAppsAndDebugSuffix() {
        assertTrue(KeyboardCompanion.isKnownHostPackage("excp.rikkahub.agents"))
        assertTrue(KeyboardCompanion.isKnownHostPackage("excp.rikkahub.agents.debug"))
        assertTrue(KeyboardCompanion.isKnownHostPackage("excp.rikkahub"))
        assertTrue(KeyboardCompanion.isKnownHostPackage("me.rerere.rikkahub"))
        assertFalse(KeyboardCompanion.isKnownHostPackage("com.example.other"))
    }

    /**
     * AIDL 声明序即 transaction code：逐字锁住与键盘侧一致的方法序。
     * getLastError/getApiInfo 必须在 selectRange 之后、三个 v2 方法之前，
     * 任一方法插入/删除/改序都会让后续调用落到别的方法上甚至假成功，
     * 这里用生成 Stub 的 TRANSACTION_* 常量硬断言连续且不错位。
     */
    @Test
    fun aidlTransactionCodesMatchKeyboardMethodOrder() {
        val expectedOrder = listOf(
            "connect",
            "getApiVersion",
            "typeText",
            "pressKey",
            "deleteChars",
            "clearField",
            "getCurrentText",
            "getSelectedText",
            "getEditorInfo",
            "setCursorPosition",
            "selectRange",
            "getLastError",
            "getApiInfo",
            "exportSettings",
            "importSettings",
            "setThemeMode",
        )
        val stubClass = IKeyboardApi.Stub::class.java
        expectedOrder.forEachIndexed { index, method ->
            val field = stubClass.getDeclaredField("TRANSACTION_$method")
            field.isAccessible = true
            assertEquals(
                "TRANSACTION_$method",
                // IBinder.FIRST_CALL_TRANSACTION == 1，AIDL 按声明序递增。
                1 + index,
                field.getInt(null),
            )
        }
        // Stub 上不应多出未登记的事务：新增方法必须先在期望序末尾登记。
        val declaredTransactions = stubClass.declaredFields
            .map { it.name }
            .filter { it.startsWith("TRANSACTION_") }
            .map { it.removePrefix("TRANSACTION_") }
            .toSet()
        assertEquals(expectedOrder.toSet(), declaredTransactions)
    }

    @Test
    fun apiInfoParsesKeyboardContractString() {
        assertEquals(
            KeyboardApiInfo(
                apiVersion = 2,
                packageName = "wo.yao.keyboard",
                bindAction = "wo.yao.keyboard.api.action.BIND",
            ),
            parseKeyboardApiInfo(
                "apiVersion=2|package=wo.yao.keyboard|" +
                    "action=wo.yao.keyboard.api.action.BIND",
            ),
        )
    }

    @Test
    fun apiInfoRejectsMalformedStrings() {
        val malformed = listOf(
            null,
            "",
            "   ",
            // 缺段 / 多段
            "apiVersion=2|package=wo.yao.keyboard",
            "apiVersion=2|package=wo.yao.keyboard|" +
                "action=wo.yao.keyboard.api.action.BIND|extra=1",
            // 重复键
            "apiVersion=2|apiVersion=2|package=wo.yao.keyboard",
            // 键名对不上契约
            "version=2|package=wo.yao.keyboard|" +
                "action=wo.yao.keyboard.api.action.BIND",
            // 版本非整数 / 值为空 / 无等号
            "apiVersion=two|package=wo.yao.keyboard|" +
                "action=wo.yao.keyboard.api.action.BIND",
            "apiVersion=2|package=|action=wo.yao.keyboard.api.action.BIND",
            "apiVersion2|package=wo.yao.keyboard|" +
                "action=wo.yao.keyboard.api.action.BIND",
            // 错误码串被当成自述（错位时 exportSettings 落到 getLastError 的形态）
            "SETTINGS_INVALID|retryable=0|bad json|at=1735689600000",
        )
        malformed.forEach { raw ->
            assertNull("raw=$raw", parseKeyboardApiInfo(raw))
        }
    }

    @Test
    fun apiInfoVerdictChecksVersionPackageAndAction() {
        val target = KeyboardCompanion.TARGETS.first()
        val good = "apiVersion=2|package=${target.packageName}|action=${target.bindAction}"
        assertEquals(
            KeyboardApiInfoVerdict.OK,
            resolveKeyboardApiInfoVerdict(good, remoteVersion = 2, target = target),
        )
        assertEquals(
            KeyboardApiInfoVerdict.MALFORMED,
            resolveKeyboardApiInfoVerdict(null, remoteVersion = 2, target = target),
        )
        assertEquals(
            KeyboardApiInfoVerdict.VERSION_MISMATCH,
            resolveKeyboardApiInfoVerdict(
                "apiVersion=1|package=${target.packageName}|action=${target.bindAction}",
                remoteVersion = 2,
                target = target,
            ),
        )
        assertEquals(
            KeyboardApiInfoVerdict.PACKAGE_MISMATCH,
            resolveKeyboardApiInfoVerdict(
                "apiVersion=2|package=dev.patrickgold.florisboard|" +
                    "action=${target.bindAction}",
                remoteVersion = 2,
                target = target,
            ),
        )
        assertEquals(
            KeyboardApiInfoVerdict.ACTION_MISMATCH,
            resolveKeyboardApiInfoVerdict(
                "apiVersion=2|package=${target.packageName}|" +
                    "action=dev.patrickgold.florisboard.api.action.BIND",
                remoteVersion = 2,
                target = target,
            ),
        )
    }
}
