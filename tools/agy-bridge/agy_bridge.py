#!/usr/bin/env python3
"""LAN/tailnet bridge between the app and an unmodified agy process.

The app connects over TCP, sends one JSON hello line carrying a shared token
and an allowlisted agent command, then the bridge relays the agent's
stdin/stdout byte for byte. Agent stderr is buffered separately and,
with the exit code, sent in a trailer line after stdout EOF
(`\n\0AGY_EXIT:<code>:<stderr-len>\n<stderr>`) which the app strips.
The agent itself is never modified and its credentials never leave
this host. Update the bridge together with the app.

Security posture:
- Bind to a private or tailnet address only; the app refuses public targets.
- The token is compared in constant time and never logged.
- Only fixed agent commands are accepted; arbitrary shell is refused.
- One connection runs one agent process; closing the socket ends it.

Usage:
    AGY_BRIDGE_TOKEN=... python3 agy_bridge.py --bind 100.x.y.z --port 8765
"""

import argparse
import hmac
import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import threading

# Exact commands the app may request, mapped to argv. The shell fallback in
# the app sends the same logical command wrapped for POSIX PATH lookup; both
# spellings resolve to the same argv here.
ALLOWED = {
    "agy --version": ["--version"],
    "agy login --status": ["login", "--status"],
    "agy login --no-browser": ["login", "--no-browser"],
    "agy acp --login": ["acp", "--login"],
    "agy acp --process-per-session": ["acp", "--process-per-session"],
    "agy acp --process-per-session --dangerously-skip-permissions": [
        "acp", "--process-per-session", "--dangerously-skip-permissions",
    ],
    "agy usage --json": ["usage", "--json"],
    "agy acp": ["acp"],
    "agy acp --dangerously-skip-permissions": [
        "acp", "--dangerously-skip-permissions",
    ],
    "pwd": None,  # answered by the bridge itself
}


def normalize(command: str) -> str:
    cmd = " ".join(command.strip().split())
    # Unwrap the POSIX PATH fallback the app uses for SSH hosts. Extract
    # the exact `exec agy ...` segment and match it whole: a substring
    # match would silently drop trailing flags (e.g. Turbo) and could
    # accept a spelling the app never sent.
    if cmd.startswith("if command -v agy"):
        marker = "then exec agy"
        start = cmd.find(marker)
        if start < 0:
            return cmd
        rest = cmd[start + len(marker):]
        segment = rest.split(";", 1)[0].strip()
        candidate = "agy" + (" " + segment if segment else "")
        return candidate if candidate in ALLOWED else cmd
    return cmd


def find_agy() -> str:
    found = shutil.which("agy")
    if found:
        return found
    candidate = os.path.expanduser("~/.local/bin/agy")
    return candidate


def relay(src, dst_write, done: threading.Event) -> None:
    try:
        while True:
            data = src.read1(65536) if hasattr(src, "read1") else src.read(65536)
            if not data:
                break
            dst_write(data)
    except (OSError, ValueError):
        pass
    finally:
        done.set()


def handle(conn: socket.socket, token: str) -> None:
    proc = None
    try:
        conn.settimeout(30)
        hello = b""
        while b"\n" not in hello and len(hello) < 8192:
            chunk = conn.recv(4096)
            if not chunk:
                return
            hello += chunk
        line, _, rest = hello.partition(b"\n")
        try:
            request = json.loads(line.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            conn.sendall(b"ERR bad hello\n")
            return
        supplied = str(request.get("token", ""))
        # Compare as bytes: compare_digest on str raises TypeError for
        # non-ASCII input, which would kill the handler thread silently.
        if not hmac.compare_digest(supplied.encode("utf-8"), token.encode("utf-8")):
            conn.sendall(b"ERR unauthorized\n")
            return
        command = normalize(str(request.get("command", "")))
        if command not in ALLOWED:
            conn.sendall(b"ERR command not allowed\n")
            return
        conn.sendall(b"OK\n")
        conn.settimeout(None)
        if command == "pwd":
            conn.sendall((os.path.expanduser("~") + "\n").encode())
            conn.sendall(b"\n\x00AGY_EXIT:0:0\n")
            return
        argv = [find_agy()] + ALLOWED[command]
        # stderr stays off the protocol stream: merging it would corrupt
        # JSON output (usage --json, ACP lines) whenever the agent logs
        # a warning. It is buffered (bounded) and sent in the exit
        # trailer after stdout EOF so the app can still show it.
        proc = subprocess.Popen(
            argv,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            start_new_session=True,
        )
        if rest:
            proc.stdin.write(rest)
            proc.stdin.flush()
        in_done = threading.Event()
        out_done = threading.Event()
        stderr_buf = bytearray()
        stderr_lock = threading.Lock()

        def drain_stderr() -> None:
            try:
                while True:
                    data = proc.stderr.read1(65536)
                    if not data:
                        break
                    with stderr_lock:
                        stderr_buf.extend(data)
                        if len(stderr_buf) > 65536:
                            del stderr_buf[: len(stderr_buf) - 65536]
            except (OSError, ValueError):
                pass

        def to_proc(data: bytes) -> None:
            proc.stdin.write(data)
            proc.stdin.flush()

        def to_conn(data: bytes) -> None:
            conn.sendall(data)

        t_in = threading.Thread(
            target=relay, args=(conn.makefile("rb"), to_proc, in_done), daemon=True
        )
        t_out = threading.Thread(
            target=relay, args=(proc.stdout, to_conn, out_done), daemon=True
        )
        t_err = threading.Thread(target=drain_stderr, daemon=True)
        t_in.start()
        t_out.start()
        t_err.start()
        # Wait for the process, but a client disconnect must end it:
        # blocking in proc.wait() alone leaves the agent running as an
        # orphan when the app goes away mid-session.
        while proc.poll() is None:
            if in_done.wait(timeout=0.2):
                # Client closed its side. Close agent stdin first so it
                # can exit on EOF, then escalate in the finally block.
                try:
                    proc.stdin.close()
                except (OSError, ValueError):
                    pass
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    pass
                break
        if proc.poll() is None:
            # Still alive after disconnect grace: finally kills the group.
            pass
        else:
            out_done.wait(timeout=2)
            t_err.join(timeout=2)
            # Exit trailer: the app strips this from the stream and
            # recovers the real exit code plus bounded stderr. Without
            # it the app cannot tell signed-in from signed-out.
            with stderr_lock:
                err = bytes(stderr_buf)
            try:
                conn.sendall(
                    b"\n\x00AGY_EXIT:%d:%d\n" % (proc.returncode, len(err)) + err
                )
            except OSError:
                pass
    except (OSError, ValueError):
        pass
    finally:
        if proc is not None and proc.poll() is None:
            # Kill the whole process group so agent children do not linger
            # as orphans after the app disconnects.
            try:
                os.killpg(proc.pid, signal.SIGTERM)
            except (ProcessLookupError, PermissionError):
                proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except (ProcessLookupError, PermissionError):
                    proc.kill()
        try:
            # shutdown first: close() alone defers the real close while
            # the relay thread's makefile holds a reference, so the app
            # would never see EOF after the agent exits.
            conn.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            conn.close()
        except OSError:
            pass


def main() -> int:
    parser = argparse.ArgumentParser(description="agy LAN bridge")
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    token = os.environ.get("AGY_BRIDGE_TOKEN", "")
    if len(token) < 16:
        print("AGY_BRIDGE_TOKEN must be set (16+ chars)", file=sys.stderr)
        return 2
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind((args.bind, args.port))
    server.listen(8)
    print(f"agy bridge listening on {args.bind}:{args.port}", flush=True)
    while True:
        conn, _addr = server.accept()
        threading.Thread(target=handle, args=(conn, token), daemon=True).start()


if __name__ == "__main__":
    raise SystemExit(main())
