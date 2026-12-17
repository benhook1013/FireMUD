import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from kind_application_custody import FixtureInstallationCustody
from kind_image_installation import KindImageNode, install_verified_oci_image
from kind_local_oci_archive import LocalOciImage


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
        self.assertEqual(invocations[5][-4:],
                         ("inspecti", "--output", "json", self.image.image_reference))
        self.assertEqual(invocations[4], invocations[6])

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
