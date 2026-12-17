"""A process-owned loopback forward to one retained Pod incarnation."""

import json
import re
import selectors
import subprocess
import time
from contextlib import contextmanager
from dataclasses import dataclass


@dataclass(frozen=True)
class RetainedPod:
    name: str
    uid: str
    container_id: str

    @classmethod
    def read(cls, scope, name):
        result = subprocess.check_output(scope.kubectl("get", f"pod/{name}", "-o", "json"), timeout=15)
        pod = json.loads(result)
        [observed] = pod["status"]["containerStatuses"]
        if (
            pod["metadata"]["namespace"] != "dev"
            or pod["metadata"]["name"] != name
            or pod["metadata"].get("deletionTimestamp")
            or pod["spec"]["nodeName"] != scope.node
            or pod["status"]["phase"] != "Running"
            or observed["state"].get("running") is None
        ):
            raise RuntimeError(f"Expected the exact running fixture Pod {name}")
        return cls(name, pod["metadata"]["uid"], observed["containerID"])


@dataclass(frozen=True)
class OwnedForward:
    port: int
    target: RetainedPod
    process: subprocess.Popen

    def require_current(self, scope):
        if self.process.poll() is not None or self.target != RetainedPod.read(scope, self.target.name):
            raise RuntimeError("Installed Smoke lost an exact Pod forward")


def _port(pipe, remote_port):
    deadline = time.monotonic() + 15
    expected = re.compile(rf"(?m)^Forwarding from 127\.0\.0\.1:([0-9]{{1,5}}) -> {remote_port}\r?\n".encode())
    data = b""
    with selectors.DefaultSelector() as reader:
        reader.register(pipe, selectors.EVENT_READ)
        while len(data) < 4096:
            remaining = deadline - time.monotonic()
            if remaining <= 0 or not reader.select(remaining):
                break
            block = pipe.read(1024)
            if not block:
                break
            data += block
            match = expected.search(data)
            if match is not None and 0 < (local_port := int(match.group(1))) <= 65535:
                return local_port
    raise RuntimeError("Installed Smoke could not acquire its owned loopback port")


@contextmanager
def port_forward(scope, pod, port):
    if type(port) is not int or not 0 < port <= 65535 or pod != RetainedPod.read(scope, pod.name):
        raise ValueError("A known current Pod and valid fixture port are required")
    with subprocess.Popen(
        scope.kubectl("port-forward", "--address", "127.0.0.1", f"pod/{pod.name}", f":{port}"),
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        bufsize=0,
    ) as process:
        try:
            forward = OwnedForward(_port(process.stdout, port), pod, process)
            forward.require_current(scope)
            yield forward
            forward.require_current(scope)
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)
