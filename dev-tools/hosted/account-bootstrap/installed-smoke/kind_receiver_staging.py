"""Keep the first qualified receiver identity across the installer subprocess boundary."""

import time
from collections import Counter
from copy import deepcopy

_POD_FAILURE_REASONS = frozenset((
    "DeadlineExceeded", "Evicted", "NodeLost", "Preempted", "Shutdown",
    "UnexpectedAdmissionError",
))
_SCHEDULING_REASONS = frozenset(("SchedulingGated", "Unschedulable"))
_CONTAINER_TERMINATION_REASONS = frozenset((
    "Completed", "ContainerCannotRun", "Error", "OOMKilled", "StartError",
))


def _controller_uid(obj, kind):
    references = [item for item in obj["metadata"].get("ownerReferences", []) if item.get("controller")]
    if len(references) != 1 or references[0].get("kind") != kind or not references[0].get("uid"):
        raise ValueError(f"Receiver requires one {kind} controller")
    return references[0]["uid"]


def receiver_staging_pin(deployment, pod, workload):
    if deployment["metadata"]["name"] != workload or deployment["metadata"].get("deletionTimestamp"):
        raise ValueError(f"Invalid staged Deployment: {workload}")
    return {
        "deployment": deployment["metadata"]["uid"],
        "generation": deployment["metadata"]["generation"],
        "selector": deployment["spec"]["selector"]["matchLabels"],
        "replicaset": _controller_uid(pod, "ReplicaSet"),
        "pod": pod["metadata"]["uid"],
    }


def receiver_pod_cohort(pods, *, strict):
    """Before exact qualification, never turn a seen unsafe object into an empty list."""
    if strict:
        return list(pods)
    return [
        pod for pod in pods
        if pod["status"].get("phase") == "Running" and not pod["metadata"].get("deletionTimestamp")
    ]


def _object_identity(obj, api, kind, namespace, *, deleting=False):
    meta = obj["metadata"]
    if (obj.get("apiVersion") != api or obj.get("kind") != kind or meta.get("namespace") != namespace
            or not all(isinstance(meta.get(key), str) and meta[key] for key in ("uid", "name"))
            or (not deleting and meta.get("deletionTimestamp"))):
        raise ValueError(f"Invalid {kind} identity at receiver staging")
    return meta


def _has_exact_controller(meta, kind, name, uid):
    owners = meta.get("ownerReferences")
    if not isinstance(owners, list) or len(owners) != 1:
        return False
    owner = owners[0]
    return (owner.get("apiVersion") == "apps/v1" and owner.get("kind") == kind
            and owner.get("name") == name and owner.get("uid") == uid and owner.get("controller") is True)


def _receiver_lifecycle_evidence(replica_set, pods):
    """Summarize an already validated cohort without printing object identities or fields."""
    annotations = replica_set["metadata"].get("annotations")
    revision = annotations.get("deployment.kubernetes.io/revision") if isinstance(annotations, dict) else None
    if (not isinstance(revision, str) or not 1 <= len(revision) <= 18
            or any(digit not in "0123456789" for digit in revision)):
        revision = "unknown"

    states = Counter()
    failures = Counter()
    for pod in pods:
        deleting = bool(pod["metadata"].get("deletionTimestamp"))
        status = pod.get("status")
        status = status if isinstance(status, dict) else {}
        phase = status.get("phase")
        if phase not in ("Pending", "Running", "Succeeded", "Failed", "Unknown"):
            phase = "unknown"
        conditions = status.get("conditions")
        ready = [
            condition.get("status") for condition in conditions
            if isinstance(condition, dict) and condition.get("type") == "Ready"
        ] if isinstance(conditions, list) else []
        readiness = ready[0] if len(ready) == 1 and ready[0] in ("True", "False", "Unknown") else "unknown"
        states[phase, readiness, deleting] += 1
        reason = status.get("reason")
        if isinstance(reason, str) and reason in _POD_FAILURE_REASONS:
            failures[f"{phase}/PodReason={reason}"] += 1
        for condition in conditions if isinstance(conditions, list) else ():
            if (isinstance(condition, dict) and condition.get("type") == "PodScheduled"
                    and condition.get("status") == "False"):
                reason = condition.get("reason")
                if isinstance(reason, str) and reason in _SCHEDULING_REASONS:
                    failures[f"{phase}/SchedulingReason={reason}"] += 1
        for key in ("initContainerStatuses", "containerStatuses"):
            containers = status.get(key)
            for container in containers if isinstance(containers, list) else ():
                if not isinstance(container, dict):
                    continue
                for source in ("state", "lastState"):
                    state = container.get(source)
                    terminated = state.get("terminated") if isinstance(state, dict) else None
                    if not isinstance(terminated, dict):
                        continue
                    reason = terminated.get("reason")
                    exit_code = terminated.get("exitCode")
                    reason = (reason if isinstance(reason, str) and reason in _CONTAINER_TERMINATION_REASONS
                              else "unknown")
                    exit_code = exit_code if type(exit_code) is int and 0 <= exit_code <= 255 else "unknown"
                    failures[f"{phase}/{key}/{source}={reason}/exit={exit_code}"] += 1
    summary = ",".join(
        f"{phase}/Ready={ready}/deleting={str(deleting).lower()}:{count}"
        for (phase, ready, deleting), count in sorted(states.items())
    )
    result = (
        f"candidates={len(pods)} replicaSets=1 revision={revision} "
        f"ownership=exact-deployment-and-replicaset states=[{summary}]"
    )
    if failures:
        result += " details=[" + ",".join(f"{failure}:{count}" for failure, count in sorted(failures.items())) + "]"
    return result

class InitialReceiverStage:
    """Resolve the one exact fresh receiver, before a Pod has been pinned."""

    def __init__(self, workload, namespace="dev"):
        self.workload = workload
        self.namespace = namespace
        self.deployment = None
        self.replica_set = None
        self.wait_reason = "Deployment not observed"

    def observe(self, deployment, replica_sets, pods):
        workload = self.workload
        metadata = _object_identity(deployment, "apps/v1", "Deployment", self.namespace)
        spec = deployment["spec"]
        labels = spec["selector"]["matchLabels"]
        label = "pod-template-hash"
        if (metadata["name"] != workload or metadata.get("ownerReferences")
                or type(metadata.get("generation")) is not int or metadata["generation"] < 1
                or type(spec.get("replicas")) is not int or spec["replicas"] != 1
                or spec["strategy"]["type"] != "Recreate" or not labels or label in labels
                or spec["selector"] != {"matchLabels": labels}):
            raise ValueError(f"Invalid fresh receiver Deployment: {workload}")
        pin = (metadata["uid"], metadata["generation"], spec["selector"], spec["template"])
        if self.deployment is None:
            self.deployment = deepcopy(pin)
        elif self.deployment != pin:
            raise ValueError(f"Fresh receiver Deployment changed before Pod selection: {workload}")

        if not replica_sets:
            if self.replica_set is not None or pods:
                raise ValueError(f"Receiver ReplicaSet disappeared or is unproven: {workload}")
            self.wait_reason = "exact ReplicaSet not visible"
            return None
        if len(replica_sets) != 1:
            raise ValueError(f"Multiple ReplicaSets at fresh receiver staging: {workload}")

        [replica_set] = replica_sets
        rs = _object_identity(replica_set, "apps/v1", "ReplicaSet", self.namespace)
        rs_spec = replica_set["spec"]
        hash_value = rs.get("labels", {}).get(label)
        rs_pin = (rs["name"], rs["uid"], rs.get("generation"), rs_spec["selector"], rs_spec["template"])
        if self.replica_set is not None and self.replica_set != rs_pin:
            raise ValueError(f"Receiver ReplicaSet changed before Pod selection: {workload}")
        if (not _has_exact_controller(rs, "Deployment", workload, pin[0])
                or type(rs.get("generation")) is not int or rs["generation"] < 1
                or type(rs_spec.get("replicas")) is not int or rs_spec["replicas"] != 1):
            raise ValueError(f"Invalid receiver ReplicaSet authority: {workload}")
        if (not isinstance(hash_value, str) or not hash_value or rs["name"] != f"{workload}-{hash_value}"
                or rs_spec["selector"] != {"matchLabels": {**labels, label: hash_value}}
                or any(rs.get("labels", {}).get(key) != value for key, value in labels.items())):
            raise ValueError(f"Invalid exact receiver ReplicaSet selector or hash: {workload}")
        template = deepcopy(rs_spec["template"])
        expected_template = deepcopy(pin[3])
        expected_template["metadata"]["labels"][label] = hash_value
        # Kubernetes serializes an unset embedded ObjectMeta creation timestamp as null.
        for value in (template, expected_template):
            if value["metadata"].get("creationTimestamp") is None:
                value["metadata"].pop("creationTimestamp", None)
        if template != expected_template:
            raise ValueError(f"ReplicaSet diverges from authored receiver template: {workload}")
        self.replica_set = deepcopy(rs_pin)

        observed_names, observed_uids = set(), set()
        for pod in pods:
            pod_meta = _object_identity(pod, "v1", "Pod", self.namespace, deleting=True)
            if (not _has_exact_controller(pod_meta, "ReplicaSet", rs["name"], rs["uid"])
                    or any(pod_meta.get("labels", {}).get(key) != value
                           for key, value in rs_spec["selector"]["matchLabels"].items())
                    or pod_meta["name"] in observed_names or pod_meta["uid"] in observed_uids):
                raise ValueError(f"Foreign or mismatched Pod at receiver staging: {workload}")
            observed_names.add(pod_meta["name"])
            observed_uids.add(pod_meta["uid"])
        running_cohort = [pod for pod in pods if not pod["metadata"].get("deletionTimestamp")]
        terminating = len(pods) - len(running_cohort)
        if len(running_cohort) > 1:
            evidence = _receiver_lifecycle_evidence(replica_set, pods)
            raise ValueError(f"Multiple nondeleting exact receiver Pods: {workload}; {evidence}")
        if terminating:
            self.wait_reason = f"waiting for {terminating} same-ReplicaSet terminating receiver(s)"
            return None
        if not running_cohort or running_cohort[0]["status"].get("phase") != "Running":
            evidence = _receiver_lifecycle_evidence(replica_set, running_cohort)
            self.wait_reason = f"exact receiver Pod is not Running; {evidence}"
            return None
        [pod] = running_cohort
        return deployment, pod


def exact_staged_receiver(workload, row, expected):
    deployment, replica_set, pods = row
    if (deployment["metadata"]["uid"] != expected["deployment"]
            or deployment["metadata"]["generation"] != expected["generation"]
            or deployment["spec"]["selector"]["matchLabels"] != expected["selector"]
            or deployment["metadata"].get("deletionTimestamp")
            or replica_set["metadata"]["uid"] != expected["replicaset"]
            or _controller_uid(replica_set, "Deployment") != expected["deployment"]):
        raise ValueError(f"Staged Deployment or ReplicaSet identity changed: {workload}")
    if not pods:
        return False
    if (len(pods) != 1 or pods[0]["metadata"]["uid"] != expected["pod"]
            or _controller_uid(pods[0], "ReplicaSet") != expected["replicaset"]):
        raise ValueError(f"Staged Pod identity changed: {workload}")
    pod = pods[0]
    if pod["metadata"].get("deletionTimestamp") or pod["status"].get("phase") != "Running":
        raise ValueError(f"Staged Pod is not the original Running receiver: {workload}")
    # The installed qualifier pins one replica for each of these workloads.
    status = deployment.get("status", {})
    return (status.get("observedGeneration") == expected["generation"]
            and status.get("updatedReplicas") == 1)


def wait_for_staged_receivers(observe, expected, check, *, seconds, clock=time.monotonic, pause=time.sleep):
    deadline = clock() + seconds
    while True:
        found = observe(deadline)
        pending = [
            workload for workload, row in found.items()
            if not check(workload, row, expected[workload])
        ]
        remaining = deadline - clock()
        if not pending and remaining > 0:
            return found
        if remaining <= 0:
            detail = ", ".join(pending) if pending else "observation deadline"
            raise TimeoutError(f"Exact staged receiver visibility unavailable: {detail}")
        pause(min(0.25, remaining))
