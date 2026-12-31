"""The creator terms of this installation. Every word comes from the operator's own files.

The tool adds only identifiers. Account pins the files at its first start, so they are copied into
the install folder once and never change afterwards.
"""

import datetime
import json
import re
from base64 import b64encode
from pathlib import Path

import first_walk_layout as layout
from first_walk_keys import config_map
from first_walk_wire import digest
from kind_native_backing import require, write_private

NAME = "account-creator-terms"
_TEXT = {"operatorLegalIdentity": 512, "publicationEvidenceReference": 512, "noticeEvidenceReference": 512,
         "effectiveAt": 64, "adultStatement": 4096, "adultStatementPolicyReference": 512}
_NUMBERS = ("operatorIdentityVersion", "adultStatementPolicyVersion")
# Account stores exact microseconds; extra fractional digits must be zero.
_INSTANT = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,6}0{0,3})?Z")
_DOCUMENT_BYTES = 256 * 1024


def _unique(pairs):
    require(len(dict(pairs)) == len(pairs), "The creator terms file repeats a field")
    return dict(pairs)


def validate(raw, document):
    """Refuse early, before a cluster exists, what Account would refuse at its start."""
    require(len(raw) <= 8 * 1024, "The creator terms file is too large")
    try:
        terms = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique)
    except ValueError:
        raise RuntimeError("The creator terms file is not UTF-8 JSON") from None
    require(isinstance(terms, dict) and set(terms) == {*_TEXT, *_NUMBERS},
            "The creator terms file must have exactly these fields: " + ", ".join(sorted((*_TEXT, *_NUMBERS))))
    for name, limit in _TEXT.items():
        value = terms[name]
        require(isinstance(value, str) and value.strip() == value and 0 < len(value.encode("utf-8")) <= limit
                and value.isprintable(), f"The creator terms file has an invalid {name}")
    for name in _NUMBERS:
        require(type(terms[name]) is int and 0 < terms[name] < 2**63, f"The creator terms file has an invalid {name}")
    try:
        # Account reads it with Java's Instant.parse, which accepts fewer forms than Python does.
        effective = _INSTANT.fullmatch(terms["effectiveAt"]) and datetime.datetime.fromisoformat(terms["effectiveAt"])
    except ValueError:
        effective = None
    require(effective is not None
            and effective <= datetime.datetime.now(datetime.UTC),
            "effectiveAt must be a past UTC time with exact microsecond precision or less, such as 2026-01-31T00:00:00Z")
    try:
        text = document.decode("utf-8")
    except UnicodeDecodeError:
        raise RuntimeError("The creator terms document is not UTF-8 text") from None
    require(text.strip() and len(document) <= _DOCUMENT_BYTES, "The creator terms document is empty or over 256 KiB")
    return terms


def retain(folder, options, operation):
    """Copy the operator's two files into the install folder, once."""
    require(options.creator_terms and options.creator_terms_document,
            "Give your creator terms with --creator-terms FILE and --creator-terms-document FILE; see the README")
    document = Path(options.creator_terms_document).read_bytes()
    terms = validate(Path(options.creator_terms).read_bytes(), document)
    kept = folder / "terms"
    kept.mkdir(mode=0o700, exist_ok=True)
    for name in ("terms.json", "document"):
        (kept / name).unlink(missing_ok=True)
    body = json.dumps({
        "schema": "firemud-first-walk-creator-terms/v1", "publicationRequestId": operation("terms-publication"),
        "bindingRequestId": operation("terms-binding"), "hostedScopeId": operation("terms-hosted-scope"), **terms,
    }, ensure_ascii=False, sort_keys=True)
    write_private(kept / "terms.json", body.encode("utf-8"))
    write_private(kept / "document", document)
    return {"terms": digest(body.encode("utf-8")), "document": digest(document)}


def configuration(folder, retained, cluster, operation):
    terms, document = ((folder / "terms" / name).read_bytes() for name in ("terms.json", "document"))
    require({"terms": digest(terms), "document": digest(document)} == retained, "The retained creator terms were changed")
    row = config_map(NAME, {
        "terms.json": terms.decode("utf-8"),
        "environment.json": json.dumps({
            "schema": "firemud-first-walk-environment/v1", "namespace": layout.NAMESPACE,
            "clusterUid": cluster.cluster_uid, "namespaceUid": cluster.namespace_uid,
            "observationId": operation("terms-environment")}, sort_keys=True),
    })
    return {**row, "binaryData": {"document": b64encode(document).decode("ascii")}}


def show(terms, out):
    """Exactly what Account will record as accepted."""
    out(f"creator-terms: operator {terms['operatorLegalIdentity']} (version {terms['operatorIdentityVersion']})")
    out(f"creator-terms: document {terms['documentDigest']}\n")
    out(terms["document"].decode("utf-8"))
    out(f"\ncreator-terms: you also state: {terms['adultStatement']}")
