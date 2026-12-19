"""Focused offline OCI archive fixtures."""

import hashlib
import io
import json
import stat
import sys
import tarfile
import tempfile
import unittest
from contextlib import nullcontext
from pathlib import Path
from unittest.mock import Mock, patch

sys.dont_write_bytecode = True

from kind_application_custody import FixtureInstallationCustody
from kind_image_installation import KindImageNode, install_verified_oci_image
from kind_local_oci_archive import (
    _INDEX,
    _config_platform,
    _descriptor_field_spelling,
    _members,
    _OciTarInfo,
    _OpenedArchive,
    _schema,
    verify_local_oci_archive,
)

REFERENCE = "docker.io/library/firemud-world:built"
MANIFEST = "application/vnd.oci.image.manifest.v1+json"
CONFIG = "application/vnd.oci.image.config.v1+json"
LAYER = "application/vnd.oci.image.layer.v1.tar+gzip"


def json_bytes(document):
    return json.dumps(document).encode("utf-8")


def digest(raw):
    return f"sha256:{hashlib.sha256(raw).hexdigest()}"


def descriptor(raw, media_type):
    return {"digest": digest(raw), "size": len(raw), "mediaType": media_type}


def blob_path(descriptor):
    return f"blobs/sha256/{descriptor['digest'].split(':')[1]}"


class LocalOciArchiveTest(unittest.TestCase):
    def test_optional_subject_must_be_descriptor_object(self):
        subject = {"mediaType": _INDEX, "digest": "sha256:" + "a" * 64, "size": 1}
        for media_type in (_INDEX, "application/vnd.oci.image.manifest.v1+json"):
            for fields in ({}, {"subject": subject}):
                _schema({"schemaVersion": 2, **fields}, media_type)
            for value in (None, "unexpected", []):
                with (
                    self.subTest(media_type=media_type, value=value),
                    self.assertRaisesRegex(TypeError, "subject descriptor must be an object"),
                ):
                    _schema({"schemaVersion": 2, "subject": value}, media_type)
            with self.assertRaisesRegex(ValueError, "noncanonical field"):
                _schema({"schemaVersion": 2, "subject": {"MediaType": _INDEX}}, media_type)

    def test_present_subject_requires_complete_descriptor_shape(self):
        subject = {"mediaType": MANIFEST, "digest": "sha256:" + "a" * 64, "size": 1}
        for media_type in (_INDEX, MANIFEST):
            _schema({"schemaVersion": 2}, media_type)
            _schema({"schemaVersion": 2, "subject": subject}, media_type)
            for key, message in (("mediaType", "mediaType"), ("digest", "digest"), ("size", "size")):
                candidate = {k: v for k, v in subject.items() if k != key}
                with (
                    self.subTest(media_type=media_type, missing=key),
                    self.assertRaisesRegex(ValueError, message),
                ):
                    _schema({"schemaVersion": 2, "subject": candidate}, media_type)
            for key, invalid in (("mediaType", ""), ("digest", 1), ("size", True), ("size", -1)):
                with (
                    self.subTest(media_type=media_type, field=key, invalid=invalid),
                    self.assertRaisesRegex(ValueError, "OCI subject descriptor requires"),
                ):
                    _schema({"schemaVersion": 2, "subject": {**subject, key: invalid}}, media_type)

    def test_subject_size_fits_oci_descriptor_int64(self):
        subject = {"mediaType": MANIFEST, "digest": "sha256:" + "a" * 64}
        for media_type in (_INDEX, MANIFEST):
            for size in (0, (1 << 63) - 1):
                with self.subTest(media_type=media_type, size=size):
                    _schema({"schemaVersion": 2, "subject": {**subject, "size": size}}, media_type)
            with self.subTest(media_type=media_type), self.assertRaisesRegex(ValueError, "signed 64-bit size"):
                _schema({"schemaVersion": 2, "subject": {**subject, "size": 1 << 63}}, media_type)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.archive = Path(tmp.name) / "world.tar"

    def fixture(self, *, config_platform="amd64", annotation=REFERENCE, platform="amd64", mutate_index=None):
        config = json_bytes({"os": "linux", "architecture": config_platform})
        layer = b"layer bytes"
        second_layer = b"second layer"
        config_descriptor = descriptor(config, CONFIG)
        layer_descriptor = descriptor(layer, LAYER)
        second_layer_descriptor = descriptor(second_layer, LAYER)
        manifest = json_bytes({
            "schemaVersion": 2,
            "config": config_descriptor,
            "layers": [layer_descriptor, second_layer_descriptor],
        })
        manifest_descriptor = descriptor(manifest, MANIFEST)
        manifest_descriptor["annotations"] = {
            "org.opencontainers.image.ref.name": "built",
            "io.containerd.image.name": annotation,
        }
        manifest_descriptor["platform"] = {"os": "linux", "architecture": platform}
        index = {"schemaVersion": 2, "manifests": [manifest_descriptor]}
        if mutate_index is not None:
            mutate_index(index)
        return {
            "oci-layout": json_bytes({"imageLayoutVersion": "1.0.0"}),
            "index.json": json_bytes(index),
            blob_path(manifest_descriptor): manifest,
            blob_path(config_descriptor): config,
            blob_path(layer_descriptor): layer,
            blob_path(second_layer_descriptor): second_layer,
        }, manifest_descriptor, config_descriptor, layer_descriptor

    def write_archive(self, files, extras=(), *, archive_format=tarfile.DEFAULT_FORMAT):
        with tarfile.open(self.archive, "w", format=archive_format) as tar:
            for name, raw in files.items():
                member = tarfile.TarInfo(name)
                member.size = len(raw)
                tar.addfile(member, io.BytesIO(raw))
            for member in extras:
                tar.addfile(member)

    def test_config_platform_requires_canonical_fields(self):
        _config_platform(json_bytes({"os": "linux", "architecture": "amd64"}))
        _config_platform(json_bytes({
            "os": "linux", "architecture": "amd64", "variant": "",
            "config": {"Labels": {"OS": "user-defined"}},
        }))
        for field in ("os", "architecture", "variant"):
            document = {"os": "linux", "architecture": "amd64", "variant": ""}
            document[field.upper()] = document.pop(field)
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, "noncanonical field"):
                _config_platform(json_bytes(document))

    def test_opened_archive_bounds_reads_and_refuses_short_reads(self):
        opened = _OpenedArchive(io.BytesIO(b"abcdefghi"), 6)
        self.assertEqual(opened.read(100), b"abcdef")
        self.assertEqual(opened.read(1), b"")
        self.assertEqual(opened.seek(-2, 2), 4)
        self.assertEqual(opened.read(100), b"ef")
        opened = _OpenedArchive(io.BytesIO(b"short"), 6)
        with self.assertRaisesRegex(ValueError, "shortened"):
            opened.read(6)

    def test_appended_padding_is_outside_opened_extent_and_rejected(self):
        files, manifest, _, _ = self.fixture()
        self.write_archive(files)
        original_size = self.archive.stat().st_size

        def append_after_members(tar):
            result = _members(tar)
            position = tar.fileobj.tell()
            with self.archive.open("ab") as extra:
                extra.write(b"\0" * 512)
            self.assertEqual(tar.fileobj.seek(0, 2), original_size)
            self.assertEqual(tar.fileobj.read(1), b"")
            tar.fileobj.seek(position)
            return result

        with (
            patch("kind_local_oci_archive._members", side_effect=append_after_members),
            self.assertRaisesRegex(ValueError, "changed during verification"),
        ):
            verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])

    def test_requires_an_explicit_registry_to_avoid_ambiguous_runtime_aliases(self):
        for name in ("firemud-world:built", "team/firemud-world:built"):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "registry-qualified"):
                verify_local_oci_archive(self.archive, name, digest(b"platform"))

    def test_installer_refuses_normalized_repositories_before_native_dispatch(self):
        references = ("docker.io/firemud-world:built", "index.docker.io/team/firemud-world:built")
        for reference in references:
            files, manifest, _, _ = self.fixture(annotation=reference)
            self.write_archive(files)
            with (
                self.subTest(reference=reference),
                patch("kind_image_installation._run") as run,
                self.assertRaisesRegex(ValueError, "canonical source image repository"),
            ):
                install_verified_oci_image(
                    FixtureInstallationCustody("owned-run"),
                    KindImageNode("firemud-owned-run", "a" * 64, "sha256:" + "b" * 64),
                    kind_binary=self.archive.parent / "kind",
                    archive=self.archive,
                    source_reference=reference,
                    platform_manifest_digest=manifest["digest"],
                )
            run.assert_not_called()

    def test_keeps_canonical_docker_hub_and_private_repository_pins(self):
        for reference in (REFERENCE, "docker.io/team/world:built", "localhost:5000/world:built"):
            with self.subTest(reference=reference):
                files, manifest, _, _ = self.fixture(annotation=reference)
                self.write_archive(files)
                result = verify_local_oci_archive(self.archive, reference, manifest["digest"])
                self.assertEqual(result.image_reference, f"{reference.rsplit(':', 1)[0]}@{manifest['digest']}")

    def test_exact_oci_pins(self):
        files, manifest, config, _ = self.fixture()
        self.write_archive({f"./{path}": raw for path, raw in files.items()})
        result = verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])
        self.assertEqual(result.image_reference, f"docker.io/library/firemud-world@{manifest['digest']}")
        self.assertEqual(result.config_digest, config["digest"])
        self.assertEqual(result.archive_digest, digest(self.archive.read_bytes()))

    def test_accepts_fixed_header_archives_with_producer_directories(self):
        files, manifest, config, _ = self.fixture()
        directories = []
        for name in ("blobs/", "blobs/sha256/"):
            entry = tarfile.TarInfo(name)
            entry.type = tarfile.DIRTYPE
            directories.append(entry)
        for archive_format in (tarfile.USTAR_FORMAT, tarfile.GNU_FORMAT):
            with self.subTest(archive_format=archive_format):
                self.write_archive(files, directories, archive_format=archive_format)
                result = verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])
                self.assertEqual(result.config_digest, config["digest"])
                self.assertEqual(result.archive_digest, digest(self.archive.read_bytes()))

    def test_public_verifier_rejects_pax_timestamp_metadata(self):
        files, manifest, _, _ = self.fixture()
        with tarfile.open(self.archive, "w", format=tarfile.PAX_FORMAT) as tar:
            for name, raw in files.items():
                member = tarfile.TarInfo(name)
                member.size = len(raw)
                if name == "oci-layout":
                    member.pax_headers = {"mtime": "1.25"}
                tar.addfile(member, io.BytesIO(raw))

        with self.assertRaisesRegex(ValueError, "unsupported header type"):
            verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])

    def test_outer_extensions_stop_before_payload_dispatch(self):
        # Model only decoded header objects; no extension payload is needed.
        for header_type in (
            tarfile.XHDTYPE, tarfile.XGLTYPE, tarfile.SOLARIS_XHDTYPE,
            tarfile.GNUTYPE_LONGNAME, tarfile.GNUTYPE_LONGLINK, tarfile.GNUTYPE_SPARSE,
        ):
            with self.subTest(header_type=header_type):
                member = _OciTarInfo("metadata")
                member.type = header_type
                reader = Mock(spec=tarfile.TarFile)
                with (
                    patch.object(tarfile.TarInfo, "_proc_member") as process_payload,
                    self.assertRaisesRegex(ValueError, "unsupported header type"),
                ):
                    member._proc_member(reader)
                process_payload.assert_not_called()
                self.assertEqual(reader.mock_calls, [])

    def test_public_verifier_selects_guarded_uncompressed_tar_reader(self):
        opened = Mock(spec=io.BufferedReader)
        opened.fileno.return_value = 11
        reader = Mock(spec=tarfile.TarFile, offset=0)
        fake_os = Mock(O_RDONLY=0, O_NOFOLLOW=1, O_NONBLOCK=2)
        fake_os.open.return_value = 11
        fake_os.fdopen.return_value = nullcontext(opened)
        fake_os.fstat.return_value = Mock(st_mode=stat.S_IFREG | 0o600, st_size=512)
        with (
            patch("kind_local_oci_archive.os", fake_os),
            patch.object(tarfile, "open", return_value=nullcontext(reader)) as open_tar,
            patch("kind_local_oci_archive._members", return_value={}) as members,
            self.assertRaisesRegex(ValueError, "missing oci-layout or index.json"),
        ):
            verify_local_oci_archive(self.archive, REFERENCE, "sha256:" + "a" * 64)
        open_tar.assert_called_once()
        self.assertEqual(open_tar.call_args.args, ())
        self.assertIs(open_tar.call_args.kwargs["tarinfo"], _OciTarInfo)
        self.assertEqual(open_tar.call_args.kwargs["mode"], "r:")
        source = open_tar.call_args.kwargs["fileobj"]
        self.assertIsInstance(source, _OpenedArchive)
        self.assertIs(source.source, opened)
        members.assert_called_once_with(reader)

    def test_fixed_object_fields_require_canonical_spelling_not_annotation_keys(self):
        _schema({"schemaVersion": 2}, _INDEX)
        _descriptor_field_spelling({"annotations": {"MediaType": "opaque"}, "platform": {"os": "linux"}})
        with self.assertRaisesRegex(ValueError, "noncanonical field"):
            _schema({"schemaVersion": 2, "MediaType": _INDEX}, _INDEX)
        for descriptor in ({"MediaType": MANIFEST}, {"platform": {"Architecture": "amd64"}}):
            with self.subTest(descriptor=descriptor), self.assertRaisesRegex(ValueError, "noncanonical field"):
                _descriptor_field_spelling(descriptor)

    def test_oci_annotations_require_string_maps_at_documents_and_descriptors(self):
        validators = (
            lambda document: _schema({"schemaVersion": 2, **document}, _INDEX),
            lambda document: _schema({"schemaVersion": 2, **document}, MANIFEST),
            _descriptor_field_spelling,
            lambda document: _schema(
                {"schemaVersion": 2, "subject": {
                    "mediaType": MANIFEST, "digest": "sha256:" + "a" * 64, "size": 1, **document,
                }},
                _INDEX,
            ),
        )
        for validate in validators:
            validate({})
            validate({"annotations": {}})
            annotations = {"example.Name": "", "example.name": "unchanged 雪"}
            validate({"annotations": annotations})
            self.assertEqual(annotations, {"example.Name": "", "example.name": "unchanged 雪"})
            for invalid in (None, [], "annotation", {"example": 7}, {"example": None}, {7: "string"}):
                with self.subTest(invalid=invalid), self.assertRaisesRegex(ValueError, "map strings to strings"):
                    validate({"annotations": invalid})

    def test_unambiguous_full_reference_and_platform_required(self):
        def duplicate(index):
            index["manifests"].append(index["manifests"][0])

        for options in [
            {"annotation": "docker.io/library/firemud-other:built"},
            {"annotation": "built"},
            {"platform": "arm64"},
            {"config_platform": "arm64"},
            {"mutate_index": duplicate},
        ]:
            with self.subTest(options=options):
                files, manifest, _, _ = self.fixture(**options)
                self.write_archive(files)
                with self.assertRaises(ValueError):
                    verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])

    def test_independent_manifest_pin_must_match(self):
        files, _, config, _ = self.fixture()
        self.write_archive(files)
        for wrong_digest in (config["digest"], digest(b"previous build")):
            with self.subTest(digest=wrong_digest), self.assertRaisesRegex(
                ValueError, "source platform manifest digest",
            ):
                verify_local_oci_archive(self.archive, REFERENCE, wrong_digest)

    def test_docker_compatibility_manifest_requires_exact_view(self):
        files, manifest, config, _ = self.fixture()
        layer_paths = [blob_path(layer) for layer in json.loads(files[blob_path(manifest)])["layers"]]
        entry = {
            "Config": blob_path(config),
            "Layers": layer_paths,
            "RepoTags": ["firemud-world:built"],
        }
        for tag in ("firemud-world:built", REFERENCE):
            with self.subTest(tag=tag):
                files["manifest.json"] = json_bytes([{**entry, "RepoTags": [tag]}])
                self.write_archive(files)
                result = verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])
                self.assertEqual(result.config_digest, config["digest"])

        for entries in (
            [entry, entry],
            [{**entry, "Config": layer_paths[0]}],
            [{**entry, "Layers": list(reversed(layer_paths))}],
            [{**entry, "RepoTags": ["docker.io/other/firemud-world:built"]}],
            [{**entry, "RepoTags": ["firemud-world:built", REFERENCE]}],
            [{**entry, "Extra": "unexpected"}],
        ):
            with self.subTest(entries=entries):
                files["manifest.json"] = json_bytes(entries)
                self.write_archive(files)
                with self.assertRaisesRegex(ValueError, "Docker manifest"):
                    verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])

        files["manifest.json"] = json_bytes([entry])
        files["repositories"] = b"{}"
        self.write_archive(files)
        with self.assertRaisesRegex(ValueError, "unexpected or duplicate OCI archive member"):
            verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])

    def test_manifest_config_and_layer_require_exact_bytes_and_size(self):
        baseline, manifest, config, _ = self.fixture()
        layers = json.loads(baseline[blob_path(manifest)])["layers"]
        self.write_archive(baseline)
        self.assertEqual(
            verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"]).config_digest, config["digest"]
        )
        for entry in (manifest, config, *layers):
            name = blob_path(entry)
            for failure in ("missing", "size", "digest"):
                with self.subTest(name=name, failure=failure):
                    files = dict(baseline)
                    if failure == "missing":
                        del files[name]
                    elif failure == "size":
                        files[name] += b"x"
                    elif entry in layers:
                        files[name] = b"x" + files[name][1:]
                    else:
                        files[name] = files[name].replace(b": ", b":\t", 1)
                        self.assertNotEqual(files[name], baseline[name])
                        self.assertEqual(len(files[name]), len(baseline[name]))
                        self.assertEqual(json.loads(files[name]), json.loads(baseline[name]))
                    self.write_archive(files)
                    message = "OCI blob digest mismatch" if failure == "digest" else "missing or incorrectly sized"
                    with self.assertRaisesRegex(ValueError, message):
                        verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])

    def test_tar_requires_closed_safe_membership(self):
        files, manifest, _, _ = self.fixture()
        symlink = tarfile.TarInfo("blobs/sha256/" + "1" * 64)
        symlink.type = tarfile.SYMTYPE
        symlink.linkname = "/etc/passwd"
        absolute_directory = tarfile.TarInfo("/")
        absolute_directory.type = tarfile.DIRTYPE
        for member in (symlink, absolute_directory, tarfile.TarInfo("../index.json"), tarfile.TarInfo("./index.json")):
            with self.subTest(member=member.name):
                self.write_archive(files, [member])
                with self.assertRaisesRegex(ValueError, "unexpected or duplicate OCI archive member"):
                    verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])
        files["blobs/sha256/" + "1" * 64] = b"unused"
        self.write_archive(files)
        with self.assertRaisesRegex(ValueError, "unreferenced blobs"):
            verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])

    def test_rejects_second_tar_and_duplicate_json_fields(self):
        files, manifest, _, _ = self.fixture()
        self.write_archive(files)
        with self.archive.open("ab") as stream:
            stream.write(self.archive.read_bytes())
        with self.assertRaisesRegex(ValueError, "unexpected data after"):
            verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])
        files["oci-layout"] = b'{"imageLayoutVersion":"2.0.0","imageLayoutVersion":"1.0.0"}'
        self.write_archive(files)
        with self.assertRaisesRegex(ValueError, "duplicate field"):
            verify_local_oci_archive(self.archive, REFERENCE, manifest["digest"])


if __name__ == "__main__":
    unittest.main()
