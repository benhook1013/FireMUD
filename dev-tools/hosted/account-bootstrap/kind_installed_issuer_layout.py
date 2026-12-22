"""The fixed Demo installer's authority for its one issuer bootstrap partition."""

import hashlib
import json

_ISSUER_ID = "firemud-account-service"
_LAYOUT_VERSION = 1
ISSUER_DATABASE_SECRET = "installed-issuer-postgres"


def issuer_database_reference():
    return {
        "name": "FIREMUD_SMOKE_ISSUER_POSTGRES_PASSWORD",
        "valueFrom": {"secretKeyRef": {"name": ISSUER_DATABASE_SECRET, "key": "password"}},
    }


def installed_issuer_layout(run_id, namespace, capability):
    record = {
        "schema": "firemud.installed-issuer-layout/v1",
        "runId": run_id,
        "namespace": namespace,
        "issuerId": _ISSUER_ID,
        "capabilitySha256": hashlib.sha256(capability).hexdigest(),
        "layoutVersion": _LAYOUT_VERSION,
        "partitionCount": 1,
        "partitionCapacity": 128,
        "mappingIdentity": "bindingRef/v1;sha256-u256-mod/v1",
    }
    return json.dumps(record, sort_keys=True, separators=(",", ":")).encode("ascii")


def installed_issuer_partition_key():
    # Same closed key format as Game Session's CanonicalGameplayIssuerRedisKeys.
    fields = ("issuer-layout-tag/v1", str(_LAYOUT_VERSION), _ISSUER_ID, "0")
    framed = "".join(f"{len(value)}:{value}" for value in fields).encode("ascii")
    tag = "il-v1-" + hashlib.sha256(framed).hexdigest()
    return f"session:game:index:issuer:{{{tag}}}:{_ISSUER_ID}:0"
