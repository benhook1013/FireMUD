"""Offline Kubernetes API fence for a private, disposable Kind PLAY run.

The run owner separately holds policy custody, host and node lifetime,
external stores and writers, and verifies Catalog. A fence supplies no
installation authority by itself.
"""

import json
import re
from copy import deepcopy
from dataclasses import dataclass

API = "admissionregistration.k8s.io/v1"
NAMESPACE = "dev"
DENIAL = "run-owned World installation API writes are held"
DNS_LABEL = r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
DNS_SUBDOMAIN = rf"{DNS_LABEL}(?:\.{DNS_LABEL})*"


@dataclass(frozen=True)
class FenceIdentity:
    uid: str
    generation: int | None


def _rule(scope, group, resources):
    return {
        "scope": scope,
        "apiGroups": [group],
        "apiVersions": ["v1"],
        "resources": resources.split(),
        "operations": ["CREATE", "UPDATE", "DELETE"],
    }


def render_fence(name, node, persistent_volumes):
    """Return the policy and binding for the exact dev namespace and backing objects."""
    if not re.fullmatch(DNS_LABEL, name):
        raise ValueError("mutation fence name must be a DNS label")
    volumes = sorted(persistent_volumes)
    if len(set(volumes)) != len(volumes):
        raise ValueError("protected persistent volume names must be distinct")
    if any(
        len(value) > 253 or not re.fullmatch(DNS_SUBDOMAIN, value) for value in [node, *volumes]
    ):
        raise ValueError("node and persistent volume pins must be DNS subdomains")

    # Kubernetes omits empty optional AdmissionRequest fields. Only a known
    # namespace or an API-supplied cluster object name can prove the request
    # out of scope; an unknown or inconsistent request identity stays held.
    has_namespace = "(has(request.namespace) && request.namespace != '')"
    resource = "request.resource.resource"
    cluster_resource = f"{resource} in ['namespaces', 'nodes', 'persistentvolumes']"
    # The apiserver supplies the target name as request.namespace on a
    # named Namespace CREATE. Other namespace-bearing cluster requests
    # are inconsistent; this exception does not exempt the held Namespace.
    named_namespace_create = (
        f"({resource} == 'namespaces' && request.operation == 'CREATE' && "
        "(!has(request.subResource) || request.subResource == '') && request.namespace == request.name)"
    )
    scoped = (
        f"{cluster_resource} ? (!has(request.name) || request.name == '' || "
        f"({has_namespace} && !{named_namespace_create}) || "
        f"({resource} == 'namespaces' && request.name == '{NAMESPACE}') || "
        f"({resource} == 'nodes' && request.name == {json.dumps(node)}) || "
        f"({resource} == 'persistentvolumes' && request.name in {json.dumps(volumes)})) : "
        f"(!{has_namespace} || request.namespace == '{NAMESPACE}')"
    )
    policy = {
        "apiVersion": API,
        "kind": "ValidatingAdmissionPolicy",
        "metadata": {"name": name},
        "spec": {
            "failurePolicy": "Fail",
            "matchConstraints": {
                "matchPolicy": "Equivalent",
                "resourceRules": [
                    _rule(
                        "Namespaced",
                        "apps",
                        "deployments deployments/scale replicasets replicasets/scale "
                        "statefulsets statefulsets/scale daemonsets",
                    ),
                    _rule("Namespaced", "batch", "jobs cronjobs"),
                    _rule(
                        "Namespaced",
                        "",
                        "pods pods/eviction pods/binding pods/ephemeralcontainers pods/resize "
                        "bindings replicationcontrollers replicationcontrollers/scale "
                        "configmaps secrets services endpoints persistentvolumeclaims",
                    ),
                    _rule("Namespaced", "discovery.k8s.io", "endpointslices"),
                    _rule("Cluster", "", "namespaces namespaces/finalize nodes persistentvolumes"),
                ],
            },
            "matchConditions": [{"name": "exact-installation-scope", "expression": scoped}],
            "validations": [{"expression": "false", "message": DENIAL, "reason": "Forbidden"}],
        },
    }
    binding = {
        "apiVersion": API,
        "kind": "ValidatingAdmissionPolicyBinding",
        "metadata": {"name": name},
        "spec": {"policyName": name, "validationActions": ["Deny"]},
    }
    return policy, binding


def denial_probe(policy):
    """Return the ConfigMap the run owner submits with dryRun=All."""
    return {
        "apiVersion": "v1",
        "kind": "ConfigMap",
        "metadata": {"namespace": NAMESPACE, "name": f"{policy['metadata']['name']}-probe"},
    }


def _without_empty_selectors(spec):
    # Kubernetes can default absent selectors to empty LabelSelectors.
    normalized = deepcopy(spec)
    for key in ("matchConstraints", "matchResources"):
        match = normalized.get(key)
        if isinstance(match, dict):
            for selector in ("namespaceSelector", "objectSelector"):
                if match.get(selector) == {}:
                    match.pop(selector)
    return normalized


def _verify_object(expected, actual, identity):
    metadata = actual.get("metadata", {})
    generation = metadata.get("generation")
    spec = actual.get("spec")
    if (
        actual.get("apiVersion") != expected["apiVersion"]
        or actual.get("kind") != expected["kind"]
        or metadata.get("name") != expected["metadata"]["name"]
        or metadata.get("namespace", "")
        or "deletionTimestamp" in metadata
        or not isinstance(identity.uid, str)
        or not identity.uid
        or metadata.get("uid") != identity.uid
        or (generation is not None and (type(generation) is not int or generation < 1))
        or type(generation) is not type(identity.generation)
        or generation != identity.generation
        or not isinstance(spec, dict)
        or _without_empty_selectors(spec) != expected["spec"]
    ):
        raise ValueError(f"{expected['kind']} identity or spec differs from its owner pin")


def verify_fence(expected, actual, policy_identity, binding_identity, dry_run_status):
    """Check readbacks and the response to the exact server-side dry-run CREATE.

    The caller owns the provenance and freshness of these observations.
    """
    policy, binding = expected
    applied_policy, applied_binding = actual
    if type(policy_identity.generation) is not int or policy_identity.generation < 1:
        raise ValueError("policy generation must be a positive API generation")
    if type(binding_identity.generation) is not int or binding_identity.generation < 1:
        raise ValueError("binding generation must be a positive API generation")
    _verify_object(policy, applied_policy, policy_identity)
    _verify_object(binding, applied_binding, binding_identity)
    policy_name = policy["metadata"]["name"]
    binding_name = binding["metadata"]["name"]
    probe_name = denial_probe(policy)["metadata"]["name"]
    diagnostic = (
        f"ValidatingAdmissionPolicy '{policy_name}' with binding '{binding_name}' "
        f"denied request: {DENIAL}"
    )
    details = dry_run_status.get("details", {})
    if (
        dry_run_status.get("kind") != "Status"
        or dry_run_status.get("apiVersion") != "v1"
        or dry_run_status.get("status") != "Failure"
        or dry_run_status.get("reason") != "Forbidden"
        or dry_run_status.get("code") != 403
        or details.get("group", "") != ""
        or details.get("kind") != "configmaps"
        or details.get("name") != probe_name
        or dry_run_status.get("message") != f'configmaps "{probe_name}" is forbidden: {diagnostic}'
    ):
        raise ValueError("dry-run response did not report the exact admission fence denial")
