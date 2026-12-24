#!/usr/bin/env python3
"""Check when the installed region owner accepts a provisional candidate."""

import importlib
import sys
import unittest
from pathlib import Path
from unittest.mock import Mock, patch


class InstalledRegionHoldTest(unittest.TestCase):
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
