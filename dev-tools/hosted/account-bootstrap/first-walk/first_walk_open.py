"""Keep an installed first walk reachable from this machine, so that a person can log in and walk by hand."""

import os
import shlex
import signal
import socket
import subprocess
import sys
import time
from contextlib import contextmanager, nullcontext, redirect_stdout, suppress
from threading import Event, Thread

import first_walk_layout as layout
from first_walk_clock import single_host, watch_clock
from first_walk_proof import TELNET_PORT, WEBSOCKET_PORT
from first_walk_public import PROXY_PORT, PublicAddress
from kind_native_backing import require, write_private

PAGE_PORT = 5173  # One of the overlay's allowed browser origins.
_WEB_CLIENT = layout.REPO / "web-client"
_SIGN_INS = "sign-ins.txt"
_LOOK_SECONDS, _LOOKS = 15, 4
_RESTARTED = "A service restarted, so World must register it again"
_REOPEN_SECONDS = 180  # A replaced Pod is usually ready within a minute.
_STOP_SECONDS = 0.5  # How soon a stop closes the ports during a read that takes long.


class LocalPort:
    """One child program that serves one port on 127.0.0.1. ``keep`` starts it again if it ended by itself.

    It has its own process group, so Ctrl+C reaches only this tool, which then stops it. If this tool is killed,
    Linux kills the program too: a port that stays open would let players in while the next start holds play closed.
    """

    def __init__(self, name, port, command, log, *, cwd=None):
        self.name, self.port, self._command, self._log, self._cwd = name, port, command, log, cwd
        self._process = self._ended = None
        self.launch, self.stopping = subprocess.Popen, lambda: False

    def _answers(self):
        try:
            with socket.create_connection(("127.0.0.1", self.port), timeout=2):
                return True
        except OSError:
            return False

    def start(self):
        """Returns early, perhaps without a program, once the session is stopping."""
        with socket.socket() as probe:
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                probe.bind(("127.0.0.1", self.port))
            except OSError:
                raise RuntimeError(f"Port {self.port} is in use; stop that program first ({self.name})") from None
        command = self._command()  # This can take most of a minute.
        if self.stopping():
            return
        with open(os.open(self._log, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "wb") as log:
            self._process = self.launch(
                ["setpriv", "--pdeathsig", "KILL", "--", *command], stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT,
                cwd=self._cwd, start_new_session=True)
        deadline = time.monotonic() + 30
        while not self._answers():
            if self.stopping():
                return
            require(self._process.poll() is None and time.monotonic() < deadline,
                    f"{self.name} did not open port {self.port}; see {self._log}")
            time.sleep(0.2)

    def keep(self):
        """One try for each call, so that Ctrl+C is seen between two. Gives up after ``_REOPEN_SECONDS``.

        Returns whether the port is open."""
        if self._process.poll() is None:
            self._ended = None
            return True
        self._ended = self._ended or time.monotonic()
        try:
            self.start()
            return True
        except (RuntimeError, subprocess.SubprocessError):
            self.stop()
            # The Pod behind the port may just have been replaced and not be ready yet.
            if time.monotonic() - self._ended >= _REOPEN_SECONDS:
                raise
            return False

    def stop(self):
        process = self._process  # The main thread may replace it while a stop closes the port.
        if process is None or process.poll() is not None:
            return
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)


def pod_port(cluster, deployment, name, port, local=None):
    local = local or port

    def command():
        _, pod = cluster.pod_of(deployment)
        return [*cluster.kube, "port-forward", "--address", "127.0.0.1", f"pod/{pod['metadata']['name']}",
                f"{local}:{port}"]
    return LocalPort(name, local, command, cluster.folder / f"port-{port}.log")


def play_page(folder, web_client=_WEB_CLIENT):
    """The web client's own local server. It gives /play, /api and /ws/game one origin."""
    vite = web_client / "node_modules/.bin/vite"
    if not vite.exists():
        return None
    return LocalPort("The play page", PAGE_PORT, lambda: [
        str(vite), "--host", "127.0.0.1", "--port", str(PAGE_PORT), "--strictPort"],
        folder / f"port-{PAGE_PORT}.log", cwd=web_client)


def write_sign_ins(folder, keys):
    """The players' passwords go into one private file and never onto the screen."""
    path = folder / _SIGN_INS
    path.unlink(missing_ok=True)
    write_private(path, "".join(f"LOGIN {' '.join(keys.sign_in(person))}\n"
                                for person in layout.PLAYERS))
    return path


def instructions(keys, sign_ins, page, public_origin=None):
    host = layout.service_dns(layout.TCP_PROXY)
    page_origin = public_origin or f"http://localhost:{PAGE_PORT}"
    browser = (
        f"Browser: open {page_origin}/play, sign in with an email address and password from that\n"
        f"file and choose the world. Then type PLAY {layout.WORLD_CHOICE}, LOOK, MOVE EAST." if page or public_origin else
        "Browser: not available, because the web client isn't installed. Stop this, run `npm ci` in\n"
        f"{_WEB_CLIENT}, and start again.")
    return f"""
The game is open on this machine only, until you press Ctrl+C here.

The two players' LOGIN lines, with their passwords:
  cat {shlex.quote(str(sign_ins))}

Telnet, in a second terminal on this machine:
  openssl s_client -quiet -crlf -connect localhost:{TELNET_PORT} -servername {host} \\
      -verify_hostname {host} -verify_return_error \\
      -CAfile {shlex.quote(str(keys.root / "workload-ca/ca.crt"))}
Then type, one line at a time:
  one LOGIN line from that file
  WORLDS
  REALMS {layout.WORLD_CHOICE}
  JOIN {layout.WORLD_CHOICE}
  PLAY {layout.WORLD_CHOICE}
  LOOK
  MOVE EAST     (back: MOVE WEST)
  LOGOUT

{browser}

PLAY can take 20 seconds. If it is refused, log in again and repeat it after a minute.
"""


@contextmanager
def stop_signals():
    """Ctrl+C, a closed terminal and ``kill`` all end the session in order instead of cutting it off."""
    stop, before = Event(), {}
    try:
        for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            before[number] = signal.signal(number, lambda *_: stop.set())
        yield stop
    finally:
        for number, handler in before.items():
            signal.signal(number, handler)


def _tell_systemd(state):
    """For a unit with Type=notify. Without one this does nothing."""
    address = os.environ.get("NOTIFY_SOCKET")
    if address:
        with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as sender:
            sender.sendto(state.encode("ascii"), "\0" + address[1:] if address[0] == "@" else address)


def still_starting():
    """A wait may be longer than the service manager allows for a start. Each call gives it two more minutes."""
    _tell_systemd("EXTEND_TIMEOUT_USEC=120000000")


def _closing(ports, stopped):
    """Closes the ports as soon as the session stops. The last checks after that can each take most of a minute."""
    def closing(seconds):
        ended = stopped(seconds)
        if ended:
            for port in reversed(ports):
                port.stop()
        return ended
    return closing


@contextmanager
def _closed_by_a_stop(ports, stop):
    """Closes the ports also while the main thread waits for Kubernetes. ``_closing`` then finds any opened since."""
    done = Event()

    def watch():
        while not done.wait(_STOP_SECONDS):
            if stop.is_set():
                for port in reversed(ports):
                    port.stop()
                return

    watcher = Thread(target=watch, daemon=True)
    watcher.start()
    try:
        yield
    finally:
        done.set()
        watcher.join()


@contextmanager
def _open_ports(cluster, ports, stop, *, public):
    """After a stop it opens nothing more, and the caller must look at ``stop`` before it goes on."""
    # HAProxy can use a forward as soon as kubectl binds it, even before READY=1.
    with watch_clock(cluster) if public else nullcontext() as watch, _closed_by_a_stop(ports, stop):
        checked = time.monotonic()

        def check():
            nonlocal checked
            if watch:
                if time.monotonic() - checked >= _LOOK_SECONDS:
                    single_host(cluster)
                    checked = time.monotonic()
                watch.check()

        try:
            for port in ports:
                if watch:
                    port.launch = watch.launch
                port.stopping = stop.is_set
                if not stop.is_set():
                    port.start()
            if not stop.is_set():
                check()
            yield check
        finally:
            for port in reversed(ports):
                port.stop()


def serve(cluster, attestor, *, telnet_port, gateway_port, proxy_port=None, registered, processes,
          before_play=lambda: None, out=print, signals=stop_signals, clock=time.monotonic):
    """The same as ``keep_open`` for a service manager: no page, no passwords and nothing to read.

    It ends with an error once a covered service runs as another process, because World and Account refuse until
    that process is registered. The service manager starts it again, and the start registers.
    """
    ports = [pod_port(cluster, layout.TCP_PROXY, "Telnet", TELNET_PORT, telnet_port),
             pod_port(cluster, layout.GATEWAY, "The Gateway", WEBSOCKET_PORT, gateway_port)]
    if proxy_port:
        ports.append(pod_port(cluster, layout.TCP_PROXY, "Telnet for the proxy", PROXY_PORT, proxy_port))
    looked, missed, ready = clock() - _LOOK_SECONDS, 0, False  # The first look comes at once.

    visible = sys.stdout  # The answers' own lines are hidden below, this function's are not.

    with signals() as stop, _open_ports(cluster, ports, stop, public=True) as check:
        def stopped(seconds):
            nonlocal looked, missed, ready
            # A forward's restart and the reads of Kubernetes can each take most of a minute. Past the service
            # manager's patience it kills this process, and an abrupt end holds public play closed.
            if stop.is_set():
                return True
            check()
            closed = []
            for port in ports:
                if stop.is_set():
                    return True
                if not port.keep():
                    closed.append(port.name)
            if stop.is_set():
                return True
            if clock() - looked >= _LOOK_SECONDS:
                looked = clock()
                try:
                    require(processes() == registered, _RESTARTED)
                except (RuntimeError, subprocess.SubprocessError) as failure:
                    if stop.is_set():
                        return True
                    # A busy Kubernetes may miss an answer or two. Another process is no such thing.
                    missed += 1
                    if str(failure) == _RESTARTED or missed == _LOOKS:
                        raise
                else:
                    missed = 0
                    check()
                    if stop.is_set():
                        return True  # A service that is stopping must not be announced as ready.
                    if not closed and not ready:
                        # Only now every port is open, PLAY is answered and the registered processes still run.
                        ready = True
                        with redirect_stdout(visible):
                            out(f"play: open on 127.0.0.1, Telnet on port {telnet_port} and the Gateway on port"
                                f" {gateway_port}")
                        _tell_systemd("READY=1")
            return stop.wait(seconds)

        if not stop.is_set():
            before_play()
            with open(os.devnull, "w", encoding="utf-8") as nowhere, redirect_stdout(nowhere):
                attestor.keep_answering(_closing(ports, stopped))
        _tell_systemd("STOPPING=1")
    out("play: closed")


def keep_open(cluster, keys, attestor, *, before_play=lambda: None, out=print, signals=stop_signals,
              page=play_page):
    """``before_play`` runs once every port is open and before anything answers a PLAY."""
    public_origin = PublicAddress(cluster.folder).origin
    ports = [pod_port(cluster, layout.TCP_PROXY, "Telnet", TELNET_PORT),
             pod_port(cluster, layout.GATEWAY, "The Gateway", WEBSOCKET_PORT)]
    web = page(cluster.folder) if public_origin is None else None
    ports += [web] if web else []
    sign_ins = cluster.folder / _SIGN_INS

    with signals() as stop, _open_ports(cluster, ports, stop, public=public_origin is not None) as check:
        def stopped(seconds):
            if stop.is_set():
                return True
            check()
            for port in ports:
                if stop.is_set():
                    return True
                port.keep()
            return stop.wait(seconds)

        try:
            if not stop.is_set():
                out(instructions(keys, write_sign_ins(cluster.folder, keys), web, public_origin))
                before_play()
                # Every answer writes a line, which would soon push the instructions off the screen. Refusals still show.
                log = os.open(cluster.folder / "play.log", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
                with open(log, "w", encoding="utf-8") as answers, redirect_stdout(answers):
                    attestor.keep_answering(_closing(ports, stopped))
        finally:
            with suppress(FileNotFoundError):
                sign_ins.unlink()
    out("Closed. The world, the characters and their positions are kept.")
