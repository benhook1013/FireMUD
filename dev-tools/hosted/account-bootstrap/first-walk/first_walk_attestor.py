"""Sign Game Session's INITIAL Account barrier reads with this installation's own key.

It reuses Smoke's request handling. What differs is the schema, the key, the binding (derived from
the registration that World serves now) and the refusal of anything run-owned.
"""

import json
import os
import time
from base64 import b64encode
from contextlib import contextmanager
from pathlib import Path
from threading import Lock

import first_walk_layout as layout
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from first_walk_registration import ISSUER_LAYOUT, RedisReader, installed_scripts
from first_walk_wire import canonical, digest, exact_uuid
from kind_coordination_tls import REPLICA_HOST
from kind_initial_account_barrier_attestor import InstalledInitialAccountAttestor
from kind_initial_account_barrier_owner import _READ_CURRENT, decode_original_initial_account
from kind_login_coordination_hold import private_coordination_socket, serve_coordination_during_play
from kind_native_backing import require, write_private
from kind_play_check_window import PlayCheckWindow

_PREFIX = "firemud-playable-dev-initial-account-barrier-observation-"
_KEY_ID = "playable_dev_initial_account"
_PENDING_TRUST = "trust.pending"  # Left behind only by a run that was cut off.
_LIVE = "checked-live-against-world-registration"
_QUIET_SECONDS = 30  # No PLAY pauses this long between two answers: Account's lease lasts 15 seconds.
_STABLE = ("nodeUid", "pvUid", "pvcUid", "redisBuildId", "redisVersion")


def storage_digest(namespace_uid, members, *, issuer_layout=ISSUER_LAYOUT, scripts=None):
    """The stable name of this Coordination storage. It survives restarts, not other volumes or versions."""
    return digest(canonical({
        "schema": "firemud-first-walk-storage-incarnation/v1", "namespaceUid": namespace_uid,
        "layout": issuer_layout, **(scripts or installed_scripts()),
        **{member["role"]: {field: member[field] for field in _STABLE} for member in members},
    }))


def binding_of(cohort):
    """The same values Game Session derives from the registered cohort."""
    primary, replica = cohort["redis"]["redis-coord"], cohort["redis"][REPLICA_HOST]
    namespace_uid = cohort["scope"]["namespaceUid"]
    scripts = {name: cohort[name] for name in ("installedScript", "installedInitialScript")}
    return {
        "attestorBinding": "firemud-playable-dev-initial-account:" + namespace_uid,
        "acceptedAttestationDigest": storage_digest(
            namespace_uid, (primary, replica), issuer_layout=cohort["layout"], scripts=scripts),
        "targetDeploymentEvidence": {
            "deploymentIdentity": namespace_uid + "/redis-coord",
            "deploymentGeneration": _LIVE,
            "canonicalNodeSet": ["redis-coord-replica/" + replica["pvcUid"], "redis-coord/" + primary["pvcUid"]],
            "redisBuildIdentity": primary["redisVersion"] + "/" + primary["redisBuildId"],
            "luaScriptRegistryVersion": "first-walk-installed-scripts/v1",
            "luaScriptRegistryDigest": digest(canonical(scripts)),
            "startupState": "READY",
            "bootGeneration": _LIVE,
            "startupGeneration": _LIVE,
            "storageGeneration": "pv/" + primary["pvUid"],
            "aofGeneration": "observed-at-registration/pvc/" + primary["pvcUid"],
        },
        "coordOpsRoAclDigest": primary["coordOpsRoAclDigest"],
        "coordRedisConfigObservedDigest": primary["configDigest"],
    }


class FirstWalkInitialAccountAttestor(InstalledInitialAccountAttestor):
    request_schema = _PREFIX + "request/v1"
    response_schema = _PREFIX + "response/v1"

    def __init__(self, scope, grants, reads, *args, **options):
        self._grants = {exact_uuid(grant["accountId"]): grant for grant in grants}
        require(grants and len(self._grants) == len(grants), "INITIAL needs each player's account once")
        self._answered, self._reads, self._new_requests = {}, reads, False
        self._changing, self._last_answer = Lock(), 0.0
        super().__init__(scope, None, *args, **options)

    def _reply(self, challenge, stop_admission, mark):
        """Answer for the exact registered players only. Reads are serial.

        Each player has one INITIAL request, except in a window for new players: there a player who left may come
        back at any moment, and every request gets its own complete check.
        """
        account = challenge["owner"]["accountId"]
        require(account in self._grants, "INITIAL asks for an account that is not a registered player")
        with self._changing:
            self.actor_grant = self._grants[account]
            asked = account, challenge["owner"]["originalRequestId"] if self._new_requests else None
            self.original_request_id, self.answered_context, self.answered_generation = self._answered.get(
                asked, (None, None, None))
            reply = super()._reply(challenge, stop_admission, mark)
            self._answered[asked] = self.original_request_id, self.answered_context, self.answered_generation
            self._last_answer = time.monotonic()
            return reply

    @contextmanager
    def play(self, *, new_players=False):
        """Check everything when one PLAY starts and when it ends. Its answers in between reread only their own row.

        PLAY asks about six times within the 15 seconds of Account's lease, and one complete check takes over a second.
        With ``new_players`` each player may come with a new request, forgotten before anyone can ask in this window.
        """
        with self._changing:
            self._require_registered()
            self._new_requests = new_players
            if new_players:
                self._answered.clear()
                self._last_answer = time.monotonic()
            self.window.open()
        try:
            yield
            with self._changing:
                self.window.close(self._require_registered)
        finally:
            self.window.abandon()

    def keep_answering(self, stopped):
        """Answer whenever a player types PLAY, until ``stopped(seconds)``.

        Nobody announces a PLAY typed by hand, so one check window follows another. Each ends, with its complete
        check, once nobody has asked for a while. An answer that meets that moment waits for it. Its receipt covers
        one window only: a service that stays open for months would otherwise write an ever longer one.
        """
        while True:
            with self._changing:
                self.window = PlayCheckWindow(self.scope.folder)
            with self.play(new_players=True):
                while time.monotonic() - self._last_answer < _QUIET_SECONDS:
                    if stopped(1):
                        return

    def _require_registered(self):
        require(self.read_current_binding() == self.binding, "The registered installation changed")

    def trust_bytes(self):
        """Only the key is pinned, so a new registration needs no new trust file."""
        der = self.private_key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
        return canonical({
            "schema": _PREFIX + "trust/v1", "attestorKeyId": self.key_id,
            "attestorPublicKeySpkiBase64": b64encode(der).decode("ascii"),
        })

    def _read_sql_owner(self, request_id, seconds):
        grant = self.actor_grant
        variables = {"request": request_id, "account": grant["accountId"], "tenant": grant["tenantId"],
                     "namespace": grant["playableStateNamespaceId"]}
        lines = [f"\\set {name} '{exact_uuid(value)}'" for name, value in variables.items()]
        raw = self._reads("\n".join([*lines, f"\\set workload '{layout.NAMESPACE}'", _READ_CURRENT]), timeout=seconds)
        owner, target, _ = decode_original_initial_account(raw)
        require(target["workloadNamespace"] == layout.NAMESPACE, "INITIAL belongs to another namespace")
        return owner, target


def current_binding(cluster, keys, operators, retained):
    """The binding of the active registration, with its Redis processes proven to be the live ones."""
    latest = operators.read_registration()
    require(latest is not None and not latest["revoked"] and latest["digest"] == retained["digest"],
            "World serves another registration than the one this tool observed")
    cohort = json.loads(latest["artifact"])["issuerCohort"]
    require({name: cohort[name] for name in ("installedScript", "installedInitialScript")} == installed_scripts(),
            "The registered scripts are not the checked-out ones")
    for name in ("redis-coord", REPLICA_HOST):
        member = cohort["redis"][name]
        _, pod = cluster.pod_of(name)
        require(
            pod["metadata"]["uid"] == member["podUid"]
            and pod["status"]["containerStatuses"][0]["containerID"] == member["containerId"]
            and RedisReader(cluster, keys, name).info("server")["run_id"] == member["runId"],
            "Coordination Redis restarted after the registration",
        )
    return binding_of(cohort)


def _publish_trust(path, trust):
    """The final name only ever holds the whole file."""
    pending = path.with_name(_PENDING_TRUST)
    pending.unlink(missing_ok=True)
    write_private(pending, trust)
    pending.chmod(0o444)
    os.replace(pending, path)


def observer_folder(folder):
    return folder / "owner" / "initial-account"


@contextmanager
def serve_initial_account(cluster, keys, operators, journal, grants):
    """Answer for the granted players while the caller plays. The key and the trust file never change."""
    directory = observer_folder(cluster.folder)
    # This process holds the install lock, so a leftover socket or pin belongs to a dead run.
    for name in ("coordination.sock", "expected-digest"):
        (directory / name).unlink(missing_ok=True)
    with (
        cluster.kept_reads("game_session_service") as reads,
        private_coordination_socket(directory / "coordination.sock") as endpoint,
    ):
        attestor = FirstWalkInitialAccountAttestor(
            cluster, grants, reads, keys.attestor(), _KEY_ID,
            lambda: current_binding(cluster, keys, operators, journal.registration),
            endpoint.require_current, lambda *_target: None, require_local_current=endpoint.require_current,
            window=PlayCheckWindow(cluster.folder),
        )
        trust = attestor.trust_bytes()
        path = directory / "trust.json"
        if path.exists():
            require(path.read_bytes() == trust, "The retained INITIAL trust belongs to another key")
        else:
            _publish_trust(path, trust)
        endpoint.publish_digest(digest(trust))
        with serve_coordination_during_play(endpoint, attestor, exchange_seconds=10):
            yield attestor


def require_no_fixture_owner(folder):
    """A run-owned key or fence in this folder means somebody mixed Smoke into the installation."""
    directory = observer_folder(Path(folder))
    allowed = {"coordination.sock", "trust.json", "expected-digest", _PENDING_TRUST}
    require({entry.name for entry in directory.iterdir()} <= allowed, "The INITIAL owner folder holds foreign files")
    trust = directory / "trust.json"
    if trust.exists():
        require(b'"schema":"' + (_PREFIX + "trust/v1").encode() in trust.read_bytes()
                and _KEY_ID.encode() in trust.read_bytes(), "Run-owned fixture trust is refused")
