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

    def install(self):
        return install_verified_oci_image(
            self.custody,
            self.node,
            kind_binary=Path("/owned/bin/kind"),
            archive=self.archive,
            source_reference="example.test/firemud/world:source",
            platform_manifest_digest=self.digest,
        )

    def test_exact_node_and_manifest_are_checked_before_and_after_native_import(self):
        inspect = json.dumps([self.claim])
        images = f"REF TYPE DIGEST\n{self.image.image_reference} image {self.digest}\n"
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image) as verify,
            patch("kind_image_installation._run", side_effect=[inspect, "", inspect, images]) as run,
        ):
            self.assertEqual(self.install(), self.image)
        verify.assert_called_once_with(self.archive, "example.test/firemud/world:source", self.digest)
        invocations = [call.args[0] for call in run.call_args_list]
        self.assertEqual(invocations[0], invocations[2])
        self.assertEqual(
            invocations[1],
            ("/owned/bin/kind", "load", "image-archive", str(self.archive),
             "--name", self.node.cluster_name, "--nodes", self.node.node_name),
        )
        self.assertIn(self.node.container_id, invocations[3])

    def test_replacement_node_is_refused_before_import(self):
        self.claim["Image"] = "sha256:" + "f" * 64
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
            patch("kind_image_installation._run", return_value=json.dumps([self.claim])) as run,
            self.assertRaisesRegex(ValueError, "differs from its retained claim"),
        ):
            self.install()
        self.assertEqual(run.call_count, 1)

    def test_tag_alone_cannot_prove_digest_installation(self):
        inspect = json.dumps([self.claim])
        images = f"example.test/firemud/world:source image {self.digest}\n"
        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
            patch("kind_image_installation._run", side_effect=[inspect, "", inspect, images]),
            self.assertRaisesRegex(ValueError, "did not retain the verified image"),
        ):
            self.install()

    def test_archive_replacement_during_import_prevents_positive_readback(self):
        def command(args, _environment, _timeout):
            if args[0] == "/owned/bin/kind":
                self.archive.write_bytes(b"replacement")
                return ""
            return json.dumps([self.claim])

        with (
            patch("kind_image_installation.verify_local_oci_archive", return_value=self.image),
            patch("kind_image_installation._run", side_effect=command) as run,
            self.assertRaisesRegex(ValueError, "archive changed during installation"),
        ):
            self.install()
        self.assertEqual(run.call_count, 2)


if __name__ == "__main__":
    unittest.main()
