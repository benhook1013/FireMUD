#!/usr/bin/env python3
"""Pre-v1 stand-in for Account's interim mounted-key JWT signer materializer.

Compose smoke only; signer custody and readiness remain to be qualified. It polls Account's
AccountJwtSignerMaterializationService over mTLS as spiffe://firemud/ns/dev/sa/account-jwt-materializer
and keeps a directory standing in for the private Kubernetes Secret that Account mounts at
/var/run/secrets/firemud/jwt. The "Secret" uid and resourceVersion live in that directory's
state file. A deployed materializer writing a real Secret is owed before v1.

Requires grpcio, grpcio-tools and cryptography. Stubs are generated from --protos at start.
"""

import argparse
import base64
import hashlib
import importlib
import json
import os
import re
import signal
import stat
import subprocess
import sys
import tempfile
import time
import uuid

SCHEMA_VERSION = 1
PROTO = "account/v1/jwt_signer_materialization.proto"
PHASE_OBSERVE = 1
PHASE_GENERATE = 2
PHASE_RECORDED = 3
STAGING_DIRECTORY = ".standin-staging"
STAGING_NAME = re.compile(r"write-[0-9a-f]{32}")
PRIVATE_BUNDLE_FIELDS = {
    "version", "environmentId", "clusterId", "namespace", "operationId",
    "generation", "kid", "algorithm", "privateKeyPkcs8", "publicKeyFingerprint",
}


def b64url(data):
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def unsigned(value):
    return value.to_bytes((value.bit_length() + 7) // 8 or 1, "big")


def load_stubs(protos, out_dir):
    subprocess.run(
        [sys.executable, "-m", "grpc_tools.protoc", f"-I{protos}", f"--python_out={out_dir}",
         f"--grpc_python_out={out_dir}", os.path.join(protos, PROTO)],
        check=True,
    )
    sys.path.insert(0, out_dir)
    return (
        importlib.import_module("account.v1.jwt_signer_materialization_pb2"),
        importlib.import_module("account.v1.jwt_signer_materialization_pb2_grpc"),
    )


class SecretDir:
    """Directory standing in for the private Secret; one key file per slot."""

    def __init__(self, path, reader_gid=None):
        self.path = path
        self.reader_gid = reader_gid
        if self.reader_gid is not None:
            self._restrict_retained_slots()
        self._clean_staging()
        self.state_file = os.path.join(path, ".standin-state.json")
        if os.path.exists(self.state_file):
            with open(self.state_file, encoding="utf-8") as handle:
                self.state = json.load(handle)
        else:
            self.state = {"uid": str(uuid.uuid4()), "resourceVersion": 1}
            self._save()

    @property
    def uid(self):
        return self.state["uid"]

    @property
    def resource_version(self):
        return str(self.state["resourceVersion"])

    def _save(self):
        self._replace(self.state_file, json.dumps(self.state).encode("utf-8"), 0o600)

    def _restrict_retained_slots(self):
        # Both containers mount this directory directly. Protect an existing
        # volume before loading state, including slots written by an older fixture.
        dir_fd = os.open(self.path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            if os.fstat(dir_fd).st_uid != os.geteuid():
                raise ValueError("retained signer directory is not owned by the materializer")
            os.fchown(dir_fd, -1, self.reader_gid)
            os.fchmod(dir_fd, 0o750)
            for name in ("pending.key", "current.key", "previous.key"):
                try:
                    slot_fd = os.open(
                        name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=dir_fd,
                    )
                except FileNotFoundError:
                    continue
                try:
                    attrs = os.fstat(slot_fd)
                    if (not stat.S_ISREG(attrs.st_mode) or attrs.st_nlink != 1
                            or attrs.st_uid != os.geteuid()):
                        raise ValueError("retained signer slot is not a private regular file")
                    os.fchown(slot_fd, -1, self.reader_gid)
                    os.fchmod(slot_fd, 0o440)
                finally:
                    os.close(slot_fd)
        finally:
            os.close(dir_fd)

    def _open_staging(self, *, create=False):
        parent = os.open(self.path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            root = os.fstat(parent)
            if root.st_uid != os.geteuid():
                raise ValueError("signer directory is not owned by the materializer")
            if create:
                try:
                    os.mkdir(STAGING_DIRECTORY, 0o700, dir_fd=parent)
                except FileExistsError:
                    pass
            staging = os.open(STAGING_DIRECTORY, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=parent)
            attrs = os.fstat(staging)
            if (attrs.st_uid != os.geteuid() or attrs.st_dev != root.st_dev
                    or stat.S_IMODE(attrs.st_mode) != 0o700):
                os.close(staging)
                raise ValueError("signer staging directory is not private and local")
            return staging
        finally:
            os.close(parent)

    def _clean_staging(self):
        staging = self._open_staging(create=True)
        try:
            names = os.listdir(staging)
            for name in names:
                attrs = os.stat(name, dir_fd=staging, follow_symlinks=False)
                if (not STAGING_NAME.fullmatch(name) or not stat.S_ISREG(attrs.st_mode)
                        or attrs.st_uid != os.geteuid() or attrs.st_nlink != 1):
                    raise ValueError("unrecognized signer staging artifact")
            # Verify every entry before removing any; ambiguity must stop startup.
            for name in names:
                os.unlink(name, dir_fd=staging)
            os.fsync(staging)
        finally:
            os.close(staging)
        self._sync_directory()

    def _replace(self, target, data, mode, group=None):
        staging = self._open_staging()
        name = f"write-{uuid.uuid4().hex}"
        try:
            fd = os.open(name, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600, dir_fd=staging)
            try:
                with os.fdopen(fd, "wb") as handle:
                    handle.write(data)
                    if group is not None:
                        os.fchown(handle.fileno(), -1, group)
                    os.fchmod(handle.fileno(), mode)
                    handle.flush()
                    os.fsync(handle.fileno())
                os.replace(name, target, src_dir_fd=staging)
            finally:
                try:
                    os.unlink(name, dir_fd=staging)
                except FileNotFoundError:
                    pass
            os.fsync(staging)
            self._sync_directory()
        finally:
            os.close(staging)

    def _sync_directory(self):
        fd = os.open(self.path, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)

    @staticmethod
    def fingerprint(data):
        return None if data is None else hashlib.sha256(data).hexdigest()

    def stage(self, method, report, slots, promoted_kid=None):
        if "pending_report" in self.state:
            raise ValueError("a materializer report is already staged")
        self.state["pending_report"] = {
            "method": method,
            "report": base64.b64encode(report.SerializeToString(deterministic=True)).decode("ascii"),
            "prior": int(report.expected_prior_resource_version),
            "observed": int(report.observed_resource_version),
            "slots": {
                name: {
                    "prior_sha256": self.fingerprint(self.read_slot(name)),
                    "result": None if data is None else base64.b64encode(data).decode("ascii"),
                }
                for name, data in slots.items()
            },
            "promoted_kid": promoted_kid,
        }
        self._save()

    def apply_staged_slots(self, staged):
        prior, observed = staged["prior"], staged["observed"]
        if observed != prior + 1 or int(self.resource_version) not in (prior, observed):
            raise ValueError("staged materializer version does not match the retained Secret")
        actions = []
        for name, transition in staged["slots"].items():
            if name not in ("current", "previous", "pending"):
                raise ValueError("invalid staged materializer slot")
            result = transition["result"]
            result = None if result is None else base64.b64decode(result, validate=True)
            actual = self.read_slot(name)
            if actual == result:
                continue
            if int(self.resource_version) != prior or self.fingerprint(actual) != transition["prior_sha256"]:
                raise ValueError("staged materializer slots do not match the retained Secret")
            actions.append((name, result))
        for name, result in actions:
            target = os.path.join(self.path, f"{name}.key")
            if result is None:
                os.unlink(target)
                self._sync_directory()
            else:
                self._replace(
                    target, result, 0o400 if self.reader_gid is None else 0o440,
                    group=self.reader_gid,
                )
        if int(self.resource_version) == prior:
            self.state["resourceVersion"] = observed
            self._save()

    def acknowledge(self, staged, response):
        if staged["promoted_kid"] is not None:
            self.state["acknowledged_signer"] = {
                "kid": staged["promoted_kid"],
                "operation_id": response.promotion_operation_id,
                "receipt_digest": response.public_receipt_digest,
                "current_sha256": self.fingerprint(self.read_slot("current")),
            }
        del self.state["pending_report"]
        self._save()

    def hold_report(self):
        if "pending_report" not in self.state:
            raise ValueError("no staged materializer report to hold")
        self.state["report_held"] = True
        self._save()

    def refresh_health(self, marker):
        witness = self.state.get("acknowledged_signer")
        pending_promotion = self.state.get("pending_report", {}).get("promoted_kid") is not None
        if (not self.state.get("report_held") and not pending_promotion
                and witness and witness["operation_id"]
                and witness["receipt_digest"] and witness["current_sha256"] is not None
                and self.fingerprint(self.read_slot("current")) == witness["current_sha256"]):
            # The healthcheck tests presence only, so publish even the marker atomically.
            fd, tmp = tempfile.mkstemp(dir=os.path.dirname(marker))
            try:
                with os.fdopen(fd, "w", encoding="utf-8") as handle:
                    handle.write(witness["kid"])
                os.replace(tmp, marker)
            finally:
                if os.path.exists(tmp):
                    os.unlink(tmp)
        elif os.path.exists(marker):
            os.unlink(marker)

    def read_slot(self, name):
        target = os.path.join(self.path, f"{name}.key")
        if not os.path.exists(target):
            return None
        with open(target, "rb") as handle:
            return handle.read()

    def slots(self):
        return sorted(
            name[: -len(".key")] for name in os.listdir(self.path) if name.endswith(".key")
        )


def rsa_jwk_components(numbers):
    n, e = b64url(unsigned(numbers.n)), b64url(unsigned(numbers.e))
    # Account fingerprints the canonical public JWK thumbprint members only.
    fingerprint = hashlib.sha256(
        ('{"e":"' + e + '","kty":"RSA","n":"' + n + '"}').encode("ascii")
    ).hexdigest()
    return n, e, fingerprint


def load_rsa_public_numbers(pkcs8):
    from cryptography.exceptions import UnsupportedAlgorithm
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import rsa

    try:
        key = serialization.load_der_private_key(pkcs8, password=None)
    except UnsupportedAlgorithm:
        raise ValueError("unsupported materializer private key") from None
    if not isinstance(key, rsa.RSAPrivateKey):
        raise TypeError("materializer private key is not RSA")
    if key.private_bytes(
        serialization.Encoding.DER,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ) != pkcs8:
        raise ValueError("materializer private key is not canonical PKCS8")
    numbers = key.public_key().public_numbers()
    if not 3072 <= numbers.n.bit_length() <= 16384 or numbers.n % 2 == 0 or numbers.e != 65537:
        raise ValueError("materializer RSA public key is outside Account policy")
    return numbers


def unique_bundle_object(pairs):
    bundle = dict(pairs)
    if len(bundle) != len(pairs):
        raise ValueError("duplicate materializer bundle field")
    return bundle


def verified_slot_identity(data, expected_scope, expected_operation_id=None):
    # Mirror AccountMountedJwtSignerBundle's schema and identity checks before slot mutation.
    if not data or len(data) > 64 * 1024:
        return None
    try:
        bundle = json.loads(data.decode("utf-8"), object_pairs_hook=unique_bundle_object)
        if (not isinstance(bundle, dict) or bundle.keys() != PRIVATE_BUNDLE_FIELDS
                or type(bundle["version"]) is not int or bundle["version"] != 1
                or bundle["algorithm"] != "RS256"):
            return None
        scope = tuple(bundle[name] for name in ("environmentId", "clusterId", "namespace"))
        if scope != expected_scope or any(
            not isinstance(value, str) or not value.strip()
            or len(value.encode("utf-16-le")) > 256
            or any(ord(character) < 32 or 127 <= ord(character) <= 159 for character in value)
            for value in scope
        ):
            return None
        operation = bundle["operationId"]
        if not isinstance(operation, str) or len(operation) != 36:
            return None
        operation_uuid = uuid.UUID(operation)
        if (str(operation_uuid) != operation or operation_uuid.version != 4
                or (expected_operation_id is not None and operation != expected_operation_id)):
            return None
        generation, kid, encoded = (
            bundle["generation"], bundle["kid"], bundle["privateKeyPkcs8"]
        )
        if (
            not isinstance(generation, str)
            or not re.fullmatch(r"[1-9][0-9]{0,63}", generation)
            or not isinstance(kid, str)
            or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", kid)
            or not isinstance(encoded, str)
            or not encoded
            or len(encoded) > 24 * 1024
        ):
            return None
        pkcs8 = base64.b64decode(
            encoded + "=" * (-len(encoded) % 4), altchars=b"-_", validate=True
        )
        if len(pkcs8) > 16 * 1024 or b64url(pkcs8) != encoded:
            return None
        _, _, fingerprint = rsa_jwk_components(load_rsa_public_numbers(pkcs8))
        if bundle.get("publicKeyFingerprint") != fingerprint:
            return None
    except (KeyError, ValueError, TypeError):
        return None
    return generation, kid, fingerprint


def generate_bundle(request):
    # State-only tooling and tests do not need the runtime key-generation dependencies.
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import rsa

    key = rsa.generate_private_key(public_exponent=65537, key_size=3072)
    n, e, fingerprint = rsa_jwk_components(key.public_key().public_numbers())
    pkcs8 = key.private_bytes(
        serialization.Encoding.DER,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )
    bundle = {
        "version": 1,
        "environmentId": request.environment_id,
        "clusterId": request.cluster_id,
        "namespace": request.namespace,
        "operationId": request.operation_id,
        "generation": request.target_generation,
        "kid": request.target_kid,
        "algorithm": "RS256",
        "privateKeyPkcs8": b64url(pkcs8),
        "publicKeyFingerprint": fingerprint,
    }
    # RFC 8785 canonical form: sorted keys, no whitespace, ASCII-only content here.
    jwk = json.dumps(
        {
            "alg": "RS256",
            "e": e,
            "key_ops": ["verify"],
            "kid": request.target_kid,
            "kty": "RSA",
            "n": n,
            "use": "sig",
        },
        sort_keys=True,
        separators=(",", ":"),
    )
    return json.dumps(bundle).encode("utf-8"), jwk


PROMOTED_MARKER = "/tmp/firemud-signer-promoted"
CALL_TIMEOUT_SECONDS = 30.0


class ReportRefused(Exception):
    """Account refused the exact immutable report; operator reconciliation is required."""


class GenerationPhaseUnavailable(Exception):
    """Account's ordinary generation endpoint did not expose a current phase."""


class NoPendingPromotion(Exception):
    """Account does not have an authorized promotion to dispatch."""


class TimedStub:
    """Bounds every Account call so a restarted Account cannot leave the stand-in waiting forever."""

    def __init__(self, stub, timeout, grpc):
        self._stub = stub
        self._timeout = timeout
        self._grpc = grpc

    def __getattr__(self, name):
        method = getattr(self._stub, name)

        def call(request):
            try:
                return method(request, timeout=self._timeout)
            except self._grpc.RpcError as failure:
                if (name == "GetCurrentGenerationRequest"
                        and failure.code() == self._grpc.StatusCode.FAILED_PRECONDITION
                        and failure.details()
                        == "No exact current Account JWT signer generation phase is available"):
                    raise GenerationPhaseUnavailable() from failure
                if (name == "GetCurrentPromotionRequest"
                        and failure.code() == self._grpc.StatusCode.NOT_FOUND
                        and failure.details() == "No Account-authorized signer promotion is pending"):
                    raise NoPendingPromotion() from failure
                # Account may retain the private receipt before its validator inventory
                # or protected bindings can be read. Retry only these exact promotion
                # read failures; other FAILED_PRECONDITION outcomes still need reconciliation.
                if (name == "RecordPrivatePromotionResult"
                        and failure.code() == self._grpc.StatusCode.FAILED_PRECONDITION
                        and failure.details() in (
                            "Account JWT signer bootstrap enrollment is quarantined: VALIDATOR_INVENTORY_UNAVAILABLE",
                            "Account JWT signer bootstrap enrollment is quarantined: PROTECTED_API_BINDING_UNAVAILABLE",
                            "Account JWT signer bootstrap enrollment is quarantined: PROTECTED_BINDING_UNAVAILABLE",
                        )):
                    raise
                if name in ("RecordGenerationResult", "RecordPrivatePromotionResult") and (
                    failure.code() in (self._grpc.StatusCode.ALREADY_EXISTS,
                                       self._grpc.StatusCode.FAILED_PRECONDITION)
                ):
                    raise ReportRefused() from None
                raise

        return call


def send_staged_report(pb, stub, secret, marker):
    staged = secret.state["pending_report"]
    method = staged["method"]
    if method == "RecordGenerationResult":
        request_type = pb.RecordGenerationResultRequest
    elif method == "RecordPrivatePromotionResult":
        request_type = pb.RecordPrivatePromotionResultRequest
    else:
        raise ValueError("unknown retained materializer report")
    report = request_type.FromString(base64.b64decode(staged["report"], validate=True))
    if (report.secret_uid != secret.uid
            or report.expected_prior_resource_version != str(staged["prior"])
            or report.observed_resource_version != str(staged["observed"])):
        raise ValueError("retained materializer report no longer matches the Secret")
    if method == "RecordPrivatePromotionResult" and os.path.exists(marker):
        os.unlink(marker)
    secret.apply_staged_slots(staged)
    try:
        response = getattr(stub, method)(report)
    except ReportRefused:
        # Account cannot confirm this operation. Keep its evidence and slots intact;
        # deciding whether to abandon it is not authority granted to the stand-in.
        secret.hold_report()
        secret.refresh_health(marker)
        print("materializer stand-in: retained report held for operator reconciliation",
              file=sys.stderr, flush=True)
        return False
    if method == "RecordGenerationResult":
        matched = (
            response.operation_id == report.operation_id
            and response.generation_request_digest == report.generation_request_digest
            and response.secret_uid == report.secret_uid
            and response.generation_receipt_digest
        )
    else:
        matched = (
            response.promotion_operation_id == report.promotion_operation_id
            and response.generation_operation_id == report.generation_operation_id
            and response.public_receipt_digest
        )
    if not matched or response.observed_resource_version != report.observed_resource_version:
        raise ValueError("Account did not acknowledge the exact retained materializer report")
    secret.acknowledge(staged, response)
    secret.refresh_health(marker)
    return True


def reconcile(pb, stub, secret, marker=PROMOTED_MARKER):
    if secret.state.get("report_held"):
        return False
    if "pending_report" in secret.state:
        return send_staged_report(pb, stub, secret, marker)
    try:
        generation = stub.GetCurrentGenerationRequest(
            pb.GetCurrentGenerationRequestRequest(schema_version=SCHEMA_VERSION)
        )
    except GenerationPhaseUnavailable:
        # PREPARED intentionally quarantines the ordinary generation read. Only the
        # independent Account promotion endpoint may reauthorize dispatch.
        generation = None
    if generation is not None and generation.phase == PHASE_OBSERVE:
        stub.RecordSecretObservation(
            pb.RecordSecretObservationRequest(
                schema_version=SCHEMA_VERSION,
                operation_id=generation.operation_id,
                operation_digest=generation.operation_digest,
                secret_uid=secret.uid,
                observed_resource_version=secret.resource_version,
            )
        )
        return True
    prior = secret.resource_version
    observed = str(int(prior) + 1)
    if generation is not None and generation.phase == PHASE_GENERATE:
        if (generation.secret_uid != secret.uid
                or generation.expected_secret_resource_version != prior):
            return False
        bundle, jwk = generate_bundle(generation)
        secret.stage(
            "RecordGenerationResult",
            pb.RecordGenerationResultRequest(
                schema_version=SCHEMA_VERSION,
                operation_id=generation.operation_id,
                generation_request_digest=generation.generation_request_digest,
                secret_uid=secret.uid,
                expected_prior_resource_version=prior,
                observed_resource_version=observed,
                public_jwk_json=jwk,
            ),
            {"pending": bundle},
        )
    else:
        if generation is not None and generation.phase != PHASE_RECORDED:
            return False
        try:
            promotion = stub.GetCurrentPromotionRequest(
                pb.GetCurrentPromotionRequestRequest(schema_version=SCHEMA_VERSION)
            )
        except NoPendingPromotion:
            return False
        if (not promotion.promotion_operation_id or promotion.expected_secret_uid != secret.uid
                or promotion.expected_secret_resource_version != prior):
            return False
        pending, current = secret.read_slot("pending"), secret.read_slot("current")
        if pending is None:
            return False
        scope = (promotion.environment_id, promotion.cluster_id, promotion.namespace)
        target_identity = verified_slot_identity(pending, scope, promotion.generation_operation_id)
        if target_identity != (
            promotion.target_generation,
            promotion.target_kid,
            promotion.target_public_key_fingerprint,
        ):
            return False
        previous_identity = None
        if promotion.expected_previous_kid:
            previous_identity = verified_slot_identity(current, scope)
            if previous_identity != (
                promotion.expected_previous_generation,
                promotion.expected_previous_kid,
                promotion.expected_previous_public_key_fingerprint,
            ):
                return False
        slots = {"current": pending, "previous": current, "pending": None}
        resulting_slots = set(secret.slots()) - slots.keys()
        resulting_slots.update(name for name, data in slots.items() if data is not None)
        expected_slots = {"current", "previous"} if previous_identity is not None else {"current"}
        if resulting_slots != expected_slots:
            return False
        previous = None
        if previous_identity is not None:
            previous = pb.PromotionPublicKeyIdentity(
                generation=previous_identity[0],
                kid=previous_identity[1],
                public_key_fingerprint=previous_identity[2],
            )
        secret.stage(
            "RecordPrivatePromotionResult",
            pb.RecordPrivatePromotionResultRequest(
                schema_version=SCHEMA_VERSION,
                promotion_operation_id=promotion.promotion_operation_id,
                promotion_request_digest=promotion.promotion_request_digest,
                generation_operation_id=promotion.generation_operation_id,
                generation_operation_digest=promotion.generation_operation_digest,
                secret_uid=secret.uid,
                expected_prior_resource_version=prior,
                observed_resource_version=observed,
                current=pb.PromotionPublicKeyIdentity(
                    generation=target_identity[0],
                    kid=target_identity[1],
                    public_key_fingerprint=target_identity[2],
                ),
                previous=previous,
                resulting_slots=sorted(resulting_slots),
            ),
            slots,
            promotion.target_kid,
        )
    return send_staged_report(pb, stub, secret, marker)


def main():
    import grpc

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--account", default="account-service:6565")
    parser.add_argument("--protos", required=True)
    parser.add_argument("--cert", required=True)
    parser.add_argument("--key", required=True)
    parser.add_argument("--ca", required=True)
    parser.add_argument("--server-name", default="account-service")
    parser.add_argument("--secret-dir", required=True)
    parser.add_argument("--interval", type=float, default=5.0)
    args = parser.parse_args()

    reader_gid = os.environ.get("FIREMUD_PRE_V1_SIGNER_READER_GID", "")
    if not re.fullmatch(r"[1-9][0-9]{0,8}", reader_gid):
        parser.error("Missing or invalid Compose signer reader group.")
    secret = SecretDir(args.secret_dir, reader_gid=int(reader_gid))
    secret.refresh_health(PROMOTED_MARKER)
    with tempfile.TemporaryDirectory(prefix="firemud-signer-stubs-") as out_dir:
        try:
            pb, pb_grpc = load_stubs(args.protos, out_dir)
            run_materializer(args, secret, pb, pb_grpc, grpc)
        finally:
            if out_dir in sys.path:
                sys.path.remove(out_dir)


def run_materializer(args, secret, pb, pb_grpc, grpc):
    with open(args.ca, "rb") as ca, open(args.key, "rb") as key, open(args.cert, "rb") as cert:
        credentials = grpc.ssl_channel_credentials(ca.read(), key.read(), cert.read())
    channel = grpc.secure_channel(
        args.account, credentials, options=[("grpc.ssl_target_name_override", args.server_name)]
    )
    stub = TimedStub(
        pb_grpc.AccountJwtSignerMaterializationServiceStub(channel), CALL_TIMEOUT_SECONDS, grpc
    )

    enrolled = False
    while True:
        try:
            secret.refresh_health(PROMOTED_MARKER)
            if secret.state.get("report_held"):
                time.sleep(args.interval)
                continue
            if not enrolled:
                stub.EnrollBootstrap(pb.EnrollBootstrapRequest(schema_version=SCHEMA_VERSION))
                enrolled = True
            if reconcile(pb, stub, secret):
                time.sleep(0.5)
                continue
        except grpc.RpcError as failure:
            print(f"materializer stand-in: {failure.code().name}: {failure.details()}", file=sys.stderr, flush=True)
        time.sleep(args.interval)



def stop_materializer(signum, _frame):
    raise SystemExit(128 + signum)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, stop_materializer)
    main()
