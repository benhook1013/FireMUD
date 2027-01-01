"""The owners' private operator calls, over mTLS on a loopback port-forward.

Every call is made once. A missing or uncertain reply raises ``OutcomeUnknown``; the caller reads the
owner back or repeats the *same* operation ID, which each of these owners defines as its exact retry.
"""

import json
import time
from uuid import uuid4

import first_walk_layout as layout
from first_walk_state import OutcomeUnknown
from first_walk_wire import digest, exact_uuid, fields, message
from kind_native_backing import require

_ACCOUNT = "account.v1.DevHumanAuthoringOperatorService"
_WORLD = "world_management.v1.WorldFirstWalkInstallationOperatorService"
_LAUNCH = "game_session.v1.FirstWalkLaunchOperatorService"
_REPLAY = "gateway.v1.ConnectTokenReplayOperatorService"
_ASSIGNMENT = "game_session.v1.OrdinaryDevAssignmentOperatorService"
# Only these prove that the owner refused before it changed anything.
_REFUSED = {"INVALID_ARGUMENT", "UNAUTHENTICATED", "PERMISSION_DENIED", "UNIMPLEMENTED"}
_REGISTRATION = {1: ("revision", int), 2: ("digest", str), 3: ("clusterUid", str), 4: ("namespaceUid", str),
                 5: ("generation", str)}
_STATE = {1: ("present", int), 2: ("registration", _REGISTRATION), 3: ("revoked", int), 4: ("artifact", bytes)}
_TERMS = {2: ("accountId", str), 3: ("creatorPartyId", str), 4: ("termsVersionId", str), 5: ("documentDigest", str),
          6: ("document", bytes), 7: ("operatorLegalIdentity", str), 8: ("operatorIdentityVersion", int),
          9: ("adultStatement", str), 10: ("adultStatementDigest", str)}
# Account lets one sign-in be repeated for 60 seconds after it was issued, which is up to half a minute after it was
# written down here. A repeat that comes too late is only refused.
_SAME_SIGN_IN_SECONDS = 90
_DRAFT_NOT_APPLIED = 1
REGISTER_SECONDS = 60  # The deadline World itself enforces before it writes a registration.
_PLAYER_NOT_ELIGIBLE, _NAME_TAKEN = 1, 2
_CONTENT_REFUSED = "World content refused: "  # Account then names only an entry's key and the broken rule.


class NotApplied(OutcomeUnknown):
    """FAILED_PRECONDITION. Only a method that defines it as a final refusal may treat it as one."""


class PlayerNotEligible(RuntimeError):
    """Account ordered nothing: this player has not joined the world or may not play in it."""


class Refused(RuntimeError):
    """The owner answered and changed nothing."""

    def __init__(self, method, code):
        super().__init__(f"{method} was refused: {code}")
        self.code = code


class ContentRefused(RuntimeError):
    """Account found a mistake in the world content and changed nothing."""


def call(port, keys, method, request, *, timeout, identity="operator"):
    """One unary call. gRPC's own transparent retries are off, so one call is one request."""
    import grpc

    credentials = grpc.ssl_channel_credentials(
        keys.read("workload-ca/ca.crt"), keys.read(f"{identity}/tls.key"), keys.read(f"{identity}/tls.crt"))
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
            code, detail = failure.code().name, failure.details() or ""
        # The owner's other text is not printed: it is not ours to vouch for.
        if code == "INVALID_ARGUMENT" and detail.startswith(_CONTENT_REFUSED):
            raise ContentRefused(detail.removeprefix(_CONTENT_REFUSED))
        if code in _REFUSED:
            raise Refused(method, code)
        if code == "FAILED_PRECONDITION":
            raise NotApplied(f"{method} was refused in the owner's present state")
        raise OutcomeUnknown(f"{method} ended with {code}; nothing was repeated")


class Operators:
    def __init__(self, cluster, keys, journal, *, send=call, sleep=time.sleep, clock=time.time):
        self.cluster = cluster
        self.keys = keys
        self.journal = journal
        self._send, self._sleep, self._clock = send, sleep, clock

    def _call(self, service, method, request, *, timeout=60, port=None):
        with self.cluster.forward(service, port or layout.OPERATOR_PORTS[service]) as forward:
            return self._send(forward.port, self.keys, method, request, timeout=timeout)

    # World: the installation registration

    def _world(self, method, request, timeout=60):
        state = fields(self._call(layout.WORLD, f"{_WORLD}/{method}", request, timeout=timeout), _STATE)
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
        return self._world("RegisterFirstWalkInstallation", message((1, artifact)), timeout=REGISTER_SECONDS)

    def revoke(self, revision, artifact_digest):
        return self._world("RevokeFirstWalkInstallation", message((1, revision), (2, artifact_digest)))

    # Account: the people of this installation, then the human creator's phases

    def register_person(self, person):
        """Account's own registration. The same operation ID with the same details is its exact retry."""
        operation = self.journal.operation(person)
        name, email = self.keys.account(person)
        try:
            answer = fields(self._call(layout.ACCOUNT, f"{_ACCOUNT}/RegisterHuman", message(
                (1, 1), (2, operation), (3, name), (4, email), (5, self.keys.password(person)))),
                {1: ("schemaVersion", int), 2: ("operation", str), 3: ("accountId", str)})
        except NotApplied:
            raise RuntimeError(f"Account did not register the {person}: the name or address is taken, or the "
                               "installation already has its eight accounts") from None
        require(answer["schemaVersion"] == 1 and answer["operation"] == operation,
                "Account answered another registration")
        return exact_uuid(answer["accountId"])

    def _primary(self, request=None, context=None):
        """A new sign-in for each call, unless its IDs are given. The owner issues its own short credential."""
        return message((1, request or str(uuid4())), (2, context or str(uuid4())), (3, self.keys.account("creator")[1]),
                       (4, self.keys.password("creator")))

    def _phase(self, method, *body, reply, timeout=180, sign_in=()):
        raw = self._call(layout.ACCOUNT, f"{_ACCOUNT}/{method}", message((1, 1), (2, self._primary(*sign_in)), *body),
                         timeout=timeout)
        answer = fields(raw, {1: ("schemaVersion", int), **reply})
        require(answer.pop("schemaVersion", None) == 1, "Account answered in another format")
        return answer

    def read_creator_terms(self, creator_account_id):
        """The exact text and statements Account asks this creator to accept."""
        terms = self._phase("ReadCreatorTerms", reply=_TERMS)
        require(terms["accountId"] == creator_account_id and digest(terms["document"]) == terms["documentDigest"],
                "Account showed another creator's terms")
        return terms

    def accept_creator_terms(self, terms):
        """Every shown value goes back, so an answer to an older text is refused."""
        request = self.journal.operation("creator-terms-acceptance")
        answer = self._phase(
            "AcceptCreatorTerms", (3, request), (4, terms["creatorPartyId"]), (5, terms["termsVersionId"]),
            (6, terms["documentDigest"]), (7, terms["operatorLegalIdentity"]), (8, terms["operatorIdentityVersion"]),
            (9, terms["adultStatementDigest"]), (10, True), (11, True),
            reply={2: ("request", str), 3: ("evidenceId", str), 4: ("creatorPartyId", str)})
        require(answer["request"] == request and answer["creatorPartyId"] == terms["creatorPartyId"],
                "Account recorded another acceptance")
        return {"creatorPartyId": exact_uuid(answer["creatorPartyId"]), "evidenceId": answer["evidenceId"]}

    def create_tenant(self, creator_account_id, creator_party_id):
        operation = self.journal.operation
        creation = operation("tenant-creation")
        answer = self._phase(
            "CreateTenant",
            (3, self.keys.password("creator")), (4, operation("tenant-request")), (5, creation),
            (6, operation("tenant-game-design-request")), (7, operation("tenant-policy")),
            (8, operation("tenant-reauthentication")), (9, exact_uuid(creator_account_id)),
            (10, layout.TENANT_SLUG), (11, layout.WORLD_NAME), (13, exact_uuid(creator_party_id)),
            (14, operation("tenant-consent")), (15, 1), (16, True),
            (17, operation("draft-operator")), (18, operation("draft-target")), (19, "First walk"),
            (20, operation("draft-source-registration")), (21, layout.TENANT_SLUG), (22, layout.WORLD_SLUG),
            (23, layout.WORLD_NAME),
            reply={2: ("operation", str), 3: ("state", str), 4: ("draftRequest", bytes)},
        )
        require(answer["operation"] == creation, "Account answered another tenant operation")
        if answer["state"] == "PENDING":
            raise OutcomeUnknown("The tenant is still being created; run the same command again")
        require(answer["state"] != "CREATED_WITHOUT_ACCOUNT_COMPLETION",
                "The tenant took too long to confirm, and its permission has ended. No world exists yet. "
                "Start over with the discard command; see README, When a step was cut off")
        require(answer["state"] == "COMPLETED" and answer.get("draftRequest"),
                f"The tenant was not created: {answer['state']}")
        return answer["draftRequest"]

    def create_initial_draft(self, draft_request):
        """The receipt, or None once Account answers that this exact request never will create a Draft."""
        answer = self._phase("CreateInitialDraft", (3, draft_request), reply={
            2: ("receipt", bytes), 3: ("refusal", int)})
        if answer.get("refusal") == _DRAFT_NOT_APPLIED and "receipt" not in answer:
            return None
        # A reply with neither, with both or with another refusal proves nothing about the Draft.
        if "refusal" in answer or not answer.get("receipt"):
            raise OutcomeUnknown("Account did not say whether the Draft exists; run the same command again")
        return answer["receipt"]

    def deliver(self, receipt):
        return self._phase("DeliverInitialDraftSource", (3, receipt), reply={2: ("identity", bytes)})["identity"]

    def prepare(self, receipt, content):
        commit = self.journal.operation("draft-commit")
        answer = self._phase("PrepareReviewedDraft", (3, receipt), (4, commit), (5, content), reply={
            2: ("operation", str), 3: ("draft", bytes), 4: ("digest", str)})
        require(answer["operation"] == commit and digest(answer["draft"]) == answer["digest"],
                "Account prepared another Draft")
        return answer["draft"], answer["digest"]

    def _settled(self, answer, operation, wanted):
        require(answer["operation"] == operation, "Account answered another operation")
        if answer["outcome"] == "UNRESOLVED":
            raise OutcomeUnknown("The owner still holds this operation open; run the same command again")
        require(answer["outcome"] == wanted and answer["id"], f"The owner ended the operation as {answer['outcome']}")
        return answer["id"]

    def commit(self, receipt, content, reviewed_digest):
        commit = self.journal.operation("draft-commit")
        answer = self._phase(
            "CommitReviewedDraft", (3, receipt), (4, commit), (5, reviewed_digest), (6, content),
            reply={2: ("operation", str), 3: ("outcome", str), 4: ("id", str)}, timeout=300)
        return exact_uuid(self._settled(answer, commit, "COMMITTED"))

    def publish(self, receipt):
        """Account binds each part it authorizes to the sign-in, so only a repeat of the same one continues a
        publication that stopped halfway. That is possible for about a minute. A later sign-in can still finish the last part.
        """
        sign_in = self.journal.sign_in("draft-publish", self._clock(), _SAME_SIGN_IN_SECONDS)
        while True:
            try:
                return self._publish_once(receipt, sign_in)
            except OutcomeUnknown:
                self._sleep(5)
                if self.journal.current_sign_in("draft-publish", self._clock(), _SAME_SIGN_IN_SECONDS) != sign_in:
                    raise

    def _publish_once(self, receipt, sign_in):
        commit, publish = self.journal.operation("draft-commit"), self.journal.operation("draft-publish")
        answer = self._phase("PublishCommittedDraft", (3, receipt), (4, commit), (5, publish), reply={
            2: ("operation", str), 3: ("outcome", str), 4: ("id", str)}, timeout=300, sign_in=sign_in)
        return self._settled(answer, publish, "PUBLISHED")

    # Gateway: may browsers connect

    def _browser_admission(self, method, *body):
        answer = fields(self._call(layout.GATEWAY, f"{_REPLAY}/{method}", message((1, 1), *body)), {
            1: ("schemaVersion", int), 2: ("open", int), 3: ("fence", int), 4: ("quarantineUntil", int)})
        require(answer.get("schemaVersion") == 1 and answer.get("fence", 0) > 0, "Gateway answered in another format")
        return {"open": bool(answer.get("open")), "fence": answer["fence"],
                "quarantineUntil": answer.get("quarantineUntil", 0)}

    def read_browser_admission(self):
        return self._browser_admission("ReadReplayAdmission")

    def open_browser_admission(self, fence):
        """Gateway itself proves that the wait is over; another fence than the one just read refuses."""
        return self._browser_admission("ReopenReplayAdmission", (2, str(uuid4())), (3, fence))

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

    # The preseeded character: Account holds the creator's order for a player, Game Session carries it out

    def assign_character(self, person, player_account_id, name):
        """The creator signs in and orders; the named player, who has joined, receives."""
        retained = f"assignment-{person}"
        operation = self.journal.operation(retained)
        try:
            found = self._assignment(retained, "ReadPreseededReceipt", message((1, 1), (2, operation)))
        except OutcomeUnknown:
            # Nothing is settled yet. Repeating the order never renews or duplicates it.
            found = self._assignment(retained, "AssignPreseeded", message(
                (1, 1), (2, operation), (3, name), (4, self.keys.account("creator")[1]),
                (5, self.keys.password("creator")), (6, exact_uuid(player_account_id))))
        if found["outcome"] != "COMMITTED":
            require(found["outcome"] == "HELD", f"Account ended the assignment as {found['outcome']}")
            done = fields(self._call(
                layout.GAME_SESSION, f"{_ASSIGNMENT}/AssignPreseededOperation", message((1, 1), (2, operation)),
                timeout=120, port=layout.ASSIGNMENT_OPERATOR_PORT,
            ), {1: ("schemaVersion", int), 2: ("operation", str), 3: ("receipt", bytes), 4: ("receiptDigest", str)})
            found = self._assignment(retained, "ReadPreseededReceipt", message((1, 1), (2, operation)))
            require(done["operation"] == operation and done["receiptDigest"] == found.get("receiptDigest")
                    and found["outcome"] == "COMMITTED", "Account and Game Session disagree about the assignment")
        return {"operation": operation, "receiptDigest": found["receiptDigest"]}

    def _assignment(self, retained, method, request):
        try:
            answer = fields(self._call(layout.ACCOUNT, f"{_ACCOUNT}/{method}", request, timeout=120), {
                1: ("schemaVersion", int), 2: ("operation", str), 3: ("outcome", str), 4: ("receipt", bytes),
                5: ("receiptDigest", str), 6: ("refusal", int)})
        except NotApplied:
            if method != "AssignPreseeded":
                raise
            self.journal.replace_operation(retained)
            raise RuntimeError("The character was not assigned, and that order never will be. "
                               "Run the same command again: it uses a new operation") from None
        require(answer.get("schemaVersion") == 1 and answer.get("operation") == self.journal.operation(retained),
                "Account answered another assignment")
        if method == "AssignPreseeded" and set(answer) == {"schemaVersion", "operation", "refusal"}:
            if answer["refusal"] == _PLAYER_NOT_ELIGIBLE:
                raise PlayerNotEligible("The player has not joined the world or may not play in it")
            require(answer["refusal"] != _NAME_TAKEN, "Another character of this world already has that name. "
                    "Nothing was ordered")
        # A reply with neither an outcome nor that refusal, or with both, proves nothing about the order.
        if "refusal" in answer or "outcome" not in answer:
            raise OutcomeUnknown("Account did not say what became of the assignment; run the same command again")
        return answer


def launch_state(cluster, operation):
    """Game Session writes its row before it redeems anything, so no row means never used.

    A row without Account's redemption can launch nothing once its lease is over: that is LOST. A launch that
    Game Session refused for good can never run either and holds nothing, so a new operation may follow it.
    ENDED means that the lease of a redeemed launch is over and no receipt was retained.
    """
    return cluster.sql("game_session_service", (
        "SELECT CASE WHEN EXISTS (SELECT 1 FROM game_session_refused_first_walk_launch "
        f"WHERE operator_operation_id='{exact_uuid(operation)}') THEN 'UNUSED' "
        "WHEN account_redemption_projection IS NOT NULL THEN CASE WHEN lease_expires_at > clock_timestamp() "
        "OR EXISTS (SELECT 1 FROM game_session_ordinary_first_walk_launch "
        f"WHERE operator_operation_id='{exact_uuid(operation)}' AND receipt_bytes IS NOT NULL) "
        "THEN 'REDEEMED' ELSE 'ENDED' END "
        "WHEN lease_expires_at > clock_timestamp() THEN 'PENDING' ELSE 'LOST' END "
        "FROM game_session_start_session_operator_attempt "
        f"WHERE target_namespace='{layout.NAMESPACE}' "
        f"AND control_plane_request_id='first-walk-launch-{exact_uuid(operation)}';")) or "UNUSED"


def launch_is_active(cluster, operation):
    """Whether World made this launch's game ACTIVE. Then nobody may call the launch not applied."""
    return cluster.sql("world_management_service", (
        "SELECT count(*) FROM world_instance WHERE status='ACTIVE' "
        f"AND control_plane_request_id='first-walk-launch-{exact_uuid(operation)}';")) != "0"


def read_published_release(cluster, initial, commit_id):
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
  AND p.source_commit_id='{exact_uuid(commit_id)}'
  AND a.target_namespace='{layout.NAMESPACE}' AND a.world_slug='{layout.WORLD_SLUG}';""")
    require(len(raw.splitlines()) == 1, "Expected exactly one published release of the first walk")
    return json.loads(raw)
