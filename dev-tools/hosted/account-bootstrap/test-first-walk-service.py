"""The always-on game, its public name and its backups, against fakes. No cluster."""

import copy
import io
import json
import os
import signal
import socket
import sys
import tarfile
import tempfile
import unittest
from contextlib import nullcontext, redirect_stderr
from hashlib import sha256
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent / "first-walk"))

import first_walk_backup as backups
import first_walk_cluster as clusters
import first_walk_coordination as coordination
import first_walk_install as installer
import first_walk_keys as keyring
import first_walk_layout as layout
import first_walk_open as opened
import first_walk_state as state
import first_walk_update as updates
from cryptography import x509
from cryptography.hazmat.primitives.serialization import Encoding, load_pem_private_key
from cryptography.x509.oid import ExtendedKeyUsageOID
from first_walk_public import PublicAddress

HOST = "play.example.org"


def private_temporary(test):
    holder = tempfile.TemporaryDirectory()
    test.addCleanup(holder.cleanup)
    folder = Path(holder.name).resolve()
    folder.chmod(0o700)
    return folder


class PublicAddressTest(unittest.TestCase):
    def test_only_a_plain_https_origin_replaces_the_kept_one(self):
        address = PublicAddress(private_temporary(self))
        self.assertIsNone(address.origin)
        address.keep("https://play.example.org:8443")
        for origin in (f"https://{HOST}:443", f"https://{HOST}:99999", f"http://{HOST}", f"https://{HOST}/play",
                       f"https://{HOST},https://other.example.org",
                       "https://*", "https://localhost", f"https://{HOST}\n"):
            with self.subTest(origin), self.assertRaisesRegex(RuntimeError, "must look like"):
                address.keep(origin)
        self.assertEqual(address.origin, "https://play.example.org:8443")
        address.keep(f"https://{HOST}")
        self.assertEqual((address.origin, address._path.stat().st_mode & 0o777), (f"https://{HOST}", 0o600))

    def test_default_port_is_refused_before_any_change(self):
        tool = installer.FirstWalkInstall(private_temporary(self), SimpleNamespace(origin=f"https://{HOST}:443"))
        with patch.object(tool, "bind", side_effect=AssertionError("already binding")), self.assertRaises(RuntimeError):
            tool.public()
        self.assertIsNone(tool.journal.state("restart"))
        self.assertIsNone(tool.address.origin)

    def test_it_allows_only_its_own_origin_and_adds_the_listener_for_the_proxy(self):
        address = PublicAddress(private_temporary(self))

        def deployment(name, env):
            return {"kind": "Deployment", "metadata": {"name": name},
                    "spec": {"template": {"spec": {"containers": [{"env": env}]}}}}

        rows = [deployment(layout.GATEWAY, [{"name": "FIREMUD_FIRST_WALK_BROWSER_ORIGINS", "value": "http://localhost:5173"}]),
                deployment(layout.TCP_PROXY, [{"name": "A", "value": "b"}]), deployment(layout.WORLD, [])]
        before = copy.deepcopy(rows)
        self.assertIs(address.applied(rows), rows)
        address.keep(f"https://{HOST}")
        web, telnet, other = address.applied(rows)
        self.assertEqual(rows, before)
        self.assertEqual(web["spec"]["template"]["spec"]["containers"][0]["env"][0]["value"],
                         f"https://{HOST}")
        self.assertEqual(telnet["spec"]["template"]["spec"]["containers"][0]["env"],
                         [{"name": "A", "value": "b"}, {"name": "TCP_PROXY_MAX_CONNECTIONS", "value": "80"},
                          {"name": "TCP_PROXY_MAX_CONNECTIONS_PER_IP", "value": "5"},
                          {"name": "TCP_PROXY_PROXY_PROTOCOL_PORT", "value": "2325"},
                          {"name": "TCP_PROXY_PROXY_PROTOCOL_CLIENT_CA_CERT", "value": "/telnet-tls/ca.crt"},
                          {"name": "TCP_PROXY_PROXY_PROTOCOL_CLIENT_ID",
                           "value": "spiffe://firemud/ns/playable-dev/sa/telnet-edge"}])
        self.assertIs(other, rows[2])

    def test_the_proxy_gets_a_client_certificate_of_the_workload_authority(self):
        keys = keyring.InstallKeys(private_temporary(self))
        key = keyring._new_key()
        authority = keyring._certificate("workloads", key, None, key, authority=True)
        keys._write("workload-ca/ca.crt", authority.public_bytes(Encoding.PEM))
        keys._write("workload-ca/ca.key", keyring._private_pem(key))
        address = PublicAddress(keys.root.parent)
        for _ in range(2):  # Every ``public`` makes a new one.
            address.write_edge(keys)
        self.assertEqual({path.name: path.stat().st_mode & 0o777 for path in address.edge.iterdir()},
                         {"ca.crt": 0o600, "client.pem": 0o600})
        pem = (address.edge / "client.pem").read_bytes()
        leaf = x509.load_pem_x509_certificate(pem)
        leaf.verify_directly_issued_by(authority)
        self.assertEqual(load_pem_private_key(pem, None).public_key(), leaf.public_key())
        names = leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
        self.assertEqual(names.get_values_for_type(x509.UniformResourceIdentifier),
                         ["spiffe://firemud/ns/playable-dev/sa/telnet-edge"])
        self.assertEqual(list(leaf.extensions.get_extension_for_class(x509.ExtendedKeyUsage).value),
                         [ExtendedKeyUsageOID.CLIENT_AUTH])

    def test_the_overlay_still_has_the_setting_this_changes(self):
        text = (layout.OVERLAY / "ingress-inputs.yaml").read_text(encoding="utf-8")
        self.assertEqual(text.count("name: FIREMUD_FIRST_WALK_BROWSER_ORIGINS"), 1)
        self.assertIn("{name: telnet-tls, mountPath: /telnet-tls, readOnly: true}", text)

    def test_a_public_name_that_was_cut_off_is_finished_by_the_next_command(self):
        folder = private_temporary(self)
        tool = installer.FirstWalkInstall(folder, SimpleNamespace(release=None, origin=f"https://{HOST}/path"))
        tool.bind = tool._finish_update = lambda: None
        with self.assertRaisesRegex(RuntimeError, "must look like"):
            tool.public()
        self.assertIsNone(tool.journal.state("restart"))
        tool.options.origin = f"https://{HOST}"
        for part in ("keep", "write_edge"):
            with self.subTest(part), patch.object(tool.address, part, side_effect=OSError("cut off")), \
                    self.assertRaises(OSError):
                tool.keys.edge_client = lambda: b"pem"
                tool.keys.read = lambda _name: b"ca"
                tool.public()
            self.assertEqual((tool.journal.state("restart"), tool.address.origin), ("ATTEMPTED", None))
        restarted = []
        tool.restart_services = lambda: restarted.append(tool.address.origin)
        tool._finish_restart()
        self.assertEqual(restarted, [None])

    def test_a_restart_applies_only_the_two_changed_objects(self):
        folder, events = private_temporary(self), []
        tool = installer.FirstWalkInstall(folder, SimpleNamespace(release=None))
        tool.journal.finish("images", {})
        rows = [{"kind": kind, "metadata": {"name": name}} for kind, name in (
            ("Secret", "other"), ("Deployment", layout.GATEWAY), ("Deployment", layout.TCP_PROXY), ("Deployment", layout.WORLD))]
        tool.objects = lambda _images: rows
        tool.cluster = SimpleNamespace(apply=lambda objects, *, force: events.append(
            [row["metadata"]["name"] for row in objects] if force else None), find=lambda *_: None)
        tool._apply_address()
        self.assertEqual(events, [])
        tool.address.keep(f"https://{HOST}")
        tool._apply_address()
        self.assertEqual(events, [[layout.GATEWAY, layout.TCP_PROXY]])


class ServiceTest(unittest.TestCase):
    def setUp(self):
        self.folder, self.ports, self.said, self.now = private_temporary(self), [], [], 0
        self.running, self.closed = lambda: ["a"], set()

    def serve(self, answering, **options):
        def pod_port(_cluster, _deployment, name, port, local):
            return SimpleNamespace(name=name, start=lambda: self.ports.append((name, port, local)), keep=lambda: name not in self.closed,
                                   stop=lambda: self.ports.append("stop " + name))

        with patch.object(opened, "pod_port", pod_port):
            opened.serve(SimpleNamespace(folder=self.folder), SimpleNamespace(keep_answering=answering), telnet_port=1,
                         gateway_port=2, registered=["a"], processes=lambda: self.running(), out=self.said.append, clock=lambda: self.now,
                         **options)

    def test_it_tells_the_service_manager_and_stops_on_sigterm(self):
        address = str(self.folder / "notify")
        with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as manager:
            manager.bind(address)

            def answering(stopped):
                manager.setblocking(False)
                with self.assertRaises(BlockingIOError):  # Not ready before the first look at the processes.
                    manager.recv(100)
                self.assertFalse(stopped(0))
                self.assertEqual(manager.recv(100), b"READY=1")
                os.kill(os.getpid(), signal.SIGTERM)
                self.assertTrue(stopped(5))

            with patch.dict(os.environ, {"NOTIFY_SOCKET": address}):
                self.serve(answering)
            self.assertEqual(manager.recv(100), b"STOPPING=1")
        self.assertEqual(self.ports, [("Telnet", 2323, 1), ("The Gateway", 8080, 2), "stop The Gateway", "stop Telnet"])
        self.assertEqual([path.name for path in self.folder.iterdir()], ["notify"])  # No password file.

    def test_it_is_ready_only_while_every_port_is_open(self):
        def answering(stopped):
            for closed in ({"Telnet"}, {"Telnet for the proxy"}, set()):
                self.assertEqual(self.said, [])
                self.closed, self.now = closed, self.now + 60
                stopped(0)
            self.assertEqual(len(self.said), 1)

        self.serve(answering, proxy_port=3)

    def test_the_public_proxy_gets_a_port_of_its_own(self):
        self.serve(lambda _stopped: None, proxy_port=3)
        self.assertEqual(self.ports[2], ("Telnet for the proxy", 2325, 3))
        self.assertIn("stop Telnet for the proxy", self.ports)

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

        self.running, self.ports = lambda: ["b"], []  # It restarted between its registration and the first look.
        with self.assertRaisesRegex(RuntimeError, "must register it again"):
            self.serve(lambda stopped: stopped(0))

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
        self.data, self.copy, self.whole = b"world", None, True
        self.staged = {}
        self.packaged = ROWS
        events = self.events

        def copy_data():
            events.append("copy")
            self.copy = self.data

        def forget():
            self.copy = None

        self.cluster = SimpleNamespace(
            get=lambda kind, name: {"kind": kind, "metadata": {"name": name}}, data_can_be_copied=lambda _bytes=0: True, data_bytes=lambda: 1,
            copy_is_whole=lambda slot=None: self.whole and (slot is None or slot in self.staged),
            copy_data=copy_data, forget_copy=forget, forget_restore=lambda slot: self.staged.pop(slot, None),
            copy_back=self.copy_back, admin_sql=lambda *_: events.append("mark restored"),
            stop=lambda *names: events.append(f"stop {' '.join(names)}"), start=lambda *names: events.append(f"start {' '.join(names)}"),
            save_identity=lambda path: os.close(os.open(path, os.O_CREAT, 0o600)), save_copy=self.save_copy,
            load_copy=self.load_copy)
        (self.folder / "keys").mkdir()
        (self.folder / "keys/passwords.json").write_text("{}", encoding="ascii")
        (self.folder / "telnet-edge").mkdir()
        (self.folder / "telnet-edge/client.pem").write_text("pem", encoding="ascii")
        (self.folder / "world-content.json").write_text("{}", encoding="ascii")
        journal = state.Journal(self.folder)
        journal.finish("cluster", {"clusterUid": "c"})
        journal.finish("images", {"head": "a", "local": dict.fromkeys(layout.SERVICES, "image")})
        self.tool = installer.FirstWalkInstall(self.folder, SimpleNamespace(), out=lambda _line: None)
        self.tool.cluster = self.cluster
        self.tool.registration = SimpleNamespace(everything_stops=nullcontext)
        self.tool.stop_services = lambda: events.append("stop services")
        self.tool.start_services = lambda: events.append("start services")
        self.tool.open_browser = lambda: None
        self.tool.ensure_registered = lambda: events.append("register")
        self.tool.reregister = lambda: events.append("reregister")
        for target, name, value in (
            (backups, "applied_migrations", lambda *_: ROWS), (backups, "image_migrations", lambda *_: self.packaged),
        ):
            patcher = patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def save_copy(self, path, name="./postgres/data", **kind):
        with tarfile.open(path, "w:gz") as archive:
            entry = tarfile.TarInfo(name)
            entry.size = 0 if kind else len(self.copy)
            for key, value in kind.items():
                setattr(entry, key, value)
            archive.addfile(entry, io.BytesIO(self.copy))

    def load_copy(self, path, slot):
        with tarfile.open(path) as archive:
            self.staged[slot] = archive.extractfile("./postgres/data").read()

    def copy_back(self, slot):
        self.data = self.staged[slot]

    def test_failed_start_can_be_replaced_by_the_world_saved_before_restore(self):
        broken, saved = private_temporary(self), private_temporary(self)
        self.data = b"cannot start"
        backups.backup(self.tool, broken)
        self.data = b"good"

        def start():
            if self.data == b"cannot start":
                raise RuntimeError("failed to start")
            self.events.append("start services")

        self.tool.start_services = start
        self.tool.options = SimpleNamespace(source=broken, to=saved, discard_current=False)
        with self.assertRaisesRegex(RuntimeError, "failed to start"):
            self.tool.restore()
        self.tool.journal = state.Journal(self.folder)
        self.events.clear()
        self.tool.options = SimpleNamespace(source=saved, to=None, discard_current=True)
        self.tool.restore()
        self.assertEqual((self.data, self.staged), (b"good", {}))
        self.assertEqual(self.events, [f"stop {layout.WORLD}", "stop services", f"stop {' '.join(layout.BACKING)}",
                                       f"start {' '.join(layout.BACKING)}", "mark restored", "start services", "reregister"])

    def test_incomplete_replacement_leaves_the_interrupted_restore_resumable(self):
        target = private_temporary(self)
        backups.backup(self.tool, target)
        self.events.clear()
        self.staged[0] = b"previous"
        self.tool.journal.attempt_restore(0)
        self.tool.options = SimpleNamespace(source=target, to=None, discard_current=True)
        self.whole = False
        with self.assertRaisesRegex(RuntimeError, "misses a part"):
            self.tool.restore()
        self.tool.journal = state.Journal(self.folder)
        self.assertEqual((self.events, self.staged, self.tool.journal.restore_slot()), ([], {0: b"previous"}, 0))
        with self.assertRaisesRegex(RuntimeError, "staged restore"):
            self.tool._finish_update()
        self.assertEqual(self.events, [])
        self.whole = True
        self.tool._finish_update()
        self.assertEqual((self.data, self.tool.journal.restore_slot()), (b"previous", None))

    def test_discard_cannot_bypass_interrupted_version_rollback(self):
        self.tool.options = SimpleNamespace(source=self.folder, to=None, discard_current=True)
        self.tool.journal.attempt(updates.STEP)
        with patch.object(updates, "put_back", side_effect=RuntimeError("rollback required")) as rollback, \
                self.assertRaisesRegex(RuntimeError, "rollback required"):
            self.tool.restore()
        rollback.assert_called_once_with(self.tool)
        self.assertEqual((self.events, self.staged), ([], {}))

    def test_only_confirmed_loss_revokes_an_active_registration_before_backup_and_update(self):
        self.tool.journal.finish("characters", {})
        self.tool.journal.finish("issuer", {})
        self.tool.registration.revoke_before_change = lambda: setattr(self.tool.journal, "registration", None)
        target = self.folder / "new"
        for action in (lambda: backups.backup(self.tool, target), lambda: updates.update(self.tool, {"commit": "b"})):
            for failure in (RuntimeError, coordination.CoordinationLost):
                with self.subTest(action=action, failure=failure):
                    active = {"state": "ACTIVE", "revision": 1}
                    self.tool.journal.registration = active
                    with patch.object(coordination, "require_whole", side_effect=failure("failure")), self.assertRaises(failure):
                        action()
                    self.assertEqual(self.tool.journal.registration, None if failure is coordination.CoordinationLost else active)
                    self.assertEqual((target.exists(), self.events), (False, []))

    def test_a_backup_brings_the_same_world_back(self):
        target = private_temporary(self)
        backups.backup(self.tool, target)
        self.assertEqual(self.events, [
            "stop services", f"stop {' '.join(layout.BACKING)}", "copy", f"start {' '.join(layout.BACKING)}",
            "start services", "register"])
        self.assertEqual((self.copy, self.tool.journal.state("update")), (None, "DONE"))
        self.assertEqual({path.stat().st_mode & 0o077 for path in target.iterdir() if path.name != "data.tar.gz"}, {0})
        with tarfile.open(target / "installation.tar.gz") as archive:
            for name in ("keys/passwords.json", "world-content.json"):
                self.assertEqual(archive.extractfile(name).read(), b"{}")
            self.assertEqual(archive.extractfile("telnet-edge/client.pem").read(), b"pem")
            self.assertNotIn("update", json.load(archive.extractfile("journal.json"))["steps"])
            self.assertEqual([row["metadata"]["name"] for row in json.load(archive.extractfile("signer.json"))],
                             ["jwt-signing-keys", "jwt-jwks"])
        self.data = b"later"
        # A newer version may still take the backup, as long as it only adds migrations.
        self.tool.journal.finish("images", {**self.tool.journal.receipt("images"), "head": "b"})
        self.packaged = {**ROWS, (3,): ROWS[(1,)]}
        backups.restore(self.tool, target)
        self.assertEqual((self.data, self.events[-1]), (b"world", "reregister"))

    def test_an_older_realm_policy_cannot_replace_the_running_world(self):
        target, keep = private_temporary(self), self.folder / "keep"
        backups.backup(self.tool, target)
        self.events.clear()
        self.tool.journal.finish("images", {**self.tool.journal.receipt("images"), "head": "b"})
        self.packaged = {**ROWS, (1039,): ROWS[(1,)]}
        with self.assertRaisesRegex(RuntimeError, "V1039"):
            backups.restore(self.tool, target, keep=keep)
        self.assertEqual((self.events, keep.exists()), ([], False))

    def test_a_backup_that_is_cut_off_never_puts_an_older_copy_back(self):
        self.copy = b"older"
        self.tool.stop_services = lambda: self.fail("cut off")
        with self.assertRaises(AssertionError):
            backups.backup(self.tool, private_temporary(self))
        self.assertEqual((self.copy, self.tool.journal.state("update")), (None, "ATTEMPTED"))

    def test_what_cannot_be_restored_is_refused_before_any_change(self):
        target = private_temporary(self)
        backups.backup(self.tool, target)
        journal, images = self.tool.journal, self.tool.journal.receipt("images")
        for words, change, undo in (
            ("another installation", lambda: journal.finish("cluster", {"clusterUid": "other"}),
             lambda: journal.finish("cluster", {"clusterUid": "c"})),
            ("migrations differ", lambda: (journal.finish("images", {**images, "head": "b"}), setattr(self, "packaged", {})),
             lambda: journal.finish("images", images)),
            ("V1042 requires a new installation",
             lambda: (journal.finish("images", {**images, "head": "b"}), setattr(self, "packaged", {**ROWS, (1042,): ROWS[(1,)]})),
             lambda: journal.finish("images", images)),
            ("V1082 requires a new installation",
             lambda: (journal.finish("images", {**images, "head": "b"}), setattr(self, "packaged", {**ROWS, (1082,): ROWS[(1,)]})),
             lambda: journal.finish("images", images)),
            ("misses a part", lambda: setattr(self, "whole", False), lambda: setattr(self, "whole", True)),
            ("installation.tar.gz is damaged", lambda: (target / "installation.tar.gz").rename(target / "away"),
             lambda: (target / "away").rename(target / "installation.tar.gz")),
            ("data.tar.gz is damaged", lambda: (target / "data.tar.gz").write_bytes(b"other"), lambda: None),
            ("no complete backup", (target / "backup.json").unlink, lambda: None),
        ):
            self.events.clear()
            change()
            with self.subTest(words), self.assertRaisesRegex(RuntimeError, words):
                backups.restore(self.tool, target)
            undo()
            self.assertEqual((self.events, self.data), ([], b"world"))

    def lost(self):
        raise coordination.CoordinationLost("lost")

    def test_a_world_that_lost_data_is_no_ordinary_backup(self):
        target = private_temporary(self) / "new"
        self.tool.require_whole_coordination = self.lost
        with self.assertRaises(coordination.CoordinationLost):
            backups.backup(self.tool, target)
        self.assertEqual((self.events, target.exists()), ([], False))

    def test_a_restore_can_save_the_present_world_first(self):
        old, present = private_temporary(self), private_temporary(self)
        backups.backup(self.tool, old)
        self.data, said = b"present", []
        self.tool.out = said.append
        self.tool.require_whole_coordination = self.lost
        self.events.clear()
        backups.restore(self.tool, old, keep=present)
        self.assertIn("old passwords", " ".join(said))
        self.assertIn("repeat every block and password change", said[-1])
        self.assertEqual(self.data, b"world")
        self.assertNotIn("register", self.events)
        backups.restore(self.tool, present)
        self.assertEqual(self.data, b"present")

    def test_data_that_a_backup_never_holds_is_refused(self):
        target = private_temporary(self)
        backups.backup(self.tool, target)
        self.copy = b"other"
        for name, kind in (
            ("./postgres/link", {"type": tarfile.SYMTYPE, "linkname": "/etc"}),
            ("./postgres/link", {"type": tarfile.LNKTYPE, "linkname": "./postgres/data"}),
            ("./postgres/device", {"type": tarfile.BLKTYPE}), ("./postgres/pipe", {"type": tarfile.FIFOTYPE}),
            ("./other/file", {}), ("./postgres", {}), ("./postgres/../../file", {}), ("/postgres/file", {}),
        ):
            self.save_copy(target / "data.tar.gz", name, **kind)
            facts = json.loads((target / "backup.json").read_bytes())
            facts["sha256"] = sha256((target / "data.tar.gz").read_bytes()).hexdigest()
            (target / "backup.json").write_text(json.dumps(facts), encoding="ascii")
            self.events.clear()
            with self.subTest(name, **kind), self.assertRaisesRegex(RuntimeError, "never has"):
                backups.restore(self.tool, target)
            self.assertEqual(self.events, [])

    def test_no_snapshot_of_the_keys_stays_behind(self):
        root = private_temporary(self)
        kept = root / "snapshot"
        for name, script in (("crictl", f'[ "$1" = ps ] && exit; touch {kept} {kept}.part'), ("tar", "exit 1")):
            (root / name).write_text(f"#!/bin/sh\n{script}\n", encoding="ascii")
            (root / name).chmod(0o700)
        cluster = object.__new__(clusters.FirstWalkCluster)
        cluster.dock = ["env", f"PATH={root}:{os.environ['PATH']}"]
        with patch.object(clusters, "_IDENTITY", str(kept)):
            with self.assertRaises(installer.subprocess.CalledProcessError):
                cluster.save_identity(root / "file")
            self.assertEqual(sorted(path.name for path in root.iterdir()), ["crictl", "file", "tar"])
            kept.touch()
            cluster._run = lambda argv, _body, **_k: installer.subprocess.run(argv, check=True)
            with patch.object(clusters, "_COPY", str(root / "copy")):
                cluster.forget_copy()
            self.assertFalse(kept.exists())

    def test_a_backup_never_overwrites_a_folder(self):
        target = private_temporary(self)
        (target / "file").touch()
        with self.assertRaisesRegex(RuntimeError, "must be empty"):
            backups.backup(self.tool, target)
        with self.assertRaisesRegex(RuntimeError, "absolute path"):
            backups.backup(self.tool, Path("here"))
        self.assertEqual(self.events, [])

    def test_a_restore_has_no_objects_to_put_back(self):
        cluster = object.__new__(clusters.FirstWalkCluster)
        cluster.change = lambda *_a, **_k: self.fail("kubectl refuses to apply nothing")
        cluster.apply([], force=True)

    def test_the_file_holds_the_whole_copy(self):
        root = private_temporary(self)
        cluster = object.__new__(clusters.FirstWalkCluster)
        cluster.dock, cluster._run = [], lambda argv, _body, **_k: installer.subprocess.run(
            argv, check=True, capture_output=True, text=True).stdout
        with patch.object(clusters, "_COPY", str(root / "copy")):
            (root / "copy/postgres").mkdir(parents=True)
            (root / "copy/postgres/.hidden").write_text("row", encoding="ascii")
            cluster.save_copy(root / "file")
            self.assertEqual((root / "file").stat().st_mode & 0o777, 0o600)
            (root / "copy/postgres/extra").touch()
            cluster.load_copy(root / "file", 0)
            staged = root / "copy.restore-0"
            self.assertEqual([path.name for path in (staged / "postgres").iterdir()], [".hidden"])
            self.assertTrue((root / "copy/postgres/extra").exists())
            for name in ("postgres/data/PG_VERSION", *(f"{name}/appendonlydir/appendonly.aof.manifest"
                                                       for name in layout.REDIS)):
                self.assertFalse(cluster.copy_is_whole(0))
                (staged / name).parent.mkdir(parents=True)
                (staged / name).write_text("x", encoding="ascii")
            self.assertTrue(cluster.copy_is_whole(0))


class CommandTest(unittest.TestCase):
    def test_lost_data_has_an_exit_code_of_its_own(self):
        def lost(_tool):
            raise coordination.CoordinationLost("Coordination Redis has lost data")

        folder = private_temporary(self)
        with (patch.object(installer.FirstWalkInstall, "require_installed_checkout"),
              patch.object(installer.FirstWalkInstall, "reregister", lost), redirect_stderr(io.StringIO()) as said):
            self.assertEqual(installer.main(["reregister", "--folder", str(folder)]), 40)
        self.assertIn("lost data", said.getvalue())

    def test_public_backup_and_restore_name_what_is_missing(self):
        folder = private_temporary(self)
        for command, option in (("public", "--origin"), ("backup", "--to"), ("restore", "--from")):
            with patch.object(installer.FirstWalkInstall, "require_installed_checkout"), \
                    redirect_stderr(io.StringIO()) as said:
                self.assertEqual(installer.main([command, "--folder", str(folder)]), 1)
            self.assertIn(option, said.getvalue())
        for extra in ([], ["--to", "/new", "--discard-current"]):
            with patch.object(installer.FirstWalkInstall, "require_installed_checkout"), \
                    redirect_stderr(io.StringIO()) as said:
                self.assertEqual(installer.main(["restore", "--folder", str(folder), "--from", "/old", *extra]), 1)
            self.assertIn("--discard-current", said.getvalue())
        self.assertEqual(json.loads((folder / "journal.json").read_bytes())["steps"], {})


if __name__ == "__main__":
    unittest.main()
