"""Answer installed INITIAL read challenges from held owners and actual Game Session SQL."""

import json
import os
import re
import socket
import struct
import sys
import time
from base64 import b64encode
from contextlib import contextmanager
from hashlib import sha256
from subprocess import TimeoutExpired

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from kind_initial_account_barrier_owner import (
    OpenSqlSession,
    read_installed_initial_account_receipt,
    read_original_initial_account_context,
)
from kind_login_coordination_hold import private_coordination_socket, serve_coordination_during_play
from kind_native_backing import require, run
from kind_serial_hold import parallel_current_reads

_REQUEST = "firemud-kind-initial-account-barrier-observation-request/v1"
_RESPONSE = "firemud-kind-initial-account-barrier-observation-response/v1"
_SIGNED = "firemud.gs.protected-initial-account-barrier-read/v1"
_TRUST = "firemud-kind-initial-account-barrier-observation-trust/v1"
_REGISTRY = "run-owned-initial-account-barrier-script-catalog/v1"
_SCRIPT_NAME = "game-session-account-admission-barrier-initial-open"
_SCRIPT_ID = "game-session.account-admission-barrier-initial-open.v1"
_MAX_REQUEST = 16 * 1024
_MAX_WINDOW_MILLIS = 10_000
_BINDING_FIELDS = {
    "attestorBinding", "acceptedAttestationDigest", "targetDeploymentEvidence",
    "coordOpsRoAclDigest", "coordRedisConfigObservedDigest",
}
_REQUEST_FIELDS = _BINDING_FIELDS | {
    "schema", "owner", "target", "observationNonce", "observationIssuedAtEpochMillis",
    "observationExpiresAtEpochMillis",
}


def _encode(document):
    return json.dumps(document, ensure_ascii=True, separators=(",", ":"), sort_keys=True).encode("ascii")


def _now_millis():
    return time.time_ns() // 1_000_000


def _registry_digest(repo):
    resources = repo / "services/game-session-service/src/main/resources"
    descriptor = (resources / "redis/scripts" / (_SCRIPT_NAME + ".json")).read_bytes()
    script_path = f"redis/lua/{_SCRIPT_NAME}.lua"
    script_hash = sha256((resources / script_path).read_bytes()).hexdigest()
    fields = json.loads(descriptor)
    require(fields["scriptId"] == _SCRIPT_ID and fields["resourcePath"] == script_path
            and fields["sha256"] == script_hash and fields["owner"] == "game-session-service"
            and fields["role"] == "COORDINATION" and fields["principal"] == "gamesession_coord_app"
            and len(fields["keys"]) == 1 and fields["keys"][0]["ownedPrefix"] == "session:game:account-admission:",
            "The installed INITIAL Redis source differs from the owned script registry")
    return "sha256:" + sha256(_encode({
        "version": _REGISTRY, "descriptor": sha256(descriptor).hexdigest(), "script": script_hash,
    })).hexdigest()


@contextmanager
def serve_installed_initial_account_observations(scope, actor_grant, backing, owner, repo, require_custody, *, window=None):
    """Publish a fresh trust pin solely from the current held installer, before serving reads."""
    from kind_live_coordination_owner import read_installed_issuer_deployment
    from kind_serial_hold import bind_post_open_owner_read

    require_custody()
    access = owner.require_initial_account_access
    require(access is not None and owner.protection.scope.run_id == scope.name,
            "INITIAL Account observation requires its own live Coordination permissions")
    registry = _registry_digest(repo)

    def read_current_binding():
        observation = read_installed_issuer_deployment(backing, owner, registry)
        target = observation.deployment_evidence(_REGISTRY)
        binding = {
            "attestorBinding": "firemud-kind-initial-account:" + scope.name,
            "targetDeploymentEvidence": target,
            "coordOpsRoAclDigest": observation.ops_acl_digest,
            "coordRedisConfigObservedDigest": observation.observed_config_digest,
        }
        binding["acceptedAttestationDigest"] = "sha256:" + sha256(_encode({
            "deployment": binding, "runId": scope.name, "namespaceUid": scope.namespace_uid,
            "durableProbeSha256": observation.durable_probe_digest,
        })).hexdigest()
        return binding

    directory = scope.root / "coordination-hold/initial-account"
    directory.mkdir(mode=0o700)
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    key_id = sha256(key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)).hexdigest()
    with OpenSqlSession() as sql, private_coordination_socket(directory / "coordination.sock") as endpoint:
        def require_current():
            endpoint.require_current()
            require_custody()

        attestor = InstalledInitialAccountAttestor(
            scope, actor_grant, key, key_id,
            bind_post_open_owner_read(read_current_binding),
            bind_post_open_owner_read(require_current),
            bind_post_open_owner_read(access),
            window=window, require_local_current=endpoint.require_current, query=bind_post_open_owner_read(sql),
        )
        trust = attestor.trust_bytes()
        flags = os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW
        with os.fdopen(os.open(directory / "trust.json", flags, 0o444), "wb") as manifest:
            manifest.write(trust)
            os.fchmod(manifest.fileno(), 0o444)
        endpoint.publish_digest("sha256:" + sha256(trust).hexdigest())
        require_current()
        with serve_coordination_during_play(
            endpoint, attestor, exchange_seconds=10, wait_for_owner_completion=True,
        ):
            yield attestor


class InstalledInitialAccountAttestor:
    """Accept only one scoped request at a time within the independent installer hold."""

    request_schema = _REQUEST
    response_schema = _RESPONSE

    def __init__(self, scope, actor_grant, private_key, key_id, read_current_binding, require_current,
                 require_initial_account_access, *, window=None, require_local_current=None, query=run):
        self.scope = scope
        self.actor_grant = actor_grant
        self.private_key = private_key
        self.key_id = key_id
        self.read_current_binding = read_current_binding
        self.require_current = require_current
        self.require_initial_account_access = require_initial_account_access
        self.window = window
        self.require_local_current = require_local_current or require_current
        self.query = query
        self.answered_context = None
        self.answered_generation = None
        self.original_request_id = None
        self.require_current()
        self.binding = self.read_current_binding()
        require(set(self.binding) == _BINDING_FIELDS, "The installed INITIAL binding is incomplete")
        self.require_current()

    def trust_bytes(self):
        der = self.private_key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
        require(self.key_id == sha256(der).hexdigest(), "INITIAL key id differs from the installed attestor key")
        return _encode({
            **self.binding, "schema": _TRUST, "attestorKeyId": self.key_id,
            "attestorPublicKeySpkiBase64": b64encode(der).decode("ascii"),
        })

    @property
    def uncertain(self):
        # Each response authenticates a point read; it grants no ownership lease.
        return False

    def read_installation_receipt(self, seconds):
        self.require_current()
        require(self.original_request_id is not None, "No verified INITIAL Account challenge was served")
        receipt = read_installed_initial_account_receipt(
            self.scope, self.original_request_id, self.actor_grant, seconds,
        )
        self.require_current()
        return receipt

    def serve(self, connection, *, idle_seconds, stop_admission):
        connection.settimeout(min(idle_seconds, _MAX_WINDOW_MILLIS / 1000))
        started = time.monotonic()
        phase = "PEER"
        phase_started = started
        phases = {}
        expires_at = None

        def mark(next_phase):
            nonlocal phase, phase_started
            now = time.monotonic()
            phases[phase] = phases.get(phase, 0) + int((now - phase_started) * 1000)
            phase = next_phase
            phase_started = now

        try:
            credentials = connection.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
            _, uid, _ = struct.unpack("3i", credentials)
            require(uid == os.getuid(), "The INITIAL observer peer is outside the installed owner")
            mark("REQUEST_FRAME")
            with connection.makefile("rb") as incoming:
                raw = incoming.readline(_MAX_REQUEST + 1)
            require(raw.endswith(b"\n") and len(raw) <= _MAX_REQUEST, "Invalid INITIAL observation frame")
            challenge = json.loads(raw)
            require(type(challenge) is dict and raw == _encode(challenge) + b"\n", "Invalid INITIAL challenge")
            expires_at = challenge.get("observationExpiresAtEpochMillis")
            reply = self._reply(challenge, stop_admission, mark)
            mark("RESPONSE_WRITE")
            connection.sendall(reply + b"\n")
            elapsed_ms = int((time.monotonic() - started) * 1000)
            print(f"Installed INITIAL Account attestor replied elapsed_ms={elapsed_ms}", flush=True)
            print("Installed INITIAL Account attestor phases_ms=" + ",".join(
                f"{name}:{elapsed}" for name, elapsed in phases.items()
            ), flush=True)
        except (OSError, ValueError, TypeError, KeyError, RuntimeError, TimeoutExpired):
            # Close without attestation and report only the fixed stage, never owner inputs.
            stopped = time.monotonic()
            elapsed_ms = int((stopped - started) * 1000)
            phase_ms = int((stopped - phase_started) * 1000)
            expired = type(expires_at) is int and _now_millis() >= expires_at
            print(f"Installed INITIAL Account attestor refused phase={phase} elapsed_ms={elapsed_ms} "
                  f"phase_ms={phase_ms} deadline_expired={expired}", file=sys.stderr, flush=True)

    def _read_sql_owner(self, request_id, seconds):
        return read_original_initial_account_context(
            self.scope, request_id, self.actor_grant, seconds, self.query)

    def _require_access(self, context):
        owner, target = context
        self.require_initial_account_access(
            target["tenantGameplayTag"], owner["accountId"], target["playableStateNamespaceId"],
        )

    def _require_complete_current(self, context):
        """Close a PLAY window by repeating every native check its replies relied on."""
        self.require_current()
        require(self.read_current_binding() == self.binding, "The held INITIAL deployment changed")
        self._require_access(context)
        self.require_current()

    def _reply(self, challenge, stop_admission, mark):
        mark("REQUEST_BINDING")
        require(set(challenge) == _REQUEST_FIELDS and challenge["schema"] == self.request_schema,
                "Invalid INITIAL observation request")
        require(re.fullmatch(r"[A-Za-z0-9_-]{43}", challenge["observationNonce"]), "Invalid INITIAL nonce")
        issued = challenge["observationIssuedAtEpochMillis"]
        expires = challenge["observationExpiresAtEpochMillis"]

        def remaining_seconds():
            now = _now_millis()
            require(issued <= now < expires and not stop_admission.is_set(), "Expired INITIAL challenge")
            return (expires - now) / 1000

        require(type(issued) is int and type(expires) is int and 0 < expires - issued <= _MAX_WINDOW_MILLIS,
                "Invalid INITIAL observation window")
        remaining_seconds()
        mark("INSTALLATION_CUSTODY")
        # A complete answer from an earlier PLAY does not qualify this window.
        generation = self.window.open_generation() if self.window is not None else None
        bracketed = (
            generation is not None and self.answered_context is not None
            and self.answered_generation == generation
        )
        # Outside a PLAY window the complete custody check runs once, beside the other owner reads
        # below. A second one here cost up to 2.5 seconds on a busy runner, and Game Session needs
        # two answers within one 10-second observation window.
        self.require_local_current()
        mark("REQUEST_BINDING")
        require({key: challenge[key] for key in _BINDING_FIELDS} == self.binding,
                "INITIAL challenge deployment differs from installer binding")
        request_id = challenge["owner"]["originalRequestId"]
        require(self.original_request_id in (None, request_id), "The installed INITIAL request changed")
        mark("INITIAL_SQL_OWNER")
        context = self._read_sql_owner(request_id, remaining_seconds())
        require(context == (challenge["owner"], challenge["target"]), "INITIAL challenge differs from actual SQL owner")
        if bracketed:
            require(context == self.answered_context, "The INITIAL Account SQL owner changed")
            self.window.require_open(generation=generation)
        else:
            mark("REDIS_OWNERS")
            # These observations are read-only, and the SQL reread follows all of their results.
            current = parallel_current_reads(
                deployment=self.read_current_binding, custody=self.require_current,
                permissions=lambda: self._require_access(context),
            )
            require(current["deployment"] == self.binding, "The held INITIAL deployment changed")
            mark("INITIAL_SQL_REREAD")
            require(
                self._read_sql_owner(request_id, remaining_seconds()) == context, "The INITIAL Account SQL owner changed")
        owner, target = context
        remaining_seconds()
        mark("SIGN_RESPONSE")
        payload = _encode({
            **self.binding, "schema": _SIGNED, "attestorKeyId": self.key_id,
            "observationNonce": challenge["observationNonce"], "observationIssuedAtEpochMillis": issued,
            "observationExpiresAtEpochMillis": expires, "observationObservedAtEpochMillis": _now_millis(),
            "owner": owner, "target": target,
        })
        signature = self.private_key.sign(payload, padding.PKCS1v15(), hashes.SHA256())
        remaining_seconds()
        require(len(payload) + len(signature) <= _MAX_REQUEST, "INITIAL observation exceeds its envelope")
        if generation is not None:
            # Register the exact checked context even if this is the only reply.
            # Never let an answer started in an earlier window qualify a new one.
            require(self.window.join(
                "initial-account", lambda: self._require_complete_current(context), generation=generation,
            ), "The PLAY check window changed during the INITIAL answer")
        self.original_request_id = request_id
        self.answered_context = context
        self.answered_generation = generation
        return _encode({
            "schema": self.response_schema, "keyId": self.key_id, "payloadBase64": b64encode(payload).decode("ascii"),
            "signatureBase64": b64encode(signature).decode("ascii"),
        })
