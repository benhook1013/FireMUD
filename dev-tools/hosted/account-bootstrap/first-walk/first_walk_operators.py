"""The owners' private operator calls, over mTLS on a loopback port-forward.

Every call is made once. A missing or uncertain reply raises ``OutcomeUnknown``; the caller reads the
owner back or repeats the *same* operation ID, which each of these owners defines as its exact retry.
"""

import json
import time
from uuid import uuid4

import first_walk_layout as layout
from first_walk_state import InterfaceMissing, OutcomeUnknown
from first_walk_wire import digest, exact_uuid, fields, message
from kind_native_backing import require

_ACCOUNT = "account.v1.DevHumanAuthoringOperatorService"
_WORLD = "world_management.v1.WorldFirstWalkInstallationOperatorService"
_LAUNCH = "game_session.v1.FirstWalkLaunchOperatorService"
# Only these prove that the owner refused before it changed anything.
_REFUSED = {"INVALID_ARGUMENT", "UNAUTHENTICATED", "PERMISSION_DENIED", "UNIMPLEMENTED"}
_REGISTRATION = {1: ("revision", int), 2: ("digest", str), 3: ("clusterUid", str), 4: ("namespaceUid", str),
                 5: ("generation", str)}
_STATE = {1: ("present", int), 2: ("registration", _REGISTRATION), 3: ("revoked", int), 4: ("artifact", bytes)}
CREATOR_EMAIL = "creator@playable-dev.invalid"
CREATOR_NAME = "firstwalkcreator"


class Refused(RuntimeError):
    """The owner answered and changed nothing."""

    def __init__(self, method, code):
        super().__init__(f"{method} was refused: {code}")
        self.code = code


def call(port, keys, method, request, *, timeout):
    """One unary call. gRPC's own transparent retries are off, so one call is one request."""
    import grpc

    credentials = grpc.ssl_channel_credentials(
        keys.read("workload-ca/ca.crt"), keys.read("operator/tls.key"), keys.read("operator/tls.crt"))
    options = (("grpc.enable_retries", 0), ("grpc.enable_http_proxy", 0),
               ("grpc.max_receive_message_length", 4 * 1024 * 1024))
    with grpc.secure_channel(f"localhost:{port}", credentials, options=options) as channel:
        try:
            grpc.channel_ready_future(channel).result(timeout=20)
        except grpc.FutureTimeoutError:
            raise Refused(method, "listener not reachable") from None
        send = channel.unary_unary(f"/{method}", request_serializer=bytes, response_deserializer=bytes)
        try:
            return send(request, timeout=timeout)
        except grpc.RpcError as failure:
            code = failure.code().name
        # The owner's text is not printed: it is not ours to vouch for.
        if code in _REFUSED:
            raise Refused(method, code)
        raise OutcomeUnknown(f"{method} ended with {code}; nothing was repeated")


class Operators:
    def __init__(self, cluster, keys, journal, *, send=call):
        self.cluster = cluster
        self.keys = keys
        self.journal = journal
        self._send = send

    def _call(self, service, method, request, *, timeout=60):
        with self.cluster.forward(service, layout.OPERATOR_PORTS[service]) as forward:
            return self._send(forward.port, self.keys, method, request, timeout=timeout)

    # World: the installation registration

    def _world(self, method, request):
        state = fields(self._call(layout.WORLD, f"{_WORLD}/{method}", request), _STATE)
        if not state.get("present"):
            return None
        identity = state["registration"]
        require(
            identity["clusterUid"] == self.cluster.cluster_uid and identity["namespaceUid"] == self.cluster.namespace_uid
            and identity["generation"] == layout.GENERATION and digest(state["artifact"]) == identity["digest"],
            "World holds a registration of another installation",
        )
        return {"revision": identity["revision"], "digest": identity["digest"], "revoked": bool(state.get("revoked")),
                "artifact": state["artifact"]}

    def read_registration(self, artifact_digest=""):
        return self._world("ReadFirstWalkInstallation", message((1, artifact_digest)) if artifact_digest else b"")

    def register(self, artifact):
        return self._world("RegisterFirstWalkInstallation", message((1, artifact)))

    def revoke(self, revision, artifact_digest):
        return self._world("RevokeFirstWalkInstallation", message((1, revision), (2, artifact_digest)))

    # Account: the human creator's phases

    def create_creator(self):
        """TODO(auth/startup): Account has no private operation for its first human yet."""
        raise InterfaceMissing(
            "Account's operator listener needs one operation that registers the first human "
            "(username, email, password) and returns the account ID; see README, Missing interfaces")

    def _primary(self):
        """A new sign-in for each call. The owner issues its own short credential and keeps it."""
        return message((1, str(uuid4())), (2, str(uuid4())), (3, CREATOR_EMAIL), (4, self.keys.password("creator")))

    def _phase(self, method, *body, reply, timeout=180):
        raw = self._call(layout.ACCOUNT, f"{_ACCOUNT}/{method}", message((1, 1), (2, self._primary()), *body),
                         timeout=timeout)
        answer = fields(raw, {1: ("schemaVersion", int), **reply})
        require(answer.pop("schemaVersion", None) == 1, "Account answered in another format")
        return answer

    def create_tenant(self, creator_account_id):
        operation = self.journal.operation
        creation = operation("tenant-creation")
        answer = self._phase(
            "CreateTenant",
            (3, self.keys.password("creator")), (4, operation("tenant-request")), (5, creation),
            (6, operation("tenant-game-design-request")), (7, operation("tenant-policy")),
            (8, operation("tenant-reauthentication")), (9, exact_uuid(creator_account_id)),
            (10, layout.TENANT_SLUG), (11, layout.WORLD_NAME), (13, operation("tenant-creator-party")),
            (14, operation("tenant-consent")), (15, 1), (16, True),
            (17, operation("draft-operator")), (18, operation("draft-target")), (19, "First walk"),
            (20, operation("draft-source-registration")), (21, layout.TENANT_SLUG), (22, layout.WORLD_SLUG),
            (23, layout.WORLD_NAME),
            reply={2: ("operation", str), 3: ("state", str), 4: ("draftRequest", bytes)},
        )
        require(answer["operation"] == creation, "Account answered another tenant operation")
        if answer["state"] == "PENDING":
            raise OutcomeUnknown("The tenant is still being created; run the same command again")
        require(answer["state"] == "COMPLETED" and answer.get("draftRequest"),
                f"The tenant was not created: {answer['state']}")
        return answer["draftRequest"]

    def create_initial_draft(self, draft_request):
        return self._phase("CreateInitialDraft", (3, draft_request), reply={2: ("receipt", bytes)})["receipt"]

    def deliver(self, receipt):
        return self._phase("DeliverInitialDraftSource", (3, receipt), reply={2: ("identity", bytes)})["identity"]

    def prepare(self, receipt):
        commit = self.journal.operation("draft-commit")
        answer = self._phase("PrepareReviewedDraft", (3, receipt), (4, commit), reply={
            2: ("operation", str), 3: ("draft", bytes), 4: ("digest", str)})
        require(answer["operation"] == commit and digest(answer["draft"]) == answer["digest"],
                "Account prepared another Draft")
        return answer["draft"], answer["digest"]

    def _settled(self, answer, operation, wanted):
        require(answer["operation"] == operation, "Account answered another operation")
        if answer["outcome"] == "UNRESOLVED":
            raise OutcomeUnknown("The owner still holds this operation open; run the same command again")
        require(answer["outcome"] == wanted, f"The owner ended the operation as {answer['outcome']}")
        return exact_uuid(answer["id"])

    def commit(self, receipt, reviewed_digest):
        commit = self.journal.operation("draft-commit")
        answer = self._phase("CommitReviewedDraft", (3, receipt), (4, commit), (5, reviewed_digest), reply={
            2: ("operation", str), 3: ("outcome", str), 4: ("id", str)}, timeout=300)
        return self._settled(answer, commit, "COMMITTED")

    def publish(self, receipt):
        commit, publish = self.journal.operation("draft-commit"), self.journal.operation("draft-publish")
        answer = self._phase("PublishCommittedDraft", (3, receipt), (4, commit), (5, publish), reply={
            2: ("operation", str), 3: ("outcome", str), 4: ("id", str)}, timeout=300)
        return self._settled(answer, publish, "PUBLISHED")

    # Launch: Account holds the human's authority for at most 30 seconds, Game Session redeems it

    def claim_launch(self, receipt, operation, launch_request):
        answer = self._phase("ClaimFirstWalkLaunch", (3, receipt), (4, launch_request), reply={
            2: ("operation", str), 3: ("validBefore", int), 4: ("outcome", str)}, timeout=30)
        require(answer["operation"] == operation and answer["outcome"] in ("HELD", "COMMITTED"),
                "Account claimed another launch")
        return {"outcome": answer["outcome"], "validBefore": answer["validBefore"]}

    def launch(self, operation):
        answer = fields(self._call(
            layout.GAME_SESSION, f"{_LAUNCH}/LaunchFirstWalkRealm", message((1, 1), (2, operation)), timeout=300,
        ), {1: ("schemaVersion", int), 2: ("operation", str), 3: ("receipt", bytes), 4: ("receiptDigest", str),
            5: ("issuerAnchorDigest", str), 6: ("issuerLiveEpoch", str)})
        require(
            answer["schemaVersion"] == 1 and answer["operation"] == operation
            and digest(answer["receipt"]) == answer["receiptDigest"] and answer["issuerAnchorDigest"]
            and answer["issuerLiveEpoch"].isdecimal(),
            "Game Session answered another launch",
        )
        return {"operation": operation, "receiptDigest": answer["receiptDigest"],
                "issuerAnchorDigest": answer["issuerAnchorDigest"], "issuerLiveEpoch": answer["issuerLiveEpoch"]}

    def assign_character(self, creator_account_id, receipt):
        """TODO(auth): nothing on the operator listeners assigns the preseeded character yet."""
        raise InterfaceMissing(
            "Account and Game Session need one operator operation that assigns the preseeded character; "
            "see README, Missing interfaces")


def launch_attempted(cluster, operation):
    """Game Session writes this row before it redeems anything, so no row means never used."""
    found = cluster.sql("game_session_service", (
        "SELECT count(*) FROM game_session_start_session_operator_attempt "
        f"WHERE control_plane_request_id='{exact_uuid(operation)}';"))
    return found != "0"


def lapsed(claim, *, now=time.time):
    """The hold is certainly over, allowing five seconds between the two clocks."""
    return now() * 1000 > claim["validBefore"] + 5_000


def read_published_release(cluster, initial, commit_operation):
    """The selectors of the one sealed release. The launch owner verifies them again."""
    raw = cluster.sql("game_design_service", f"""
SELECT json_build_object('templateId', a.template_id, 'publishWorkflowId', p.publish_workflow_id,
    'releaseDigest', p.published_release_bundle_digest)
FROM game_design_published_realm_policy_set p
JOIN game_design_selected_template_world_source_association a
  ON a.canonical_tenant_id=p.canonical_tenant_id AND a.canonical_version_id=p.canonical_version_id
 AND a.commit_id=p.source_commit_id AND a.publish_workflow_id=p.publish_workflow_id
WHERE p.sealed AND p.canonical_tenant_id='{exact_uuid(initial["tenantId"])}'
  AND p.canonical_version_id='{exact_uuid(initial["versionId"])}'
  AND p.source_commit_id='{exact_uuid(commit_operation)}'
  AND a.target_namespace='{layout.NAMESPACE}' AND a.world_slug='{layout.WORLD_SLUG}';""")
    require(len(raw.splitlines()) == 1, "Expected exactly one published release of the first walk")
    return json.loads(raw)
