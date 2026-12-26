package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.data.log.AppLog

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.io.File

/**
 * 备份加密执行管理器：统一 WebDAV / S3 / 本地备份的加密/解密入口。
 *
 * 数据流：
 * - 备份：任务开始时先冻结本次口令（强制加密走 [requireUsablePassphrase]，
 *   可选加密走 [snapshotOptionalPassword]），prepareBackupFile 产出明文 zip 后
 *   用冻结的口令加密为 `.zip.enc`（保留原始 zip 名 + .enc 后缀，list/过滤按
 *   后缀识别）。打包期间开关或记住口令变化不改变本次任务的加密行为。
 * - 恢复：下载/选定文件 → [maybeDecrypt] → 若为 .enc（magic 识别）则用口令解密回
 *   临时 zip 再交给 restoreFromBackupFile；明文 zip 原样放行。
 *
 * 口令来源：[Settings.backupEncryptionPasswordEnc]（AndroidKeyStore 包裹的"记住口令"）。
 * 启用加密但无可用口令（新设备恢复/用户清除了记住）→ 抛 [BackupMissingPassphraseException]，
 * 由 UI 捕获并弹框要求输入口令后重试。
 */
/**
 * 备份加密已开启，但没有可用的记住口令（从未设置 / 对话框只开了开关未存口令 /
 * KeyStore 密钥丢失导致记住的密文解不开）。调用方应把此异常转成"需输口令"状态，
 * 弹框让用户设置口令后重试，而不是只弹一条 toast 了事。
 */
class BackupMissingPassphraseException :
    IllegalStateException("Backup encryption is on, but no passphrase is stored on this device. Please set a passphrase in \"Backup & Restore → Encryption Settings\" first.")

/**
 * 备份加密未开启（含明文密钥的包因此被拒）。与 [BackupMissingPassphraseException]
 * 分开类型：消息由调用方给本地化文案；UI 据此弹加密设置框（开启并设口令后
 * 自动重试），而不是只弹一条转瞬即逝的 toast——用户错过 toast 时看起来像
 * 点了备份却静默无事发生。
 */
class BackupEncryptionNotEnabledException(message: String) : IllegalStateException(message)

class BackupEncryptionManager(
    private val settingsStore: SettingsStore,
) {
    private fun currentSettings(): Settings = settingsStore.settingsFlow.value

    val isEnabled: Boolean
        get() = currentSettings().backupEncryptionEnabled

    /** 记住的口令明文；未记住 / 密钥丢失返回 null。 */
    val rememberedPassword: String?
        get() {
            val enc = currentSettings().backupEncryptionPasswordEnc
            if (enc.isBlank()) return null
            return BackupPasswordCipher.decrypt(enc)
        }

    /**
     * 本机是否有**可用**的记住口令：密文非空不等于可解（密钥丢失时密文还在、
     * 解密返回 null）。状态展示与重试等待都以此为准，避免显示「已记住」
     * 却在备份时才发现口令不可用。
     */
    val hasUsablePassword: Boolean
        get() = rememberedPassword != null

    /**
     * 含明文密钥的备份包前置校验（WebDAV / S3 / 迁移包共用同一入口）：
     * - 未开启加密：抛 [BackupEncryptionNotEnabledException]，消息为调用方给的
     *   [notEnabledMessage]（提示先开启加密），UI 据此弹加密设置框；
     * - 已开启但无可用口令：抛 [BackupMissingPassphraseException]，
     *   调用方据此弹框让用户设置口令后重试；
     * - 已开启且口令可用：返回本次任务冻结使用的口令，调用方打包后必须用
     *   [encryptRequired] 以该口令加密，不得再读当前开关决定是否加密。
     */
    fun requireUsablePassphrase(notEnabledMessage: String): String {
        if (!isEnabled) throw BackupEncryptionNotEnabledException(notEnabledMessage)
        return rememberedPassword ?: throw BackupMissingPassphraseException()
    }

    /**
     * 可选加密入口的口令快照：开关开启时返回记住口令（无可用口令抛
     * [BackupMissingPassphraseException]），关闭时返回 null 表示本次不加密。
     * 打包前调用并把结果交给 [encryptWithSnapshot]，打包期间的开关变化
     * 不改变本次产物是否加密。
     */
    fun snapshotOptionalPassword(): String? {
        if (!isEnabled) return null
        return rememberedPassword ?: throw BackupMissingPassphraseException()
    }

    /**
     * 强制加密：无条件用 [password] 加密 [plainZip]，不读当前开关。
     * @return 新 .enc 文件（与 [plainZip] 同目录）。
     */
    fun encryptRequired(plainZip: File, password: String): File {
        require(password.isNotBlank()) { "Backup passphrase must not be blank" }
        AppLog.i("BackupEnc", "encryptRequired: ${plainZip.name}")
        val encFile = File(plainZip.parentFile, plainZip.name + ".enc")
        BackupCrypto.encryptFile(plainZip, encFile, password)
        return encFile
    }

    /**
     * 按打包前冻结的快照加密：[password] 非空强制加密，为空原样返回明文。
     * @return 待上传/落盘文件（加密时为新 .enc 文件；否则原 [plainZip]）。
     */
    fun encryptWithSnapshot(plainZip: File, password: String?): File =
        if (password == null) plainZip else encryptRequired(plainZip, password)

    /**
     * 恢复侧：判断文件是否加密容器，是则用 [password]（或记住的口令）解密。
     * @return 可交给 restoreFromBackupFile 的明文 zip（临时文件，调用方负责删除）。
     * @throws IllegalArgumentException 口令错误 / 文件损坏。
     * @throws IllegalStateException 加密文件但无口令可用。
     */
    fun maybeDecrypt(backupFile: File, password: String? = null): File {
        AppLog.i("BackupEnc", "maybeDecrypt: ${backupFile.name}")
        if (!BackupCrypto.isEncrypted(backupFile)) {
            // 既非加密容器又非 zip：不是备份文件。没有这道门禁，restoreFromBackupFile
            // 会把 0 条目当成功，坏魔数文件静默假成功。
            if (!BackupCrypto.isZipArchive(backupFile)) {
                throw BackupCorruptException("Not a backup file: neither an encrypted backup nor a zip archive")
            }
            return backupFile
        }
        val pwd = password ?: rememberedPassword
            ?: throw IllegalStateException("The backup file is encrypted; a passphrase is required to restore it.")
        val plainFile = File(
            backupFile.parentFile,
            backupFile.name.removeSuffix(".enc") + ".plain-${java.util.UUID.randomUUID()}",
        )
        BackupCrypto.decryptFile(backupFile, plainFile, pwd)
        return plainFile
    }
}
