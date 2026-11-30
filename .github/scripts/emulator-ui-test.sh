#!/usr/bin/env bash
# 模拟器测试步骤：仪器测试、2×冷启动冒烟门禁与 AI 巡检，由 03 工作流在模拟器启动后调用。
# 环境变量：MODE / VARIANT / API_LEVEL / ONLY_SCENARIOS / AI_PATROL_MODEL / ALLOW_NO_MOCK / APK_URL
# 以及 AI_PATROL_OPENAI_BASE_URL / AI_PATROL_OPENAI_API_KEY（缺失时跳过 AI 巡检）。
set -uo pipefail

MODE="${MODE:-instrumentation}"
VARIANT="${VARIANT:-debug}"
APK_URL="${APK_URL:-}"
echo "模式：$MODE / 变体：$VARIANT / API：${API_LEVEL:-?}"
chmod +x gradlew
INST_RC=0
PATROL_RC=0
SMOKE_RC=0

install_apk_resilient() {
  local apk="$1"
  local pkg="$2"
  echo "安装 $apk"
  if adb install -r -t "$apk"; then
    return 0
  fi
  echo "::warning::adb install 失败（可能存在签名冲突），卸载旧包 $pkg 后重试…"
  adb uninstall "$pkg" >/dev/null 2>&1 || true
  adb install -r -t "$apk"
}

prepare_emulator_env() {
  local pkg="$1"
  echo "== 预置模拟器锁屏凭据与运行时权限（$pkg）=="
  # Vault 凭证库测试依赖已设置的锁屏凭据
  adb shell locksettings set-pin 123456 >/dev/null 2>&1 || true
  for perm in     android.permission.POST_NOTIFICATIONS     android.permission.ACCESS_FINE_LOCATION     android.permission.ACCESS_COARSE_LOCATION     android.permission.READ_MEDIA_IMAGES     android.permission.RECORD_AUDIO     android.permission.CAMERA     android.permission.SEND_SMS; do
    adb shell pm grant "$pkg" "$perm" >/dev/null 2>&1 || true
  done
  adb shell appops set "$pkg" MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1 || true
  adb shell appops set "$pkg" SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1 || true
}

run_cold_launch_smoke() {
  local pkg="$1"
  echo "== 2× 冷启动冒烟门禁（$pkg）=="
  adb logcat -c >/dev/null 2>&1 || true
  local failed=0
  local pids=()
  for i in 1 2; do
    adb shell am force-stop "$pkg" >/dev/null 2>&1 || true
    sleep 1
    adb shell monkey -p "$pkg" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
    sleep 4
    local pid
    pid=$(adb shell pidof "$pkg" 2>/dev/null | tr -d '\r' | awk '{print $1}')
    if [ -z "$pid" ]; then
      echo "::error::第 $i 次冷启动后进程未存活（$pkg）"
      failed=1
    else
      pids+=("$pid")
    fi
    adb shell uiautomator dump /sdcard/smoke_dump.xml >/dev/null 2>&1 || true
    if adb shell cat /sdcard/smoke_dump.xml 2>/dev/null | grep -qiE "SafeMode|Safe Mode"; then
      echo "::error::第 $i 次冷启动命中 SafeMode"
      failed=1
    fi
  done

  adb logcat -d > emulator-logcat.txt 2>/dev/null || true
  local fatal_cnt anr_cnt oom_cnt pss_kb
  fatal_cnt=$(grep -c "FATAL EXCEPTION" emulator-logcat.txt 2>/dev/null || true)
  anr_cnt=$(grep -c "ANR in $pkg" emulator-logcat.txt 2>/dev/null || true)
  oom_cnt=$(grep -c "OutOfMemoryError" emulator-logcat.txt 2>/dev/null || true)
  pss_kb=$(adb shell dumpsys meminfo "$pkg" 2>/dev/null | awk '/TOTAL PSS:/ {print $3; exit}' | tr -d '\r')

  if [ "${fatal_cnt:-0}" -gt 0 ] || [ "${anr_cnt:-0}" -gt 0 ] || [ "${oom_cnt:-0}" -gt 0 ]; then
    echo "::error::冷启动日志检出异常（FATAL=$fatal_cnt ANR=$anr_cnt OOM=$oom_cnt）"
    failed=1
  fi

  {
    echo "- 包名：\`$pkg\`"
    echo "- 2× 冷启动 PID：\`${pids[*]:-none}\`"
    echo "- 崩溃检出：FATAL=\`${fatal_cnt:-0}\` / ANR=\`${anr_cnt:-0}\` / OOM=\`${oom_cnt:-0}\`"
    echo "- TOTAL PSS：\`${pss_kb:-n/a} KB\`"
  } > cold-launch-summary.md
  cat cold-launch-summary.md
  return "$failed"
}

if [ "$MODE" = "instrumentation" ] || [ "$MODE" = "both" ]; then
  echo "== 仪器测试 :app:connectedDebugAndroidTest（x86_64 单架构）=="
  ./gradlew :app:connectedDebugAndroidTest -PrikkaAbi=x86_64 --build-cache --continue 2>&1 | tee connected-test.log
  INST_RC=${PIPESTATUS[0]}
  echo "仪器测试退出码：$INST_RC"
fi

if [ "$MODE" = "ai_patrol" ] || [ "$MODE" = "both" ]; then
  echo "== AI 巡检（$VARIANT）=="
  if [ "$VARIANT" = "release" ]; then
    PKG="excp.rikkahub.agents"
  else
    PKG="excp.rikkahub.agents.debug"
  fi

  if [ -n "$APK_URL" ]; then
    echo "从外部 URL 下载现成 x86_64 APK（跳过重编）…"
    if curl -fL -o /tmp/ci-target.apk "$APK_URL"; then
      install_apk_resilient /tmp/ci-target.apk "$PKG" || PATROL_RC=1
    else
      echo "::error::APK_URL 下载失败"
      PATROL_RC=1
    fi
  elif [ "$VARIANT" = "release" ]; then
    APK_DIR="app/build/outputs/apk/release"
    echo "构建 release x86_64 APK（R8 / -PrikkaAbi=x86_64）…"
    ./gradlew :app:assembleRelease -PrikkaAbi=x86_64 --build-cache 2>&1 | tail -20
    APK=$(ls -1 "$APK_DIR"/*x86_64*.apk "$APK_DIR"/*universal*.apk "$APK_DIR"/*.apk 2>/dev/null | head -1)
    if [ -z "$APK" ]; then
      echo "::error::没找到 release x86_64 APK（$APK_DIR）"
      PATROL_RC=1
    else
      install_apk_resilient "$APK" "$PKG" || PATROL_RC=1
    fi
  else
    if ! adb shell pm list packages 2>/dev/null | grep -q "$PKG"; then
      echo "安装 debug x86_64 APK…"
      ./gradlew :app:installDebug -PrikkaAbi=x86_64 --build-cache 2>&1 | tail -5 || PATROL_RC=1
    fi
  fi

  if [ "$PATROL_RC" = "0" ]; then
    prepare_emulator_env "$PKG"
    run_cold_launch_smoke "$PKG" || SMOKE_RC=1
  fi

  if [ -z "${AI_PATROL_OPENAI_BASE_URL:-}" ] || [ -z "${AI_PATROL_OPENAI_API_KEY:-}" ]; then
    echo "::warning::未配置 AI_PATROL_OPENAI_BASE_URL / AI_PATROL_OPENAI_API_KEY，跳过 AI 巡检（不是失败）"
    echo "AI 巡检已跳过：未配置 Secrets AI_PATROL_OPENAI_BASE_URL / AI_PATROL_OPENAI_API_KEY" > ai-patrol-skipped.txt
  elif [ "$PATROL_RC" = "0" ] && [ "$SMOKE_RC" = "0" ]; then
    SCEN_PATH="tools/emulator-ai-tester/scenarios.json"
    ONLY="${ONLY_SCENARIOS:-}"
    if [ -n "$ONLY" ]; then
      echo "只跑指定场景：$ONLY"
      jq --arg names "$ONLY" '
        [ .[] | select(.name as $n
            | ($names | split(",") | map(gsub("^\s+|\s+$";""))
            | index($n)) != null) ]'         "$SCEN_PATH" > /tmp/scenarios-filtered.json
      echo "选中 $(jq 'length' /tmp/scenarios-filtered.json) 个场景"
      SCEN_PATH="/tmp/scenarios-filtered.json"
    fi

    export OPENAI_BASE_URL="${AI_PATROL_OPENAI_BASE_URL:-}"
    export OPENAI_API_KEY="${AI_PATROL_OPENAI_API_KEY:-}"
    export MODEL="${AI_PATROL_MODEL:-gpt-4o-mini}"
    EXTRA=()
    if [ "${ALLOW_NO_MOCK:-true}" = "true" ]; then EXTRA+=(--allow-no-mock); fi
    python3 tools/emulator-ai-tester/run_ai_ui_test.py       --scenarios "$SCEN_PATH"       --package "$PKG"       "${EXTRA[@]}"       --out "ai-patrol-reports-$VARIANT" 2>&1 | tee ai-patrol.log
    PATROL_RC=${PIPESTATUS[0]}
    echo "AI 巡检退出码：$PATROL_RC"
    adb logcat -d > emulator-logcat.txt 2>/dev/null || true
  fi
fi

if [ "$INST_RC" != "0" ] || [ "$SMOKE_RC" != "0" ] || [ "$PATROL_RC" != "0" ]; then
  echo "::error::测试失败（仪器=$INST_RC，冷启动冒烟=$SMOKE_RC，巡检=$PATROL_RC）"
  exit 1
fi
echo "全部通过"
