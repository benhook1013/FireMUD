"""Assemble the application stage for the retained, single-node Kind PLAY run."""

import json
import re
import runpy
import time
from base64 import b64decode, b64encode
from collections.abc import Mapping
from contextlib import contextmanager, suppress
from copy import deepcopy
from dataclasses import dataclass
from hashlib import sha256
from pathlib import Path
from uuid import UUID

import yaml
from kind_account_api_projection import (
    TOKEN_STAGE_ROOT,
    TRUST_ROOT,
    AccountApiProjectionStage,
    account_owned_stage_command,
    verify_account_api_projection_stage,
)
from kind_account_validator_inventory import require_installed_game_session_verifier_cache
from kind_application_manifest import (
    ANNOTATION_PREFIX,
    RECEIVER_IDENTITY_ENV,
    RECEIVER_MARKER,
    build_kind_manifest,
    fixture_profile_selector,
    incompatible_fixture_spring_profile,
    preserve_local_fixture_default,
)
from kind_catalog_output_readback import CatalogOutputReadback, captured_catalog_bindings
from kind_coordination_installation import coordination_backing, coordination_data_resources
from kind_coordination_tls import (
    PRIMARY_HOST,
    REPLICA_HOST,
    CoordinationTransport,
    receiver_coordination_prefix,
    receiver_coordination_reference,
)
from kind_first_open_lifecycle import (
    first_open_owner_families,
    read_committed_first_open,
    terminate_installed_first_open,
)
from kind_first_open_storage import require_first_open_game_session_storage, stage_first_open_game_session_storage
from kind_fixed_demo_observers import FixedDemoObserverInput, stage_fixed_demo_observers
from kind_login_coordination_hold import (
    HOLD_ENABLED,
    mount_coordination_owner,
    serve_coordination_during_play,
)
from kind_receiver_deployments import (
    ReceiverDeploymentInput,
    build_receiver_deployments,
    receiver_preserves_local_fixture_default,
)
from kind_serial_hold import serve_late_pinned_installation
from kind_shared_backing import CATALOG_OUTPUT_CLAIM, COORDINATION_HOLD_CLAIM
from kind_shared_backing import declarations as shared_backing_declarations
from kind_world_socket_backing import (
    CLAIM_NAME,
    SOCKET_NAME,
    WORLD_NAME,
    WORLD_SOCKET_PATH,
    with_world_socket_backing,
    world_socket_backing,
)

_CAPTURED_CATALOG_CONTRACTS = {
    "automation-scripting-service": "automation-runtime-family-catalog/v1",
    "entity-management-service": "entity-runtime-family-catalog/v1",
    "game-session-service": "game-session-runtime-family-catalog/v1",
    "social-groups-service": "social-runtime-family-catalog/v1",
    WORLD_NAME: "world-runtime-family-catalog/v1",
}
_DATA = {"postgres", "redis-coord", "redis-cache", "minio", "minio-setup"}
_RECEIVERS = {"account-service", "game-session-service"}
_FIRST_OPEN_CATALOG_OBSERVERS = {
    "automation-scripting-service", "entity-management-service", "social-groups-service",
}
_SIGNER_CAPABILITY_PATH = "/app/run-owned-initial-admission-capability.json"
_SIGNER_CAPABILITY_FILE = "initial-admission-capability.json"
_SIGNER_BOOT_OPT_IN = "FIREMUD_SMOKE_AUTHENTIC_SIGNER_READINESS_ENABLED"
_FIXTURE_WEBSOCKET_BINDING = "run-owned-fixture-websocket-binding"
_FIXTURE_WEBSOCKET_FILE = f"{_FIXTURE_WEBSOCKET_BINDING}.json"
_PUBLIC_JWKS_NAME = "jwt-jwks"
_PUBLIC_JWKS_PATH = "/var/run/secrets/firemud/jwks"
_SAFE_RUN_NAME = re.compile(r"[a-z0-9][a-z0-9-]{0,127}")
_SHA256 = re.compile(r"[0-9a-f]{64}")
_COMPOSE_ACCOUNT_MOUNTS = {TRUST_ROOT, "/pre-v1-fixtures/api-token", "/pre-v1/pre-v1-account-entrypoint.sh"}
_RETAINED_KINDS = {
    "Pod",
    "Service",
    "PersistentVolume",
    "PersistentVolumeClaim",
    "ConfigMap",
    "Secret",
    "ServiceAccount",
}


@dataclass(frozen=True)
class PreboundClaim:
    """Exact identities attested by the owner from fresh Bound PV/PVC readback."""

    volume_name: str
    volume_uid: str
    claim_uid: str
    node_uid: str


def installed_signer_environment(capability_bytes: bytes, account_leaf_spki_sha256: str) -> dict[str, dict[str, str]]:
    """Give the run owner the exact values to include in its independent receiver pins."""
    if type(capability_bytes) is not bytes or not 0 < len(capability_bytes) <= 16_384:
        raise ValueError("Installed signer readiness requires bounded owner-issued capability bytes")
    try:
        capability = json.loads(capability_bytes)
        run, project = capability["runId"], capability["composeProjectName"]
    except (ValueError, KeyError, TypeError) as exc:
        raise ValueError("Installed signer readiness capability is invalid") from exc
    if (
        capability.get("schema") != "firemud.run-owned-initial-admission-fixture.v1"
        or not all(type(value) is str and _SAFE_RUN_NAME.fullmatch(value) for value in (run, project))
        or type(account_leaf_spki_sha256) is not str
        or not _SHA256.fullmatch(account_leaf_spki_sha256)
    ):
        raise ValueError("Installed signer readiness requires the exact run and Account leaf")
    shared = {
        _SIGNER_BOOT_OPT_IN: "true",
        "FIREMUD_GRPC_WORKLOAD_NAMESPACE": "dev",
        "FIREMUD_PRE_V1_GATE_WAIVERS_ENABLED": "false",
        "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED": "true",
        "FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH": _SIGNER_CAPABILITY_PATH,
        "FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_SHA256": sha256(capability_bytes).hexdigest(),
        "FIREMUD_SMOKE_RUN_ID": run,
        "FIREMUD_SMOKE_COMPOSE_PROJECT_NAME": project,
    }
    return {
        "account-service": {**shared, "SPRING_PROFILES_ACTIVE": "local-fixture,installed-play-kind"},
        "game-session-service": {
            **shared,
            "SPRING_PROFILES_ACTIVE": "installed-play-kind",
            "FIREMUD_SMOKE_ACCOUNT_READINESS_LEAF_SPKI_SHA256": account_leaf_spki_sha256,
        },
    }


def installed_fixture_websocket_environment(client_leaf_sha256):
    """Give the owner the exact direct mTLS listener settings to include in its receiver pins."""
    if type(client_leaf_sha256) is not str or not _SHA256.fullmatch(client_leaf_sha256):
        raise ValueError("Installed fixture WebSocket requires its exact mTLS client leaf")
    return {
        "FIREMUD_GAMEPLAY_AUTHENTICATED_LISTENER_ENABLED": "true",
        "FIREMUD_GAMEPLAY_AUTHENTICATED_LISTENER_PORT": "8444",
        "FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256": client_leaf_sha256,
    }


def stage_installed_fixture_websocket(deployment, capability_bytes, client_leaf_sha256):
    """Mount the run-bound client fingerprint as a closed, immutable installation input."""
    expected = installed_fixture_websocket_environment(client_leaf_sha256)
    if type(capability_bytes) is not bytes or not 0 < len(capability_bytes) <= 16_384:
        raise ValueError("Installed fixture WebSocket requires bounded owner-issued capability bytes")
    capability = json.loads(capability_bytes)
    if (
        not isinstance(capability, dict)
        or deployment["metadata"].get("namespace") != "dev"
        or deployment["metadata"].get("name") != "game-session-service"
        or capability.get("schema") != "firemud.run-owned-initial-admission-fixture.v1"
        or any(
            not isinstance(value := capability.get(key), str) or not _SAFE_RUN_NAME.fullmatch(value)
            for key in ("runId", "composeProjectName")
        )
        or not isinstance(claim_digest := capability.get("claimDigest"), str)
        or not _SHA256.fullmatch(claim_digest)
    ):
        raise ValueError("Installed fixture WebSocket scope differs from the exact run capability")
    spec = deployment["spec"]["template"]["spec"]
    container, = spec["containers"]
    literals = {entry["name"]: entry["value"] for entry in container["env"] if "value" in entry}
    if (
        literals.get(_SIGNER_BOOT_OPT_IN) != "true"
        or literals.get("FIREMUD_PRE_V1_GATE_WAIVERS_ENABLED") != "false"
        or literals.get("FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_SHA256") != sha256(capability_bytes).hexdigest()
        or any(literals.get(name) != value for name, value in expected.items())
    ):
        raise ValueError("Installed fixture WebSocket requires exact protected receiver settings")
    mount = {
        "name": _FIXTURE_WEBSOCKET_BINDING, "mountPath": f"/app/{_FIXTURE_WEBSOCKET_FILE}",
        "readOnly": True, "subPath": _FIXTURE_WEBSOCKET_FILE,
    }
    if (
        any(entry["name"] == _FIXTURE_WEBSOCKET_BINDING for entry in spec["volumes"])
        or any(entry["mountPath"] == mount["mountPath"] for entry in container["volumeMounts"])
    ):
        raise ValueError("Installed fixture WebSocket binding collides with an authored mount")
    spec["volumes"].append({
        "name": _FIXTURE_WEBSOCKET_BINDING,
        "configMap": {"name": _FIXTURE_WEBSOCKET_BINDING, "defaultMode": 0o444},
    })
    container["volumeMounts"].append(mount)
    binding = {key: capability[key] for key in ("runId", "composeProjectName", "claimDigest")}
    binding["fixtureWebSocketCertificateSha256"] = client_leaf_sha256
    return {
        "apiVersion": "v1", "kind": "ConfigMap",
        "metadata": {"name": _FIXTURE_WEBSOCKET_BINDING, "namespace": "dev"},
        "immutable": True,
        "data": {_FIXTURE_WEBSOCKET_FILE: json.dumps(binding, sort_keys=True, separators=(",", ":"))},
    }


@dataclass(frozen=True)
class InstalledPlayManifest:
    retained_stages: tuple[bytes, ...]
    input_stage: bytes
    workload_stages: dict[str, bytes]
    catalog_capture_request_id: UUID | None = None
    late_config_maps: tuple[tuple[str, str], ...] = ()
    first_open_only: bool = False
    include_actor_placement: bool = False

    def rendered_bytes(self, applied_stages: tuple[bytes, ...], *, limit: int | None = None) -> bytes:
        """Retain exact stage bytes in actual apply order, including late owner inputs."""
        required = (self.input_stage, *self.workload_stages.values())
        if any(applied_stages.count(stage) != 1 for stage in required) or any(
            type(stage) is not bytes or not stage.startswith(b"---\n") or not stage.endswith(b"\n")
            for stage in applied_stages
        ):
            raise ValueError("Applied stream must contain each assembled input and workload stage exactly once")
        if limit is not None and (
            sum(map(len, self.retained_stages)) + sum(map(len, applied_stages)) > limit
        ):
            raise ValueError("rendered manifest too large")
        return b"".join((*self.retained_stages, *applied_stages))

    def sealing_bytes(self, applied_stages: tuple[bytes, ...], *, loader, limit: int) -> bytes:
        raw = self.rendered_bytes(applied_stages, limit=limit)
        assembled = (self.input_stage, *self.workload_stages.values())
        expected = set(self.late_config_maps)
        seen = set()
        receiver_positions = {
            receiver: applied_stages.index(stage)
            for receiver, stage in self.workload_stages.items()
            if receiver in _RECEIVERS
        }
        for position, stage in enumerate(applied_stages):
            if stage in assembled:
                continue
            for obj in yaml.load_all(stage, Loader=loader):
                if not isinstance(obj, dict) or (obj.get("apiVersion"), obj.get("kind")) != ("v1", "ConfigMap"):
                    raise ValueError("Only declared owner ConfigMaps may be added to the assembled stages")
                metadata = obj.get("metadata")
                if not isinstance(metadata, dict):
                    # This validates manifest content, not the type of a Python argument.
                    raise ValueError("Late owner ConfigMap requires an exact namespace and name")  # noqa: TRY004
                namespace, name = metadata.get("namespace"), metadata.get("name")
                if not isinstance(namespace, str) or not isinstance(name, str) or (namespace, name) not in expected:
                    raise ValueError("Late owner ConfigMap is outside the declared roster")
                if (namespace, name) in seen:
                    raise ValueError(f"Applied stream repeats required late ConfigMap {namespace}/{name}")
                receiver = "game-session-service" if name == RECEIVER_MARKER else "account-service"
                if receiver not in receiver_positions or position <= receiver_positions[receiver]:
                    raise ValueError(f"Late owner ConfigMap {namespace}/{name} must follow {receiver}")
                seen.add((namespace, name))
        if missing := expected - seen:
            names = ", ".join(f"{namespace}/{name}" for namespace, name in sorted(missing))
            raise ValueError(f"Applied stream is missing required late ConfigMap(s): {names}")
        return raw


@contextmanager
def _post_open_stage(stage):
    start = time.monotonic_ns()
    outcome = "raised"
    try:
        yield
        outcome = "returned"
    finally:
        elapsed_ms = (time.monotonic_ns() - start) // 1_000_000
        with suppress(OSError):
            print(f"Installed post-OPEN stage={stage} outcome={outcome} elapsed_ms={elapsed_ms}", flush=True)


def serve_installed_play_fixture(
    custody,
    manifest: InstalledPlayManifest,
    applied_stages: tuple[bytes, ...],
    declarations_bytes: bytes,
    *,
    socket_path: Path,
    operation_id: UUID,
    verify_installation,
    read_first_open_sql,
    read_first_open_sql_until=None,
    read_game_session_runtime_sql=None,
    held_login_storage: bool = False,
    positive_join_storage: bool = False,
    read_catalog_capture=None,
    after_terminal=None,
    coordination_endpoint=None,
    read_coordination_owner=None,
    coordination_exchange_seconds=20,
    post_open_seconds=None,
    termination_request_id=None,
    execute_owner_sql=None,
    placement_cleanup_result=None,
    before_publication=None,
):
    """Seal an exact applied installation and hold its World operation through terminal readback.

    The run owner verifies currentness and owns the independent read-only SQL transport.
    World and Game Session native owner records must both establish the same first OPEN.
    """
    if socket_path.name != SOCKET_NAME:
        raise ValueError("Invalid fixture installation socket")
    if not isinstance(operation_id, UUID) or operation_id.int == 0:
        raise ValueError("Installed PLAY requires a nonnil fixture operation")
    if manifest.include_actor_placement and not manifest.first_open_only:
        raise ValueError("Actor placement cleanup requires the restricted first-OPEN fixture")
    if held_login_storage and not manifest.first_open_only:
        raise ValueError("Held LOGIN storage readback requires first-OPEN mode")
    if positive_join_storage and not held_login_storage:
        raise ValueError("Positive JOIN storage requires the installed LOGIN storage boundary")
    if manifest.first_open_only and read_game_session_runtime_sql is None:
        raise ValueError("First OPEN requires readback from the installed Game Session runtime role")
    coordination_requested = coordination_endpoint is not None or read_coordination_owner is not None
    if coordination_requested and (
        coordination_endpoint is None or read_coordination_owner is None or after_terminal is None
    ):
        raise ValueError("Protected PLAY requires the live Coordination endpoint, owner and player checks")
    termination_requested = termination_request_id is not None or execute_owner_sql is not None
    if termination_requested and (
        not manifest.first_open_only or not isinstance(termination_request_id, UUID)
        or termination_request_id.int == 0 or termination_request_id == operation_id or execute_owner_sql is None
    ):
        raise ValueError("Fixture cleanup requires a distinct request and the restricted first-OPEN owners")

    inventory = _inventory_producer()
    if manifest.late_config_maps:
        raw = manifest.sealing_bytes(
            applied_stages, loader=inventory["ClosedLoader"], limit=inventory["MAX_MANIFEST_BYTES"],
        )
    else:
        if len(applied_stages) != 1 + len(manifest.workload_stages):
            raise ValueError("Only assembled stages may be sealed without declared late ConfigMaps")
        raw = manifest.rendered_bytes(applied_stages, limit=inventory["MAX_MANIFEST_BYTES"])
    artifact = inventory["produce"](raw, declarations_bytes)
    installation = json.loads(artifact)
    if installation["environment"] != "local-dev" or installation["namespace"] != "dev":
        raise ValueError("Invalid fixture installation scope")
    owners = [member for member in installation["members"] if member["ownership"] == "RUNTIME_OWNER"]
    if not owners or any(
        family["replacementClass"] == "UNRESOLVED" for owner in owners for family in owner["families"]
    ):
        raise ValueError("Fixture installation runtime owners are unresolved")
    if manifest.catalog_capture_request_id is not None:
        if read_catalog_capture is None:
            raise ValueError("Fixture installation requires readback of the installed owner catalogs")
        captured = read_catalog_capture()
        _verify_catalog_bindings(
            installation, manifest.catalog_capture_request_id, captured,
            first_open_only=manifest.first_open_only,
            include_actor_placement=manifest.include_actor_placement,
        )

    else:
        _verify_no_catalog_capture_binding(installation)
        captured = None
    digest = "sha256:" + sha256(artifact).hexdigest()

    def verify_current(artifact, path):
        if captured is not None and read_catalog_capture() != captured:
            raise ValueError("Installed fixture owner catalog publication changed")
        if manifest.first_open_only:
            if held_login_storage:
                require_first_open_game_session_storage(
                    read_game_session_runtime_sql, held_login=True, positive_join=positive_join_storage,
                )
            else:
                require_first_open_game_session_storage(read_game_session_runtime_sql)
        verify_installation(artifact, path)

    def verify_terminal():
        return read_committed_first_open(read_first_open_sql, operation_id, digest)

    def verify_terminal_until(deadline):
        return read_committed_first_open(
            lambda *args: read_first_open_sql_until(deadline, *args), operation_id, digest,
        )

    def check_players(terminal):
        if terminal[2] != "committed":
            raise ValueError("Protected PLAY requires an independently committed first OPEN")
        with _post_open_stage("coordination-setup"):
            protection = read_coordination_owner()
            hold = custody.bind_initial_login_coordination(
                coordination_endpoint, protection, read_coordination_owner,
            )
        with _post_open_stage("held-client-and-coordination"), serve_coordination_during_play(
            coordination_endpoint, hold, exchange_seconds=coordination_exchange_seconds,
        ):
            after_terminal(terminal)
        with _post_open_stage("post-client-custody"):
            custody.require_current()

    termination_result = None

    def complete(terminal):
        if coordination_requested:
            check_players(terminal)
        elif after_terminal is not None:
            after_terminal(terminal)

    def terminate_after_receiver(terminal):
        nonlocal termination_result
        if terminal[2] != "committed":
            raise ValueError("Fixture cleanup requires an independently committed first OPEN")
        with _post_open_stage("native-termination-after-receiver-join"):
            termination_result = terminate_installed_first_open(
                read_first_open_sql, execute_owner_sql, custody.require_current,
                operation_id=operation_id, digest=digest, termination_request_id=termination_request_id,
                placement_cleanup_result=placement_cleanup_result,
            )

    first_open = serve_late_pinned_installation(
        socket_path, custody, artifact,
        before_publication=before_publication,
        operation_id=str(operation_id),
        digest=digest,
        verify_installation=verify_current,
        verify_terminal=verify_terminal if read_first_open_sql_until is None else verify_terminal_until,
        terminal_deadline=read_first_open_sql_until is not None,
        # First OPEN runs separate, bounded World preparation and activation calls under this owner.
        total_seconds=180 if manifest.first_open_only else 120,
        idle_seconds=15 if manifest.first_open_only else 5,
        post_open_seconds=post_open_seconds,
        after_terminal=complete if coordination_requested or after_terminal is not None or termination_requested else None,
        after_receiver=terminate_after_receiver if termination_requested else None,
    )
    return termination_result if termination_requested else first_open


def build_installed_play_manifest(
    *,
    namespace: str,
    node: str,
    node_uid: str,
    rendered: dict,
    mapping: dict,
    inputs: dict,
    repo_root: str,
    run_root: str,
    retained_stages: tuple[bytes, ...],
    prebound_claims: Mapping[str, PreboundClaim],
    receiver_inputs: dict[str, ReceiverDeploymentInput],
    account_stage: AccountApiProjectionStage,
    catalog_capture_request_id: UUID | None = None,
    world_socket_owner_uid: int | None = None,
    catalog_writer_uid: int | None = None,
    signer_capability: bytes | None = None,
    account_leaf_spki_sha256: str | None = None,
    account_signer_reader_gid: int | None = None,
    fixed_demo_observers: Mapping[str, FixedDemoObserverInput] | None = None,
    coordination_socket_owner_uid: int | None = None,
    coordination_transport: CoordinationTransport | None = None,
    first_open_only: bool = False,
    first_open_db_password: bytes | None = None,
    fixture_websocket_client_sha256: str | None = None,
) -> InstalledPlayManifest:
    """Render only the uninstalled objects while retaining the full installed workload roster.

    Retained stages are the original applied documents for node-local backing and
    the authored data workloads. Claim witnesses come from the run owner after
    verifying live binding and directory custody. Later trust and receiver
    markers are separately applied by the owner after pinned Pod observation.
    """
    if (
        namespace != "dev"
        or type(account_stage) is not AccountApiProjectionStage
        or (account_stage.namespace, account_stage.pod_name) != (namespace, "account-service")
    ):
        raise ValueError("Installed PLAY requires the exact isolated dev Account stage")
    retained = _index_retained(namespace, retained_stages, coordination_transport is not None)
    if ("ServiceAccount", account_stage.service_account) not in retained:
        raise ValueError("Account staging requires its exact ServiceAccount in the already-applied retained stages")
    _verify_claim_witnesses(retained, node, node_uid, prebound_claims)
    for expected in world_socket_backing(namespace, node, enabled=True):
        if retained.get((expected["kind"], expected["metadata"]["name"])) != expected:
            raise ValueError("World requires its exact retained socket backing declaration")
    if (world_socket_owner_uid is not None
            and (type(world_socket_owner_uid) is not int or not 0 < world_socket_owner_uid < 2**31)):
        raise ValueError("Installed World requires the retained nonroot socket owner UID")
    if catalog_capture_request_id is not None:
        if world_socket_owner_uid is None:
            raise ValueError("Installed World requires the retained nonroot socket owner UID")
        catalog_pv, catalog_claim = shared_backing_declarations(
            namespace, node, catalog_output=True,
        )[-1]
        for expected in (catalog_pv, catalog_claim):
            if retained.get((expected["kind"], expected["metadata"]["name"])) != expected:
                raise ValueError("Catalog capture requires its exact retained output backing")
    elif ("PersistentVolumeClaim", CATALOG_OUTPUT_CLAIM) in retained:
        raise ValueError("Unexpected catalog backing without a capture request")
    if coordination_socket_owner_uid is not None:
        for expected in shared_backing_declarations(namespace, node, coordination_hold=True)[-1]:
            if retained.get((expected["kind"], expected["metadata"]["name"])) != expected:
                raise ValueError("Coordination hold requires its exact retained socket backing")
    elif ("PersistentVolumeClaim", COORDINATION_HOLD_CLAIM) in retained:
        raise ValueError("Unexpected Coordination socket backing without its selected owner UID")
    if coordination_transport is not None:
        expected = [
            *coordination_data_resources(namespace, coordination_transport),
            *(resource for pair in coordination_backing(namespace, node) for resource in pair),
        ]
        if any(retained.get((obj["kind"], obj["metadata"]["name"])) != obj for obj in expected):
            raise ValueError("Protected Coordination requires the exact retained transport and distinct data backing")
    baseline = build_kind_manifest(
        namespace, rendered, mapping, inputs,
        repo_root=repo_root, run_root=run_root,
        enable_runtime_catalog_reads=catalog_capture_request_id is not None,
    )
    pods = {item["metadata"]["name"]: item for item in baseline if item["kind"] == "Pod"}
    baseline_data = _DATA
    if coordination_transport is not None:
        baseline_data = _DATA - {PRIMARY_HOST}
        if pods.pop(PRIMARY_HOST)["spec"]["containers"][0]["image"] != coordination_transport.image:
            raise ValueError("Installed Coordination differs from the pinned baseline image")
    for name in sorted(baseline_data):
        old = retained["Pod", name]["spec"]
        if _uses_catalog_output_claim(old):
            raise ValueError(f"{name} must not reference the exclusive Game Session catalog output claim")
        if _uses_world_socket_claim(old):
            raise ValueError(f"{name} must not reference the exclusive World socket claim")
        if any(kind == "PersistentVolumeClaim" and claim not in prebound_claims
               for kind, claim in _inputs_for(old)):
            raise ValueError(f"{name} retained storage requires an exact prebound claim witness")
        if any(kind in {"Secret", "ConfigMap"} and (kind, dependency) not in retained
               for kind, dependency in _inputs_for(old)):
            raise ValueError(f"{name} backing requires its inputs in the already-applied retained stages")
        expected = pods.pop(name)["spec"]["containers"][0]
        if (
            old["restartPolicy"] != "Never"
            or old["automountServiceAccountToken"] is not False
            or old.get("initContainers")
            or old.get("ephemeralContainers")
            or any("hostPath" in volume for volume in old.get("volumes", []))
            or [(c["name"], c["image"]) for c in old["containers"]] != [(name, expected["image"])]
        ):
            raise ValueError(f"{name} backing differs from the exact pinned workload image or shape")
    receiver_pods = {name: pods.pop(name) for name in sorted(_RECEIVERS)}
    marker = receiver_pods["game-session-service"]["metadata"]["annotations"].get(
        ANNOTATION_PREFIX + "receiver-address-marker"
    )
    if marker != RECEIVER_MARKER or ("ConfigMap", marker) in retained:
        raise ValueError("Game Session requires its authored, still-unpublished startup marker")
    if account_stage.trust_config_map == marker:
        raise ValueError("Account trust must not share the Game Session startup marker name")
    installed_signer = any(value is not None for value in (signer_capability, account_leaf_spki_sha256, account_signer_reader_gid))
    if catalog_capture_request_id is not None:
        source = receiver_inputs["game-session-service"].environment_source
        for obj in baseline:
            if obj["kind"] == "Secret" and obj["metadata"]["name"] == source:
                env = obj.get("stringData", {}) | {
                    key: b64decode(value, validate=True).decode("utf-8") for key, value in obj.get("data", {}).items()
                }
                if any(incompatible_fixture_spring_profile(key, value, installed_signer=installed_signer) for key, value in env.items()):
                    raise ValueError("Game Session catalog capture requires fixture-only Spring profiles")
                if not installed_signer:
                    _require_retained_fixture_active_profile(
                        env, receiver_inputs["game-session-service"].literal_env,
                    )
                if (
                    not installed_signer
                    and preserve_local_fixture_default(env)
                    and not receiver_preserves_local_fixture_default(receiver_inputs["game-session-service"].literal_env)
                ):
                    raise ValueError("Game Session catalog capture requires the authored local-fixture default in its pin")
    deployments = build_receiver_deployments(
        namespace, receiver_pods, receiver_inputs,
        catalog_capture_request_id=catalog_capture_request_id,
        first_open_only=first_open_only,
        catalog_writer_uid=catalog_writer_uid,
        installed_signer=installed_signer,
    )
    if coordination_socket_owner_uid is not None:
        mount_coordination_owner(deployments["game-session-service"], coordination_socket_owner_uid)
    elif any(
        entry["name"] == HOLD_ENABLED for entry in receiver_inputs["game-session-service"].literal_env
    ):
        raise ValueError("Coordination hold opt-in requires the retained socket backing")
    _stage_account(deployments["account-service"], account_stage)
    if installed_signer:
        if retained.get(("ConfigMap", _PUBLIC_JWKS_NAME)) != {
            "apiVersion": "v1",
            "kind": "ConfigMap",
            "metadata": {"name": _PUBLIC_JWKS_NAME, "namespace": namespace},
            "data": {"jwks.json": '{"keys":[]}'},
        }:
            raise ValueError("Installed signer requires the retained, empty public JWKS ConfigMap")
        _stage_installed_signer(
            deployments, baseline, signer_capability, account_leaf_spki_sha256, account_signer_reader_gid,
        )
        # The installed signer reads the real projected API trust and published JWKS.
        pods.pop("pre-v1-kube-api")
        baseline = [
            obj for obj in baseline
            if (obj["kind"], obj["metadata"]["name"]) != ("Service", "pre-v1-kube-api")
        ]
    elif any(
        entry["name"] == _SIGNER_BOOT_OPT_IN for pin in receiver_inputs.values() for entry in pin.literal_env
    ):
        raise ValueError("Signer readiness opt-in requires independent run and Account leaf pins")
    if first_open_only and fixed_demo_observers is None:
        raise ValueError("First OPEN requires the exact fixed Demo observer set")
    if fixed_demo_observers is not None:
        services = {obj["metadata"]["name"]: obj for obj in baseline if obj["kind"] == "Service"}
        observer_inputs = stage_fixed_demo_observers(
            pods, services, fixed_demo_observers, node, catalog_capture_request_id, include_entity=first_open_only,
        )
        baseline.extend(observer_inputs)
    credential_secrets = _stage_coordination_receivers(
        namespace, deployments, coordination_transport, coordination_socket_owner_uid, signer_capability,
    )
    if fixture_websocket_client_sha256 is not None:
        credential_secrets.append(stage_installed_fixture_websocket(
            deployments["game-session-service"], signer_capability, fixture_websocket_client_sha256,
        ))
    if first_open_only:
        if signer_capability is None or coordination_transport is None:
            raise ValueError("First OPEN requires the protected signer and Coordination installation")
        credential_secrets.append(
            stage_first_open_game_session_storage(deployments["game-session-service"], first_open_db_password),
        )
    elif first_open_db_password is not None:
        raise ValueError("Unexpected Game Session first-OPEN credential")
    verify_account_api_projection_stage(
        [
            *(retained["Pod", name] for name in sorted(_DATA)),
            *pods.values(),
            *[
                {"metadata": {"name": name, "namespace": namespace}, "spec": obj["spec"]["template"]["spec"]}
                for name, obj in deployments.items()
            ],
        ],
        stage=account_stage,
    )
    if ("ConfigMap", account_stage.trust_config_map) in retained:
        raise ValueError("Account trust must be issued after observing the receiver Pods")

    world = with_world_socket_backing(pods[WORLD_NAME], namespace, enabled=True)
    container = world["spec"]["containers"][0]
    if "command" in container or "args" in container:
        raise ValueError("World late registration requires the source-built entrypoint")
    if world_socket_owner_uid is not None:
        security = container["securityContext"]
        if world_socket_owner_uid != security.get("runAsUser", world_socket_owner_uid):
            raise ValueError("Declared World identity differs from its retained socket owner")
        security.update(runAsUser=world_socket_owner_uid, runAsNonRoot=True)
    world_input = next(
        (
            obj for obj in baseline
            if obj["kind"] == "Secret" and obj["metadata"]["name"] == inputs["environment"][WORLD_NAME]
        ),
        {},
    )
    _configure_world_late_pin(container, world_input)
    pods[WORLD_NAME] = world

    workloads = [*pods.values(), *deployments.values()]
    _verify_coordination_data_claim_owners(
        (*workloads, *(obj for (kind, _), obj in retained.items() if kind in {"Pod", "Deployment"})),
        transport_enabled=coordination_transport is not None,
    )
    for workload in (*workloads, *(obj for (kind, _), obj in retained.items() if kind == "Pod")):
        kind, name = workload["kind"], workload["metadata"]["name"]
        spec = workload["spec"]["template"]["spec"] if kind == "Deployment" else workload["spec"]
        expected_claims = (
            [{"claimName": COORDINATION_HOLD_CLAIM, "readOnly": True}]
            if coordination_socket_owner_uid is not None and (kind, name) == ("Deployment", "game-session-service")
            else []
        )
        claims = [
            volume["persistentVolumeClaim"] for volume in spec.get("volumes", [])
            if volume.get("persistentVolumeClaim", {}).get("claimName") == COORDINATION_HOLD_CLAIM
        ]
        if claims != expected_claims:
            raise ValueError("Only the staged Game Session Deployment may reference the read-only Coordination socket claim")
    used = set()
    for workload in workloads:
        spec = workload["spec"]
        if workload["kind"] == "Deployment":
            spec = spec["template"]["spec"]
        expects_catalog_output = (
            catalog_capture_request_id is not None
            and (workload["kind"], workload["metadata"]["name"]) == ("Deployment", "game-session-service")
        )
        if _uses_catalog_output_claim(spec) != expects_catalog_output:
            raise ValueError("Only the staged Game Session Deployment may reference the catalog output claim")
        if _uses_world_socket_claim(spec) != ((workload["kind"], workload["metadata"]["name"]) == ("Pod", WORLD_NAME)):
            raise ValueError("Only the exact World Pod may reference the World socket claim")
        used.update(_inputs_for(spec))
    if ("PersistentVolumeClaim", CLAIM_NAME) not in used or any(
        kind == "PersistentVolumeClaim" and name not in prebound_claims for kind, name in used
    ):
        raise ValueError("Application storage requires an exact prebound claim witness")

    inputs_to_apply = []
    for obj in [*baseline, *credential_secrets]:
        kind, name = obj["kind"], obj["metadata"]["name"]
        identity = kind, name
        if kind == "Pod" or (kind == "Service" and name in _DATA):
            continue
        if kind != "Service" and identity not in used:
            continue
        if identity in retained:
            if kind != "PersistentVolumeClaim" or retained[identity]["spec"] != obj["spec"]:
                raise ValueError(f"Application input collides with retained {kind}/{name}")
            continue
        if identity in {("ConfigMap", marker), ("ConfigMap", account_stage.trust_config_map)}:
            raise ValueError(f"{name} must be issued by the owner after Pod observation")
        inputs_to_apply.append(obj)

    authored = {(obj["kind"], obj["metadata"]["name"]) for obj in inputs_to_apply}
    if len(authored) != len(inputs_to_apply):
        raise ValueError("Application references duplicate input objects")
    supplied = authored | retained.keys()
    if used - supplied != {("ConfigMap", marker), ("ConfigMap", account_stage.trust_config_map)}:
        raise ValueError("Application references missing or unbound input objects")
    return InstalledPlayManifest(
        retained_stages,
        b"".join(_document(obj) for obj in inputs_to_apply),
        {obj["metadata"]["name"]: _document(obj) for obj in workloads},
        catalog_capture_request_id,
        first_open_only=first_open_only,
        late_config_maps=((namespace, marker), (namespace, account_stage.trust_config_map)),
    )


_CATALOG_CAPTURE_BINDING = "run-owned-runtime-family-catalog-capture"


def _verify_no_catalog_capture_binding(installation):
    if any(
        binding["name"] == _CATALOG_CAPTURE_BINDING
        for binding in installation["inputBindings"]["configurations"]
    ):
        raise ValueError("Installation catalog capture binding requires an applied capture request")


def _verify_catalog_bindings(
    installation, request_id, captured, *, first_open_only=False, include_actor_placement=False,
):
    if (
        type(captured) is not CatalogOutputReadback
        or captured.request_id != request_id
        or captured.digest != "sha256:" + sha256(captured.exact_bytes).hexdigest()
    ):
        raise ValueError("Installation catalog readback does not match the applied capture request")
    binding = {
        "name": _CATALOG_CAPTURE_BINDING,
        "version": str(request_id),
        "digest": captured.digest,
    }
    if binding not in installation["inputBindings"]["configurations"]:
        raise ValueError("Installation must bind the exact catalog publication")
    if first_open_only:
        sources = json.loads(captured.exact_bytes)["sources"]
        for workload, source in sources.items():
            members = [
                member for member in installation["members"]
                if member["workloadName"] == workload and member["containerName"] == workload
            ]
            if first_open_only and workload in _FIRST_OPEN_CATALOG_OBSERVERS:
                # A catalog-only process contributes evidence through the captured input.
                # Installed workload verification still has to exclude the corresponding writers.
                if len(members) != 1 or members[0]["ownership"] != "NO_INSTANCE_STATE":
                    raise ValueError(f"Installation must bind {workload} as a first-OPEN catalog observer")
                continue
            if len(members) != 1 or members[0]["ownership"] != "RUNTIME_OWNER" or not any(
                entry["epoch"] == str(source["catalogEpoch"]) and entry["digest"] == source["catalogDigest"]
                for entry in members[0]["catalogSources"]
            ):
                raise ValueError(f"Installation does not bind the installed {workload} catalog")
            if first_open_only:
                member = members[0]
                contract = "world-runtime-family-catalog/v1" if workload == WORLD_NAME else (
                    "game-session-runtime-family-catalog/v1"
                )
                matching_sources = [
                    entry["sourceId"] for entry in member["catalogSources"]
                    if entry["contract"] == contract
                    and entry["epoch"] == str(source["catalogEpoch"]) and entry["digest"] == source["catalogDigest"]
                ]
                if len(matching_sources) != 1 or sorted(member["families"], key=lambda family: family["familyId"]) != (
                    first_open_owner_families(
                        workload, matching_sources[0], include_actor_placement=include_actor_placement,
                    )
                ):
                    raise ValueError(f"Installation does not bind the {workload} first-OPEN cleanup contract")
        return
    for workload, binding in captured_catalog_bindings(captured).items():
        epoch, digest, captured_family_ids, _non_payload_ids, blocked_s3, resolved_owner_classes = binding
        owners = [
            member for member in installation["members"]
            if member["workloadName"] == workload and member["containerName"] == workload
            and member["ownership"] == "RUNTIME_OWNER"
        ]
        if len(owners) != 1:
            raise ValueError(f"Installation does not bind the installed {workload} catalog")
        member = owners[0]
        if member["ownerId"] != workload:
            raise ValueError(f"Installation does not bind the canonical {workload} owner")
        captured_source_ids = {
            entry["sourceId"]
            for entry in member["catalogSources"]
            if entry["epoch"] == str(epoch)
            and entry["digest"] == digest
            and entry["contract"] == _CAPTURED_CATALOG_CONTRACTS[workload]
        }
        if not captured_source_ids:
            raise ValueError(f"Installation does not bind the installed {workload} catalog")
        if any(family["catalogSourceId"] not in captured_source_ids for family in member["families"]):
            raise ValueError(f"Installation {workload} family refers to an uncaptured catalog source")
        if any(family["replacementClass"] == "UNRESOLVED" for family in member["families"]):
            raise ValueError("Fixture installation runtime owners are unresolved")
        if any(
            family["replacementClass"] == "S3" and family["familyId"] in blocked_s3
            for family in member["families"]
        ):
            raise ValueError(f"Installation {workload} S3 roster conflicts with its owner catalog")
        if any(
            family["familyId"] in resolved_owner_classes
            and family["replacementClass"] != resolved_owner_classes[family["familyId"]]
            for family in member["families"]
        ):
            raise ValueError(f"Installation {workload} family class conflicts with its owner catalog")
        # The original owner frames/digests retain non-payload records even
        # where those records are excluded from the replacement roster.
        declared_ids = [family["familyId"] for family in member["families"]]
        if len(declared_ids) != len(set(declared_ids)) or set(declared_ids) != captured_family_ids:
            raise ValueError(f"Installation {workload} families differ from the exact captured family inventory")
        if workload == WORLD_NAME and not any(
            {
                family["familyId"] for family in member["families"]
                if family["catalogSourceId"] == source_id and family.get("replacementClass") == "S3"
            } == captured_family_ids
            for source_id in captured_source_ids
        ):
            raise ValueError("Installation World S3 roster must be covered by one exact captured catalog source")


def _require_retained_fixture_active_profile(projected, literal_env):
    """Require the existing authored active fixture selector in the independent pin."""
    def active_selectors(entries):
        selected = {}
        for key, value in entries:
            selector = fixture_profile_selector(key, "active")
            if selector is None:
                # Keep ambiguous active-like spellings fail-closed; they cannot prove this pin.
                normalized = re.sub(r"[_.\[\]-]", "", key).upper()
                if re.fullmatch(r"SPRINGPROFILESACTIVE[0-9]*", normalized):
                    raise ValueError("Game Session catalog capture requires an effective active selector in its pin")
                continue
            if selector in selected:
                raise ValueError("Multiple fixture active-profile selectors")
            selected[selector] = value
        return selected

    authored = active_selectors(projected.items())
    if not authored:
        return
    pinned = active_selectors(
        (entry["name"], entry["value"])
        for entry in (literal_env if isinstance(literal_env, list) else ())
        if isinstance(entry, dict)
        and isinstance(entry.get("name"), str)
        and isinstance(entry.get("value"), str)
    )
    if pinned != authored:
        raise ValueError("Game Session catalog capture requires the authored active selector in its pin")



def installed_coordination_receiver_environment(transport):
    """Return only public TLS and durability settings, for the independent literal pins."""
    return {
        workload: {
            name: value
            for name, value in transport.client_env[workload].items()
            if name != receiver_coordination_reference(workload)["name"]
        }
        for workload in sorted(_RECEIVERS)
    }


def _stage_coordination_receivers(namespace, deployments, transport, hold_owner_uid, signer_capability):
    credential_secrets = []
    if transport is not None and (
        type(transport) is not CoordinationTransport or hold_owner_uid is None or signer_capability is None
    ):
        raise ValueError("Protected Coordination requires the exact retained hold and signer inputs")
    expected = {} if transport is None else installed_coordination_receiver_environment(transport)
    for workload, deployment in deployments.items():
        (container,) = deployment["spec"]["template"]["spec"]["containers"]
        prefix = receiver_coordination_prefix(workload)
        ca_prefix = prefix + "INSTALLED_CA_"
        literal = {
            entry["name"]: entry["value"]
            for entry in container["env"] if "value" in entry and entry["name"].startswith(prefix)
        }
        if transport is None:
            if any(name.startswith(ca_prefix) for name in literal):
                raise ValueError("Coordination CA requires the pinned protected transport")
            continue
        if (literal != expected[workload]
                or literal.get(ca_prefix + "SHA256") != transport.ca_sha256
                or literal.get(ca_prefix + "PEM_BASE64") != b64encode(transport.redis_files["ca.crt"]).decode("ascii")
                or sha256(transport.redis_files["ca.crt"]).hexdigest() != transport.ca_sha256):
            raise ValueError(f"{workload} lacks its exact pinned Coordination TLS and durability settings")
        ref = receiver_coordination_reference(workload)
        container["env"].append(ref)
        credential_secrets.append({
            "apiVersion": "v1",
            "kind": "Secret",
            "metadata": {"name": ref["valueFrom"]["secretKeyRef"]["name"], "namespace": namespace},
            "type": "Opaque",
            "immutable": True,
            "data": {"uri": b64encode(transport.client_env[workload][ref["name"]].encode()).decode("ascii")},
        })
    return credential_secrets


def _configure_world_late_pin(container, environment):
    text = environment.get("stringData", {})
    encoded = environment.get("data", {})
    flag = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED"
    environment_keys = text.keys() | encoded.keys()
    if (
        flag in text and flag in encoded
        or (text.get(flag) != "true" and (flag not in encoded or b64decode(encoded[flag], validate=True) != b"true"))
    ):
        raise ValueError("World late registration requires the explicitly enabled protected fixture")
    if any(
        re.sub(r"[_.\[\]-]", "", key).upper().startswith("FIREMUDWORLDKINDINSTALLATION")
        for key in environment_keys
    ):
        raise ValueError("World late registration settings collide with an installation input")
    projected = text | {
        key: b64decode(value, validate=True).decode("utf-8") for key, value in encoded.items()
    }
    if any(incompatible_fixture_spring_profile(key, value) for key, value in projected.items()):
        raise ValueError("World late registration requires fixture-only Spring profiles")
    if container.get("env"):
        (authored,) = container["env"]
        configuration = json.loads(authored["value"])
        configuration["spring"]["profiles"]["include"].append("run-owned-kind-world-installation")
    else:
        include = "run-owned-kind-world-installation"
        if preserve_local_fixture_default(projected):
            include = [include, "local-fixture"]
        configuration = {
            "spring": {"profiles": {"include": include}},
            "firemud": {"grpc": {"workload-namespace": "dev"}},
        }
    configuration["firemud"]["world"] = {"kind-installation": {"socket": WORLD_SOCKET_PATH, "late-pin": True}}
    container["env"] = [{"name": "SPRING_APPLICATION_JSON", "value": json.dumps(configuration, sort_keys=True)}]


def _document(obj):
    return b"---\n" + json.dumps(obj, sort_keys=True).encode() + b"\n"


def _inventory_producer():
    producer = Path(__file__).resolve().parents[2] / "deploy" / "runtime-installation-inventory.py"
    return runpy.run_path(str(producer))


def _index_retained(namespace, stages, protected_coordination):
    if (
        type(stages) is not tuple
        or not stages
        or any(
            type(stage) is not bytes or not stage.startswith(b"---\n") or not stage.endswith(b"\n") for stage in stages
        )
    ):
        raise ValueError("Original explicit retained-stage bytes are required")
    inventory = _inventory_producer()
    if sum(map(len, stages)) > inventory["MAX_MANIFEST_BYTES"]:
        raise ValueError("retained manifest too large")
    objects = {}
    for stage in stages:
        for obj in yaml.load_all(stage, Loader=inventory["ClosedLoader"]):
            kind, metadata = obj["kind"], obj["metadata"]
            identity = kind, metadata["name"]
            expected_namespace = None if kind == "PersistentVolume" else namespace
            if (
                obj["apiVersion"] != "v1"
                or kind not in _RETAINED_KINDS
                or metadata.get("namespace") != expected_namespace
                or identity in objects
            ):
                raise ValueError("Unexpected or duplicate retained-stage object")
            objects[identity] = obj
    required_pods = _DATA | ({REPLICA_HOST} if protected_coordination else set())
    if {name for kind, name in objects if kind == "Pod"} != required_pods or {
        name for kind, name in objects if kind == "Service"
    } != _DATA - {"minio-setup"}:
        raise ValueError("Retained data stage requires the exact backing workload roster")
    return objects


def _verify_claim_witnesses(objects, node, node_uid, witnesses):
    claims = {name for kind, name in objects if kind == "PersistentVolumeClaim"}
    pvs = {name for kind, name in objects if kind == "PersistentVolume"}
    if (
        not node
        or not node_uid
        or claims != witnesses.keys()
        or pvs != {pin.volume_name for pin in witnesses.values()}
        or len(claims) != len(pvs)
    ):
        raise ValueError("Retained storage requires a complete, non-aliased prebound witness roster")
    identities = {node_uid}
    declared_paths = set()
    for name, pin in witnesses.items():
        if (
            type(pin) is not PreboundClaim
            or pin.node_uid != node_uid
            or not pin.volume_uid
            or not pin.claim_uid
            or pin.volume_uid == pin.claim_uid
            or pin.volume_uid in identities
            or pin.claim_uid in identities
        ):
            raise ValueError(f"{name} requires independent claim and volume identities for the held node")
        identities.update((pin.volume_uid, pin.claim_uid))
        claim = objects["PersistentVolumeClaim", name]
        pv = objects["PersistentVolume", pin.volume_name]
        local_path = pv["spec"].get("local", {}).get("path")
        expected_affinity = {
            "required": {
                "nodeSelectorTerms": [
                    {"matchExpressions": [{"key": "kubernetes.io/hostname", "operator": "In", "values": [node]}]}
                ]
            }
        }
        if (
            claim["spec"].get("volumeName") != pin.volume_name
            or pv["spec"].get("claimRef") != {"namespace": claim["metadata"]["namespace"], "name": name}
            or pv["spec"].get("nodeAffinity") != expected_affinity
            or not local_path
        ):
            raise ValueError(f"{name} does not match the retained static-volume declaration")
        if local_path in declared_paths:
            raise ValueError("Retained claims must not share a declared local volume path")
        declared_paths.add(local_path)


def _stage_account(deployment, stage):
    spec = deployment["spec"]["template"]["spec"]
    container = spec["containers"][0]
    mounts = container["volumeMounts"]
    obsolete = {mount["name"] for mount in mounts if mount["mountPath"] in _COMPOSE_ACCOUNT_MOUNTS}
    if (
        {mount["mountPath"] for mount in mounts if mount["name"] in obsolete} != _COMPOSE_ACCOUNT_MOUNTS
        or len(obsolete) != len(_COMPOSE_ACCOUNT_MOUNTS)
        or container.get("command") != ["/bin/bash", "/pre-v1/pre-v1-account-entrypoint.sh"]
        or container.get("args")
        or spec.get("serviceAccountName")
        or container.get("securityContext", {}).get("runAsUser") != 0
    ):
        raise ValueError("Account staging requires the exact authored launcher and fixture mount layout")
    spec["serviceAccountName"] = stage.service_account
    container["command"] = account_owned_stage_command()
    container["volumeMounts"] = [
        *[mount for mount in mounts if mount["name"] not in obsolete],
        {"name": stage.token_volume, "mountPath": TOKEN_STAGE_ROOT, "readOnly": True},
        {"name": stage.trust_volume, "mountPath": TRUST_ROOT, "readOnly": True},
    ]
    spec["volumes"] = [
        *[volume for volume in spec["volumes"] if volume["name"] not in obsolete],
        {
            "name": stage.token_volume,
            "projected": {
                "defaultMode": 0o440,
                "sources": [
                    {
                        "serviceAccountToken": {
                            "audience": stage.audience,
                            "expirationSeconds": stage.expiration_seconds,
                            "path": "token",
                        }
                    },
                ],
            },
        },
        {
            "name": stage.trust_volume,
            "configMap": {
                "name": stage.trust_config_map,
                "defaultMode": 0o440,
                "optional": True,
            },
        },
    ]


def _stage_installed_signer(deployments, baseline, capability_bytes, account_leaf_spki_sha256, reader_gid):
    expected = installed_signer_environment(capability_bytes, account_leaf_spki_sha256)
    account = deployments["account-service"]["spec"]["template"]["spec"]
    game_session = deployments["game-session-service"]["spec"]["template"]["spec"]
    if type(reader_gid) is not int or not 0 < reader_gid < 2**31:
        raise ValueError("Installed signer requires the Account reader group from its built image")
    if not any(
        entry.get("name") == "FIREMUD_PRE_V1_SIGNER_READER_GID" and entry.get("value") == str(reader_gid)
        for entry in account["containers"][0]["env"]
    ):
        raise ValueError("Account signer reader group differs from the pinned launcher environment")
    security = account.setdefault("securityContext", {})
    if security.get("fsGroup", reader_gid) != reader_gid:
        raise ValueError("Account volume group differs from its built signer reader group")
    verifier_literal = next(
        entry["value"] for entry in game_session["containers"][0]["env"]
        if entry["name"] == "FIREMUD_JWT_VERIFIER_CONFIG"
    )
    require_installed_game_session_verifier_cache(verifier_literal)
    signer_mounts = [
        mount for mount in account["containers"][0]["volumeMounts"]
        if mount["mountPath"] == "/var/run/secrets/firemud/jwt"
    ]
    if len(signer_mounts) != 1 or signer_mounts[0].get("readOnly") is not True or signer_mounts[0].get("subPath"):
        raise ValueError("Account requires its exact read-only signer directory mount")
    signer_volumes = [volume for volume in account["volumes"] if volume["name"] == signer_mounts[0]["name"]]
    if len(signer_volumes) != 1 or not signer_volumes[0].get("persistentVolumeClaim", {}).get("claimName"):
        raise ValueError("Account signer directory requires its prebound claim")
    # Kubelet's local-volume ownership step uses PVC-source readOnly, not the container mount flag.
    signer_volumes[0]["persistentVolumeClaim"]["readOnly"] = True
    security["fsGroup"] = reader_gid
    for service, spec in (("account-service", account), ("game-session-service", game_session)):
        literals = {entry["name"]: entry["value"] for entry in spec["containers"][0]["env"] if "value" in entry}
        if any(literals.get(name) != value for name, value in expected[service].items()):
            raise ValueError(f"{service} requires the exact independent installed signer environment")
        _project_public_jwks(spec)

    mounts = [
        mount for mount in game_session["containers"][0]["volumeMounts"]
        if mount["mountPath"] == _SIGNER_CAPABILITY_PATH and mount.get("readOnly") is True
    ]
    if len(mounts) != 1 or not mounts[0].get("subPath"):
        raise ValueError("Installed signer requires the existing immutable Game Session capability file")
    mount = mounts[0]
    (volume,) = [vol for vol in game_session["volumes"] if vol["name"] == mount["name"]]
    if not _has_exact_signer_capability(volume, mount["subPath"], baseline, capability_bytes):
        raise ValueError("Installed signer capability mode or bytes differ from the owner's input")
    account_container = account["containers"][0]
    account_mounts = [
        item for item in account_container["volumeMounts"]
        if item["mountPath"] == _SIGNER_CAPABILITY_PATH
    ]
    account_volumes = [existing for existing in account["volumes"] if existing["name"] == volume["name"]]
    if account_mounts or account_volumes:
        if account_mounts != [mount] or len(account_volumes) != 1:
            raise ValueError("Installed signer capability collides with an existing Account volume")
        previous, = account_volumes
        if previous != volume:
            normalized = deepcopy(previous)
            _, selected, _ = _signer_capability_projection(normalized)
            item, = selected["items"]
            item["mode"] = 0o444
            if normalized != volume:
                raise ValueError("Installed signer capability collides with an existing Account volume")
            account["volumes"][account["volumes"].index(previous)] = normalized
    else:
        account_container["volumeMounts"].append(deepcopy(mount))
        account["volumes"].append(deepcopy(volume))
    account_container["env"] = deepcopy(RECEIVER_IDENTITY_ENV) + account_container["env"]


def _project_public_jwks(spec):
    mounts = spec["containers"][0]["volumeMounts"]
    volumes = spec["volumes"]
    (mount,) = [item for item in mounts if item["mountPath"] == _PUBLIC_JWKS_PATH]
    (previous,) = [volume for volume in volumes if volume["name"] == mount["name"]]
    if (
        mount != {"name": previous["name"], "mountPath": _PUBLIC_JWKS_PATH, "readOnly": True}
        or "persistentVolumeClaim" not in previous
    ):
        raise ValueError("Authentic signer requires the authored read-only public projection path")
    volumes[volumes.index(previous)] = {
        "name": previous["name"],
        "configMap": {"name": _PUBLIC_JWKS_NAME, "defaultMode": 0o444},
    }


def _signer_capability_projection(volume):
    projection = volume.get("projected")
    if projection:
        (source,) = projection["sources"]
        kind, selected = next(iter(source.items()))
    else:
        kind, selected = next((key, volume[key]) for key in ("configMap", "secret") if key in volume)
        projection = selected
    return kind, selected, projection


def _has_exact_signer_capability(volume, sub_path, baseline, capability_bytes):
    kind, selected, projection = _signer_capability_projection(volume)
    (item,) = selected["items"]
    if (
        item["path"] != sub_path
        or item["key"] != _SIGNER_CAPABILITY_FILE
        or item.get("mode", projection.get("defaultMode", 0o644)) != 0o444
    ):
        return False
    name = selected.get("name") or selected.get("secretName")
    (resource,) = [
        obj for obj in baseline if obj["metadata"]["name"] == name
        and obj["kind"] == ("Secret" if kind == "secret" else "ConfigMap")
    ]
    if resource.get("immutable") is not True:
        return False
    key = item["key"]
    if kind == "secret":
        data = (
            resource["stringData"][key].encode() if key in resource.get("stringData", {})
            else b64decode(resource.get("data", {}).get(key, ""), validate=True)
        )
    elif key in resource.get("binaryData", {}):
        data = b64decode(resource["binaryData"][key], validate=True)
    else:
        data = resource.get("data", {}).get(key, "").encode()
    return data == capability_bytes


def _uses_world_socket_claim(spec):
    return any(
        volume.get("persistentVolumeClaim", {}).get("claimName") == CLAIM_NAME
        for volume in spec.get("volumes", [])
    )


def _uses_catalog_output_claim(spec):
    return any(
        volume.get("persistentVolumeClaim", {}).get("claimName") == CATALOG_OUTPUT_CLAIM
        for volume in spec.get("volumes", [])
    )


def _verify_coordination_data_claim_owners(workloads, *, transport_enabled):
    if not transport_enabled:
        return
    expected = {f"{name}-data": ("Pod", name) for name in (PRIMARY_HOST, REPLICA_HOST)}
    seen = set()
    for workload in workloads:
        kind, name = workload["kind"], workload["metadata"]["name"]
        spec = workload["spec"]["template"]["spec"] if kind == "Deployment" else workload["spec"]
        for ref_kind, claim in _inputs_for(spec):
            if ref_kind != "PersistentVolumeClaim" or claim not in expected:
                continue
            if expected[claim] != (kind, name) or claim in seen:
                raise ValueError("Coordination data claims require one exact Redis Pod owner each")
            seen.add(claim)
    if seen != expected.keys():
        raise ValueError("Coordination data claims require one exact Redis Pod owner each")


def _inputs_for(spec):
    for env in spec["containers"][0].get("envFrom", []):
        refs = [
            (kind, env[key]["name"])
            for key, kind in (("secretRef", "Secret"), ("configMapRef", "ConfigMap"))
            if key in env
        ]
        if len(refs) != 1:
            raise ValueError("Expected exactly one environment input reference")
        yield refs[0]
    for env in spec["containers"][0].get("env", []):
        source = env.get("valueFrom", {})
        for key, kind in (("secretKeyRef", "Secret"), ("configMapKeyRef", "ConfigMap")):
            if key in source:
                yield kind, source[key]["name"]
    for volume in spec.get("volumes", []):
        for source in volume.get("projected", {}).get("sources", [volume]):
            for key, kind, field in (
                ("secret", "Secret", "name" if "projected" in volume else "secretName"),
                ("configMap", "ConfigMap", "name"),
                ("persistentVolumeClaim", "PersistentVolumeClaim", "claimName"),
            ):
                if key in source:
                    yield kind, source[key][field]
