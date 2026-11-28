"""Subcommand runners for `scripts/emu-test`: status, smoke, full, deep, case."""
import json
import time
from pathlib import Path
from typing import Any

from .bridge import QaBridgeClient, collect_qa_events, detect_package
from .driver import DeviceDriver

SUPPORTED_CASES = (
    "launch",
    "bridge_state",
    "deeplinks",
    "yolo_roundtrip",
    "local_tools_preset",
    "workspace_setup",
    "chat_quick_card",
    "monkey",
)


def detect_mode(state: dict[str, Any]) -> str:
    if not state.get("ok") and state.get("error") == "provider_not_found":
        return "legacy_no_bridge"
    if not state.get("ok"):
        return f"bridge_error:{state.get('error')}"
    if state.get("is_test_build"):
        return "test_build"
    if state.get("ai_automation_mode"):
        return "release_unlocked"
    return "release_locked"


class EmuTestRunner:
    def __init__(self, pkg: str | None = None, serial: str | None = None, out_dir: str = "build/emu-test-out"):
        self.serial = serial
        self.pkg = pkg or detect_package(serial=serial)
        self.drv = DeviceDriver(serial=serial)
        self.bridge = QaBridgeClient(pkg=self.pkg, serial=serial)
        self.out_dir = Path(out_dir)
        self.out_dir.mkdir(parents=True, exist_ok=True)
        self.steps: list[dict[str, Any]] = []

    def _record(self, name: str, ok: bool, detail: str, shot: bool = True):
        self.steps.append({"case": name, "ok": ok, "detail": detail, "metrics": self.drv.collect_metrics(self.pkg)})
        if shot:
            self.drv.screencap(self.out_dir, name)

    def _dismiss_warning_if_needed(self, state: dict[str, Any]):
        if not state.get("ok"):
            return
        if state.get("is_test_build") and not state.get("test_warning_dismissed"):
            if not self.drv.tap_node(["qa_test_warning_confirm", "I understand, continue", "我已知晓，继续使用"], exact=True):
                self.bridge.dismiss_test_warning()
            time.sleep(0.6)
        elif not state.get("is_test_build") and state.get("ai_automation_mode"):
            if self.drv.tap_node(["qa_release_automation_reminder_confirm", "I understand, continue", "我已知晓，继续使用"], exact=True):
                time.sleep(0.6)

    def cmd_status(self) -> dict[str, Any]:
        state = self.bridge.get_state()
        logs = self.drv.adb("logcat", "-d", check=False)
        events = collect_qa_events(logs)
        return {
            "command": "status",
            "package": self.pkg,
            "screen": f"{self.drv.w}x{self.drv.h}",
            "mode": detect_mode(state),
            "state": state,
            "recent_qa_events": len(events),
        }

    def run_case(self, case_name: str, monkey_events: int = 200) -> dict[str, Any]:
        state = self.bridge.get_state()
        mode = detect_mode(state)
        writes_ready = mode in ("test_build", "release_unlocked")

        if case_name == "launch":
            self.drv.cold_launch(self.pkg)
            state = self.bridge.get_state()
            self._dismiss_warning_if_needed(state)
            self._record("launch", True, f"Cold launch ok (mode={detect_mode(state)})")
        elif case_name == "bridge_state":
            self._record("bridge_state", bool(state.get("ok")), json.dumps(state, ensure_ascii=False), shot=False)
        elif case_name == "deeplinks":
            routes = ["tool_approvals", "local_tools", "workspace", "settings"]
            visited = []
            for r in routes:
                self.drv.open_deeplink(self.pkg, r)
                self.drv.screencap(self.out_dir, f"deeplink_{r}")
                visited.append(r)
                self.drv.back()
            self._record("deeplinks", True, f"Visited deep links: {', '.join(visited)}", shot=False)
        elif case_name == "yolo_roundtrip":
            if writes_ready:
                r1 = self.bridge.set_yolo(True)
                r2 = self.bridge.set_yolo(False)
                ok = bool(r1.get("ok") and r2.get("ok"))
                self._record("yolo_roundtrip", ok, f"on={r1.get('ok')} off={r2.get('ok')}", shot=False)
            else:
                self._record("yolo_roundtrip", False, f"Skipped: bridge writes locked (mode={mode})", shot=False)
        elif case_name == "local_tools_preset":
            if writes_ready:
                r = self.bridge.enable_local_tools(preset="dev_suite")
                self._record("local_tools_preset", bool(r.get("ok")), json.dumps(r, ensure_ascii=False), shot=False)
            else:
                self.drv.open_deeplink(self.pkg, "local_tools")
                ok = self.drv.tap_node(["local_tool_preset_dev_suite"], exact=True)
                self._record("local_tools_preset", ok, "Applied dev_suite via UI preset button")
                self.drv.back()
        elif case_name == "workspace_setup":
            if writes_ready:
                r = self.bridge.setup_workspace(name="qa-workspace", backend="PROOT")
                self._record("workspace_setup", bool(r.get("ok")), json.dumps(r, ensure_ascii=False), shot=False)
            else:
                self._record("workspace_setup", False, f"Skipped: bridge writes locked (mode={mode})", shot=False)
        elif case_name == "chat_quick_card":
            self.drv.cold_launch(self.pkg)
            self._dismiss_warning_if_needed(self.bridge.get_state())
            found = self.drv.find_node(["qa_chat_quick_card", "qa_quick_action_approval"], exact=True) is not None
            expected = writes_ready
            ok = (found == expected)
            self._record("chat_quick_card", ok, f"visible={found} expected={expected} (mode={mode})")
        elif case_name == "monkey":
            self.drv.adb(
                "shell", "monkey", "-p", self.pkg,
                "--throttle", "120", "--pct-touch", "60", "--pct-motion", "25", "--pct-nav", "15",
                str(monkey_events),
                check=False,
            )
            time.sleep(1.5)
            self._record("monkey", True, f"Completed {monkey_events} monkey events")
        else:
            raise ValueError(f"Unknown case '{case_name}'. Supported: {', '.join(SUPPORTED_CASES)}")

        return self._finalize(command=f"case:{case_name}")

    def run_suite(self, suite: str, monkey_events: int = 250) -> dict[str, Any]:
        self.drv.adb("logcat", "-c", check=False)
        cases = {
            "smoke": ["launch", "bridge_state", "deeplinks"],
            "full": ["launch", "bridge_state", "local_tools_preset", "workspace_setup", "deeplinks", "chat_quick_card"],
            "deep": ["launch", "bridge_state", "yolo_roundtrip", "local_tools_preset", "workspace_setup", "deeplinks", "chat_quick_card", "monkey"],
        }[suite]
        for c in cases:
            self.run_case(c, monkey_events=monkey_events)
        return self._finalize(command=suite)

    def _finalize(self, command: str) -> dict[str, Any]:
        logs = self.drv.adb("logcat", "-d", check=False)
        crashes = [ln for ln in logs.splitlines() if "FATAL EXCEPTION" in ln or "ANR in " in ln]
        events = collect_qa_events(logs)
        state = self.bridge.get_state()
        report = {
            "command": command,
            "package": self.pkg,
            "mode": detect_mode(state),
            "screen": f"{self.drv.w}x{self.drv.h}",
            "steps": self.steps,
            "qa_events_count": len(events),
            "qa_events": events[-50:],
            "crashes_found": len(crashes),
            "crash_lines": crashes[:20],
            "ok": len(crashes) == 0 and all(s["ok"] for s in self.steps),
        }
        (self.out_dir / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
        return report
