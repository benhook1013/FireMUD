"""The public name and certificate of an installation that other machines may reach through a proxy on this one."""

import base64
import copy
import json
import re
from datetime import UTC, datetime

import first_walk_layout as layout
from cryptography import x509
from cryptography.hazmat.primitives.serialization import (
    Encoding,
    NoEncryption,
    PrivateFormat,
    PublicFormat,
    load_pem_private_key,
)
from first_walk_keys import secret_object
from kind_native_backing import require, write_private

TELNET_SECRET = "playable-dev-telnet-server"
_ORIGINS = "FIREMUD_FIRST_WALK_BROWSER_ORIGINS"
_ORIGIN = re.compile(r"https://((?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z0-9-]*[a-z0-9])(?::[1-9][0-9]{0,4})?")


class PublicAddress:
    """Kept in the install folder, so every later version gets the same name and certificate."""

    def __init__(self, folder):
        self._path = folder / "public.json"

    def _read(self):
        return json.loads(self._path.read_bytes()) if self._path.exists() else None

    @property
    def host(self):
        """The public name, or None while the game is only for this machine."""
        kept = self._read()
        return kept and _ORIGIN.fullmatch(kept["origin"])[1]

    def keep(self, origin, certificate, key):
        """Everything is checked before the old pair is replaced."""
        found = _ORIGIN.fullmatch(origin)
        require(found, "The origin must look like https://play.example.org, in lower case and without a path")
        try:
            chain = x509.load_pem_x509_certificates(certificate)
            private = load_pem_private_key(key, None)
        except (ValueError, TypeError):
            raise RuntimeError("The certificate and the key must be PEM files, the key without a password") from None
        leaf = chain[0]
        require(_public_bytes(leaf.public_key()) == _public_bytes(private.public_key()),
                "The key does not belong to the first certificate in the file")
        now = datetime.now(UTC)
        require(leaf.not_valid_before_utc <= now < leaf.not_valid_after_utc, "The certificate is not valid now")
        try:
            names = leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName).value.get_values_for_type(
                x509.DNSName)
        except x509.ExtensionNotFound:
            names = []
        require({found[1], "*." + found[1].split(".", 1)[1]} & {name.lower() for name in names},
                f"The certificate is not for {found[1]}")
        pending = self._path.with_suffix(".pending")
        pending.unlink(missing_ok=True)
        write_private(pending, json.dumps({
            "origin": origin,
            "certificate": b"".join(row.public_bytes(Encoding.PEM) for row in chain).decode("ascii"),
            "key": private.private_bytes(Encoding.PEM, PrivateFormat.PKCS8, NoEncryption()).decode("ascii"),
        }))
        pending.replace(self._path)
        return leaf.not_valid_after_utc

    def applied(self, objects):
        """The same objects with the public certificate for Telnet and the public page as a second allowed origin."""
        kept = self._read()
        if kept is None:
            return objects
        return [self._change(row, kept) for row in objects]

    @staticmethod
    def _change(row, kept):
        kind, name = row["kind"], row["metadata"]["name"]
        if (kind, name) == ("Secret", TELNET_SECRET):
            ca = base64.b64decode(row["data"]["ca.crt"])
            return secret_object(name, {"tls.crt": kept["certificate"], "tls.key": kept["key"], "ca.crt": ca})
        if (kind, name) == ("Deployment", layout.GATEWAY):
            row = copy.deepcopy(row)
            (container,) = row["spec"]["template"]["spec"]["containers"]
            (setting,) = (entry for entry in container["env"] if entry["name"] == _ORIGINS)
            setting["value"] += "," + kept["origin"]
        return row


def _public_bytes(key):
    return key.public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
