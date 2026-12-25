#!/usr/bin/env python3
"""Check when the installed region owner accepts a provisional candidate."""

import importlib
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch


class InstalledRegionHoldTest(unittest.TestCase):
    def test_current_work_requires_clean_legacy_and_phase_specific_region_types(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            region = importlib.import_module("kind_installed_region_hold")

        tag = "r1-" + "-".join(["1" * 32, "2" * 32, "3" * 32])
        keys = (f"tick:{{{tag}}}:meta", f"tick-executor-lease:{{{tag}}}",
                f"tick:{{{tag}}}:session-binding:42")
        cache = tuple((role, "none") for role in ("queue", "pending", "command-index",
                                             "command-index-ready", "mutation-lock", "lock"))

        def observation(types, cache_types=cache, durable=(("commands", False),), *, names=keys):
            return SimpleNamespace(
                coordination_key_types=tuple(zip(names, types, strict=True)),
                cache_key_types=cache_types, durable_work=durable, tenant_region_tag=tag,
            )

        initial = observation(("none", "none", "none"))
        region._require_current_work(initial, initial, released=False)
        for types in (("hash", "string", "hash"), ("hash", "none", "hash"),
                      ("hash", "string", "none")):
            live = observation(types)
            region._require_current_work(initial, live, released=True)
            with self.assertRaises(RuntimeError):
                region._require_current_work(initial, live, released=False)
        for live in (
            observation(("list", "string", "hash")),
            observation(("none", "string", "none")),
            observation(("hash", "hash", "hash")),
            observation(("hash", "string", "string")),
            observation(("hash", "string", "hash"), names=(*keys[:2], "unrelated")),
            observation(("hash", "string", "hash"), cache_types=(*cache[:-2], ("mutation-lock", "string"), cache[-1])),
            observation(("hash", "string", "hash"), durable=(("commands", True),)),
        ):
            with self.assertRaises(RuntimeError):
                region._require_current_work(initial, live, released=True)

    def test_reused_region_requires_complete_check_in_new_play_generation(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            region = importlib.import_module("kind_installed_region_hold")
            window_module = importlib.import_module("kind_play_check_window")
        with tempfile.TemporaryDirectory() as temporary:
            window = window_module.PlayCheckWindow(Path(temporary))
            checked = Mock()
            local = Mock()
            served = region._RegionWindowQualification(window, checked, local)
            window.open()
            served()
            served()
            checked.assert_not_called()
            self.assertEqual(local.call_count, 2)
            window.close(Mock())
            checked.assert_called_once()
            window.open()
            served()
            self.assertEqual(checked.call_count, 2)
            served()
            self.assertEqual(checked.call_count, 2)
            window.close(Mock())
            self.assertEqual(checked.call_count, 3)

    def test_readiness_polls_repeat_only_the_local_check_after_one_complete_answer(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            region = importlib.import_module("kind_installed_region_hold")
        complete = Mock(side_effect=[RuntimeError("custody not proven"), None, None])
        local = Mock()
        served = region._ReadinessCheck(complete, local)
        with self.assertRaisesRegex(RuntimeError, "custody not proven"):
            served()
        served()
        served()
        local.assert_not_called()
        served()
        self.assertEqual(complete.call_count, 3)
        local.assert_called_once()

    def test_changed_generation_during_complete_recheck_refuses_answer(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            region = importlib.import_module("kind_installed_region_hold")
        window = Mock()
        window.open_generation.side_effect = [1, 2]
        window.join.side_effect = [True, False]
        checked = Mock()
        local = Mock()
        served = region._RegionWindowQualification(window, checked, local)
        served()
        with self.assertRaisesRegex(RuntimeError, "window changed"):
            served()
        checked.assert_called_once()
        local.assert_called_once()

    def test_provisional_region_poll_is_only_a_signal_before_fresh_custody(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            region = importlib.import_module("kind_installed_region_hold")

        actor = {"actor": "exact"}
        provisional = {"transitionId": "original"}
        for latest in (provisional, {"transitionId": "changed"}):
            with self.subTest(latest=latest):
                stop = Mock()
                stop.wait.return_value = stop.is_set.return_value = False
                receipt = Mock(side_effect=[RuntimeError("not provisional"), provisional, latest])

                def verify_signal_before_custody(*, current_receipt=receipt):
                    self.assertEqual(current_receipt.call_count, 2)

                custody = Mock(side_effect=verify_signal_before_custody)
                with (
                    patch.object(region, "read_installed_fixture_actor", return_value=actor),
                    patch.object(region, "read_installed_original_new_receipt", receipt),
                ):
                    if latest == provisional:
                        self.assertEqual(region._await_installed_provisional({}, {}, custody, stop), actor)
                    else:
                        with self.assertRaisesRegex(RuntimeError, "candidate changed before region qualification"):
                            region._await_installed_provisional({}, {}, custody, stop)
                stop.wait.assert_called_once_with(0.25)
                custody.assert_called_once()
                self.assertEqual(receipt.call_count, 3)


if __name__ == "__main__":
    unittest.main()
