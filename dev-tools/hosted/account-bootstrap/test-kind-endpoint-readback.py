"""Offline fixture endpoint readback tests (no API or network)."""

import hashlib
import json
import unittest
from copy import deepcopy
from uuid import UUID

from kind_endpoint_readback import (
    verify_kind_internal_endpoint_readback,
    verify_kind_off_cluster_dispositions,
)
from kind_receiver_lineage import VerifiedGameSessionPod


EXPECTED_ENDPOINT_PORTS = {
    "postgres": 5432,
    "redis-coord": 6379,
    "redis-cache": 6379,
    "minio": 9000,
    "gateway": 8443,
    "game-session-service": 8444,
}


def _uid(value):
    return str(UUID(int=value))


class KindInternalEndpointReadbackTest(unittest.TestCase):
    def setUp(self):
        self.namespace = "play-fixture"
        self.uid = _uid(1000)
        self.ns = {
            "apiVersion": "v1", "kind": "Namespace",
            "metadata": {"name": self.namespace, "uid": self.uid},
            "status": {"phase": "Active"},
        }
        self.pins = {}
        self.services = {}
        self.pods = {"apiVersion": "v1", "kind": "PodList", "metadata": {"resourceVersion": "31"}, "items": []}
        self.slices = {
            "apiVersion": "discovery.k8s.io/v1", "kind": "EndpointSliceList",
            "metadata": {"resourceVersion": "33", "continue": ""}, "items": [],
        }
        for i, (name, port) in enumerate(EXPECTED_ENDPOINT_PORTS.items(), 1):
            ip = f"10.44.0.{i}"
            cluster_ip = f"10.43.0.{i}"
            service, pod, endpoint = _uid(100 + i), _uid(200 + i), _uid(300 + i)
            # Test a second authored listener on the Gateway; it must not be silently ignored.
            ports = {f"tcp-{port}": port}
            if name == "game-session-service":
                ports["tcp-6565"] = 6565
            if name == "gateway":
                ports["tcp-8080"] = 8080
            self.pins[name] = {
                "serviceUid": service, "clusterIp": cluster_ip,
                "podUid": pod, "podIp": ip, "ports": ports,
            }
            selector = {"firemud.dev/workload": name}
            self.services[name] = {
                "apiVersion": "v1", "kind": "Service",
                "metadata": {"name": name, "namespace": self.namespace, "uid": service},
                "spec": {
                    "type": "ClusterIP", "selector": selector,
                    "clusterIP": cluster_ip, "clusterIPs": [cluster_ip], "ipFamilies": ["IPv4"],
                    "ports": [{"name": key, "protocol": "TCP", "port": value, "targetPort": key}
                              for key, value in ports.items()],
                },
            }
            self.pods["items"].append({
                # Raw typed API lists may omit GVK on their objects.
                "metadata": {
                    "name": name, "namespace": self.namespace, "uid": pod, "labels": selector,
                },
                "spec": {
                    "restartPolicy": "Never", "nodeName": "play-control-plane",
                    "containers": [{
                        "name": name,
                        "ports": [{"name": key, "protocol": "TCP", "containerPort": value}
                                  for key, value in ports.items()],
                    }],
                },
                "status": {
                    "phase": "Running", "podIP": ip, "podIPs": [{"ip": ip}],
                    "conditions": [{"type": "Ready", "status": "True"}],
                },
            })
            self.slices["items"].append({
                "metadata": {
                    "name": f"{name}-slice", "namespace": self.namespace, "uid": endpoint,
                    "labels": {
                        "kubernetes.io/service-name": name,
                        "endpointslice.kubernetes.io/managed-by": "endpointslice-controller.k8s.io",
                    },
                    "ownerReferences": [{
                        "apiVersion": "v1", "kind": "Service",
                        "name": name, "uid": service, "controller": True,
                    }],
                },
                "addressType": "IPv4",
                "ports": [{"name": key, "protocol": "TCP", "port": value}
                          for key, value in reversed(list(ports.items()))],
                "endpoints": [{
                    "addresses": [ip], "nodeName": "play-control-plane",
                    "targetRef": {"kind": "Pod", "name": name, "namespace": self.namespace, "uid": pod},
                    "conditions": {"ready": True, "serving": True, "terminating": False},
                }],
            })

    def test_game_session_pin_must_include_authored_grpc_listener(self):
        self.pins["game-session-service"]["ports"].pop("tcp-6565")
        with self.assertRaisesRegex(ValueError, "required internal TCP listener"):
            self._read()

    def _read(self, held_receiver=None):
        return verify_kind_internal_endpoint_readback(
            namespace=self.namespace, namespace_uid=self.uid, pins=self.pins,
            namespace_resource=self.ns, services=self.services,
            pod_list=self.pods, endpoint_slice_list=self.slices,
            held_game_session=held_receiver,
        )

    def test_pre_open_session_receiver_requires_exact_lineage_and_closed_traffic(self):
        pod = self.pods["items"][-1]
        endpoint = self.slices["items"][-1]["endpoints"][0]
        container_id = "containerd://" + "a" * 64
        replica = "game-session-service-pinned"
        replica_uid = _uid(9876)
        pod["metadata"]["name"] = replica + "-current"
        pod["metadata"]["ownerReferences"] = [
            {"apiVersion": "apps/v1", "name": replica, "uid": replica_uid,
             "controller": True, "kind": "ReplicaSet"}
        ]
        pod["spec"]["restartPolicy"] = "Always"
        pod["spec"]["containers"][0]["restartPolicy"] = "Never"
        pod["spec"]["containers"][0]["readinessProbe"] = {"exec": {"command": ["/bin/check-ready"]}}
        pod["status"]["conditions"][0]["status"] = "False"
        pod["status"]["containerStatuses"] = [
            {"name": "game-session-service", "containerID": container_id, "state": {"running": {}}}
        ]
        endpoint["targetRef"]["name"] = pod["metadata"]["name"]
        endpoint["conditions"] = {"ready": False, "serving": False, "terminating": False}
        held = VerifiedGameSessionPod(
            self.namespace, pod["metadata"]["name"], pod["metadata"]["uid"], pod["status"]["podIP"],
            container_id, replica, replica_uid, ("/bin/check-ready",),
        )
        historical = deepcopy(pod)
        historical["metadata"]["name"] = replica + "-expired"
        historical["metadata"]["uid"] = _uid(9976)
        historical["status"]["phase"] = "Failed"
        historical["status"]["containerStatuses"][0]["state"] = {"terminated": {}}
        self.pods["items"].append(historical)

        self.assertTrue(self._read(held)["game-session-service"]["trafficHeld"])
        endpoint["conditions"]["ready"] = True
        with self.assertRaisesRegex(ValueError, "readiness differs"):
            self._read(held)
        endpoint["conditions"]["ready"] = False
        pod["status"]["containerStatuses"][0]["containerID"] = "containerd://" + "b" * 64
        with self.assertRaisesRegex(ValueError, "independently pinned held receiver"):
            self._read(held)

    def test_ready_endpoint_allows_omitted_serving(self):
        for resource in self.slices["items"]:
            resource["endpoints"][0]["conditions"].pop("serving")
        self.assertEqual(set(self._read()), set(EXPECTED_ENDPOINT_PORTS))

    def test_exact_ready_api_views_yield_all_required_internal_pins(self):
        result = self._read()
        self.assertEqual(set(result), set(EXPECTED_ENDPOINT_PORTS))
        for name, pin in self.pins.items():
            self.assertEqual(
                {key: result[name][key] for key in pin}, pin
            )
            self.assertIn("endpointSliceUid", result[name])
        result["gateway"]["ports"]["tcp-8443"] = 1
        self.assertEqual(self.pins["gateway"]["ports"]["tcp-8443"], 8443)

    def test_rejects_shifted_namespace_or_unread_page(self):
        self.ns["metadata"]["uid"] = _uid(9876)
        with self.assertRaisesRegex(ValueError, "namespace differs"):
            self._read()
        self.ns["metadata"]["uid"] = self.uid
        self.slices["metadata"]["continue"] = "next page"
        with self.assertRaisesRegex(ValueError, "read is not complete"):
            self._read()

    def test_rejects_competing_slice_even_when_label_was_changed(self):
        rogue = deepcopy(self.slices["items"][0])
        rogue["metadata"]["labels"]["kubernetes.io/service-name"] = "not-postgres"
        rogue["metadata"]["uid"] = _uid(8877)
        self.slices["items"].append(rogue)
        with self.assertRaisesRegex(ValueError, "competing EndpointSlices"):
            self._read()

    def test_rejects_same_ip_with_a_replaced_pod_uid(self):
        self.pods["items"][0]["metadata"]["uid"] = _uid(8899)
        with self.assertRaisesRegex(ValueError, "ready fixed Pod"):
            self._read()

    def test_rejects_existing_pin_when_endpoint_ref_is_from_wrong_service(self):
        self.slices["items"][0]["endpoints"][0]["targetRef"]["uid"] = _uid(8899)
        with self.assertRaisesRegex(ValueError, "Pod ownership"):
            self._read()

    def test_rejects_route_without_required_bridge_port_or_named_target(self):
        self.services["gateway"]["spec"]["ports"][0]["targetPort"] = 8080
        with self.assertRaisesRegex(ValueError, "Service port mapping"):
            self._read()
        self.pins["gateway"]["ports"].pop("tcp-8443")
        with self.assertRaisesRegex(ValueError, "omit a required"):
            self._read()

    def test_rejects_deleting_endpoint_and_selector_expansion(self):
        endpoint = self.slices["items"][0]["endpoints"][0]
        endpoint["conditions"]["terminating"] = True
        with self.assertRaisesRegex(ValueError, "readiness differs"):
            self._read()
        endpoint["conditions"]["terminating"] = False
        rogue = deepcopy(self.pods["items"][0])
        rogue["metadata"]["name"] = "another-postgres"
        rogue["metadata"]["uid"] = _uid(9977)
        self.pods["items"].append(rogue)
        with self.assertRaisesRegex(ValueError, "selector does not select exactly one"):
            self._read()


class KindOffClusterDispositionTest(unittest.TestCase):
    def _verify(self, entries, *, plan=None, pin=None):
        witness = {
            "namespaceUid": _uid(1000), "installationId": "fixture-generation",
            "owner": "fixture-installation", "bindings": entries,
        }
        actual = hashlib.sha256(
            json.dumps(witness, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode()
        ).hexdigest()
        return verify_kind_off_cluster_dispositions(
            namespace_uid=_uid(1000), installation_id="fixture-generation", binding_names=list(entries) if plan is None else plan,
            owner="fixture-installation", pinned_sha256=pin or ("sha256:" + actual), witness=witness,
        )

    def test_pinned_explicit_absence_qualifies_but_block_stays_blocked(self):
        entries = {"vendor-a": {"disposition": "absent", "observedEndpoints": []}}
        self.assertTrue(self._verify(entries)["externalWitnessQualifies"])
        entries["vendor-b"] = {"disposition": "blocked", "observedEndpoints": []}
        self.assertEqual(self._verify(entries)["blocked"], ["vendor-b"])
        self.assertFalse(self._verify(entries)["externalWitnessQualifies"])

    def test_unwitnessed_empty_or_positive_external_binding_is_not_absence(self):
        with self.assertRaisesRegex(ValueError, "omits an explicit disposition"):
            self._verify({}, plan=["vendor-a"])
        with self.assertRaisesRegex(ValueError, "absence or block"):
            self._verify({"vendor-a": {"disposition": "absent", "observedEndpoints": ["different"]}})
        with self.assertRaisesRegex(ValueError, "pinned receipt"):
            self._verify({}, pin="sha256:" + "a" * 64)


if __name__ == "__main__":
    unittest.main()
