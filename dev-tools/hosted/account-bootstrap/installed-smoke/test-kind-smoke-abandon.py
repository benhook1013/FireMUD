"""In-memory tests for explicitly abandoning one failed local play run."""

import io
import json
import os
import signal
import tarfile
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import kind_smoke_abandon as abandon
import run_installed_smoke as runner

RUN = "firemud-play-abcdef01"
DUMP = b"SELECT 1;\n-- PostgreSQL database cluster dump complete\n"


def tar_bytes():
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode="w") as archive:
        entry = tarfile.TarInfo("inert/0.log")
        entry.size = 4
        archive.addfile(entry, io.BytesIO(b"log\n"))
    return output.getvalue()


class AbandonRunTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.owner = {"cluster": RUN, "node": RUN + "-control-plane", "containerId": "b" * 64}
        runner.publish_cleanup_record(self.root / "scope.json", {
            **self.owner, "directory": str(self.root), "nodeUid": "00000000-0000-0000-0000-000000000001",
            "namespaceUid": "00000000-0000-0000-0000-000000000002",
        })
        runner.publish_cleanup_record(self.root / "first-open-terminal-receipt.json", {"outcome": "committed"})
        runner.publish_cleanup_record(self.root / "entity-actor-state-intent.json", {"intent": "inert"})
        self.volume = {"Name": "volume"}
        self.running = True
        self.postgres = [{"id": "pg", "labels": {
            "io.kubernetes.pod.namespace": "dev", "io.kubernetes.pod.name": "postgres",
            "io.kubernetes.container.name": "postgres"}}]
        self.dump = DUMP
        self.failing = None
        self.missing = None
        self.commands = []
        self.enterContext(patch.dict(os.environ))
        for name in ("CI", "GITHUB_ACTIONS"):
            os.environ.pop(name, None)
        self.enterContext(patch.object(
            abandon, "_cleanup_node", side_effect=lambda _scope: {"State": {"Running": self.running}}))
        self.capture = self.enterContext(patch.object(abandon, "capture_cleanup_volume", return_value=self.volume))
        self.delete = self.enterContext(patch.object(abandon, "delete_completed_smoke_scope"))
        self.verify = self.enterContext(patch.object(abandon, "verify_smoke_scope_disposed"))
        self.enterContext(patch.object(
            abandon.subprocess, "check_output",
            side_effect=lambda *_args, **_kwargs: json.dumps({"containers": self.postgres})))
        self.enterContext(patch.object(abandon.subprocess, "run", side_effect=self.docker))

    def docker(self, command, *, stdout=None, **_options):
        self.assertEqual(command[:3], abandon.DOCKER_ARGV_PREFIX)
        self.commands.append(command[3:])
        if self.failing and self.failing in " ".join(command[3:]):
            return SimpleNamespace(returncode=1, stderr=b"private detail")
        if self.missing and self.missing in " ".join(command[3:]):
            return SimpleNamespace(returncode=1, stderr=b"Could not find the file")
        if command[3] in ("cp", "exec"):
            stdout.write(self.dump if command[3] == "exec" else tar_bytes())
        return SimpleNamespace(returncode=0, stderr=b"")

    def abandon(self, run_id=RUN):
        with redirect_stdout(io.StringIO()) as output:
            abandon.abandon_run(self.root, run_id)
        return output.getvalue()

    def assert_nothing_deleted(self):
        self.delete.assert_not_called()
        self.assertFalse((self.root / abandon.ABANDONED_INTENT).exists())
        self.assertFalse((self.root / abandon.ABANDONED_RECEIPT).exists())
        self.assertEqual(list(self.root.glob("abandoned-evidence-*")), [])

    def test_saves_evidence_before_deleting_and_keeps_the_outcome_unknown(self):
        def delete(owner, volume):
            self.assertEqual((owner, volume), (self.owner, self.volume))
            intent = runner.read_cleanup_record(self.root / abandon.ABANDONED_INTENT)
            evidence = self.root / intent["evidence"]["directory"]
            self.assertEqual({path.name for path in evidence.iterdir()}, {
                "postgres.sql", "postgres-data.tar", "pod-logs.tar", "redis-coord-data.tar",
                "redis-coord-replica-data.tar"})
            self.assertEqual({path.stat().st_mode & 0o777 for path in evidence.iterdir()}, {0o600})

        self.delete.side_effect = delete
        self.assertIn("unknown outcome", self.abandon())
        self.delete.assert_called_once()
        self.verify.assert_called_once_with(self.owner, self.volume)
        receipt = runner.read_cleanup_record(self.root / abandon.ABANDONED_RECEIPT)
        self.assertEqual((receipt["intent"]["disposition"], receipt["intent"]["outcome"]), ("ABANDONED", "UNKNOWN"))
        self.assertEqual(set(receipt["intent"]["ownerRecords"]),
                         {"first-open-terminal-receipt.json", "entity-actor-state-intent.json"})
        for name in ("first-open-termination-receipt.json", "smoke-cleanup-receipt.json",
                     runner.STOPPED_CLEANUP_RECEIPT):
            self.assertFalse((self.root / name).exists())
        actions = [command[0] for command in self.commands]
        self.assertLess(actions.index("exec"), actions.index("pause"))
        self.assertLess(actions.index("pause"), self.commands.index(
            ("cp", "b" * 64 + ":/var/lib/firemud-fixture/dev/postgres", "-")))
        self.assertEqual(actions[-1], "unpause")
        with redirect_stderr(io.StringIO()) as output:
            runner.verify_cleanup(self.root)
        self.assertIn("abandoned with an unknown outcome", output.getvalue())
        with self.assertRaisesRegex(ValueError, "was abandoned"):
            runner.resume_cleanup(self.root)

    def test_wrong_run_id_is_refused_before_any_read(self):
        for run_id in ("firemud-play-abcdef02", "abcdef01", "firemud-play-*", ""):
            with self.subTest(run_id=run_id), self.assertRaisesRegex(ValueError, "run ID"):
                self.abandon(run_id)
        self.assertEqual(self.commands, [])
        self.capture.assert_not_called()
        self.assert_nothing_deleted()

    def test_any_failed_save_keeps_the_cluster(self):
        for failing in ("pg_dumpall", "/var/log/pods", "redis-coord-data"):
            with self.subTest(failing=failing):
                self.failing = failing
                self.commands.clear()
                with self.assertRaisesRegex(RuntimeError, "nothing was deleted") as caught:
                    self.abandon()
                self.assertNotIn("private detail", str(caught.exception))
                self.assert_nothing_deleted()
                if failing != "pg_dumpall":
                    self.assertEqual(self.commands[-1][0], "unpause")
        self.failing = None
        self.dump = b"SELECT 1;\n"
        with self.assertRaisesRegex(RuntimeError, "incomplete"):
            self.abandon()
        self.assert_nothing_deleted()

    def test_a_missing_store_is_only_accepted_before_owner_work(self):
        for missing in ("dev/postgres", "redis-coord-data", "redis-coord-replica-data"):
            with self.subTest(missing=missing):
                self.missing, self.postgres = missing, []
                with self.assertRaisesRegex(RuntimeError, "nothing was deleted"):
                    self.abandon()
                self.assert_nothing_deleted()
        for name in ("first-open-terminal-receipt.json", "entity-actor-state-intent.json"):
            (self.root / name).unlink()
        self.abandon()
        saved = runner.read_cleanup_record(self.root / abandon.ABANDONED_INTENT)["evidence"]["files"]
        self.assertEqual(set(saved), {"pod-logs.tar", "redis-coord-data.tar", "postgres-data.tar"})

    def test_unclear_pause_result_still_unpauses_the_kept_cluster(self):
        def docker(command, **options):
            result = self.docker(command, **options)
            if command[3] == "pause":
                raise abandon.subprocess.TimeoutExpired(command, 60)
            if command[3] == "unpause":
                self.assertFalse(options["check"])
            return result

        with patch.object(abandon.subprocess, "run", side_effect=docker), \
                self.assertRaises(abandon.subprocess.TimeoutExpired) as caught:
            self.abandon()
        self.assertEqual(caught.exception.cmd[3], "pause")
        self.assertEqual([command[0] for command in self.commands], ["exec", "pause", "unpause"])
        self.assert_nothing_deleted()

    def test_stop_request_while_paused_unpauses_the_kept_cluster(self):
        self.addCleanup(signal.signal, signal.SIGTERM, signal.getsignal(signal.SIGTERM))

        def docker(command, **options):
            result = self.docker(command, **options)
            if command[3] == "pause":
                os.kill(os.getpid(), signal.SIGTERM)
            return result

        with patch.object(abandon.subprocess, "run", side_effect=docker), \
                patch.object(runner.sys, "argv", ["run_installed_smoke.py", "--abandon-run", str(self.root), RUN]), \
                self.assertRaises(SystemExit) as caught:
            runner.main()
        self.assertEqual(caught.exception.code, 143)
        self.assertEqual(self.commands[-1][0], "unpause")
        self.assert_nothing_deleted()

    def test_stopped_node_or_exited_postgres_saves_the_data_files(self):
        for running in (False, True):
            with self.subTest(running=running):
                self.running = running
                self.postgres = []
                self.commands.clear()
                self.abandon()
                self.assertIn(("cp", "b" * 64 + ":/var/lib/firemud-fixture/dev/postgres", "-"), self.commands)
                self.assertEqual(any(command[0] == "pause" for command in self.commands), running)
                for name in (abandon.ABANDONED_INTENT, abandon.ABANDONED_RECEIPT):
                    (self.root / name).unlink()

    def test_interrupted_deletion_resumes_from_the_saved_evidence(self):
        self.delete.side_effect = RuntimeError("interrupted")
        with self.assertRaises(RuntimeError):
            self.abandon()
        self.delete.side_effect = None
        self.delete.reset_mock()
        self.commands.clear()
        intent = runner.read_cleanup_record(self.root / abandon.ABANDONED_INTENT)
        dump = self.root / intent["evidence"]["directory"] / "postgres.sql"
        dump.write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "evidence changed"):
            self.abandon()
        self.delete.assert_not_called()
        dump.write_bytes(DUMP)
        self.abandon()
        self.assertEqual(self.commands, [])
        self.capture.assert_called_once()
        self.delete.assert_called_once_with(self.owner, self.volume)

    def test_ci_live_runs_and_ordinary_disposals_are_refused(self):
        with patch.dict(os.environ, {"GITHUB_ACTIONS": "true"}), self.assertRaisesRegex(ValueError, "local test runs"):
            self.abandon()
        with (
            runner.run_directory_lock(self.root),
            patch.object(runner.sys, "argv", ["run", "--abandon-run", str(self.root), RUN]),
            self.assertRaisesRegex(ValueError, "still in use"),
        ):
            runner.main()
        for name in (runner.PRE_OPEN_CLEANUP_INTENT, "smoke-cleanup-intent.json"):
            runner.publish_cleanup_record(self.root / name, {})
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "ordinary disposal"):
                self.abandon()
            (self.root / name).unlink()
        self.assert_nothing_deleted()

    def test_ordinary_disposal_names_this_command(self):
        with self.assertRaisesRegex(runner.StartedOwnerWorkPending, "--abandon-run RUN_DIR RUN_ID"):
            runner.resume_cleanup(self.root)


if __name__ == "__main__":
    unittest.main()
