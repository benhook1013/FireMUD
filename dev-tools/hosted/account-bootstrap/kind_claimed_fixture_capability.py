"""Serialize the existing v1 fixture wire file under a disposable Kind owner's fence."""

import json
import re
import subprocess
from collections.abc import Callable
from dataclasses import dataclass, field
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory
from uuid import UUID, uuid5

from cryptography import x509
from cryptography.hazmat.primitives import serialization
from cryptography.x509.oid import ExtendedKeyUsageOID

_SCHEMA = "firemud.run-owned-initial-admission-fixture.v1"
_OPERATION_NAMESPACE = UUID("2b7ca687-3637-4dc4-9b12-08ec4c6a9f76")
_SAFE_ID = re.compile(r"[a-z0-9][a-z0-9-]{0,127}")
_DNS_LABEL = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
_PEM = re.compile(rb"-----BEGIN CERTIFICATE-----\r?\n[A-Za-z0-9+/=\r\n]+-----END CERTIFICATE-----")


@dataclass(frozen=True)
class KindClaimReadback:
    """Exact inputs the trusted owner must compare with the installation's current readback."""

    run_id: str
    project_id: str
    namespace: str
    namespace_uid: str
    node: str
    node_uid: str
    network_id: str
    claim_bytes: bytes = field(repr=False)
    runtime_identity_receipt: bytes = field(repr=False)
    game_session_leaf_sha256: str
    world_management_leaf_sha256: str
    ca_sha256: str


def _certificate(pem: bytes) -> x509.Certificate:
    if type(pem) is not bytes or len(pem) > 16_384 or not _PEM.fullmatch(pem.strip()):
        raise ValueError("Expected exactly one bounded PEM certificate")
    return x509.load_pem_x509_certificate(pem.strip())


def _client_certificate(pem: bytes, uri: str) -> x509.Certificate:
    certificate = _certificate(pem)
    try:
        sans = certificate.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
        usage = certificate.extensions.get_extension_for_class(x509.ExtendedKeyUsage).value
        constraints = certificate.extensions.get_extension_for_class(x509.BasicConstraints).value
    except x509.ExtensionNotFound as exc:
        raise ValueError("Fixture client certificate lacks required identity constraints") from exc
    if (
        sans.get_values_for_type(x509.UniformResourceIdentifier) != [uri]
        or ExtendedKeyUsageOID.CLIENT_AUTH not in usage
        or constraints.ca
    ):
        raise ValueError("Fixture client certificate does not identify the exact workload")
    return certificate


def _verify_chain(ca: x509.Certificate, game_session: x509.Certificate, world_management: x509.Certificate) -> None:
    try:
        constraints = ca.extensions.get_extension_for_class(x509.BasicConstraints).value
    except x509.ExtensionNotFound as exc:
        raise ValueError("Fixture trust anchor lacks CA constraints") from exc
    if not constraints.ca:
        raise ValueError("Fixture trust anchor must be a CA certificate")

    # Verify snapshots of the same parsed certificates that supply the wire fingerprints.
    with TemporaryDirectory(prefix="firemud-kind-fixture-tls-") as directory:
        paths = [Path(directory) / name for name in ("ca.pem", "game-session.pem", "world-management.pem")]
        for path, certificate in zip(paths, (ca, game_session, world_management), strict=True):
            path.write_bytes(certificate.public_bytes(serialization.Encoding.PEM))
        try:
            subprocess.run(
                ["openssl", "verify", "-purpose", "sslclient", "-trusted", *paths],
                check=True,
                capture_output=True,
                timeout=10,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise ValueError("Could not verify both current fixture client certificates against the exact CA") from exc


def _fingerprint(certificate: x509.Certificate) -> str:
    return sha256(certificate.public_bytes(serialization.Encoding.DER)).hexdigest()


def serialize_kind_claimed_fixture_capability(
    *,
    run_id: str,
    project_id: str,
    namespace: str,
    namespace_uid: str,
    node: str,
    node_uid: str,
    network_id: str,
    claim_bytes: bytes,
    runtime_identity_receipt: bytes,
    game_session_client_pem: bytes,
    world_management_client_pem: bytes,
    ca_pem: bytes,
    require_current_owner: Callable[[KindClaimReadback], bool],
) -> bytes:
    """Return the v1 bytes only after a trusted owner verifies the live Kind claim.

    Installers must supply an in-process owner callback. Under the same fence
    that covers publication, it must independently establish local disposable
    Kind ownership, compare the exact supplied claim and runtime receipt bytes,
    check the current namespace, node and network identities, and verify the
    fingerprints against the run's actual mounted TLS material. It must return
    literal True on success. Keep the fence through immutable file publication.
    The serializer neither consults a cluster nor derives authority from an
    opaque claim or receipt alone. composeProjectName is the v1 wire field for
    the supplied run project ID.
    """
    if any(type(value) is not str or not _SAFE_ID.fullmatch(value) for value in (run_id, project_id)):
        raise ValueError("Kind run and project IDs must fit the existing fixture wire format")
    if type(namespace) is not str or not _DNS_LABEL.fullmatch(namespace):
        raise ValueError("Expected the exact Kind namespace")
    for value in (namespace_uid, node, node_uid, network_id):
        if (
            type(value) is not str
            or not value
            or len(value) > 253
            or not value.isprintable()
            or any(character.isspace() for character in value)
        ):
            raise ValueError("Expected exact current Kind namespace, node and network identities")
    if any(type(value) is not bytes or not value for value in (claim_bytes, runtime_identity_receipt)):
        raise ValueError("Expected original owner claim and runtime identity receipt bytes")
    if not callable(require_current_owner):
        raise TypeError("A trusted current Kind owner readback is required")

    # The receiver's v1 trust domain uses dev independently of the Kind namespace name.
    game_session_uri = "spiffe://firemud/ns/dev/sa/game-session-service"
    world_management_uri = "spiffe://firemud/ns/dev/sa/world-management-service"
    game_session = _client_certificate(game_session_client_pem, game_session_uri)
    world_management = _client_certificate(world_management_client_pem, world_management_uri)
    ca = _certificate(ca_pem)
    _verify_chain(ca, game_session, world_management)

    readback = KindClaimReadback(
        run_id=run_id,
        project_id=project_id,
        namespace=namespace,
        namespace_uid=namespace_uid,
        node=node,
        node_uid=node_uid,
        network_id=network_id,
        claim_bytes=claim_bytes,
        runtime_identity_receipt=runtime_identity_receipt,
        game_session_leaf_sha256=_fingerprint(game_session),
        world_management_leaf_sha256=_fingerprint(world_management),
        ca_sha256=_fingerprint(ca),
    )
    if require_current_owner(readback) is not True:
        raise ValueError("Current Kind owner did not verify the exact fixture inputs")

    claim_digest = sha256(claim_bytes).hexdigest()
    identity = (
        f"{_SCHEMA}\0{claim_digest}\0{run_id}\0{project_id}\0{readback.game_session_leaf_sha256}\0{readback.ca_sha256}"
    )
    payload = {
        "schema": _SCHEMA,
        "runId": run_id,
        "composeProjectName": project_id,
        "operationId": str(uuid5(_OPERATION_NAMESPACE, identity)),
        "tenantId": 1,
        "gameTemplateId": 1,
        "ownerAccountId": 1,
        "worldSlug": "demo",
        "worldDisplayName": "Demo World",
        "realmSlug": "production",
        "realmDisplayName": "Live Realm",
        "visible": True,
        "publicProductionRealm": True,
        "requiresCharacterSelection": False,
        "stateScope": "SHARED",
        "characterCreationPolicy": "PRESEEDED_ONLY",
        "gameSessionLeafSha256": readback.game_session_leaf_sha256,
        "gameSessionUriSan": game_session_uri,
        "worldManagementLeafSha256": readback.world_management_leaf_sha256,
        "worldManagementUriSan": world_management_uri,
        "caCertificateSha256": readback.ca_sha256,
        "claimDigest": claim_digest,
    }
    return (json.dumps(payload, indent=2) + "\n").encode("utf-8")
