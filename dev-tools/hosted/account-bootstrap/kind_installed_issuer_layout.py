"""The fixed Demo installer's authority for its one issuer bootstrap partition."""

import hashlib
import json
import re

_ISSUER_ID = "firemud-account-service"
_LAYOUT_VERSION = 1
ISSUER_DATABASE_SECRET = "installed-issuer-postgres"
ADMISSION_DATABASE_CREDENTIALS = (
    (
        "FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER",
        "FIREMUD_SMOKE_INITIAL_ACCOUNT_POSTGRES_PASSWORD",
        "initial-account",
    ),
    (
        "FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL",
        "FIREMUD_SMOKE_ORIGINAL_NEW_POSTGRES_PASSWORD",
        "original-new",
    ),
    (
        "FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL",
        "FIREMUD_SMOKE_FINAL_ADMISSION_POSTGRES_PASSWORD",
        "final-admission",
    ),
)


def installed_account_capacity_policy(environment):
    keys = (
        "FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_MAX_REFUSALS",
        "FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_REQUIRED_HEADROOM",
    )
    values = [environment.get(key, "") for key in keys]
    if any(not re.fullmatch(r"[1-9][0-9]{0,9}", value) for value in values):
        raise ValueError("Installed Account capacity requires a finite limit and positive headroom")
    maximum, headroom = map(int, values)
    if not 1 <= headroom <= maximum <= 2_147_483_647:
        raise ValueError("Installed Account capacity headroom exceeds its finite limit")
    return dict(zip(keys, values, strict=True))


def issuer_database_reference():
    return {
        "name": "FIREMUD_SMOKE_ISSUER_POSTGRES_PASSWORD",
        "valueFrom": {"secretKeyRef": {"name": ISSUER_DATABASE_SECRET, "key": "password"}},
    }


def admission_database_reference(variable, role):
    return {
        "name": variable,
        "valueFrom": {"secretKeyRef": {"name": f"game-session-{role}-database", "key": "password"}},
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
