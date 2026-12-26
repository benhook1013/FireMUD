"""The public name of an installation that other machines reach through a proxy on this one."""

import copy
import json
import re

import first_walk_layout as layout
from kind_native_backing import require, write_private

PROXY_PORT = 2325  # TCP Proxy's listener for a proxy that already ended TLS and names the player's address.
_LISTENER = "TCP_PROXY_PROXY_PROTOCOL_PORT"
_ORIGINS = "FIREMUD_FIRST_WALK_BROWSER_ORIGINS"
_ORIGIN = re.compile(r"https://(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z0-9-]*[a-z0-9](?::[1-9][0-9]{0,4})?")


class PublicAddress:
    """Kept in the install folder, so every later version gets the same name."""

    def __init__(self, folder):
        self._path = folder / "public.json"

    @property
    def origin(self):
        """The public page's origin, or None while the game is only for this machine."""
        return json.loads(self._path.read_bytes())["origin"] if self._path.exists() else None

    def keep(self, origin):
        require(_ORIGIN.fullmatch(origin), "The origin must look like https://play.example.org, "
                                           "in lower case and without a path")
        pending = self._path.with_suffix(".pending")
        pending.unlink(missing_ok=True)
        write_private(pending, json.dumps({"origin": origin}))
        pending.replace(self._path)

    def applied(self, objects):
        """The same objects with the public page as a second allowed origin and TCP Proxy's listener for the proxy."""
        origin = self.origin
        return [self._change(row, origin) for row in objects] if origin else objects

    @staticmethod
    def changes(row):
        return row["kind"] == "Deployment" and row["metadata"]["name"] in (layout.GATEWAY, layout.TCP_PROXY)

    def _change(self, row, origin):
        if not self.changes(row):
            return row
        row = copy.deepcopy(row)
        (container,) = row["spec"]["template"]["spec"]["containers"]
        if row["metadata"]["name"] == layout.GATEWAY:
            (setting,) = (entry for entry in container["env"] if entry["name"] == _ORIGINS)
            setting["value"] += "," + origin
        else:
            container["env"].append({"name": _LISTENER, "value": str(PROXY_PORT)})
        return row
