#!/usr/bin/env python3
"""Offline direct-entrypoint contract. Every first heavy operation is a stub."""
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

DEV_TOOLS = Path(__file__).resolve().parents[1]
CASES = (
    ("build-local-smoke-images.sh", ("a" * 40,)),
    ("hosted/account-bootstrap/first-walk/build-tool-images.sh", ("a" * 40,)),
    ("minio/build-and-smoke-images.sh", ("server image", "client image")),
    ("backups/smoke-backup-verifier-image.sh", ("backup image", "1.2.3")),
    ("hosted/controller/smoke-paused-controller-image.sh", ("controller image",)),
)


class HeavyJobDirectEntrypoints(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.dev_tools = self.root / "dev-tools"
        for relative, _ in (*CASES, ("validation/heavy-job-runner.sh", ()), ("validation/source-images.sh", ())):
            path = self.dev_tools / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(DEV_TOOLS / relative, path)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.queue_log = self.root / "queue.log"
        self.work_log = self.root / "work.log"
        self.runner = self.bin / "fake-heavy"
        self.write_command(self.runner, """#!/usr/bin/env bash
set -euo pipefail
[[ -z "${HEAVY_JOB_RUNNER+x}" && "$1" == --require-limit ]]
shift
printf '%s\\0' "$@" >> "$QUEUE_LOG"
if [[ "${ADMIT:-}" == true ]]; then
  exec "$@"
fi
exit 75
""")
        stub = """#!/usr/bin/env bash
printf '%s:%s\\n' "${0##*/}" "${HEAVY_JOB_RUNNER+x}" >> "$WORK_LOG"
exit 42
"""
        for path in (self.bin / "docker", self.bin / "git", self.bin / "jq",
                     self.dev_tools / "build-compose-service-jars.sh",
                     self.dev_tools / "validation/run-gradle-with-dependency-recovery.sh"):
            self.write_command(path, stub)
        self.env = os.environ.copy()
        for name in ("HEAVY_JOB_RUNNER", "CI", "FIREMUD_LOCAL_RESOURCE_SESSION_FD",
                     "GITHUB_WORKSPACE", "FIREMUD_CONTROLLER_SMOKE_TIMEOUT_SECONDS", "ADMIT"):
            self.env.pop(name, None)
        self.env.update(PATH=str(self.bin) + os.pathsep + self.env.get("PATH", ""),
                        QUEUE_LOG=str(self.queue_log), WORK_LOG=str(self.work_log))

    def write_command(self, path, body):
        path.write_text(body, encoding="utf-8")
        path.chmod(0o700)

    def exercise(self, relative, args, additions):
        for log in (self.queue_log, self.work_log):
            log.write_bytes(b"")
        command = ["bash", str(self.dev_tools / relative), *args]
        result = subprocess.run(command, check=False, env={**self.env, **additions}, cwd=self.root,
                                capture_output=True, text=True, timeout=10)
        return result, command, self.queue_log.read_bytes(), self.work_log.read_text()

    def test_image_tags_require_clean_sources_through_the_last_build(self):
        (self.bin / "git").unlink()  # Use a real, disposable checkout, still with fake Gradle and Docker.
        (self.root / ".gitignore").write_text("*.log\n")
        for path in (self.dev_tools / "build-compose-service-jars.sh",
                     self.dev_tools / "validation/run-gradle-with-dependency-recovery.sh"):
            self.write_command(path, 'echo gradle >> "$WORK_LOG"\n')
        self.write_command(self.bin / "docker", """#!/usr/bin/env bash
set -eu
echo "$*" >> "$WORK_LOG"
if [[ $1 == build && $* == *account-jwt-materializer/Dockerfile* && -n ${CHANGE:-} ]]; then
  touch "$CHANGE"
fi
""")
        git = ["git", "-C", str(self.root)]
        subprocess.run([*git, "init", "-q"], check=True)
        subprocess.run([*git, "config", "status.showUntrackedFiles", "no"], check=True)
        subprocess.run([*git, "add", "."], check=True)
        subprocess.run([*git, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                        "commit", "--no-gpg-sign", "-qm", "fixture"], check=True)
        head = subprocess.check_output([*git, "rev-parse", "HEAD"], text=True).strip()
        extra = self.root / "services/account-service/src/main/java/Extra.java"
        extra.parent.mkdir(parents=True)
        env = {"FIREMUD_BUILD_INSTALL_TOOL_IMAGES": "true"}
        for relative, expected in (("build-local-smoke-images.sh", 13),
                                   ("hosted/account-bootstrap/first-walk/build-tool-images.sh", 2)):
            with self.subTest(relative=relative):
                result, _, _, work = self.exercise(relative, ("b" * 40,), env)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(work, "")
                extra.write_text("class Extra {}")
                result, _, _, work = self.exercise(relative, (head,), env)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(work, "")
                extra.unlink()

                result, _, _, work = self.exercise(relative, (head,), {**env, "CHANGE": str(extra)})
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn("image tag", work)
                staged = [line.split()[2] for line in work.splitlines() if line.startswith("build --tag ")]
                self.assertEqual(len(staged), expected)
                self.assertEqual(work.splitlines()[-1].split(), ["image", "rm", *staged])
                extra.unlink()

                result, _, _, work = self.exercise(relative, (head,), env)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(work.count(f"--label net.firedevops.firemud.play.source={head}"), expected)
                self.assertEqual(work.count("image tag "), expected)
                self.assertIn(f"firemud-account-jwt-materializer:{head}", work)

    def test_direct_entrypoints_queue_once_before_heavy_work(self):
        prefix = str(self.runner) + " --require-limit"
        for relative, args in CASES:
            with self.subTest(relative=relative):
                result, command, queued, work = self.exercise(relative, args, {"HEAVY_JOB_RUNNER": prefix})
                self.assertEqual(result.returncode, 75, result.stderr)
                self.assertEqual(queued.split(bytes([0]))[:-1], [arg.encode() for arg in command])
                self.assertEqual(work, "")
                # Admission reexecutes the real script against only fake heavy commands.
                result, command, queued, work = self.exercise(
                    relative, args, {"HEAVY_JOB_RUNNER": prefix, "ADMIT": "true"}
                )
                self.assertEqual(result.returncode, 42, result.stderr)
                self.assertEqual(queued.split(bytes([0]))[:-1], [arg.encode() for arg in command])
                self.assertTrue(work)
                self.assertTrue(all(line.endswith(":") for line in work.splitlines()))

    def test_direct_entrypoints_keep_no_queue_modes_and_validate_args_first(self):
        prefix = str(self.runner) + " --require-limit"
        for relative, args in CASES:
            for additions in ({}, {"HEAVY_JOB_RUNNER": "/synthetic/missing-queue"},
                              {"HEAVY_JOB_RUNNER": prefix, "CI": "true"},
                              {"HEAVY_JOB_RUNNER": prefix, "FIREMUD_LOCAL_RESOURCE_SESSION_FD": "9"}):
                with self.subTest(relative=relative, additions=additions):
                    result, _, queued, work = self.exercise(relative, args, additions)
                    self.assertEqual(result.returncode, 42, result.stderr)
                    self.assertEqual(queued, b"")
                    self.assertTrue(work)
                    marker = ":x" if "HEAVY_JOB_RUNNER" in additions else ":"
                    self.assertTrue(all(line.endswith(marker) for line in work.splitlines()))
            result, _, queued, work = self.exercise(relative, (), {"HEAVY_JOB_RUNNER": prefix})
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual((queued, work), (b"", ""))


if __name__ == "__main__":
    unittest.main()
