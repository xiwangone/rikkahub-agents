"""UIAutomator, deep-link, screenshot, and metrics driver for `scripts/emu-test`."""
import re
import time
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

from .bridge import run_adb


class DeviceDriver:
    def __init__(self, serial: str | None = None):
        self.serial = serial
        self.w, self.h = self._get_screen_size()

    def adb(self, *args: str, binary: bool = False, check: bool = True):
        return run_adb(list(args), serial=self.serial, binary=binary, check=check)

    def _get_screen_size(self) -> tuple[int, int]:
        out = self.adb("shell", "wm", "size", check=False)
        m = re.search(r"(\d+)x(\d+)", out)
        return (int(m.group(1)), int(m.group(2))) if m else (1080, 2400)

    def open_deeplink(self, pkg: str, route: str, wait_s: float = 1.2):
        uri = f"rikkahub://open/{route.lstrip('/')}"
        self.adb("shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", uri, "-p", pkg, check=False)
        time.sleep(wait_s)

    def cold_launch(self, pkg: str, wait_s: float = 3.2):
        self.adb("shell", "am", "force-stop", pkg, check=False)
        time.sleep(0.8)
        self.adb("shell", "monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1", check=False)
        time.sleep(wait_s)

    def dump_nodes(self) -> list[dict[str, Any]]:
        raw = self.adb("exec-out", "uiautomator", "dump", "/dev/tty", check=False)
        idx = raw.find("<hierarchy")
        if idx < 0:
            return []
        end = raw.rfind("</hierarchy>")
        xml_text = raw[idx : end + len("</hierarchy>")] if end >= 0 else raw[idx:]
        try:
            root = ET.fromstring(xml_text)
        except ET.ParseError:
            return []
        nodes = []
        for n in root.iter("node"):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.attrib.get("bounds", ""))
            if not m:
                continue
            x1, y1, x2, y2 = map(int, m.groups())
            nodes.append({
                "text": n.attrib.get("text", ""),
                "desc": n.attrib.get("content-desc", ""),
                "res": n.attrib.get("resource-id", ""),
                "cls": n.attrib.get("class", "").split(".")[-1],
                "checked": n.attrib.get("checked") == "true",
                "cx": (x1 + x2) // 2,
                "cy": (y1 + y2) // 2,
            })
        return nodes

    def find_node(self, candidates: list[str], exact: bool = True) -> dict[str, Any] | None:
        low = [c.lower() for c in candidates]
        for n in self.dump_nodes():
            t, d, r = n["text"].lower(), n["desc"].lower(), n["res"].lower()
            r_short = r.split("/")[-1] if "/" in r else r
            for lc in low:
                if (t == lc or d == lc or r == lc or r_short == lc) if exact else (lc in t or lc in d or lc in r):
                    return n
        return None

    def tap_node(self, candidates: list[str], exact: bool = True, wait_s: float = 0.8) -> bool:
        n = self.find_node(candidates, exact=exact)
        if not n:
            return False
        self.adb("shell", "input", "tap", str(n["cx"]), str(n["cy"]), check=False)
        time.sleep(wait_s)
        return True

    def back(self, wait_s: float = 0.6):
        self.adb("shell", "input", "keyevent", "KEYCODE_BACK", check=False)
        time.sleep(wait_s)

    def screencap(self, out_dir: Path, name: str):
        data = self.adb("exec-out", "screencap", "-p", binary=True, check=False)
        if data:
            (out_dir / f"{name}.png").write_bytes(data)

    def collect_metrics(self, pkg: str) -> dict[str, str]:
        gfx = self.adb("shell", "dumpsys", "gfxinfo", pkg, check=False)
        mem = self.adb("shell", "dumpsys", "meminfo", pkg, check=False)
        jank_m = re.search(r"Janky frames:\s*(\d+)\s*\(([^)]+)\)", gfx)
        p95_m = re.search(r"95th percentile:\s*(\d+ms)", gfx)
        pss_m = re.search(r"TOTAL PSS:\s*(\d+)", mem)
        return {
            "janky": f"{jank_m.group(1)} ({jank_m.group(2)})" if jank_m else "n/a",
            "p95": p95_m.group(1) if p95_m else "n/a",
            "pss_kb": pss_m.group(1) if pss_m else "n/a",
        }
