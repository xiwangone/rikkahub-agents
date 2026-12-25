package me.rerere.rikkahub.di

import android.content.Context
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.repository.MediaCreationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.GenMediaRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.RemoteBackgroundTasks
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.preferences.RemoteBackgroundTaskStore
import me.rerere.rikkahub.data.repository.TranslationHistoryRepository
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.workspace.WorkspaceMountSwitch
import me.rerere.workspace.OptionalMounts
import me.rerere.workspace.ChrootShellRunner
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.ShellDnsConfig
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellBackend
import me.rerere.workspace.ssh.SshConnectionPool
import org.koin.dsl.module
import org.koin.dsl.onClose
import java.io.File

val repositoryModule =
    module {
        single {
            ConversationRepository(get(), get(), get(), get(), get(), get())
        }

        single {
            TranslationHistoryRepository(get(), get())
        }
        single {
            FolderRepository(get(), get())
        }

        single {
            MemoryRepository(get())
        }

        single {
            GenMediaRepository(get())
        }
        single { MediaCreationRepository(context = get(), database = get(), dao = get(), json = get()) }

        single {
            FilesRepository(get())
        }

        single {
            FavoriteRepository(get())
        }

        single {
            // 冷启动即读持久化后端：内存桥在没人显式写入前必须能反映设置项，
            // 否则「开关显示已开、实际跑 proot」的静默回退会一直存在。
            val settingsStore: SettingsStore = get()
            WorkspaceMountSwitch(
                persistedBackend = {
                    val s = settingsStore.settingsFlow.value
                    WorkspaceShellBackend.fromPreference(
                        rawBackend = s.workspaceShellBackend.name,
                        legacyChrootEnabled = s.workspaceChrootEnabled,
                    )
                },
                persistedDnsServers = {
                    val s = settingsStore.settingsFlow.value
                    ShellDnsConfig.effectiveServers(
                        s.shellDnsMode,
                        s.shellDnsServers.joinToString("\n"),
                    )
                },
            )
        }

        single {
            val context: Context = get()
            val mountSwitch: WorkspaceMountSwitch = get()
            WorkspaceManager(
                baseDir = File(context.filesDir, "workspaces"),
                shellRunner =
                    ProotShellRunner(
                        nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
                    ),
                chrootRunner = chrootShellRunnerOf(context),
                backend = { mountSwitch.backend },
                dnsServers = { mountSwitch.effectiveDnsServers() },
                // 同一份挂载表既用于 PRoot 的 -b 参数, 也用于文件工具的路径解析和写入免审批目录, 避免两处漂移
                bindMounts =
                    listOf(
                        WorkspaceBindMount(
                            source = File(context.filesDir, FileFolders.SKILLS).apply { mkdirs() },
                            target = "/skills",
                            // 技能目录由 AI 自己维护, 写入不额外追问
                            writable = true,
                        ),
                        WorkspaceBindMount(
                            source = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() },
                            target = "/tool_outputs",
                        ),
                        WorkspaceBindMount(
                            source = File(context.filesDir, FileFolders.UPLOAD).apply { mkdirs() },
                            target = "/upload",
                        ),
                        // App 私有数据直通：沙箱内直接访问 App 数据库/配置（分析用）
                        WorkspaceBindMount(
                            source = File(context.filesDir, "databases"),
                            target = "/workspace/app-databases",
                        ),
                        WorkspaceBindMount(
                            source = File(context.filesDir, "shared_prefs"),
                            target = "/workspace/app-shared-prefs",
                        ),
                        // 跨工作区共享目录（常开，AI 可自由读写）
                        WorkspaceBindMount(
                            source = File(context.filesDir, "shared").apply { mkdirs() },
                            target = "/mnt/shared",
                        ),
                    ),
                // 可选挂载：手机存储 → /sdcard，默认关，由用户在详情页开关（写仍走审批白名单）
                optionalMounts =
                    OptionalMounts(
                        mounts =
                            mapOf(
                                "sdcard" to
                                    WorkspaceBindMount(
                                        source = File("/storage/emulated/0"),
                                        target = "/sdcard",
                                    ),
                            ),
                        enabled = {
                            if (mountSwitch.sdcardEnabled) setOf("sdcard") else emptySet()
                        },
                        // 可选挂载访问留痕：AI 碰手机存储的每个路径都记一条（diagnostics kind=logs 可查）
                        onAccess = { target, path ->
                            AppLog.i("WorkspaceSdcard", "access $target: $path")
                        },
                    ),
            )
        }

        single {
            RootfsInstaller(get())
        }

        single {
            // 空闲连接由池内的清扫线程关掉, App 退出时随 Koin 释放
            SshConnectionPool()
        } onClose { it?.close() }

        single {
            RemoteBackgroundTaskStore(get())
        }

        single {
            RemoteBackgroundTasks(get())
        }

        single {
            WorkspaceRepository(get(), get(), get(), get(), get(), get(), get(), get())
        }

        single {
            FilesManager(get(), get(), get())
        }

        single {
            ChatDraftStore(get(), get())
        }

        single {
            SkillManager(get(), get())
        }

        // Phase 19E: skill store sources + remote catalog fetching
        single {
            me.rerere.rikkahub.skills.SkillStoreSourceStore(get())
        }

        single {
            me.rerere.rikkahub.skills.RemoteCatalogFetcher(get())
        }
    }

/**
 * chroot 脚本从 assets 释放到 filesDir/chroot；返回 null = 后端不可用（回退 proot）。
 *
 * ⚠ 释放判据是**内容比对**，不是"文件是否存在"：早期实现用 `!target.exists()` 跳过，
 * 结果脚本修了 bug 之后**已安装的用户永远用旧脚本**（排查 chroot 时发现）。
 * 现在 assets 内容一变就覆盖；覆盖与失败都留日志，不静默。
 */
private fun chrootShellRunnerOf(context: Context): ChrootShellRunner? {
    val dir = File(context.filesDir, "chroot").apply { mkdirs() }
    for (name in listOf("chroot-run.sh", "chroot-probe.sh")) {
        val target = File(dir, name)
        // 本地覆盖：同目录的 <name>.local 存在时优先用它，asset 不再覆盖它。
        // 不加 UI 开关：能写 files/chroot 的只有 root / adb / App 自身，本来就能执行任意命令，
        // 加开关只是形式；用日志留痕即可（排查/热修时不用每次装包重放）。
        val override = File(dir, "$name.local")
        if (override.isFile && override.length() > 0) {
            AppLog.w("Workspace", "chroot script uses local override: ${override.name}")
            override.setExecutable(true, false)
            continue
        }
        val bytes =
            runCatching {
                context.assets.open("chroot/$name").use { it.readBytes() }
            }.getOrElse { e ->
                AppLog.w("Workspace", "chroot asset missing: $name -> fall back to proot", e)
                return null
            }
        val unchanged =
            target.isFile &&
                target.length() == bytes.size.toLong() &&
                runCatching { target.readBytes().contentEquals(bytes) }.getOrDefault(false)
        if (!unchanged) {
            val written =
                runCatching {
                    val tmp = File(dir, "$name.tmp-${java.util.UUID.randomUUID()}")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(target)) {
                        target.delete()
                        tmp.renameTo(target)
                    }
                }.isSuccess
            if (!written && !target.isFile) {
                AppLog.w("Workspace", "chroot script unpack failed: $name -> fall back to proot")
                return null
            }
            AppLog.i("Workspace", "chroot script refreshed: $name (${bytes.size} bytes)")
        }
        target.setExecutable(true, false)
    }
    AppLog.i("Workspace", "chroot runner ready: scripts unpacked (S1 branch A/B/C probe enabled)")
    val runScript = File(dir, "chroot-run.sh")
    val probeScript = File(dir, "chroot-probe.sh")
    return ChrootShellRunner(
        scriptFile = File(dir, "chroot-run.sh.local").takeIf { it.isFile && it.length() > 0 } ?: runScript,
        probeFile = File(dir, "chroot-probe.sh.local").takeIf { it.isFile && it.length() > 0 } ?: probeScript,
    )
}
