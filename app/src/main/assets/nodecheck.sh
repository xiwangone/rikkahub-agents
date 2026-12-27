#!/usr/bin/env bash
# NodeCheck: node / IP network quality report. Local only, no upload, no online report.
# Usage: nodecheck.sh [--all | --only=ip,route,hw] [--no-color] [-p] [--full] [--allow-public-ip]
#   (no args, tty)  interactive module menu; Enter/a = all, e.g. "1 3 5"
#   --all           all modules, non-interactive
#   --only=a,b      modules: basic,quality,unlock,ping,route,speed,ipv6,mail (default IP set)
#                   optional: hw,specs,ports,dns,time,security
#   -p              privacy mask (default: mask last two IP octets)
#   --full          show full IP (overrides masking)
#   --cleanup [--yes] [--purge]  remove local cache/history/config/temp; --purge also deletes this script file
set -u
VERSION="0.1.0"
usage() {
cat <<'EOF'
NodeCheck — 节点体检 (IP / 网络质量) (本地运行 · 不上报 · 无在线报告)
IP / network quality check (local only, no upload)

用法 Usage:
  nodecheck.sh                     交互菜单 interactive menu
  nodecheck.sh --all               默认集(IP 面) default IP modules
  nodecheck.sh --everything        全部模块(含机器可选) everything incl. optional
  nodecheck.sh --only=basic,route  指定模块 selected modules

模块 Modules:
  basic 基础信息 | quality IP质量 | unlock 解锁可达 | ping 三网延迟
  route 回程路由(含每跳运营商) | speed 国内测速 | ipv6 IPv6 | mail 邮箱/黑名单
可选 Optional(菜单勾选/--only 指定):
  hw 硬件跑分 | specs 机器规格(宿主机/实际分配) | ports 端口扫描 | dns DNS检测
  time 时间同步 | security 安全基线(只提示不改)

参数 Options:
  --only=a,b       只跑指定模块 only these modules
  --all            默认集 IP 面 (配置 modules 可改默认集) default IP set
  --everything     全部模块含机器可选 everything
  --full           显示完整出口 IP (默认打码后两段; 路由跳点始终完整; 分享打码版仍强制打码) show full egress IP
  -p               出口 IP 打码 (默认; 路由跳点不打码) mask egress IP
  --no-color       无颜色 plain text
  --allow-public-ip 明确允许向第三方查询公网 IP/归属及 IPv6 (非交互运行的显式授权)
  --install-deps   自动补全依赖 install missing deps
  --no-install     不提示装依赖 skip dependency prompt
  --share=masked|full|none  分享文本: 打码/不打码/不分享 (默认打码; masked 强制打码, 不受 --full 影响, 含全部已选模块)
  --json           结构化 JSON 输出 JSON output
  --fail-on-risk=N 风险分>=N 时退出码 3 (CI/巡检用) exit 3 when risk >= N
  --png[=path]     导出 PNG 报告 export PNG (needs python PIL)
  --nodes=file     测速/延迟节点配置 (默认 ~/.nodecheck.conf)
  --check-update   检查新版 (只提示不自动更新) check update only
  --version        版本号 version
  --init-config    生成默认配置 ~/.nodecheck.conf generate default config
  --cleanup        一键清理本机缓存/历史/配置/临时文件 (交互确认 y/N; 默认不删脚本本体) cleanup local data
  --purge          与 --cleanup 合用, 连脚本本体一起删 (二次确认并写明脚本路径) also delete this script file
  --yes            与 --cleanup 合用, 非交互直接清理 confirm cleanup without prompt

反复测试 Repeat runs:
  同一台机器反复测不用重传脚本: 脚本留在本机直接重跑即可, 缓存/历史会自动复用与更新。
  Keep the script on the machine and rerun it directly; no need to re-upload for repeat tests.
  只想清掉旧缓存/历史/配置时跑 --cleanup, 脚本本体保留, 清完可直接再测; 连脚本一起删用 --cleanup --purge。

配置 Config (~/.nodecheck.conf, 命令行优先 CLI wins):
  modules=basic,route,hw        默认模块 default modules
  ping_nodes=电信|1.2.3.4,...   延迟节点 latency nodes
  speed_nodes=清华|https://...  测速节点 speed nodes
  timeout_route=70 timeout_speed=45 timeout_mail=20  模块超时秒数
  mask_octets=2                 IP 打码段数 masked octets
  title=... footer=...          报告标题/落款 title/footer
  theme=clean|dark|none         颜色主题 theme
  png_width=860                 PNG 宽度
  history_keep=7                历史保留份数
  dep_sources=mirror1,mirror2   依赖镜像源列表
  update_url=https://...        更新检查源
  -h, --help       本帮助 this help

菜单 Menu: 多选空格分隔 (如 1 3 5) · a 全选 · c 一键清理 · p 清理+删脚本 · h 帮助 · q 退出 · 回车默认全选
           space-separated multi-select · a=all · c=cleanup · p=cleanup+delete script · h=help · q=quit · Enter=all

示例 Examples:
  nodecheck.sh --only=route,ping
  nodecheck.sh --all --share=masked
  nodecheck.sh --only=hw --no-color
  nodecheck.sh --cleanup          # 交互确认后清理 (不删脚本)
  nodecheck.sh --cleanup --yes    # 非交互直接清理 (不删脚本)
  nodecheck.sh --cleanup --purge  # 清理并连脚本本体一起删 (二次确认)
EOF
}
for arg in "$@"; do
  case "$arg" in
    -h|--help) usage; exit 0;;
    --all|--everything|--full|--no-color|--color|--install-deps|--no-install|-p|--allow-public-ip) ;;
    --only=*|--share=*|--nodes=*|--png|--png=*|--fail-on-risk=*) ;;
    --json|--check-update|--version|--init-config|--cleanup|--yes|--purge) ;;
    *) echo "nodecheck: 未知参数 $arg, 看 --help" >&2; exit 2;;
  esac
done

# ---- one-click cleanup: cache/history/config/temp; --purge also deletes this script ----
resolve_self_path() {
  local src="${BASH_SOURCE[0]:-$0}" dir base
  case "$src" in
    ""|-|bash|/dev/fd/*|/dev/stdin) return 1 ;;
  esac
  case "$src" in
    /*) ;;
    *) src="$PWD/$src" ;;
  esac
  dir=$(dirname -- "$src"); base=$(basename -- "$src")
  dir=$(cd -- "$dir" 2>/dev/null && pwd -P) || return 1
  [ -f "$dir/$base" ] || return 1
  printf '%s/%s\n' "$dir" "$base"
}
cleanup_nodecheck() {
  local yes=0 purge=0 arg cache_dir target found=0 self_path=""
  for arg in "$@"; do
    [ "$arg" = "--yes" ] && yes=1
    [ "$arg" = "--purge" ] && purge=1
  done
  cache_dir="${XDG_CACHE_HOME:-$HOME/.cache}/nodecheck"
  case "$cache_dir" in */nodecheck) ;; *) echo "nodecheck: 缓存路径异常, 拒绝清理: $cache_dir" >&2; exit 2;; esac
  if [ "$purge" -eq 1 ]; then
    self_path=$(resolve_self_path) || { echo "nodecheck: 无法确定脚本本体路径 (经管道/进程替换运行?), 拒绝 --purge, 未做任何清理" >&2; exit 2; }
  fi
  if [ "$purge" -eq 1 ]; then
    echo "NodeCheck 一键清理 + 删除脚本本体 (--purge)"
  else
    echo "NodeCheck 一键清理 (只清本机数据, 默认不删脚本本体; 同机反复测直接重跑脚本即可, 不用重传)"
  fi
  echo "将清理:"
  for target in "$cache_dir" "$HOME/.nodecheck.conf" /tmp/nodecheck-sources.list /tmp/nodecheck-bench-*; do
    if [ -e "$target" ]; then
      found=1
      printf '  %s' "$target"
      du -sh "$target" 2>/dev/null | awk '{printf " (%s)", $1}'
      echo
    fi
  done
  if [ "$purge" -eq 1 ]; then
    found=1
    printf '  %s (脚本本体)' "$self_path"
    du -sh "$self_path" 2>/dev/null | awk '{printf " (%s)", $1}'
    echo
  fi
  if [ "$found" -eq 0 ]; then echo "无可清理项 (缓存/历史/配置/临时文件均不存在)"; exit 0; fi
  if [ "$yes" -ne 1 ]; then
    if [ -t 0 ] && [ -e /dev/tty ]; then
      printf "确认清理以上内容? [y/N] "
      read -r ans < /dev/tty || ans=""
      case "$ans" in y|Y|yes|YES) ;; *) echo "已取消清理"; exit 0;; esac
      if [ "$purge" -eq 1 ]; then
        printf "再次确认: 删除脚本本体 %s ? 删除后本机无此脚本, 需重传才能再测 [y/N] " "$self_path"
        read -r ans2 < /dev/tty || ans2=""
        case "$ans2" in y|Y|yes|YES) ;; *) echo "已取消, 未删除任何内容"; exit 0;; esac
      fi
    else
      if [ "$purge" -eq 1 ]; then
        echo "非交互环境未清理; 确认清理并删除脚本本体 $self_path 请加 --yes: nodecheck.sh --cleanup --purge --yes" >&2
      else
        echo "非交互环境未清理; 确认清理请加 --yes: nodecheck.sh --cleanup --yes" >&2
      fi
      exit 2
    fi
  fi
  rm -rf "$cache_dir"
  rm -f "$HOME/.nodecheck.conf" /tmp/nodecheck-sources.list /tmp/nodecheck-bench-*
  if [ "$purge" -eq 1 ]; then
    rm -f -- "$self_path" || { echo "nodecheck: 脚本本体删除失败: $self_path" >&2; exit 1; }
    echo "清理完成: 缓存/历史(last.json/history-*.json)/ASN 缓存/配置/临时文件已删除, 脚本本体已删除: $self_path"
  else
    echo "清理完成: 缓存/历史(last.json/history-*.json)/ASN 缓存/配置/临时文件已删除, 脚本本体保留可直接重跑"
  fi
  exit 0
}
for arg in "$@"; do
  case "$arg" in --cleanup|--purge) cleanup_nodecheck "$@";; esac
done
for arg in "$@"; do
  case "$arg" in
    --init-config)
      if [ -f "$HOME/.nodecheck.conf" ]; then echo "~/.nodecheck.conf 已存在, 不覆盖"; exit 0; fi
      mkdir -p "$HOME"
      cat > "$HOME/.nodecheck.conf" <<'CONF'
# nodecheck 配置 (命令行参数优先)
# modules=basic,quality,unlock,ping,route,speed,ipv6,mail  # 默认集; 可选 hw,specs,ports,dns,time,security
# ping_nodes=电信|202.96.209.5,联通|210.22.70.3,移动|211.136.112.50
# speed_nodes=清华|https://mirrors.tuna.tsinghua.edu.cn/ubuntu-releases/24.04/  # 目录 URL 自动解析最新 live-server ISO, 不写死版本号
timeout_route=70
timeout_speed=45
timeout_mail=20
mask_octets=2
# title=IP / 网络质量体检
# footer=
theme=clean
png_width=860
history_keep=7
dep_sources=mirrors.tuna.tsinghua.edu.cn,mirrors.aliyun.com,mirrors.ustc.edu.cn
# update_url=https://example.com/nodecheck-version.txt
CONF
      echo "已生成 ~/.nodecheck.conf"; exit 0;;
    --version) echo "NodeCheck $VERSION"; exit 0;;
    --check-update)
      url="${NODECHECK_UPDATE_URL:-}"
      [ -f "$HOME/.nodecheck.conf" ] && url=$(sed -n 's/^update_url=//p' "$HOME/.nodecheck.conf" | head -1)
      if [ -z "$url" ]; then echo "未配置更新源 (设 NODECHECK_UPDATE_URL 或 ~/.nodecheck.conf 的 update_url), 当前版本 $VERSION"; exit 0; fi
      latest=$(curl -s --max-time 8 "$url" | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -1)
      if [ -z "$latest" ]; then echo "检查更新失败 (源无响应), 当前版本 $VERSION";
      elif [ "$latest" = "$VERSION" ]; then echo "已是最新版 $VERSION";
      else echo "有新版 $latest (当前 $VERSION), 请手动更新, 不自动更新"; fi
      exit 0;;
  esac
done
# --only typo check before dependency prompt (fail fast with module list)
for arg in "$@"; do
  case "$arg" in
    --only=*)
      _spec=$(printf '%s' "${arg#--only=}" | tr ',' ' ')
      _bad=""
      for _tok in $_spec; do
        case "${_tok,,}" in
          basic|quality|unlock|ping|route|speed|ipv6|mail|hw|specs|ports|dns|time|security|all|default|ip|net|latency|bench|sys|spec|system|port|ntp|sec) ;;
          *) _bad="$_bad $_tok";;
        esac
      done
      if [ -n "$_bad" ] || [ -z "${_spec// }" ]; then
        echo "nodecheck: --only 未知模块:$_bad" >&2
        echo "可选模块: basic, quality, unlock, ping, route, speed, ipv6, mail, hw, specs, ports, dns, time, security (另: all=全部, default=默认集)" >&2
        echo "示例: nodecheck.sh --only=basic,route" >&2
        exit 2
      fi
      ;;
  esac
done
# Egress-IP and IP-ownership lookups disclose the caller's public IP to third parties.
# Non-interactive runs may explicitly opt in with --allow-public-ip; otherwise ask on a TTY.
NODECHECK_PUBLIC_IP_OPTIN=0
for arg in "$@"; do
  [ "$arg" = "--allow-public-ip" ] && NODECHECK_PUBLIC_IP_OPTIN=1
done
if [ "$NODECHECK_PUBLIC_IP_OPTIN" != "1" ] && [ -t 0 ] && [ -e /dev/tty ]; then
  printf "允许 NodeCheck 向第三方服务查询公网 IP/归属信息？服务方会看到你的公网 IP [y/N] " > /dev/tty
  read -r _nodecheck_ip_consent < /dev/tty || _nodecheck_ip_consent=""
  case "$_nodecheck_ip_consent" in y|Y|yes|YES) NODECHECK_PUBLIC_IP_OPTIN=1;; esac
fi
export NODECHECK_PUBLIC_IP_OPTIN
NODECHECK_JSON_MODE=0
for arg in "$@"; do [ "$arg" = "--json" ] && NODECHECK_JSON_MODE=1; done
NODECHECK_MISSING_DEPENDENCIES=""
export NODECHECK_JSON_MODE NODECHECK_MISSING_DEPENDENCIES
nodecheck_log() {
  if [ "$NODECHECK_JSON_MODE" = "1" ]; then printf '%s\n' "$*" >&2
  else printf '%s\n' "$*"
  fi
}
# ---- dependency check (never installs silently) ----
#   --install-deps  install missing deps without asking
#   --no-install    skip check prompt, run degraded
MISSING=""
command -v python3 >/dev/null 2>&1 || MISSING="$MISSING python3"
command -v curl >/dev/null 2>&1 || MISSING="$MISSING curl"
command -v ping >/dev/null 2>&1 || MISSING="$MISSING ping"
if ! command -v mtr >/dev/null 2>&1 && ! command -v traceroute >/dev/null 2>&1; then
  MISSING="$MISSING mtr/traceroute"
fi
install_deps() {
  local pkgs_apt="python3 curl iputils-ping mtr-tiny traceroute"
  local pkgs_rpm="python3 curl iputils mtr traceroute"
  local pkgs_apk="python3 curl iputils mtr traceroute"
  local SUDO=""; [ "$(id -u)" -ne 0 ] && command -v sudo >/dev/null 2>&1 && SUDO="sudo"
  # source order by egress region: CN -> domestic mirrors first, else official first
  local country=""
  if [ "$NODECHECK_PUBLIC_IP_OPTIN" = "1" ]; then
    country=$(curl -s --max-time 5 "http://ip-api.com/json/?fields=countryCode" 2>/dev/null | sed -n 's/.*"countryCode":"\([A-Z]*\)".*/\1/p')
  fi
  local mirrors="mirrors.tuna.tsinghua.edu.cn mirrors.aliyun.com mirrors.ustc.edu.cn"
  if [ -f "$HOME/.nodecheck.conf" ]; then
    local _ds; _ds=$(sed -n 's/^dep_sources=//p' "$HOME/.nodecheck.conf" | head -1 | tr ',' ' ')
    [ -n "$_ds" ] && mirrors="$_ds"
  fi
  if command -v apt-get >/dev/null 2>&1; then
    echo "使用 apt 安装: $pkgs_apt (出口地区: ${country:-未知})"
    local codename; codename=$(. /etc/os-release 2>/dev/null; echo "${VERSION_CODENAME:-stable}")
    apt_try() {  # $1=label $2=sourcelist-or-empty
      echo "尝试源: $1"
      if [ -n "$2" ]; then
        timeout 180 $SUDO apt-get -o Dir::Etc::sourcelist="$2" -o Dir::Etc::sourceparts=- \
          -o Acquire::http::Timeout=15 -o Acquire::https::Timeout=15 update -qq 2>/dev/null && \
        timeout 300 $SUDO apt-get -o Dir::Etc::sourcelist="$2" -o Dir::Etc::sourceparts=- \
          install -y -qq $pkgs_apt
      else
        timeout 180 $SUDO apt-get -o Acquire::http::Timeout=15 \
          -o Acquire::https::Timeout=15 update -qq && \
        timeout 300 $SUDO apt-get install -y -qq $pkgs_apt
      fi
    }
    apt_mirror() {
      echo "deb https://$1/debian $codename main" > /tmp/nodecheck-sources.list
      echo "deb https://$1/ubuntu $codename main universe" >> /tmp/nodecheck-sources.list
      apt_try "国内镜像 $1" /tmp/nodecheck-sources.list
    }
    if [ "$country" = "CN" ]; then
      for m in $mirrors; do apt_mirror "$m" && { echo "已用源: $m"; return 0; }; echo "源 $m 失败, 回退下一个..."; done
      apt_try "官方源" "" && { echo "已用源: 官方源"; return 0; }
    else
      apt_try "官方源" "" && { echo "已用源: 官方源"; return 0; }
      for m in $mirrors; do apt_mirror "$m" && { echo "已用源: $m"; return 0; }; echo "源 $m 失败, 回退下一个..."; done
    fi
    return 1
  elif command -v dnf >/dev/null 2>&1; then
    $SUDO dnf install -y $pkgs_rpm || $SUDO dnf install -y --disablerepo='*' \
      --repofrompath=mirror,https://mirrors.aliyun.com/centos/\$releasever/BaseOS/\$basearch/os/ $pkgs_rpm
  elif command -v yum >/dev/null 2>&1; then
    $SUDO yum install -y $pkgs_rpm
  elif command -v apk >/dev/null 2>&1; then
    $SUDO apk add --no-cache $pkgs_apk || \
      $SUDO apk add --no-cache --repository https://mirrors.tuna.tsinghua.edu.cn/alpine/latest-stable/main $pkgs_apk
  else
    echo "未找到包管理器 (apt/dnf/yum/apk), 无法自动补全"; return 1
  fi
}
if [ -n "$MISSING" ]; then
  NODECHECK_MISSING_DEPENDENCIES="$MISSING"
  export NODECHECK_MISSING_DEPENDENCIES
  nodecheck_log "nodecheck: 缺少依赖:$MISSING (相关模块将降级/跳过)"
  DO_INSTALL=""
  case " $* " in *" --install-deps "*) DO_INSTALL=1;; *" --no-install "*) DO_INSTALL=0;; esac
  if [ -z "$DO_INSTALL" ] && [ "$NODECHECK_JSON_MODE" = "1" ]; then DO_INSTALL=0; fi
  if [ -z "$DO_INSTALL" ] && [ -t 0 ] && [ -e /dev/tty ]; then
    printf "是否补全安装? [y/N] "
    read -r ans < /dev/tty || ans=""
    case "$ans" in y|Y|yes|YES) DO_INSTALL=1;; *) DO_INSTALL=0;; esac
  fi
  if [ "$DO_INSTALL" = "1" ]; then
    if [ "$NODECHECK_JSON_MODE" = "1" ]; then
      if install_deps >&2; then
        nodecheck_log "依赖安装完成, 校验:"
        for c in python3 curl ping mtr traceroute; do
          command -v $c >/dev/null 2>&1 && nodecheck_log "  $c OK" || nodecheck_log "  $c 仍缺失"
        done
      else
        nodecheck_log "依赖安装失败, 继续降级运行 (不中断)"
      fi
    elif install_deps; then
      echo "依赖安装完成, 校验:"
      for c in python3 curl ping mtr traceroute; do
        command -v $c >/dev/null 2>&1 && echo "  $c OK" || echo "  $c 仍缺失"
      done
    else
      echo "依赖安装失败, 继续降级运行 (不中断)"
    fi
  elif [ -z "$DO_INSTALL" ]; then
    echo "非交互环境未自动安装; 加 --install-deps 可自动补全, --no-install 跳过提示"
  fi
fi
if ! command -v python3 >/dev/null 2>&1; then
  if [ "$NODECHECK_JSON_MODE" = "1" ]; then
    printf '{"status":"failed","error":{"code":"dependency_missing","dependency":"python3","message":"未找到 python3，无法运行完整诊断"},"hint":"安装 python3 后重试；未生成诊断报告"}\n'
    exit 2
  fi
  echo "nodecheck: 未找到 python3, 降级基础模式"
  if [ "$NODECHECK_PUBLIC_IP_OPTIN" = "1" ]; then
    echo "出口 IP: $(curl -s --max-time 6 https://api.ipify.org 2>/dev/null || echo 未知)"
  else
    echo "出口 IP: 未查询 (未授权)"
  fi
  ping -c 3 -W 2 202.96.209.5 2>/dev/null | tail -2 || echo "ping 不可用"
  echo "装 python3 后可跑完整体检"
  exit 0
fi
NODECHECK_SELF_PATH=$(resolve_self_path 2>/dev/null || true); export NODECHECK_SELF_PATH
exec python3 - "$@" <<'PYEOF'
import json, os, platform, re, shutil, socket, subprocess, sys, urllib.request, urllib.error
ARGS = sys.argv[1:]
FAIL_ON_RISK = None
for _a in ARGS:
    if _a.startswith("--fail-on-risk="):
        try:
            FAIL_ON_RISK = int(_a.split("=", 1)[1])
        except ValueError:
            print("nodecheck: --fail-on-risk 需要整数 N", file=sys.stderr)
            sys.exit(2)
PUBLIC_IP_OPTIN = os.environ.get("NODECHECK_PUBLIC_IP_OPTIN") == "1"
MISSING_DEPENDENCIES = os.environ.get("NODECHECK_MISSING_DEPENDENCIES", "").strip()
DEPENDENCY_WARNINGS = ([f"缺少依赖:{MISSING_DEPENDENCIES}，相关模块将降级/跳过"]
                       if MISSING_DEPENDENCIES else [])
NO_COLOR = "--no-color" in ARGS or not sys.stdout.isatty() and "--color" not in ARGS
# When piped for capture, caller can pass --color to keep ANSI.
if "--color" in ARGS:
    NO_COLOR = False
MASK = "--full" not in ARGS  # -p is the default behaviour

MODULES = [("basic", "基础信息"), ("quality", "IP 质量"), ("unlock", "解锁可达"),
           ("ping", "三网延迟"), ("route", "回程路由"), ("speed", "国内测速"),
           ("ipv6", "IPv6"), ("mail", "邮箱端口/黑名单"),
           ("hw", "硬件跑分*"), ("specs", "机器规格*"), ("ports", "端口扫描*"),
           ("dns", "DNS 检测*"), ("time", "时间同步*"), ("security", "安全基线*")]
ALL_KEYS = [k for k, _ in MODULES]
DEFAULT_KEYS = ["basic", "quality", "unlock", "ping", "route", "speed", "ipv6", "mail"]
ALIASES = {"ip": "basic", "net": "ping", "latency": "ping", "bench": "hw",
           "sys": "specs", "spec": "specs", "system": "specs", "port": "ports",
           "ntp": "time", "sec": "security"}
def parse_only(spec, strict=False):
    keys = []
    bad = []
    for tok in re.split(r"[,\s]+", spec.strip()):
        if not tok:
            continue
        k = ALIASES.get(tok.lower(), tok.lower())
        if k == "all":
            return list(ALL_KEYS)
        if k == "default":
            return list(DEFAULT_KEYS)
        if k in ALL_KEYS:
            if k not in keys:
                keys.append(k)
        else:
            bad.append(tok)
    if bad:
        msg = (f"nodecheck: --only 未知模块: {', '.join(bad)}\n"
               f"可选模块: {', '.join(ALL_KEYS)} (另: all=全部, default=默认集)\n"
               "示例: nodecheck.sh --only=basic,route")
        if strict:
            print(msg, file=sys.stderr)
            sys.exit(2)
        print(msg, file=sys.stderr)
    return keys
SELECTED = None
CLI_DEFAULT = False  # --all = default set, config modules may redefine it
for a in ARGS:
    if a.startswith("--only="):
        SELECTED = parse_only(a.split("=", 1)[1], strict=True)
        if not SELECTED:
            print("nodecheck: --only 不能为空\n可选模块: " + ", ".join(ALL_KEYS)
                  + " (另: all=全部, default=默认集)", file=sys.stderr)
            sys.exit(2)
    elif a == "--all":
        SELECTED = list(DEFAULT_KEYS); CLI_DEFAULT = True
    elif a == "--everything":
        SELECTED = list(ALL_KEYS)
if SELECTED is None:
    if sys.stdout.isatty() and os.path.exists("/dev/tty"):
        # interactive menu (read from tty: stdin is the heredoc)
        print("\033[36m" + "═" * 46 + "\033[0m")
        print("  NodeCheck 模块选择 (回车=默认 IP 面, *=机器可选)")
        for i, (k, label) in enumerate(MODULES, 1):
            print(f"    {i}. {label:<12} {k}" + ("" if k in DEFAULT_KEYS else "  (可选)"))
        print("  多选空格分隔 · a 全部(含可选) · c 一键清理 · p 清理+删脚本 · h 帮助 · q 退出 · 回车默认 IP 面")
        choice = ""
        while True:
            try:
                with open("/dev/tty", "r") as tty:
                    sys.stdout.write("  选择 [a]: "); sys.stdout.flush()
                    choice = tty.readline().strip()
            except Exception:
                choice = ""
            if choice.lower() in ("h", "help", "?"):
                print("  用法: 输入编号多选如 1 3 5; 回车默认 IP 面; a 全部含机器可选; c 一键清理; p 清理+删脚本; q 退出")
                print("  同机反复测不用重传脚本, 直接重跑即可; c 只清缓存/历史/配置/临时文件不删脚本; p 连脚本本体一起删(二次确认)")
                print("  参数: --only=basic,specs --all(默认集) --everything --full(完整IP)")
                print("  模块: " + ", ".join(ALL_KEYS))
                continue
            if choice.lower() in ("c", "cleanup", "p", "purge"):
                _cache = os.path.join(os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache"), "nodecheck")
                _targets = [p for p in [_cache, os.path.expanduser("~/.nodecheck.conf"),
                                        "/tmp/nodecheck-sources.list"] if os.path.exists(p)]
                try:
                    _targets += [os.path.join("/tmp", f) for f in os.listdir("/tmp")
                                 if f.startswith("nodecheck-bench-")]
                except Exception:
                    pass
                _purge = choice.lower() in ("p", "purge")
                _self = os.environ.get("NODECHECK_SELF_PATH", "")
                if _purge and not (_self and os.path.isfile(_self)):
                    print("  无法确定脚本本体路径, 拒绝删除脚本, 未做任何清理"); sys.exit(2)
                if _purge:
                    print("  一键清理 + 删除脚本本体")
                else:
                    print("  一键清理 (不删脚本本体; 同机反复测直接重跑脚本即可, 不用重传)")
                if not _targets and not _purge:
                    print("  无可清理项"); sys.exit(0)
                for _p in _targets:
                    print(f"    {_p}")
                if _purge:
                    print(f"    {_self} (脚本本体)")
                try:
                    with open("/dev/tty", "r") as tty:
                        sys.stdout.write("  确认清理以上内容? [y/N] "); sys.stdout.flush()
                        _ans = tty.readline().strip()
                except Exception:
                    _ans = ""
                if _ans.lower() not in ("y", "yes"):
                    print("已取消清理"); sys.exit(0)
                if _purge:
                    try:
                        with open("/dev/tty", "r") as tty:
                            sys.stdout.write(f"  再次确认: 删除脚本本体 {_self} ? 删除后需重传才能再测 [y/N] "); sys.stdout.flush()
                            _ans2 = tty.readline().strip()
                    except Exception:
                        _ans2 = ""
                    if _ans2.lower() not in ("y", "yes"):
                        print("已取消, 未删除任何内容"); sys.exit(0)
                for _p in _targets:
                    try:
                        if os.path.isdir(_p) and not os.path.islink(_p):
                            shutil.rmtree(_p)
                        else:
                            os.remove(_p)
                    except Exception as _e:
                        print(f"  清理失败 {_p}: {_e}")
                if _purge:
                    try:
                        os.remove(_self)
                    except Exception as _e:
                        print(f"  脚本本体删除失败 {_self}: {_e}"); sys.exit(1)
                    print(f"清理完成: 缓存/历史/ASN 缓存/配置/临时文件已删除, 脚本本体已删除: {_self}")
                else:
                    print("清理完成: 缓存/历史/ASN 缓存/配置/临时文件已删除, 脚本本体保留可直接重跑")
                sys.exit(0)
            if choice.lower() in ("q", "quit", "exit"):
                print("已退出"); sys.exit(0)
            break
        if choice.lower() in ("a", "all", "everything"):
            SELECTED = list(ALL_KEYS)
        elif choice == "":
            SELECTED = list(DEFAULT_KEYS); CLI_DEFAULT = True
        else:
            SELECTED = []
            for tok in re.split(r"[,\s]+", choice):
                if tok.isdigit() and 1 <= int(tok) <= len(MODULES):
                    SELECTED.append(MODULES[int(tok) - 1][0])
                else:
                    SELECTED += parse_only(tok)
            SELECTED = list(dict.fromkeys(SELECTED)) or list(DEFAULT_KEYS)
    else:
        SELECTED = list(DEFAULT_KEYS); CLI_DEFAULT = True
def on(key):
    return key in SELECTED
JSON_MODE = "--json" in ARGS
PNG_PATH = None
for _a in ARGS:
    if _a == "--png": PNG_PATH = "nodecheck-report.png"
    elif _a.startswith("--png="): PNG_PATH = _a.split("=",1)[1]
# node config: ~/.nodecheck.conf or --nodes=file
#   ping_nodes=电信|1.2.3.4,联通|5.6.7.8
#   speed_nodes=清华|https://...,阿里|https://...
CONF = {}
_conf_path = os.path.expanduser("~/.nodecheck.conf")
for _a in ARGS:
    if _a.startswith("--nodes="): _conf_path = _a.split("=",1)[1]
try:
    for _line in open(_conf_path, encoding="utf-8"):
        if "=" in _line and not _line.strip().startswith("#"):
            _k,_v = _line.strip().split("=",1); CONF[_k.strip()] = _v.strip()
except Exception:
    pass
def conf_int(key, default):
    try: return int(CONF.get(key, default))
    except Exception: return default
if CLI_DEFAULT and CONF.get("modules"):
    # config modules redefine the default set (Enter / --all / non-tty)
    _m = parse_only(CONF["modules"])
    if _m: SELECTED = _m
MASK_OCTETS = conf_int("mask_octets", 2) if MASK else 0
if CONF.get("theme") == "none" and "--color" not in ARGS:
    NO_COLOR = True
TITLE = CONF.get("title") or "NodeCheck 节点体检"
FOOTER = CONF.get("footer") or ""
def conf_nodes(key):
    out=[]
    for part in CONF.get(key,"").split(","):
        if "|" in part:
            n,u = part.split("|",1); out.append((n.strip(), u.strip()))
    return out

def c(code, s):
    return s if NO_COLOR else f"\033[{code}m{s}\033[0m"
def bold(s): return c("1", s)
def green(s): return c("32", s)
def yellow(s): return c("33", s)
def red(s): return c("31", s)
def cyan(s): return c("36", s)
def dim(s): return c("2", s)

def fetch(url, timeout=6):
    req = urllib.request.Request(url, headers={"User-Agent": "nodecheck/0.1.0"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.status, r.read().decode("utf-8", "replace")

def fetch_json(url, timeout=6):
    _, body = fetch(url, timeout)
    return json.loads(body)

def mask_ip(ip):
    if not MASK or not ip:
        return ip or "-"
    return mask_ip_always(ip)

def mask_ip_always(ip):
    # forced mask for masked share text; ignores --full (item: Full+masked leak)
    if not ip:
        return "-"
    parts = ip.split(".")
    if len(parts) == 4:
        n = conf_int("mask_octets", 2)
        return ".".join(parts[:4-n] + ["*"]*n) if 0 < n < 4 else ip
    return ip[:6] + "***"

def mask_ipv6_always(a):
    if not a:
        return "无 / 不通"
    parts = a.split(":")
    return ":".join(parts[:2]) + ":*:*:*:*"

def _pad_risk(s, width=12):
    import unicodedata as _u
    dw = sum(2 if _u.east_asian_width(ch) in "WF" else 1 for ch in s)
    return s + " " * max(0, width - dw)

def bar(score, width=24):
    # score 0-100 risk
    if score is None:
        return dim("░" * width)
    filled = int(round(score / 100 * width))
    s = "█" * filled + "░" * (width - filled)
    if score < 30: return green(s)
    if score < 60: return yellow(s)
    return red(s)

# ---------- collect ----------
ip = ""
IP_SOURCES_TRIED = []
info, who, co = {}, {}, {}
if PUBLIC_IP_OPTIN:
    for url in ("https://api.ipify.org", "https://ident.me", "https://ifconfig.me/ip",
                "https://icanhazip.com", "https://api.ip.sb/ip"):
        IP_SOURCES_TRIED.append(url)
        try:
            _, body = fetch(url, 5)
            cand = body.strip()
            if re.match(r"^\d+\.\d+\.\d+\.\d+$", cand):
                ip = cand; break
        except Exception:
            pass
    IP_SOURCES_TRIED.append('ip-api.com')
    try:
        info = fetch_json(f"http://ip-api.com/json/{ip}?fields=status,country,regionName,city,isp,org,as,hosting,proxy,mobile,query", 6)
    except Exception:
        pass
    IP_SOURCES_TRIED.append('ipwho.is')
    try:
        who = fetch_json(f"https://ipwho.is/{ip}", 6)
    except Exception:
        pass
    IP_SOURCES_TRIED.append('ipapi.co')
    try:
        co = fetch_json(f"https://ipapi.co/{ip}/json/", 6)
    except Exception:
        pass
    # derive egress IP from whichever source answered (ipify 失败时
    # 旧版留空且给假结论; 现在多源回退, 全失败明确标未知)
    if not ip:
        ip = (info.get("query") or (who.get("ip") if isinstance(who, dict) else "")
              or co.get("ip") or "")
    if not ip or not (info or who or co):
        for _url in ("https://ipwho.is/", "https://ipapi.co/json/",
                     "http://ip-api.com/json/?fields=status,country,regionName,city,isp,org,as,hosting,proxy,mobile,query"):
            IP_SOURCES_TRIED.append(_url)
            try:
                _d = fetch_json(_url, 6)
            except Exception:
                continue
            if not isinstance(_d, dict):
                continue
            if _d.get("query") and not info:
                info = _d
            elif _d.get("ip") and _d.get("connection") and not who:
                who = _d
            elif _d.get("ip") and not co:
                co = _d
            if not ip:
                ip = _d.get("query") or _d.get("ip") or ""
            if ip and (info or who or co):
                break
# a source that answered with an error payload is not evidence:
# drop it so type/risk fall back to unknown instead of a fake conclusion
if isinstance(info, dict) and info.get("status") not in (None, "success"):
    info = {}
if isinstance(info, dict) and info and not info.get("query") and not info.get("country"):
    info = {}
if isinstance(who, dict) and who.get("success") is False:
    who = {}
if isinstance(who, dict) and who and not who.get("ip") and not who.get("connection"):
    who = {}
if isinstance(co, dict) and co.get("error"):
    co = {}
if isinstance(co, dict) and co and not co.get("ip") and not co.get("org") and not co.get("country_name"):
    co = {}
ip_query_ok = bool(ip and (info or who or co))
IP_QUERY_SKIPPED = not PUBLIC_IP_OPTIN

hosting_votes = []
if info and "hosting" in info:
    hosting_votes.append(bool(info.get("hosting")))
conn = (who.get("connection") or {}) if isinstance(who, dict) else {}
sec = (who.get("security") or {}) if isinstance(who, dict) else {}
if sec and "hosting" in sec:
    hosting_votes.append(bool(sec.get("hosting")))
_org_text = " ".join(str(x or "") for x in (co.get("org"), info.get("org"), info.get("isp"),
                                             info.get("as"), conn.get("org"))).lower()
if _org_text.strip():
    hosting_votes.append(any(k in _org_text for k in
        ("hosting","host","nap","colo","cloud","server","datacenter","data center","vps",
         "dedicated","amazon","google","microsoft","ovh","hetzner","digitalocean",
         "linode","vultr","frantech","psychz","cogent")))
_asn_m = re.search(r"AS(\d+)", str(info.get("as") or ""))
_asn_num = int(_asn_m.group(1)) if _asn_m else (conn.get("asn") if isinstance(conn.get("asn"), int) else None)
_DC_ASNS = {53340, 53667, 16509, 14618, 15169, 8075, 14061, 16276, 24940,
            20473, 63949, 51167, 9009, 212238, 51167, 60781, 136787}
if _asn_num in _DC_ASNS:
    hosting_votes.append(True)
proxy_flag = bool(info.get("proxy")) or bool(sec.get("proxy")) or bool(sec.get("vpn")) or bool(sec.get("tor"))
mobile_flag = bool(info.get("mobile"))
hosting = hosting_votes.count(True) >= 1 and hosting_votes.count(True) >= hosting_votes.count(False)

if not ip_query_ok or not hosting_votes:
    ip_type, risk = "未知 (IP 查询失败)", None
elif proxy_flag:
    ip_type, risk = "代理/VPN 特征", 75
elif hosting:
    ip_type, risk = "机房 IP", 45
elif mobile_flag:
    ip_type, risk = "移动网络", 15
else:
    # 0 hosting votes is absence of evidence, not proof of residential
    ip_type, risk = "未检出机房特征", 20
if sec.get("tor") and risk is not None:
    risk = 95

def unlock(name, url):
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"}, method="GET")
        with urllib.request.urlopen(req, timeout=7) as r:
            body = r.read(4096).decode("utf-8", "replace")
            return r.status, body
    except urllib.error.HTTPError as e:
        return e.code, ""
    except Exception:
        return 0, ""

unlocks = []
for name, url in ([] if not on("unlock") else [("TikTok", "https://www.tiktok.com/"),
                  ("Netflix", "https://www.netflix.com/title/80018499"),
                  ("YouTube", "https://www.youtube.com/"),
                  ("ChatGPT", "https://chatgpt.com/"),
                  ("Disney+", "https://www.disneyplus.com/"),
                  ("Spotify", "https://open.spotify.com/")]):
    code, body = unlock(name, url)
    if code == 0:
        unlocks.append((name, red("不可达"), "-"))
    elif code in (403, 451):
        unlocks.append((name, yellow("受限"), str(code)))
    elif 200 <= code < 400:
        unlocks.append((name, green("可达"), str(code)))
    else:
        unlocks.append((name, yellow("异常"), str(code)))

def ping(host):
    exe = shutil.which("ping")
    if not exe:
        import time as _t
        try:
            t0 = _t.time()
            with socket.create_connection((host, 53), timeout=3):
                return (_t.time() - t0) * 1000
        except Exception:
            return None
    try:
        out = subprocess.run([exe, "-c", "3", "-W", "2", host],
                             capture_output=True, text=True, timeout=12).stdout
    except Exception:
        return None
    m = re.search(r"(?:rtt|round-trip).*?=\s*[\d.]+/([\d.]+)/", out)
    if m:
        return float(m.group(1))
    times = re.findall(r"time[=<]([\d.]+)\s*ms", out)
    return sum(map(float, times)) / len(times) if times else None

nets = conf_nodes("ping_nodes") or [("电信", "202.96.209.5"), ("联通", "210.22.70.3"), ("移动", "211.136.112.50")]
pings = [(n, h, ping(h)) for n, h in nets] if on("ping") else []

# ---------- route (server -> CN nodes = return path) ----------
# Line heuristics by well-known backbone prefixes:
#   CN2 (AS4809) 59.43.*, 163 (AS4134) 202.97.*,
#   9929 (AS9929) 210.22.*/218.105.*, 4837 (AS4837) 219.158.*,
#   CMI (AS58453) 223.118.*/223.120.*, CMNET (AS9808) 211.136.*
LINE_RULES = [
    ("59.43.", "电信 CN2 (AS4809)"),
    ("202.97.", "电信 163 (AS4134)"),
    ("210.22.", "联通 9929 (AS9929)"),
    ("218.105.", "联通 9929 (AS9929)"),
    ("219.158.", "联通 4837 (AS4837)"),
    ("223.118.", "移动 CMI (AS58453)"),
    ("223.120.", "移动 CMI (AS58453)"),
    ("211.136.", "移动 CMNET (AS9808)"),
]
def classify_line(hops, operators=None):
    # hops: [(ip_or_None, latency_ms_or_None)]; operators: {ip: (op, region)}
    seen = []
    for h, _lat in hops:
        if not h:
            continue
        for pref, label in LINE_RULES:
            if h.startswith(pref) and label not in seen:
                seen.append(label)
    if seen:
        return " → ".join(seen)
    # no backbone prefix hit: fall back to the operator sequence along the path
    ops = []
    for h, _lat in hops:
        op = ((operators or {}).get(h) or ("", ""))[0]
        if op and op not in ops and "内网" not in op:
            ops.append(op)
    if ops:
        return "未识别骨干 · 运营商: " + " → ".join(ops[:4])
    return "未识别（跳点未命中已知骨干网段）"

def mask_hop(h):
    # Public backbone hops shown in full; private/reserved hops (own LAN /
    # vendor NAT internals) masked in masked mode and masked share text.
    if not h:
        return "*"
    if MASK:
        try:
            import ipaddress as _ipa
            _o = _ipa.ip_address(h)
            if _o.is_private or _o.is_reserved or _o.is_loopback or _o.is_link_local:
                return mask_ip_always(h)
        except Exception:
            pass
    return h

def trace_tool(host, budget=40):
    """mtr > traceroute > python TTL probe.
    Returns (tool, [(hop_ip_or_None, latency_ms_or_None)]).
    budget caps the whole probe so the route module has a hard total limit."""
    import time as _bt
    _deadline = _bt.time() + budget
    def _left():
        return max(0.0, _deadline - _bt.time())
    mtr = shutil.which("mtr")
    if mtr:
        try:
            out = subprocess.run([mtr, "--report", "--no-dns", "-c", "2", "-m", "20", host],
                                 capture_output=True, text=True, timeout=max(1, min(40, _left()))).stdout
            hops = []
            for line in out.splitlines():
                #  1.|-- 10.0.0.1   0.0%     2    1.2   1.3   1.1   1.5
                # columns after host: Loss% Snt Last Avg Best Wrst (ms)
                m = re.match(r"\s*\d+\.\|--\s+(\S+)\s+([\d.]+)%\s+\d+\s+([\d.]+)\s+([\d.]+)", line)
                if m:
                    hops.append((None if m.group(1) == "???" else m.group(1),
                                 float(m.group(4)) if m.group(1) != "???" else None))
                    continue
                m = re.match(r"\s*\d+\.\|--\s+(\S+)", line)
                if m:
                    hops.append((None if m.group(1) == "???" else m.group(1), None))
            if hops:
                return "mtr", hops
        except Exception:
            pass
    tr = shutil.which("traceroute")
    if tr:
        try:
            out = subprocess.run([tr, "-n", "-m", "20", "-w", "1", "-q", "1", host],
                                 capture_output=True, text=True, timeout=max(1, min(40, _left()))).stdout
            hops = []
            for line in out.splitlines()[1:]:
                m = re.search(r"(\d+\.\d+\.\d+\.\d+)", line)
                times = re.findall(r"([\d.]+)\s*ms", line)
                lat = sum(map(float, times)) / len(times) if times else None
                hops.append((m.group(1) if m else None, lat if m else None))
            if hops:
                return "traceroute", hops
        except Exception:
            pass
    # python UDP TTL probe (needs raw ICMP socket, usually root)
    try:
        import time as _time
        recv = socket.socket(socket.AF_INET, socket.SOCK_RAW, socket.IPPROTO_ICMP)
        hops = []
        for ttl in range(1, 21):
            if _left() <= 0:
                break
            recv.settimeout(max(0.1, min(1.0, _left())))
            send = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
            send.setsockopt(socket.SOL_IP, socket.IP_TTL, ttl)
            t0 = _time.time()
            send.sendto(b"", (host, 33434 + ttl))
            send.close()
            try:
                _, addr = recv.recvfrom(512)
                hops.append((addr[0], (_time.time() - t0) * 1000))
                if addr[0] == host:
                    break
            except socket.timeout:
                hops.append((None, None))
        recv.close()
        if any(h for h, _ in hops):
            return "python-ttl", hops
    except Exception:
        pass
    return None, []

# ---------- hop operator (ASN) lookup: batch API + local cache ----------
# Public batch endpoint, one request for all hops; 7-day on-disk cache.
# Any failure/timeout degrades to IP-only display (operator "-").
def lookup_operators(hop_ips):
    import ipaddress, time as _time
    result = {}  # ip -> (operator, region)
    want = []
    for addr in dict.fromkeys(hop_ips):
        if not addr:
            continue
        try:
            ipobj = ipaddress.ip_address(addr)
        except Exception:
            continue
        if ipobj.is_private or ipobj.is_reserved or ipobj.is_loopback or ipobj.is_link_local:
            result[addr] = ("内网/保留地址", "-")
        else:
            want.append(addr)
    if not want:
        return result
    cache_path = os.path.join(
        os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache"),
        "nodecheck", "asn-cache.json")
    cache = {}
    try:
        with open(cache_path, encoding="utf-8") as f:
            cache = json.load(f)
    except Exception:
        cache = {}
    now = _time.time()
    todo = []
    for addr in want:
        ent = cache.get(addr)
        if (ent and now - ent.get("ts", 0) < 7 * 86400 and ent.get("op")
                and ent.get("region")):
            result[addr] = (ent["op"], ent["region"])
        else:
            todo.append(addr)
    if todo and not IP_QUERY_SKIPPED:
        try:
            payload = json.dumps(
                [{"query": a, "fields": "status,query,as,org,isp,countryCode,regionName,city"} for a in todo]
            ).encode("utf-8")
            req = urllib.request.Request(
                "http://ip-api.com/batch", data=payload,
                headers={"Content-Type": "application/json",
                         "User-Agent": "nodecheck/0.1.0"})
            with urllib.request.urlopen(req, timeout=6) as r:
                rows = json.loads(r.read().decode("utf-8", "replace"))
            for row in rows if isinstance(rows, list) else []:
                if not isinstance(row, dict) or row.get("status") != "success":
                    continue
                addr = row.get("query", "")
                as_field = str(row.get("as", "")).strip()       # "AS4134 Chinanet"
                asn = as_field.split(" ")[0] if as_field else ""
                name = str(row.get("org") or row.get("isp")
                           or as_field[len(asn):].strip()).strip()
                op = (asn + " " + name).strip()
                region = " ".join(x for x in (row.get("countryCode", ""),
                                              row.get("city") or row.get("regionName", ""))
                                  if x).strip() or "-"
                if addr and op:
                    result[addr] = (op, region)
                    cache[addr] = {"op": op, "region": region, "ts": now}
            try:
                os.makedirs(os.path.dirname(cache_path), exist_ok=True)
                with open(cache_path, "w", encoding="utf-8") as f:
                    json.dump(cache, f, ensure_ascii=False)
            except Exception:
                pass
        except Exception:
            pass  # timeout/failure: operator stays "-" for uncached hops
    return result

import concurrent.futures
routes = []
hop_operators = {}
ROUTE_TIMEOUT = conf_int("timeout_route", 70)
if on("route"):
    print(f"回程路由: 并行探测 {len(nets)} 个节点 (总上限 {ROUTE_TIMEOUT}s; "
          "ICMP 被过滤时跳点可能全为 *, 不代表链路不通)...",
          file=sys.stderr, flush=True)
    _ex = concurrent.futures.ThreadPoolExecutor(max_workers=3)
    try:
        routes = list(_ex.map(lambda nh: (nh[0], nh[1]) + trace_tool(nh[1], ROUTE_TIMEOUT),
                              nets, timeout=ROUTE_TIMEOUT))
        print("回程路由: 探测完成, 查询跳点运营商...", file=sys.stderr, flush=True)
    except Exception:
        print(f"回程路由: 超过总上限 {ROUTE_TIMEOUT}s, 已跳过剩余探测",
              file=sys.stderr, flush=True)
        routes = [(n, h, "timeout", []) for n, h in nets]
    finally:
        try:
            _ex.shutdown(wait=False, cancel_futures=True)
        except TypeError:
            _ex.shutdown(wait=False)
    hop_operators = lookup_operators(
        [h for _n, _host, _t, hops in routes for h, _lat in hops])

# ---------- hardware bench (light) ----------
import hashlib, tempfile, time
BENCH_N = 60000 if (os.cpu_count() or 1) >= 2 else 30000
def cpu_work(n=None):
    n = n or BENCH_N
    h = b"x" * 1024
    for _ in range(n):
        h = hashlib.sha256(h).digest() * 32
    return len(h)
def bench_cpu():
    t0 = time.time(); cpu_work(); single = time.time() - t0
    multi = None
    try:
        import multiprocessing as mp
        nproc = min(os.cpu_count() or 1, 8)
        if nproc > 1:
            ctx = mp.get_context("fork")
            t0 = time.time()
            with ctx.Pool(nproc) as pool:
                pool.map(cpu_work, [BENCH_N] * nproc)
            multi = time.time() - t0
    except Exception:
        pass
    # score: ops/sec scaled, higher better
    s_score = int(BENCH_N / single) if single else 0
    m_score = int(BENCH_N * min(os.cpu_count() or 1, 8) / multi) if multi else None
    return s_score, m_score
def bench_mem():
    size = 128 * 1024 * 1024
    src = bytearray(b"\x5a" * size)
    t0 = time.time(); dst = bytearray(src); dt = time.time() - t0
    return size / dt / 1e9 if dt else 0  # GB/s
def bench_disk():
    size = 64 * 1024 * 1024
    data = os.urandom(1024 * 1024)
    fd, path = tempfile.mkstemp(prefix="nodecheck-bench-")
    try:
        t0 = time.time()
        with os.fdopen(fd, "wb") as f:
            for _ in range(size // len(data)):
                f.write(data)
            f.flush(); os.fsync(f.fileno())
        w = size / (time.time() - t0) / 1e6
        t0 = time.time()
        with open(path, "rb") as f:
            while f.read(1024 * 1024):
                pass
        r = size / (time.time() - t0) / 1e6
        return w, r
    except Exception:
        return None, None
    finally:
        try: os.unlink(path)
        except Exception: pass
cpu_single, cpu_multi = bench_cpu() if on("hw") else (0, None)
mem_bw = bench_mem() if on("hw") else 0
disk_w, disk_r = bench_disk() if on("hw") else (None, None)

# ---------- domestic download speed (mirrors, all https/443) ----------
def resolve_speed_url(url):
    # directory URL -> latest live-server ISO in the listing, so the
    # point-release version is never hard-coded (old versions 404 on rotation)
    if not url.endswith("/"):
        return url
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "nodecheck/0.1.0"})
        with urllib.request.urlopen(req, timeout=6) as r:
            listing = r.read(262144).decode("utf-8", "replace")
        names = sorted(set(re.findall(
            r"ubuntu-\d+\.\d+(?:\.\d+)?-live-server-amd64\.iso", listing)),
            key=lambda n: tuple(int(x) for x in
                                re.match(r"ubuntu-([\d.]+)-", n).group(1).split(".")))
        if names:
            return url + names[-1]
    except Exception:
        pass
    return url

def dl_speed(name, url):
    cap = 8 * 1024 * 1024
    url = resolve_speed_url(url)
    if url.endswith("/"):
        return name, None
    for _use_range in (True, False):
     try:
        _hdrs = {"User-Agent": "nodecheck/0.1.0"}
        if _use_range:
            _hdrs["Range"] = f"bytes=0-{cap-1}"
        req = urllib.request.Request(url, headers=_hdrs)
        t0 = time.time(); got = 0
        with urllib.request.urlopen(req, timeout=20) as r:
            while got < cap:
                chunk = r.read(min(262144, cap - got))
                if not chunk:
                    break
                got += len(chunk)
                if time.time() - t0 > 20:
                    break
        dt = time.time() - t0
        if got:
            return name, got / dt / 1e6 if dt else None
     except Exception:
        continue
    return name, None
speed_nodes = [
    ("清华镜像", "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-releases/24.04/"),
    ("网易镜像", "https://mirrors.163.com/ubuntu-releases/24.04/"),
    ("中科大镜像", "https://mirrors.ustc.edu.cn/ubuntu-releases/24.04/"),
    # 443 source: some cloud PCs block outbound 80, mirrors that 302 to
    # http (e.g. Aliyun iso-os) fail there; NJU serves ISO over https
    ("南大镜像", "https://mirror.nju.edu.cn/ubuntu-releases/24.04/"),
]
speed_nodes = conf_nodes("speed_nodes") or speed_nodes
speeds = []
if on("speed"):
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        try:
            speeds = list(ex.map(lambda nu: dl_speed(*nu), speed_nodes, timeout=conf_int("timeout_speed",45)))
        except Exception:
            print("测速模块超时, 跳过", file=sys.stderr); speeds = [(n,None) for n,_ in speed_nodes]

# ---------- IPv6 ----------
ipv6 = ""
try:
    if PUBLIC_IP_OPTIN and on("ipv6"):
        _, body = fetch("https://api6.ipify.org", 6)
        cand = body.strip()
        if ":" in cand:
            ipv6 = cand
except Exception:
    pass
def mask_ipv6(a):
    if not a:
        return "无 / 不通"
    if not MASK:
        return a
    parts = a.split(":")
    return ":".join(parts[:2]) + ":*:*:*:*"

# ---------- mail port 25 + DNSBL ----------
def port25(host):
    try:
        with socket.create_connection((host, 25), timeout=6) as s:
            banner = s.recv(128).decode("utf-8", "replace").strip()
            return banner[:40] or "已连接"
    except Exception as e:
        return None
mail_hosts = [("Gmail MX", "gmail-smtp-in.l.google.com"),
              ("Outlook MX", "outlook-com.olc.protection.outlook.com"),
              ("QQ MX", "mx1.qq.com")]
mail25 = []
if on("mail"):
    with concurrent.futures.ThreadPoolExecutor(max_workers=3) as ex:
        try:
            mail25 = list(ex.map(lambda nh: (nh[0], port25(nh[1])), mail_hosts, timeout=conf_int("timeout_mail",20)))
        except Exception:
            print("邮箱模块超时, 跳过", file=sys.stderr); mail25 = [(n,None) for n,_ in mail_hosts]
DNSBLS = ["zen.spamhaus.org", "bl.spamcop.net", "dnsbl.sorbs.net",
          "b.barracudacentral.org", "psbl.surriel.com", "dnsbl-1.uceprotect.net"]
def dnsbl_count(addr):
    # returns (hard_listed, valid_zones, soft_pbl, detail)
    # Spamhaus PBL 127.0.0.10/11 = ISP dynamic/shared pool, normal for
    # residential broadband: soft hint only, never a hard hit.
    # 127.255.255.0/24 = zone refused the query (public resolver), invalid.
    if not addr or addr.count(".") != 3:
        return None, len(DNSBLS), 0, []
    rev = ".".join(reversed(addr.split(".")))
    listed = valid = soft = 0; detail = []
    for zone in DNSBLS:
        # validate zone: 127.0.0.1 must NOT resolve; if it does, the
        # resolver is wildcarding / zone refuses public resolvers.
        try:
            socket.gethostbyname(f"0.1.0.127.{zone}")
            continue
        except Exception:
            pass
        valid += 1
        try:
            ans = socket.gethostbyname_ex(f"{rev}.{zone}")[2]
        except Exception:
            continue
        ans = [a for a in ans if not a.startswith("127.255.255.")]
        if not ans:
            detail.append(f"{zone}=拒绝查询"); continue
        pbl = [a for a in ans if a in ("127.0.0.10", "127.0.0.11")]
        hard = [a for a in ans if a not in ("127.0.0.10", "127.0.0.11")]
        if hard:
            labs = []
            for a in hard:
                labs.append({"127.0.0.2": "SBL", "127.0.0.3": "SBL-CSS",
                             "127.0.0.9": "SBL-DROP"}.get(a,
                             "XBL" if a.rsplit(".",1)[-1] in "4567" and a.startswith("127.0.0.") else a))
            listed += 1; detail.append(f"{zone}={'/'.join(labs)}")
        elif pbl:
            soft += 1; detail.append(f"{zone}=PBL(动态/共享池)")
    return (listed if valid else None), valid, soft, detail
bl_listed, bl_total, bl_soft, bl_detail = dnsbl_count(ip) if on("mail") else (None, 0, 0, [])


# ---------- main risk factors (hit / source per item) ----------
def _hit(flag):
    return red("命中") if flag else green("未命中")
risk_factors = [
    ("机房/托管", bool(hosting),
     f"多库投票 {hosting_votes.count(True)}/{len(hosting_votes)} (ip-api/ipwho.is/org 关键词)"),
    ("代理", bool(info.get("proxy")) or bool(sec.get("proxy")),
     "ip-api proxy / ipwho.is security.proxy"),
    ("VPN", bool(sec.get("vpn")), "ipwho.is security.vpn"),
    ("Tor 出口", bool(sec.get("tor")), "ipwho.is security.tor"),
    ("移动网络", bool(mobile_flag), "ip-api mobile"),
    ("滥用/黑名单", bool(bl_listed),
     (f"DNSBL {bl_listed}/{bl_total} 硬命中 (硬指标)"
      + (f"; 另 {bl_soft} 库仅 PBL 动态池(住宅常态, 不计)" if bl_soft else "")
      if bl_listed is not None
      else "未检测 (mail 模块未跑或 DNSBL 无有效库)")),
]

# ---------- optional: ports / dns / time / security (only when selected) ----------
COMMON_PORTS = [(22, "SSH"), (53, "DNS"), (80, "HTTP"), (443, "HTTPS"),
                (3306, "MySQL"), (5432, "PostgreSQL"), (6379, "Redis"),
                (8080, "HTTP-alt"), (8443, "HTTPS-alt"), (27017, "MongoDB"),
                (3389, "RDP"), (25, "SMTP"), (110, "POP3"), (143, "IMAP")]
port_scan = []
if on("ports"):
    _listen = set()
    for _f in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            for _line in open(_f).read().splitlines()[1:]:
                _c = _line.split()
                if len(_c) > 3 and _c[3] == "0A":  # LISTEN
                    _listen.add(int(_c[1].split(":")[1], 16))
        except Exception:
            pass
    for _port, _name in COMMON_PORTS:
        _open = _port in _listen
        if not _open:
            try:
                with socket.create_connection(("127.0.0.1", _port), timeout=0.4):
                    _open = True
            except Exception:
                pass
        port_scan.append((_port, _name, _open))

def _dns_query(server, name, timeout=3):
    """Minimal DNS A query; returns (rcode, [ips], seconds) or (None, [], dt)."""
    import random as _rnd, struct as _st
    tid = _rnd.randint(0, 65535)
    qname = b"".join(bytes([len(x)]) + x.encode() for x in name.split(".")) + b"\x00"
    pkt = _st.pack(">HHHHHH", tid, 0x0100, 1, 0, 0, 0) + qname + _st.pack(">HH", 1, 1)
    t0 = time.time()
    try:
        sk = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sk.settimeout(timeout)
        sk.sendto(pkt, (server, 53))
        data, _ = sk.recvfrom(2048)
        sk.close()
    except Exception:
        return None, [], time.time() - t0
    dt = time.time() - t0
    if len(data) < 12:
        return None, [], dt
    _tid, flags, qd, an = _st.unpack(">HHHH", data[:8])
    rcode = flags & 0xF
    off = 12
    try:
        for _ in range(qd):
            while data[off] != 0:
                off += data[off] + 1
            off += 5
        ips = []
        for _ in range(an):
            if data[off] & 0xC0 == 0xC0:
                off += 2
            else:
                while data[off] != 0:
                    off += data[off] + 1
                off += 1
            rtype, _cls, _ttl, rdlen = _st.unpack(">HHIH", data[off:off + 10])
            off += 10
            if rtype == 1 and rdlen == 4:
                ips.append(socket.inet_ntoa(data[off:off + 4]))
            off += rdlen
        return rcode, ips, dt
    except Exception:
        return rcode, [], dt

dns_check = {}
if on("dns"):
    _sys_dns = ""
    for _line in _read("/etc/resolv.conf").splitlines() if '_read' in dir() else []:
        if _line.startswith("nameserver"):
            _sys_dns = _line.split()[1]; break
    if not _sys_dns:
        try:
            for _line in open("/etc/resolv.conf"):
                if _line.startswith("nameserver"):
                    _sys_dns = _line.split()[1]; break
        except Exception:
            pass
    dns_check["system_server"] = _sys_dns or "-"
    dns_check["servers"] = []
    for _label, _srv in (("系统 DNS", _sys_dns), ("阿里 223.5.5.5", "223.5.5.5"),
                         ("Google 8.8.8.8", "8.8.8.8")):
        if not _srv or ":" in _srv:
            dns_check["servers"].append((_label, _srv or "-", None, [], None))
            continue
        _rc, _ips, _dt = _dns_query(_srv, "example.com")
        dns_check["servers"].append((_label, _srv, _rc, _ips, round(_dt * 1000)))
    # pollution / wildcard: a random name must be NXDOMAIN (rcode 3)
    import random as _rnd2, string as _str
    _rand = "nx-" + "".join(_rnd2.choices(_str.ascii_lowercase, k=12)) + ".example.com"
    dns_check["nxdomain"] = []
    for _label, _srv in (("系统 DNS", _sys_dns), ("阿里 223.5.5.5", "223.5.5.5")):
        if not _srv or ":" in _srv:
            continue
        _rc, _ips, _dt = _dns_query(_srv, _rand)
        dns_check["nxdomain"].append((_label, _rc, _ips))
    _sets = [set(x[3]) for x in dns_check["servers"] if x[3]]
    dns_check["consistent"] = all(_s == _sets[0] for _s in _sets) if len(_sets) > 1 else None
    _nx = dns_check["nxdomain"]
    dns_check["polluted"] = (any(_rc == 0 and _ips for _l, _rc, _ips in _nx)
                             if any(_rc is not None for _l, _rc, _ips in _nx) else None)

time_check = {}
if on("time"):
    import struct as _st2
    for _srv in ("ntp.aliyun.com", "pool.ntp.org", "time.cloudflare.com"):
        try:
            sk = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sk.settimeout(4)
            t0 = time.time()
            sk.sendto(b"\x1b" + 47 * b"\x00", (_srv, 123))
            data, _ = sk.recvfrom(1024)
            t1 = time.time()
            sk.close()
            _sec, _frac = _st2.unpack(">II", data[40:48])
            _server_t = _sec - 2208988800 + _frac / 2**32
            time_check = {"server": _srv,
                          "offset_sec": round(_server_t - (t0 + t1) / 2, 3)}
            break
        except Exception:
            continue
    if not time_check:
        try:
            _req = urllib.request.Request("https://www.baidu.com/", method="HEAD",
                                          headers={"User-Agent": "nodecheck/0.1.0"})
            t0 = time.time()
            with urllib.request.urlopen(_req, timeout=6) as _r:
                _date = _r.headers.get("Date", "")
            import email.utils as _eu
            _server_t = _eu.parsedate_to_datetime(_date).timestamp()
            time_check = {"server": "HTTP Date (baidu.com)",
                          "offset_sec": round(_server_t - (t0 + time.time()) / 2, 1)}
        except Exception:
            time_check = {"server": "-", "offset_sec": None}

security_check = {}
if on("security"):
    _sshd = {}
    _sec_notes = []
    for _path in ("/etc/ssh/sshd_config",):
        try:
            for _line in open(_path, encoding="utf-8", errors="ignore"):
                _line = _line.strip()
                if _line and not _line.startswith("#"):
                    _kv = _line.split(None, 1)
                    if len(_kv) == 2:
                        _sshd.setdefault(_kv[0].lower(), _kv[1].strip())
        except Exception:
            _sec_notes.append("sshd_config 不可读, SSH 项为默认值")
    security_check["ssh_port"] = _sshd.get("port", "22 (默认/未读到配置)")
    security_check["permit_root"] = _sshd.get("permitrootlogin", "未设置 (默认 prohibit-password)")
    security_check["password_auth"] = _sshd.get("passwordauthentication", "未设置 (默认 yes)")
    _fw = None
    _fw_unreadable = []
    for _cmd, _label in ((["ufw", "status"], "ufw"),
                         (["firewall-cmd", "--state"], "firewalld"),
                         (["nft", "list", "ruleset"], "nftables"),
                         (["iptables", "-L", "-n"], "iptables")):
        _exe = shutil.which(_cmd[0])
        if not _exe:
            continue
        try:
            _r = subprocess.run([_exe] + _cmd[1:], capture_output=True, text=True, timeout=4)
            _out = (_r.stdout or "").strip().splitlines()
            # stderr is an error channel, never a firewall state: on failure
            # label unreadable and try the next tool instead of printing it
            if _r.returncode == 0 and _out:
                _fw = f"{_label}: " + _out[0][:60]
                break
            if _r.returncode == 0 and _label in ("nftables", "iptables"):
                _fw = f"{_label}: 规则集为空/无规则"
                break
            _fw_unreadable.append(_label)
        except Exception:
            _fw_unreadable.append(_label)
    if _fw is None:
        _fw = ("不可读 (权限/环境限制: " + "/".join(_fw_unreadable) + ")"
               if _fw_unreadable else "未检出 (ufw/firewalld/iptables/nft 均未安装)")
        _sec_notes.append("防火墙状态不可读")
    security_check["firewall"] = _fw
    _uid0, _empty_pw = [], []
    try:
        for _line in open("/etc/passwd", encoding="utf-8", errors="ignore"):
            _f = _line.split(":")
            if len(_f) >= 3 and _f[2] == "0":
                _uid0.append(_f[0])
    except Exception:
        pass
    try:
        for _line in open("/etc/shadow", encoding="utf-8", errors="ignore"):
            _f = _line.split(":")
            if len(_f) >= 2 and _f[1] == "":
                _empty_pw.append(_f[0])
    except Exception:
        _empty_pw = None  # unreadable without root
    if _empty_pw is None:
        _sec_notes.append("/etc/shadow 不可读, 空口令未检测")
    security_check["notes"] = _sec_notes
    security_check["uid0"] = _uid0
    security_check["empty_password"] = _empty_pw
    _risky_open = [f"{p}/{n}" for p, n, o in port_scan
                   if o and p in (3306, 5432, 6379, 27017, 3389)]
    security_check["risky_open_ports"] = _risky_open

# ---------- machine specs (specs module; config modules= can toggle) ----------
def _read(path):
    try:
        with open(path, encoding="utf-8", errors="ignore") as f:
            return f.read().strip()
    except Exception:
        return ""
cpu_model, cpu_n, cpu_mhz, _cores = "-", os.cpu_count() or 0, None, set()
try:
    _phys = _core = None
    for line in open("/proc/cpuinfo", encoding="utf-8", errors="ignore"):
        if line.startswith("model name") and cpu_model == "-":
            cpu_model = line.split(":", 1)[1].strip()
        elif line.startswith("cpu MHz") and cpu_mhz is None:
            try: cpu_mhz = float(line.split(":", 1)[1])
            except Exception: pass
        elif line.startswith("physical id"):
            _phys = line.split(":", 1)[1].strip()
        elif line.startswith("core id"):
            _core = line.split(":", 1)[1].strip()
            if _phys is not None:
                _cores.add((_phys, _core))
except Exception:
    pass
if cpu_mhz is None:
    _khz = _read("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq") or \
        _read("/sys/devices/system/cpu/cpu0/cpufreq/scaling_max_freq")
    if _khz.isdigit():
        cpu_mhz = int(_khz) / 1000
cpu_phys = len(_cores) or None
mem_total = mem_avail = 0
try:
    for line in open("/proc/meminfo"):
        if line.startswith("MemTotal:"): mem_total = int(line.split()[1]) // 1024
        if line.startswith("MemAvailable:"): mem_avail = int(line.split()[1]) // 1024
except Exception:
    pass
disk = shutil.disk_usage("/")
disk_type, disk_model = "未知", ""
try:
    _root_dev, _root_fs = "", ""
    for line in open("/proc/mounts", encoding="utf-8", errors="ignore"):
        _f = line.split()
        if len(_f) >= 3 and _f[1] == "/":
            _root_dev = _f[0].replace("/dev/", ""); _root_fs = _f[2]; break
    if _root_fs in ("overlay", "tmpfs"):
        disk_type = f"容器 {_root_fs}"
    _base = re.sub(r"p\d+$", "", _root_dev) if re.match(r"(nvme\d+n\d+|mmcblk\d+)p\d+$", _root_dev) \
        else re.sub(r"\d+$", "", _root_dev)
    if disk_type != "未知":
        pass
    elif _base.startswith("nvme"):
        disk_type = "NVMe SSD"
    elif _base.startswith("mmcblk"):
        disk_type = "eMMC/SD"
    elif _base:
        _rot = _read(f"/sys/block/{_base}/queue/rotational")
        if _rot == "0": disk_type = "SSD"
        elif _rot == "1": disk_type = "HDD"
        elif _base.startswith(("vd", "xvd", "sd")): disk_type = "未知/虚拟盘"
    if disk_type == "未知":
        disk_type = "未知/虚拟盘"
    disk_model = _read(f"/sys/block/{_base}/device/model") if _base else ""
except Exception:
    pass
os_name = ""
for line in _read("/etc/os-release").splitlines():
    if line.startswith("PRETTY_NAME="):
        os_name = line.split("=", 1)[1].strip().strip('"'); break
os_name = os_name or f"{platform.system()} {platform.release()}"
virt = ""
_sdv = shutil.which("systemd-detect-virt")
if _sdv:
    try:
        _r = subprocess.run([_sdv], capture_output=True, text=True, timeout=3)
        virt = (_r.stdout or "").strip()
    except Exception:
        pass
if not virt or virt == "none":
    _cg = _read("/proc/1/cgroup")
    if os.path.exists("/.dockerenv") or "docker" in _cg:
        virt = "docker 容器"
    elif "lxc" in _cg:
        virt = "lxc 容器"
    elif "kubepods" in _cg:
        virt = "kubernetes 容器"
if not virt or virt == "none":
    _dmi = (_read("/sys/devices/virtual/dmi/id/product_name") + " " +
            _read("/sys/devices/virtual/dmi/id/sys_vendor")).strip()
    for _kw, _label in (("KVM", "KVM"), ("QEMU", "QEMU/KVM"), ("VMware", "VMware"),
                        ("VirtualBox", "VirtualBox"), ("Hyper-V", "Hyper-V"),
                        ("Microsoft Corporation Virtual", "Hyper-V"),
                        ("Xen", "Xen"), ("Bochs", "Bochs")):
        if _kw.lower() in _dmi.lower():
            virt = _label; break
    if (not virt or virt == "none") and " hypervisor" in _read("/proc/cpuinfo"):
        virt = "虚拟化 (hypervisor 标志)"
# environment label: vendor cloud PC / cloud host / container + NAT egress.
# Results (route hops, ports) under vendor NAT/policy are labelled, not hidden.
_dmi_all = " ".join(_read(f"/sys/devices/virtual/dmi/id/{_f}") for _f in
                    ("sys_vendor", "product_name", "board_vendor", "bios_vendor"))
_cloud_kw = (("CUCLOUD", "CUCLOUD 云电脑"), ("顺网", "顺网云电脑"), ("达龙", "达龙云电脑"),
             ("云电脑", "厂商云电脑"), ("Alibaba", "阿里云"), ("Tencent", "腾讯云"),
             ("Amazon", "AWS"), ("Google", "Google Cloud"), ("Microsoft", "Azure/Hyper-V"),
             ("Oracle", "Oracle Cloud"), ("Vultr", "Vultr"), ("DigitalOcean", "DigitalOcean"),
             ("Hetzner", "Hetzner"), ("OVH", "OVH"), ("QEMU", "QEMU/KVM 虚拟化"))
env_vendor = next((lbl for kw, lbl in _cloud_kw if kw.lower() in _dmi_all.lower()), "")
_local_ip = ""
try:
    _s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); _s.settimeout(2)
    _s.connect(("223.5.5.5", 53)); _local_ip = _s.getsockname()[0]; _s.close()
except Exception:
    pass
def _is_private(a):
    try:
        o = [int(x) for x in a.split(".")]
        return o[0] in (10, 127) or (o[0] == 172 and 16 <= o[1] <= 31) or (o[0] == 192 and o[1] == 168) or (o[0] == 100 and 64 <= o[1] <= 127)
    except Exception:
        return False
nat_egress = bool(_local_ip and ip and _is_private(_local_ip) and _local_ip != ip)
# MAC OUI + egress ASN org as extra vendor signals; no hit -> suspected, never invented
_mac = ""
try:
    for _if in sorted(os.listdir("/sys/class/net")):
        if _if == "lo": continue
        _m = _read(f"/sys/class/net/{_if}/address").strip().lower()
        if _m and _m != "00:00:00:00:00:00": _mac = _m; break
except Exception:
    pass
_oui = {"00:0c:29": "VMware", "00:50:56": "VMware", "08:00:27": "VirtualBox",
        "00:15:5d": "Hyper-V", "00:16:3e": "Xen", "52:54:00": "QEMU/KVM",
        "00:1c:42": "Parallels"}
if not env_vendor and _mac[:8] in _oui: env_vendor = _oui[_mac[:8]] + " 虚拟化"
if not env_vendor:
    _org_all = f"{info.get('org','')} {info.get('isp','')} {info.get('as','')} {conn.get('org','')}".lower()
    env_vendor = next((lbl for kw, lbl in _cloud_kw if kw.lower() in _org_all), "")
env_notes = []
_GENERIC_VIRT = ("QEMU/KVM 虚拟化", "VMware 虚拟化", "VirtualBox 虚拟化",
                 "Hyper-V 虚拟化", "Xen 虚拟化", "Parallels 虚拟化")
# hint only on a real hit: named vendor / container / NAT. Generic
# virtualization alone (every VPS) does not earn a hint line.
if env_vendor and env_vendor not in _GENERIC_VIRT:
    env_notes.append(env_vendor)
_container_raw = any(k in virt.lower() for k in
                     ("docker", "nspawn", "lxc", "podman", "kubepods", "container")) or "容器" in virt
if _container_raw:
    env_notes.append({"systemd-nspawn": "systemd-nspawn 容器", "docker": "docker 容器",
                      "lxc": "lxc 容器", "podman": "podman 容器"}.get(virt, virt if "容器" in virt else virt + " 容器"))
if nat_egress: env_notes.append(f"NAT 出口 (本机 {mask_ip(_local_ip)} → 公网 {mask_ip(ip)})")
env_label = " · ".join(env_notes)
virt = {"kvm": "KVM", "qemu": "QEMU/KVM", "vmware": "VMware",
        "oracle": "VirtualBox", "microsoft": "Hyper-V", "xen": "Xen",
        "docker": "docker 容器", "systemd-nspawn": "systemd-nspawn 容器",
        "lxc": "lxc 容器", "podman": "podman 容器",
        "none": "物理机/未检出虚拟化"}.get(virt, virt or "未知")
uptime_s = None
try:
    uptime_s = float(_read("/proc/uptime").split()[0])
except Exception:
    pass
def fmt_uptime(sec):
    if sec is None:
        return "-"
    d, rem = divmod(int(sec), 86400); h, rem = divmod(rem, 3600); m = rem // 60
    return (f"{d} 天 " if d else "") + f"{h} 小时 {m} 分"
load = os.getloadavg() if hasattr(os, "getloadavg") else (0, 0, 0)
# host vs allocated: container sees host cpuinfo/meminfo/block devices;
# a VM only sees its vCPU/RAM/disk, so host data is invisible there.
_is_container = "容器" in virt
_is_vm = any(k in virt for k in ("KVM", "VMware", "VirtualBox", "Hyper-V", "Xen", "虚拟化 ("))
_cpuinfo_txt = _read("/proc/cpuinfo")
cpu_visible = _cpuinfo_txt.count("\nprocessor") + (1 if _cpuinfo_txt.startswith("processor") else 0)
def _cg(name):
    v = _read(f"/sys/fs/cgroup/{name}")
    if v:
        return v
    for line in _read("/proc/self/cgroup").splitlines():
        parts = line.split(":", 2)
        if len(parts) == 3 and parts[2] not in ("", "/"):
            v = _read(f"/sys/fs/cgroup{parts[2]}/{name}")
            if v:
                return v
    return ""
quota_cpus = None
_cm = _cg("cpu.max").split()
if len(_cm) == 2 and _cm[0] != "max":
    try: quota_cpus = int(_cm[0]) / int(_cm[1])
    except Exception: pass
if quota_cpus is None:
    _q, _per = _read("/sys/fs/cgroup/cpu/cpu.cfs_quota_us"), _read("/sys/fs/cgroup/cpu/cpu.cfs_period_us")
    if _q.lstrip("-").isdigit() and int(_q) > 0 and _per.isdigit():
        quota_cpus = int(_q) / int(_per)
cpuset_n = None
_cs = _cg("cpuset.cpus.effective") or _cg("cpuset.cpus")
if _cs:
    cpuset_n = sum((int(b) - int(a) + 1) if "-" in part else 1
                   for part in _cs.split(",") if part
                   for a, _, b in [part.partition("-")])
try:
    affinity_n = len(os.sched_getaffinity(0))
except Exception:
    affinity_n = cpu_n
alloc_cpus = min([x for x in (affinity_n, quota_cpus, cpuset_n) if x] or [cpu_n])
mem_limit_mib = None
_ml = _cg("memory.max")
if _ml and _ml != "max" and _ml.isdigit():
    mem_limit_mib = int(_ml) // 2**20
if mem_limit_mib is None:
    _ml1 = _read("/sys/fs/cgroup/memory/memory.limit_in_bytes")
    if _ml1.isdigit() and int(_ml1) < 2**62:
        mem_limit_mib = int(_ml1) // 2**20
alloc_mem_mib = mem_limit_mib or mem_total
host_mem_mib = None
_dmi_exe = shutil.which("dmidecode")
if _dmi_exe and not _is_vm:
    try:
        _out = subprocess.run([_dmi_exe, "-t", "memory"], capture_output=True,
                              text=True, timeout=3).stdout
        _sizes = [int(x) for x in re.findall(r"Size: (\d+) MB", _out)]
        _sizes += [int(x) * 1024 for x in re.findall(r"Size: (\d+) GB", _out)]
        if _sizes:
            host_mem_mib = sum(_sizes)
    except Exception:
        pass
host_visible = not _is_vm
host_cpus = cpu_visible if host_visible else None
host_mem_mib = host_mem_mib or (mem_total if host_visible else None)
host_disk_gib = None
if host_visible:
    _tot = 0
    try:
        for _dev in os.listdir("/sys/block"):
            if re.match(r"(sd|vd|xvd|nvme|mmcblk)", _dev):
                _sz = _read(f"/sys/block/{_dev}/size")
                if _sz.isdigit():
                    _tot += int(_sz) * 512
    except Exception:
        pass
    host_disk_gib = _tot // 2**30 or None
steal_pct = None
if on("specs"):
    def _stat_cpu():
        f = _read("/proc/stat").splitlines()[0].split()[1:]
        v = [int(x) for x in f]
        return (v[7] if len(v) > 7 else 0), sum(v)
    try:
        _s0, _t0 = _stat_cpu(); time.sleep(0.5); _s1, _t1 = _stat_cpu()
        if _t1 > _t0:
            steal_pct = round((_s1 - _s0) * 100 / (_t1 - _t0), 2)
    except Exception:
        pass
oversell = []
if host_visible and host_cpus and alloc_cpus > host_cpus:
    oversell.append(f"分配 {alloc_cpus:g} 核超过宿主 {host_cpus} 线程, 疑似超售")
if steal_pct is not None and steal_pct > 5:
    oversell.append(f"steal time {steal_pct}% 偏高, 宿主 CPU 竞争明显 (疑似超售)")
elif steal_pct is not None and steal_pct > 1:
    oversell.append(f"steal time {steal_pct}%, 宿主有一定 CPU 竞争")
if not oversell:
    oversell.append("未见明显超售迹象" + (f" (steal {steal_pct}%)" if steal_pct is not None else ""))
specs = {"hostname": socket.gethostname(), "os": os_name,
         "kernel": platform.release(), "arch": platform.machine(),
         "cpu_model": cpu_model, "cpu_logical": cpu_n, "cpu_physical": cpu_phys,
         "cpu_mhz": round(cpu_mhz) if cpu_mhz else None,
         "mem_total_mib": mem_total or None, "mem_avail_mib": mem_avail or None,
         "disk_total_gib": disk.total // 2**30, "disk_avail_gib": disk.free // 2**30,
         "disk_type": disk_type, "disk_model": disk_model or None,
         "virtualization": virt,
         "uptime_sec": int(uptime_s) if uptime_s is not None else None,
         "load": [round(x, 2) for x in load],
         "host_visible": host_visible,
         "host": ({"cpu_threads": host_cpus, "cpu_physical": cpu_phys,
                   "mem_mib": host_mem_mib, "disk_gib": host_disk_gib}
                  if host_visible else None),
         "allocated": {"cpus": alloc_cpus, "quota_cpus": quota_cpus,
                       "cpuset": cpuset_n, "affinity": affinity_n,
                       "mem_mib": alloc_mem_mib, "mem_limit_mib": mem_limit_mib,
                       "disk_gib": disk.total // 2**30},
         "steal_pct": steal_pct, "oversell": oversell}

country = info.get("country") or co.get("country_name") or (who.get("country") if isinstance(who, dict) else "") or "-"
city = info.get("city") or co.get("city") or "-"
asn = info.get("as") or (f"AS{conn.get('asn')}" if conn.get("asn") else "-")
org = info.get("org") or info.get("isp") or conn.get("org") or co.get("org") or "-"
ok_unlock = sum(1 for _, s, _ in unlocks if "可达" in s)

# ---------- history (local JSON, last run) ----------
hist_path = os.path.join(os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache"),
                         "nodecheck", "last.json")
prev = {}
try:
    with open(hist_path, encoding="utf-8") as f:
        prev = json.load(f)
except Exception:
    prev = {}
cur = {
    "ts": time.strftime("%Y-%m-%d %H:%M %Z").strip() or time.strftime("%Y-%m-%d %H:%M %z"),
    "risk": risk, "ip_type": ip_type, "unlock_ok": ok_unlock,
    "pings": {n: (round(ms) if ms is not None else None) for n, _, ms in pings},
    "speeds": {n: (round(v, 1) if v is not None else None) for n, v in speeds},
    "cpu_single": cpu_single or None, "cpu_multi": cpu_multi,
    "disk_w": round(disk_w) if disk_w else None,
    "bl_listed": bl_listed,
}
try:
    if not set(DEFAULT_KEYS) <= set(SELECTED):
        raise RuntimeError("partial run: keep history")
    os.makedirs(os.path.dirname(hist_path), exist_ok=True)
    with open(hist_path, "w", encoding="utf-8") as f:
        json.dump(cur, f, ensure_ascii=False)
    import glob as _glob
    _arch = os.path.join(os.path.dirname(hist_path),
                         "history-" + time.strftime("%Y%m%d%H%M%S") + ".json")
    with open(_arch, "w", encoding="utf-8") as f:
        json.dump(cur, f, ensure_ascii=False)
    _old = sorted(_glob.glob(os.path.join(os.path.dirname(hist_path), "history-*.json")))
    for _f in _old[:max(0, len(_old) - conf_int("history_keep", 7))]:
        try: os.unlink(_f)
        except Exception: pass
except Exception:
    pass
def delta(key, unit="", invert=False):
    # no history (or a stored 0 from a run without the module) -> no delta
    if not prev or prev.get(key) is None or cur.get(key) is None:
        return ""
    if key in ("cpu_single", "cpu_multi", "disk_w") and (not prev.get(key) or not cur.get(key)):
        return ""
    d = cur[key] - prev[key]
    if d == 0:
        return dim("  (与上次持平)")
    good = (d < 0) if invert else (d > 0)
    txt = (f"{d:+,.0f}{unit}" if abs(d) >= 1000 else f"{d:+g}{unit}")
    return "  " + (green(txt) if good else red(txt)) + dim(" vs 上次")


# ---------- data completeness (selected modules only) ----------
COMPLETENESS = []
def _field(name, ok, reason="", partial_reason=""):
    # status: True full / "partial" some sub-items missing / False missing
    _st = True if ok else ("partial" if partial_reason else False)
    COMPLETENESS.append((name, _st, partial_reason or reason))
if on("basic") or on("quality"):
    _src_note = f"已试 {len(IP_SOURCES_TRIED)} 源"
    _not_consented = "未查询（未授权）" if IP_QUERY_SKIPPED else ""
    _field("出口IP", bool(ip), _src_note, _not_consented)
    _field("ASN", asn != "-", _src_note, _not_consented)
    _field("组织", org != "-", _src_note, _not_consented)
    _field("地区", country != "-" and city != "-", _src_note, _not_consented)
if on("quality"):
    _not_consented = "未查询（未授权）" if IP_QUERY_SKIPPED else ""
    _field("IP类型", risk is not None, "查询失败标未知", _not_consented)
    _field("风险评分", risk is not None, "查询失败标未知", _not_consented)
if on("unlock"):
    _bad = [n for n, st, _c in unlocks if "不可达" in st]
    _field("解锁可达", not _bad, "6 站均不可达",
           f"{len(_bad)}/6 站不可达: {'/'.join(_bad)}" if 0 < len(_bad) < 6 else "")
if on("ping"):
    _bad = [n for n, _h, ms in pings if ms is None]
    _field("三网延迟", not _bad, "三节点均超时",
           f"{'/'.join(_bad)} 超时" if 0 < len(_bad) < len(pings) else "")
if on("route"):
    _bad = [n for n, _h, t, hops in routes
            if not t or t == "timeout" or (hops and all(not h for h, _l in hops))]
    _field("回程路由", not _bad, "无 mtr/traceroute 且无权限",
           f"{'/'.join(_bad)} 无路由数据" if 0 < len(_bad) < len(routes) else "")
if on("speed"):
    _bad = [n for n, v in speeds if v is None]
    _field("国内测速", not _bad, "镜像均失败",
           f"{'/'.join(_bad)} 失败" if 0 < len(_bad) < len(speeds) else "")
if on("ipv6"):
    _field("IPv6", bool(ipv6), "无 IPv6/不通", "未查询（未授权）" if IP_QUERY_SKIPPED else "")
if on("mail"):
    _field("邮箱黑名单", bl_listed is not None and bl_total >= len(DNSBLS),
           "DNSBL 无有效库",
           f"仅 {bl_total}/{len(DNSBLS)} 库有效" if bl_listed is not None and bl_total < len(DNSBLS) else "")
if on("hw"):
    _field("硬件跑分", cpu_single > 0, "跑分失败")
if on("specs"):
    _field("机器规格", cpu_model != "-", "cpuinfo 不可读")
    _field("宿主机规格", host_visible, "",
           "" if host_visible else "宿主信息不可见（虚拟化隔离）, 仅分配规格")
if on("ports"):
    _field("端口扫描", bool(port_scan), "扫描失败")
if on("dns"):
    _srv = dns_check.get("servers", [])
    _bad = [x[0] for x in _srv if x[2] is None]
    _field("DNS检测", not _bad, "各 DNS 源无响应",
           f"{'/'.join(_bad)} 无响应" if 0 < len(_bad) < len(_srv) else "")
if on("time"):
    _field("时间同步", time_check.get("offset_sec") is not None, "NTP/HTTP 不可达")
if on("security"):
    _notes = security_check.get("notes") or []
    _field("安全基线", bool(security_check) and not _notes, "配置不可读",
           "; ".join(_notes) if security_check and _notes else "")
# ---------- render ----------
import io
class Tee(io.TextIOBase):
    def __init__(self, real): self.real=real; self.buf=[]
    def write(self, t): self.buf.append(t); return self.real.write(t)
    def flush(self): return self.real.flush()
_tee = Tee(io.StringIO() if JSON_MODE else sys.stdout); sys.stdout = _tee
W = 62
print(cyan("═" * W))
print(bold("  " + TITLE) + dim("   v0.1.0 · 本地运行 · 不上报 · 无在线报告"))
print(cyan("═" * W))
risk_label = (dim("未知") if risk is None else
              green("低") if risk < 30 else (yellow("中") if risk < 60 else red("高")))
_conc = [ip_type, f"风险{risk_label}({risk if risk is not None else '-'})"]
if on("unlock"): _conc.append(f"解锁可达 {ok_unlock}/{len(unlocks)}")
_conc.append(f"{country} {city}")
print(bold("结论  ") + " · ".join(_conc))
if env_label:
    print(yellow("  环境提示   " + env_label + " · 出口为厂商 NAT/策略转发时, 路由/端口结果受厂商策略影响"))
if on("basic") or on("quality") or on("ipv6") or on("mail"):
    print()
    _sec_title = ("▎基础信息" if (on("basic") or on("quality"))
                  else "▎IPv6 / 邮箱" if (on("ipv6") and on("mail"))
                  else "▎IPv6" if on("ipv6") else "▎邮箱端口/黑名单")
    print(bold(cyan(_sec_title)))
    if not ip_query_ok and (on("basic") or on("quality")):
        if IP_QUERY_SKIPPED:
            print(yellow("  公网 IP 查询未执行（未授权）；类型/风险未知"))
        else:
            print(yellow("  IP 查询失败: 网络/源不可达 (多源回退均无响应), 类型/风险未知"))
    if on("basic"): print(f"  出口 IP    {mask_ip(ip) if ip else '-'}")
    if on("basic"): print(f"  ASN        {asn}")
    if on("basic"): print(f"  组织       {org}")
    if on("basic"): print(f"  地区       {country} / {info.get('regionName') or co.get('region') or '-'} / {city}")
    if on("quality"): print(f"  类型判定   {ip_type}  " + dim(f"(多库交叉: hosting 票 {hosting_votes.count(True)}/{len(hosting_votes)}, proxy={'是' if proxy_flag else '否'})"))
    if on("quality"):
        print(f"  风险评分   {bar(risk)} {risk if risk is not None else '-'}/100" + delta("risk", invert=True))
        _hits = [f for f in risk_factors if f[1]]
        if risk is None:
            _risk_unknown_reason = "未查询（未授权，不下结论）" if IP_QUERY_SKIPPED else "IP 查询失败，不下结论"
            print("  主要风险   " + yellow("未知 (" + _risk_unknown_reason + ")"))
        elif _hits:
            print("  主要风险   " + " · ".join(red(n) for n, _f, _src in _hits))
        else:
            print("  主要风险   " + green("无主要风险因子"))
        for _n, _f, _src in risk_factors:
            _mark = yellow("未知") if risk is None else _hit(_f)
            print(f"    {_pad_risk(_n)} {_mark}  " + dim(_src))
        print(dim("    评分口径: 类型判定加权估算, 仅供参考; 黑名单命中为硬指标"))
    if on("ipv6"):
        if IP_QUERY_SKIPPED:
            print("  IPv6       " + yellow("未查询（未授权）"))
        else:
            print(f"  IPv6       {green(mask_ipv6(ipv6)) if ipv6 else yellow(mask_ipv6(ipv6))}")
    bl_txt = "-" if bl_listed is None else f"{bl_listed}/{bl_total} 个黑名单(硬)命中" + (f" · 另 {bl_soft} 库为 PBL 动态池 (住宅常态, 不计)" if bl_soft else "")
    if on("mail"): print(f"  邮箱黑名单 {green(bl_txt) if bl_listed == 0 else yellow(bl_txt)}" + delta("bl_listed", invert=True))
    if on("mail") and bl_detail: print(dim(f"  黑名单明细 {' · '.join(bl_detail)}"))
    for name, banner in (mail25 if on("mail") else []):
        print(f"  25端口 {name:<10} " + (green("可达") + dim(f"  {banner}") if banner else red("不通/被封")))
if on("unlock"):
    print()
    print(bold(cyan("▎流媒体 / AI 可达性")) + dim("  (HTTP 状态判定, 非完整解锁验证)"))
    for name, status, code in unlocks:
        print(f"  {name:<10} {status}  {dim(code)}")
if on("ping"):
    print()
    print(bold(cyan("▎三网延迟")) + dim("  (代表节点 ping 均值)"))
    for name, host, ms in pings:
        if ms is None:
            _fb = None
            for _rn, _rh, _rt, _hops in routes:
                if _rn == name:
                    _lats = [lat for h, lat in _hops if h and lat is not None]
                    _fb = _lats[-1] if _lats else None
            if _fb is not None:
                print(f"  {name}  {host:<16} {yellow(f'{_fb:.0f} ms')}  "
                      + dim("(ping 超时, 路由末跳延迟兜底)"))
            else:
                print(f"  {name}  {host:<16} {yellow('超时/无响应')}")
        else:
            col = green if ms < 80 else (yellow if ms < 180 else red)
            print(f"  {name}  {host:<16} {col(f'{ms:.0f} ms')}")
if on("route"):
    import unicodedata as _ud
    def _dw(s):
        return sum(2 if _ud.east_asian_width(ch) in "WF" else 1 for ch in s)
    def _pad(s, width):
        s = str(s)
        if _dw(s) > width:  # truncate long names with ellipsis (+1 space gap)
            while s and _dw(s) > width - 2:
                s = s[:-1]
            s = s.rstrip() + "… "
        return s + " " * (width - _dw(s))
    print()
    print(bold(cyan("▎回程路由")) + dim("  (本机 → 三网代表节点; 运营商为跳点 ASN 批量查询+本地缓存, 查不到显示 -)"))
    for name, host, tool, hops in routes:
        if tool == "timeout":
            print(f"  {name}  {yellow('超时跳过')}  " + dim(f"超过回程路由总上限 {ROUTE_TIMEOUT}s"))
            continue
        if not tool:
            print(f"  {name}  {yellow('无可用工具')}  " + dim("未装 mtr/traceroute 且 TTL 探测无权限, 装 mtr-tiny 后重试"))
            continue
        _no_resp = sum(1 for _h, _l in hops if not _h)
        if hops and _no_resp == len(hops):
            print(f"  {name}  {yellow('跳点全部无响应')}  " + dim("可能 ICMP 被过滤/运营商不回 TTL 超时, 不代表链路不通"))
        elif len(hops) >= 3 and _no_resp * 2 >= len(hops):
            print(f"  {name}  " + dim(f"部分跳点无响应 ({_no_resp}/{len(hops)}), 可能 ICMP 过滤"))
        print(f"  {name}  线路: {bold(classify_line(hops, hop_operators))}  " + dim(f"({tool}, {len(hops)} 跳)"))
        # column widths adapt to content, capped to keep the report tidy
        op_w = min(28, max(12, max((_dw((hop_operators.get(h) or ("-",))[0])
                                    for h, _l in hops), default=12)))
        rg_w = min(18, max(8, max((_dw((hop_operators.get(h) or ("", "-"))[1])
                                   for h, _l in hops), default=8)))
        print(dim("    " + _pad("跳", 4) + _pad("IP", 16) + _pad("运营商", op_w + 2)
                  + _pad("地区", rg_w + 2) + "延迟"))
        for idx, (h, lat) in enumerate(hops, 1):
            op, region = hop_operators.get(h, ("-", "-")) if h else ("-", "-")
            lat_txt = f"{lat:.1f} ms" if lat is not None else "-"
            if lat is not None:
                lat_txt = (green if lat < 80 else (yellow if lat < 180 else red))(lat_txt)
            print("    " + _pad(idx, 4) + _pad(mask_hop(h), 16)
                  + _pad(op, op_w + 2) + _pad(region, rg_w + 2) + lat_txt)
    print(dim("  去程需在本地测: traceroute <本机IP> 看入境跳点, 本机只能测回程"))
if on("speed"):
    print()
    print(bold(cyan("▎国内下载测速")) + dim("  (镜像站 Range 下载 8MiB)"))
    for name, v in speeds:
        if v is None:
            print(f"  {name:<8} {yellow('失败/超时')}")
        else:
            col = green if v >= 10 else (yellow if v >= 2 else red)
            print(f"  {name:<8} {col(f'{v:.1f} MB/s')}  {dim(f'({v*8:.0f} Mbps)')}")
if on("hw"):
    print()
    print(bold(cyan("▎硬件跑分")) + dim("  (轻量版, SHA256/内存拷贝/64MiB IO)"))
    print(f"  CPU 单核   {cpu_single:,} ops/s" + delta("cpu_single"))
    print(f"  CPU 多核   {f'{cpu_multi:,} ops/s' if cpu_multi else '单核环境'}" + delta("cpu_multi"))
    print(f"  内存带宽   {mem_bw:.1f} GB/s")
    print(f"  磁盘 IO    写 {f'{disk_w:.0f}' if disk_w else '-'} MB/s · 读 {f'{disk_r:.0f}' if disk_r else '-'} MB/s"
          + dim("  (64MiB, 含缓存)") + delta("disk_w", " MB/s"))
if on("ports"):
    print()
    print(bold(cyan("▎端口扫描")) + dim("  (本机监听/127.0.0.1 连接判定, 不代表公网可达)"))
    for _port, _name, _open in port_scan:
        print(f"  {_port:<6} {_name:<12} " + (yellow("开放") if _open else dim("关闭")))
if on("dns"):
    print()
    print(bold(cyan("▎DNS 检测")) + dim("  (example.com 解析 + 随机域名 NXDOMAIN 判定)"))
    for _label, _srv, _rc, _ips, _ms in dns_check.get("servers", []):
        if _rc is None:
            print(f"  {_label:<16} {yellow('无响应/不可用')}  " + dim(str(_srv)))
        else:
            print(f"  {_label:<16} {_ms} ms  " + dim(", ".join(_ips) if _ips else f"rcode={_rc}"))
    if dns_check.get("consistent") is not None:
        print("  结果一致性   " + (green("各源一致") if dns_check["consistent"]
                                   else yellow("各源不一致 (CDN/污染均可能, 结合下行看)")))
    _pol = dns_check.get("polluted")
    print("  污染判定     " + (yellow("未能判定 (DNS 源无响应)") if _pol is None else
                               red("随机域名被解析, 疑似 DNS 污染/泛解析") if _pol
                               else green("随机域名正常 NXDOMAIN, 未见污染")))
if on("time"):
    print()
    print(bold(cyan("▎时间同步")))
    _off = time_check.get("offset_sec")
    if _off is None:
        print(yellow("  时钟偏差   查询失败 (NTP/HTTP 均不可达)"))
    else:
        _col = green if abs(_off) < 1 else (yellow if abs(_off) < 5 else red)
        print(f"  时钟偏差   {_col(f'{_off:+.3f} 秒')}  " + dim(f"(源 {time_check.get('server','-')}, 正=本机慢)"))
if on("security"):
    print()
    print(bold(cyan("▎安全基线")) + dim("  (只提示不修改)"))
    print(f"  SSH 端口     {security_check.get('ssh_port','-')}")
    print(f"  root 登录    {security_check.get('permit_root','-')}")
    print(f"  密码登录     {security_check.get('password_auth','-')}"
          + (yellow("  建议改密钥登录") if "yes" in str(security_check.get('password_auth','')).lower() else ""))
    print(f"  防火墙       {security_check.get('firewall','-')}")
    print(f"  uid0 账号    {', '.join(security_check.get('uid0') or ['-'])}")
    _ep = security_check.get("empty_password")
    if _ep is None:
        print(dim("  空口令账号   /etc/shadow 不可读 (需 root), 未检测"))
    elif _ep:
        print(red(f"  空口令账号   {', '.join(_ep)}  立即设密码或锁定"))
    else:
        print(green("  空口令账号   无"))
    for _note in security_check.get("notes") or []:
        print(yellow(f"  不可读项     {_note}"))
    if security_check.get("risky_open_ports"):
        print(yellow(f"  高风险开放   {', '.join(security_check['risky_open_ports'])}  确认是否需对公网开放"))
if on("specs"):
    print()
    print(bold(cyan("▎机器规格")))
    print(f"  主机       {socket.gethostname()}")
    print(f"  系统       {os_name}")
    print(f"  内核       {platform.system()} {platform.release()} {platform.machine()}")
    print(f"  虚拟化     {virt}")
    if env_label: print(f"  环境       {env_label}")
    _freq = (f" · {cpu_mhz/1000:.2f} GHz" if cpu_mhz and cpu_mhz >= 1000
             else (f" · {cpu_mhz:.0f} MHz" if cpu_mhz else ""))
    print(dim("  — 宿主机 —"))
    if host_visible:
        print(f"  CPU        {cpu_model}")
        print(f"  核数       {host_cpus} 线程" + (f" / {cpu_phys} 物理核" if cpu_phys else "") + _freq)
        if host_mem_mib:
            print(f"  内存总量   {host_mem_mib} MiB")
        print(f"  磁盘总量   {str(host_disk_gib) + ' GiB' if host_disk_gib else '未知'}"
              f" · {disk_type}" + (f" · {disk_model}" if disk_model else ""))
    else:
        print(yellow("  宿主信息不可见（虚拟化隔离）") + dim("  VM 内只能看到分配的 vCPU/内存/磁盘"))
    print(dim("  — 本机实际分配 —"))
    _lim = []
    if quota_cpus: _lim.append(f"cgroup 限额 {quota_cpus:g} 核")
    if cpuset_n: _lim.append(f"cpuset {cpuset_n} 核")
    print(f"  CPU        {alloc_cpus:g} 核可用" + (dim("  (" + " · ".join(_lim) + ")") if _lim else ""))
    if mem_total:
        used = mem_total - mem_avail
        print(f"  内存       {alloc_mem_mib} MiB 分配 · 已用 {used} MiB ({used*100//mem_total}%)"
              f" · 可用 {mem_avail} MiB")
    print(f"  磁盘 /     {disk.total//2**30} GiB 分配 · 已用 {disk.used//2**30} GiB"
          f" ({disk.used*100//disk.total}%) · 可用 {disk.free//2**30} GiB · {disk_type}")
    print(f"  开机时长   {fmt_uptime(uptime_s)}")
    print(f"  负载       {load[0]:.2f} {load[1]:.2f} {load[2]:.2f}  " + dim("(1/5/15 分钟)")
          + (f" · steal {steal_pct}%" if steal_pct is not None else ""))
    for _note in oversell:
        print(f"  超售判定   " + (yellow(_note) if "疑似" in _note or "竞争" in _note else green(_note)))
if FOOTER:
    print(dim("  " + FOOTER))
if on("basic") or on("quality"):
    if prev:
        print(dim(f"  历史对比   上次 {prev.get('ts','-')} · 风险 {prev.get('risk','-')} · 解锁 {prev.get('unlock_ok','-')}/6"
                  f" · 记录 {hist_path}"))
    elif set(DEFAULT_KEYS) <= set(SELECTED):
        print(dim(f"  历史对比   首次运行, 已存 {hist_path}, 下次显示变化"))
_ok_n = sum(1 for _n,_ok,_r in COMPLETENESS if _ok is True)
_part_n = sum(1 for _n,_ok,_r in COMPLETENESS if _ok == "partial")
_partials = [f"{_n}({_r})" for _n,_ok,_r in COMPLETENESS if _ok == "partial"]
_missing = [f"{_n}({_r})" for _n,_ok,_r in COMPLETENESS if _ok is not True and _ok != "partial"]
print(f"  数据完整度 {_ok_n}/{len(COMPLETENESS)} 字段齐全"
      + (yellow(f" · 部分 {len(_partials)} 项: " + "、".join(_partials)) if _partials else "")
      + (yellow(" · 缺 " + "、".join(_missing)) if _missing else "")
      + (green("  全齐") if not _partials and not _missing else ""))
print(cyan("═" * W))
# ---------- json / png export ----------
if JSON_MODE:
    sys.stdout = sys.__stdout__
    print(json.dumps({"version":"0.1.0","platform":"linux","ip":mask_ip(ip),"ip_type":ip_type,"risk":risk,
      "country":country,"city":city,"asn":asn,"org":org,"ipv6":mask_ipv6(ipv6) if ipv6 else None,
      "unlock_ok":ok_unlock,"pings":cur["pings"],"speeds":cur["speeds"],
      "routes":[{"name":n,"line":classify_line(h, hop_operators),
        "hops":[{"hop":i+1,"ip":mask_hop(hh),
                 "operator":(hop_operators.get(hh) or (None,None))[0] if hh else None,
                 "region":(hop_operators.get(hh) or (None,None))[1] if hh else None,
                 "latency_ms":round(lat,1) if lat is not None else None}
                for i,(hh,lat) in enumerate(h)]} for n,_,_,h in routes],
      "cpu_single":cpu_single,"cpu_multi":cpu_multi,"disk_w":cur["disk_w"],
      "bl_listed":bl_listed,"bl_soft":bl_soft,"bl_detail":bl_detail,"specs":specs,
      "risk_factors":[{"name":n,"hit":f,"source":src} for n,f,src in risk_factors],
      "selected":SELECTED,"ip_sources_tried":len(IP_SOURCES_TRIED),
      "ip_query_status":"not_consented" if IP_QUERY_SKIPPED else ("success" if ip_query_ok else "failed"),
      "ip_query_skipped":IP_QUERY_SKIPPED,
      "ip_query_reason":("未授权，未发起第三方查询" if IP_QUERY_SKIPPED else
                         "查询成功" if ip_query_ok else "已授权但多源查询均无有效响应"),
      "ip_query_hint":("未授权；未联系公网 IP 查询服务" if IP_QUERY_SKIPPED else
                       "查询失败，不要将其当作有效结果；检查网络或服务后再重试"
                       if not ip_query_ok else "查询成功"),
      "warnings":DEPENDENCY_WARNINGS,
      "errors":([] if IP_QUERY_SKIPPED or ip_query_ok else
                ["公网 IP/归属查询失败：多源回退均无有效响应"]),
      "ports":[{"port":p,"name":n,"open":o} for p,n,o in port_scan],
      "dns":{"servers":[{"label":l,"server":sv,"rcode":rc,"ips":ips,"ms":ms}
                        for l,sv,rc,ips,ms in dns_check.get("servers",[])],
             "consistent":dns_check.get("consistent"),"polluted":dns_check.get("polluted")},
      "time":time_check,"security":security_check,
      "completeness":{"ok":sum(1 for _n,_ok,_r in COMPLETENESS if _ok is True),
                      "partial":sum(1 for _n,_ok,_r in COMPLETENESS if _ok == "partial"),
                      "total":len(COMPLETENESS),
                      "missing":[{"field":n,"reason":r,"partial":ok == "partial"}
                                 for n,ok,r in COMPLETENESS if ok is not True]},"mail25":{n:bool(b) for n,b in mail25}}, ensure_ascii=False))
    sys.exit(3 if (FAIL_ON_RISK is not None and risk is not None and risk >= FAIL_ON_RISK) else 0)
if PNG_PATH:
    try:
        from PIL import Image, ImageDraw, ImageFont
        _plain = re.sub(r"\033\[[0-9;]*m", "", "".join(_tee.buf))
        _lines = _plain.splitlines()
        _font = None
        for _fp in ("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
                    "/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc",
                    "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc",
                    "/usr/share/fonts/truetype/arphic/uming.ttc",
                    "C:/Windows/Fonts/msyh.ttc"):
            # no CJK font -> Chinese renders as tofu; warn after loop
            try: _font = ImageFont.truetype(_fp, 15); break
            except Exception: pass
        if _font is None:
            print("PNG 警告: 未找到中文字体, 中文可能显示为方块 (装 fonts-noto-cjk)", file=sys.stderr)
            _font = ImageFont.load_default()
        _w, _lh, _pad = conf_int("png_width",860), 21, 18
        _bg = (245,247,250) if CONF.get("theme")=="clean" else (18,20,28)
        _img = Image.new("RGB", (_w, _pad*2 + _lh*len(_lines)), _bg)
        _d = ImageDraw.Draw(_img)
        for _i,_l in enumerate(_lines):
            _col = (40,45,55) if CONF.get("theme")=="clean" else (220,225,235)
            if _l.startswith("▎"): _col=(90,200,250)
            elif "═" in _l: _col=(70,140,180)
            elif "结论" in _l: _col=(255,220,130)
            _d.text((_pad, _pad+_i*_lh), _l, font=_font, fill=_col)
        _img.save(PNG_PATH)
        print(f"PNG 报告已生成: {PNG_PATH}", file=sys.stderr)
    except ImportError:
        print("PNG 导出跳过: 未装 python PIL (pip install pillow)", file=sys.stderr)
    except Exception as _e:
        print(f"PNG 导出失败: {_e}", file=sys.stderr)
# ---------- share (local file only, never uploads) ----------
sys.stdout = _tee.real
_share = None
for _a in ARGS:
    if _a.startswith("--share="):
        _share = _a.split("=",1)[1].lower()
if _share is None and sys.stdout.isatty() and os.path.exists("/dev/tty"):
    print("分享方式: 1 打码版文本  2 不打码版文本  3 不分享 [1]")
    try:
        with open("/dev/tty") as _tty:
            sys.stdout.write("选择: "); sys.stdout.flush()
            _c = _tty.readline().strip()
    except Exception:
        _c = ""
    _share = {"2":"full","3":"none"}.get(_c, "masked")
if _share in ("masked","full"):
    _text = re.sub(r"\033\[[0-9;]*m", "", "".join(_tee.buf))
    if _share == "masked":
        # forced mask: --full must not leak plaintext into the masked report
        if ip:
            _text = _text.replace(ip, mask_ip_always(ip))
        if ipv6:
            _text = _text.replace(ipv6, mask_ipv6_always(ipv6))
        if _local_ip:
            _text = _text.replace(_local_ip, mask_ip_always(_local_ip))
        for _n,_h,_t,_hops in routes:
            for _hop,_lat in _hops:
                if _hop and mask_hop(_hop) != _hop:
                    _text = _text.replace(_hop, mask_ip_always(_hop))
    if _share == "full":
        _text = _text.replace(mask_ip(ip), ip)
        if ipv6: _text = _text.replace(mask_ipv6(ipv6), ipv6)
        if _local_ip:
            _text = _text.replace(mask_ip(_local_ip), _local_ip)
        for _n,_h,_t,_hops in routes:
            for _hop,_lat in _hops:
                if _hop: _text = _text.replace(mask_hop(_hop), _hop)
    _out = os.path.join(os.getcwd(), f"nodecheck-report-{_share}.txt")
    with open(_out, "w", encoding="utf-8") as _f:
        _f.write(_text)
    print(f"已生成{'打码' if _share=='masked' else '不打码'}版报告: {_out} (仅本地文件, 未上传)")
if FAIL_ON_RISK is not None and risk is not None and risk >= FAIL_ON_RISK:
    sys.exit(3)

PYEOF
