#!/usr/bin/env python3
"""Offline static regression checks for NodeCheck's Windows history privacy."""
import json
from pathlib import Path

SOURCE = Path(__file__).resolve().parents[4] / "app/src/main/assets/nodecheck.ps1"
source = SOURCE.read_text(encoding="utf-8-sig")


def section(start: str, end: str) -> str:
    return source.split(start, 1)[1].split(end, 1)[0]


def test_history_omits_raw_egress_ip_and_uses_new_schema():
    history = section("# history (local JSON)", "# data completeness")
    synthetic_result = {"ts": "2026-01-02 03:04", "risk": 10, "ip": "198.51.100.27", "asn": "AS64500 Example"}
    serialized_fixture = json.dumps(synthetic_result)
    assert '$histPath = Join-Path $histDir "last-v2.json"' in history
    assert 'schema = "nodecheck-history-v2"' in history
    assert "ip = $ip" not in history
    assert '"ip"' not in history and "198.51.100.27" not in history
    assert json.loads(serialized_fixture)["ip"] == "198.51.100.27"
    assert "Set-Content $histPath" in history


def test_legacy_history_is_read_only_and_unrecognized_v2_is_not_overwritten():
    history = section("# history (local JSON)", "# data completeness")
    legacy_bytes = json.dumps({"ts": "legacy", "risk": 45, "ip": "203.0.113.9", "note": "keep-me"}).encode()
    assert '$legacyHistPath = Join-Path $histDir "last.json"' in history
    assert "$legacyHistPath) { $legacyHistPath }" in history
    assert "Set-Content $legacyHistPath" not in history
    assert '$existingHistory.schema -ne "nodecheck-history-v2"' in history
    assert "$canWriteHistory = $false" in history
    assert json.loads(legacy_bytes)["note"] == "keep-me"


def test_transcript_requires_explicit_report_selection():
    setup = section("$script:TranscriptPath = $null", 'Write-Host ("═" * 62)')
    assert 'Read-Host "分享方式: 1 打码版文本  2 不打码版文本  3 不分享 [3]"' in setup
    assert 'default {"none"}' in setup
    assert 'if ($Share -eq "masked" -or $Share -eq "full")' in setup
    assert "Start-Transcript -Path $script:TranscriptPath | Out-Null" in setup
    assert "-Force" not in setup
    assert "[guid]::NewGuid()" in setup


if __name__ == "__main__":
    test_history_omits_raw_egress_ip_and_uses_new_schema()
    test_legacy_history_is_read_only_and_unrecognized_v2_is_not_overwritten()
    test_transcript_requires_explicit_report_selection()
    print("PASS: NodeCheck history and transcript privacy checks")
