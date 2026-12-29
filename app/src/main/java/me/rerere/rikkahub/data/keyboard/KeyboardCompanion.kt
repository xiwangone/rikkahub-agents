package me.rerere.rikkahub.data.keyboard

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature as PmSignature
import android.os.Build
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import java.security.MessageDigest
import me.rerere.rikkahub.utils.UpdateDownload
import me.rerere.rikkahub.utils.Version

/**
 * 键盘配套包的探测模型：多包名按优先级逐个探测，检出不等于可用。
 *
 * 绑定走 signature 级权限：配套版对本应用及另两款已知宿主应用可用
 * （同签名授予，或键盘侧按签名指纹白名单放行）；官方与其它发行形态的
 * 键盘对本应用仍是签名不兼容，检出后只能明示，不能因为「装了」就报可用。
 * 可用判定：已安装、权限已授予，且同签名——配套版也不例外，权限被授予
 * 不能替代证书比对（同包名异签名包同样可能拿到授予）。选择顺序：任一检出
 * 证书不符先取它明示，其次在可用项里按优先级取（配套版优先），没有可用项
 * 时取第一个已安装项用于状态明示；都没装返回 null。
 */
enum class KeyboardVariant {
    /** 本仓同发行版配套键盘，与本应用同签名。 */
    COMPANION,

    /**
     * agent-keyboard 包名。官方 FlorisBoard 稳定轨与该包名相同，
     * 两者靠签名与权限授予状态区分：同签名才可用，不同签名只明示不兼容。
     */
    AGENT_KEYBOARD,

    /** FlorisBoard 预览轨包名，权限名与绑定 action 按包名对应推导，接口面尚未验证。 */
    FLORISBOARD_PREVIEW,
}

data class KeyboardTarget(
    val variant: KeyboardVariant,
    val packageName: String,
    val permissionName: String,
    val bindAction: String,
)

object KeyboardCompanion {
    /** 本客户端实现的键盘接口协议版本（最高支持），握手时与键盘侧 getApiVersion 比对。 */
    const val EXPECTED_API_VERSION = 2

    /**
     * 仍可正常使用基础文本工具的最低键盘接口版本。旧键盘（v1）不因新功能
     * 整体失效：基础工具照常可用，只有 v2 新增的设置导出/导入与主题跟随
     * 明示「需升级键盘」，不静默失败也不崩。
     */
    const val MIN_SUPPORTED_API_VERSION = 1

    /** 设置导出/导入与主题跟随所需的最低键盘接口版本。 */
    const val SETTINGS_API_VERSION = 2

    /** 探测顺序即优先级：配套版优先，其余按序兜底检出。 */
    val TARGETS: List<KeyboardTarget> = listOf(
        KeyboardTarget(
            variant = KeyboardVariant.COMPANION,
            packageName = "wo.yao.keyboard",
            permissionName = "wo.yao.keyboard.permission.AGENT_KEYBOARD_API",
            bindAction = "wo.yao.keyboard.api.action.BIND",
        ),
        KeyboardTarget(
            variant = KeyboardVariant.AGENT_KEYBOARD,
            packageName = "dev.patrickgold.florisboard",
            permissionName = "dev.patrickgold.florisboard.permission.AGENT_KEYBOARD_API",
            bindAction = "dev.patrickgold.florisboard.api.action.BIND",
        ),
        KeyboardTarget(
            variant = KeyboardVariant.FLORISBOARD_PREVIEW,
            packageName = "dev.patrickgold.florisboard.beta",
            permissionName = "dev.patrickgold.florisboard.beta.permission.AGENT_KEYBOARD_API",
            bindAction = "dev.patrickgold.florisboard.beta.api.action.BIND",
        ),
    )

    /**
     * 已知的宿主应用包名（本应用各发行形态）。同签名校验以本应用实际包名为准，
     * 这份列表只用于审计记录里标明宿主形态，不参与可用判定。
     */
    val KNOWN_HOST_PACKAGES: List<String> = listOf(
        "excp.rikkahub.agents",
        "excp.rikkahub",
        "me.rerere.rikkahub",
    )

    fun isKnownHostPackage(packageName: String): Boolean =
        packageName.removeSuffix(".debug") in KNOWN_HOST_PACKAGES

    /** 逐个探测全部目标包名，顺序与 [TARGETS] 一致。 */
    fun probeAll(context: Context): List<KeyboardProbe> {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val enabledPackages = runCatching {
            imm?.enabledInputMethodList?.map { it.packageName }?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        val activeIme = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD,
            )
        }.getOrNull()
        val ownFingerprints = certFingerprints(context.packageManager, context.packageName)
        return TARGETS.map { target ->
            val installedInfo = runCatching {
                context.packageManager.getPackageInfo(target.packageName, 0)
            }.getOrNull()
            val installed = installedInfo != null
            val permissionGranted = installed &&
                context.checkSelfPermission(target.permissionName) ==
                PackageManager.PERMISSION_GRANTED
            val keyboardFingerprints = if (installed) {
                certFingerprints(context.packageManager, target.packageName)
            } else {
                emptySet()
            }
            // 显式证书比对：配套键盘应与本应用同签名，指纹集合有交集才算同签名；
            // 指纹读不到时退回系统 checkSignatures，不凭空判不符。
            val sameSigner = installed && (
                keyboardFingerprints.any { it in ownFingerprints } ||
                    (keyboardFingerprints.isEmpty() && runCatching {
                        context.packageManager.checkSignatures(
                            context.packageName,
                            target.packageName,
                        ) == PackageManager.SIGNATURE_MATCH
                    }.getOrDefault(false))
                )
            KeyboardProbe(
                target = target,
                installed = installed,
                permissionGranted = permissionGranted,
                sameSigner = sameSigner,
                enabledAsIme = target.packageName in enabledPackages,
                activeIme = activeIme?.startsWith("${target.packageName}/") == true,
                certVerdict = resolveKeyboardCertVerdict(
                    variant = target.variant,
                    installed = installed,
                    ownFingerprints = ownFingerprints,
                    keyboardFingerprints = keyboardFingerprints,
                ),
                keyboardCertFingerprint = keyboardFingerprints.sorted().firstOrNull(),
                installedVersionName = installedInfo?.versionName,
            )
        }
    }

    /**
     * 当前应展示与绑定的目标：任一检出证书不符优先明示（不让其它可用项
     * 把疑似冒充包盖过去），其次可用项（配套版在前），否则第一个已安装项。
     */
    fun select(probes: List<KeyboardProbe>): KeyboardProbe? =
        probes.firstOrNull { it.certMismatch }
            ?: probes.firstOrNull { it.usable }
            ?: probes.firstOrNull { it.installed }

    /**
     * 某包名签名证书的 SHA-256 指纹集合（小写 hex）。数据来自系统
     * PackageManager，目标包无法伪造；读不到返回空集，调用方按未知处理。
     */
    private fun certFingerprints(pm: PackageManager, packageName: String): Set<String> {
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull() ?: return emptySet()
        val signatures: Array<PmSignature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            info.signatures ?: return emptySet()
        }
        return signatures.map { signature ->
            MessageDigest.getInstance("SHA-256")
                .digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}

/**
 * 键盘证书与本应用证书的比对结论。配套键盘与本应用同发行版、同签名，
 * 包名对上但证书对不上时单列 [CERT_MISMATCH] 明示，防同包名冒充包被
 * 当成「装了配套键盘」；其余款式本就不同签名，只算签名不兼容。
 */
enum class KeyboardCertVerdict {
    /** 未检出该包名。 */
    NOT_INSTALLED,

    /** 证书指纹与本应用有交集，同签名。 */
    SAME_SIGNER,

    /** 配套包名已检出，但证书与本应用无交集：疑似冒充或异渠道包。 */
    CERT_MISMATCH,

    /** 不同签名，但属已知不兼容款式（非配套包名本就不同签名）。 */
    DIFFERENT_SIGNER,

    /** 任一侧指纹读不到，无法比对，不下结论。 */
    UNKNOWN,
}

/**
 * 证书比对纯函数：指纹集合有交集即同签名；配套版无交集判证书不符，
 * 权限是否已授予不作豁免——同包名异签名包同样可能拿到授予，授予状态
 * 证明不了它就是同发行版配套键盘。指纹读不到判未知，不凭空指控。
 */
fun resolveKeyboardCertVerdict(
    variant: KeyboardVariant,
    installed: Boolean,
    ownFingerprints: Set<String>,
    keyboardFingerprints: Set<String>,
): KeyboardCertVerdict = when {
    !installed -> KeyboardCertVerdict.NOT_INSTALLED
    ownFingerprints.isEmpty() || keyboardFingerprints.isEmpty() ->
        KeyboardCertVerdict.UNKNOWN
    keyboardFingerprints.any { it in ownFingerprints } ->
        KeyboardCertVerdict.SAME_SIGNER
    variant == KeyboardVariant.COMPANION ->
        KeyboardCertVerdict.CERT_MISMATCH
    else -> KeyboardCertVerdict.DIFFERENT_SIGNER
}

/** 单个目标包名的探测结果。[usable] 为真才可绑定，其余已安装项只作明示。 */
data class KeyboardProbe(
    val target: KeyboardTarget,
    val installed: Boolean,
    val permissionGranted: Boolean,
    val sameSigner: Boolean,
    val enabledAsIme: Boolean,
    val activeIme: Boolean,
    val certVerdict: KeyboardCertVerdict = KeyboardCertVerdict.UNKNOWN,
    /** 检出键盘的证书 SHA-256 指纹（公开证书哈希，供状态明示与核对来源）。 */
    val keyboardCertFingerprint: String? = null,
    /** 已装键盘的 versionName（未装为 null），供设置页显示与更新比较。 */
    val installedVersionName: String? = null,
) {
    /** 配套包名证书不符：不绑定、不报可用，状态与错误信封单列明示。 */
    val certMismatch: Boolean
        get() = certVerdict == KeyboardCertVerdict.CERT_MISMATCH

    /** 一律要求同签名：配套版不因包名对上或权限已授予而短路放行。 */
    val usable: Boolean
        get() = installed && permissionGranted && sameSigner && !certMismatch
}

/** 设置页一键引导的下一步动作，由探测结果唯一决定。 */
enum class KeyboardGuideAction {
    /** 未检出任何键盘，或检出的签名不兼容：下载同发行版配套键盘附件。 */
    DOWNLOAD_COMPANION,

    /** 可用但未在系统输入法列表启用：跳系统输入法设置。 */
    OPEN_IME_SETTINGS,

    /** 可用且已启用但不是当前输入法：弹出系统切换面板。 */
    SHOW_IME_PICKER,

    /** 已就绪，无需引导。 */
    NONE,
}

fun resolveKeyboardGuideAction(selected: KeyboardProbe?): KeyboardGuideAction =
    resolveKeyboardGuideAction(selected, foregroundMode = true)

/**
 * 带使用模式的引导判定：后台模式只要求启用、不要求设为默认输入法，
 * 已启用即就绪（连接与设置类可用，文本输入类明确不可用）；前台模式
 * 维持原判定，未设为当前输入法时引导切换。
 */
fun resolveKeyboardGuideAction(
    selected: KeyboardProbe?,
    foregroundMode: Boolean,
): KeyboardGuideAction = when {
    selected == null || !selected.usable -> KeyboardGuideAction.DOWNLOAD_COMPANION
    !selected.enabledAsIme -> KeyboardGuideAction.OPEN_IME_SETTINGS
    foregroundMode && !selected.activeIme -> KeyboardGuideAction.SHOW_IME_PICKER
    else -> KeyboardGuideAction.NONE
}

/** 接口版本协商结论：不匹配时明示该升级哪一边，不静默失败。 */
enum class KeyboardApiVersionVerdict {
    COMPATIBLE,

    /** 键盘侧版本低于本客户端实现：升级键盘。 */
    KEYBOARD_TOO_OLD,

    /** 键盘侧版本高于本客户端实现：升级本应用。 */
    APP_TOO_OLD,
}

fun resolveKeyboardApiVersionVerdict(remoteVersion: Int): KeyboardApiVersionVerdict = when {
    remoteVersion < KeyboardCompanion.MIN_SUPPORTED_API_VERSION ->
        KeyboardApiVersionVerdict.KEYBOARD_TOO_OLD
    remoteVersion > KeyboardCompanion.EXPECTED_API_VERSION ->
        KeyboardApiVersionVerdict.APP_TOO_OLD
    else -> KeyboardApiVersionVerdict.COMPATIBLE
}

/**
 * 键盘侧 getApiInfo 的自述：接口版本、键盘包名与 bind action。
 * 握手时与 getApiVersion 的返回值及绑定目标三方核对，任一对不上都说明
 * 对端方法表与本客户端不一致（transaction code 错位时调用会落到别的
 * 方法上、甚至假成功），必须拒绝使用而不是带病调用 v2 方法。
 */
data class KeyboardApiInfo(
    val apiVersion: Int,
    val packageName: String,
    val bindAction: String,
)

/**
 * 解析 getApiInfo 的 `apiVersion=<n>|package=<pkg>|action=<bind action>`。
 * 形态严格：恰好三段、键名与键盘侧契约逐字一致、无重复键、版本为整数、
 * 包名与 action 非空；任何偏离返回 null，调用方按校验失败明示，
 * 不猜、不补默认值。
 */
fun parseKeyboardApiInfo(raw: String?): KeyboardApiInfo? {
    if (raw.isNullOrBlank()) return null
    val segments = raw.split('|')
    if (segments.size != 3) return null
    val fields = mutableMapOf<String, String>()
    for (segment in segments) {
        val separator = segment.indexOf('=')
        if (separator <= 0) return null
        val key = segment.substring(0, separator)
        val value = segment.substring(separator + 1)
        if (value.isBlank() || fields.put(key, value) != null) return null
    }
    if (fields.keys != setOf("apiVersion", "package", "action")) return null
    val apiVersion = fields.getValue("apiVersion").toIntOrNull() ?: return null
    return KeyboardApiInfo(
        apiVersion = apiVersion,
        packageName = fields.getValue("package"),
        bindAction = fields.getValue("action"),
    )
}

/** getApiInfo 三方核对结论；非 [OK] 一律拒绝握手，不调用 v2 方法。 */
enum class KeyboardApiInfoVerdict {
    OK,

    /** 返回为空或形态对不上契约，无法证明对端方法表一致。 */
    MALFORMED,

    /** 自述版本与 getApiVersion 返回值不一致。 */
    VERSION_MISMATCH,

    /** 自述包名与绑定目标包名不一致。 */
    PACKAGE_MISMATCH,

    /** 自述 bind action 与绑定目标 action 不一致。 */
    ACTION_MISMATCH,
}

/**
 * getApiInfo 核对纯函数：自述版本须等于握手读到的 [remoteVersion]，
 * 自述包名与 action 须逐字等于绑定 [target]。逐项分开判，调用方把
 * 结论写进错误信封 detail，明示是哪一项对不上。
 */
fun resolveKeyboardApiInfoVerdict(
    raw: String?,
    remoteVersion: Int,
    target: KeyboardTarget,
): KeyboardApiInfoVerdict {
    val info = parseKeyboardApiInfo(raw) ?: return KeyboardApiInfoVerdict.MALFORMED
    return when {
        info.apiVersion != remoteVersion -> KeyboardApiInfoVerdict.VERSION_MISMATCH
        info.packageName != target.packageName -> KeyboardApiInfoVerdict.PACKAGE_MISMATCH
        info.bindAction != target.bindAction -> KeyboardApiInfoVerdict.ACTION_MISMATCH
        else -> KeyboardApiInfoVerdict.OK
    }
}

/** 下发给键盘的主题模式，数值与接口契约一致：0=跟随系统，1=浅色，2=深色。 */
enum class KeyboardThemeMode(val value: Int) {
    SYSTEM(0),
    LIGHT(1),
    DARK(2),
}

/**
 * 从同发行版的附件列表里挑配套键盘安装包：文件名含 keyboard 的 apk。
 * 挑不到返回 null，调用方回退到打开发行页，不猜附件名。
 */
fun pickKeyboardCompanionAsset(downloads: List<UpdateDownload>): UpdateDownload? =
    downloads.firstOrNull { asset ->
        val name = asset.name.lowercase()
        name.endsWith(".apk") && "keyboard" in name
    }

/**
 * 由更新检查的接口地址推导发行页地址：
 * `https://api.github.com/repos/<owner>/<repo>/releases/latest`
 * 对应 `https://github.com/<owner>/<repo>/releases/latest`。
 * 形态对不上时原样返回，调用方照常打开，不拼猜测地址。
 */
fun keyboardReleasePageUrl(updateApiUrl: String): String {
    val prefix = "https://api.github.com/repos/"
    if (!updateApiUrl.startsWith(prefix)) return updateApiUrl
    return "https://github.com/" + updateApiUrl.removePrefix(prefix)
}

/** 配套键盘更新检查结论，设置页据此明示，不静默。 */
enum class KeyboardUpdateStatus {
    /** 未检出已装配套键盘（无从比较，引导下载）。 */
    NOT_INSTALLED,

    /** 最新发行版里没有键盘附件，无法判断/下载，明示检查无结果。 */
    NO_ASSET,

    /** 发行版键盘版本高于已装版本，可下载更新。 */
    UPDATE_AVAILABLE,

    /** 已装版本不低于发行版版本。 */
    UP_TO_DATE,
}

/**
 * 一次键盘更新检查的结果：[installedVersion] 为已装 versionName（未装为
 * null），[latestVersion] 为发行版键盘版本（优先取附件名里带的发行版号，
 * 取不到时用 release tag），[asset] 为可下载的键盘附件（没有为 null）。
 */
data class KeyboardUpdateCheck(
    val status: KeyboardUpdateStatus,
    val installedVersion: String?,
    val latestVersion: String,
    val asset: UpdateDownload?,
)

/**
 * 从键盘附件名里取发行版号，如 `Yao-Keyboard-3.0.13-release.apk` 取
 * `3.0.13`。附件名不带可识别版本号时返回 null，调用方回退 release tag，
 * 不猜版本。
 */
fun parseKeyboardAssetVersion(assetName: String): String? =
    KEYBOARD_ASSET_VERSION_REGEX.find(assetName)?.groupValues?.get(1)

private val KEYBOARD_ASSET_VERSION_REGEX =
    Regex("""(?i)keyboard[-_]?v?(\d+\.\d+\.\d+(?:-(?:alpha|beta|rc)\.?\d*)?)""")

/**
 * 键盘更新判定纯函数：已装 versionName 与发行版版本同口径比较（同发行版
 * 出包，键盘 versionName 与 release tag 一致）。未装、发行版无键盘附件、
 * 有新版、已最新四态分开，调用方逐态明示。
 */
fun resolveKeyboardUpdate(
    installedVersion: String?,
    releaseVersion: String,
    downloads: List<UpdateDownload>,
): KeyboardUpdateCheck {
    val asset = pickKeyboardCompanionAsset(downloads)
    val latestVersion = asset?.let { parseKeyboardAssetVersion(it.name) }
        ?: releaseVersion.removePrefix("v")
    val status = when {
        installedVersion.isNullOrBlank() -> KeyboardUpdateStatus.NOT_INSTALLED
        asset == null -> KeyboardUpdateStatus.NO_ASSET
        Version(latestVersion) > Version(installedVersion) ->
            KeyboardUpdateStatus.UPDATE_AVAILABLE
        else -> KeyboardUpdateStatus.UP_TO_DATE
    }
    return KeyboardUpdateCheck(
        status = status,
        installedVersion = installedVersion?.takeIf { it.isNotBlank() },
        latestVersion = latestVersion,
        asset = asset,
    )
}
