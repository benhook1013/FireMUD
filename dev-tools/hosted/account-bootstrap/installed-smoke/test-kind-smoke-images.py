"""Inert metadata-only tests for the installed Smoke image chain."""

import unittest
from unittest.mock import patch

import kind_smoke_images as images

_INDEX = "application/vnd.oci.image.index.v1+json"
_MANIFEST = "application/vnd.oci.image.manifest.v1+json"
_PLATFORM = {"os": "linux", "architecture": "amd64"}
_ROOT = "sha256:" + "1" * 64
_NESTED = "sha256:" + "2" * 64
_LEAF = "sha256:" + "3" * 64
_CONFIG = "sha256:" + "4" * 64


class ImageChainPlatformTest(unittest.TestCase):
    def test_direct_and_explicit_or_nested_selected_manifests(self):
        direct = {_LEAF: {"config": {"digest": _CONFIG}}}
        leaf = {"digest": _LEAF, "mediaType": _MANIFEST, "platform": _PLATFORM}
        indexed = {_ROOT: {"manifests": [leaf]}, **direct}
        nested = {
            _ROOT: {"manifests": [{"digest": _NESTED, "mediaType": _INDEX}]},
            _NESTED: {"manifests": [leaf]},
            **direct,
        }
        for root, records, chain in (
            (_LEAF, direct, (_LEAF,)),
            (_ROOT, indexed, (_ROOT, _LEAF)),
            (_ROOT, nested, (_ROOT, _NESTED, _LEAF)),
        ):
            with self.subTest(chain=chain):
                self._assert_image_chain(root, records, chain)

    def _assert_image_chain(self, root, records, chain):
        with patch.object(images, "_content", side_effect=lambda _, key: records[key]):
            self.assertEqual(images.image_chain((), root), (chain, _LEAF, _CONFIG))

    def test_platformless_manifest_leaf_refuses_before_reading_identity(self):
        index = {"manifests": [{"digest": _LEAF, "mediaType": _MANIFEST}]}
        with patch.object(images, "_content", return_value=index) as content:
            with self.assertRaisesRegex(ValueError, "no unique Linux/amd64 route"):
                images.image_chain((), _ROOT)
            content.assert_called_once_with((), _ROOT)


if __name__ == "__main__":
    unittest.main()
