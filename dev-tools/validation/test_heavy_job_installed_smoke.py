#!/usr/bin/env python3
"""The installed proof's queue boundary, with no Kind or Docker launch."""
import ast
import importlib.util
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[1] / "hosted/account-bootstrap/installed-smoke/run_installed_smoke.py"
SPEC = importlib.util.spec_from_file_location("installed_smoke_queue_fixture", SCRIPT)
assert SPEC is not None and SPEC.loader is not None
smoke = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(smoke)
SHA = "a" * 40
ARGS = [
    "--repo", "/synthetic/repo", "--run-directory", "/synthetic/run with spaces",
    "--kind-binary", "/synthetic/kind", "--node-image", "node:tag",
    "--image-tag", "local-tag", "--checkout-sha", SHA,
]


class InstalledSmokeQueue(unittest.TestCase):
    def test_validated_checkout_precedes_admission_and_preserves_argv(self):
        events = []
        env = {"HEAVY_JOB_RUNNER": "fake-heavy\n\t--require-limit", "UNRELATED": "keep"}

        def checkout(*args, **kwargs):
            events.append("checkout")
            return SHA

        def exec_queue(*args):
            events.append("queue")
            raise SystemExit(75)

        with (
            patch.dict(os.environ, env, clear=True),
            patch.object(sys, "argv", [str(SCRIPT), *ARGS]),
            patch.object(smoke.Path, "resolve", autospec=True, side_effect=lambda p, **_: p),
            patch.object(smoke.os, "umask"),
            patch.object(smoke.subprocess, "check_output", side_effect=checkout),
            patch.object(smoke.shutil, "which", return_value="/synthetic/fake-heavy"),
            patch.object(smoke.os, "execve", side_effect=exec_queue) as execute,
            patch.object(smoke, "qualify_installed_smoke") as qualify,
        ):
            with self.assertRaises(SystemExit) as refusal:
                smoke.main()
            self.assertEqual(refusal.exception.code, 75)
            self.assertEqual(dict(os.environ), env)
        self.assertEqual(events, ["checkout", "queue"])
        execute.assert_called_once_with(
            "/synthetic/fake-heavy",
            ["/synthetic/fake-heavy", "--require-limit", sys.executable, str(SCRIPT), *ARGS],
            {"UNRELATED": "keep"},
        )
        qualify.assert_not_called()

    def test_bypass_modes_preserve_existing_proof_call(self):
        runner = "fake-heavy --require-limit"
        for env, executable in (
            ({}, None), ({"HEAVY_JOB_RUNNER": ""}, None), ({"HEAVY_JOB_RUNNER": " \t "}, None),
            ({"HEAVY_JOB_RUNNER": runner}, None), ({"HEAVY_JOB_RUNNER": runner, "CI": "TRUE"}, "/fake"),
            ({"HEAVY_JOB_RUNNER": runner, "CI": "1"}, "/fake"),
        ):
            with (
                self.subTest(env=env),
                patch.dict(os.environ, env, clear=True),
                patch.object(sys, "argv", [str(SCRIPT), *ARGS]),
                patch.object(sys, "path", list(sys.path)),
                patch.object(smoke.Path, "resolve", autospec=True, side_effect=lambda p, **_: p),
                patch.object(smoke.os, "umask"),
                patch.object(smoke.subprocess, "check_output", return_value=SHA),
                patch.object(smoke.shutil, "which", return_value=executable),
                patch.object(smoke.os, "execve") as execute,
                patch.object(smoke, "qualify_installed_smoke") as qualify,
            ):
                smoke.main()
                execute.assert_not_called()
                qualify.assert_called_once_with(
                    Path("/synthetic/repo"), Path("/synthetic/run with spaces"), Path("/synthetic/kind"),
                    "node:tag", "local-tag", SHA,
                )
                self.assertEqual(dict(os.environ), env)

    def test_inherited_session_is_verified_before_proof_even_without_queue_prefix(self):
        for env in (
            {"FIREMUD_LOCAL_RESOURCE_SESSION_FD": "9"},
            {"HEAVY_JOB_RUNNER": "fake-heavy --require-limit", "FIREMUD_LOCAL_RESOURCE_SESSION_FD": "9"},
            {"CI": "true", "FIREMUD_LOCAL_RESOURCE_SESSION_FD": "9"},
        ):
            with (
                self.subTest(env=env),
                patch.dict(os.environ, env, clear=True),
                patch.object(sys, "argv", [str(SCRIPT), *ARGS]),
                patch.object(sys, "path", list(sys.path)),
                patch.object(smoke.Path, "resolve", autospec=True, side_effect=lambda p, **_: p),
                patch.object(smoke.os, "umask"),
                patch.object(smoke.subprocess, "check_output", return_value=SHA),
                patch.object(smoke.subprocess, "run") as verifier,
                patch.object(smoke.os, "execve") as execute,
                patch.object(smoke, "qualify_installed_smoke") as qualify,
            ):
                events = []
                verifier.side_effect = lambda *args, events=events, **kwargs: events.append("verify")
                qualify.side_effect = lambda *args, events=events: events.append("qualify")
                smoke.main()
                verifier.assert_called_once_with(
                    [sys.executable, "/synthetic/repo/dev-tools/validation/gradle-run-supervisor.py",
                     "--verify-resource-session"],
                    check=True, pass_fds=(9,),
                )
                self.assertEqual(events, ["verify", "qualify"])
                execute.assert_not_called()

    def test_transport_enables_play_and_only_its_receipt_qualifies_images(self):
        for transport, receipt, qualified in (
            ("telnet", "telnet", True), ("websocket", "websocket", True),
            ("telnet", "websocket", False), (None, "telnet", False),
        ):
            with self.subTest(transport=transport, receipt=receipt), tempfile.TemporaryDirectory() as root:
                run, output = Path(root) / "run", Path(root) / "output"
                run.mkdir()
                seen = {}

                def qualify(*_args, seen=seen, run=run, receipt=receipt):
                    seen.update(os.environ)
                    (run / f"positive-{receipt}-player-receipt.json").write_text("{}")

                args = [str(SCRIPT), "--repo", root, "--run-directory", str(run), *ARGS[4:]]
                with (
                    patch.dict(os.environ, {"GITHUB_OUTPUT": str(output)}, clear=True),
                    patch.object(sys, "argv", args + (["--transport", transport] if transport else [])),
                    patch.object(sys, "path", list(sys.path)),
                    patch.object(smoke.os, "umask"),
                    patch.object(smoke.subprocess, "check_output", return_value=SHA),
                    patch.object(smoke, "qualify_installed_smoke", side_effect=qualify),
                ):
                    if transport and not qualified:
                        with self.assertRaises(FileNotFoundError):
                            smoke.main()
                    else:
                        smoke.main()
                self.assertEqual(seen.get("FIREMUD_SMOKE_INSTALLED_POSITIVE_TRANSPORT"), transport)
                self.assertEqual("FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK" in seen, transport is not None)
                self.assertEqual(
                    output.read_text() if output.exists() else "",
                    "preview_artifact_qualified=true\n" if qualified else "",
                )

    def test_invalid_inherited_session_fails_before_work(self):
        for fd_text, error, calls in (
            ("", None, 0), ("-1", None, 0), ("two", None, 0), ("2", None, 0),
            ("9", OSError("bad descriptor"), 1),
            ("9", OverflowError("descriptor outside C int"), 1),
            ("9", subprocess.CalledProcessError(1, "verify-resource-session"), 1),
        ):
            with (
                self.subTest(fd_text=fd_text, error=error),
                patch.dict(os.environ, {"HEAVY_JOB_RUNNER": "fake-heavy", "FIREMUD_LOCAL_RESOURCE_SESSION_FD": fd_text},
                           clear=True),
                patch.object(sys, "argv", [str(SCRIPT), *ARGS]),
                patch.object(smoke.Path, "resolve", autospec=True, side_effect=lambda p, **_: p),
                patch.object(smoke.os, "umask"),
                patch.object(smoke.subprocess, "check_output", return_value=SHA),
                patch.object(smoke.subprocess, "run", side_effect=error) as verifier,
                patch.object(smoke.os, "execve") as execute,
                patch.object(smoke, "qualify_installed_smoke") as qualify,
            ):
                with self.assertRaisesRegex(ValueError, "valid inherited FireMUD resource session"):
                    smoke.main()
                self.assertEqual(verifier.call_count, calls)
                execute.assert_not_called()
                qualify.assert_not_called()

    def test_cleanup_modes_and_invalid_checkout_never_enter_queue(self):
        # These modes lock the run directory first, so it has to exist.
        with (
            tempfile.TemporaryDirectory() as run,
            patch.dict(os.environ, {"HEAVY_JOB_RUNNER": "fake-heavy --require-limit"}, clear=True),
            patch.object(smoke.Path, "resolve", autospec=True, side_effect=lambda p, **_: p),
            patch.object(smoke.os, "umask"),
            patch.object(smoke, "maybe_queue_heavy_job") as queue,
            patch.object(smoke.subprocess, "check_output", return_value="b" * 40) as checkout,
            patch.object(smoke, "complete_cleanup") as resume,
            patch.object(smoke, "verify_cleanup") as verify,
            patch.object(smoke, "qualify_installed_smoke") as qualify,
        ):
            for command in ("--resume-cleanup", "--verify-cleanup"):
                with patch.object(sys, "argv", [str(SCRIPT), command, run]):
                    smoke.main()
            checkout.assert_not_called()
            resume.assert_called_once_with(Path(run))
            verify.assert_called_once_with(Path(run))
            with (patch.object(sys, "argv", [str(SCRIPT), *ARGS]),
                  self.assertRaisesRegex(ValueError, "exact CI checkout")):
                smoke.main()
            queue.assert_not_called()
            qualify.assert_not_called()

    @unittest.skipUnless(hasattr(os, "memfd_create"), "requires Linux memfd")
    def test_real_process_replacement_propagates_queue_refusal(self):
        # An inert executable in RAM reports its argv and exits 75. No proof,
        # subprocess provider, working tree or container is started.
        fd = os.memfd_create("fake-heavy")
        self.addCleanup(os.close, fd)
        os.write(fd, b'#!/bin/bash\n[[ -z "${HEAVY_JOB_RUNNER+x}" ]] || exit 99\nprintf "%s\\0" "$@"\nexit 75\n')
        os.fchmod(fd, 0o700)
        env = {**os.environ, "HEAVY_JOB_RUNNER": f"/proc/self/fd/{fd}\n\t--require-limit", "CI": ""}
        env.pop("FIREMUD_LOCAL_RESOURCE_SESSION_FD", None)
        tree = ast.parse(SCRIPT.read_text(encoding="utf-8"))
        helper = next(
            node for node in tree.body if isinstance(node, ast.FunctionDef) and node.name == "maybe_queue_heavy_job"
        )
        code = "import os, re, shutil, subprocess, sys; from pathlib import Path\n"
        code += f"__file__ = {str(SCRIPT)!r}\n" + ast.unparse(helper) + "\nmaybe_queue_heavy_job(Path('/synthetic/repo'))\n"
        result = subprocess.run([sys.executable, "-c", code, *ARGS], check=False, env=env, pass_fds=(fd,),
                                capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 75, result.stderr)
        self.assertEqual(result.stdout.split(bytes([0]))[:-1],
                         [arg.encode() for arg in ["--require-limit", sys.executable, str(SCRIPT), *ARGS]])


if __name__ == "__main__":
    unittest.main()
