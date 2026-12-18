import os
import stat
import tempfile
import unittest
from pathlib import Path

from kind_node_directories import HeldNodeDirectories


class HeldNodeDirectoriesTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.fd = os.open(self.temp.name, os.O_RDONLY | os.O_DIRECTORY)
        self.addCleanup(os.close, self.fd)
        self.held = "node-1"
        owner_gid = os.getegid()
        other_groups = sorted(set(os.getgroups()) - {0, owner_gid})
        if os.geteuid() == 0:
            self.signer_gid = 27001 if owner_gid != 27001 else 27002
        else:
            if not other_groups and owner_gid == 0:
                self.skipTest("no usable non-root signer GID")
            self.signer_gid = (other_groups or [owner_gid])[0]

    def create(self):
        scope = HeldNodeDirectories(self.fd, "fixture-one", "kind-node", "node-1", lambda: self.held,
                                    signer_reader_gid=self.signer_gid)
        self.addCleanup(scope.close)
        return scope

    def test_exact_directories_hold_distinct_identities_and_refuse_reuse(self):
        scope = self.create()
        identities = {scope.owned_backing(path)[1] for path in scope.paths}
        self.assertEqual(len(identities), 3)
        with self.assertRaises(FileExistsError):
            self.create()
        with self.assertRaises(ValueError):
            scope.owned_backing("/other")
        self.held = None
        with self.assertRaises(ValueError):
            scope.owned_backing(next(iter(scope.paths)))

    def test_each_backing_retains_exact_permission_policy(self):
        scope = self.create()
        fixture = Path(self.temp.name, "fixture-one")
        self.assertEqual(stat.S_IMODE(fixture.stat().st_mode), 0o700)
        for name, gid, mode in (
            ("authored-world-source", os.getegid(), 0o700),
            ("pre-v1-jwt-secret", self.signer_gid, 0o750),
            ("pre-v1-jwks-projection", os.getegid(), 0o755),
        ):
            with self.subTest(name=name):
                backing = fixture / name
                live = backing.stat()
                self.assertEqual((live.st_uid, stat.S_IMODE(live.st_mode)), (os.geteuid(), mode))
                path = next(path for path, source in scope.paths.items() if source == name)
                self.assertEqual(scope.owned_backing(path), ("node-1", (live.st_dev, live.st_ino)))
                backing.chmod(mode ^ 0o020)
                with self.assertRaisesRegex(ValueError, "backing policy"):
                    scope.owned_backing(path)
                backing.chmod(mode)
                with self.subTest(attribute='gid'):
                    if name == 'pre-v1-jwt-secret' and gid == os.getegid():
                        self.skipTest('No distinct supplementary group for the signer GID assertion')
                    self.assertEqual(live.st_gid, gid)

    def test_nonprivate_root_and_preexisting_namespace_are_refused(self):
        os.chmod(self.temp.name, 0o755)
        with self.assertRaises(ValueError):
            self.create()
        os.chmod(self.temp.name, 0o700)
        Path(self.temp.name, "fixture-one").mkdir(mode=0o700)
        with self.assertRaises(FileExistsError):
            self.create()


if __name__ == "__main__":
    unittest.main()
