import os
import stat
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from kind_node_directories import HeldNodeDirectories
from kind_receiver_lineage import VerifiedGameSessionPod
from kind_shared_backing import CATALOG_OUTPUT_CLAIM


class SignerReaderGidValidationTest(unittest.TestCase):
    def test_rejects_unsupported_signer_gid_before_touching_backing(self):
        def no_node_access():
            self.fail("invalid signer GID reached node authority")

        with self.assertRaisesRegex(ValueError, "non-root signer reader group"):
            HeldNodeDirectories(-1, "dev", "fixture-node", "fixture-uid", no_node_access, signer_reader_gid=1_000_000_000)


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

    @unittest.skipIf(os.geteuid() == 0, "this test needs an ordinary nonroot fixture writer")
    def test_catalog_output_is_a_separate_directory_private_to_the_pinned_writer(self):
        writer = os.geteuid()
        with self.assertRaises(ValueError):
            HeldNodeDirectories(self.fd, "fixture-one", "kind-node", "node-1",
                                lambda: self.held, signer_reader_gid=self.signer_gid, catalog_writer_uid=writer)
        scope = HeldNodeDirectories(self.fd, "dev", "kind-node", "node-1",
                                    lambda: self.held, signer_reader_gid=self.signer_gid, catalog_writer_uid=writer)
        self.addCleanup(scope.close)
        catalog_path = next(path for path in scope.paths if path.endswith(f"/{CATALOG_OUTPUT_CLAIM}"))
        identity = scope.owned_backing(catalog_path)
        directory = Path(self.temp.name, "dev", CATALOG_OUTPUT_CLAIM)
        self.assertEqual(identity[1][1], directory.stat().st_ino)
        self.assertEqual(directory.stat().st_uid, writer)
        self.assertEqual(stat.S_IMODE(directory.stat().st_mode), 0o700)
        output = scope.open_catalog_output()
        fd = output.__enter__()
        try:
            self.assertEqual(os.fstat(fd).st_ino, identity[1][1])
            os.chmod(directory, 0o750)
        except BaseException:
            output.__exit__(*sys.exc_info())
            raise
        with self.assertRaisesRegex(ValueError, "backing policy"):
            output.__exit__(None, None, None)


    @unittest.skipIf(os.geteuid() == 0, "this test needs an ordinary nonroot fixture writer")
    def test_restores_only_the_unpublished_catalog_mount_of_the_staged_writer(self):
        scope = HeldNodeDirectories(
            self.fd, "dev", "kind-node", "node-1", lambda: self.held,
            signer_reader_gid=self.signer_gid, catalog_writer_uid=os.geteuid(),
        )
        self.addCleanup(scope.close)
        directory = Path(self.temp.name, "dev", CATALOG_OUTPUT_CLAIM)
        writer = VerifiedGameSessionPod(
            "dev", "game-session-a", "uid", "10.0.0.2", "container", "rs", "rs-uid", ("/bin/check-ready",),
        )
        identity = directory.stat().st_dev, directory.stat().st_ino
        os.chmod(directory, 0o2770)
        with self.assertRaisesRegex(ValueError, "retained backing"):
            scope.restore_private_catalog_mode(
                writer, observe_mount=lambda _: (0, 0), verify_staged_writer=lambda: writer,
            )
        result = scope.restore_private_catalog_mode(
            writer, observe_mount=lambda _: identity, verify_staged_writer=lambda: writer,
        )
        self.assertEqual(result, ("node-1", identity))
        self.assertEqual(directory.stat().st_mode & 0o7777, 0o700)
        (directory / "catalogs.json").touch()
        with self.assertRaisesRegex(ValueError, "already published"):
            scope.restore_private_catalog_mode(
                writer, observe_mount=lambda _: identity, verify_staged_writer=lambda: writer,
            )


class HeldNodeDirectoriesMockTest(unittest.TestCase):
    def test_catalog_writer_range_and_distinct_ownership_are_applied_to_the_catalog_only(self):
        writer, installer = 2**31 - 1, 11000
        arguments = (9, "dev", "kind-node", "node-1", lambda: "node-1")
        with patch("kind_node_directories.os.dup") as duplicate:
            for uid in (True, 0, 2**31):
                with self.subTest(uid=uid), self.assertRaisesRegex(ValueError, "pinned nonroot"):
                    HeldNodeDirectories(*arguments, signer_reader_gid=27001, catalog_writer_uid=uid)
            duplicate.assert_not_called()

        with (
            patch("kind_node_directories.os.geteuid", return_value=installer),
            patch("kind_node_directories.os.getegid", return_value=installer),
            patch("kind_node_directories.os.dup", return_value=10),
            patch("kind_node_directories.os.open", side_effect=range(11, 16)),
            patch("kind_node_directories.os.mkdir"),
            patch("kind_node_directories.os.close"),
            patch("kind_node_directories.os.fchmod"),
            patch("kind_node_directories.os.fchown") as chown,
            patch.object(HeldNodeDirectories, "_identity"),
        ):
            scope = HeldNodeDirectories(*arguments, signer_reader_gid=27001, catalog_writer_uid=writer)
            try:
                expected = {
                    "authored-world-source": (installer, installer),
                    "pre-v1-jwt-secret": (installer, 27001),
                    "pre-v1-jwks-projection": (installer, installer),
                    CATALOG_OUTPUT_CLAIM: (writer, installer),
                }
                self.assertCountEqual(
                    chown.call_args_list,
                    [((scope.entries[name], *owner), {}) for name, owner in expected.items()],
                )
            finally:
                scope.close()


if __name__ == "__main__":
    unittest.main()
