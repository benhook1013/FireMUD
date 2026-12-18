"""Keep the first qualified receiver identity across the installer subprocess boundary."""

import time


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


class InitialReceiverStage:
    """Resolve the one exact fresh receiver, before a Pod has been pinned."""

    def __init__(self, workload):
        self.workload = workload
        self.deployment = None
        self.replica_set_uid = None
        self.wait_reason = "Deployment not observed"

    def observe(self, deployment, replica_sets, pods):
        workload = self.workload
        metadata = deployment["metadata"]
        spec = deployment["spec"]
        if (metadata["name"] != workload or metadata.get("deletionTimestamp")
                or spec.get("replicas") != 1 or spec["strategy"]["type"] != "Recreate"):
            raise ValueError(f"Invalid fresh receiver Deployment: {workload}")
        pin = (metadata["uid"], metadata["generation"], spec["selector"], spec["template"])
        if self.deployment is None:
            self.deployment = pin
        elif self.deployment != pin:
            raise ValueError(f"Fresh receiver Deployment changed before Pod selection: {workload}")

        active = []
        for item in replica_sets:
            if _controller_uid(item, "Deployment") != pin[0]:
                raise ValueError(f"Foreign ReplicaSet at receiver staging: {workload}")
            count = item["spec"]["replicas"]
            if type(count) is not int or count not in (0, 1):
                raise ValueError(f"Invalid replica count at receiver staging: {workload}")
            if count == 1 and not item["metadata"].get("deletionTimestamp"):
                active.append(item)
        if len(active) > 1:
            raise ValueError(f"Multiple active ReplicaSets at receiver staging: {workload}")
        if not active:
            if self.replica_set_uid is not None or pods:
                raise ValueError(f"Receiver ReplicaSet disappeared or is unproven: {workload}")
            self.wait_reason = "exact ReplicaSet not visible"
            return None

        [replica_set] = active
        rs = replica_set["metadata"]
        if self.replica_set_uid is not None and self.replica_set_uid != rs["uid"]:
            raise ValueError(f"Receiver ReplicaSet changed before Pod selection: {workload}")
        template = replica_set["spec"]["template"]
        label = "pod-template-hash"
        hash_value = rs.get("labels", {}).get(label)
        if not hash_value or template["metadata"].get("labels", {}).get(label) != hash_value:
            raise ValueError(f"Missing exact receiver template hash: {workload}")
        dep_template = pin[3]
        labels = {key: value for key, value in template["metadata"]["labels"].items() if key != label}
        if (labels != dep_template["metadata"].get("labels", {}) or template["spec"] != dep_template["spec"]
                or template["metadata"].get("annotations", {}) != dep_template["metadata"].get("annotations", {})):
            raise ValueError(f"ReplicaSet diverges from authored receiver template: {workload}")
        self.replica_set_uid = rs["uid"]

        for pod in pods:
            if (_controller_uid(pod, "ReplicaSet") != rs["uid"]
                    or pod["metadata"].get("labels", {}).get(label) != hash_value):
                raise ValueError(f"Foreign or mismatched Pod at receiver staging: {workload}")
        running_cohort = [pod for pod in pods if not pod["metadata"].get("deletionTimestamp")]
        terminating = len(pods) - len(running_cohort)
        if len(running_cohort) > 1:
            raise ValueError(f"Multiple nondeleting exact receiver Pods: {workload}")
        if terminating:
            self.wait_reason = f"waiting for {terminating} same-ReplicaSet terminating receiver(s)"
            return None
        if not running_cohort or running_cohort[0]["status"].get("phase") != "Running":
            self.wait_reason = "exact receiver Pod is not Running"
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
    return True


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
