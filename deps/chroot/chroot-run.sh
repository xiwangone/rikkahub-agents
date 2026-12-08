#!/system/bin/sh
# chroot runtime helper (Branch A) — private mount namespace + true mounts + chroot.
# Runs under `su -c` on rooted Android devices.
#
# Usage: su -c 'sh chroot-run.sh <rootfs_dir> <command...>'
#   chroot-run.sh <dir> shell          → interactive shell inside chroot (private mount ns)
#   chroot-run.sh <dir> exec <cmd...>  → run one command inside chroot (private mount ns)
#   chroot-run.sh <dir> prepare        → one-time rootfs DNS/PATH setup + mount check
#   chroot-run.sh <dir> unmount        → fallback recursive unmount & .chroot-* cleanup
#
# Architecture & safety guarantees (2026-11-08 Branch A):
#   1. Private mount namespace: enters `unshare -m` and immediately sets
#      `mount --make-rprivate /` (toybox 0.8.9 unshare lacks `--propagation`).
#      When the command/shell exits, the kernel destroys the mount namespace
#      automatically — leaving 0 mount entries in the host `/proc/mounts`.
#   2. No `/proc/mounts` string-matching to skip mounts: `/data/user/0` vs `/data/data`
#      path aliases and proot visibility cause false positives. Fresh mounts are
#      performed inside each isolated mount namespace, backed by an EXIT/INT/TERM trap.
#   3. Non-destructive switching: rootfs (`<workspace>/linux`) and workspace files
#      (`<workspace>/files`) are shared with proot without altering existing files or
#      leaving `.chroot-*` state markers behind.
#   4. Namespace identity is verified, not self-reported: `_CHROOT_IN_NS` 只是环境变量，
#      上游一旦设过它，脚本会以为已在私有 ns 里而直接在宿主命名空间挂载；进入后按
#      `/proc/self/ns/mnt` 与 `/proc/1/ns/mnt` 标识做事实校验，不匹配就拒挂。
#   5. Exit-time unmount is ordered by mount depth and serial: 父子挂载点并行卸载会让
#      父挂载点先走 EBUSY → `umount -l`，子挂载点被留在命名空间里。

ROOTFS="$1"
shift
[ -d "$ROOTFS" ] || { echo "ERR: rootfs dir not found: $ROOTFS" >&2; exit 2; }
# containment：ROOTFS 必须是工作区下的 linux 目录（<base>/workspaces/<root>/linux），
# 否则 unmount 分支的 umount -R 可能卸掉调用方命名空间里的任意目录
ROOTFS_CANON=$(cd "$ROOTFS" 2>/dev/null && pwd) || { echo "ERR: cannot resolve rootfs dir: $ROOTFS" >&2; exit 2; }
case "$ROOTFS_CANON" in
    */workspaces/*/linux) ROOTFS="$ROOTFS_CANON" ;;
    *) echo "ERR: rootfs dir outside workspace: $ROOTFS" >&2; exit 2 ;;
esac
[ "$(id -u)" = "0" ] || { echo "ERR: not root" >&2; exit 2; }
# 挂载都做完了才发现没有 chroot 二进制，等于把一堆挂载建了再拆：先查一次。
# 解析成绝对路径：run_in_chroot 的回退分支会把 PATH 临时换成 CHROOT_PATH 再调用，
# 那套 PATH 里没有 /system/bin，`chroot` 会直接从宿主 PATH 里消失（Android 上 /
# 没有 /usr、/sbin，只有 /system/bin）——必须先定死二进制位置再改 PATH。
CHROOT_BIN=$(command -v chroot 2>/dev/null) || CHROOT_BIN=""
[ -n "$CHROOT_BIN" ] || { echo "ERR: chroot binary not found (toybox chroot missing?)" >&2; exit 2; }

CHROOT_PATH="/workspace/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
WORKDIR="${CHROOT_WORKDIR:-/workspace}"
export CHROOT_DNS="${CHROOT_DNS:-}"

HOST_SH="/system/bin/sh"
[ -x "$HOST_SH" ] || HOST_SH="/bin/sh"

# Enter an isolated mount namespace so all mounts self-destruct on process exit.
# Toybox 0.8.9 `unshare` does not support `--propagation`, so we use `unshare -m`
# followed by `mount --make-rprivate /` inside the new namespace.
# _CHROOT_IN_NS 只是自报家门：Kotlin 侧把环境变量整个传给 su，上游一旦设过它，
# 脚本就会以为已经在私有 ns 里，直接在宿主命名空间挂载（SIGKILL 还会漏卸载）。
# 用 mount namespace 的标识做事实校验；readlink 读不到时按无法判定拒绝
#（fail closed：放行会把挂载漏进宿主命名空间，SIGKILL 还会漏卸载）。
private_ns_established() {
    cur=$(readlink /proc/self/ns/mnt 2>/dev/null) || return 1
    init=$(readlink /proc/1/ns/mnt 2>/dev/null) || return 1
    [ -n "$cur" ] && [ -n "$init" ] && [ "$cur" != "$init" ]
}

enter_private_ns() {
    if [ "${_CHROOT_IN_NS:-0}" != "1" ]; then
        # 无 unshare 时不得回退到宿主挂载命名空间挂载：挂载会漏进宿主，SIGKILL 还会漏卸载
        if ! command -v unshare >/dev/null 2>&1; then
            echo "ERR: unshare not found, refusing to mount in host namespace" >&2
            exit 1
        fi
        export _CHROOT_IN_NS=1
        exec unshare -m "$HOST_SH" "$0" "$ROOTFS" "$@"
    fi
    if ! private_ns_established; then
        echo "ERR: _CHROOT_IN_NS=1 but mount namespace is still the init one; refusing to mount in host namespace" >&2
        exit 1
    fi
    # toybox 0.8.9 的 mount 不支持传播位选项：--make-rprivate / --make-private 会报 bad /etc/fstab，
    # `-o remount,rprivate` 返回成功但 mountinfo 里的 master: 不变（静默无效）。
    # Android 的 / 本身是 slave 挂载（mountinfo 带 master:），只单向接收传播，unshare -m 内的挂载
    # 不会出现在宿主 /proc/self/mountinfo —— 隔离目的已成立，故不可设 private 时不中止挂载流程。
    mount --make-rprivate / 2>/dev/null || mount --make-private / 2>/dev/null || {
        # toybox 0.8.9 的 mount 不支持传播位选项，只能继续；但"宿主 / 是 slave"只是常态、
        # 不是保证：/ 为 shared 时本命名空间内新建的挂载会传播回宿主，命名空间销毁
        # 带不走，故退出时靠登记名单逐项卸载（见 do_unmount_quiet），不依赖传播属性。
        if awk '$5 == "/" && / shared:/ { found = 1 } END { exit(found ? 0 : 1) }' /proc/self/mountinfo 2>/dev/null; then
            echo "warn: / is shared and propagation cannot be made private; mounts are unmounted on exit via the record list" >&2
        fi
    }
}

# 挂载登记：记录本会话建过的挂载点，退出时按逆序卸载。
# 固定名单只能覆盖脚本自己建的挂载点；用户配的共享目录（CHROOT_MOUNTS）是任意
# 路径，降级只读盖子也不在名单里，只能靠登记逐项卸载。
MOUNT_RECORD="$ROOTFS/.chroot-mounts"

record_mount() {
    case "$1" in
        "$ROOTFS"/*) echo "$1" >> "$MOUNT_RECORD" 2>/dev/null || true ;;
    esac
}

do_unmount_quiet() {
    # 先走登记表：它覆盖本会话建过的所有挂载点（proc/sys/dev/tmp/workspace/bind 都在里面），
    # 且按路径深度逆序串行卸载。必须排在固定名单之前——固定名单里的 /mnt/shared 本身是
    # bind 目标，用户再把共享目录挂到它下面时（/mnt/shared/a、/mnt/shared/a/b），
    # 固定名单先卸父挂载点必然 EBUSY，再落到 umount -l 把父摘掉、子留在命名空间里。
    # 固定名单保留为兜底：登记文件被 SIGKILL 打断后可能缺失。
    if [ -f "$MOUNT_RECORD" ]; then
        # 登记顺序是"父先子后"，逆序即"子先父后"；但旧实现把整张逆序表一次性丢进后台
        # 并行跑，父子挂载点会同时收到 umount，"子先父后"这条保证名存实亡
        # （父被 --make-rprivate 失败时的 lazy 规则先摘掉，子就留在命名空间里）。
        # 改成按路径深度逆序、串行卸载：挂载点数量是个位数，几次 fork 的开销可忽略。
        awk '{ n = split($0, a, "/"); print n "\t" $0 }' "$MOUNT_RECORD" 2>/dev/null \
            | sort -rn | cut -f2 \
            | while IFS= read -r m; do
                case "$m" in
                    "$ROOTFS"/*) umount "$m" 2>/dev/null || umount -l "$m" 2>/dev/null || true ;;
                esac
            done
        rm -f "$MOUNT_RECORD" 2>/dev/null || true
    fi
    # 按层级分批并行卸载：子挂载点必须先于父挂载点摘，同级可以并行。
    # ⚠ 以后新增挂载点必须放进对应层级的批次里（先子后父）：toybox 的 umount -l 对有
    #   子挂载的父挂载点仍会报 Invalid argument（dev / workspace 均如此）。
    # 串行 13 次 umount 每次都是 fork+exec，分批并行可显著缩短退出耗时。
    # 注：toybox 的 umount 不支持 -R（会报 Unknown option），此行从未生效，已删。
    for m in \
        "$ROOTFS/workspace/app-databases" \
        "$ROOTFS/workspace/app-shared-prefs"; do
        ( umount "$m" 2>/dev/null || umount -l "$m" 2>/dev/null || true ) &
    done
    wait
    for m in \
        "$ROOTFS/workspace" \
        "$ROOTFS/skills" \
        "$ROOTFS/tool_outputs" \
        "$ROOTFS/upload" \
        "$ROOTFS/mnt/shared" \
        "$ROOTFS/tmp" \
        "$ROOTFS/dev/shm" \
        "$ROOTFS/dev/pts"; do
        ( umount "$m" 2>/dev/null || umount -l "$m" 2>/dev/null || true ) &
    done
    wait
    for m in \
        "$ROOTFS/dev" \
        "$ROOTFS/sys" \
        "$ROOTFS/proc"; do
        ( umount "$m" 2>/dev/null || umount -l "$m" 2>/dev/null || true ) &
    done
    wait
    # 按登记逆序卸载：覆盖固定名单之外的目标（用户配的共享目录、降级只读盖子）。
    # 登记顺序 = 挂载顺序（父先子后），逆序即子先父后；宿主 / 为 shared 时这些挂载
    # 已传播到宿主命名空间，命名空间销毁带不走，必须显式卸。
    # 兜底扫描：把本 rootfs 名下仍挂着的挂载点按深度逆序卸掉。
    # 覆盖登记与固定名单都管不到的两类：①旧版本遗留的 CHROOT_MOUNTS 目标
    #（它们从没有登记文件）②路径别名导致登记路径与实际挂载点写法不一致。
    if [ -r /proc/self/mountinfo ]; then
        case "$ROOTFS" in
            /data/user/0/*) scan_sub="${ROOTFS#/data/user/0/}" ;;
            /data/data/*) scan_sub="${ROOTFS#/data/data/}" ;;
            /data_mirror/data_ce/null/0/*) scan_sub="${ROOTFS#/data_mirror/data_ce/null/0/}" ;;
            *) scan_sub="" ;;
        esac
        if [ -n "$scan_sub" ]; then
            scan_a="/data/user/0/$scan_sub"; scan_b="/data/data/$scan_sub"
            scan_c="/data_mirror/data_ce/null/0/$scan_sub"
        else
            scan_a="$ROOTFS"; scan_b="$ROOTFS"; scan_c="$ROOTFS"
        fi
        awk -v a="$ROOTFS" -v b="$scan_a" -v c="$scan_b" -v d="$scan_c" '
            { p = $5 }
            p == a || p == b || p == c || p == d ||
            index(p, a "/") == 1 || index(p, b "/") == 1 ||
            index(p, c "/") == 1 || index(p, d "/") == 1 {
                n = split(p, parts, "/")
                print n "\t" p
            }
        ' /proc/self/mountinfo 2>/dev/null \
            | sort -rn | cut -f2 \
            | while IFS= read -r m; do
                [ -n "$m" ] && ( umount "$m" 2>/dev/null || umount -l "$m" 2>/dev/null || true )
            done
    fi
    # 只清 .chroot-mounted：它有清理契约（切回 proot 后必须不残留，见 workspace 侧
    # WorkspaceBackendSwitchTest 的断言），也兼容旧版本留下的文件。
    # .chroot-fixed / .chroot-lock 历史上从无写入点（只在旧清理名单里挂着），已去掉。
    rm -rf "$ROOTFS"/.chroot-mounted 2>/dev/null || true
}

do_unmount() {
    do_unmount_quiet
    rm -rf "$ROOTFS"/.chroot-* 2>/dev/null || true
    echo "unmounted clean"
    return 0
}

# 额外绑定（与 proot 侧 bindMounts 对齐）：源不存在就跳过，失败只告警不阻断。
# 失败计数由 do_mounts 汇总打印，缺失的绑定目录会让后续命令以难定位的方式失败。
BIND_FAILED=0
BIND_GUARD_FAILED=0
bind_extra() { # $1=app_dir $2=相对源 $3=chroot 内目标
    [ -d "$1/$2" ] || return 0
    mkdir -p "$ROOTFS$3" 2>/dev/null
    if mount --bind "$1/$2" "$ROOTFS$3" 2>/dev/null; then
        record_mount "$ROOTFS$3"
    else
        echo "WARN: bind $3 failed" >&2
        BIND_FAILED=$((BIND_FAILED + 1))
        # 绑定失败的目标点仍是 rootfs 里的普通目录，写入会静默落进数据分区：
        # 与工作区挂载同口径，盖一层只读 tmpfs 让写操作立刻报 EROFS；
        # 盖不上则记下来，do_mounts 末尾直接拒启。
        if mount -t tmpfs -o ro tmpfs "$ROOTFS$3" 2>/dev/null; then
            echo "WARN: bind $3 failed (target made read-only)" >&2
            record_mount "$ROOTFS$3"
        else
            echo "ERR: bind $3 failed (READ-ONLY GUARD FAILED: target still writable inside rootfs)" >&2
            BIND_GUARD_FAILED=1
        fi
    fi
    return 0
}

# 清理被打断的命令留下的命令文件。
# Kotlin 侧在 finally 里删 .chroot-exec-<uuid>，但进程被外部杀掉（超时/预算掐断/用户取消）时
# 那个 finally 不会执行，文件就留在 rootfs 根下累积。只删 1 小时前的，避免误删并发命令正在用的那个。
purge_stale_exec_files() {
    now=$(date +%s 2>/dev/null || echo 0)
    [ "$now" -gt 0 ] || return 0
    for f in "$ROOTFS"/.chroot-exec-*; do
        [ -f "$f" ] || continue
        mt=$(stat -c %Y "$f" 2>/dev/null || echo "$now")
        [ $((now - mt)) -gt 3600 ] && rm -f "$f" 2>/dev/null
    done
    return 0
}

# exec / shell 退出前的增量属主修复。
# chroot 内以 root 写的文件在宿主上属主是 0:0；切回 proot 后 app uid 无法覆盖/删除它们。
# 旧实现只在“切换后端”时跑 fixowner，App 被杀/重启/直接停用后这些文件就永久留着
# 这些文件会一直留着，直到手工 chown 才恢复。
# 范围只碰 /workspace（files_src）。HOME=/root 不在这里改：chroot 内仍以 root 运行，
# 把 /root 交给 app uid 后 ssh 读 ~/.ssh/config 会因属主检查直接 fatal、git 报 dubious ownership；
# /root 的属主修复留给显式的 fixowner 子命令（切回 proot 时才跑）。rootfs 系统目录本就该是 0:0，不动。
# 开销控制：先 find -print -quit 探一下，没有 root 文件就立刻返回（空跑通常 <20ms）。
fixowner_quick() {
    [ "${CHROOT_FIXOWNER_ON_EXIT:-1}" = "1" ] || return 0
    files_src="${CHROOT_FILES_SRC:-$ROOTFS/../files}"
    [ -d "$files_src" ] || return 0
    appuid=$(stat -c %u "$ROOTFS/../.." 2>/dev/null) || return 0
    [ -n "$appuid" ] || return 0
    [ -n "$(find "$files_src" -user 0 -print -quit 2>/dev/null)" ] || return 0
    find "$files_src" -user 0 -exec chown -h "$appuid:$appuid" {} + 2>/dev/null
    return 0
}

# 本 rootfs 名下是否已有挂载（上一会话被 SIGKILL 留下的残留）。
# 同一目录在 mountinfo 里会出现三种写法（/data/user/0、/data/data、
# /data_mirror/data_ce/null/0），取决于挂载当时用的是哪个路径；按前缀同时匹配
# 三种变体，避免单一字面量漏判（漏判的后果是 mount -t proc 直接 EBUSY、工作区不可用）。
has_residual_mounts() {
    local sub alt1 alt2 alt3
    case "$ROOTFS" in
        /data/user/0/*) sub="${ROOTFS#/data/user/0/}" ;;
        /data/data/*) sub="${ROOTFS#/data/data/}" ;;
        /data_mirror/data_ce/null/0/*) sub="${ROOTFS#/data_mirror/data_ce/null/0/}" ;;
        *) sub="" ;;
    esac
    if [ -n "$sub" ]; then
        alt1="/data/user/0/$sub"
        alt2="/data/data/$sub"
        alt3="/data_mirror/data_ce/null/0/$sub"
    else
        alt1="$ROOTFS"
        alt2="$ROOTFS"
        alt3="$ROOTFS"
    fi
    [ -r /proc/self/mountinfo ] || return 1
    awk -v a="$ROOTFS" -v b="$alt1" -v c="$alt2" -v d="$alt3" '
        { p = $5 }
        p == a || p == b || p == c || p == d { found = 1; exit }
        index(p, a "/") == 1 || index(p, b "/") == 1 || index(p, c "/") == 1 || index(p, d "/") == 1 { found = 1; exit }
        END { exit(found ? 0 : 1) }
    ' /proc/self/mountinfo 2>/dev/null
}

# 挂载完整性自检：只校验**硬必备**的六个挂载点（proc/sys/dev/dev/pts/tmp/workspace）。
# 不校验总数：可选 bind（skills / tool_outputs / upload / mnt/shared / app-databases /
# app-shared-prefs）随源目录存在与否增减，写死条数会误报；缺必备项才是真异常
# （典型成因：挂载被路径别名漏判、或静默失败）。
# mountinfo 里同一目录可能写作 /data/user/0、/data/data、/data_mirror/data_ce/null/0
# 三种形式（取决于挂载当时用的路径）。只拿字面量 $ROOTFS 比较会全量误报，
# 与 has_residual_mounts 保持一致：先把相对后缀拿出来，再拼三种前缀逐一比对。
verify_mounts() {
    local missing="" sub="" alt1 alt2 alt3
    case "$ROOTFS" in
        /data/user/0/*)                sub="${ROOTFS#/data/user/0/}" ;;
        /data/data/*)                  sub="${ROOTFS#/data/data/}" ;;
        /data_mirror/data_ce/null/0/*) sub="${ROOTFS#/data_mirror/data_ce/null/0/}" ;;
    esac
    if [ -n "$sub" ]; then
        alt1="/data/user/0/$sub"
        alt2="/data/data/$sub"
        alt3="/data_mirror/data_ce/null/0/$sub"
    else
        alt1="$ROOTFS"; alt2="$ROOTFS"; alt3="$ROOTFS"
    fi
    # 只读一次 mountinfo、只起一次 awk：原先 6 个必备点各起一次 awk 全量扫一遍
    # （宿主命名空间 1800+ 行），6 次扫描是会话启动里最明显的一笔开销。
    # 集齐 6 个即可提前退出。
    missing=$(awk -v a="$alt1" -v b="$alt2" -v c="$alt3" '
        BEGIN { n = split("proc sys dev dev/pts tmp workspace", req, " ") }
        {
            p = $5
            for (i = 1; i <= n; i++) {
                if (p == a "/" req[i] || p == b "/" req[i] || p == c "/" req[i]) {
                    if (!seen[req[i]]) { seen[req[i]] = 1; got++ }
                }
            }
            if (got >= n) exit
        }
        END {
            out = ""
            for (i = 1; i <= n; i++) if (!seen[req[i]]) out = out " " req[i]
            print out
        }
    ' /proc/self/mountinfo 2>/dev/null)
    [ -n "$missing" ] && echo "WARN: required mounts missing:${missing} (commands may misbehave)" >&2
    return 0
}

do_mounts() {
    mkdir -p "$ROOTFS/proc" "$ROOTFS/sys" "$ROOTFS/dev/pts" "$ROOTFS/tmp" "$ROOTFS/workspace"
    # 幂等自愈：上一会话被 SIGKILL 时 trap 不执行，残留挂载会被新会话的 unshare 复制进来，
    # 随后 mount -t proc 会因 EBUSY 退出，该工作区将无法再用，只能手工清理挂载后恢复。
    # 开挂前先看本 rootfs 名下是否已有挂载，有就先摘干净（路径写法不唯一，见 has_residual_mounts）。
    has_residual_mounts && do_unmount_quiet
    # 本轮登记从空开始（上一轮的残留已由上面的 do_unmount_quiet 按旧登记卸掉）。
    : > "$MOUNT_RECORD" 2>/dev/null || true
    mount -t proc proc "$ROOTFS/proc" 2>/dev/null || {
        # 兜底自愈：路径别名或检测遗漏时，挂载失败也要先清残留再重试一次，别直接放弃。
        do_unmount_quiet
        mount -t proc proc "$ROOTFS/proc" || { echo "ERR: mount $ROOTFS/proc failed" >&2; return 1; }
    }
    record_mount "$ROOTFS/proc"
    mount -t sysfs sysfs "$ROOTFS/sys" 2>/dev/null \
        || mount -t sysfs sys "$ROOTFS/sys" \
        || { echo "ERR: mount $ROOTFS/sys failed" >&2; return 1; }
    record_mount "$ROOTFS/sys"
    mount --bind /dev "$ROOTFS/dev" || { echo "ERR: mount $ROOTFS/dev failed" >&2; return 1; }
    record_mount "$ROOTFS/dev"
    mkdir -p "$ROOTFS/dev/pts"
    mount -t devpts devpts "$ROOTFS/dev/pts" 2>/dev/null \
        || mount --bind /dev/pts "$ROOTFS/dev/pts" 2>/dev/null \
        || { echo "ERR: mount $ROOTFS/dev/pts failed" >&2; return 1; }
    record_mount "$ROOTFS/dev/pts"
    mount -t tmpfs tmpfs "$ROOTFS/tmp" || { echo "ERR: mount $ROOTFS/tmp failed" >&2; return 1; }
    record_mount "$ROOTFS/tmp"
    # /dev/shm：Android 的 /dev 里没有 shm，而 python multiprocessing(POSIX 信号量)、
    # JVM、PostgreSQL/Redis 隐形依赖它，缺失时报的是难定位的 "No such file or directory"。
    # 独立 tmpfs（1777）顺带把共享内存和 /tmp 隔开，避免 /tmp 被大文件占满后 shm 一起炸。
    mkdir -p -m 1777 "$ROOTFS/dev/shm" 2>/dev/null
    chmod 1777 "$ROOTFS/dev/shm" 2>/dev/null   # 已存在的旧目录 mkdir -p 不改 mode，这里强制校正
    if mount -t tmpfs -o mode=1777,size=256m tmpfs "$ROOTFS/dev/shm" 2>/dev/null; then
        record_mount "$ROOTFS/dev/shm"
    else
        echo "WARN: mount $ROOTFS/dev/shm failed (python multiprocessing / JVM may break)" >&2
    fi
    if [ -d "$ROOTFS/../files" ]; then
        mount --bind "$ROOTFS/../files" "$ROOTFS/workspace" || {
            echo "ERR: mount $ROOTFS/workspace failed" >&2
            return 1
        }
        record_mount "$ROOTFS/workspace"
    else
        # files 目录是工作区的根本（建工作区时由 ensureWorkspace 建好）；
        # 它不在时 /workspace 只剩 rootfs 里的空目录，写入会静默落进数据分区，
        # 与只读保护盖不上的情形同类：直接拒启，不继续。
        echo "ERR: workspace files dir missing: $ROOTFS/../files" >&2
        return 1
    fi
    # 与 proot 侧 bindMounts 对齐：这些路径在 proot 下是 bind 进来的，
    # chroot 侧缺失就会"切过去功能少一块"（技能库/上传/工具输出/共享目录/App 数据库）。
    # 源 = app filesDir 下的相对路径（$ROOTFS = filesDir/workspaces/<root>/linux）。
    app_dir=$(cd "$ROOTFS/../../.." 2>/dev/null && pwd)
    if [ -n "$app_dir" ]; then
        bind_extra "$app_dir" skills /skills
        bind_extra "$app_dir" tool_outputs /tool_outputs
        bind_extra "$app_dir" upload /upload
        bind_extra "$app_dir" shared /mnt/shared
        bind_extra "$app_dir" databases /workspace/app-databases
        bind_extra "$app_dir" shared_prefs /workspace/app-shared-prefs
    fi
    # 工作区自己的挂载（用户在详情页配的共享存储目录）：由 Kotlin 侧经 CHROOT_MOUNTS 传入，
    # 一行一个 "source|target"，chroot 跑在宿主 root 下可直接 bind。
    # 失败策略（本版改动）：降级而不是拒绝启动。源被删/盘被拔/配置写错都不该让整个工作区从此打不开，
    # 但也不能放任不管 —— 没挂上的目标点仍在 rootfs 内，写入会静默落到数据分区，
    # 因此失败的目标点会盖一层只读 tmpfs（root 写入也 EROFS），把"写错地方"变成"立刻报错"。
    # 只读保护盖不上时直接拒绝启动（不看 CHROOT_MOUNTS_STRICT）；
    # 其余失败仍降级，需要旧行为（任何失败即拒绝启动）时设 CHROOT_MOUNTS_STRICT=1。
    if [ -n "${CHROOT_MOUNTS:-}" ]; then
        # ⚠ 用 here-doc 而不是管道：管道会把 while 放进子 shell，失败状态传不回来。
        ws_failed=0
        ws_guard_failed=0
        while IFS='|' read -r ws_src ws_dst; do
            [ -n "$ws_src" ] || continue
            [ -n "$ws_dst" ] || { echo "WARN: workspace mount skipped (no target): $ws_src" >&2; continue; }
            mkdir -p "$ROOTFS$ws_dst" 2>/dev/null
            ws_reason=""
            if [ ! -d "$ws_src" ]; then
                ws_reason="source missing"
            elif ! mount --bind "$ws_src" "$ROOTFS$ws_dst" 2>/dev/null; then
                ws_reason="bind failed"
            fi
            if [ -n "$ws_reason" ]; then
                # 降级而不是直接拒绝启动：用户把 U 盘拔了、SD 卡换路径、或详情页里填了个已删除的目录，
                # 不值得让整个工作区从此打不开（那样只能在 App 里到处翻配置才能自救）。
                # 但也不能放着不管：没挂上的目标点仍位于 rootfs 内，写入会静默落到数据分区。
                # 所以盖一层只读 tmpfs —— 即使 root 写入也会 EROFS，不会静默写错地方。
                if mount -t tmpfs -o ro tmpfs "$ROOTFS$ws_dst" 2>/dev/null; then
                    echo "WARN: workspace mount degraded ($ws_reason): $ws_src -> $ws_dst (target made read-only)" >&2
                    record_mount "$ROOTFS$ws_dst"
                else
                    # 只读保护没盖上也必须说出来：目标点仍在 rootfs 内，写入会静默落进数据分区。
                    echo "ERR: workspace mount degraded ($ws_reason): $ws_src -> $ws_dst (READ-ONLY GUARD FAILED: target still writable inside rootfs)" >&2
                    ws_guard_failed=1
                fi
                ws_failed=$((ws_failed + 1))
            else
                # bind 成功：登记，退出时按名单卸载（用户配的目标不在固定名单里）。
                record_mount "$ROOTFS$ws_dst"
            fi
        done <<CHROOT_MOUNTS_EOF
$CHROOT_MOUNTS
CHROOT_MOUNTS_EOF
        # 只读保护盖不上时必须拒绝启动：目标点仍可写，写入会静默落进数据分区，
        # 而不是像盖上的目标那样写时报 EROFS；不看 CHROOT_MOUNTS_STRICT。
        if [ "$ws_guard_failed" -ne 0 ]; then
            echo "ERR: read-only guard failed for workspace mount(s); refusing to continue" >&2
            return 1
        fi
        if [ "$ws_failed" -ne 0 ]; then
            if [ "${CHROOT_MOUNTS_STRICT:-0}" = "1" ]; then
                echo "ERR: $ws_failed workspace mount(s) failed and CHROOT_MOUNTS_STRICT=1; refusing to continue" >&2
                return 1
            fi
            echo "WARN: $ws_failed workspace mount(s) degraded; writes to those targets will fail with EROFS" >&2
        fi
    fi
    # proot 侧 bindMounts 必建这两个挂载点；chroot 侧源目录不存在时 bind_extra 直接 return，
    # 于是 /workspace/app-databases 这类路径在两侧行为不一致（探针/脚本会报缺失）。补空目录对齐。
    mkdir -p "$ROOTFS/workspace/app-databases" "$ROOTFS/workspace/app-shared-prefs" 2>/dev/null
    # 可选绑定的只读保护盖不上时同样拒启：目标点仍可写，写入会静默落进数据分区。
    if [ "$BIND_GUARD_FAILED" -ne 0 ]; then
        echo "ERR: read-only guard failed for optional bind mount(s); refusing to continue" >&2
        return 1
    fi
    if [ "$BIND_FAILED" -gt 0 ]; then
        echo "WARN: $BIND_FAILED optional bind mount(s) failed (see WARN lines above)" >&2
    fi
    verify_mounts
    return 0
}

# DNS & PATH setup:
# - Ensures $ROOTFS/etc/resolv.conf is a real file (removes broken symlinks).
# - If CHROOT_DNS is non-empty (custom mode), writes those nameservers.
# - Otherwise (auto mode), reads live system DNS from /proc/net/pnp or getprop
#   net.dns1/net.dns2 (excluding loopback 127.* and ::1), falling back to
#   223.5.5.5 / 119.29.29.29 when unavailable.
do_fixes() {
    mkdir -p "$ROOTFS/etc" || return 1
    # rootfs 的 /tmp 若在历史会话里被建成 755 root，proot 后端下将整体不可写（app uid 改不了），
    # 所有依赖 TMPDIR 的工具/安装器全部失败。每次会话校正一次 mode，切回 proot 后即恢复。
    [ -d "$ROOTFS/tmp" ] && chmod 1777 "$ROOTFS/tmp" 2>/dev/null
    [ -L "$ROOTFS/etc/resolv.conf" ] && rm -f "$ROOTFS/etc/resolv.conf"
    if [ -n "${CHROOT_DNS:-}" ]; then
        printf '# Generated by RikkaHub workspace (mode=custom).\n' > "$ROOTFS/etc/resolv.conf" || return 1
        for ns in $CHROOT_DNS; do
            case "$ns" in
                ""|127.*|0.*|::1|::|*[!0-9a-fA-F.:]*) ;;
                *) printf 'nameserver %s\n' "$ns" >> "$ROOTFS/etc/resolv.conf" || return 1 ;;
            esac
        done
    else
        sys_dns=""
        if [ -r /proc/net/pnp ]; then
            for ns in $(awk '/^nameserver[[:space:]]+/ {print $2}' /proc/net/pnp 2>/dev/null); do
                case "$ns" in
                    ""|127.*|0.*|::1|::|*[!0-9a-fA-F.:]*) ;;
                    *) sys_dns="$sys_dns $ns" ;;
                esac
            done
        fi
        if [ -z "$sys_dns" ] && command -v getprop >/dev/null 2>&1; then
            for prop in net.dns1 net.dns2 net.dns3 net.dns4; do
                ns=$(getprop "$prop" 2>/dev/null)
                case "$ns" in
                    ""|127.*|0.*|::1|::|*[!0-9a-fA-F.:]*) ;;
                    *) sys_dns="$sys_dns $ns" ;;
                esac
            done
        fi
        if [ -n "$sys_dns" ]; then
            printf '# Generated by RikkaHub workspace (mode=auto).\n' > "$ROOTFS/etc/resolv.conf" || return 1
            for ns in $sys_dns; do
                printf 'nameserver %s\n' "$ns" >> "$ROOTFS/etc/resolv.conf" || return 1
            done
        elif [ ! -s "$ROOTFS/etc/resolv.conf" ] || grep -q 'mode=custom' "$ROOTFS/etc/resolv.conf" 2>/dev/null; then
            printf 'nameserver 223.5.5.5\nnameserver 119.29.29.29\n' > "$ROOTFS/etc/resolv.conf" || return 1
        fi
    fi
    mkdir -p "$ROOTFS/etc/profile.d" || return 1
    # 00-path.sh 跟随软链会写到 rootfs 外：先删链接再写普通文件（与 resolv.conf 同口径）
    [ -L "$ROOTFS/etc/profile.d/00-path.sh" ] && rm -f "$ROOTFS/etc/profile.d/00-path.sh"
    if [ ! -s "$ROOTFS/etc/profile.d/00-path.sh" ]; then
        printf 'export PATH=%s\n' "$CHROOT_PATH" > "$ROOTFS/etc/profile.d/00-path.sh" || return 1
    fi
    return 0
}

run_in_chroot() {
    if [ -x "$ROOTFS/usr/bin/env" ]; then
        "$CHROOT_BIN" "$ROOTFS" /usr/bin/env -i \
            HOME=/root \
            TERM="${TERM:-xterm-256color}" \
            PATH="$CHROOT_PATH" \
            "$@"
    else
        # 注意这里的前缀赋值只影响被执行的 chroot 进程环境；chroot 本身用上面解析好的绝对路径，
        # 不能写成裸命令（否则命令查找会用这条没有 /system/bin 的 PATH）。
        PATH="$CHROOT_PATH" HOME=/root TERM="${TERM:-xterm-256color}" \
            "$CHROOT_BIN" "$ROOTFS" "$@"
    fi
}

case "$1" in
    prepare)
        enter_private_ns prepare
        trap 'do_unmount_quiet' EXIT
        trap 'do_unmount_quiet; exit 130' INT
        trap 'do_unmount_quiet; exit 143' TERM
        do_fixes || exit 1
        do_mounts || exit 1
        echo "ready: $ROOTFS"
        ;;
    unmount)
        do_unmount
        ;;
    fixowner)
        # 数据区属主修复（§3 无损切换）：chroot 以 root 写过的文件属主 0:0，
        # 切回 proot 后 app uid 读写会失败。范围只碰数据区（HOME=/root 与 /workspace），
        # rootfs 系统目录本就该是 0:0，不动。app uid 取自 App 私有 data 目录属主。
        appuid=$(stat -c %u "$ROOTFS/../.." 2>/dev/null || echo "")
        [ -n "$appuid" ] || { echo "ERR: cannot resolve app uid" >&2; exit 1; }
        # 数据区在 rootfs 的兄弟目录 files（挂载到 chroot 内 /workspace），
        # 而 $ROOTFS/workspace 只是未挂载时的空挂载点 → 必须扫真实数据目录。
        files_src="${CHROOT_FILES_SRC:-$ROOTFS/../files}"
        # CHROOT_FILES_SRC 未校验会改 chown 目标：只接受 workspace 的 files 目录（默认）
        # 或 rootfs 内的路径，其余一律拒绝；目录不存在时由下面的循环跳过，不在这里报错
        if [ -d "$files_src" ]; then
            files_canon=$(cd "$files_src" 2>/dev/null && pwd) || { echo "ERR: cannot resolve CHROOT_FILES_SRC: $files_src" >&2; exit 1; }
            workspace_canon=$(cd "$ROOTFS/.." 2>/dev/null && pwd) || { echo "ERR: cannot resolve workspace dir" >&2; exit 1; }
            case "$files_canon" in
                "$workspace_canon/files"|"$ROOTFS"|"$ROOTFS"/*) files_src="$files_canon" ;;
                *) echo "ERR: CHROOT_FILES_SRC outside workspace: $files_src" >&2; exit 1 ;;
            esac
        fi
        n=0
        for area in "$ROOTFS/root" "$files_src"; do
            [ -d "$area" ] || continue
            before=$(find "$area" -user 0 2>/dev/null | wc -l)
            if [ "$before" -gt 0 ]; then
                find "$area" -user 0 -exec chown -h "$appuid:$appuid" {} + 2>/dev/null
            fi
            after=$(find "$area" -user 0 2>/dev/null | wc -l)
            n=$((n + before - after))
            [ "$after" -gt 0 ] && echo "WARN: $area still has $after zero-owner files" >&2
        done
        echo "fixowner: fixed zero-owner files = $n (uid=$appuid)" >&2
        ;;
    shell)
        enter_private_ns shell
        # 交互期绝不能把 INT 挂到"卸挂载"上：终端里的 Ctrl-C 是发给前台进程组的，
        # 宿主脚本会一起收到，旧写法会边跑 shell 边把 /workspace 卸掉，之后所有写入
        # 静默落进 rootfs 数据分区。这里让宿主脚本忽略 INT（由 chroot 内的 bash 处理），
        # TERM 仍然保留"清完即退"。用 ':' 而不是 ''：空串 trap 会被子进程继承为忽略，
        # Ctrl-C 就打不断子进程了；':' 是已捕获的 trap，子进程 exec 后恢复默认行为。
        trap 'do_unmount_quiet' EXIT
        trap ':' INT
        trap 'do_unmount_quiet; fixowner_quick; exit 143' TERM
        do_fixes || exit 1
        do_mounts || exit 1
        if [ -x "$ROOTFS/bin/bash" ]; then
            run_in_chroot /bin/bash -l
        else
            run_in_chroot /bin/sh -l
        fi
        rc=$?
        fixowner_quick        # 交互 shell 退出后同样收尾
        exit $rc
        ;;
    exec)
        shift
        [ $# -gt 0 ] || { echo "ERR: exec needs a command" >&2; exit 2; }
        enter_private_ns exec "$@"
        trap 'do_unmount_quiet' EXIT
        trap 'do_unmount_quiet; fixowner_quick; exit 130' INT
        trap 'do_unmount_quiet; fixowner_quick; exit 143' TERM
        do_fixes || exit 1
        do_mounts || exit 1
        purge_stale_exec_files
        # 入口 shell 与 proot 侧对齐：有 bash 就用 bash（`{}` 展开、数组等行为一致），否则回落 sh。
        # 参数用 "$@" 精确传递：旧实现把 $* 拼进 -c 字符串，带空格的参数会被重新切分。
        if [ -x "$ROOTFS/bin/bash" ]; then
            ENTRY_SH=/bin/bash
        else
            ENTRY_SH=/bin/sh
        fi
        run_in_chroot "$ENTRY_SH" -c 'cd -- "$1" 2>/dev/null || cd /root 2>/dev/null || cd /; shift; exec "$@"' chroot-run "$WORKDIR" "$@"
        rc=$?
        fixowner_quick        # 退出前把 root 写出的文件还给 app uid（可用 CHROOT_FIXOWNER_ON_EXIT=0 关掉）
        exit $rc
        ;;
    *)
        echo "usage: chroot-run.sh <rootfs_dir> {shell|exec <cmd...>|prepare|unmount|fixowner}" >&2
        exit 2
        ;;
esac
