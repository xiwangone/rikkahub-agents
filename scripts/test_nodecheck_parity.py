#!/usr/bin/env python3
"""NodeCheck parity: nodecheck.sh (Linux) vs nodecheck.ps1 (Windows) — static, fast.

Guards against the two copies drifting apart (e.g. a new switch added to only one
side). Run standalone or from CI:  python3 scripts/test_nodecheck_parity.py
"""
import re
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
SH = ROOT / "app/src/main/assets/nodecheck.sh"
PS = ROOT / "app/src/main/assets/nodecheck.ps1"

sh = SH.read_text(encoding="utf-8", errors="replace")
ps = PS.read_text(encoding="utf-8", errors="replace")

fails = []


def check(name, cond, detail=""):
    print(("ok   " if cond else "FAIL ") + name + ("" if cond else f" :: {detail}"))
    if not cond:
        fails.append(name)


def ps_modules(text):
    m = re.search(r"\$Modules\s*=\s*@\((.*?)\n\)", text, re.S)
    return re.findall(r'@\("([a-z0-9]+)"', m.group(1)) if m else []


def sh_modules(text):
    m = re.search(r"MODULES\s*=\s*\[(.*?)\]", text, re.S)
    return re.findall(r'\("([a-z0-9]+)"', m.group(1)) if m else []


psm, shm = ps_modules(ps), sh_modules(sh)
check("module list parsed both sides", len(psm) >= 10 and len(shm) >= 10,
      f"ps={len(psm)} sh={len(shm)}")
check("module keys identical", psm == shm, f"ps-only={set(psm)-set(shm)} sh-only={set(shm)-set(psm)}")

# mirror switches
check("public-ip opt-in: sh --allow-public-ip", "--allow-public-ip" in sh)
check("public-ip opt-in: ps $AllowPublicIp", "$AllowPublicIp" in ps)
check("json mode: sh --json", "--json" in sh)
check("json mode: ps $Json", "[switch]$Json" in ps)
check("version: sh --version", "--version" in sh)
check("version: ps $Version", "[switch]$Version" in ps)
check("init-config: sh --init-config", "--init-config" in sh)
check("init-config: ps $InitConfig", "[switch]$InitConfig" in ps)
check("no-color: sh --no-color", "--no-color" in sh)
check("no-color: ps $NoColor", "[switch]$NoColor" in ps)

# config keys
check("config history_keep: sh", "history_keep" in sh)
check("config history_keep: ps", "history_keep" in ps)
check("config modules: sh", "modules=" in sh)
check("config modules: ps", "modules" in ps and ".nodecheck.conf" in ps)

# JSON core keys present on both sides
CORE = ["version", "platform", "ip", "ip_type", "risk", "unlock_ok",
        "ip_query_status", "ip_query_skipped", "warnings", "errors", "completeness"]
for k in CORE:
    check(f"json key {k}: sh", (f'"{k}"' in sh) or (f'"{k}":' in sh))
    check(f"json key {k}: ps", (k in ps))
check("sh json platform=linux", '"platform":"linux"' in sh)
check("ps json platform=windows", 'platform = "windows"' in ps)
check("sh route hop attribution gated by opt-in", "if todo and not IP_QUERY_SKIPPED:" in sh)
check("ps route hop attribution gated by opt-in", '$todo.Count -gt 0 -and $script:PublicIpAllowed' in ps)
check("ps console UTF-8 for Windows PowerShell 5.1", "OutputEncoding = New-Object System.Text.UTF8Encoding" in ps)

# history platform + rotation parity
check("ps history rotation history-*.json", "history-*.json" in ps)
check("sh history rotation history-*.json", "history-*.json" in sh)
check("ps history platform", 'platform = "windows"' in ps)

check("fail-on-risk: sh", "--fail-on-risk" in sh)
check("fail-on-risk: ps", "$FailOnRisk" in ps)
check("ping_nodes config: sh", "ping_nodes" in sh)
check("ping_nodes config: ps", "ping_nodes" in ps)
check("speed_nodes config: sh", "speed_nodes" in sh)
check("speed_nodes config: ps", "speed_nodes" in ps)
check("risk wording both: 未检出机房特征", "未检出机房特征" in sh and "未检出机房特征" in ps)
check("tor risk 95 both", "risk = 95" in sh and "$risk = 95" in ps)
check("ps defaults speed node list present", "mirrors.ustc.edu.cn/ubuntu-releases" in ps)

print()
if fails:
    print(f"FAILED ({len(fails)}): {', '.join(fails[:12])}")
    raise SystemExit(1)
print("PASS: nodecheck parity checks")
