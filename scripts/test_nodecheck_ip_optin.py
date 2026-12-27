#!/usr/bin/env python3
"""Synthetic regression tests for NodeCheck's explicit public-IP opt-in."""

import ast
import json
import os
import pty
import select
import subprocess
import tempfile
import time
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "app/src/main/assets/nodecheck.sh"


class NodeCheckPublicIpOptInTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="nodecheck-optin-test-")
        self.addCleanup(self.temp.cleanup)
        self.tmp = Path(self.temp.name)
        self.bin = self.tmp / "bin"
        self.bin.mkdir()
        self.capture = self.tmp / "embedded-python.txt"
        self.curl_log = self.tmp / "curl.log"
        self._stub("python3", "cat >\"$NODECHECK_CAPTURE\"\nprintf 'IP_OPTIN=%s\\n' \"${NODECHECK_PUBLIC_IP_OPTIN-unset}\"\n")
        self._stub("curl", "printf '%s\\n' \"$*\" >>\"$NODECHECK_CURL_LOG\"\nprintf '{}\\n'\n")
        self._stub("ping", "exit 0\n")
        self._stub("traceroute", "exit 0\n")
        self.env = os.environ.copy()
        self.env.update({
            "PATH": f"{self.bin}:/usr/bin:/bin",
            "NODECHECK_CAPTURE": str(self.capture),
            "NODECHECK_CURL_LOG": str(self.curl_log),
        })

    def _stub(self, name, body):
        path = self.bin / name
        path.write_text("#!/bin/sh\n" + body, encoding="utf-8")
        path.chmod(0o755)

    def _run_noninteractive(self, *extra_args):
        return subprocess.run(
            ["/bin/bash", str(SCRIPT), "--no-install", *extra_args],
            input="",
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            env=self.env,
            timeout=10,
            check=False,
        )

    def _run_interactive(self, answer):
        pid, master = pty.fork()
        if pid == 0:
            os.execve("/bin/bash", ["/bin/bash", str(SCRIPT), "--no-install"], self.env)

        output = bytearray()
        answered = False
        deadline = time.monotonic() + 10
        status = None
        try:
            while time.monotonic() < deadline:
                ready, _, _ = select.select([master], [], [], 0.1)
                if ready:
                    try:
                        chunk = os.read(master, 4096)
                    except OSError:  # PTY closes when its child exits.
                        chunk = b""
                    output.extend(chunk)
                    if not answered and b"[y/N]" in output:
                        os.write(master, answer + b"\n")
                        answered = True
                waited, child_status = os.waitpid(pid, os.WNOHANG)
                if waited:
                    status = child_status
                    break
            if status is None:
                os.kill(pid, 9)
                _, status = os.waitpid(pid, 0)
                self.fail("interactive NodeCheck process timed out")
        finally:
            os.close(master)

        self.assertTrue(answered, output.decode("utf-8", "replace"))
        return os.waitstatus_to_exitcode(status), output.decode("utf-8", "replace")

    def test_noninteractive_run_defaults_to_no_consent_and_makes_no_curl_request(self):
        result = self._run_noninteractive()
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("IP_OPTIN=0", result.stdout)
        self.assertFalse(self.curl_log.exists() and self.curl_log.read_text().strip())

    def test_interactive_y_and_n_are_explicit_opt_in_choices(self):
        yes_status, yes_output = self._run_interactive(b"y")
        self.assertEqual(0, yes_status, yes_output)
        self.assertIn("IP_OPTIN=1", yes_output)

        no_status, no_output = self._run_interactive(b"n")
        self.assertEqual(0, no_status, no_output)
        self.assertIn("IP_OPTIN=0", no_output)

    def test_allow_public_ip_flag_is_explicit_noninteractive_opt_in(self):
        result = self._run_noninteractive("--allow-public-ip")
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("IP_OPTIN=1", result.stdout)

    def test_noninteractive_json_marks_ip_lookups_not_consented_not_failed(self):
        isolated_home = self.tmp / "isolated-home"
        isolated_cache = self.tmp / "isolated-cache"
        isolated_home.mkdir()
        env = os.environ.copy()
        env.update({
            "PATH": "/usr/bin:/bin",
            "HOME": str(isolated_home),
            "XDG_CACHE_HOME": str(isolated_cache),
            "TMPDIR": str(self.tmp),
        })
        result = subprocess.run(
            ["/bin/bash", str(SCRIPT), "--no-install", "--only=basic,quality,ipv6", "--json"],
            input="",
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=env,
            timeout=20,
            check=False,
        )
        self.assertEqual(0, result.returncode, result.stdout)
        data = json.loads(result.stdout)
        self.assertEqual("not_consented", data["ip_query_status"])
        self.assertTrue(data["ip_query_skipped"])
        self.assertEqual("未授权，未发起第三方查询", data["ip_query_reason"])
        self.assertIn("未授权", data["ip_query_hint"])
        self.assertEqual([], data["errors"])
        # Missing-dependency warnings depend on the host toolset; only the
        # not-consented marking above is environment-independent.
        reasons = [entry["reason"] for entry in data["completeness"]["missing"]]
        self.assertTrue(any("未查询（未授权）" in reason for reason in reasons))
        self.assertNotIn("IP 查询失败: 网络/源不可达", result.stdout)

    def test_direct_ipv4_metadata_and_ipv6_lookups_are_guarded(self):
        shell = SCRIPT.read_text(encoding="utf-8")
        python = shell.split("<<'PYEOF'\n", 1)[1].split("\nPYEOF\n", 1)[0]
        tree = ast.parse(python)
        guards = [node for node in tree.body
                  if isinstance(node, ast.If)
                  and isinstance(node.test, ast.Name)
                  and node.test.id == "PUBLIC_IP_OPTIN"]
        self.assertEqual(1, len(guards))
        guarded_source = ast.get_source_segment(python, guards[0])
        for endpoint in (
            "api.ipify.org", "ident.me", "ifconfig.me/ip", "icanhazip.com",
            "api.ip.sb/ip", "ip-api.com", "ipwho.is", "ipapi.co",
        ):
            self.assertIn(endpoint, guarded_source)

        ipv6_guarded = any(
            isinstance(node, ast.If)
            and isinstance(node.test, ast.BoolOp)
            and isinstance(node.test.op, ast.And)
            and any(isinstance(value, ast.Name)
                    and value.id == "PUBLIC_IP_OPTIN"
                    for value in node.test.values)
            and "api6.ipify.org" in (ast.get_source_segment(python, node) or "")
            for node in ast.walk(tree)
        )
        self.assertTrue(ipv6_guarded, "IPv6 egress lookup must require the same opt-in")

        self.assertIn('if [ "$NODECHECK_PUBLIC_IP_OPTIN" = "1" ]; then', shell)
        self.assertIn("https://api.ipify.org", shell)
        self.assertIn('"--allow-public-ip"', shell)
        self.assertIn("[ -t 0 ] && [ -e /dev/tty ]", shell)

    def test_powershell_public_ip_lookups_are_opt_in(self):
        ps1 = (ROOT / "app/src/main/assets/nodecheck.ps1").read_text(encoding="utf-8-sig")
        self.assertIn("[switch]$AllowPublicIp", ps1)
        self.assertIn("$script:PublicIpAllowed = [bool]$AllowPublicIp", ps1)
        self.assertIn("Read-Host", ps1)
        gate = ps1.index("if ($script:PublicIpAllowed) {")
        for endpoint in ("api.ipify.org", "ip-api.com/json", "ipwho.is", "ipapi.co"):
            self.assertGreater(ps1.index(endpoint), gate, endpoint)
        self.assertIn("if ($script:PublicIpAllowed) { try { $v6", ps1)
        self.assertIn("$todo.Count -gt 0 -and $script:PublicIpAllowed", ps1)
        self.assertIn("未查询 (未授权)", ps1)


if __name__ == "__main__":
    unittest.main()
