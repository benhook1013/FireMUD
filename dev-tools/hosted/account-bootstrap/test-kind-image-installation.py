import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from kind_application_custody import FixtureCustodyUnavailable, FixtureInstallationCustody
from kind_image_installation import KindImageNode, install_verified_oci_image
from kind_local_oci_archive import LocalOciImage


class FakeCommandClock:
    def __init__(self, responses, *, command_seconds=None):
        self.now = 0
        self.responses = enumerate(responses)
        self.command_seconds = command_seconds or {}

    def monotonic(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds

    def run(self, *_args):
        index, response = next(self.responses)
        self.now += self.command_seconds.get(index, 0)
        if isinstance(response, BaseException):
            raise response
        return response


class KindImageInstallationTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.archive = Path(temporary.name, "image.tar")
        self.kind_binary = Path(temporary.name, "kind")
        self.archive.write_bytes(b"controlled archive object")
        self.node = KindImageNode("firemud-owned-run", "a" * 64, "sha256:" + "b" * 64)
        self.digest = "sha256:" + "c" * 64
        self.image = LocalOciImage(
            "example.test/firemud/world@" + self.digest,
            "sha256:" + "d" * 64,
            "sha256:" + "e" * 64,
        )
        self.custody = FixtureInstallationCustody("owned-run")
        self.claim = {
            "Id": self.node.container_id,
            "Name": "/" + self.node.node_name,
            "Image": self.node.node_image_digest,
            "State": {"Running": True},
            "Config": {
                "Labels": {
                    "io.x-k8s.kind.cluster": self.node.cluster_name,
                    "io.x-k8s.kind.role": "control-plane",
                },
            },
        }

    def cri_status(self):
        return json.dumps({"status": {"id": self.image.config_digest,
                                      "repoDigests": [self.image.image_reference]}})

    def install(self):
        return install_verified_oci_image(
            self.custody,
            self.node,
            kind_binary=self.kind_binary,
            archive=self.archive,
            source_reference="example.test/firemud/world:source",
            platform_manifest_digest=self.digest,
        )

    def test_exact_node_and_manifest_are_checked_before_and_after_native_import(self):
        inspect = json.dumps([self.claim])
        images = f"REF TYPE DIGEST\n{self.image.image_reference} image {self.digest}\n"
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image) as verify,
            patch("kind_image_installation._run", side_effect=[inspect, "", inspect, images, inspect, self.cri_status(), inspect]) as run,
        ):
            self.assertEqual(self.install(), self.image)
        snapshot = verify.call_args.args[0]
        verify.assert_called_once_with(snapshot, "example.test/firemud/world:source", self.digest)
        self.assertNotEqual(snapshot, self.archive)
        self.assertFalse(snapshot.exists())
        invocations = [call.args[0] for call in run.call_args_list]
        self.assertEqual(invocations[0], invocations[2])
        self.assertEqual(
            invocations[1],
            (str(self.kind_binary), "load", "image-archive", str(snapshot),
             "--name", self.node.cluster_name, "--nodes", self.node.node_name),
        )
        self.assertIn(self.node.container_id, invocations[3])
        self.assertEqual(
            invocations[5],
            ("docker", "--host", "unix:///var/run/docker.sock", "exec", self.node.container_id,
             "crictl", "--image-endpoint", "unix:///run/containerd/containerd.sock",
             "inspecti", "--output", "json", self.image.image_reference),
        )
        self.assertEqual(invocations[4], invocations[6])

    def test_replacement_node_is_refused_after_valid_cri_readback(self):
        replacement = json.dumps([{**self.claim, "Id": "9" * 64}])
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
            patch("kind_image_installation._run", side_effect=self.after_tag(
                self.cri_status(), replacement, needs_tag=False,
            )) as run,
            self.assertRaisesRegex(ValueError, "differs from its retained claim"),
        ):
            self.install()
        self.assertEqual(run.call_count, 7)
        self.assertIn("inspecti", run.call_args_list[-2].args[0])
        self.assertEqual(run.call_args.args[0], run.call_args_list[0].args[0])

    def test_mutator_failures_quarantine_unless_the_child_never_launched(self):
        inspect = json.dumps([self.claim])
        source = f"example.test/firemud/world:source image {self.digest}\n"
        for command, preceding in (("image-archive", [inspect]), ("tag", [inspect, "", inspect, source])):
            for failure in (
                subprocess.CalledProcessError(-15, command),
                subprocess.CalledProcessError(1, command, stderr="connection lost"),
                subprocess.TimeoutExpired(command, 1),
                UnicodeDecodeError("utf-8", bytes([255]), 0, 1, "invalid start byte"),
                FileNotFoundError(command),
            ):
                with self.subTest(command=command, failure=failure):
                    self.custody = FixtureInstallationCustody("owned-run")
                    with (
                        patch("kind_image_installation._snapshot_archive"),
                        patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
                        patch("kind_image_installation._run", side_effect=[*preceding, failure]) as run,
                        self.assertRaises(type(failure)) as raised,
                    ):
                        self.install()
                    self.assertIs(raised.exception, failure)
                    self.assertEqual(run.call_count, len(preceding) + 1)
                    self.assertIn(command, run.call_args.args[0])
                    if not isinstance(failure, FileNotFoundError):
                        with self.assertRaisesRegex(FixtureCustodyUnavailable, "no longer mutable"):
                            self.custody.mutate_installation(lambda: self.fail("quarantined installation mutated"))
                    else:
                        self.assertEqual(self.custody.mutate_installation(lambda: "still mutable"), "still mutable")

    def test_interrupted_mutator_quarantines_the_original_custody(self):
        inspect = json.dumps([self.claim])
        source = f"example.test/firemud/world:source image {self.digest}\n"
        for command, preceding in (("image-archive", [inspect]), ("tag", [inspect, "", inspect, source])):
            with self.subTest(command=command):
                self.custody = FixtureInstallationCustody("owned-run")
                interruption = KeyboardInterrupt()
                with (
                    patch("kind_image_installation._snapshot_archive"),
                    patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
                    patch("kind_image_installation._run", side_effect=[*preceding, interruption]) as run,
                    self.assertRaises(KeyboardInterrupt) as raised,
                ):
                    self.install()
                self.assertIs(raised.exception, interruption)
                self.assertEqual(run.call_count, len(preceding) + 1)
                self.assertIn(command, run.call_args.args[0])
                with self.assertRaisesRegex(FixtureCustodyUnavailable, "no longer mutable"):
                    self.custody.mutate_installation(lambda: self.fail("quarantined installation mutated"))
                with self.assertRaisesRegex(FixtureCustodyUnavailable, "already sealed"):
                    self.custody.seal("operation", b"manifest", lambda: self.fail("quarantine was sealed"))
                with self.assertRaisesRegex(FixtureCustodyUnavailable, "cannot be cleaned"):
                    self.custody.cleanup(
                        lambda: self.fail("pre-seal quarantine sought terminal authority"),
                        lambda: self.fail("pre-seal quarantine invoked cleanup"),
                    )

    def test_ctr_row_cannot_substitute_for_exact_cri_manifest_lookup(self):
        inspect = json.dumps([self.claim])
        images = f"{self.image.image_reference} image {self.digest}\n"
        for status in (None, {}, {"id": self.image.config_digest, "repoDigests": []},
                       {"id": self.digest, "repoDigests": [self.image.image_reference]},
                       {"id": self.image.config_digest, "repoDigests": [self.image.image_reference] * 2},
                       {"id": self.image.config_digest, "repoDigests": ["other.test/world@" + self.digest]}):
            with (
                self.subTest(status=status),
                patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
                patch("kind_image_installation._run",
                      side_effect=[inspect, "", inspect, images, inspect, json.dumps({"status": status})]),
                self.assertRaisesRegex(ValueError, "did not resolve"),
            ):
                self.install()

    def test_replacement_node_is_refused_before_import(self):
        self.claim["Image"] = "sha256:" + "f" * 64
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
            patch("kind_image_installation._run", return_value=json.dumps([self.claim])) as run,
            self.assertRaisesRegex(ValueError, "differs from its retained claim"),
        ):
            self.install()
        self.assertEqual(run.call_count, 1)
        self.assertEqual(self.custody.mutate_installation(lambda: "still mutable"), "still mutable")

    def test_index_alias_is_not_a_platform_alias_and_exact_source_can_supply_it(self):
        inspect = json.dumps([self.claim])
        source = "example.test/firemud/world:source"
        imported = f"{source} image {self.digest}\nimport-date@sha256:index image sha256:index\n"
        installed = f"{imported}{self.image.image_reference} image {self.digest}\n"
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
            patch("kind_image_installation._run", side_effect=[inspect, "", inspect, imported, "", inspect, installed, inspect, self.cri_status(), inspect])
            as run,
        ):
            self.assertEqual(self.install(), self.image)
        tag = run.call_args_list[4].args[0]
        self.assertEqual(tag[-4:], ("images", "tag", source, self.image.image_reference))
        self.assertEqual(run.call_args_list[6].args[0], run.call_args_list[3].args[0])

    def cri_absent(self, *, reference=None, output="", suffix="\n"):
        reference = reference or self.image.image_reference
        message = fr'time="2026-12-17T21:18:36Z" level=fatal msg="no such image \"{reference}\" present"'
        return subprocess.CalledProcessError(1, "inspecti", output=output, stderr=message + suffix)

    def after_tag(self, *cri_results, needs_tag=True):
        inspect = json.dumps([self.claim])
        source = f"example.test/firemud/world:source image {self.digest}\n"
        installed = f"{source}{self.image.image_reference} image {self.digest}\n"
        if needs_tag:
            return [inspect, "", inspect, source, "", inspect, installed, inspect, *cri_results]
        return [inspect, "", inspect, installed, inspect, *cri_results]

    def test_only_exact_native_absence_after_fallback_tag_retries_read_only(self):
        inspect = json.dumps([self.claim])
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
            patch("kind_image_installation._run", side_effect=self.after_tag(
                self.cri_absent(), inspect, self.cri_status(), inspect,
            )) as run,
            patch("kind_image_installation.time.monotonic", return_value=0),
            patch("kind_image_installation.time.sleep") as pause,
        ):
            self.assertEqual(self.install(), self.image)
        commands = [call.args[0] for call in run.call_args_list]
        self.assertEqual(sum("tag" in command for command in commands), 1)
        self.assertEqual(sum("image-archive" in command for command in commands), 1)
        self.assertEqual(commands[8], commands[10])
        self.assertEqual(commands[7], commands[9])
        self.assertEqual(commands[9], commands[11])
        pause.assert_called_once_with(0.25)

    def test_other_cri_failure_or_unexpected_absence_never_retries(self):
        cases = (
            self.cri_absent(reference="other.test/world@" + self.digest),
            self.cri_absent(output="partial output"),
            self.cri_absent(suffix="\nwarning: unexpected output\n"),
            subprocess.CalledProcessError(1, "inspecti", output="", stderr="dial failure"),
            subprocess.TimeoutExpired("inspecti", 15),
        )
        for needs_tag in (True, False):
            for error in cases:
                with (
                    self.subTest(error=error, needs_tag=needs_tag),
                    patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
                    patch("kind_image_installation._run", side_effect=self.after_tag(error, needs_tag=needs_tag)) as run,
                    patch("kind_image_installation.time.monotonic", return_value=0),
                    patch("kind_image_installation.time.sleep") as pause,
                    self.assertRaises(type(error)),
                ):
                    self.install()
                commands = [call.args[0] for call in run.call_args_list]
                self.assertEqual(sum("inspecti" in command for command in commands), 1)
                pause.assert_not_called()

    def test_exact_absence_does_not_retry_forever_or_continue_on_replaced_node(self):
        inspect = json.dumps([self.claim])
        replaced = json.dumps([{**self.claim, "Id": "9" * 64}])
        cases = (
            ((self.cri_absent(), inspect, self.cri_absent(), inspect, self.cri_absent()), 3, ValueError),
            ((self.cri_absent(), replaced), 1, ValueError),
            ((self.cri_absent(), inspect, '{"status": {"id": "wrong"}}'), 2, ValueError),
        )
        for responses, count, error in cases:
            script = self.after_tag(*responses)
            # After two backoffs totaling 0.75 seconds, the final absence reaches the deadline.
            clock = FakeCommandClock(
                script, command_seconds={len(script) - 1: 14.25} if count == 3 else {},
            )
            with (
                self.subTest(count=count, error=error),
                patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
                patch("kind_image_installation._run", side_effect=clock.run) as run,
                patch("kind_image_installation.time.monotonic", side_effect=clock.monotonic),
                patch("kind_image_installation.time.sleep", side_effect=clock.sleep),
                self.assertRaises(error),
            ):
                self.install()
            commands = [call.args[0] for call in run.call_args_list]
            self.assertEqual(sum("inspecti" in command for command in commands), count)

    def test_native_alias_retry_uses_the_remaining_visibility_budget(self):
        inspect = json.dumps([self.claim])
        script = self.after_tag(
            self.cri_absent(), inspect, self.cri_status(), inspect, needs_tag=False,
        )
        # The first inspecti takes 3s; node revalidation takes 0.25s, and retry takes 0.5s.
        clock = FakeCommandClock(script, command_seconds={5: 3, 6: 0.25, 7: 0.5})
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
            patch("kind_image_installation._run", side_effect=clock.run) as run,
            patch("kind_image_installation.time.monotonic", side_effect=clock.monotonic),
            patch("kind_image_installation.time.sleep", side_effect=clock.sleep) as pause,
        ):
            self.assertEqual(self.install(), self.image)
        calls = run.call_args_list
        self.assertEqual([call.args[2] for call in calls if "inspecti" in call.args[0]], [15, 11.5])
        self.assertEqual(calls[6].args[2], 11.75)
        self.assertEqual(calls[5].args[0], calls[7].args[0])
        self.assertFalse(any("tag" in call.args[0] for call in calls))
        self.assertEqual(sum("image-archive" in call.args[0] for call in calls), 1)
        pause.assert_called_once_with(0.25)

    def test_cri_visibility_retries_share_the_original_timeout(self):
        script = self.after_tag(self.cri_absent())
        clock = FakeCommandClock(script, command_seconds={len(script) - 1: 15})
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
            patch("kind_image_installation._run", side_effect=clock.run) as run,
            patch("kind_image_installation.time.monotonic", side_effect=clock.monotonic),
            patch("kind_image_installation.time.sleep", side_effect=clock.sleep) as pause,
            self.assertRaisesRegex(ValueError, "visibility deadline elapsed"),
        ):
            self.install()
        self.assertEqual(run.call_args.args[2], 15)
        pause.assert_not_called()

    def test_valid_cri_image_returned_after_visibility_deadline_is_rejected(self):
        script = self.after_tag(self.cri_status())
        clock = FakeCommandClock(script, command_seconds={len(script) - 1: 15.01})
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
            patch("kind_image_installation._run", side_effect=clock.run) as run,
            patch("kind_image_installation.time.monotonic", side_effect=clock.monotonic),
            patch("kind_image_installation.time.sleep", side_effect=clock.sleep) as pause,
            self.assertRaisesRegex(ValueError, "visibility deadline elapsed"),
        ):
            self.install()
        self.assertIn("inspecti", run.call_args.args[0])
        self.assertEqual(run.call_args.args[2], 15)
        pause.assert_not_called()

    def test_tag_alone_cannot_prove_digest_installation(self):
        inspect = json.dumps([self.claim])
        images = f"example.test/firemud/world:source image {self.digest}\n"
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
            patch("kind_image_installation._run", side_effect=[inspect, "", inspect, images, "", inspect, images]),
            self.assertRaisesRegex(ValueError, "did not retain the verified image"),
        ):
            self.install()

    def test_missing_source_or_conflicting_refs_fail_without_tag_overwrite(self):
        inspect = json.dumps([self.claim])
        wrong_digest = "sha256:" + "f" * 64
        source = "example.test/firemud/world:source"
        valid_source = f"{source} image {self.digest}\n"
        for images in (
            "REF TYPE DIGEST\n",
            f"{source} image {wrong_digest}\n",
            f"{valid_source}{self.image.image_reference} image {wrong_digest}\n",
            f"{valid_source}{valid_source}",
        ):
            with (
                self.subTest(images=images),
                patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
                patch("kind_image_installation._run", side_effect=[inspect, "", inspect, images, inspect, self.cri_status(), inspect]) as run,
                self.assertRaisesRegex(ValueError, "verified source tag|conflicting image reference"),
            ):
                self.install()
            self.assertEqual(run.call_count, 4)

    def test_native_import_only_receives_the_verified_private_copy(self):
        received = []

        def command(args, _environment, _timeout):
            if args[0] == str(self.kind_binary):
                received.append(Path(args[3]).read_bytes())
                return ""
            if args[-1] == "list":
                return f"{self.image.image_reference} image {self.digest}\n"
            if "inspecti" in args:
                return self.cri_status()
            return json.dumps([self.claim])

        def verify(snapshot, _reference, _digest):
            self.assertEqual(snapshot.parent.stat().st_mode & 0o777, 0o700)
            self.assertEqual(snapshot.read_bytes(), b"controlled archive object")
            self.archive.write_bytes(b"new producer output")
            return self.image

        with (
            patch("kind_image_installation.verify_local_oci_archive", side_effect=verify),
            patch("kind_image_installation._run", side_effect=command),
        ):
            self.assertEqual(self.install(), self.image)
        self.assertEqual(received, [b"controlled archive object"])


if __name__ == "__main__":
    unittest.main()
