"""Inert metadata-only tests for the installed Smoke image chain."""

import unittest
from types import SimpleNamespace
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


class ImportAliasInventoryTest(unittest.TestCase):
    def test_named_only_import_still_verifies_the_selected_source(self):
        self._verify_import("named-only")

    def test_exact_selected_tag_may_also_carry_the_import_label(self):
        self._verify_import("labeled-source")

    def test_labeled_selected_tag_must_match_the_selected_digest(self):
        self._verify_import("labeled-source-mismatch")

    def test_same_target_reimport_ignores_unlabeled_foreign_alias(self):
        self._verify_import("reimport")

    def test_owned_alias_without_a_selected_platform_refuses(self):
        self._verify_import("owned-refusal")

    def test_explicit_import_envelope_does_not_replace_the_runtime_identity(self):
        self._verify_import("explicit-envelope")

    def test_exact_import_envelope_must_be_fresh_and_present(self):
        for case in ("existing-envelope", "missing-envelope"):
            with self.subTest(case=case):
                self._verify_import(case)

    def test_import_envelope_must_match_the_invocation_and_inventory(self):
        for case in ("wrong-envelope-label", "wrong-envelope-digest", "wrong-envelope-alias", "wrong-envelope-member"):
            with self.subTest(case=case):
                self._verify_import(case)

    def _verify_import(self, case):
        tag = "fixture:v1"
        pinned = f"docker.io/library/firemud-run-owned-smoke@{_LEAF}"
        alias = f"import-2026-12-21@{_ROOT}"
        foreign = f"import-2026-12-21@{_NESTED}"
        refs = {tag: (_LEAF, "-"), foreign: (_NESTED, "firemud_import=older")}
        envelope_digest = "sha256:" + "5" * 64
        envelope_alias = f"import-2026-12-21@{envelope_digest}"
        envelopes = []
        markers = []
        parsed = []
        leaf = {"digest": _LEAF, "mediaType": _MANIFEST, "platform": _PLATFORM}
        root = {"mediaType": _INDEX, "manifests": [leaf]}
        if case == "owned-refusal":
            root = {"mediaType": _INDEX, "manifests": [{"digest": _LEAF, "mediaType": _MANIFEST}]}
        records = {_LEAF: {"config": {"digest": _CONFIG}}, _ROOT: root}

        records[envelope_digest] = {"schemaVersion": 2, "mediaType": _INDEX,
                                    "manifests": [{"digest": _ROOT if case == "wrong-envelope-member" else _LEAF,
                                                   "mediaType": _MANIFEST}]}

        def import_archive(_archive, command, **_kwargs):
            marker = command[command.index("--label") + 1]
            self.assertRegex(marker, r"^firemud_import=[0-9a-f]{32}$")
            markers.append(marker)
            envelope = command[command.index("--index-name") + 1]
            self.assertEqual(envelope, "docker.io/library/firemud-smoke-import-envelope:" + marker.split("=")[1])
            envelopes.append(envelope)
            if case != "missing-envelope":
                label = "firemud_import=older" if case == "wrong-envelope-label" else marker
                refs[envelope] = (envelope_digest, label)
            if case in ("explicit-envelope", "wrong-envelope-alias"):
                refs[envelope_alias] = (_ROOT if case == "wrong-envelope-alias" else envelope_digest, marker)
            if case in ("labeled-source", "labeled-source-mismatch"):
                refs[tag] = (_LEAF, marker)
            elif case in ("reimport", "owned-refusal"):
                refs[alias] = (_ROOT, marker)

        def list_images(command, **_kwargs):
            self.assertEqual(command[-3:-1], ("images", "ls"))
            selector = command[-1]
            if selector.startswith('name=="'):
                name = selector[7:-1]
                if case == "existing-envelope" and name.startswith("docker.io/library/firemud-smoke-import-envelope:"):
                    refs[name] = (envelope_digest, "firemud_import=older")
                names = [name] if name in refs else []
            else:
                self.assertEqual(selector, "labels." + markers[-1].replace("=", "==", 1))
                names = [name for name, (_, marker) in refs.items() if marker == markers[-1]]
            rows = []
            for name in names:
                digest, label = refs[name]
                if case == "labeled-source-mismatch" and name == tag and selector.startswith("labels."):
                    digest = _ROOT
                if case == "wrong-envelope-digest" and name in envelopes and selector.startswith("labels."):
                    digest = _ROOT
                rows.append(f"{name} {_INDEX} {digest} 1 B linux/amd64 {label}\n")
            return "REF TYPE DIGEST SIZE PLATFORMS LABELS\n" + "".join(rows)

        def image_content(_ctr, digest):
            parsed.append(digest)
            return records[digest]

        def tag_image(command, **_kwargs):
            self.assertEqual(command[-4:-2], ("images", "tag"))
            refs[command[-1]] = refs[command[-2]]

        scope = SimpleNamespace(container_id="fixture")
        token_stream = iter(("1" * 32, "2" * 32))
        with (
            patch.object(images, "uuid4", side_effect=lambda: SimpleNamespace(hex=next(token_stream))),
            patch.object(images, "_qualify_node"),
            patch.object(images, "_docker_image", return_value=_CONFIG),
            patch.object(images, "_import_owned_archive", side_effect=import_archive),
            patch.object(images, "_content", side_effect=image_content),
            patch.object(images.subprocess, "Popen"),
            patch.object(images.subprocess, "check_output", side_effect=list_images),
            patch.object(images.subprocess, "run", side_effect=tag_image) as tags,
        ):
            if case == "owned-refusal":
                with self.assertRaisesRegex(ValueError, "Out-of-chain native import alias route refused"):
                    images.install_smoke_image(scope, tag, "a" * 40)
                tags.assert_not_called()
            elif case == "labeled-source-mismatch":
                with self.assertRaisesRegex(ValueError, "Labeled native source differs from the selected image"):
                    images.install_smoke_image(scope, tag, "a" * 40)
                self.assertIn(_LEAF, parsed)
                self.assertNotIn(_ROOT, parsed)
                tags.assert_not_called()
            elif case in ("existing-envelope", "missing-envelope", "wrong-envelope-label",
                          "wrong-envelope-digest", "wrong-envelope-alias", "wrong-envelope-member"):
                reason = {
                    "existing-envelope": "import envelope name is not fresh",
                    "missing-envelope": "import envelope is missing or overlaps",
                    "wrong-envelope-label": "reference lacks its import label",
                    "wrong-envelope-digest": "import envelope differs from its exact lookup",
                    "wrong-envelope-alias": "Labeled native import alias is invalid",
                    "wrong-envelope-member": "import envelope does not contain the selected image",
                }[case]
                with self.assertRaisesRegex(ValueError, reason):
                    images.install_smoke_image(scope, tag, "a" * 40)
                tags.assert_not_called()
                if case == "existing-envelope":
                    self.assertEqual(markers, [])
            else:
                pin = images.install_smoke_image(scope, tag, "a" * 40)
                self.assertEqual(pin["runtimeRef"], pinned)
                self.assertEqual((pin["indexDigest"], pin["platformDigest"], pin["configDigest"]),
                                 (_LEAF, _LEAF, _CONFIG))
                if case == "reimport":
                    self.assertEqual(images.install_smoke_image(scope, tag, "a" * 40), pin)
                    self.assertEqual(len(set(markers)), 2)
                    self.assertEqual(refs[alias][1], markers[-1])
                    self.assertEqual(parsed.count(_ROOT), 2)
                    self.assertEqual(refs[f"docker.io/library/{alias}"][0], _ROOT)
                else:
                    self.assertIn(_LEAF, parsed)
                    self.assertEqual(parsed.count(envelope_digest), 1)
                    self.assertNotIn(alias, refs)
                    self.assertNotIn(f"docker.io/library/{envelope_alias}", refs)
                    if case == "explicit-envelope":
                        self.assertIn(envelope_alias, refs)
        self.assertNotIn(_NESTED, parsed)


if __name__ == "__main__":
    unittest.main()
