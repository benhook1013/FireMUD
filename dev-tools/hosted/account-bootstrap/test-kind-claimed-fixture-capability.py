import hashlib
import json
import unittest
from datetime import datetime, timedelta, timezone

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID
from kind_claimed_fixture_capability import serialize_kind_claimed_fixture_capability


class KindClaimedFixtureCapabilityTest(unittest.TestCase):
    def setUp(self):
        self.ca_key = ec.generate_private_key(ec.SECP256R1())
        self.ca = self.issue("test-ca", self.ca_key, ca=True)
        self.game_session = self.issue("game-session-service", ec.generate_private_key(ec.SECP256R1()))
        self.world = self.issue("world-management-service", ec.generate_private_key(ec.SECP256R1()))
        self.arguments = {
            "run_id": "test-run",
            "project_id": "firemud-isolated-test",
            "namespace": "dev",
            "namespace_uid": "ns-id",
            "node": "run-node",
            "node_uid": "node-id",
            "network_id": "network-id",
            "claim_bytes": b"exact owned claim",
            "runtime_identity_receipt": b"exact retained runtime identities",
            "game_session_client_pem": self.game_session.public_bytes(serialization.Encoding.PEM),
            "world_management_client_pem": self.world.public_bytes(serialization.Encoding.PEM),
            "ca_pem": self.ca.public_bytes(serialization.Encoding.PEM),
        }

    def issue(self, workload, key, *, ca=False, signer=None):
        now = datetime.now(timezone.utc)
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, workload)])
        certificate = (
            x509.CertificateBuilder().subject_name(subject)
            .issuer_name(subject if ca else self.ca.subject)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(minutes=1))
            .not_valid_after(now + timedelta(minutes=10))
            .add_extension(x509.BasicConstraints(ca=ca, path_length=None), critical=True)
        )
        if not ca:
            certificate = certificate.add_extension(
                x509.SubjectAlternativeName([
                    x509.UniformResourceIdentifier(f"spiffe://firemud/ns/dev/sa/{workload}"),
                ]),
                critical=False,
            ).add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.CLIENT_AUTH]), critical=False)
        return certificate.sign(signer or self.ca_key, hashes.SHA256())

    def test_exact_claim_and_genuine_signed_leafs_reach_the_owner_verifier(self):
        observations = []

        def verify(readback):
            observations.append(readback)
            return (
                readback.claim_bytes == self.arguments["claim_bytes"]
                and readback.runtime_identity_receipt == self.arguments["runtime_identity_receipt"]
                and readback.namespace_uid == self.arguments["namespace_uid"]
                and readback.node_uid == self.arguments["node_uid"]
            )

        exact = serialize_kind_claimed_fixture_capability(
            **self.arguments, require_current_owner=verify,
        )
        self.assertEqual(
            exact, serialize_kind_claimed_fixture_capability(**self.arguments, require_current_owner=verify),
        )
        self.assertEqual(len(observations), 2)
        document = json.loads(exact)
        self.assertEqual(document["claimDigest"], hashlib.sha256(self.arguments["claim_bytes"]).hexdigest())
        expected_game_session = hashlib.sha256(self.game_session.public_bytes(serialization.Encoding.DER)).hexdigest()
        expected_world = hashlib.sha256(self.world.public_bytes(serialization.Encoding.DER)).hexdigest()
        self.assertEqual(observations[0].game_session_leaf_sha256, expected_game_session)
        self.assertEqual(observations[0].world_management_leaf_sha256, expected_world)
        self.assertEqual(document["gameSessionLeafSha256"], expected_game_session)
        self.assertEqual(document["worldManagementLeafSha256"], expected_world)

    def test_claim_bytes_and_valid_certificates_do_not_waive_independent_currentness(self):
        with self.assertRaisesRegex(ValueError, "Current Kind owner"):
            serialize_kind_claimed_fixture_capability(**self.arguments, require_current_owner=lambda _: False)

    def test_wrong_workload_or_untrusted_chain_refuses_before_owner_readback(self):
        wrong = dict(self.arguments, world_management_client_pem=self.arguments["game_session_client_pem"])
        with self.assertRaisesRegex(ValueError, "exact workload"):
            serialize_kind_claimed_fixture_capability(**wrong, require_current_owner=lambda _: self.fail())
        outsider = self.issue(
            "world-management-service", ec.generate_private_key(ec.SECP256R1()),
            signer=ec.generate_private_key(ec.SECP256R1()),
        )
        untrusted = dict(self.arguments, world_management_client_pem=outsider.public_bytes(serialization.Encoding.PEM))
        with self.assertRaisesRegex(ValueError, "exact CA"):
            serialize_kind_claimed_fixture_capability(**untrusted, require_current_owner=lambda _: self.fail())


if __name__ == "__main__":
    unittest.main()
