#!/usr/bin/env python3
"""Check the retained cache read behind the installed region incarnation."""

import sys
import unittest
from pathlib import Path
from unittest.mock import Mock, patch


class InstalledRegionCacheReadTest(unittest.TestCase):
    def test_legacy_locks_use_exact_string_template_wire_keys(self):
        tools = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(tools), *sys.path]):
            import kind_installed_region_incarnation as region

        keys = dict(region._legacy_tick_keys(27, 638))
        self.assertEqual(set(keys), {"queue", "pending", "command-index", "command-index-ready",
                                    "mutation-lock", "lock"})
        for role, wire in keys.items():
            raw = f"gamesession:tick:{role}:27:638".encode("ascii")
            expected = raw if role in ("lock", "mutation-lock") else (
                b"\xac\xed\x00\x05\x74" + len(raw).to_bytes(2, "big") + raw
            )
            self.assertEqual(wire, expected, role)

    def test_all_types_are_read_between_exact_process_and_pod_checks(self):
        tools = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(tools), *sys.path]):
            import kind_installed_region_incarnation as region

        retained = Mock(name="retainedCache")
        retained.name = "redis-cache"
        scope = Mock()
        scope.kubectl.side_effect = lambda *args: ("kubectl-fixture", *args)
        keys = dict(region._legacy_tick_keys(27, 638))
        for changed in (False, True):
            process_ids = iter((b"1" * 40, (b"2" if changed else b"1") * 40))
            def output(command, *, input, current_process_ids=process_ids, **_):
                if command[-2:] == ("INFO", "SERVER"):
                    return Mock(returncode=0, stdout=b"run_id:" + next(current_process_ids) + b"\r\n")
                self.assertEqual(command[-2:], ("-x", "TYPE"))
                self.assertIn(input, keys.values())
                return Mock(returncode=0, stdout=b"none\n")

            with (
                self.subTest(changed=changed),
                patch.object(region.RetainedPod, "read", return_value=retained) as pod,
                patch.object(region.subprocess, "run", side_effect=output) as execute,
            ):
                if changed:
                    with self.assertRaisesRegex(RuntimeError, "cache process changed"):
                        region._read_cache_work(scope, retained, lambda cap: cap, 27, 638)
                else:
                    process, types = region._read_cache_work(scope, retained, lambda cap: cap, 27, 638)
                    self.assertEqual(process, "1" * 40)
                    self.assertEqual(types, tuple((key, "none") for key in keys))
                operations = execute.call_args_list
                self.assertEqual(operations[0].args[0][-2:], ("INFO", "SERVER"))
                self.assertEqual(operations[-1].args[0][-2:], ("INFO", "SERVER"))
                self.assertCountEqual([call.kwargs["input"] for call in operations[1:-1]], list(keys.values()))
                self.assertEqual(pod.call_count, 1 if changed else 2)


if __name__ == "__main__":
    unittest.main()
