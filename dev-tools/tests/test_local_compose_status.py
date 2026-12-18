"""Exercise the CLI with fake Docker/Gradle responses; start no processes."""

import importlib.util
import io
import json
import subprocess
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

spec = importlib.util.spec_from_file_location(
    "local_compose_status", Path(__file__).resolve().parents[1] / "local-compose-status.py",
)
cli = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cli)
ID = "a" * 12


def row(name, state="running", health="healthy", code=0, directory=None, project="docker"):
    return json.dumps([
        name, state, health, code, ID, project,
        directory or str(cli.FILES[0].parent), ",".join(map(str, cli.FILES)), "False",
    ]) + "\n"


class LocalComposeStatusTests(unittest.TestCase):
    def fake_cli(self, responses, mode="up"):
        out, err = io.StringIO(), io.StringIO()
        with (
            patch.dict(cli.os.environ, {}, clear=True),
            patch.object(cli.subprocess, "run", side_effect=responses) as calls,
            redirect_stdout(out), redirect_stderr(err),
        ):
            try:
                result = cli.run(mode)
            except cli.StatusError as exc:
                result = str(exc)
        return result, out.getvalue(), err.getvalue(), calls.call_args_list

    @staticmethod
    def response(stdout="", code=0):
        return SimpleNamespace(stdout=stdout, returncode=code)

    def test_ready_project_status_does_not_attest_mtls_or_dispatch(self):
        result, out, err, calls = self.fake_cli([
            self.response("unix:///run/user/1000/docker.sock\n"),
            self.response("gateway\nredisinsight\nminio-setup\n"),
            self.response(row("gateway") + row("redisinsight", health="")),
        ])
        self.assertEqual(result, 1)
        self.assertIn("mTLS profile was not verified", err)
        self.assertEqual(out.splitlines(), [
            "gateway: healthy (health check passed)",
            "redisinsight: up (running without a health check)",
        ])
        self.assertEqual(len(calls), 3)
        self.assertIn("--no-env-resolution", calls[1].args[0])
        self.assertEqual(calls[2].args[0][:6], ["docker", "compose", "--project-name", "docker", "ps", "--all"])
        self.assertNotIn("logs", calls[2].args[0])
        self.assertEqual(calls[2].kwargs["env"]["COMPOSE_PROJECT_NAME"], "docker")
        self.assertEqual(calls[2].kwargs["timeout"], cli.READ_TIMEOUT)

    def test_fresh_project_calls_only_canonical_devup_then_prints_status(self):
        result, out, err, calls = self.fake_cli([
            self.response("unix:///var/run/docker.sock\n"), self.response("gateway\n"),
            self.response(), self.response(), self.response(row("gateway")),
        ])
        self.assertEqual((result, err), (0, ""))
        self.assertEqual(out.count("\n"), 1)
        self.assertEqual(calls[3].args[0], ["./gradlew", "devUp"])
        self.assertEqual(calls[3].kwargs["timeout"], cli.START_TIMEOUT)
        self.assertEqual(calls[3].kwargs["stdout"], cli.subprocess.DEVNULL)
        self.assertEqual(calls[3].kwargs["stderr"], cli.subprocess.DEVNULL)

    def test_context_switch_cannot_redirect_compose_or_devup(self):
        local = "unix:///run/user/1000/docker.sock"
        remote = "tcp://other.example:2376"
        responses = iter([
            self.response("gateway\n"), self.response(), self.response(),
            self.response(row("gateway")),
        ])
        children = []

        def runner(args, *, env, **_kwargs):
            if args[:3] == ["docker", "context", "inspect"]:
                self.assertEqual(env["DOCKER_CONTEXT"], "selected")
                # Simulate a changed context after inspect, before the next child.
                cli.os.environ["DOCKER_CONTEXT"] = "switched"
                cli.os.environ["DOCKER_HOST"] = remote
                return self.response(local + "\n")
            self.assertNotIn("DOCKER_CONTEXT", env)
            self.assertEqual(env["DOCKER_HOST"], local)
            children.append(args)
            return next(responses)

        with (
            patch.dict(cli.os.environ, {"DOCKER_CONTEXT": "selected", "DOCKER_HOST": remote}, clear=True),
            patch.object(cli.subprocess, "run", side_effect=runner),
            redirect_stdout(io.StringIO()),
        ):
            self.assertEqual(cli.run("up"), 0)

        self.assertEqual(len(children), 4)
        self.assertEqual(children[2], ["./gradlew", "devUp"])

    def test_present_pending_stack_polls_without_rebuild_and_is_bounded(self):
        with patch.object(cli.time, "monotonic", side_effect=[0, 1, 3]), patch.object(cli.time, "sleep") as sleep:
            result, out, err, calls = self.fake_cli([
                self.response("unix:///var/run/docker.sock\n"), self.response("gateway\n"),
                self.response(row("gateway", health="starting")), self.response(row("gateway")),
            ])
        self.assertEqual(result, 1)
        self.assertIn("mTLS profile was not verified", err)
        self.assertIn("healthy", out)
        self.assertEqual(len(calls), 4)
        sleep.assert_called_once_with(2)
        with patch.object(cli.time, "monotonic", side_effect=[0, cli.READY_TIMEOUT]):
            result, out, _, calls = self.fake_cli([
                self.response("unix:///var/run/docker.sock\n"), self.response("gateway\n"),
                self.response(row("gateway", health="starting")),
            ])
        self.assertEqual(result, 1)
        self.assertIn("startup still pending", out)
        self.assertEqual(len(calls), 3)

    def test_failed_start_has_no_ambient_retry_and_health_cannot_hide_failure(self):
        for failure in (self.response(code=1), subprocess.TimeoutExpired("fixture devUp", 1)):
            with self.subTest(failure=failure):
                result, out, err, calls = self.fake_cli([
                    self.response("unix:///var/run/docker.sock\n"), self.response("gateway\n"),
                    self.response(), failure, self.response(row("gateway")),
                ])
                self.assertEqual(result, 1)
                self.assertIn("healthy", out)
                self.assertIn("original attempt has ended", err)
                self.assertIn("same local Docker endpoint, Compose project and checkout", err)
                self.assertNotIn("./gradlew", err)
                self.assertNotIn("firemud-cli.sh", err)
                self.assertEqual([call.args[0] for call in calls].count(["./gradlew", "devUp"]), 1)

    def test_status_does_not_start_or_show_diagnostics_for_healthy_services(self):
        result, out, _, calls = self.fake_cli([
            self.response("unix:///var/run/docker.sock\n"), self.response("a\nb\nc\n"),
            self.response(row("a") + row("b", "exited", "", 8)),
        ], mode="status")
        self.assertEqual(result, 1)
        self.assertEqual(out.splitlines(), [
            "a: healthy (health check passed)",
            f"b: failed (container exited (8); see: docker logs --tail 80 {ID})",
            "c: failed (no container)",
        ])
        self.assertEqual(len(calls), 3)

    def test_remote_endpoint_or_unowned_project_never_dispatches(self):
        result, out, _, calls = self.fake_cli([self.response("ssh://remote\n")])
        self.assertIn("select a local Docker socket", result)
        self.assertFalse(out)
        self.assertEqual(len(calls), 1)
        result, out, _, calls = self.fake_cli([
            self.response("unix:///var/run/docker.sock\n"), self.response("gateway\n"),
            self.response(row("gateway", directory="/different/checkout")),
        ])
        self.assertIn("another checkout", result)
        self.assertFalse(out)
        self.assertEqual(len(calls), 3)

    def test_command_error_does_not_echo_raw_tool_output(self):
        result, out, err, calls = self.fake_cli([
            self.response("unix:///var/run/docker.sock\n"), self.response("gateway\n"),
            self.response("never print this", code=1),
        ])
        self.assertIn("local Compose query failed", result)
        self.assertEqual((out, err), ("", ""))
        self.assertEqual(len(calls), 3)


if __name__ == "__main__":
    unittest.main()
