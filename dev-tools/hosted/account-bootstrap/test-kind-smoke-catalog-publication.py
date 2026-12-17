"""Exercise the ordinary Game Session writer's POSIX publication phases."""

import os
import stat
import subprocess
import sys
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / "installed-smoke"))
from kind_smoke_catalog_publication import METADATA_FORMAT, PROBE, Publication, parse_probe, wait_for_publication


@unittest.skipUnless(hasattr(os, "geteuid") and os.geteuid() > 0, "requires a nonroot Linux catalog writer")
class NativeCatalogPublicationTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.final = self.directory / "catalogs.json"
        self.partial = self.directory / "catalogs-123.partial"
        self.device = self.directory.stat().st_dev
        self.writer_uid = os.geteuid()
        self.time = 7

    def create_partial(self):
        with self.partial.open("xb") as stream:
            self.partial.chmod(0o600)
            stream.write(b"bounded inert owner publication bytes")
            stream.flush()
            os.fsync(stream.fileno())

    def sample(self):
        raw = subprocess.check_output(
            ["sh", "-c", PROBE, "catalog-publication", str(self.final), METADATA_FORMAT], timeout=2,
        )
        return parse_probe(raw, writer_uid=self.writer_uid, device=self.device)

    def wait(self, observe, seconds=2):
        def pause(delay):
            self.time += delay
        return wait_for_publication(observe, seconds=seconds, clock=lambda: self.time, pause=pause)

    def test_single_deadline_covers_absent_two_link_and_exact_ready(self):
        seen = []
        deadlines = []

        def ordinary_writer_progress(deadline):
            deadlines.append(deadline)
            result = self.sample()
            seen.append(None if result is None else result.links)
            if result is None:
                self.create_partial()
                self.final.hardlink_to(self.partial)
            elif result.links == 2:
                self.partial.unlink()
            return result

        ready = self.wait(ordinary_writer_progress)
        self.assertEqual(seen, [None, 2, 1])
        self.assertEqual(deadlines, [9, 9, 9])
        self.assertEqual((ready.device, ready.inode, ready.links), (self.device, self.final.stat().st_ino, 1))
        self.assertFalse(self.partial.exists())

    def test_exact_unlink_during_metadata_observation_can_complete(self):
        self.create_partial()
        self.final.hardlink_to(self.partial)

        def metadata():
            return subprocess.check_output(["stat", "-c", METADATA_FORMAT, str(self.final)], timeout=2)

        before = metadata()
        self.partial.unlink()
        observed = parse_probe(before + metadata(), writer_uid=self.writer_uid, device=self.device)
        self.assertEqual(observed, self.sample())

    def test_changed_identity_after_two_links_is_not_retried(self):
        self.create_partial()
        self.final.hardlink_to(self.partial)
        calls = 0

        def changed(_):
            nonlocal calls
            calls += 1
            current = self.sample()
            if calls == 1:
                self.partial.unlink()
                replacement = self.directory / "ordinary-replacement"
                replacement.write_bytes(b"bounded inert owner publication bytes")
                replacement.chmod(0o600)
                replacement.replace(self.final)
            return current

        with self.assertRaisesRegex(ValueError, "identity changed"):
            self.wait(changed)
        self.assertEqual(calls, 2)

    def test_permanent_metadata_refusal_is_not_retried(self):
        self.create_partial()
        self.final.hardlink_to(self.partial)
        self.final.chmod(0o640)
        calls = 0

        def wrong_mode(_):
            nonlocal calls
            calls += 1
            return self.sample()

        with self.assertRaisesRegex(ValueError, "private writer file"):
            self.wait(wrong_mode)
        self.assertEqual(calls, 1)

    def test_metadata_model_refuses_unexplained_link_count_and_other_owner(self):
        self.create_partial()
        self.final.hardlink_to(self.partial)
        result = self.sample()
        self.assertTrue(stat.S_ISREG(result.kind))
        for observed in (replace(result, links=3), replace(result, owner=self.writer_uid + 1)):
            with self.subTest(observed=observed):
                fields = (observed.device, observed.inode, observed.owner, f"{observed.mode:o}",
                          observed.links, observed.size, observed.modified, observed.changed, f"{observed.kind:x}")
                raw = ("|".join(map(str, fields)) + "\n").encode()
                with self.assertRaises(ValueError):
                    parse_probe(raw, writer_uid=self.writer_uid, device=self.device)

    def test_observed_pending_file_cannot_disappear_or_change_metadata(self):
        self.create_partial()
        self.final.hardlink_to(self.partial)
        pending = self.sample()
        for changed in (None, replace(pending, modified=pending.modified + "-changed"),
                        replace(pending, changed=pending.changed + "-changed")):
            with self.subTest(changed=changed):
                steps = iter([pending, changed])
                with self.assertRaisesRegex(ValueError, "identity changed"):
                    self.wait(lambda _: next(steps))

    def test_already_completed_exact_publication_is_not_delayed(self):
        self.create_partial()
        self.final.hardlink_to(self.partial)
        self.partial.unlink()
        identity = self.sample()
        self.assertEqual(self.wait(lambda _: self.sample()), identity)
        self.assertEqual(self.time, 7)

    def test_late_success_does_not_escape_original_deadline(self):
        self.create_partial()
        self.final.hardlink_to(self.partial)
        self.partial.unlink()
        calls = 0

        def late(deadline):
            nonlocal calls
            calls += 1
            self.time = deadline
            return self.sample()

        with self.assertRaisesRegex(TimeoutError, "exact Game Session"):
            self.wait(late, seconds=1)
        self.assertEqual(calls, 1)


if __name__ == "__main__":
    unittest.main()
