#!/usr/bin/env python3
"""Local unit tests for tools/emulator-ai-tester/run_ai_ui_test.py.

Stdlib only: python3 -m unittest test_run_ai_ui_test -v
Covers the P9 patrol-reuse fixes: parse_coords range validation, the
VLM re-ask loop for malformed coordinates, home-screen detection for the
inter-scenario reset, and the mock-server pre-flight check; plus the pass
gate (foreground package, UI-tree markers, screenshot content) that keeps
a model-claimed pass from reporting success unverified. Nothing here
touches adb or the network (urlopen is stubbed where needed).
"""
import unittest
from unittest import mock

import run_ai_ui_test as runner


class ParseCoordsTest(unittest.TestCase):
    def test_tap_valid(self):
        self.assertEqual(runner.parse_coords({"x": 100, "y": 200}, "tap"), [100, 200])

    def test_swipe_valid(self):
        self.assertEqual(
            runner.parse_coords({"x": 100, "y": 200, "x2": 300, "y2": 400}, "swipe"),
            [100, 200, 300, 400],
        )

    def test_boundary_zero_and_1080_ok(self):
        self.assertEqual(runner.parse_coords({"x": 0, "y": 1080}, "tap"), [0, 1080])

    def test_non_numeric_string_raises(self):
        # Patrol 2026-11-25: swipe came back with x="x" and int() threw.
        with self.assertRaises(ValueError):
            runner.parse_coords({"x": "x", "y": 200, "x2": 300, "y2": 400}, "swipe")
        with self.assertRaises(ValueError):
            runner.parse_coords({"x": 100, "y": "y"}, "tap")

    def test_out_of_range_raises(self):
        with self.assertRaises(ValueError):
            runner.parse_coords({"x": 2000, "y": 200}, "tap")
        with self.assertRaises(ValueError):
            runner.parse_coords({"x": 100, "y": -5}, "tap")

    def test_missing_key_raises(self):
        with self.assertRaises(KeyError):
            runner.parse_coords({"x": 100}, "tap")

    def test_non_coord_action_returns_none(self):
        for act in ("wait", "back", "input_text", "stress_burst", "pass", "fail"):
            self.assertIsNone(runner.parse_coords({"x": "x"}, act))

    def test_float_is_truncated_like_before(self):
        self.assertEqual(runner.parse_coords({"x": 540.7, "y": 200}, "tap"), [540, 200])


class AcquireValidDecisionTest(unittest.TestCase):
    def _asker(self, decisions):
        calls = []

        def ask_fn(reask):
            calls.append(reask)
            return decisions[min(reask, len(decisions) - 1)]

        return ask_fn, calls

    def test_valid_first_try(self):
        ask_fn, calls = self._asker([{"action": "tap", "x": 100, "y": 200}])
        decision, coords, error = runner.acquire_valid_decision(ask_fn)
        self.assertEqual(coords, [100, 200])
        self.assertIsNone(error)
        self.assertEqual(calls, [0])

    def test_bad_then_valid_reasks_once(self):
        ask_fn, calls = self._asker([
            {"action": "swipe", "x": "x", "y": 200, "x2": 300, "y2": 400},
            {"action": "swipe", "x": 100, "y": 200, "x2": 300, "y2": 400},
        ])
        decision, coords, error = runner.acquire_valid_decision(ask_fn)
        self.assertEqual(coords, [100, 200, 300, 400])
        self.assertIsNone(error)
        self.assertEqual(calls, [0, 1])

    def test_out_of_range_then_valid(self):
        ask_fn, calls = self._asker([
            {"action": "tap", "x": 2000, "y": 200},
            {"action": "tap", "x": 100, "y": 200},
        ])
        _, coords, error = runner.acquire_valid_decision(ask_fn)
        self.assertEqual(coords, [100, 200])
        self.assertIsNone(error)

    def test_two_reasks_exhausted_returns_error(self):
        bad = {"action": "tap", "x": "x", "y": 200}
        ask_fn, calls = self._asker([bad, bad, bad, bad])
        decision, coords, error = runner.acquire_valid_decision(ask_fn)
        self.assertIsNotNone(error)
        self.assertIsInstance(error, ValueError)
        self.assertIsNone(coords)
        # Initial ask + 2 re-asks, no more.
        self.assertEqual(calls, [0, 1, 2])

    def test_pass_accepted_without_coords(self):
        ask_fn, calls = self._asker([{"action": "pass", "reason": "ok"}])
        decision, coords, error = runner.acquire_valid_decision(ask_fn)
        self.assertIsNone(coords)
        self.assertIsNone(error)
        self.assertEqual(decision["action"], "pass")

    def test_fail_accepted_without_coords(self):
        ask_fn, calls = self._asker([{"action": "fail", "reason": "clipped"}])
        decision, coords, error = runner.acquire_valid_decision(ask_fn)
        self.assertIsNone(coords)
        self.assertIsNone(error)

    def test_coord_hint_states_range(self):
        self.assertIn("0", runner.COORD_HINT)
        self.assertIn("1080", runner.COORD_HINT)
        self.assertIn("integer", runner.COORD_HINT.lower())


class HomeScreenTest(unittest.TestCase):
    def _nodes(self, *pairs):
        return [{"text": t, "desc": d} for t, d in pairs]

    def test_home_markers_detected(self):
        # Grounded in p9-patrol-repro/02-newchat.xml.
        nodes = self._nodes(("New Chat", ""), ("", "Chat History"), ("", "Send"))
        self.assertTrue(runner.is_home_screen(nodes))

    def test_only_one_marker_is_not_home(self):
        self.assertFalse(runner.is_home_screen(self._nodes(("New Chat", ""))))
        self.assertFalse(runner.is_home_screen(self._nodes(("", "Chat History"))))

    def test_empty_dump_is_not_home(self):
        self.assertFalse(runner.is_home_screen([]))

    def test_settings_page_is_not_home(self):
        nodes = self._nodes(("Extensions", ""), ("", "Back"), ("Search Settings", ""))
        self.assertFalse(runner.is_home_screen(nodes))


class NodesContainTest(unittest.TestCase):
    def test_matches_text_or_desc(self):
        nodes = [{"text": "Test Search", "desc": ""}, {"text": "", "desc": "Other"}]
        self.assertTrue(runner.nodes_contain(nodes, ["Test Search"]))
        self.assertTrue(runner.nodes_contain(nodes, ["Other"]))
        self.assertFalse(runner.nodes_contain(nodes, ["Missing"]))


class CheckMockServerTest(unittest.TestCase):
    def _scenarios(self):
        return [
            {"name": "chat_drawer", "goal": "x"},
            {"name": "provider_batch_remove_dialog", "goal": "x", "requires": "mock-provider"},
        ]

    def test_no_mock_dependent_scenarios_skips_check(self):
        with mock.patch("urllib.request.urlopen") as urlopen:
            runner.check_mock_server([{"name": "a", "goal": "x"}], False)
            urlopen.assert_not_called()

    def test_mock_up_prints_ok(self):
        resp = mock.MagicMock()
        resp.status = 200
        resp.__enter__.return_value = resp
        with mock.patch("urllib.request.urlopen", return_value=resp):
            runner.check_mock_server(self._scenarios(), False)  # no exit

    def test_mock_down_exits_without_flag(self):
        with mock.patch("urllib.request.urlopen", side_effect=ConnectionError("down")):
            with self.assertRaises(SystemExit) as ctx:
                runner.check_mock_server(self._scenarios(), False)
            self.assertEqual(ctx.exception.code, 2)

    def test_mock_down_allowed_with_flag(self):
        with mock.patch("urllib.request.urlopen", side_effect=ConnectionError("down")):
            runner.check_mock_server(self._scenarios(), True)  # no exit


class PngIsValidTest(unittest.TestCase):
    def _png(self):
        return runner.PNG_SIGNATURE + b"\x00\x00\x00\rIHDR" + b"\x00" * 20 + b"\x00\x00\x00\x00IEND\xaeB`\x82"

    def test_complete_png_ok(self):
        self.assertTrue(runner.png_is_valid(self._png()))

    def test_empty_and_truncated_rejected(self):
        self.assertFalse(runner.png_is_valid(b""))
        self.assertFalse(runner.png_is_valid(runner.PNG_SIGNATURE))
        self.assertFalse(runner.png_is_valid(self._png()[:20]))

    def test_non_png_rejected(self):
        self.assertFalse(runner.png_is_valid(b"not a png at all, just text......"))


class ParseForegroundPackageTest(unittest.TestCase):
    def test_current_focus(self):
        text = "mCurrentFocus=Window{abc123 u0 excp.rikkahub.agents.debug/me.rerere.MainActivity}"
        self.assertEqual(runner.parse_foreground_package(text), "excp.rikkahub.agents.debug")

    def test_focused_app(self):
        text = "mFocusedApp=ActivityRecord{def456 u0 com.example.other/.MainActivity t42}"
        self.assertEqual(runner.parse_foreground_package(text), "com.example.other")

    def test_unknown_returns_empty(self):
        self.assertEqual(runner.parse_foreground_package("no focus lines here"), "")


class EvaluatePassTest(unittest.TestCase):
    PKG = "excp.rikkahub.agents.debug"

    def _nodes(self, *texts):
        return [{"text": t, "desc": ""} for t in texts]

    def test_verified_pass_stands(self):
        self.assertIsNone(
            runner.evaluate_pass(self._nodes("Test Search"), ["Test Search"], self.PKG, self.PKG)
        )

    def test_empty_ui_tree_rejected(self):
        self.assertIn("empty", runner.evaluate_pass([], ["X"], self.PKG, self.PKG))

    def test_wrong_foreground_rejected(self):
        reason = runner.evaluate_pass(self._nodes("Test Search"), ["Test Search"], "com.other", self.PKG)
        self.assertIn("com.other", reason)

    def test_unknown_foreground_rejected(self):
        self.assertIn("could not be determined",
                      runner.evaluate_pass(self._nodes("Test Search"), ["Test Search"], "", self.PKG))

    def test_missing_markers_declaration_rejected(self):
        self.assertIn("no assert_contains",
                      runner.evaluate_pass(self._nodes("Anything"), [], self.PKG, self.PKG))

    def test_marker_not_visible_rejected(self):
        self.assertIn("target not reached",
                      runner.evaluate_pass(self._nodes("Home"), ["Test Search"], self.PKG, self.PKG))


class ValidateScenariosTest(unittest.TestCase):
    def test_complete_scenario_ok(self):
        self.assertEqual(
            runner.validate_scenarios(
                [{"name": "a", "goal": "g", "assert_contains": ["X"]}]
            ),
            [],
        )

    def test_missing_asserts_reported(self):
        problems = runner.validate_scenarios([{"name": "a", "goal": "g"}])
        self.assertEqual(len(problems), 1)
        self.assertIn("assert_contains", problems[0])

    def test_missing_goal_reported(self):
        problems = runner.validate_scenarios([{"name": "a", "assert_contains": ["X"]}])
        self.assertIn("goal", problems[0])


if __name__ == "__main__":
    unittest.main()
