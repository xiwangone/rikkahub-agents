package me.rerere.workspace.ssh

// 远程（SSH）工作区后台任务：纯 shell 命令拼装与输出解析，不触网络、不触 Android。
//
// 执行模型沿用 requireBackgroundShell 报错里给出的绕法：远端跑 detached 进程，
// pid 与日志落文件；App 侧只记一条定位记录（[RemoteBackgroundTask]），状态查询
// 时用一条 exec 探活 + 读退出码 + tail 日志。
//
// 约束（写死在拼装里，调用方不再重复判断）：
// - 只支持 POSIX 远端；Windows 远端由调用方先拦（见 RemoteBackgroundTasks）。
// - detached 进程由 setsid 起新会话（进程组 id == pid），杀时按组杀，子树一起收；
//   setsid 不可用（如 macOS）时退回 plain nohup，杀时先按组杀、失败再按单 pid 杀。
// - 启动必须在同一次 exec 里确认 pid（pidfile 落盘后读回）：拿不到 pid 就当启动
//   失败，绝不留一条没有 pid 的记录——否则那条记录永远查不到状态。

/** 远端任务文件所在目录名（工作区目录下的隐藏目录，用户文件列表里不打扰）。 */
const val REMOTE_BG_DIR_NAME = ".rikkahub-bg"

/** 单次状态查询从远端日志取回的最大字节数（与本地 TailBuffer 的 32KB 同口径）。 */
const val REMOTE_BG_LOG_TAIL_BYTES = 4 * 1024

/** 单个工作区同时运行的后台任务上限（与本地 MAX_BG_PROCESSES 同口径）。 */
const val REMOTE_BG_MAX_RUNNING = 5

/** 单个工作区保留的后台任务记录数上限（含已退出的），超出后淘汰最旧的已退出记录。 */
const val REMOTE_BG_MAX_ENTRIES = 16

/** 远端后台任务日志文件上限：超限后只留截断标记，继续排空输出不落盘。 */
const val REMOTE_BG_LOG_MAX_BYTES = 8 * 1024 * 1024

/**
 * 远端后台任务的 App 侧记录：只存定位信息，不存输出；输出每次查询时从远端日志现取。
 * 记录持久化后（见 RemoteBackgroundTaskStore）App 重启、断线重连仍可凭 pid 与日志
 * 路径认领任务；记录本身不含进程句柄，存活状态一律以远端探活为准。
 */
data class RemoteBackgroundTask(
    val id: String,
    val workspaceId: String,
    val command: String,
    val cwd: String,
    /** 远端进程 pid；记录创建时必已确认（pidfile 落盘），不存 null。 */
    val pid: Int,
    val logPath: String,
    val pidPath: String,
    val exitPath: String,
    val startedAtMillis: Long,
)

/** 远端后台任务文件布局：pid / 退出码 / 日志三文件与任务 id 同名目录。 */
fun remoteBgTaskDir(workspaceDir: String, taskId: String): String =
    "$workspaceDir/$REMOTE_BG_DIR_NAME/$taskId"

/** POSIX shell 单引号转义（与 WorkspaceShellRunner 的同名实现同算法；此处单列一份， */
/** 使本文件不依赖 Android/其他模块，可由 kotlinc 直接编单测）。 */
private fun String.bgShellQuote(): String =
    "'" + replace("'", "'\"'\"'") + "'"

/**
 * 远端日志过滤器读的环境变量：逗号分隔的 `环境变量名=引用名` 列表（只有名字，不含值）。
 * App 侧由 WorkspaceToolsHelpers.envWithSecretKeyNames 拼进 env；过滤器在远端进程内
 * 按名字从 ENVIRON 取值替换，值本身从不经过命令行或日志。
 */
const val REMOTE_SECRET_KEYS_VAR = "RIKKA_SECRET_KEYS"

/** 与 App 侧 INJECTED_SECRET_MIN_LEN / INJECTED_FIELD_MIN_LEN 同口径的默认值。 */
const val REMOTE_BG_SECRET_MIN_LEN = 4
const val REMOTE_BG_FIELD_MIN_LEN = 8

/**
 * 日志过滤器（POSIX awk，busybox / mawk / gawk / BSD awk 均可）：
 * - 读 [REMOTE_SECRET_KEYS_VAR]，按名字从 ENVIRON 取值，替换成 `[masked:$$引用名]`
 *   （与 App 侧 injectedSecretPlaceholder 同形）；
 * - 同时替换原值与去首尾空白后的值；多行值（如私钥）再按行逐行替换；
 * - 主值短于 MIN、`名字.字段` 短于 FMIN 的不替换（与 App 侧同口径，防误伤）；
 * - 长值优先，避免短值先吃掉长值的一部分；
 * - 每行 fflush，状态查询 tail 时不被 awk 的块缓冲拖住。
 * 替换用 index/substr 做字面匹配，不走正则（值里的 `.` `*` 等不会被当元字符）。
 */
internal const val REMOTE_BG_MASK_AWK = """
function trim(s) { sub(/^[ \t\r\n]+/, "", s); sub(/[ \t\r\n]+$/, "", s); return s }
function add(v, p, min,    i) {
  if (length(v) < min) return
  for (i = 1; i <= n; i++) if (vals[i] == v) return
  n++; vals[n] = v; phs[n] = p
}
function repl(s, v, p,    out, i) {
  out = ""
  while ((i = index(s, v)) > 0) { out = out substr(s, 1, i - 1) p; s = substr(s, i + length(v)) }
  return out s
}
BEGIN {
  n = 0
  m = split(ENVIRON["RIKKA_SECRET_KEYS"], ents, ",")
  for (i = 1; i <= m; i++) {
    e = ents[i]; eq = index(e, "=")
    if (eq > 0) { name = substr(e, 1, eq - 1); ref = substr(e, eq + 1) } else { name = e; ref = e }
    if (name == "" || !(name in ENVIRON)) continue
    v = ENVIRON[name]
    min = (index(ref, ".") > 0) ? FMIN : MIN
    ph = "[masked:$$" ref "]"
    add(v, ph, min); add(trim(v), ph, min)
    if (index(v, "\n") > 0) { k = split(v, ls, "\n"); for (j = 1; j <= k; j++) add(trim(ls[j]), ph, min) }
  }
  for (i = 1; i <= n; i++) for (j = i + 1; j <= n; j++) if (length(vals[j]) > length(vals[i])) {
    t = vals[i]; vals[i] = vals[j]; vals[j] = t; t = phs[i]; phs[i] = phs[j]; phs[j] = t
  }
}
{ line = $0; for (i = 1; i <= n; i++) line = repl(line, vals[i], phs[i]); print line; fflush() }
"""

/**
 * 启动命令（一次 exec 内完成）：预检 awk → 建任务目录 → 预建 0600 空日志 →
 * detached 起进程 → 等 pidfile 落盘（最多 2 秒）→ 打印 pid。标准输出最后一行
 * 即 pid；拿不到 pid 时输出为空。
 *
 * 内层 `sh -c` 不 exec：它先把自己的 pid 写进 pidfile，再以管道跑
 * `{ 用户命令; 写退出码; } 2>&1 | awk 过滤器 >> log`——
 * - pidfile 的 pid 是 setsid 起的会话组长，命令与 awk 都在这个组里，按组杀一起收；
 *   内层 shell 等管道结束才退出，`kill -0` 探活在命令整个生命周期内有效；
 * - 退出码在管道左侧写，记的是用户命令的 `$?`，不是 awk 的；用户命令单独包一层
 *   子 shell，命令里的 `exit N` 只退出子 shell，退出码照样落盘；
 * - 用户命令前后用换行而非 `;` 衔接，命令以 `&` 结尾时不会拼出 `&;` 语法错误；
 * - 日志在写盘前已按注入值脱敏（见 [REMOTE_BG_MASK_AWK]），文件本身是干净的；
 *   过滤器与限流器每行 fflush，mawk 时两者都加 `-W interactive`（行缓冲读、无缓冲写；
 *   只给过滤器加不够，限流器读管道同样会块缓冲攒住日志），
 *   长任务的日志在运行中就能 tail 到，被杀时缓冲里的行也不丢；
 * - 脱离作业的 stdout/stderr 追加进同一份日志（`>> log`），内层 shell 自身的
 *   报错（如用户命令语法错误）也在里面；重定向到日志文件不占 SSH 通道，
 *   启动 exec 不会被后台任务拖住。日志用追加写，避免与过滤器的截断竞态。
 *
 * 脱敏失败绝不静默：awk 不存在时直接退出 1，在启动 stdout 上留
 * `BG_LAUNCH=AWK_MISSING`（stderr 同一份），不启动、不写明文日志；awk 存在但
 * 过滤器跑不起来时同理留 `BG_LAUNCH=AWK_FILTER_FAILED`。调用方
 * `parseLaunchedPid` 认不出标记行即当启动失败。两道预检都在 `mkdir` 之前，
 * awk 缺失时连任务目录都不建。
 *
 * 日志文件预建 0600：`(umask 077; : > log)` 只影响本次建文件，绝不在启动命令
 * 里裸写 `umask 077`（会改掉用户命令自己创建文件的权限）；之后的 `>> log`
 * 追加复用已存在文件，不改 mode。0600 只防同机其他用户，root 与同 UID 仍能读。
 */
fun buildLaunchCommand(
    taskDir: String,
    pidPath: String,
    exitPath: String,
    logPath: String,
    command: String,
    secretMinLen: Int = REMOTE_BG_SECRET_MIN_LEN,
    fieldMinLen: Int = REMOTE_BG_FIELD_MIN_LEN,
): String {
    val filter = "awk \"\$@\" -v MIN=$secretMinLen -v FMIN=$fieldMinLen ${REMOTE_BG_MASK_AWK.bgShellQuote()}"
    // 预检不能带 "$@"：本命令是通过 `sh -c '<脚本>' rikkahub <envFile> <cwd> <cmd>` 跑的，
    // 位置参数不为空时 awk 会把第一个参数当成程序名，预检永远失败（BG_LAUNCH=AWK_FILTER_FAILED）。
    val probeFilter = "awk -v MIN=$secretMinLen -v FMIN=$fieldMinLen ${REMOTE_BG_MASK_AWK.bgShellQuote()}"
    // mawk（Debian/Ubuntu 的默认 awk）读管道时要攒满整块缓冲才处理，fflush 管不到输入侧：
    // 命令输出慢时日志会长时间空着、被杀时缓冲里的行直接丢。只对 mawk 加 -W interactive
    // （行缓冲读、无缓冲写）；gawk / busybox / BSD awk 读管道本就按到达即处理，且不认这个选项。
    val awkOpts = "case \"\$(awk -W version 2>&1)\" in *mawk*) set -- -W interactive ;; *) set -- ;; esac\n"
    val identityPath = pidPath.removeSuffix("/pid") + "/identity"
    val limiter = "awk \"\$@\" -v MAX=$REMOTE_BG_LOG_MAX_BYTES " +
        "'{ n += length(\$0) + 1; if (n <= MAX) print; " +
        "else if (!marked) { print \"[log truncated at $REMOTE_BG_LOG_MAX_BYTES bytes]\"; marked = 1 } fflush() }'"
    val inner = "echo \$\$ > ${pidPath.bgShellQuote()}\n" +
        "sed -n 's/^.*) //p' /proc/\$\$/stat 2>/dev/null | awk '{print \$20}' > ${identityPath.bgShellQuote()} 2>/dev/null || true\n" +
        awkOpts +
        "{ (\n$command\n); echo \$? > ${exitPath.bgShellQuote()}; } 2>&1 | $filter | $limiter >> ${logPath.bgShellQuote()}"
    return "command -v awk >/dev/null 2>&1 || " +
        "{ echo 'BG_LAUNCH=AWK_MISSING'; echo 'BG_LAUNCH=AWK_MISSING' >&2; exit 1; } && " +
        "printf '' | $probeFilter >/dev/null 2>&1 || " +
        "{ echo 'BG_LAUNCH=AWK_FILTER_FAILED'; echo 'BG_LAUNCH=AWK_FILTER_FAILED' >&2; exit 1; } && " +
        "mkdir -p -- ${taskDir.bgShellQuote()} && " +
        "(umask 077; : > ${logPath.bgShellQuote()}) && " +
        "DETACH=nohup; command -v setsid >/dev/null 2>&1 && DETACH='setsid nohup'; " +
        "\$DETACH sh -c ${inner.bgShellQuote()} >> ${logPath.bgShellQuote()} 2>&1 </dev/null & " +
        "for i in 1 2 3 4 5 6 7 8 9 10; do [ -s ${pidPath.bgShellQuote()} ] && break; sleep 0.2; done; " +
        "cat ${pidPath.bgShellQuote()}"
}

/** 启动输出解析：最后一行非空行是 pid；拿不到返回 null（调用方当启动失败）。 */
fun parseLaunchedPid(stdout: String): Int? =
    stdout.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }?.toIntOrNull()

/** 单次状态探活的输出解析结果。 */
data class RemoteTaskProbe(
    val running: Boolean,
    val exitCode: Int?,
    val logTail: String,
    /** 远端日志文件总字节数（wc -c）；-1 表示读不到（文件已被清掉）。 */
    val logSizeBytes: Long,
)

/**
 * 多任务状态查询命令：每个任务一段，以任务 id 打头的起止标记分隔；段内先探活
 * 再读退出码、tail 日志。标记只认行首整行匹配——登录 shell 的欢迎信息打到同
 * 一 stdout 时，只有标记之间的字段才是本次探活的结果（与 parseShellEntries
 * 同口径；日志正文本身含标记行是已知小概率误判，见 parseStatusOutput）。
 */
fun buildStatusCommand(tasks: List<RemoteBackgroundTask>): String {
    // Blocks are newline-separated: joining brace groups with a space is a
    // shell syntax error, which used to make every multi-task probe fail.
    return tasks.joinToString("\n") { task ->
        val identityPath = task.pidPath.removeSuffix("/pid") + "/identity"
        // Resolve the pid from the record, falling back to the pidfile (a
        // record persisted before launch confirms the pid has pid=0). A task
        // counts as running only when the exit marker is absent, the pid is
        // alive, and the recorded process start identity still matches, so a
        // reused pid is reported exited instead of running.
        "{ echo '__RIKKAHUB_BG_TASK_BEGIN__ ${task.id}'; " +
            "BG_PID=${task.pid}; " +
            "if [ \"\$BG_PID\" -le 0 ] 2>/dev/null; then BG_PID=\$(cat ${task.pidPath.bgShellQuote()} 2>/dev/null); fi; " +
            "case \"\$BG_PID\" in ''|*[!0-9]*) BG_PID=0 ;; esac; " +
            "if [ -s ${task.exitPath.bgShellQuote()} ]; then echo 'BG_STATUS=EXITED'; " +
            "elif [ \"\$BG_PID\" -le 0 ]; then echo 'BG_STATUS=EXITED'; " +
            "elif [ -s ${identityPath.bgShellQuote()} ] && [ -r \"/proc/\$BG_PID/stat\" ] && " +
            "[ \"\$(sed -n 's/^.*) //p' \"/proc/\$BG_PID/stat\" 2>/dev/null | awk '{print \$20}')\" != \"\$(cat ${identityPath.bgShellQuote()} 2>/dev/null)\" ]; " +
            "then echo 'BG_STATUS=EXITED'; " +
            "elif kill -0 \"\$BG_PID\" 2>/dev/null; then echo 'BG_STATUS=RUNNING'; " +
            "else echo 'BG_STATUS=EXITED'; fi; " +
            "echo \"BG_EXITCODE=\$(cat ${task.exitPath.bgShellQuote()} 2>/dev/null)\"; " +
            "echo \"BG_LOGSIZE=\$(wc -c < ${task.logPath.bgShellQuote()} 2>/dev/null | tr -d ' ')\"; " +
            "echo '__RIKKAHUB_BG_LOG_BEGIN__'; " +
            "tail -c $REMOTE_BG_LOG_TAIL_BYTES ${task.logPath.bgShellQuote()} 2>/dev/null; " +
            "echo '__RIKKAHUB_BG_LOG_END__'; " +
            "echo '__RIKKAHUB_BG_TASK_END__'; }"
    }
}

/**
 * 状态输出解析：按任务 id 分段；缺段（任务文件已被外部清掉）时该任务不在结果里，
 * 调用方按“已退出、无日志”处理。`BG_EXITCODE=` 为空表示进程仍在跑或退出码文件
 * 尚未落盘；日志段原样返回（尾部截断由远端 tail -c 控制）。
 */
fun parseStatusOutput(stdout: String): Map<String, RemoteTaskProbe> {
    val result = mutableMapOf<String, RemoteTaskProbe>()
    var currentId: String? = null
    var running: Boolean? = null
    var exitCode: Int? = null
    var logSizeBytes: Long = -1
    var inLog = false
    val log = StringBuilder()
    fun flush() {
        val id = currentId ?: return
        val isRunning = running ?: false
        result[id] = RemoteTaskProbe(
            running = isRunning,
            exitCode = if (isRunning) null else exitCode,
            logTail = log.toString(),
            logSizeBytes = logSizeBytes,
        )
    }
    for (rawLine in stdout.lineSequence()) {
        val line = rawLine.trimEnd('\r')
        when {
            line.startsWith("__RIKKAHUB_BG_TASK_BEGIN__ ") -> {
                flush()
                // 空 id 段不建条目：按 id 查表永远查不到空键，只会留幽灵条目。
                currentId = line.removePrefix("__RIKKAHUB_BG_TASK_BEGIN__ ").trim()
                    .takeIf { it.isNotEmpty() }
                running = null
                exitCode = null
                logSizeBytes = -1
                inLog = false
                log.clear()
            }
            line == "__RIKKAHUB_BG_TASK_END__" -> {
                flush()
                currentId = null
            }
            currentId == null -> {
                // 段外输出（登录欢迎信息等）直接忽略。
            }
            line == "__RIKKAHUB_BG_LOG_BEGIN__" -> inLog = true
            line == "__RIKKAHUB_BG_LOG_END__" -> inLog = false
            inLog -> log.appendLine(line)
            line == "BG_STATUS=RUNNING" -> running = true
            line == "BG_STATUS=EXITED" -> running = false
            line.startsWith("BG_EXITCODE=") -> {
                exitCode = line.removePrefix("BG_EXITCODE=").trim().toIntOrNull()
            }
            line.startsWith("BG_LOGSIZE=") -> {
                logSizeBytes = line.removePrefix("BG_LOGSIZE=").trim().toLongOrNull() ?: -1
            }
        }
    }
    flush()
    return result
}

/**
 * 杀进程命令：先按进程组 TERM（setsid 起的新会话组 id == pid），1 秒后仍活着
 * 再按组 KILL；按组杀失败（如退回 nohup 的宿主）时各退回单 pid。成功只认
 * `kill -0` 已探不到；最后按需删任务目录（日志随记录一起走，见调用方）。
 */
fun buildKillCommand(pid: Int, taskDir: String?): String {
    val cleanup = if (taskDir != null) " rm -rf -- ${taskDir.bgShellQuote()};" else ""
    val pidPath = taskDir?.let { "$it/pid" }
    val exitPath = taskDir?.let { "$it/exit" }
    val identityPath = taskDir?.let { "$it/identity" }
    // Resolve the pid (record, else pidfile), then refuse to signal when the
    // task already exited or the pid now belongs to a different process
    // (start-identity mismatch): both report STALE/OK and only clean up.
    // Group signalling only when the pid is its process-group leader.
    return "BG_PID=$pid; " +
        (if (pidPath != null) {
            "if [ \"\$BG_PID\" -le 0 ] 2>/dev/null; then BG_PID=\$(cat ${pidPath.bgShellQuote()} 2>/dev/null); fi; "
        } else {
            ""
        }) +
        "case \"\$BG_PID\" in ''|*[!0-9]*) BG_PID=0 ;; esac; " +
        (if (exitPath != null) {
            "if [ -s ${exitPath.bgShellQuote()} ]; then echo 'BG_KILL=OK';$cleanup exit 0; fi; "
        } else {
            ""
        }) +
        "if [ \"\$BG_PID\" -le 0 ] || ! kill -0 \"\$BG_PID\" 2>/dev/null; then echo 'BG_KILL=OK';$cleanup exit 0; fi; " +
        (if (identityPath != null) {
            "if [ -s ${identityPath.bgShellQuote()} ] && [ -r \"/proc/\$BG_PID/stat\" ] && " +
                "[ \"\$(sed -n 's/^.*) //p' \"/proc/\$BG_PID/stat\" 2>/dev/null | awk '{print \$20}')\" != \"\$(cat ${identityPath.bgShellQuote()} 2>/dev/null)\" ]; " +
                "then echo 'BG_KILL=STALE';$cleanup exit 0; fi; "
        } else {
            ""
        }) +
        "BG_PGID=\$(ps -o pgid= -p \"\$BG_PID\" 2>/dev/null | tr -d ' '); " +
        "if [ \"\$BG_PGID\" = \"\$BG_PID\" ]; then kill -TERM -\"\$BG_PID\" 2>/dev/null; else kill -TERM \"\$BG_PID\" 2>/dev/null; fi; sleep 1; " +
        "if kill -0 \"\$BG_PID\" 2>/dev/null; then " +
        "if [ \"\$BG_PGID\" = \"\$BG_PID\" ]; then kill -KILL -\"\$BG_PID\" 2>/dev/null; else kill -KILL \"\$BG_PID\" 2>/dev/null; fi; sleep 1; fi; " +
        "if kill -0 \"\$BG_PID\" 2>/dev/null; then echo 'BG_KILL=FAILED'; " +
        "else echo 'BG_KILL=OK';$cleanup fi"
}

/** 杀进程输出解析：OK（已终止/已退出）与 STALE（pid 已复用、未发信号）都算可清理记录。 */
fun parseKillOutput(stdout: String): Boolean =
    stdout.lineSequence().any { it.trim() == "BG_KILL=OK" || it.trim() == "BG_KILL=STALE" }

/**
 * 淘汰清理命令：删一批已淘汰任务的远端目录。`rm -rf` 幂等——目录已被 kill 或
 * 外部清掉时也不报错；路径单引号转义，与 [buildKillCommand] 同口径。
 * 只删 [REMOTE_BG_DIR_NAME] 下的单段 id 目录（脏记录的 id 含 `/` 或 `..` 时
 * 绝不能把 `rm -rf` 指到别处）；没有可删的目录时返回 `true`（调用方直接执行，
 * 不用再分有没有清理命令两条路）。
 * 调用方 best-effort 执行，失败只记日志、不阻断 list() 返回。
 */
fun buildEvictCleanupCommand(taskDirs: List<String>): String {
    val safe = taskDirs.filter { dir ->
        val marker = "/$REMOTE_BG_DIR_NAME/"
        val idx = dir.indexOf(marker)
        idx >= 0 && dir.substring(idx + marker.length).let {
            it.isNotEmpty() && '/' !in it && it != ".." && it != "."
        }
    }.distinct()
    if (safe.isEmpty()) return "true"
    return "rm -rf -- " + safe.joinToString(" ") { it.bgShellQuote() }
}

/**
 * 记录淘汰（纯函数，与本地 WorkspaceBackgroundProcesses.evictOldestExited 同口径）：
 * 超出上限时只淘汰已退出的记录、按开始时间从旧到新；运行中的记录永不淘汰。
 * [runningIds] 是本次探活后仍在跑的任务 id 集合。
 */
fun evictOldestExited(
    tasks: List<RemoteBackgroundTask>,
    runningIds: Set<String>,
    maxEntries: Int = REMOTE_BG_MAX_ENTRIES,
): List<RemoteBackgroundTask> {
    val overflow = tasks.size - maxEntries
    if (overflow <= 0) return tasks
    val toEvict = tasks
        .filter { it.id !in runningIds }
        .sortedBy { it.startedAtMillis }
        .take(overflow)
        .map { it.id }
        .toSet()
    if (toEvict.isEmpty()) return tasks
    return tasks.filter { it.id !in toEvict }
}
