"""Join and walk between the first room and the one beside it over Telnet and as a browser does, and find the positions after a restart."""

import http.client
import json
import re
import time
from contextlib import contextmanager, nullcontext
from urllib.parse import quote
from uuid import uuid4

import first_walk_layout as layout
from first_walk_content import telnet_text
from first_walk_public import PublicAddress
from kind_native_backing import require
from smoke_common import open_telnet_socket, send_telnet_command_and_expect, send_websocket_command_and_expect

TELNET_PORT, WEBSOCKET_PORT = 2323, 8080
LOCAL_ORIGIN = "http://localhost:8080"  # One of the overlay's allowed origins, unless a public one replaces them.
_COOKIE = "Firemud-Connect-Token"
_COLOUR = re.compile(r"\x1b\[[0-9;]*m")
_LOOK = re.compile(r"^OK LOOK\n", re.MULTILINE)
# After its first line the rest of such an answer is the world's own text, which may look like a failure.
_AUTHORED = {"HELP": "OK HELP", "LOOK": "OK LOOK", "MOVE": "OK MOVE"}
_ROOM_LINE = re.compile(r"Room: (.+?)(?: \(ID: [^)\n]*\))?$", re.MULTILINE)


def shown_room(response, route=None, shown=str):
    """The room's authored name if it is one of the route's, which this connection may show in another form.

    Only the header immediately after OK LOOK names the room. The description can span lines.
    """
    text = _COLOUR.sub("", response).replace("\r", "")
    look = _LOOK.search(text)
    room = look and _ROOM_LINE.match(text, look.end())
    require(room, "LOOK did not show a room")
    if route is None:
        return room[1]
    return {shown(name): name for name in (route.start, route.far)}.get(room[1], room[1])


class Player:
    """One connection. A command is sent once: a timeout ends the walk instead of repeating a MOVE."""

    def __init__(self, transport, send):
        self.transport, self._send, self.log = transport, send, []
        self._shown = telnet_text if transport == "telnet" else str

    def say(self, line, expected, label, timeout=30, *more):
        response = self._send(line, [expected, *more], label, timeout)
        self.log.append(label)
        return response

    def join(self, sign_in):
        self.say(f"LOGIN {' '.join(sign_in)}", "OK LOGIN", "LOGIN", 100)
        self.say("WORLDS", layout.WORLD_CHOICE, "WORLDS")
        self.say(f"REALMS {layout.WORLD_CHOICE}", "OK REALMS", "REALMS")
        self.say(f"JOIN {layout.WORLD_CHOICE}", "OK JOIN", "JOIN", 65)

    def leave(self):
        """Telnet also prints why the line then closes. A browser is told by the close itself."""
        goodbye = ["DISCONNECT logout"] if self.transport == "telnet" else []
        self.say("LOGOUT", "OK LOGOUT", "LOGOUT", 30, *goodbye)

    def enter(self, sign_in, playing=nullcontext):
        """JOIN of a member changes nothing, so every visit types the same lines."""
        self.join(sign_in)
        with playing():
            self.say(f"PLAY {layout.WORLD_CHOICE}", "OK PLAY", "PLAY", 110)

    def help(self, topics):
        """HELP lists what works here and the world's own topics, and shows one of them."""
        self.say("HELP", "OK HELP", "HELP", 30, "LOOK", *(f"HELP {key.upper()}" for key in topics))
        for key, title in sorted(topics.items())[:1]:
            self.say(f"HELP {key.upper()}", "OK HELP", "HELP", 30, self._shown(title))

    def look(self, route=None, *, anywhere=False):
        room = shown_room(self.say("LOOK", "OK LOOK", "LOOK"), route, self._shown)
        require(route is None or anywhere or room in (route.start, route.far), "LOOK did not show one of the two rooms")
        return room

    def walk(self, room, route, *, seconds=20, pause=1, clock=time.monotonic, sleep=time.sleep):
        """Send one MOVE, then only LOOK until its result shows."""
        direction, other = (route.direction, route.far) if room == route.start else (route.back, route.start)
        self.say(f"MOVE {direction}", "OK MOVE", "MOVE")
        deadline = clock() + seconds
        while self.look(route) == room:
            require(clock() < deadline, f"MOVE {direction} did not leave the room")
            sleep(pause)
        return other


@contextmanager
def telnet_player(cluster, keys):
    with cluster.forward(layout.TCP_PROXY, TELNET_PORT) as forward:
        connection = open_telnet_socket(
            "127.0.0.1", forward.port, 20, tls_enabled=True,
            tls_server_hostname=layout.service_dns(layout.TCP_PROXY), tls_ca_file=keys.root / "workload-ca/ca.crt")
        responses = []
        try:
            yield Player("telnet", lambda line, expected, label, timeout: send_telnet_command_and_expect(
                connection, responses, line, expected, label, timeout, retry_upstream_failure=False,
                authored_after=_AUTHORED.get(label)))
        finally:
            connection.close()


class BrowserPlayer(Player):
    """Signs in as the /play page does. The socket itself then takes the lines that Telnet takes."""

    def __init__(self, port, origin=LOCAL_ORIGIN):
        super().__init__("websocket", self._line)
        self._origin = origin
        self._port, self._responses, self._token, self.socket = port, [], None, None

    def _line(self, line, expected, label, timeout):
        return send_websocket_command_and_expect(
            self.socket, self._responses, line, expected, label, timeout, retry_upstream_failure=False,
            monotonic_deadline=time.monotonic() + timeout, authored_after=_AUTHORED.get(label))

    def _account(self, label, path, body=None):
        """One Account call through Gateway's public port. Its answer is never printed: it can hold a token."""
        connection = http.client.HTTPConnection("127.0.0.1", self._port, timeout=30)
        try:
            headers = {"Origin": self._origin, "Content-Type": "application/json"}
            if self._token is not None:
                headers["Authorization"] = f"Bearer {self._token}"
            connection.request("GET" if body is None else "POST", f"/api/account/auth{path}",
                               None if body is None else json.dumps(body), headers)
            answer = connection.getresponse()
            raw, cookies = answer.read(), answer.headers.get_all("Set-Cookie") or []
        finally:
            connection.close()
        require(answer.status == 200, f"The browser's {label} was answered with {answer.status}")
        self.log.append(label)
        return json.loads(raw)["data"], cookies

    def enter(self, sign_in, playing=nullcontext):
        import websocket

        signed_in, _ = self._account("sign-in", "/player-bootstrap", {
            "accountIdentifier": sign_in[0], "secret": sign_in[1]})
        self._token = signed_in["bootstrapToken"]
        (world,), _ = self._account("worlds", "/bootstrap/worlds")
        require(world["worldSlug"] == layout.WORLD_SLUG, "The browser was shown another world")
        (realm,), _ = self._account(
            "realms", f"/bootstrap/worlds/{layout.WORLD_SLUG}/realms?tenantSlug={quote(world['tenantSlug'], safe='')}")
        request_id = str(uuid4())
        _, cookies = self._account("connect token", "/connect-token", {
            "connectScopeId": realm["connectScopeId"], "requestId": request_id})
        (cookie,) = (row.split(";", 1)[0] for row in cookies if row.startswith(_COOKIE + "="))
        self.socket = websocket.create_connection(
            f"ws://127.0.0.1:{self._port}/ws/game", timeout=30, origin=self._origin, cookie=cookie,
            subprotocols=["firemud.play", request_id])
        self.say("LOGIN", "OK LOGIN", "LOGIN", 100)
        with playing():
            self.say(f"PLAY {world['tenantSlug']}/{layout.WORLD_SLUG}", "OK PLAY", "PLAY", 110)


@contextmanager
def browser_player(cluster, _keys):
    with cluster.forward(layout.GATEWAY, WEBSOCKET_PORT) as forward:
        player = BrowserPlayer(forward.port, PublicAddress(cluster.folder).origin or LOCAL_ORIGIN)
        try:
            yield player
        finally:
            if player.socket is not None:
                player.socket.close()


def require_public_websocket_closed(cluster, _keys):
    """ADR 0029: a public socket needs a single-use connect token."""
    with cluster.forward(layout.GATEWAY, WEBSOCKET_PORT) as forward:
        connection = http.client.HTTPConnection("127.0.0.1", forward.port, timeout=20)
        try:
            connection.request("GET", "/ws/game", headers={
                "Connection": "Upgrade", "Upgrade": "websocket", "Sec-WebSocket-Version": "13",
                "Sec-WebSocket-Key": "Zmlyc3Qtd2Fsay1wcm9vZg=="})
            answer = connection.getresponse()
            reason = answer.getheader("X-Firemud-Handshake-Error-Class")
        finally:
            connection.close()
    require(answer.status == 403 and reason == "CONNECT_TOKEN_MISSING",
            f"The public WebSocket must refuse a socket without a connect token; it answered {answer.status}")
    return {"transport": "websocket", "refused": "CONNECT_TOKEN_MISSING"}


def join_world(cluster, keys, person, *, telnet=telnet_player):
    """Become a member and leave again. Only a member can be assigned a character."""
    with telnet(cluster, keys) as player:
        player.join(keys.sign_in(person))
        player.leave()


def round_trip(player, person, room, route, *, arrived=lambda: None):
    """Walk there and back, calling ``arrived`` after each MOVE, and stop in the far room."""
    visited = [room]
    for _ in range(2):
        visited.append(player.walk(visited[-1], route))
        arrived()
    require(visited[0] == visited[2] and visited[1] != room, "The player did not come back")
    if visited[-1] != route.far:
        visited.append(player.walk(visited[-1], route))
        arrived()
    return {"transport": player.transport, "player": person, "rooms": visited}


def still_there(cluster, keys, answering, *, out=print, telnet=telnet_player, tries=4, sleep=time.sleep):
    """Every player can log in, play and look around. Nobody moves.

    A refused PLAY ends its check window for good, so each try gets an INITIAL signer of its own.
    """
    for person in layout.PLAYERS:
        for left in reversed(range(tries)):
            try:
                with answering() as attestor, telnet(cluster, keys) as player:
                    player.enter(keys.sign_in(person), attestor.play)
                    player.look()  # Any room will do, but it must show one.
                    player.leave()
                break
            except (RuntimeError, OSError) as failure:
                out(f"The {person} could not play yet: {failure}")
                # Had Game Session been cut off, its hold on the region would end by itself within a minute.
                if not left:
                    raise
                sleep(30)


def walking_proof(cluster, keys, restart, *, route, topics, unchecked, checked, telnet=telnet_player, browser=browser_player,
                  websocket=require_public_websocket_closed, playing=nullcontext):
    """Two players walk while both are connected, the second also from a browser. A restart moves neither.

    ``unchecked`` are the players whose first room nobody has seen yet: each must start in the first room.
    """
    first, second = layout.PLAYERS

    with telnet(cluster, keys) as player:
        player.enter(keys.sign_in(first), playing)
        player.help(topics)
        here = player.look(route, anywhere=True)

        def stayed():
            require(player.look(route) == route.far, "The other player's walk moved the first player")

        with telnet(cluster, keys) as other:
            other.enter(keys.sign_in(second), playing)
            there = other.look(route, anywhere=True)
            # Never move either player until both positions are known. A return visit may follow manual play.
            for person, room in ((first, here), (second, there)):
                if person in unchecked:
                    require(room == route.start, f"The {person} started in another room")
                else:
                    require(room in (route.start, route.far),
                            f"Use play to walk {person} from {room} to {route.start} or {route.far}, then run walk again")
            for person in unchecked:
                checked(person)
            sessions = [round_trip(player, first, here, route)]
            require(other.look(route) == there, "The first player's walk moved the other player")
            sessions.append(round_trip(other, second, there, route, arrived=stayed))
            other.leave()
        with browser(cluster, keys) as other:
            other.enter(keys.sign_in(second), playing)
            require(other.look(route) == route.far, f"The {second} started in another room")
            sessions.append(round_trip(other, second, route.far, route, arrived=stayed))
            other.leave()
        stayed()
        player.leave()
    sessions.append(websocket(cluster, keys))
    restart()  # A stopped Game Session gives its hold on the region back, so the first PLAY must work at once.
    for person, connect in zip(layout.PLAYERS, (telnet, browser), strict=True):
        with connect(cluster, keys) as player:
            player.enter(keys.sign_in(person), playing)
            room = player.look(route)
            require(room == route.far, f"The position of the {person} did not survive the restart")
            player.leave()
            sessions.append({"transport": player.transport, "player": person, "rooms": [room], "afterRestart": True})
    return sessions


def smoke_proof(cluster, keys, *, route, playing=nullcontext, telnet=telnet_player, browser=browser_player,
                websocket=require_public_websocket_closed):
    """The shortest proof of both connections: each player enters, looks, walks and comes to stand in the other room.

    Both are connected at once, so the browser's walk must leave the Telnet player where it is.
    """
    def walk(connected, person):
        connected.enter(keys.sign_in(person), playing)
        room = connected.look(route)
        require(room == route.start, f"The {person} started in {room}, expected {route.start}")
        return {"transport": connected.transport, "player": person, "rooms": [room, connected.walk(room, route)]}

    first, second = layout.PLAYERS
    with telnet(cluster, keys) as player:
        sessions = [walk(player, first)]
        with browser(cluster, keys) as other:
            sessions.append(walk(other, second))
            require(player.look(route) == route.far, "The other player's walk moved the first player")
            other.leave()
        player.leave()
    sessions.append(websocket(cluster, keys))
    return sessions
