"""ADB client for Yao QaBridgeProvider (`content://<pkg>.qa_bridge`) and YAO_QA_EVENT logs."""
import json
import re
import shlex
import subprocess
from typing import Any


def run_adb(args: list[str], serial: str | None = None, binary: bool = False, check: bool = True):
    cmd = ["adb"]
    if serial:
        cmd.extend(["-s", serial])
    cmd.extend(args)
    res = subprocess.run(cmd, capture_output=True)
    if check and res.returncode != 0:
        err = res.stderr.decode("utf-8", errors="replace").strip()
        out = res.stdout.decode("utf-8", errors="replace").strip()
        raise RuntimeError(f"adb {' '.join(args)} failed (rc={res.returncode}): {err or out}")
    return res.stdout if binary else res.stdout.decode("utf-8", errors="replace")


def detect_package(serial: str | None = None) -> str:
    out = run_adb(["shell", "pm", "list", "packages"], serial=serial)
    pkgs = [
        ln[len("package:") :].strip()
        for ln in out.splitlines()
        if ln.startswith("package:") and ("rikkahub" in ln.lower() or "yao" in ln.lower())
    ]
    if not pkgs:
        raise RuntimeError("No Yao/RikkaHub package found on device; pass --pkg explicitly.")
    for p in pkgs:
        if p.endswith(".debug"):
            return p
    return pkgs[0]


def parse_bundle_json(raw_output: str) -> dict[str, Any]:
    text = raw_output.strip()
    if "Could not find provider" in text or "No provider found" in text or "Unknown authority" in text:
        return {"ok": False, "error": "provider_not_found", "raw": text}
    m = re.search(r"json=(\{.*\})\s*\}\]", text, flags=re.DOTALL) or re.search(r"json=(\{.*\})", text, flags=re.DOTALL)
    if not m:
        return {"ok": False, "error": "unparseable_bridge_response", "raw": text}
    candidate = m.group(1).strip()
    while candidate and not candidate.endswith("}"):
        candidate = candidate[:-1]
    try:
        return json.loads(candidate)
    except json.JSONDecodeError as e:
        return {"ok": False, "error": "invalid_json", "detail": str(e), "raw": text}


def collect_qa_events(logcat_text: str) -> list[dict[str, Any]]:
    events: list[dict[str, Any]] = []
    for line in logcat_text.splitlines():
        if "YAO_QA_EVENT" not in line:
            continue
        idx = line.find("{")
        if idx < 0:
            continue
        try:
            events.append(json.loads(line[idx:]))
        except json.JSONDecodeError:
            events.append({"raw": line[idx:]})
    return events


class QaBridgeClient:
    def __init__(self, pkg: str, serial: str | None = None):
        self.pkg = pkg
        self.serial = serial
        self.uri = f"content://{pkg}.qa_bridge"

    def call(self, method: str, payload: dict[str, Any] | str | None = None) -> dict[str, Any]:
        parts = ["content", "call", "--uri", self.uri, "--method", method]
        if payload is not None:
            arg_str = payload if isinstance(payload, str) else json.dumps(payload, separators=(",", ":"), ensure_ascii=False)
            parts.extend(["--arg", arg_str])
        raw = run_adb(["shell", " ".join(shlex.quote(p) for p in parts)], serial=self.serial, check=False)
        return parse_bundle_json(raw)

    def get_state(self) -> dict[str, Any]:
        return self.call("get_state")

    def dismiss_test_warning(self) -> dict[str, Any]:
        return self.call("dismiss_test_warning")

    def set_yolo(self, enabled: bool) -> dict[str, Any]:
        return self.call("set_yolo", {"enabled": enabled})

    def enable_local_tools(self, preset: str | None = None, tools: list[str] | None = None) -> dict[str, Any]:
        body: dict[str, Any] = {}
        if preset:
            body["preset"] = preset
        if tools is not None:
            body["tools"] = tools
        return self.call("enable_local_tools", body)

    def setup_workspace(self, name: str = "qa-workspace", backend: str | None = None) -> dict[str, Any]:
        body: dict[str, Any] = {"name": name}
        if backend:
            body["backend"] = backend
        return self.call("setup_workspace", body)

    def configure_provider(self, base_url: str, api_key: str = "", name: str = "QA OpenAI", model_id: str | None = None) -> dict[str, Any]:
        body: dict[str, Any] = {"name": name, "base_url": base_url, "api_key": api_key, "set_default": True}
        if model_id:
            body["model_id"] = model_id
        return self.call("configure_provider", body)
