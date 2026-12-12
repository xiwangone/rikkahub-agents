#!/bin/sh
# chroot-run.sh 的无 root 回归测试。
#
# 挂载/命名空间的内核语义由设备侧保证；这里用桩验证脚本自身的三件事：
#   1. 参数校验与"拒绝在宿主命名空间挂载"的闸门
#   2. 退出时挂载的卸载顺序（子挂载必须先于父挂载，且不能靠 -l 兜底糊过去）
#   3. 各种失败该降级还是拒启
#
# 做法：把 mount/umount/chroot/unshare/id 换成记录到日志的桩，跑真实脚本。
# 用法：sh test-chroot-run.sh [chroot-run.sh 路径]
set -u
SCRIPT="${1:-$(dirname "$0")/chroot-run.sh}"
[ -f "$SCRIPT" ] || { echo "ERR: script not found: $SCRIPT" >&2; exit 2; }

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
mkdir -p "$T/bin" "$T/base/workspaces/w1/files" "$T/base/workspaces/w1/linux/bin" \
         "$T/outside/linux"
cp /bin/sh "$T/base/workspaces/w1/linux/bin/sh" 2>/dev/null || true
ROOTFS="$T/base/workspaces/w1/linux"
pass=0; failn=0
ok()  { pass=$((pass + 1)); echo "PASS  $1"; }
no()  { failn=$((failn + 1)); echo "FAIL  $1"; }

# ---------- 桩 ----------
cat > "$T/bin/id" <<'EOF'
#!/bin/sh
[ "$1" = "-u" ] && { echo "${CT_UID:-0}"; exit 0; }
echo "uid=0(root)"
EOF
cat > "$T/bin/mount" <<'EOF'
#!/bin/sh
echo "MOUNT $*" >> "$CT_LOG"
case "$*" in *FAILBIND*) exit 1 ;; *FAILGUARD*) exit 1 ;; esac
for last in "$@"; do :; done
echo "$last" >> "$CT_MOUNTED"
exit 0
EOF
cat > "$T/bin/umount" <<'EOF'
#!/bin/sh
echo "UMOUNT $*" >> "$CT_LOG"
lazy=0
[ "$1" = "-l" ] && { lazy=1; shift; }
p="$1"
sleep 0.05
if [ "$lazy" = 0 ] && grep -q "^$p/" "$CT_MOUNTED" 2>/dev/null; then
    echo "EBUSY $p" >> "$CT_LOG"
    exit 1
fi
grep -v -e "^$p$" -e "^$p/" "$CT_MOUNTED" 2>/dev/null > "$CT_MOUNTED.tmp" || true
mv "$CT_MOUNTED.tmp" "$CT_MOUNTED" 2>/dev/null || true
exit 0
EOF
cat > "$T/bin/chroot" <<'EOF'
#!/bin/sh
echo "CHROOT $*" >> "$CT_LOG"
[ -n "${CT_CHROOT_SLEEP:-}" ] && sleep "$CT_CHROOT_SLEEP"
exit 0
EOF
cat > "$T/bin/unshare" <<'EOF'
#!/bin/sh
shift
echo "UNSHARE $*" >> "$CT_LOG"
exec "$@"
EOF
printf '#!/bin/sh\nexit 0\n' > "$T/bin/getprop"
# readlink 桩：容器里 /proc/1/ns/mnt 可能读不到，这里给"宿主"固定值，让命名空间闸门可测
cat > "$T/bin/readlink" <<'EOF'
#!/bin/sh
# CT_READLINK_EMPTY=1 模拟 readlink 失败（非 0 退出、无输出），覆盖 chroot-run.sh 的 `|| return 1` 分支
if [ "${CT_READLINK_EMPTY:-0}" = "1" ]; then exit 1; fi
case "$1" in
    /proc/1/ns/mnt) echo "mnt:[$CT_INIT_NS]" ;;
    /proc/self/ns/mnt) echo "mnt:[$CT_SELF_NS]" ;;
    *) exec /usr/bin/readlink "$@" 2>/dev/null || echo "" ;;
esac
EOF
chmod +x "$T"/bin/*
CT_INIT_NS=init CT_SELF_NS=self; export CT_INIT_NS CT_SELF_NS

run() { # run <期望退出码> <日志文件> -- <命令...>
    want="$1"; log="$T/$2.log"; shift 2
    [ "$1" = "--" ] && shift
    : > "$log"; : > "$T/mounted"
    CT_LOG="$log" CT_MOUNTED="$T/mounted" PATH="$T/bin:$PATH" "$@" >"$log.out" 2>&1
    rc=$?
    [ "$rc" = "$want" ]
}

# 1. 无参数 → usage / exit 2
: > "$T/usage.log"
if PATH="$T/bin:$PATH" CT_LOG="$T/usage.log" sh "$SCRIPT" >/dev/null 2>&1; then
    no "无参数应失败"
else
    rc=$?
    [ "$rc" = 2 ] && ok "无参数 exit 2" || no "无参数 exit=$rc（应 2）"
fi

# 2. 非 root → exit 2，且不产生任何挂载
if CT_UID=1000 CT_LOG="$T/nr.log" CT_MOUNTED="$T/m" PATH="$T/bin:$PATH" sh "$SCRIPT" "$ROOTFS" prepare >/dev/null 2>&1; then
    no "非 root 应失败"
else
    rc=$?
    { [ "$rc" = 2 ] && ! grep -q MOUNT "$T/nr.log" 2>/dev/null; } && ok "非 root exit 2 且未挂载" || no "非 root rc=$rc/挂载记录异常"
fi

# 3. rootfs 不在 workspaces/*/linux → 拒绝（防止 umount 打到别处）
if PATH="$T/bin:$PATH" CT_LOG="$T/out.log" CT_MOUNTED="$T/m" sh "$SCRIPT" "$T/outside/linux" prepare >/dev/null 2>&1; then
    no "工作区外 rootfs 应被拒"
else
    rc=$?
    [ "$rc" = 2 ] && ok "工作区外 rootfs 被拒 (exit 2)" || no "工作区外 rootfs exit=$rc"
fi

# 4. 伪造 _CHROOT_IN_NS=1（宿主命名空间）→ 拒启，不落任何挂载
if _CHROOT_IN_NS=1 CT_SELF_NS=init PATH="$T/bin:$PATH" CT_LOG="$T/ns.log" CT_MOUNTED="$T/m" \
        sh "$SCRIPT" "$ROOTFS" prepare >/dev/null 2>&1; then
    no "_CHROOT_IN_NS 伪造应被拒"
else
    rc=$?
    { [ "$rc" = 1 ] && ! grep -q "MOUNT -" "$T/ns.log" 2>/dev/null; } && ok "_CHROOT_IN_NS 伪造被拒（未挂载）" \
        || no "_CHROOT_IN_NS 伪造 rc=$rc"
fi

# 5. exec 无命令 → exit 2
if PATH="$T/bin:$PATH" CT_LOG="$T/e0.log" CT_MOUNTED="$T/m" sh "$SCRIPT" "$ROOTFS" exec >/dev/null 2>&1; then
    no "exec 无命令应失败"
else
    rc=$?
    [ "$rc" = 2 ] && ok "exec 无命令 exit 2" || no "exec 无命令 exit=$rc"
fi

# 6. 卸载顺序：嵌套挂载点（父 /mnt/shared/a，子 /mnt/shared/a/b）必须先子后父，
#    且父挂载不得落到 umount -l（EBUSY 兜底）。
mkdir -p "$T/msrc/a" "$T/msrc/a/b"
CHROOT_MOUNTS="$T/msrc/a|/mnt/shared/a
$T/msrc/a/b|/mnt/shared/a/b" \
PATH="$T/bin:$PATH" CT_LOG="$T/ord.log" CT_MOUNTED="$T/m" \
    sh "$SCRIPT" "$ROOTFS" prepare >/dev/null 2>&1
child="$ROOTFS/mnt/shared/a/b"; parent="$ROOTFS/mnt/shared/a"
awk -v c="$child" -v p="$parent" '
    $1 == "UMOUNT" && $NF == c && !have_c { c_line = NR; have_c = 1 }
    $1 == "UMOUNT" && $NF == p && !have_p { p_line = NR; have_p = 1 }
    $1 == "UMOUNT" && $2 == "-l" && $NF == p { lazy = 1 }
    END {
        if (!have_c || !have_p) { print "MISSING"; exit 3 }
        if (lazy) { print "LAZY"; exit 2 }
        if (c_line < p_line) exit 0
        exit 1
    }' "$T/ord.log" > "$T/ord.verdict" 2>&1
case $? in
    0) ok "嵌套挂载先子后父、无 -l 兜底" ;;
    2) no "父挂载走了 umount -l（子挂载尚未摘掉）" ;;
    3) no "卸载记录缺失（child/parent 未出现）" ;;
    *) no "卸载顺序：父先于子" ;;
esac

# 7. 可选 bind 失败 → 盖只读 tmpfs（降级），不拒启
# 桩 mount 见到 FAILBIND 即失败：CHROOT_MOUNTS 源目录存在但 bind 挂不上，
# 走降级路径（只读盖子 + WARN），prepare 应 exit 0。
mkdir -p "$T/FAILBIND_src"
if run 0 deg7 -- env CHROOT_MOUNTS="$T/FAILBIND_src|/mnt/shared/fb" sh "$SCRIPT" "$ROOTFS" prepare; then
    # WARN 走脚本 stdout（.out），挂载记录走桩日志（.log）。
    { grep -q 'WARN: workspace mount degraded (bind failed)' "$T/deg7.log.out" 2>/dev/null && \
      grep -q 'MOUNT -t tmpfs -o ro tmpfs' "$T/deg7.log" 2>/dev/null; } \
        && ok "可选 bind 失败走降级路径（只读盖子，不拒启）" \
        || no "可选 bind 失败：降级日志缺失（应有 degraded WARN 与只读 tmpfs 挂载）"
else
    no "可选 bind 失败应降级不拒启（exit=$rc）"
fi

# 8. 卸载顺序：/workspace 必须先于 /dev、/proc 卸载
# （登记表按深度逆序 + 固定名单分批，workspace 在 dev/proc 之前）。
if run 0 ord8 -- sh "$SCRIPT" "$ROOTFS" prepare; then
    ws=$(grep -n "UMOUNT $ROOTFS/workspace$" "$T/ord8.log" | head -1 | cut -d: -f1)
    dv=$(grep -n "UMOUNT $ROOTFS/dev$" "$T/ord8.log" | head -1 | cut -d: -f1)
    pc=$(grep -n "UMOUNT $ROOTFS/proc$" "$T/ord8.log" | head -1 | cut -d: -f1)
    if [ -n "$ws" ] && [ -n "$dv" ] && [ -n "$pc" ] && [ "$ws" -lt "$dv" ] && [ "$ws" -lt "$pc" ]; then
        ok "卸载顺序：workspace 先于 dev、proc"
    else
        no "卸载顺序异常 ws=$ws dev=$dv proc=$pc"
    fi
else
    no "卸载顺序用例：prepare 应成功（exit=$rc）"
fi

# 9. 命名空间标识读不到时必须拒启（fail closed）：提示与行为一致，
# 读不到不能当成"已在私有命名空间"放行，否则挂载会漏进宿主命名空间。
if run 1 nsempty -- env _CHROOT_IN_NS=1 CT_READLINK_EMPTY=1 sh "$SCRIPT" "$ROOTFS" prepare; then
    { ! grep -q "MOUNT -" "$T/nsempty.log" 2>/dev/null; } \
        && ok "命名空间标识读不到时拒启（未挂载）" \
        || no "命名空间标识读不到时应拒启且未挂载"
else
    no "命名空间标识读不到时应拒启 exit 1（exit=$rc）"
fi

echo "----"
echo "summary: pass=$pass fail=$failn"
[ "$failn" = 0 ]
