"""Account's first token signer, by the phases of ADR 0014. No key is ever made or read here.

Account orders the key, the repository's own materializer writes it, both validators prove that they
know the public half, and only then does Account sign. Account makes one plan per ordered key, usable
for five minutes, so a missed plan ends this installation's signer. Nothing else exists at that point.
"""

import json
import runpy
import time
from copy import deepcopy
from hashlib import sha256

import first_walk_layout as layout
from first_walk_keys import config_map
from first_walk_state import OutcomeUnknown
from first_walk_wire import canonical, exact_uuid, message
from kind_native_backing import require

_FIXTURE = runpy.run_path(str(layout.REPO / "dev-tools/smoke/pre-v1-signer-fixtures.py"))
_VALIDATORS = (layout.ACCOUNT, layout.GAME_SESSION)
_BINDINGS = "/etc/firemud"
_JWKS_URI = f"https://{layout.service_dns(layout.ACCOUNT)}/.well-known/jwks.json"
_DELEGATION = {"tokenProfile": "game-session-account-delegation", "audience": layout.ACCOUNT}
_PROFILES = {
    layout.ACCOUNT: [{"tokenProfile": "control-ui", "audience": "control-ui"},
                     {"tokenProfile": "player-bootstrap", "audience": "player-bootstrap"}, _DELEGATION],
    layout.GAME_SESSION: [_DELEGATION],
}
_DELIVER = "account.v1.AccountFixtureReadinessDeliveryService/DeliverCurrentPlan"
_PROMOTED = "private_promotion_receipt_recorded"
_READINESS_HOURS = 2
_START_OVER = "No account or world exists yet: use the discard command and start over"
# Everything that makes Game Session play. For the signer it must only answer readiness probes.
_PLAYING = ("FIREMUD_FIRST_WALK_ENABLED", "FIREMUD_GAMEPLAY_AUTHENTICATED_LISTENER_",
            "FIREMUD_GAME_SESSION_", "FIREMUD_CANONICAL_")


def _scope(cluster):
    return {"configRevision": layout.GENERATION, "environmentId": layout.NAMESPACE, "clusterId": layout.CLUSTER,
            "namespace": layout.NAMESPACE, "expectedClusterIncarnationUid": cluster.cluster_uid,
            "expectedNamespaceUid": cluster.namespace_uid}


def _properties(fields):
    return "".join(f"{key}={value}\n" for key, value in fields.items())


def api_binding(cluster, serving_ca):
    """How Account reaches the Kubernetes API, and as whom."""
    binding = {
        **_scope(cluster), "version": "account-jwt-jwks-api-binding/v1", "enabled": "true",
        "apiServerUrl": "https://kubernetes.default.svc:443", "tlsServerName": "kubernetes.default.svc",
        "servingCaPath": f"{_BINDINGS}/account-jwt-api/serving-ca.pem",
        "servingCaSha256": sha256(serving_ca.encode("ascii")).hexdigest(),
        "bearerTokenPath": "/var/run/secrets/firemud/account-jwt-api-token/token",
        "expectedApiUsername": f"system:serviceaccount:{layout.NAMESPACE}:{layout.ACCOUNT}",
    }
    return {**binding, "bindingDigest": _FIXTURE["api_binding_digest"](binding)}


def trust_config(cluster, keys, serving_ca):
    """Fixed for the life of the installation, so Account can start with it."""
    materializer = {
        **_scope(cluster), "expectedPeerUri": layout.workload_uri(layout.MATERIALIZER),
        "peerSpkiSha256Pins": keys.spki(f"leaf/{layout.MATERIALIZER}-client/tls.crt"), "enabled": "true",
    }
    materializer["bindingDigest"] = _FIXTURE["materializer_binding_digest"](materializer)
    return config_map("playable-dev-account-trust", {
        "binding.json": canonical(api_binding(cluster, serving_ca)).decode("ascii") + "\n",
        "serving-ca.pem": serving_ca, "materializer.properties": _properties(materializer),
    })


def readiness_config(cluster, keys, serving_ca, pods, *, now):
    """Who may deliver the plan, for two hours, and the two exact Pods that must prove the key."""
    readiness = {
        "digestVersion": "account-jwt-readiness-trust-binding/v1", **_scope(cluster),
        "expectedPeerUri": layout.workload_uri(layout.READINESS_HARNESS),
        "peerSpkiSha256Pins": [keys.spki("harness/tls.crt")], "validatorId": layout.ACCOUNT,
        "validatorInstanceId": layout.CLUSTER, "validUntilEpochSecond": int(now) + _READINESS_HOURS * 3600,
    }
    fields = {key: value for key, value in readiness.items() if key != "digestVersion"}
    fields.update(peerSpkiSha256Pins=readiness["peerSpkiSha256Pins"][0], enabled="true",
                  bindingDigest=sha256(_FIXTURE["canonical_json"](readiness)).hexdigest())
    api = api_binding(cluster, serving_ca)
    inventory = {
        **_scope(cluster), "version": "account-jwt-validator-inventory-binding/v2", "enabled": "true",
        "apiBindingRevision": api["configRevision"], "apiBindingDigest": api["bindingDigest"],
        "validators": [_validator(keys, name, *pods[name]) for name in _VALIDATORS],
    }
    inventory["bindingDigest"] = sha256(_FIXTURE["canonical_json"](inventory)).hexdigest()
    row = config_map("playable-dev-account-readiness", {
        "readiness.properties": _properties(fields),
        "validator-inventory.json": canonical(inventory).decode("ascii") + "\n",
    })
    del row["immutable"]
    return row


def _validator(keys, name, deployment, pod):
    return {
        "validatorId": name, "deploymentName": name, "deploymentUid": deployment["metadata"]["uid"],
        "selector": deployment["spec"]["selector"]["matchLabels"], "replicas": 1, "containerName": name,
        "image": deployment["spec"]["template"]["spec"]["containers"][0]["image"], "jwksUri": _JWKS_URI,
        "maxCacheAgeSeconds": 60, "profiles": _PROFILES[name], "receiverServiceUri": layout.workload_uri(name),
        "receiverPort": 6565, "receiverPods": [{
            "podUid": pod["metadata"]["uid"], "podIp": pod["status"]["podIP"],
            "leafSpkiSha256": keys.spki(f"leaf/firemud-grpc-{name}/tls.crt")}],
    }


def replica_set_access(pods):
    """Account may read the two exact ReplicaSets that own these Pods."""
    names = sorted(pod["metadata"]["ownerReferences"][0]["name"] for _, pod in pods.values())
    meta = {"name": "account-validator-replicasets", "namespace": layout.NAMESPACE}
    group = "rbac.authorization.k8s.io"
    return [
        {"apiVersion": f"{group}/v1", "kind": "Role", "metadata": meta, "rules": [
            {"apiGroups": ["apps"], "resources": ["replicasets"], "resourceNames": names, "verbs": ["get"]}]},
        {"apiVersion": f"{group}/v1", "kind": "RoleBinding", "metadata": meta,
         "roleRef": {"apiGroup": group, "kind": "Role", "name": meta["name"]},
         "subjects": [{"kind": "ServiceAccount", "name": layout.ACCOUNT, "namespace": layout.NAMESPACE}]},
    ]


def readiness_only(deployment):
    """The same Game Session image, started only to prove that it knows Account's public key."""
    row = deepcopy(deployment)
    (container,) = row["spec"]["template"]["spec"]["containers"]
    container["env"] = [entry for entry in container["env"] if not entry["name"].startswith(_PLAYING)] + [
        {"name": "FIREMUD_GAME_SESSION_ACCOUNT_SIGNER_READINESS_ENABLED", "value": "true"}]
    container["readinessProbe"]["httpGet"]["path"] = "/actuator/health/liveness"
    row["spec"]["replicas"] = 1
    return row


def materializer_objects(cluster, keys, serving_ca, service_account_uid, image):
    """One pass of the repository's materializer, with only its own certificate and the signer Secret's API."""
    root = f"{_BINDINGS}/account-jwt-materializer"
    pin = keys.spki(f"leaf/{layout.MATERIALIZER}-client/tls.crt")
    binding = config_map(layout.MATERIALIZER, {
        "kubernetes-ca.crt": serving_ca,
        "binding.json": canonical({
            **_scope(cluster), "schemaVersion": 1, "enabled": True,
            "expectedKubeSystemNamespaceUid": cluster.cluster_uid,
            "expectedServiceAccountName": layout.MATERIALIZER, "expectedServiceAccountUid": service_account_uid,
            "expectedMaterializerSpiffeUri": layout.workload_uri(layout.MATERIALIZER),
            "materializerSpkiSha256": pin, "materializerSpkiSha256Pins": [pin],
            "accountTarget": layout.service_dns(layout.ACCOUNT) + ":6565",
            "accountServerDnsName": layout.service_dns(layout.ACCOUNT),
            "expectedAccountSpiffeUri": layout.workload_uri(layout.ACCOUNT),
            "accountServerSpkiSha256Pins": [keys.spki(f"leaf/firemud-grpc-{layout.ACCOUNT}/tls.crt")],
            "accountCaPath": f"{root}/ca.crt", "clientCertificatePath": f"{root}/tls.crt",
            "clientPrivateKeyPath": f"{root}/tls.key", "kubernetesApiServerUri": "https://kubernetes.default.svc:443",
            "kubernetesApiCaPath": f"{root}/kubernetes-ca.crt", "kubernetesTokenPath": f"{root}/token",
        }).decode("ascii"),
    })
    confined = {"allowPrivilegeEscalation": False, "readOnlyRootFilesystem": True, "capabilities": {"drop": ["ALL"]},
                "runAsGroup": 1000, "seccompProfile": {"type": "RuntimeDefault"}}
    source = {"name": "source", "mountPath": "/source", "readOnly": True}
    sources = [
        {"configMap": {"name": layout.MATERIALIZER}}, {"secret": {"name": f"{layout.MATERIALIZER}-client"}},
        {"serviceAccountToken": {"audience": "https://kubernetes.default.svc.cluster.local",
                                 "expirationSeconds": 600, "path": "token"}},
    ]
    job = {
        "apiVersion": "batch/v1", "kind": "Job",
        "metadata": {"name": layout.MATERIALIZER, "namespace": layout.NAMESPACE},
        "spec": {"backoffLimit": 0, "activeDeadlineSeconds": 120, "template": {
            "metadata": {"labels": {"app": layout.MATERIALIZER}},
            "spec": {
                "restartPolicy": "Never", "serviceAccountName": layout.MATERIALIZER,
                "automountServiceAccountToken": False, "enableServiceLinks": False,
                "securityContext": {"fsGroup": 1000},
                # The materializer takes only plain, root-owned files that nobody can write.
                "initContainers": [{
                    "name": "protected-files", "image": image, "imagePullPolicy": "Never",
                    "command": ["/bin/bash", "-euc", (
                        "chmod 0755 /protected; for name in /source/*; do install -m 0440 -- \"$name\" /protected/; done; "
                        "chmod 0555 /protected")],
                    "securityContext": {**confined, "runAsUser": 0, "runAsNonRoot": False},
                    "volumeMounts": [source, {"name": "protected", "mountPath": "/protected"}],
                }],
                "containers": [{
                    "name": layout.MATERIALIZER, "image": image, "imagePullPolicy": "Never",
                    "securityContext": {**confined, "runAsUser": 1000, "runAsNonRoot": True},
                    "resources": {"limits": {"cpu": "1", "memory": "384Mi"}},
                    "volumeMounts": [{"name": "protected", "mountPath": root, "readOnly": True},
                                     {"name": "tmp", "mountPath": "/tmp"}],
                }],
                "volumes": [
                    {"name": "source", "projected": {"defaultMode": 0o440, "sources": sources}},
                    {"name": "protected", "emptyDir": {"medium": "Memory"}}, {"name": "tmp", "emptyDir": {}},
                ],
            },
        }},
    }
    return [binding, job]


class SignerLifecycle:
    def __init__(self, cluster, keys, send, *, image, game_session, sleep=time.sleep, clock=time.time, timer=time.monotonic,
                 out=print):
        self.cluster, self.keys, self._send = cluster, keys, send
        self.image, self.game_session = image, game_session
        self._sleep, self._clock, self._timer, self._out = sleep, clock, timer, out
        self._deadline = float("inf")

    def _until(self, check, seconds, description, pause=5):
        """The time inside ``check`` counts too, and a wait inside a wait ends with the outer one."""
        outer = self._deadline
        self._deadline = min(outer, self._timer() + seconds)
        try:
            while True:
                value = check()
                if value:
                    return value
                left = self._deadline - self._timer()
                require(left > 0, f"Timed out waiting for {description}; run the same command again")
                self._sleep(min(pause, left))
        finally:
            self._deadline = outer

    def establish(self):
        """Every phase can be entered again: Account's own rows say what is already done."""
        if not self.cluster.first_walk_up(layout.ACCOUNT):
            if self.plan() is None:
                self._until(self._generated, 240, "Account to order its signer key")
                self._offer_validators()
            # Account compares its mounted key files only when the materializer asks, so keep asking until it plans.
            plan = self._until(lambda: self.plan() or (self._materialize() and self.plan()), 480,
                               "Account's readiness plan", pause=10)
            self._require_same_validators()
            if not self._verified(plan):
                self._out("signer: waiting about 5 minutes until every cached key list has expired")
                self._until(lambda: self._clock() >= plan["notBefore"], 420, "the readiness plan's start")
                require(self._clock() < plan["expires"], f"The signer's readiness plan expired unused. {_START_OVER}")
                self._deliver(plan)
            # Account finishes only after Kubernetes has refreshed two of its mounts, over a minute each.
            self._until(lambda: self._materialize() == _PROMOTED or self.cluster.first_walk_up(layout.ACCOUNT),
                        480, "the signer's promotion")
            self._until(lambda: self.cluster.first_walk_up(layout.ACCOUNT), 300, "Account's private listeners")
        # Back to the ordinary, switched-off Game Session; its place in the order comes later.
        self.cluster.stop(layout.GAME_SESSION)
        self.cluster.apply([self.game_session])
        if self.cluster.find("job", layout.MATERIALIZER) is not None:
            self.cluster.change("delete", "job", layout.MATERIALIZER, "--wait=true")
        return {"signer": "ACTIVE"}

    # The materializer

    def _generated(self):
        """Account's own row decides. The materializer also asks for a promotion, which Account refuses this early."""
        return self._recorded() or (self._materialize() and self._recorded())

    def _recorded(self):
        return self.cluster.sql("account_service", """
SELECT count(*) FROM account_jwt_signer_desired_states state
JOIN account_jwt_signer_generation_results result ON result.operation_id = state.generation_operation_id;""") != "0"

    def _materialize(self):
        """One bounded pass. It recovers its own earlier pass by the markers it left on the Secret."""
        if self.cluster.find("job", layout.MATERIALIZER) is not None:
            self.cluster.change("delete", "job", layout.MATERIALIZER, "--wait=true", "--timeout=60s", timeout=75)
        account = self.cluster.get("serviceaccount", layout.MATERIALIZER)["metadata"]["uid"]
        self.cluster.apply(materializer_objects(self.cluster, self.keys, self._serving_ca(), account, self.image))

        def finished():
            status = self.cluster.get("job", layout.MATERIALIZER).get("status", {})
            return status.get("succeeded") or status.get("failed")

        self._until(finished, 150, "the signer materializer", pause=2)
        lines = self.cluster.read("logs", f"job/{layout.MATERIALIZER}", "-c", layout.MATERIALIZER).split()
        outcome = json.loads(lines[-1])["outcome"] if lines and lines[-1].startswith("{") else "denied"
        self._out("signer: Account isn't ready for the next pass yet" if outcome == "denied" else f"signer: {outcome}")
        return outcome

    def _serving_ca(self):
        return self.cluster.get("configmap", "kube-root-ca.crt")["data"]["ca.crt"]

    # The two validators

    def _offer_validators(self):
        self.cluster.apply([readiness_only(self.game_session)])
        self.cluster.read("rollout", "status", f"deployment/{layout.GAME_SESSION}", "--timeout=360s", timeout=375)
        pods = {name: self.cluster.pod_of(name) for name in _VALIDATORS}
        wanted = readiness_config(self.cluster, self.keys, self._serving_ca(), pods, now=self._clock())
        self.cluster.apply([*replica_set_access(pods), wanted])
        inventory = wanted["data"]["validator-inventory.json"]
        self._until(lambda: self._mounted(f"{_BINDINGS}/account-jwt-api/validator-inventory.json") == inventory.strip(),
                    180, "Account to see its validators")

    def _mounted(self, path):
        try:
            return self.cluster.exec(layout.ACCOUNT, "cat", path).strip()
        except RuntimeError:
            return None

    def _require_same_validators(self):
        try:
            raw = self.cluster.exec(layout.ACCOUNT, "cat", f"{_BINDINGS}/account-jwt-api/validator-inventory.json")
        except RuntimeError:
            raise RuntimeError("Could not read Account's validator list. Run the same command again.") from None
        inventory = json.loads(raw.strip() or "{}")
        for row in inventory.get("validators", ()):
            _, pod = self.cluster.pod_of(row["validatorId"])
            require(row["receiverPods"][0]["podUid"] == pod["metadata"]["uid"],
                    f"{row['validatorId']} restarted while its proof was planned. {_START_OVER}")
        require(len(inventory.get("validators", ())) == 2, f"Account lost its validators. {_START_OVER}")

    # The plan

    def plan(self):
        raw = self.cluster.sql("account_service", """
SELECT row_to_json(plan) FROM (SELECT rotation_operation_id AS operation, plan_digest AS digest,
    not_before_epoch_seconds AS "notBefore", expires_at_epoch_seconds AS expires,
    validator_inventory_complete AS complete
  FROM account_jwt_readiness_probe_plans ORDER BY created_at DESC LIMIT 1) plan;""")
        if not raw:
            return None
        plan = json.loads(raw)
        require(plan["complete"], f"Account's readiness plan does not cover both validators. {_START_OVER}")
        return plan

    def _verified(self, plan):
        """Both validators' receipts, retained by Account."""
        raw = self.cluster.sql("account_service", f"""
SELECT json_agg(DISTINCT validator_id ORDER BY validator_id) FILTER (WHERE verification_receipt_sha256 IS NOT NULL),
       count(*) FILTER (WHERE verification_receipt_sha256 IS NULL)
FROM account_jwt_readiness_probe_entries WHERE rotation_operation_id='{exact_uuid(plan["operation"])}';""")
        validators, missing = raw.rsplit("|", 1)
        return validators != "" and json.loads(validators) == sorted(_VALIDATORS) and missing == "0"

    def _deliver(self, plan):
        request = message((1, f"{plan['operation']}:{plan['digest']}"))
        try:
            with self.cluster.forward(layout.ACCOUNT, 6565) as forward:
                self._send(forward.port, self.keys, _DELIVER, request, timeout=55, identity="harness")
        except OutcomeUnknown:
            pass  # Account's own receipts decide.
        if not self._verified(plan):
            raise OutcomeUnknown("The signer's readiness plan was sent once but not fully proven. "
                                 "Run the same command again within five minutes")
