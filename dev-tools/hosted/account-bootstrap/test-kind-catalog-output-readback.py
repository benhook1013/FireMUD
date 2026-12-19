import base64
import hashlib
import json
import os
import struct
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path
from uuid import UUID

from kind_catalog_output_readback import _catalog_family_ids, _verify_frame, read_catalog_output
from kind_receiver_lineage import VerifiedGameSessionPod


class GameSessionFreshEligibilityTest(unittest.TestCase):
    def test_owner_catalog_preserves_blocking_facts_without_s3_credit(self):
        family = {"familyId": "owner_fact", "stateClass": "UNKNOWN",
                  "freshDisposition": "STATE_CLASS_UNKNOWN_BLOCKING"}
        self.assertEqual(
            _catalog_family_ids("automation-scripting-service", {"families": [family]}),
            ({"owner_fact"}, set(), {"owner_fact"}, {}),
        )
        self.assertEqual(
            _catalog_family_ids("entity-management-service", {"families": [family]})[2],
            {"owner_fact"},
        )

    def test_automation_roster_keeps_only_owner_classified_payload(self):
        payload = {"familyId": "mapped_owner", "role": "RUNTIME_PAYLOAD",
                   "stateClass": "S2", "freshDisposition": "NAMESPACE_MAPPING_BLOCKING"}
        for role, disposition in (
            ("SOURCE", "SOURCE_ONLY"), ("CONTROL", "CONTROL_ONLY"), ("AUDIT", "AUDIT_ONLY"),
            ("PROVENANCE", "PROVENANCE_ONLY"), ("CATALOG", "CATALOG_ONLY"),
        ):
            with self.subTest(role=role):
                retained = {"familyId": "retained_fact", "role": role,
                            "stateClass": "NOT_PAYLOAD", "freshDisposition": disposition}
                self.assertEqual(
                    _catalog_family_ids("automation-scripting-service", {"families": [payload, retained]}),
                    ({"mapped_owner"}, {"retained_fact"}, {"mapped_owner", "retained_fact"}, {"mapped_owner": "S2"}),
                )

    def test_automation_non_payload_does_not_hide_blocking_or_unknown_dispositions(self):
        for role, disposition in (
            ("AUDIT", "RUNTIME_EVIDENCE_BLOCKING"), ("CATALOG", "UNRECOGNIZED"),
            ("AUDIT", "CATALOG_ONLY"), ("CATALOG", None),
        ):
            with self.subTest(role=role, disposition=disposition):
                family = {"familyId": "retained_fact", "role": role,
                          "stateClass": "NOT_PAYLOAD", "freshDisposition": disposition}
                with self.assertRaisesRegex(ValueError, "blocking or unknown non-payload disposition"):
                    _catalog_family_ids("automation-scripting-service", {"families": [family]})

    def test_social_catalog_only_is_retained_but_not_replacement_payload(self):
        owner = "social-groups-service"
        fact = {"familyId": "owner_fact", "role": "CATALOG",
                "freshDisposition": "CATALOG_ONLY", "targetOwner": "NONE"}
        original = dict(fact)
        self.assertEqual(_catalog_family_ids(owner, {"families": [fact]}),
                         (set(), {"owner_fact"}, {"owner_fact"}, {}))
        self.assertEqual(fact, original)
        for contradictory in ({"role": "PLAYER_HISTORY"}, {"targetOwner": "ACCOUNT_SERVICE"},
                              {"freshDisposition": "UNKNOWN"}):
            with (
                self.subTest(contradictory=contradictory),
                self.assertRaisesRegex(ValueError, "contradicts its owner classification"),
            ):
                _catalog_family_ids(owner, {"families": [{**fact, **contradictory}]})

    def test_social_unresolved_owner_blocks_replacement_qualification(self):
        for role, disposition in (
            ("GUILD_DEFINITION_ACL", "GUILD_SUBJECT_TYPE_UNSUPPORTED"),
            ("GUILD_MEMBERSHIP_ACL", "GUILD_SUBJECT_TYPE_UNSUPPORTED"),
            ("OPERATIONAL_EVIDENCE", "SAGA_ADOPTER_UNRESOLVED"),
        ):
            family = {"familyId": "owner_fact", "role": role, "freshDisposition": disposition,
                      "targetOwner": "NONE"}
            original = dict(family)
            with self.subTest(role=role, disposition=disposition):
                with self.assertRaisesRegex(ValueError, "Installed Social catalog requires owner resolution"):
                    _catalog_family_ids("social-groups-service", {"families": [family]})
                self.assertEqual(family, original)

    def test_entity_owner_binds_only_resolved_classes(self):
        families = [
            {"familyId": "owner_namespace", "stateClass": "S1", "freshDisposition": "PROVISIONAL_NAMESPACE"},
            {"familyId": "owner_template", "stateClass": "S2", "freshDisposition": "TEMPLATE_MAPPING_REQUIRED"},
            {"familyId": "owner_audit", "stateClass": "NOT_PAYLOAD", "freshDisposition": "AUDIT_ONLY"},
        ]
        self.assertEqual(
            _catalog_family_ids("entity-management-service", {"families": families}),
            (
                {"owner_namespace", "owner_template"}, {"owner_audit"}, set(),
                {"owner_namespace": "S1", "owner_template": "S2"},
            ),
        )

    def test_entity_owner_resolution_is_required_for_binding(self):
        for state, disposition in (
            ("UNRESOLVED", "BLOCKING_MIXED_NPC"),
            ("UNRESOLVED", "BLOCKING_ALLOCATOR_CLASS"),
            ("CONDITIONAL_HOLDER", "BLOCKING_HOLDER_CLOSURE"),
            ("CONDITIONAL_S1_S2", "BLOCKING_NAMESPACE_REMAP"),
        ):
            with self.subTest(state=state, disposition=disposition):
                owner_fact = {"familyId": "owner_fact", "stateClass": state, "freshDisposition": disposition}
                with self.assertRaisesRegex(ValueError, "requires owner resolution"):
                    _catalog_family_ids("entity-management-service", {"families": [owner_fact]})

    def test_owner_catalog_qualifies_only_a_supported_disposition(self):
        eligible = {"familyId": "owned_source", "stateClass": "NOT_PAYLOAD", "freshDisposition": "SOURCE_ONLY"}
        self.assertEqual(
            _catalog_family_ids("game-session-service", {"families": [eligible]}),
            (set(), {"owned_source"}, {"owned_source"}, {}),
        )
        for state, disposition in (
            ("UNRESOLVED", "UNSUPPORTED_SOURCE_BLOCKING"),
            ("UNRESOLVED", "SOURCE_ONLY"),
            ("NOT_PAYLOAD", "RUNTIME_EVIDENCE_BLOCKING"),
            ("UNKNOWN", "STATE_CLASS_UNKNOWN_BLOCKING"),
            ("NOT_PAYLOAD", None),
        ):
            with self.subTest(state=state, disposition=disposition):
                blocked = {"familyId": "retained_owner_record", "stateClass": state, "freshDisposition": disposition}
                with self.assertRaisesRegex(ValueError, "blocking or unknown FRESH family"):
                    _catalog_family_ids("game-session-service", {"families": [eligible, blocked]})


@unittest.skipUnless(hasattr(os, "geteuid") and os.geteuid() != 0, "requires a nonroot POSIX fixture writer")
class CatalogOutputReadbackTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.path = Path(temporary.name, "catalogs.json")
        self.directory = os.open(temporary.name, os.O_RDONLY | os.O_DIRECTORY)
        self.addCleanup(os.close, self.directory)
        self.writer = VerifiedGameSessionPod(
            "dev", "game-session-service", "pod-uid", "10.1.1.1",
            "containerd://incarnation", "game-session-replica-set", "replica-set-uid",
            ("/bin/sh", "-ec", "test -f /run/fixture/readiness"),
        )
        self.request = UUID("1cc58b54-3d53-46bb-8ac2-9b7f618bb224")
        self.document = {
            "schema": "firemud-run-owned-runtime-catalog-capture/v1",
            "targetNamespace": "dev",
            "readRequestId": str(self.request),
            "sources": {
                owner: self.source(owner, tag)
                for owner, tag in (
                    ("automation-scripting-service", b"A"), ("entity-management-service", b"E"),
                    ("game-session-service", b"G"), ("social-groups-service", b"S"),
                    ("world-management-service", b"W"),
                )
            },
        }

    def source(self, owner, tag, request_id=None, *, digest_label=None):
        def field(data):
            return struct.pack(">I", len(data)) + data

        request = tag + b"CR1" + (request_id or self.request).bytes + field(b"dev")
        payload = json.dumps({"owner": owner, "catalogEpoch": "1"}).encode()
        digest = digest_label if digest_label is not None else "sha256:" + hashlib.sha256(payload).hexdigest()
        exact = tag + b"CE1" + field(request) + UUID(int=1).bytes + field(digest.encode()) + field(payload)
        return {"catalogEpoch": 1, "catalogDigest": digest, "exactFrame": base64.b64encode(exact).decode()}

    def publish(self):
        raw = json.dumps(self.document).encode()
        self.path.write_bytes(raw)
        self.path.chmod(0o600)
        return raw

    def read(self, current=None):
        return read_catalog_output(
            self.directory, request_id=self.request, writer=self.writer, writer_uid=os.geteuid(),
            verify_current_writer=current or (lambda: self.writer),
        )

    def test_exact_bytes_are_retained_as_the_owner_evidence_input(self):
        raw = self.publish()
        observed = self.read()
        self.assertEqual(observed.exact_bytes, raw)
        self.assertEqual(observed.digest, "sha256:" + hashlib.sha256(raw).hexdigest())
        self.assertEqual(observed.request_id, self.request)

    def test_missing_owner_and_wrong_request_refuse(self):
        self.document["readRequestId"] = str(UUID(int=1))
        self.publish()
        with self.assertRaisesRegex(ValueError, "exact request"):
            self.read()
        self.document["readRequestId"] = str(self.request)
        del self.document["sources"]["social-groups-service"]
        self.publish()
        with self.assertRaisesRegex(ValueError, "source set"):
            self.read()

    def test_refuses_a_frame_for_another_owner_or_a_changed_epoch(self):
        owner = "world-management-service"
        original = self.document["sources"][owner]
        self.document["sources"][owner] = self.document["sources"]["game-session-service"]
        self.publish()
        with self.assertRaisesRegex(ValueError, "exact world-management-service request"):
            self.read()
        self.document["sources"][owner] = dict(original, catalogEpoch=2)
        self.publish()
        with self.assertRaisesRegex(ValueError, "owner or epoch differs"):
            self.read()

    def test_refuses_a_frame_for_another_request_with_same_owner_epoch_and_digest(self):
        owner = "world-management-service"
        original = self.document["sources"][owner]
        different_request = self.source(owner, b"W", request_id=UUID(int=1))
        self.assertEqual(different_request["catalogDigest"], original["catalogDigest"])
        self.assertEqual(different_request["catalogEpoch"], original["catalogEpoch"])
        self.document["sources"][owner] = different_request
        self.publish()
        with self.assertRaisesRegex(ValueError, "exact world-management-service request"):
            self.read()

    def test_frame_digest_must_match_the_exact_payload_bytes(self):
        owner = "world-management-service"
        original = self.source(owner, b"W")
        wrong_label = "sha256:" + "0" * 64
        self.assertNotEqual(original["catalogDigest"], wrong_label)
        changed = self.source(owner, b"W", digest_label=wrong_label)
        original_frame = base64.b64decode(original["exactFrame"])
        changed_frame = base64.b64decode(changed["exactFrame"])
        self.assertEqual(
            changed_frame,
            original_frame.replace(original["catalogDigest"].encode(), wrong_label.encode(), 1),
        )
        self.assertEqual(_verify_frame(owner, self.request, original, original_frame)["owner"], owner)
        with self.assertRaisesRegex(ValueError, "Runtime catalog frame digest differs"):
            _verify_frame(owner, self.request, changed, changed_frame)

    def test_foreign_mode_and_symlink_never_supply_an_observation(self):
        self.publish()
        self.path.chmod(0o644)
        with self.assertRaisesRegex(ValueError, "bounded private"):
            self.read()
        self.path.rename(self.path.with_name("foreign"))
        self.path.symlink_to("foreign")
        with self.assertRaises(OSError):
            self.read()

    def test_writer_replacement_refuses_the_unchanged_publication(self):
        raw = self.publish()
        before = self.path.stat()
        replaced_writer = replace(self.writer, container_id="containerd://replacement")
        observations = iter((self.writer, replaced_writer))

        with self.assertRaisesRegex(ValueError, "changed during readback"):
            self.read(lambda: next(observations))

        self.assertEqual(self.path.stat().st_ino, before.st_ino)
        self.assertEqual(self.path.read_bytes(), raw)

    def test_replacement_after_open_never_supplies_an_observation(self):
        raw = self.publish()
        calls = []

        def current():
            calls.append(self.writer)
            if len(calls) == 2:
                replacement = self.path.with_name("replacement")
                replacement.write_bytes(raw)
                replacement.chmod(0o600)
                replacement.replace(self.path)
            return self.writer

        with self.assertRaisesRegex(ValueError, "changed during readback"):
            self.read(current)


if __name__ == "__main__":
    unittest.main()
