"""The always-on game, its public name and its backups, against fakes. No cluster."""

import base64
import copy
import datetime
import io
import json
import os
import signal
import socket
import sys
import tempfile
import unittest
from contextlib import redirect_stderr
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent / "first-walk"))

import first_walk_backup as backups
import first_walk_cluster as clusters
import first_walk_install as installer
import first_walk_layout as layout
import first_walk_open as opened
import first_walk_state as state
import first_walk_update as updates
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from first_walk_public import TELNET_SECRET, PublicAddress

HOST = "play.example.org"


def private_temporary(test):
    holder = tempfile.TemporaryDirectory()
    test.addCleanup(holder.cleanup)
    folder = Path(holder.name).resolve()
    folder.chmod(0o700)
    return folder


def pair(name=HOST, days=30):
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "test")])
    now = datetime.datetime.now(datetime.UTC)
    certificate = (
        x509.CertificateBuilder().subject_name(subject).issuer_name(subject).public_key(key.public_key())
        .serial_number(1).not_valid_before(now - datetime.timedelta(days=60))
        .not_valid_after(now + datetime.timedelta(days=days))
        .add_extension(x509.SubjectAlternativeName([x509.DNSName(name)]), critical=False).sign(key, hashes.SHA256()))
    return certificate.public_bytes(serialization.Encoding.PEM), key.private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.TraditionalOpenSSL, serialization.NoEncryption())


class PublicAddressTest(unittest.TestCase):
    def test_only_a_matching_valid_pair_replaces_the_kept_one(self):
        address = PublicAddress(private_temporary(self))
        self.assertIsNone(address.host)
        good = pair()
        address.keep(f"https://{HOST}", *good)
        for words, origin, (certificate, key) in (
            ("must look like", f"http://{HOST}", good), ("must look like", f"https://{HOST}/play", good),
            ("must look like", f"https://{HOST},https://other.example.org", good), ("must look like", "https://*", good),
            ("does not belong", f"https://{HOST}", (good[0], pair()[1])), ("PEM", f"https://{HOST}", (b"x", b"y")),
            ("not valid now", f"https://{HOST}", pair(days=-1)), ("is not for", "https://other.example.org", good),
            ("is not for", "https://a.play.example.org", pair("*.example.org")),
        ):
            with self.subTest(words, origin=origin), self.assertRaisesRegex(RuntimeError, words):
                address.keep(origin, certificate, key)
        self.assertEqual(address.host, HOST)
        address.keep(f"https://{HOST}:8443", *pair("*.example.org"))
        self.assertEqual((address.host, (address._path.stat().st_mode & 0o777)), (HOST, 0o600))

    def test_it_changes_the_telnet_certificate_and_adds_one_origin(self):
        address = PublicAddress(private_temporary(self))
        gateway = {"kind": "Deployment", "metadata": {"name": layout.GATEWAY}, "spec": {"template": {"spec": {
            "containers": [{"env": [{"name": "FIREMUD_FIRST_WALK_BROWSER_ORIGINS", "value": "http://localhost:5173"}]}]}}}}
        secret = {"kind": "Secret", "metadata": {"name": TELNET_SECRET},
                  "data": {"ca.crt": base64.b64encode(b"ca").decode(), "tls.key": "", "tls.crt": ""}}
        rows = [gateway, secret, {"kind": "Secret", "metadata": {"name": "other"}}]
        before = copy.deepcopy(rows)
        self.assertIs(address.applied(rows), rows)
        certificate, key = pair()
        address.keep(f"https://{HOST}", certificate, key)
        web, telnet, other = address.applied(rows)
        self.assertEqual(rows, before)
        self.assertEqual(web["spec"]["template"]["spec"]["containers"][0]["env"][0]["value"],
                         f"http://localhost:5173,https://{HOST}")
        self.assertEqual((base64.b64decode(telnet["data"]["tls.crt"]), base64.b64decode(telnet["data"]["ca.crt"])),
                         (certificate, b"ca"))
        self.assertTrue(base64.b64decode(telnet["data"]["tls.key"]).startswith(b"-----BEGIN PRIVATE KEY-----"))
        self.assertIs(other, rows[2])

    def test_the_overlay_still_has_the_setting_this_changes(self):
        text = (layout.OVERLAY / "ingress-inputs.yaml").read_text(encoding="utf-8")
        self.assertEqual(text.count("name: FIREMUD_FIRST_WALK_BROWSER_ORIGINS"), 1)

    def test_a_restart_applies_only_the_two_changed_objects(self):
        folder, events = private_temporary(self), []
        tool = installer.FirstWalkInstall(folder, SimpleNamespace(release=None))
        tool.journal.finish("images", {})
        rows = [{"kind": kind, "metadata": {"name": name}} for kind, name in (
            ("Secret", TELNET_SECRET), ("Secret", "other"), ("Deployment", layout.GATEWAY), ("Deployment", layout.WORLD))]
        tool.objects = lambda _images: rows
        tool.cluster = SimpleNamespace(apply=lambda objects, *, force: events.append(
            [row["metadata"]["name"] for row in objects] if force else None), find=lambda *_: None)
        tool._apply_address()
        self.assertEqual(events, [])
        tool.address.keep(f"https://{HOST}", *pair())
        tool._apply_address()
        self.assertEqual(events, [[TELNET_SECRET, layout.GATEWAY]])


class ServiceTest(unittest.TestCase):
    def setUp(self):
        self.folder, self.ports, self.said, self.now = private_temporary(self), [], [], 0
        self.running = lambda: ["a"]

    def serve(self, answering):
        def pod_port(_cluster, _deployment, name, port, local):
            return SimpleNamespace(start=lambda: self.ports.append((name, port, local)), keep=lambda: None,
                                   stop=lambda: self.ports.append("stop " + name))

        with patch.object(opened, "pod_port", pod_port):
            opened.serve(SimpleNamespace(folder=self.folder), SimpleNamespace(keep_answering=answering), telnet_port=1,
                         gateway_port=2, processes=lambda: self.running(), out=self.said.append, clock=lambda: self.now)

    def test_it_tells_the_service_manager_and_stops_on_sigterm(self):
        address = str(self.folder / "notify")
        with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as manager:
            manager.bind(address)

            def answering(stopped):
                self.assertEqual(manager.recv(100), b"READY=1")
                self.assertFalse(stopped(0))
                os.kill(os.getpid(), signal.SIGTERM)
                self.assertTrue(stopped(5))

            with patch.dict(os.environ, {"NOTIFY_SOCKET": address}):
                self.serve(answering)
            self.assertEqual(manager.recv(100), b"STOPPING=1")
        self.assertEqual(self.ports, [("Telnet", 2323, 1), ("The Gateway", 8080, 2), "stop The Gateway", "stop Telnet"])
        self.assertEqual([path.name for path in self.folder.iterdir()], ["notify"])  # No password file.

    def test_a_restarted_service_ends_it_but_one_missed_answer_does_not(self):
        def refuse():
            raise RuntimeError("Kubernetes is busy")

        def answering(stopped):
            for running in (refuse, refuse, refuse, lambda: ["a"], refuse, lambda: ["b"]):
                self.running, self.now = running, self.now + 60
                stopped(0)
                answered.append(running)

        answered = []
        with self.assertRaisesRegex(RuntimeError, "must register it again"):
            self.serve(answering)
        self.assertEqual((len(answered), self.ports[-1]), (5, "stop Telnet"))

        def always(stopped):
            self.running = refuse
            for _ in range(10):
                self.now += 60
                stopped(0)

        self.running = lambda: ["a"]
        with self.assertRaisesRegex(RuntimeError, "busy"):
            self.serve(always)

    def test_only_this_folders_own_node_is_started(self):
        started = []
        for running, created, expected in ((True, "n", []), (False, "n", ["n"])):
            started.clear()
            clusters.start_own_node(created, runner=lambda argv, _body: started.append(argv[-1]),
                                    container=lambda _n, on=running: {"Id": "n", "State": {"Running": on}})
            self.assertEqual(started, expected)
        with self.assertRaisesRegex(RuntimeError, "not the one"):
            clusters.start_own_node("other", container=lambda _n: {"Id": "n", "State": {"Running": False}})

    def test_status_answers_while_the_game_is_open(self):
        with state.install_lock(self.folder), patch("builtins.print"):
            self.assertEqual(installer.main(["status", "--folder", str(self.folder)]), 0)


ROWS = {(1,): {"description": "one", "checksum": 1}, (1, 2): {"description": "two", "checksum": 2}}


class BackupTest(unittest.TestCase):
    def setUp(self):
        self.folder, self.events = private_temporary(self), []
        self.data, self.copy = b"world", None
        self.packaged = ROWS
        events = self.events

        def copy_data():
            self.copy = self.data

        def forget():
            self.copy = None

        self.cluster = SimpleNamespace(
            data_can_be_copied=lambda: True, copy_data=copy_data, forget_copy=forget,
            stop=lambda *names: events.append(f"stop {names[0]}"), start=lambda *names: events.append(f"start {names[0]}"),
            save_copy=lambda path: path.write_bytes(self.copy),
            load_copy=lambda path: setattr(self, "copy", path.read_bytes()))
        journal = state.Journal(self.folder)
        journal.finish("cluster", {"clusterUid": "c"})
        journal.finish("images", {"head": "a", "local": dict.fromkeys(layout.SERVICES, "image")})
        self.tool = SimpleNamespace(
            folder=self.folder, cluster=self.cluster, journal=journal, runner=None, out=lambda _line: None,
            stop_services=lambda: events.append("stop services"), start_services=lambda: events.append("start services"),
            open_browser=lambda: None, ensure_registered=lambda: events.append("register"),
            reregister=lambda: events.append("reregister"))
        for target, name, value in (
            (backups, "applied_migrations", lambda *_: ROWS), (backups, "image_migrations", lambda *_: self.packaged),
            (updates, "put_back", self.put_back),
        ):
            patcher = patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def put_back(self, tool):
        self.assertEqual(tool.journal.state("update"), "ATTEMPTED")
        self.data = self.copy
        updates.forget_before(tool, {})

    def test_a_backup_brings_the_same_world_back(self):
        target = private_temporary(self)
        backups.backup(self.tool, target)
        self.assertEqual(self.events, ["stop services", "stop postgres", "start postgres", "start services", "register"])
        self.assertEqual((self.copy, self.tool.journal.state("update")), (None, "DONE"))
        self.assertEqual({path.stat().st_mode & 0o077 for path in target.glob("*.json")}, {0})
        self.data = b"later"
        # A newer version may still take the backup, as long as it only adds migrations.
        self.tool.journal.finish("images", {**self.tool.journal.receipt("images"), "head": "b"})
        self.packaged = {**ROWS, (3,): ROWS[(1,)]}
        backups.restore(self.tool, target)
        self.assertEqual((self.data, self.events[-1]), (b"world", "reregister"))

    def test_what_cannot_be_restored_is_refused_before_any_change(self):
        target = private_temporary(self)
        backups.backup(self.tool, target)
        journal, images = self.tool.journal, self.tool.journal.receipt("images")
        for words, change, undo in (
            ("another installation", lambda: journal.finish("cluster", {"clusterUid": "other"}),
             lambda: journal.finish("cluster", {"clusterUid": "c"})),
            ("migrations differ", lambda: (journal.finish("images", {**images, "head": "b"}), setattr(self, "packaged", {})),
             lambda: journal.finish("images", images)),
            ("damaged", lambda: (target / "data.tar.gz").write_bytes(b"other"), lambda: None),
            ("no complete backup", (target / "backup.json").unlink, lambda: None),
        ):
            self.events.clear()
            change()
            with self.subTest(words), self.assertRaisesRegex(RuntimeError, words):
                backups.restore(self.tool, target)
            undo()
            self.assertEqual((self.events, self.data), ([], b"world"))

    def test_a_backup_never_overwrites_a_folder(self):
        target = private_temporary(self)
        (target / "file").touch()
        with self.assertRaisesRegex(RuntimeError, "must be empty"):
            backups.backup(self.tool, target)
        with self.assertRaisesRegex(RuntimeError, "absolute path"):
            backups.backup(self.tool, Path("here"))
        self.assertEqual(self.events, [])

    def test_the_file_holds_the_whole_copy(self):
        root = private_temporary(self)
        cluster = object.__new__(clusters.FirstWalkCluster)
        cluster.dock, cluster._run = [], lambda argv, _body, **_k: installer.subprocess.run(argv, check=True)
        with patch.object(clusters, "_COPY", str(root / "copy")):
            (root / "copy/postgres").mkdir(parents=True)
            (root / "copy/postgres/.hidden").write_text("row", encoding="ascii")
            cluster.save_copy(root / "file")
            self.assertEqual((root / "file").stat().st_mode & 0o777, 0o600)
            (root / "copy/postgres/extra").touch()
            cluster.load_copy(root / "file")
            self.assertEqual([path.name for path in (root / "copy/postgres").iterdir()], [".hidden"])


class CommandTest(unittest.TestCase):
    def test_public_backup_and_restore_name_what_is_missing(self):
        folder = private_temporary(self)
        for command, option in (("public", "--origin"), ("backup", "--to"), ("restore", "--from")):
            with patch.object(installer.FirstWalkInstall, "require_installed_checkout"), \
                    redirect_stderr(io.StringIO()) as said:
                self.assertEqual(installer.main([command, "--folder", str(folder)]), 1)
            self.assertIn(option, said.getvalue())
        self.assertEqual(json.loads((folder / "journal.json").read_bytes())["steps"], {})


if __name__ == "__main__":
    unittest.main()
