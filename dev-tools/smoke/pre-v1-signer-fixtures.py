#!/usr/bin/env python3
"""Generate pre-v1 Compose fixtures for Account's JWT signer lifecycle.

Compose smoke only; production signer custody and readiness are not qualified. Writes, under OUTPUT_DIR:

  kube/            TLS leaf, key and bearer token for dev-tools/smoke/pre-v1-kube-api-standin.py
  account-jwt-api/ Account's protected API binding (binding.json), serving CA pin and
                   validator inventory binding (validator-inventory.json)
  api-token/       Account's bearer token for that API
  materializer/    Materializer stand-in mTLS leaf (spiffe://firemud/ns/dev/sa/account-jwt-materializer)
  materializer-binding/ Account's protected materializer trust binding (binding.properties)
  readiness-binding/ Account's protected readiness trust binding (binding.properties); the
                   self-attested readiness driver presents its harness identity
  keyrings/        Account LOGIN request-digest and response-envelope keyrings
  identity.json    The fixed environment identity the stand-ins share

The init container copies these into root-owned volumes. Real cluster identity, Kubernetes RBAC
and a deployed materializer are owed before v1.
"""

import argparse
import base64
import hashlib
import ipaddress
import json
import os
import re
import secrets
import stat
import subprocess
import tempfile
import time
import uuid
from pathlib import Path

NAMESPACE = "dev"
ENVIRONMENT_ID = "compose"
CLUSTER_ID = "compose-local"
MATERIALIZER = "account-jwt-materializer"
MATERIALIZER_URI = f"spiffe://firemud/ns/{NAMESPACE}/sa/{MATERIALIZER}"
API_HOST = "pre-v1-kube-api"
API_PORT = 6443
ACCOUNT_MOUNTED_CA = "/etc/firemud/account-jwt-api/serving-ca.pem"
ACCOUNT_MOUNTED_BEARER = "/var/run/secrets/firemud/account-jwt-api-token/token"
ACCOUNT_BINDING_MAX_BYTES = 16 * 1024
COMPOSE_BINDING_REVISION = "pre-v1-compose-1"
COMPOSE_API_PROFILE = {
    "version": "account-jwt-jwks-api-binding/v1",
    "enabled": "true",
    "configRevision": COMPOSE_BINDING_REVISION,
    "environmentId": ENVIRONMENT_ID,
    "clusterId": CLUSTER_ID,
    "namespace": NAMESPACE,
    "apiServerUrl": f"https://{API_HOST}:{API_PORT}",
    "tlsServerName": API_HOST,
    "expectedApiUsername": f"system:serviceaccount:{NAMESPACE}:account-service",
}
RECEIVER_PORT = 6565
COMPOSE_VALIDATOR_IP = "172.30.0.20"
ACCOUNT_RECEIVER_IP = "172.30.0.21"
BINDING_SCOPE_FIELDS = ("environmentId", "clusterId", "namespace",
                        "expectedClusterIncarnationUid", "expectedNamespaceUid")

# Exact output fields of this fixture and the corresponding Account digest inputs.
API_BINDING_FIELDS = (
    "version", "enabled", "configRevision", "environmentId", "clusterId", "apiServerUrl",
    "tlsServerName", "servingCaPath", "servingCaSha256", "bearerTokenPath", "namespace",
    "expectedClusterIncarnationUid", "expectedNamespaceUid", "expectedApiUsername",
)
MATERIALIZER_BINDING_VERSION = "account-jwt-signer-materializer-binding/v1"
MATERIALIZER_DIGEST_FIELDS = (
    "configRevision", "environmentId", "clusterId", "namespace", "expectedClusterIncarnationUid",
    "expectedNamespaceUid", "expectedPeerUri", "peerSpkiSha256Pins",
)


def canonical_json(value):
    # RFC 8785 matches this form for the string-only and string-list objects hashed here.
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode()


def sha256_hex(data):
    return hashlib.sha256(data).hexdigest()


def api_binding_digest(fields):
    preimage = {name: fields.get(name) for name in API_BINDING_FIELDS}
    if not all(isinstance(value, str) for value in preimage.values()):
        raise ValueError("retained API binding fields are invalid")
    return sha256_hex(canonical_json(preimage))


def validate_api_binding_digest(binding):
    if (not isinstance(binding, dict)
            or set(binding) != set(API_BINDING_FIELDS) | {"bindingDigest"}
            or binding["bindingDigest"] != api_binding_digest(binding)):
        raise ValueError("retained API binding digest is invalid")


def materializer_binding_digest(fields):
    preimage = {"digestVersion": MATERIALIZER_BINDING_VERSION}
    preimage.update((name, fields[name]) for name in MATERIALIZER_DIGEST_FIELDS)
    preimage["peerSpkiSha256Pins"] = preimage["peerSpkiSha256Pins"].split(",")
    return sha256_hex(canonical_json(preimage))


def b64url_raw(data):
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def run(*args):
    subprocess.run(args, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def write_private_fixture(path, text):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as stream:
        stream.write(text)


def leaf(ca_dir, out_dir, name, sans, client):
    out_dir.mkdir(parents=True, exist_ok=True)
    key, csr, crt, ext = (out_dir / n for n in ("tls.key", "tls.csr", "tls.crt", "ext.cnf"))
    usage = "clientAuth" if client else "serverAuth"
    ext.write_text(
        "basicConstraints=CA:FALSE\nkeyUsage=digitalSignature,keyEncipherment\n"
        f"extendedKeyUsage={usage}\nsubjectAltName={','.join(sans)}\n"
    )
    run("openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", str(key))
    run("openssl", "req", "-new", "-key", str(key), "-subj", f"/CN={name}", "-out", str(csr))
    run(
        "openssl", "x509", "-req", "-in", str(csr), "-CA", str(ca_dir / "ca.crt"),
        "-CAkey", str(ca_dir / "ca.key"), "-CAcreateserial", "-out", str(crt),
        "-days", "30", "-sha256", "-extfile", str(ext),
    )
    csr.unlink()
    ext.unlink()
    return crt, key


def spki_sha256(cert):
    der = subprocess.run(
        ["openssl", "x509", "-in", str(cert), "-pubkey", "-noout"], check=True, capture_output=True
    ).stdout
    spki = subprocess.run(
        ["openssl", "pkey", "-pubin", "-outform", "DER"], input=der, check=True, capture_output=True
    ).stdout
    return sha256_hex(spki)


def read_retained_api_binding(path):
    binding = json.loads(read_bounded_fixture(path, ACCOUNT_BINDING_MAX_BYTES).decode("utf-8"),
                         object_pairs_hook=unique_fixture_json_object)
    validate_api_binding_digest(binding)
    if any(binding[field] != value for field, value in COMPOSE_API_PROFILE.items()):
        raise ValueError("retained API binding does not match the supported Compose profile")
    return binding


def validate_mounted_tls(out, authority_ca, inventory):
    """Check the exact TLS files mounted by the retained local Compose fixture."""
    api = out / "account-jwt-api"
    binding = read_retained_api_binding(api / "binding.json")
    if binding["bearerTokenPath"] != ACCOUNT_MOUNTED_BEARER:
        raise ValueError("retained mounted bearer path mismatch")
    validate_inventory_api_binding(inventory, binding)
    validate_retained_api_identity(out, binding)
    mounted_ca = (api / "serving-ca.pem").read_bytes()
    if (mounted_ca != authority_ca.read_bytes()
            or binding["servingCaPath"] != ACCOUNT_MOUNTED_CA
            or binding["servingCaSha256"] != sha256_hex(mounted_ca)
            or (out / "materializer/ca.crt").read_bytes() != mounted_ca):
        raise ValueError("retained mounted serving CA mismatch")
    for name in ("kube", "materializer"):
        cert, key = (out / name / filename for filename in ("tls.crt", "tls.key"))
        public_der = subprocess.run(
            ["openssl", "pkey", "-in", str(key), "-passin", "pass:", "-pubout", "-outform", "DER"],
            check=True, stdin=subprocess.DEVNULL, capture_output=True,
        ).stdout
        leaf_pin = spki_sha256(cert)
        if sha256_hex(public_der) != leaf_pin:
            raise ValueError("retained TLS certificate and key mismatch")
        if name == "materializer":
            validate_materializer_uri(cert)
            validate_materializer_pin(out / "materializer-binding/binding.properties", leaf_pin, binding)
            validate_readiness_binding(out / "readiness-binding/binding.properties", leaf_pin,
                                       time.time_ns() // 1_000_000_000, binding)


def validate_retained_api_identity(out, binding):
    """Check the shared fixture projections without exposing credential values."""
    identity = json.loads((out / "identity.json").read_text())
    for field in ("expectedNamespaceUid", "expectedClusterIncarnationUid"):
        value = identity[field]
        if not isinstance(value, str) or not value or value != binding[field]:
            raise ValueError("retained API identity and Account binding disagree")
    config_map_uid = identity.get("configMapUid")
    # Match AccountJwtJwksApiBinding.validUid for ConfigMap metadata.
    if not isinstance(config_map_uid, str) or not re.fullmatch(
        r"[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}", config_map_uid
    ):
        raise ValueError("retained ConfigMap UID does not match Account's UUID grammar")
    stand_in = read_bounded_fixture(out / "kube/token", 16 * 1024)
    account = read_bounded_fixture(out / "api-token/token", 16 * 1024)
    # Match AccountJwtJwksApiBinding's protected bearer syntax before comparing projections.
    if not re.fullmatch(rb"[!-~]{1,16384}", account) or not secrets.compare_digest(stand_in, account):
        raise ValueError("retained API token projections disagree")


def read_bounded_fixture(path, limit):
    with path.open("rb") as source:
        value = source.read(limit + 1)
    if not value or len(value) > limit:
        raise ValueError("retained fixture file has invalid size")
    return value


def validate_login_keyring(path, header, *, request_digest, now_ms):
    # Same records as the Account-owned mounted readers; never expose their contents.
    lines = read_bounded_fixture(path, 16 * 1024).removesuffix(b"\n").split(b"\n")
    invalid = "retained LOGIN keyring format or active window is invalid"
    if lines[0] != header or not 2 <= len(lines) <= 10:
        raise ValueError(invalid)
    identifiers = set()
    for index, line in enumerate(lines[1:]):
        fields = line.split(b" ")
        role = b"active" if index == 0 else (b"retained" if request_digest else b"retiring")
        has_expiry = request_digest or index != 0
        if len(fields) != (4 if has_expiry else 3) or fields[0] != role:
            raise ValueError(invalid)
        key_id, encoded = fields[1], fields[-1]
        if (not re.fullmatch(rb"[A-Za-z0-9_-]{1,32}", key_id) or key_id in identifiers
                or not re.fullmatch(rb"[A-Za-z0-9_-]{43}", encoded)):
            raise ValueError(invalid)
        identifiers.add(key_id)
        if b64url_raw(base64.urlsafe_b64decode(encoded + b"=")).encode() != encoded:
            raise ValueError(invalid)
        if has_expiry:
            expiry = fields[2]
            if not re.fullmatch(rb"[1-9][0-9]{0,18}", expiry) or int(expiry) > 2**63 - 1:
                raise ValueError(invalid)
            if request_digest and index == 0 and int(expiry) <= now_ms:
                raise ValueError(invalid)


def read_binding_properties(binding_path, limit):
    raw = read_bounded_fixture(binding_path, limit).decode("utf-8")
    fields = {}
    for line in raw.removesuffix("\n").split("\n"):
        name, sep, value = line.partition("=")
        if not sep or not name or not value or name in fields:
            raise ValueError("retained binding properties are invalid")
        fields[name] = value
    return fields


def validate_materializer_uri(cert):
    result = subprocess.run(
        ["openssl", "x509", "-in", str(cert), "-noout", "-ext", "subjectAltName"],
        check=True, capture_output=True, text=True,
    )
    san_lines = result.stdout.strip().splitlines()
    # This fixture issues exactly one SAN: the URI in the protected binding.
    if len(san_lines) != 2 or san_lines[1].strip() != f"URI:{MATERIALIZER_URI}":
        raise ValueError("retained materializer certificate URI SAN mismatch")


def validate_materializer_pin(binding_path, leaf_pin, api_binding):
    # The Compose generator writes one pin; rotation uses a fresh claimed run.
    fields = read_binding_properties(binding_path, 16 * 1024)
    if (set(fields) != set(MATERIALIZER_DIGEST_FIELDS) | {"enabled", "bindingDigest"}
            or fields["enabled"] != "true"):
        raise ValueError("retained materializer binding fields are invalid")
    if fields["configRevision"] != COMPOSE_BINDING_REVISION:
        raise ValueError("retained materializer binding revision does not match the Compose profile")
    if fields["expectedPeerUri"] != MATERIALIZER_URI:
        raise ValueError("retained materializer binding URI does not match the Compose profile")
    if fields["peerSpkiSha256Pins"] != leaf_pin:
        raise ValueError("retained materializer certificate pin mismatch")
    if fields["bindingDigest"] != materializer_binding_digest(fields):
        raise ValueError("retained materializer binding digest is invalid")
    if any(fields[field] != api_binding[field] for field in BINDING_SCOPE_FIELDS):
        raise ValueError("retained materializer and API bindings disagree")


def unique_fixture_json_object(pairs):
    out = {}
    for key, value in pairs:
        if key in out:
            raise ValueError("retained fixture JSON contains duplicate fields")
        out[key] = value
    return out


def is_inventory_digest_value(value):
    # The Compose producer emits ASCII names and strings, safe integers,
    # and arrays/objects of those types; json.dumps matches JCS on this subset.
    if isinstance(value, dict):
        return all(k.isascii() and is_inventory_digest_value(v) for k, v in value.items())
    if isinstance(value, list):
        return all(is_inventory_digest_value(v) for v in value)
    if isinstance(value, str):
        return value.isascii()
    return type(value) is int and abs(value) <= (1 << 53) - 1


def compose_validator_fields(validator_id):
    profiles = [{"tokenProfile": "game-session-account-delegation", "audience": "account-service"}]
    if validator_id == "account-service":
        profiles = [
            {"tokenProfile": "control-ui", "audience": "control-ui"},
            {"tokenProfile": "player-bootstrap", "audience": "player-bootstrap"},
            *profiles,
        ]
    digest_end = {"account-service": "2", "game-session-service": "1"}[validator_id]
    return {
        "validatorId": validator_id,
        "deploymentName": validator_id,
        "selector": {"app": validator_id},
        "replicas": 1,
        "containerName": validator_id,
        # Compose has no registry digest; the stand-in API reports this value.
        "image": f"firemud/{validator_id}@sha256:" + "0" * 63 + digest_end,
        "jwksUri": "https://account-service/.well-known/jwks.json",
        "maxCacheAgeSeconds": 60,
        "profiles": profiles,
        "receiverServiceUri": f"spiffe://firemud/ns/{NAMESPACE}/sa/{validator_id}",
        "receiverPort": RECEIVER_PORT,
    }


def valid_compose_inventory_uid(value):
    return (isinstance(value, str) and not value.startswith("00000000-")
            and re.fullmatch(r"[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}",
                             value) is not None)


def new_compose_inventory_uid():
    for _ in range(16):
        uid = str(uuid.uuid4())
        if valid_compose_inventory_uid(uid):
            return uid
    raise ValueError("could not generate a Compose inventory UID")


def validate_receiver_topology(inventory, validator_ip):
    expected = {
        "account-service": ACCOUNT_RECEIVER_IP,
        "game-session-service": validator_ip,
    }
    for item in inventory["validators"]:
        if item["receiverPods"][0]["podIp"] != expected[item["validatorId"]]:
            raise ValueError("retained Compose inventory receiver IP does not match expected topology")


def compose_receiver_ipv4(value):
    if not isinstance(value, str):
        # Malformed inventory values use the same input-error contract as invalid IP strings.
        raise ValueError("Compose receiver IP must be a canonical IPv4 host address")  # noqa: TRY004
    address = ipaddress.IPv4Address(value)
    if str(address) != value or address.is_unspecified or value == "255.255.255.255":
        raise ValueError("Compose receiver IP must be a canonical IPv4 host address")
    return value


def validate_compose_inventory_schema(inventory):
    validators = inventory["validators"]
    expected_ids = {"account-service", "game-session-service"}
    pod_uids, pod_ips, pod_pins = set(), set(), set()
    for item in validators:
        if (not isinstance(item, dict) or not isinstance(item.get("validatorId"), str)
                or item["validatorId"] not in expected_ids):
            raise ValueError("retained Compose inventory validator is invalid")
        validator_id = item["validatorId"]
        expected_ids.remove(validator_id)
        fields = compose_validator_fields(validator_id)
        if (set(item) != fields.keys() | {"deploymentUid", "receiverPods"}
                or any(item[key] != value for key, value in fields.items())
                or not valid_compose_inventory_uid(item["deploymentUid"])):
            raise ValueError("retained Compose inventory validator fields are invalid")
        pods = item["receiverPods"]
        if not isinstance(pods, list) or len(pods) != 1 or not isinstance(pods[0], dict):
            raise ValueError("retained Compose inventory receiver pod is invalid")
        pod = pods[0]
        if set(pod) != {"podUid", "podIp", "leafSpkiSha256"}:
            raise ValueError("retained Compose inventory receiver pod fields are invalid")
        uid, ip, pin = pod["podUid"], pod["podIp"], pod["leafSpkiSha256"]
        if (not valid_compose_inventory_uid(uid) or uid in pod_uids
                or compose_receiver_ipv4(ip) in pod_ips
                or not isinstance(pin, str) or not re.fullmatch(r"[0-9a-f]{64}", pin) or pin in pod_pins):
            raise ValueError("retained Compose inventory receiver identity is invalid")
        pod_uids.add(uid)
        pod_ips.add(ip)
        pod_pins.add(pin)
    if expected_ids:
        raise ValueError("retained Compose inventory is missing a required validator")


def read_retained_inventory(path):
    inventory = json.loads(read_bounded_fixture(path, 32 * 1024).decode("utf-8"),
                           object_pairs_hook=unique_fixture_json_object)
    fields = {
        "version", "enabled", "configRevision", "environmentId", "clusterId",
        "namespace", "expectedClusterIncarnationUid", "expectedNamespaceUid",
        "apiBindingRevision", "apiBindingDigest", "validators", "bindingDigest",
    }
    if (not isinstance(inventory, dict) or set(inventory) != fields
            or inventory["version"] != "account-jwt-validator-inventory-binding/v2"
            or inventory["enabled"] != "true"
            or inventory["configRevision"] != COMPOSE_BINDING_REVISION
            or not isinstance(inventory["validators"], list)
            or not is_inventory_digest_value(inventory)):
        raise ValueError("retained inventory fields are invalid")
    preimage = {k: v for k, v in inventory.items() if k != "bindingDigest"}
    if inventory["bindingDigest"] != sha256_hex(canonical_json(preimage)):
        raise ValueError("retained inventory binding digest is invalid")
    if any(not valid_compose_inventory_uid(inventory[field]) for field in (
        "expectedClusterIncarnationUid", "expectedNamespaceUid"
    )):
        raise ValueError("retained Compose inventory scope identity is invalid")
    validate_compose_inventory_schema(inventory)
    return inventory


def validate_inventory_api_binding(inventory, api_binding):
    if (inventory["apiBindingRevision"] != api_binding["configRevision"]
            or inventory["apiBindingDigest"] != api_binding["bindingDigest"]
            or any(inventory[field] != api_binding[field] for field in BINDING_SCOPE_FIELDS)):
        raise ValueError("retained inventory and API bindings disagree")


def validate_readiness_binding(path, leaf_pin, now_epoch_second, api_binding):
    fields = read_binding_properties(path, 8 * 1024)
    expected = {
        "configRevision": COMPOSE_BINDING_REVISION,
        "environmentId": ENVIRONMENT_ID,
        "clusterId": CLUSTER_ID,
        "namespace": NAMESPACE,
        "expectedPeerUri": f"spiffe://firemud/ns/{NAMESPACE}/sa/account-jwt-readiness-harness",
        "peerSpkiSha256Pins": leaf_pin,
        "validatorId": "account-service",
        "validatorInstanceId": "compose-account-service",
        "enabled": "true",
    }
    uid_fields = ("expectedClusterIncarnationUid", "expectedNamespaceUid")
    if (set(fields) != set(expected) | set(uid_fields) | {"validUntilEpochSecond", "bindingDigest"}
            or any(fields[key] != value for key, value in expected.items())):
        raise ValueError("retained readiness binding fields are invalid")
    for name in uid_fields:
        value = fields[name]
        if not re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", value):
            raise ValueError("retained readiness binding UID is invalid")
        if value != api_binding[name]:
            raise ValueError("retained readiness and API binding UIDs disagree")
    until = fields["validUntilEpochSecond"]
    if not re.fullmatch(r"[1-9][0-9]{0,18}", until) or not 0 < now_epoch_second < int(until) <= (1 << 53) - 1:
        raise ValueError("retained readiness binding validity is unavailable")
    preimage = {key: value for key, value in fields.items() if key not in {"enabled", "bindingDigest"}}
    preimage.update(digestVersion="account-jwt-readiness-trust-binding/v1",
                    peerSpkiSha256Pins=[leaf_pin], validUntilEpochSecond=int(until))
    if fields["bindingDigest"] != sha256_hex(canonical_json(preimage)):
        raise ValueError("retained readiness binding digest is invalid")


def validate_retained_fixtures(out, ca_dir, account_leaf, validator_leaf, validator_ip=COMPOSE_VALIDATOR_IP):
    """Verify the frozen local Compose fixture without renewing it."""
    inventory_path = out / "account-jwt-api/validator-inventory.json"
    inventory = read_retained_inventory(inventory_path)
    validate_receiver_topology(inventory, validator_ip)
    certs = {"account-service": account_leaf, "game-session-service": validator_leaf}
    for item in inventory["validators"]:
        validator_id = item["validatorId"]
        if item["receiverPods"][0].get("leafSpkiSha256") != spki_sha256(certs[validator_id]):
            raise ValueError("retained workload certificate pin mismatch")

    # Validate the actual certificates and their time windows against the
    # claimed Compose authority, not the file timestamps or identity marker.
    ca = ca_dir / "ca.crt"
    run("openssl", "verify", "-purpose", "sslserver", "-verify_hostname", API_HOST,
        "-trusted", str(ca), str(out / "kube/tls.crt"))
    run("openssl", "verify", "-purpose", "sslclient", "-trusted", str(ca),
        str(out / "materializer/tls.crt"))
    validate_mounted_tls(out, ca, inventory)
    now_ms = time.time_ns() // 1_000_000
    validate_login_keyring(
        out / "keyrings/request-digest/keyring",
        b"firemud-account-credential-request-digest-keyring-v1",
        request_digest=True, now_ms=now_ms,
    )
    validate_login_keyring(
        out / "keyrings/response-envelope/keyring",
        b"firemud-account-response-envelope-keyring-v1",
        request_digest=False, now_ms=now_ms,
    )


def create_output_directory(out, compose_bind_mounts):
    # Keep the whole standalone tree private before writing the first credential.
    # Compose can traverse a directly mounted child only under the runner's private parent.
    parent = out.parent.resolve(strict=True)
    if compose_bind_mounts:
        info = parent.stat()
        if info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o700:
            raise ValueError("Compose fixture output requires an owner-only mode-0700 parent")
    out = parent / out.name
    out.mkdir(mode=0o700)
    if compose_bind_mounts:
        out.chmod(0o755)
    return out


def create_world_inventory_directory(out, compose_bind_mounts):
    world = out / "world-runtime-installation"
    world.mkdir(mode=0o700)
    if compose_bind_mounts:
        # World mounts only this non-secret inventory directory read-only.
        # Its service UID needs traversal even under an owner-private umask.
        world.chmod(0o755)
    return world


def world_inventory_bytes():
    """The frozen Compose-only inventory generated for this fixture."""
    inventory = {
        "schema": "firemud-runtime-installation-inventory/v1",
        "artifactId": "8d6a7f0e-2f0c-4f5e-9a51-0c7d3c2e9b11",
        "installationId": "1f3b9c4a-7e2d-4b8a-8f61-5d2e0a9c7b33",
        "environment": "local-dev",
        "generation": "pre-v1-compose-installation-v1",
        "clusterUid": "compose",
        "namespaceUid": "compose-dev",
        "namespace": "dev",
        "sourceCommit": "0" * 40,
        "renderedManifestDigest": "sha256:" + sha256_hex(b"docker-compose.yml"),
        "declarationsDigest": "sha256:" + sha256_hex(b"pre-v1-compose-declarations"),
        "executor": {
            "identity": "pre-v1-compose-fixtures/v1",
            "versionDigest": "sha256:" + sha256_hex(b"pre-v1-signer-fixtures.py"),
        },
        "inputBindings": {
            "migrations": [],
            "configurations": [],
            "mountedResources": [],
            "secretContracts": [],
            "externalBindings": [],
        },
        "members": [
            {
                "workloadApiVersion": "v1",
                "workloadKind": "Pod",
                "workloadNamespace": "dev",
                "workloadName": "world-management-service",
                "containerKind": "APPLICATION",
                "containerName": "world-management-service",
                "image": "firemud/world-management-service@sha256:" + sha256_hex(b"compose-world"),
                "ownerId": "world-management-service",
                "ownership": "RUNTIME_OWNER",
                "catalogSources": [
                    {
                        "sourceId": "compose-world-sql",
                        "contract": "firemud/world/catalog/v1",
                        "epoch": "1",
                        "digest": "sha256:" + sha256_hex(b"compose-world-sql"),
                    }
                ],
                "families": [
                    {
                        "familyId": "compose-world-state",
                        "catalogSourceId": "compose-world-sql",
                        "replacementClass": "S3",
                        "cleanupContract": {
                            field: f"firemud/world/{field}/v1"
                            for field in ("operation", "requestIdentity", "acknowledgement", "retention")
                        },
                    }
                ],
            }
        ],
    }
    return json.dumps(inventory, separators=(",", ":")).encode("utf-8")


def validate_retained_world_inventory(out, *, compose_bind_mounts=False):
    world = out / "world-runtime-installation"
    path = world / "inventory.json"
    expected = world_inventory_bytes()
    mode = world.lstat().st_mode
    if not stat.S_ISDIR(mode):
        raise ValueError("retained World inventory directory is invalid")
    # The bind mount preserves these permissions. The image's non-root
    # service has no promised host UID or group match.
    if compose_bind_mounts and (mode & 0o111 != 0o111 or mode & 0o022):
        raise ValueError("retained World inventory directory is not suitable for the Compose reader")
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
    with os.fdopen(os.open(path, flags), "rb") as value:
        info = os.fstat(value.fileno())
        if (not stat.S_ISREG(info.st_mode) or info.st_mode & 0o222
                or info.st_mode & 0o444 != 0o444 or info.st_size != len(expected)
                or value.read(len(expected) + 1) != expected):
            raise ValueError("retained World inventory is not the generated read-only fixture")


def receiver_public_key_pins(account_leaf, validator_leaf):
    pins = {
        "account-service": spki_sha256(account_leaf),
        "game-session-service": spki_sha256(validator_leaf),
    }
    if pins["account-service"] == pins["game-session-service"]:
        raise ValueError("Account and Game Session receiver public keys must differ")
    return pins


def publish_fixture_identity(out, identity):
    fd, temporary = tempfile.mkstemp(dir=out, prefix=".identity-", suffix=".tmp")
    temporary = Path(temporary)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            stream.write(json.dumps(identity, indent=2) + "\n")
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, out / "identity.json")
    finally:
        temporary.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output_dir", type=Path)
    parser.add_argument("compose_ca_dir", type=Path, help="directory holding ca.crt and ca.key")
    parser.add_argument("--validator-leaf", type=Path, required=True,
                        help="Game Session mTLS leaf certificate (receiver Pod pin)")
    parser.add_argument("--validator-ip", help="fixed Game Session container IP (required when generating; retained checks default to Compose)")

    parser.add_argument("--account-leaf", type=Path, required=True,
                        help="Account mTLS leaf certificate (Account validator Pod pin)")
    parser.add_argument("--compose-bind-mounts", action="store_true",
                        help="allow container traversal only below a private claimed run directory")
    parser.add_argument("--check-retained", action="store_true", help="read-only check of an existing fixture")
    args = parser.parse_args()
    if args.check_retained and args.validator_ip is None:
        args.validator_ip = COMPOSE_VALIDATOR_IP
    if args.validator_ip is None:
        parser.error("--validator-ip is required when generating fixtures")
    try:
        compose_receiver_ipv4(args.validator_ip)
    except ValueError:
        parser.error("--validator-ip must be a canonical IPv4 address")
    if args.validator_ip == ACCOUNT_RECEIVER_IP:
        parser.error("--validator-ip must differ from the Account receiver IP")
    if args.check_retained:
        try:
            validate_retained_fixtures(args.output_dir, args.compose_ca_dir, args.account_leaf, args.validator_leaf, args.validator_ip)
            validate_retained_world_inventory(args.output_dir, compose_bind_mounts=args.compose_bind_mounts)
        except (OSError, ValueError, KeyError, TypeError, RecursionError, subprocess.CalledProcessError):
            parser.exit(1, "Retained pre-v1 signer fixture projections or World inventory are invalid; start a fresh claimed run.\n")
        return
    try:
        receiver_pins = receiver_public_key_pins(args.account_leaf, args.validator_leaf)
    except (OSError, ValueError, subprocess.CalledProcessError):
        parser.error("Could not establish distinct Account and Game Session receiver public keys")
    try:
        out = create_output_directory(args.output_dir, args.compose_bind_mounts)
    except (OSError, ValueError) as exc:
        parser.error(str(exc))

    identity = {
        "environmentId": ENVIRONMENT_ID,
        "clusterId": CLUSTER_ID,
        "namespace": NAMESPACE,
        "expectedClusterIncarnationUid": new_compose_inventory_uid(),
        "expectedNamespaceUid": new_compose_inventory_uid(),
        "configMapUid": str(uuid.uuid4()),
        "apiServerUrl": f"https://{API_HOST}:{API_PORT}",
        "apiUsername": f"system:serviceaccount:{NAMESPACE}:account-service",
    }

    kube = out / "kube"
    leaf(args.compose_ca_dir, kube, API_HOST, [f"DNS:{API_HOST}"], client=False)
    token = base64.urlsafe_b64encode(secrets.token_bytes(32)).decode().rstrip("=")
    write_private_fixture(kube / "token", token)
    api_token = out / "api-token"
    api_token.mkdir(exist_ok=True)
    write_private_fixture(api_token / "token", token)

    api = out / "account-jwt-api"
    api.mkdir(exist_ok=True)
    ca_bytes = (args.compose_ca_dir / "ca.crt").read_bytes()
    (api / "serving-ca.pem").write_bytes(ca_bytes)
    api_binding = {
        **COMPOSE_API_PROFILE,
        "configRevision": COMPOSE_BINDING_REVISION,
        "servingCaPath": ACCOUNT_MOUNTED_CA,
        "servingCaSha256": sha256_hex(ca_bytes),
        "bearerTokenPath": ACCOUNT_MOUNTED_BEARER,
        "expectedClusterIncarnationUid": identity["expectedClusterIncarnationUid"],
        "expectedNamespaceUid": identity["expectedNamespaceUid"],
    }
    api_binding["bindingDigest"] = api_binding_digest(api_binding)
    (api / "binding.json").write_text(json.dumps(api_binding, indent=2) + "\n")

    materializer = out / "materializer"
    peer_uri = MATERIALIZER_URI
    crt, _ = leaf(args.compose_ca_dir, materializer, MATERIALIZER, [f"URI:{peer_uri}"], client=True)
    (materializer / "ca.crt").write_bytes(ca_bytes)
    trust_file = {
        "configRevision": COMPOSE_BINDING_REVISION,
        "environmentId": ENVIRONMENT_ID,
        "clusterId": CLUSTER_ID,
        "namespace": NAMESPACE,
        "expectedClusterIncarnationUid": identity["expectedClusterIncarnationUid"],
        "expectedNamespaceUid": identity["expectedNamespaceUid"],
        "expectedPeerUri": peer_uri,
        "peerSpkiSha256Pins": spki_sha256(crt),
        "enabled": "true",
    }
    trust_file["bindingDigest"] = materializer_binding_digest(trust_file)
    binding_dir = out / "materializer-binding"
    binding_dir.mkdir(exist_ok=True)
    # AccountJwtSignerMaterializerTrustBinding reads one key=value field per line.
    (binding_dir / "binding.properties").write_text(
        "".join(f"{key}={value}\n" for key, value in trust_file.items())
    )

    harness_uri = f"spiffe://firemud/ns/{NAMESPACE}/sa/account-jwt-readiness-harness"
    readiness = {
        "digestVersion": "account-jwt-readiness-trust-binding/v1",
        "configRevision": COMPOSE_BINDING_REVISION,
        "environmentId": ENVIRONMENT_ID,
        "clusterId": CLUSTER_ID,
        "namespace": NAMESPACE,
        "expectedClusterIncarnationUid": identity["expectedClusterIncarnationUid"],
        "expectedNamespaceUid": identity["expectedNamespaceUid"],
        "expectedPeerUri": harness_uri,
        "peerSpkiSha256Pins": [spki_sha256(crt)],
        "validatorId": "account-service",
        "validatorInstanceId": "compose-account-service",
        "validUntilEpochSecond": int(time.time()) + 30 * 24 * 3600,
    }
    readiness_file = {k: v for k, v in readiness.items() if k != "digestVersion"}
    readiness_file["peerSpkiSha256Pins"] = ",".join(readiness["peerSpkiSha256Pins"])
    readiness_file["enabled"] = "true"
    readiness_file["bindingDigest"] = sha256_hex(canonical_json(readiness))
    readiness_dir = out / "readiness-binding"
    readiness_dir.mkdir(exist_ok=True)
    (readiness_dir / "binding.properties").write_text(
        "".join(f"{key}={value}\n" for key, value in readiness_file.items())
    )
    identity["readinessHarnessUri"] = harness_uri
    identity["readinessHarnessSpkiSha256"] = readiness["peerSpkiSha256Pins"][0]

    inventory = {
        "version": "account-jwt-validator-inventory-binding/v2",
        "enabled": "true",
        "configRevision": COMPOSE_BINDING_REVISION,
        "environmentId": ENVIRONMENT_ID,
        "clusterId": CLUSTER_ID,
        "namespace": NAMESPACE,
        "expectedClusterIncarnationUid": identity["expectedClusterIncarnationUid"],
        "expectedNamespaceUid": identity["expectedNamespaceUid"],
        "apiBindingRevision": api_binding["configRevision"],
        "apiBindingDigest": api_binding["bindingDigest"],
        # Promotion needs the complete production matrix: Account itself validates every
        # production profile and Game Session the representative one. Readiness is
        # self-attested in this fixture, so the Account Pod IP is a placeholder.
        "validators": [
            {
                **compose_validator_fields(validator_id),
                "deploymentUid": new_compose_inventory_uid(),
                "receiverPods": [{
                    "podUid": new_compose_inventory_uid(),
                    "podIp": receiver_ip,
                    "leafSpkiSha256": receiver_pins[validator_id],
                }],
            }
            for validator_id, receiver_ip in (
                ("account-service", ACCOUNT_RECEIVER_IP),
                ("game-session-service", args.validator_ip),
            )
        ],
    }
    inventory["bindingDigest"] = sha256_hex(canonical_json(inventory))
    # AccountJwtValidatorInventoryBinding reads one fixed path beside the API binding.
    (api / "validator-inventory.json").write_text(json.dumps(inventory, indent=2) + "\n")

    keyrings = out / "keyrings"
    for name in ("request-digest", "response-envelope"):
        (keyrings / name).mkdir(parents=True, exist_ok=True)
    key = lambda: b64url_raw(secrets.token_bytes(32))
    retained_until = (int(time.time()) + 30 * 24 * 3600) * 1000
    write_private_fixture(keyrings / "request-digest" / "keyring",
        "firemud-account-credential-request-digest-keyring-v1\n"
        f"active compose-1 {retained_until} {key()}\n"
    )
    write_private_fixture(keyrings / "response-envelope" / "keyring",
        "firemud-account-response-envelope-keyring-v1\n" f"active compose-1 {key()}\n"
    )

    # Pre-v1 waiver: the World runtime installation inventory the run-owned fixture freezes its
    # launch owners against (PreV1ComposeRuntimeInstallationSource reads it read-only).
    world = create_world_inventory_directory(out, args.compose_bind_mounts)
    inventory_path = world / "inventory.json"
    if inventory_path.exists():
        inventory_path.unlink()
    inventory_path.write_bytes(world_inventory_bytes())
    os.chmod(inventory_path, 0o444)
    # The non-root World container must traverse this read-only bind mount under any host umask.
    os.chmod(world, 0o755)

    publish_fixture_identity(out, identity)


if __name__ == "__main__":
    main()
