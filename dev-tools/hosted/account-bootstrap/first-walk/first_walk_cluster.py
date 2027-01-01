"""The dedicated Kind cluster and every read or change the install tool makes in it."""

import json
import os
import re
import select
import subprocess
import time
from contextlib import contextmanager, suppress
from ipaddress import IPv4Address
from threading import Timer
from uuid import uuid4

import first_walk_layout as layout
from kind_native_backing import require, run, uid, write_private
from kind_smoke_scope import DOCKER_ARGV_PREFIX, InstalledSmokeScope, RetainedPod, _container, port_forward

_PINNED_NODE_IMAGE = re.compile(r"kindest/node:v[0-9]+\.[0-9]+\.[0-9]+@sha256:[0-9a-f]{64}")
# Kind chooses its Docker by itself, so it is told the one that every check here asks.
_KIND_ENVIRONMENT = ("env", "-u", "DOCKER_CONTEXT", "-u", "DOCKER_TLS_VERIFY", "-u", "DOCKER_CERT_PATH",
                     f"DOCKER_HOST={DOCKER_ARGV_PREFIX[2]}", "KIND_EXPERIMENTAL_PROVIDER=docker")
_PSQL = 'IFS= read -r PGPASSWORD; export PGPASSWORD; exec psql "$@"'
_COPY = layout.NODE_DATA + "-before-update"
_IDENTITY = "/var/lib/etcd/firemud-backup.db"  # Etcd's own Pod can write only there.
_MARKER = "cluster-marker"  # Written before the cluster exists, in the folder only its node mounts.
_API_POLICY = "playable-dev-kubernetes-api"
_SESSION_SECONDS = 30  # How long an open database session may take to answer or to end.


def _restore_path(slot):
    require(type(slot) is int and slot in (0, 1), "Unknown restore copy")
    return f"{_COPY}.restore-{slot}"


def require_no_kind_cluster(kind, node_image, *, runner=run):
    """What must hold before the cluster is created. It changes nothing, so it can be repeated."""
    require(_PINNED_NODE_IMAGE.fullmatch(node_image) is not None, "A pinned kindest/node image is required")
    require(layout.CLUSTER not in runner([*_KIND_ENVIRONMENT, str(kind), "get", "clusters"]).split(),
            "The cluster already exists but this folder did not finish creating it; see the README")


def create_kind_cluster(folder, kind, node_image, marker, *, runner=run):
    """Create the one dedicated cluster. Kind refuses a name that exists, so no other cluster is ever adopted."""
    owner = folder / "owner"
    for path in (owner, owner / "initial-account"):
        path.mkdir(mode=0o700, exist_ok=True)
    if not (owner / _MARKER).exists():
        write_private(owner / _MARKER, marker + "\n")
    config = {
        "kind": "Cluster",
        "apiVersion": "kind.x-k8s.io/v1alpha4",
        "networking": {"apiServerAddress": "127.0.0.1"},
        "nodes": [{
            "role": "control-plane",
            "extraMounts": [{"hostPath": str(owner), "containerPath": layout.NODE_OWNER, "readOnly": True}],
        }],
    }
    runner(
        [*_KIND_ENVIRONMENT, str(kind), "create", "cluster", "--name", layout.CLUSTER, "--config", "-",
         "--image", node_image, "--kubeconfig", str(folder / "kubeconfig"), "--wait", "120s"],
        json.dumps(config), timeout=300,
    )
    (folder / "kubeconfig").chmod(0o600)


def start_own_node(created, *, runner=run, container=_container):
    """After a machine or Docker restart the node may be stopped. Only this folder's own node is ever started."""
    node = container(layout.NODE)
    require(node["Id"] == created, "The dedicated Kind node is not the one this folder created")
    if not node["State"]["Running"]:
        runner([*DOCKER_ARGV_PREFIX, "start", created], None)


def delete_own_cluster(folder, kind, marker, *, created=None, runner=run, container=_container):
    """Delete the one cluster this folder created. Every other cluster and kubectl context stays untouched."""
    label = f"label=io.x-k8s.kind.cluster={layout.CLUSTER}"
    nodes = runner([*DOCKER_ARGV_PREFIX, "ps", "--all", "--no-trunc", "--quiet", "--filter", label], None).split()
    if not nodes:
        return False
    node = container(layout.NODE)
    mounts = [(row["Type"], row["Source"], row["RW"]) for row in node["Mounts"]
              if row["Destination"] == layout.NODE_OWNER]
    path = folder / "owner" / _MARKER
    require(
        nodes == [node["Id"]] and node["Config"]["Labels"].get("io.x-k8s.kind.cluster") == layout.CLUSTER
        and mounts == [("bind", str(folder / "owner"), False)] and created in (None, node["Id"])
        and path.is_file() and path.read_text(encoding="ascii") == marker + "\n",
        "This folder cannot prove that it created the cluster firemud-playable-dev; nothing was deleted")
    runner([*_KIND_ENVIRONMENT, str(kind), "delete", "cluster", "--name", layout.CLUSTER,
            "--kubeconfig", str(folder / "kubeconfig")], None, timeout=180)
    return True


class FirstWalkCluster:
    """Reads are free. Every change goes through ``change``, which first calls ``before_change``."""

    def __init__(self, folder, scope, cluster_uid, *, runner=run, before_change, administrator=None, address=None):
        self.administrator = administrator
        self.folder = folder
        self.scope = scope
        self.address = address
        self.cluster_uid = uid(cluster_uid)
        self.namespace_uid = uid(scope.namespace_uid)
        self._run = runner
        self._before_change = before_change
        self.kube = list(scope.kubectl())
        self.dock = [*DOCKER_ARGV_PREFIX, "exec", "-i", scope.container_id]
        self.ctr = [*self.dock, "ctr", "-n", "k8s.io"]

    @classmethod
    def bind(cls, folder, pinned, *, runner=run, before_change, administrator=None, container=_container):
        """Bind to the exact cluster this folder created; ``pinned`` is its retained cluster receipt."""
        node = container(layout.NODE)
        require(
            node["State"]["Running"] is True
            and node["Config"]["Labels"].get("io.x-k8s.kind.cluster") == layout.CLUSTER
            and node["Id"] == pinned["containerId"],
            "The dedicated Kind node is stopped or is not the one this folder created",
        )
        scope = InstalledSmokeScope(
            folder, None, layout.CLUSTER, layout.NODE, node["Id"], pinned["nodeUid"], pinned["namespaceUid"],
            folder / "kubeconfig", layout.NAMESPACE,
        )
        cluster = cls(folder, scope, pinned["clusterUid"], runner=runner, before_change=before_change,
                      administrator=administrator, address=_address_of(node))
        require(cluster.identities() == {key: pinned[key] for key in ("clusterUid", "namespaceUid", "nodeUid")},
                "The cluster, namespace or node was replaced")
        return cluster

    def identities(self):
        return {
            "clusterUid": self.get("namespace", "kube-system")["metadata"]["uid"],
            "namespaceUid": self.get("namespace", layout.NAMESPACE)["metadata"]["uid"],
            "nodeUid": self.get("node", layout.NODE)["metadata"]["uid"],
        }

    # Reads

    def read(self, *args, body=None, timeout=50):
        return self._run([*self.kube, *args], body, timeout=timeout)

    def get(self, kind, name):
        return json.loads(self.read("get", kind, name, "-o", "json"))

    def find(self, kind, name):
        raw = self.read("get", kind, name, "--ignore-not-found", "-o", "json")
        return json.loads(raw) if raw.strip() else None

    def items(self, kind, selector=None):
        chosen = () if selector is None else ("-l", selector)
        return json.loads(self.read("get", kind, *chosen, "-o", "json"))["items"]

    def pod_of(self, deployment):
        """The one running, ready Pod of a Deployment's present template, proven through its ReplicaSet."""
        live = self.get("deployment", deployment)
        pods = self.items("pods", f"app={deployment}")
        if deployment == layout.GAME_SESSION:
            # A terminating process can still be finishing its work.
            require(not any(pod["metadata"].get("deletionTimestamp") for pod in pods),
                    "Game Session is still stopping")
        else:
            pods = [pod for pod in pods if not pod["metadata"].get("deletionTimestamp")]
        require(len(pods) == 1, f"Expected exactly one {deployment} Pod")
        (pod,) = pods
        (replica_set,) = pod["metadata"]["ownerReferences"]
        (owner,) = self.get("replicaset", replica_set["name"])["metadata"]["ownerReferences"]
        # A new Pod has no node and no container status at first.
        statuses = pod["status"].get("containerStatuses") or ()
        require(
            owner["uid"] == live["metadata"]["uid"]
            and live["status"].get("observedGeneration") == live["metadata"]["generation"]
            and live["status"].get("updatedReplicas") == 1
            and [status["ready"] for status in statuses] == [True]
            and pod["spec"].get("nodeName") == layout.NODE
            and pod["spec"]["containers"][0]["image"] == live["spec"]["template"]["spec"]["containers"][0]["image"],
            f"The {deployment} Pod is not the ready one its Deployment describes",
        )
        return live, pod

    def running(self, deployment):
        """Whether a ready Pod exists now. It may be about to change."""
        return any(
            row["type"] == "Ready" and row["status"] == "True"
            for pod in self.items("pods", f"app={deployment}") if not pod["metadata"].get("deletionTimestamp")
            for row in pod.get("status", {}).get("conditions", ()))

    def first_walk_up(self, deployment):
        """The service's own answer about its private listeners."""
        try:
            raw = self.exec(deployment, "curl", "--silent", "--max-time", "10",
                            "http://127.0.0.1:8080/actuator/health/firstWalk")
            return json.loads(raw).get("status") == "UP"
        except (RuntimeError, subprocess.SubprocessError, ValueError, AttributeError):
            return False

    def exec(self, deployment, *command, body=None, timeout=30):
        """Run a read inside a workload. Secrets go through ``body``, never through arguments."""
        return self.read("exec", "-i", f"deployment/{deployment}", "--", *command, body=body, timeout=timeout)

    def _psql(self, send, database, statement, timeout):
        """The administrator's password and the statement both go through standard input."""
        return send(
            "exec", "-i", "deployment/postgres", "--", "sh", "-ceu",
            _PSQL, "psql",
            "-XqAt", "-U", "postgres", "-d", database, "-v", "ON_ERROR_STOP=1",
            body=self.administrator() + "\n" + statement + "\n", timeout=timeout,
        ).strip()

    def sql(self, database, statement, timeout=30):
        return self._psql(self.read, database, _one_read(database, statement), timeout)

    def admin_sql(self, database, statement, timeout=60):
        return self._psql(self.change, database, statement, timeout)

    def uncovered_sql(self, database, statement, timeout=60):
        """A change to a row that the registration says nothing about, so the registration stays active."""
        return self._psql(self.read, database, statement, timeout)

    def _open_session(self, database):
        return subprocess.Popen(
            [*self.kube, "exec", "-i", "deployment/postgres", "--", "sh", "-ceu", _PSQL, "psql",
             "-XqAt", "-U", "postgres", "-d", database, "-v", "ON_ERROR_STOP=1"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)

    @contextmanager
    def kept_reads(self, database):
        """``sql`` for many small reads: one database session stays open, and every read is its own transaction."""
        reads = _KeptReads(lambda: self._open_session(database), self.administrator, database)
        try:
            yield reads.sql
        finally:
            reads.close()

    @contextmanager
    def locked_session(self, database, lock, *, seconds=60):
        """Hold one exclusive advisory lock in an open database session."""
        session = self._open_session(database)
        try:
            require(re.fullmatch(r"[A-Za-z0-9:/_-]+", lock) is not None, "Invalid lock name")
            try:
                session.stdin.write(f"{self.administrator()}\nSET lock_timeout='{seconds}s';\n"
                                    f"SELECT pg_advisory_lock(hashtextextended('{lock}', 0));\nSELECT 'held';\n")
                session.stdin.flush()
            except OSError:
                raise RuntimeError(
                    "The database session ended before the change was finished; run the same command again"
                ) from None
            require(_answers(session, "held", seconds + _SESSION_SECONDS),
                    "Account is still using Coordination Redis for a tenant, or the database does not answer; "
                    "run the same command again")
            yield
            try:
                session.stdin.write("SELECT 'still held';\n")
                session.stdin.flush()
            except OSError:
                raise RuntimeError(
                    "The database session ended before the change was finished; run the same command again"
                ) from None
            require(_answers(session, "still held", _SESSION_SECONDS),
                    "The database session ended before the change was finished; run the same command again")
        finally:
            with suppress(OSError):  # It ended first; the checks above already said so.
                session.stdin.close()
            try:
                session.wait(timeout=_SESSION_SECONDS)
            except subprocess.TimeoutExpired:
                session.kill()
                session.wait()
            session.stdout.close()

    def node_empty(self, *names):
        paths = [f"{layout.NODE_DATA}/{name}" for name in names]
        return not self._run([*self.dock, "find", *paths, "-mindepth", "1", "-print", "-quit"], None).strip()

    def empty_node(self, *names):
        paths = [f"{layout.NODE_DATA}/{name}" for name in names]
        self.change_node("find", *paths, "-mindepth", "1", "-delete")

    def node_stat(self, *names, style="%d:%i:%u:%g:%a"):
        paths = [f"{layout.NODE_DATA}/{name}" for name in names]
        return self._run([*self.dock, "stat", "-c", style, "--", *paths], None).split()

    @contextmanager
    def forward(self, deployment, port):
        """A loopback forward to the current Pod; operator listeners are reachable in no other way."""
        _, pod = self.pod_of(deployment)
        with port_forward(self.scope, RetainedPod.read(self.scope, pod["metadata"]["name"]), port) as forwarded:
            yield forwarded

    # Changes

    def change(self, *args, body=None, timeout=50):
        self._before_change()
        return self._run([*self.kube, *args], body, timeout=timeout)

    def change_node(self, *command, timeout=50):
        self._before_change()
        return self._run(self._only_writer(*command), None, timeout=timeout)

    def _only_writer(self, *command):
        """One writer of the data or its copy at a time. The writer holds the lock itself, because it goes on in the
        node when the ``docker`` that started it is killed. It never queues for the lock: it could then still run
        after this tool has given up on it."""
        self.wait_for_writer()
        return [*self.dock, "flock", "--nonblock", _COPY + ".lock", *command]

    def wait_for_writer(self, seconds=600):
        """Until a writer that an interrupted command left in the node has ended."""
        deadline = time.monotonic() + seconds
        while self._run([*self.dock, "sh", "-c", f"flock --nonblock {_COPY}.lock true && echo free || echo busy"],
                        None).strip() != "free":
            require(time.monotonic() < deadline, "An interrupted command still writes data inside the node. "
                                                 "Wait for it to end and run the same command again")
            time.sleep(1)

    def apply(self, objects, *, force=False, only_try=False, output="name"):
        """Server-side apply through standard input, so no Secret reaches argv or an annotation.

        ``only_try`` asks Kubernetes whether it would accept the objects and changes nothing.
        """
        if not objects:  # kubectl calls that an error.
            return
        options = [*(["--force-conflicts"] if force or only_try else []), *(["--dry-run=server"] if only_try else [])]
        send = self.read if only_try else self.change
        return send("apply", "--server-side", "--field-manager=firemud-first-walk-install", *options, "-f", "-",
                    "-o", output, body="".join("---\n" + json.dumps(row, sort_keys=True) + "\n" for row in objects),
                    timeout=120)

    def would_become(self, row):
        """The object that applying this would leave, as Kubernetes itself works it out. Nothing changes."""
        return json.loads(self.apply([row], only_try=True, output="json"))

    def start(self, *deployments, timeout=360):
        if layout.GAME_SESSION in deployments:
            live = self.get("deployment", layout.GAME_SESSION)
            pods = self.items("pods", f"app={layout.GAME_SESSION}")
            # Allow a repeat of an interrupted start, never restart across an unfinished stop.
            require(live["spec"]["replicas"] in (0, 1) and len(pods) <= live["spec"]["replicas"]
                    and not any(pod["metadata"].get("deletionTimestamp") for pod in pods),
                    "Wait for the previous Game Session Pod to stop before starting it again")
        for name in deployments:
            self.change("scale", f"deployment/{name}", "--replicas=1")
        for name in deployments:
            self.read("rollout", "status", f"deployment/{name}", f"--timeout={timeout}s", timeout=timeout + 15)
            self.pod_of(name)

    def stop(self, *deployments):
        for name in deployments:
            self.change("scale", f"deployment/{name}", "--replicas=0")
        for name in deployments:
            self.read("wait", "--for=delete", "pod", "-l", f"app={name}", "--timeout=120s", timeout=135)

    # A copy of all retained data inside the node, made and put back while nothing uses the data

    def data_bytes(self):
        return int(self._run([*self.dock, "du", "-s", "-B1", layout.NODE_DATA], None, timeout=60).split()[0])

    def data_can_be_copied(self, at_least=0):
        """``at_least`` is the size of other data that comes in its place."""
        free = self._run([*self.dock, "df", "-B1", "--output=avail", layout.NODE_DATA], None).split()[-1]
        return int(free) > 3 * max(self.data_bytes(), at_least)

    def copy_data(self):
        """The copy gets its final name only when it is complete."""
        self.forget_copy()
        pending = _COPY + ".pending"
        self.change_node("sh", "-ceu", (
            f"cp -a {layout.NODE_DATA} {pending}; sync -f {pending}; mv {pending} {_COPY}; sync -f {_COPY}"),
            timeout=600)

    def has_copy(self):
        """Whether a complete copy exists, also after one was cut off: only then can the stores start."""
        self.wait_for_writer()
        return self._run([*self.dock, "sh", "-c", f"test -d {_COPY} && echo yes || echo no"], None).strip() == "yes"

    def copy_is_whole(self, slot=None):
        """Whether it holds what each store can't start without. Its complete bytes are checked by their digest."""
        needed = ["postgres/data/PG_VERSION", *(f"{name}/appendonlydir/appendonly.aof.manifest" for name in layout.REDIS)]
        source = _COPY if slot is None else _restore_path(slot)
        test = " && ".join(f"test -s {source}/{path}" for path in needed)
        return self._run([*self.dock, "sh", "-c", f"{test} && echo yes || echo no"], None).strip() == "yes"

    def copy_back(self, slot=None):
        """Files are replaced and directories stay. Game Session knows Coordination's store by its directories."""
        source = _COPY if slot is None else _restore_path(slot)
        for name in layout.BACKING:
            live = f"{layout.NODE_DATA}/{name}"
            self.change_node("sh", "-ceu", (
                f"find {live} -mindepth 1 ! -type d -delete; cp -a {source}/{name}/. {live}/; "
                # A directory that only the failed version made is empty now.
                f"cd {live}; find . -mindepth 1 -depth -type d | while IFS= read -r part; do "
                f'[ -d "{source}/{name}/$part" ] || rmdir "$part"; done; sync'), timeout=600)

    def save_copy(self, path):
        """Write the copy to a new private file on this machine."""
        self._save(path, [*self.dock, "tar", "-C", _COPY, "-czf", "-", "."])

    def save_identity(self, path):
        """Write Kubernetes' own store and keys. Only they hold the IDs that the world's records name."""
        pki = "/etc/kubernetes/pki/etcd"
        # The snapshot holds every Secret, so it goes away however this ends. An interrupted one goes on in the node,
        # so it holds the writer's lock: it must not remove the next one's.
        self._save(path, self._only_writer("sh", "-ceu", (
            f"trap 'rm -f {_IDENTITY} {_IDENTITY}.part' EXIT; rm -f {_IDENTITY}; "
            f'crictl exec "$(crictl ps --name "^etcd$" -q | head -n 1)" etcdctl --endpoints=https://127.0.0.1:2379'
            f" --cacert={pki}/ca.crt --cert={pki}/server.crt --key={pki}/server.key snapshot save {_IDENTITY} >&2; "
            f"tar -C / -czf - etc/kubernetes {_IDENTITY[1:]}")))

    def _save(self, path, command):
        with open(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as target:
            subprocess.run(command, stdin=subprocess.DEVNULL, stdout=target,
                           stderr=subprocess.DEVNULL, check=True, timeout=1800)
            target.flush()
            os.fsync(target.fileno())

    def load_copy(self, path, slot):
        """Stage a restore without disturbing an interrupted one. The journal names it only after sync."""
        self.forget_restore(slot)
        target = _restore_path(slot)
        with open(path, "rb") as source:
            subprocess.run(self._only_writer("sh", "-ceu", f"mkdir {target}; tar -C {target} -xzpf -; sync"),
                           stdin=source, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True, timeout=1800)

    def forget_restore(self, slot):
        self._run(self._only_writer("sh", "-ceu", f"rm -rf {_restore_path(slot)}; sync"), None, timeout=300)

    def forget_copy(self):
        """No revocation first: the copy is not part of what World registered. A power cut can't bring it back."""
        self._run(self._only_writer("sh", "-ceu", (
            f"rm -rf {_COPY} {_COPY}.pending {_IDENTITY} {_IDENTITY}.part; sync")), None, timeout=300)

    def forget_images(self, kept):
        """Remove this installation's images that neither the running nor the previous version uses."""
        repositories = {name.split("@")[0] for name in kept}
        for row in json.loads(self._run([*self.dock, "crictl", "images", "-o", "json"], None))["images"]:
            digests = set(row.get("repoDigests") or ())
            if {name.split("@")[0] for name in digests} & repositories and not digests & kept:
                self._run([*self.dock, "crictl", "rmi", row["id"]], None, timeout=120)

    def delete_pod(self, name, expected_uid):
        self.change("delete", "--raw", f"/api/v1/namespaces/{layout.NAMESPACE}/pods/{name}", "-f", "-", body=json.dumps({
            "apiVersion": "v1", "kind": "DeleteOptions", "preconditions": {"uid": uid(expected_uid)},
        }))
        self.read("wait", "--for=delete", f"pod/{name}", "--timeout=60s", timeout=75)

    def follow_node_address(self):
        """Docker may give a restarted node another address. Account can't call the Kubernetes API until this ran."""
        live = self.find("networkpolicy", _API_POLICY)
        if live is not None and _api_peers(live) != self._api_peers():
            self.change("patch", "networkpolicy", _API_POLICY, "--type=json", "--patch-file=/dev/stdin", body=json.dumps(
                [{"op": "replace", "path": "/spec/egress/0/to", "value": self._api_peers()}]))

    def _api_peers(self):
        return [{"ipBlock": {"cidr": f"{self.address}/32"}}]

    def render_overlay(self):
        """The checked-in overlay as objects. Nothing is applied and nothing in it has replicas."""
        import yaml

        raw = self._run(["kubectl", "kustomize", str(layout.OVERLAY)], None, timeout=60)
        rows = [row for row in yaml.safe_load_all(raw) if row]
        (policy,) = (row for row in rows if row["kind"] == "NetworkPolicy" and row["metadata"]["name"] == _API_POLICY)
        policy["spec"]["egress"][0]["to"] = self._api_peers()
        return rows


def _address_of(node):
    """Where the node's Kubernetes API listens. Docker knows it first after a restart."""
    (network,) = node["NetworkSettings"]["Networks"].values()
    return str(IPv4Address(network["IPAddress"]))


def _api_peers(policy):
    (rule,) = policy["spec"]["egress"]
    return rule["to"]


def _one_read(database, statement):
    return ("BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n"
            f"SET LOCAL search_path={database}, pg_catalog;\n" + statement + "\nCOMMIT;")


def _answers(session, expected, seconds):
    """Whether the session writes this line in time. One that stays silent is ended, which ends the read too."""
    silent = Timer(seconds, session.kill)
    silent.start()
    try:
        return any(line.strip() == expected for line in session.stdout)
    finally:
        silent.cancel()


class _KeptReads:
    """Starting kubectl and psql takes over 0.1 seconds, and one PLAY asks about 14 times within its 15 seconds."""

    def __init__(self, open_session, administrator, database):
        self._open, self._administrator, self._database, self._session = open_session, administrator, database, None

    def sql(self, statement, timeout=30):
        """Fails like ``FirstWalkCluster.sql`` does. A session that failed or ran late is never asked again."""
        end = f"end-{uuid4()}"
        try:
            if self._session is None:
                self._session = self._open()
                self._session.stdin.write(self._administrator() + "\n")
            self._session.stdin.write(f"{_one_read(self._database, statement)}\n\\echo {end}\n")
            self._session.stdin.flush()
            return self._answer(f"{end}\n", time.monotonic() + timeout)
        except OSError:
            self.close()
            raise RuntimeError("The database session ended before it answered") from None
        except BaseException:
            self.close()
            raise

    def _answer(self, end, deadline):
        output, answer = self._session.stdout.fileno(), b""
        while not answer.endswith(end.encode()):
            ready, _, _ = select.select([output], [], [], max(0, deadline - time.monotonic()))
            require(ready, "The database did not answer in time")
            part = os.read(output, 65536)
            require(part, "The database session ended before it answered")
            answer += part
        return answer[:-len(end)].decode().strip()

    def close(self):
        session, self._session = self._session, None
        if session is None:
            return
        with suppress(OSError):
            session.stdin.close()
        try:
            session.wait(timeout=5)
        except subprocess.TimeoutExpired:
            session.kill()
            session.wait(timeout=5)
        session.stdout.close()


def wait_until(check, seconds, description, *, pause=2):
    deadline = time.monotonic() + seconds
    while True:
        last = ""
        try:
            value = check()
        except RuntimeError as failure:
            value, last = None, f". The last try ended with: {failure}"
        except subprocess.SubprocessError:
            value, last = None, ". The last command did not finish"
        if value:
            return value
        require(time.monotonic() < deadline, f"Timed out waiting for {description}{last}")
        time.sleep(pause)


def require_owner_uid():
    """Game Session runs as this user (``pinned_overlay``), because it must own its private observer folder."""
    require(os.geteuid() != 0, "Run the install tool as an ordinary user, not as root")
