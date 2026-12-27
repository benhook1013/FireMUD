"""The public name of an installation that other machines reach through a proxy on this one."""

import copy
import json
import re

import first_walk_layout as layout
from kind_native_backing import require, write_private

PROXY_PORT = 2325  # TCP Proxy's listener for a proxy that already ended TLS and names the player's address.
_LISTENER = {
    # The proxy in front allows 60 players in all and 5 for each address, so they normally meet its limits first. The
    # rest is for this machine's own connections and those that are just closing.
    "TCP_PROXY_MAX_CONNECTIONS": "80",
    "TCP_PROXY_MAX_CONNECTIONS_PER_IP": "5",
    "TCP_PROXY_PROXY_PROTOCOL_PORT": str(PROXY_PORT),
    # The workload CA lies beside TCP Proxy's own Telnet certificate; only this one identity of it may connect.
    "TCP_PROXY_PROXY_PROTOCOL_CLIENT_CA_CERT": "/telnet-tls/ca.crt",
    "TCP_PROXY_PROXY_PROTOCOL_CLIENT_ID": layout.workload_uri(layout.TELNET_EDGE),
}
_ORIGINS = "FIREMUD_FIRST_WALK_BROWSER_ORIGINS"
_ORIGIN = re.compile(r"https://(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z0-9-]*[a-z0-9](?::[1-9][0-9]{0,4})?")


class PublicAddress:
    """Kept in the install folder, so every later version gets the same name."""

    def __init__(self, folder):
        self._path, self.edge = folder / "public.json", folder / "telnet-edge"

    @property
    def origin(self):
        """The public page's origin, or None while the game is only for this machine."""
        return json.loads(self._path.read_bytes())["origin"] if self._path.exists() else None

    def keep(self, origin):
        require_origin(origin)
        _replace(self._path, json.dumps({"origin": origin}))

    def write_edge(self, keys):
        """What the proxy needs to prove itself to TCP Proxy's listener. Only ``public`` ever replaces these files."""
        self.edge.mkdir(mode=0o700, exist_ok=True)
        _replace(self.edge / "ca.crt", keys.read("workload-ca/ca.crt"))
        _replace(self.edge / "client.pem", keys.edge_client())

    def applied(self, objects):
        """The same objects with the public page as the only allowed origin and TCP Proxy's listener for the proxy."""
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
            setting["value"] = origin
        else:
            container["env"] += [{"name": name, "value": value} for name, value in _LISTENER.items()]
        return row


def require_origin(origin):
    require(_ORIGIN.fullmatch(origin) and not origin.endswith(":443")
            and int(origin.partition(":")[2].partition(":")[2] or 443) < 65536,
            "The origin must look like https://play.example.org, in lower case and without a path or default port")


def _replace(path, content):
    """The final name only ever holds the whole file."""
    pending = path.with_name(path.name + ".pending")
    pending.unlink(missing_ok=True)
    write_private(pending, content)
    pending.replace(path)
