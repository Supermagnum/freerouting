#!/usr/bin/env python3
"""Unit tests for automated issue and pull request triage helpers."""

import importlib.util
import unittest
from pathlib import Path
from unittest.mock import patch


def load_auto_triage():
    script_path = Path(__file__).with_name("auto-triage.py")
    spec = importlib.util.spec_from_file_location("auto_triage", script_path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


auto_triage = load_auto_triage()


class AutoTriageAvailabilityTest(unittest.TestCase):
    def test_select_available_labels_keeps_existing_and_drops_missing(self):
        requested = {"Java", "GUI", "bug"}
        available = {"bug", "documentation"}

        applicable = auto_triage.select_available_labels(requested, available)

        self.assertEqual(applicable, {"bug"})

    def test_milestone_to_apply_skips_missing_future_milestone(self):
        milestone = auto_triage.milestone_to_apply(None, "Future", set())

        self.assertIsNone(milestone)

    def test_milestone_to_apply_uses_future_when_present(self):
        milestone = auto_triage.milestone_to_apply(None, "Future", {"Future", "2.7"})

        self.assertEqual(milestone, "Future")

    def test_milestone_to_apply_preserves_existing_milestone(self):
        milestone = auto_triage.milestone_to_apply({"title": "2.7"}, "Future", {"Future"})

        self.assertIsNone(milestone)

    @patch.object(auto_triage, "run_cmd")
    def test_triage_pull_request_skips_edit_when_labels_and_milestone_are_missing(
        self, run_cmd
    ):
        def fake_run_cmd(cmd, retries=3, delay=2):
            if cmd[:3] == ["gh", "pr", "diff"]:
                return "src/main/java/app/freerouting/gui/board/BoardFrame.java"
            if cmd[:3] == ["gh", "label", "list"]:
                return '[{"name": "bug"}]'
            if cmd[:2] == ["gh", "api"]:
                return ""
            raise AssertionError(f"unexpected command: {cmd}")

        run_cmd.side_effect = fake_run_cmd

        auto_triage.triage_pull_request(
            {
                "number": 1,
                "title": "CI: run GUI Accessibility for fix/duplicate-layer-names",
                "labels": [],
                "milestone": None,
            }
        )

        edited = [
            call.args[0]
            for call in run_cmd.call_args_list
            if call.args[0][:3] == ["gh", "pr", "edit"]
        ]
        self.assertEqual(edited, [])

    @patch.object(auto_triage, "run_cmd")
    def test_triage_pull_request_applies_existing_labels_and_milestone(self, run_cmd):
        def fake_run_cmd(cmd, retries=3, delay=2):
            if cmd[:3] == ["gh", "pr", "diff"]:
                return "src/main/java/app/freerouting/gui/board/BoardFrame.java"
            if cmd[:3] == ["gh", "label", "list"]:
                return '[{"name": "Java"}, {"name": "GUI"}, {"name": "CI"}]'
            if cmd[:2] == ["gh", "api"]:
                return "Future\n2.7"
            if cmd[:3] == ["gh", "pr", "edit"]:
                return ""
            raise AssertionError(f"unexpected command: {cmd}")

        run_cmd.side_effect = fake_run_cmd

        auto_triage.triage_pull_request(
            {
                "number": 1,
                "title": "CI: run GUI Accessibility for fix/duplicate-layer-names",
                "labels": [],
                "milestone": None,
            }
        )

        edit_cmds = [
            call.args[0]
            for call in run_cmd.call_args_list
            if call.args[0][:3] == ["gh", "pr", "edit"]
        ]
        self.assertEqual(len(edit_cmds), 1)
        edit_cmd = edit_cmds[0]
        self.assertIn("--milestone", edit_cmd)
        self.assertIn("Future", edit_cmd)
        self.assertIn("Java", edit_cmd)
        self.assertIn("GUI", edit_cmd)
        self.assertIn("CI", edit_cmd)


if __name__ == "__main__":
    unittest.main()
