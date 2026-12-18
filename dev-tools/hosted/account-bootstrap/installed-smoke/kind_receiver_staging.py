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
