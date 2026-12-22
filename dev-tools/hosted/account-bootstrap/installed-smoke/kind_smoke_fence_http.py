"""Bound the installed Kind owner's existing read-only API dry-run exchange."""

import base64
import json
import ssl
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
from pathlib import Path

import yaml

_RESULT_LIMIT = 64 * 1024
_FENCE_SECONDS = 5


def read_fence_status(root, payload, *, remaining=None):
    # The sole child is a trusted writer with bounded stdout and no descendants.
    # check_output kills and reaps it on timeout before returning to the owner.
    if remaining is not None:
        remaining(_FENCE_SECONDS)
    config = yaml.safe_load((root / "kubeconfig").read_bytes())
    (cluster,) = config["clusters"]
    (user,) = config["users"]
    endpoint = cluster["cluster"]["server"]
    if not endpoint.startswith("https://127.0.0.1:"):
        raise ValueError("Installed fence endpoint is not loopback HTTPS")
    with tempfile.TemporaryDirectory(dir=root) as directory:
        trust = Path(directory) / "ca.pem"
        trust.write_bytes(base64.b64decode(cluster["cluster"]["certificate-authority-data"]))
        credential = Path(directory) / "tls.pem"
        credential.write_bytes(
            base64.b64decode(user["user"]["client-certificate-data"])
            + base64.b64decode(user["user"]["client-key-data"])
        )
        timeout = _FENCE_SECONDS if remaining is None else min(_FENCE_SECONDS, remaining(_FENCE_SECONDS))
        try:
            raw = subprocess.check_output(
                [sys.executable, str(Path(__file__).resolve()), endpoint, str(trust), str(credential)],
                input=payload,
                stderr=subprocess.DEVNULL,
                timeout=timeout,
            )
        except (OSError, subprocess.SubprocessError):
            raise ValueError("Installed fence readback was unavailable") from None
    if not 0 < len(raw) <= _RESULT_LIMIT:
        raise ValueError("Installed fence readback had an invalid response size")
    try:
        status = json.loads(raw)
    except (UnicodeError, ValueError, RecursionError):
        raise ValueError("Installed fence readback had an invalid JSON response") from None
    if not isinstance(status, dict):
        raise TypeError("Installed fence readback did not return a JSON object")
    # The child may finish in time but credential cleanup or decoding may exhaust the owner deadline.
    if remaining is not None:
        remaining(_FENCE_SECONDS)
    return status


def _read_body(request, context):
    opener = urllib.request.build_opener(
        urllib.request.ProxyHandler({}),
        urllib.request.HTTPSHandler(context=context),
    )
    try:
        response = opener.open(request, timeout=_FENCE_SECONDS)
    except urllib.error.HTTPError as failure:
        response = failure
    with response:
        raw = response.read(_RESULT_LIMIT + 1)
    if not 0 < len(raw) <= _RESULT_LIMIT:
        raise ValueError("Installed fence readback had an invalid response size")
    return raw


def _read_exact_request(endpoint, trust, credential, payload):
    context = ssl.create_default_context(cadata=Path(trust).read_bytes().decode())
    context.load_cert_chain(credential)
    url = endpoint + "/api/v1/namespaces/dev/configmaps?dryRun=All"
    request = urllib.request.Request(url, data=payload, headers={"Content-Type": "application/json"})
    return _read_body(request, context)


if __name__ == "__main__":
    sys.stdout.buffer.write(_read_exact_request(*sys.argv[1:], sys.stdin.buffer.read()))
