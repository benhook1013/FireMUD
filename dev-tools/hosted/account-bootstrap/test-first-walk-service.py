"""The always-on game, its public name and its backups, against fakes. No cluster."""

import copy
import errno
import io
import json
import os
import signal
import socket
import sys
import tarfile
import tempfile
import time
import unittest
from contextlib import nullcontext, redirect_stderr, redirect_stdout
from hashlib import sha256
from pathlib import Path
from threading import Event, Thread
from types import SimpleNamespace
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parent / "first-walk"))

import first_walk_backup as backups
import first_walk_clock as clocks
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


class PublicClockTest(unittest.TestCase):
    def setUp(self):
        self.folder = private_temporary(self)
        self.boot = self.folder / "boot"
        self.boot.write_text("12345678-1234-1234-1234-123456789012\n")
        boot = patch.object(clocks, "_BOOT", self.boot)
        boot.start()
        self.addCleanup(boot.stop)
        self.nodes = [{"metadata": {"name": layout.NODE, "uid": "pinned"},
                       "status": {"nodeInfo": {"bootID": self.boot.read_text().strip()}}}]
        self.pods = [{"metadata": {"labels": {"app": name}}, "spec": {"nodeName": layout.NODE}}
                     for name in (*layout.SERVICES, *layout.BACKING)]
        self.cluster = SimpleNamespace(folder=self.folder, scope=SimpleNamespace(node_uid="pinned"), sql=Mock(return_value="0"),
                                       items=lambda kind: {"nodes": self.nodes, "pods": self.pods}[kind])
        self.libc = Mock()
        self.fd, self.write = os.pipe()
        self.addCleanup(os.close, self.write)
        self.libc.timerfd_create.side_effect = lambda *_: os.dup(self.fd)
        self.addCleanup(os.close, self.fd)
        self.libc.timerfd_settime.return_value = 0
        libc = patch.object(clocks.ctypes, "CDLL", return_value=self.libc)
        libc.start()
        self.addCleanup(libc.stop)
        self.state, self.error = 0, 1000

        def sample(value):
            value._obj.seconds, value._obj.maxerror = 100, self.error
            return self.state

        self.libc.ntp_gettimex.side_effect = sample

    def service(self, answering, *, proxy=3):
        opened.serve(self.cluster, SimpleNamespace(keep_answering=answering), telnet_port=1,
                     gateway_port=2, proxy_port=proxy, registered=[], processes=list, out=lambda _: None)

    def test_single_kernel_including_all_pods_and_postgres(self):
        clocks.single_host(self.cluster)
        for pod in self.pods:
            with self.subTest(pod=pod["metadata"]["labels"]["app"]), patch.dict(pod["spec"], nodeName="elsewhere"), \
                    self.assertRaisesRegex(RuntimeError, "one Kind node"):
                clocks.single_host(self.cluster)
        with patch.dict(self.pods[0]["spec"], runtimeClassName="vm"), self.assertRaisesRegex(RuntimeError, "one Kind node"):
            clocks.single_host(self.cluster)
        with patch.object(self, "pods", self.pods[1:]), self.assertRaisesRegex(RuntimeError, "one Kind node"):
            clocks.single_host(self.cluster)
        self.nodes.append(self.nodes[0])
        with self.assertRaisesRegex(RuntimeError, "one Kind node"):
            clocks.single_host(self.cluster)
        self.nodes.pop()
        self.cluster.scope.node_uid = "replacement"
        with self.assertRaisesRegex(RuntimeError, "one Kind node"):
            clocks.single_host(self.cluster)
        self.cluster.scope.node_uid = "pinned"
        self.nodes[0]["status"]["nodeInfo"]["bootID"] = "another kernel"
        with self.assertRaisesRegex(RuntimeError, "one Kind node"):
            clocks.single_host(self.cluster)

    def test_nothing_opens_without_qualified_time_even_without_telnet_proxy(self):
        for self.state, self.error in ((5, 0), (-1, 0), (0, -1), (0, 5_000_001)):
            self.cluster.folder = private_temporary(self)
            with self.subTest(state=self.state, error=self.error), patch.object(opened.LocalPort, "start") as start:
                with self.assertRaisesRegex(RuntimeError, "clock"):
                    self.service(self.fail, proxy=None)
                start.assert_not_called()
                self.assertTrue(clocks.PublicClock(self.cluster).held)
        self.cluster.folder = private_temporary(self)
        self.state, self.error = 0, 5_000_000
        with clocks.linux_clock() as (check, _):
            check()
        self.libc.timerfd_settime.return_value = -1
        with patch.object(opened.LocalPort, "start") as start, self.assertRaisesRegex(RuntimeError, "clock"):
            self.service(self.fail)
        start.assert_not_called()

    def test_interactive_play_with_the_public_address_is_covered_too(self):
        PublicAddress(self.folder).keep(f"https://{HOST}")
        self.libc.ntp_gettimex.side_effect = OSError()
        with patch.object(opened.LocalPort, "start") as start, self.assertRaises(OSError):
            opened.keep_open(self.cluster, None, None, page=lambda _: None)
        start.assert_not_called()

    def test_real_play_service_commands_read_the_clock_again_after_resolving_the_pod(self):
        # HAProxy can use the first child immediately. Simulate a step during kubectl's last Pod lookup.
        options = installer.arguments(["play", "--service", "--folder", str(self.folder)])
        tool = installer.FirstWalkInstall(self.folder, options)
        tool.cluster = self.cluster
        tool.journal.finish("cluster", {"containerId": "known"})
        tool.address.keep(f"https://{HOST}")
        tool.require_installed_checkout = tool.reregister = tool.ensure_registered = tool._players_may_leave = lambda: None
        tool.answering = lambda: nullcontext(SimpleNamespace(keep_answering=self.fail))
        self.cluster.kube = ["kubectl"]

        def pod_of(_name):
            os.write(self.write, b"step")
            return {}, {"metadata": {"name": "proxy"}}

        self.cluster.pod_of = pod_of
        with (
            patch.object(installer, "start_own_node"),
            patch.object(installer, "processes", return_value=[]),
            patch.object(opened.socket, "socket"),
            patch.object(opened.subprocess, "Popen") as launch,
            patch.object(opened, "_tell_systemd") as notify,
            self.assertRaisesRegex(RuntimeError, "clock"),
        ):
            tool.play()
        launch.assert_not_called()
        notify.assert_not_called()

    def test_new_node_closes_the_already_open_service(self):
        def answering(stopped):
            self.nodes.append(self.nodes[0])
            stopped(0)

        with (
            patch.object(opened.LocalPort, "start"),
            patch.object(opened.LocalPort, "stop") as stop,
            patch.object(opened, "_LOOK_SECONDS", 0),
            self.assertRaisesRegex(RuntimeError, "one Kind node"),
        ):
            self.service(answering)
        self.assertEqual(stop.call_count, 3)

    def test_small_corrections_and_the_entire_margin_are_allowed_but_no_more(self):
        clock = clocks.PublicClock(self.cluster)
        second = clocks._SECOND
        with (
            patch.object(clocks.time, "time_ns", side_effect=[100 * second, 99 * second, 60 * second, 60 * second - 1]),
            patch.object(clocks.time, "clock_gettime_ns", side_effect=[0, 0, 0, 0] + [10 * second] * 4),
        ):
            clock.sample(lambda: False)
            clock.sample(lambda: False)
            clock.sample(lambda: False)  # Ten elapsed seconds and forty lost.
            with self.assertRaisesRegex(RuntimeError, "moved back"):
                clock.sample(lambda: False)
        self.assertEqual(clock.high, 100 * second)

    def test_small_corrections_in_separate_guard_windows_do_not_accumulate(self):
        clock = clocks.PublicClock(self.cluster)
        second = clocks._SECOND
        with (
            patch.object(clocks.time, "time_ns", side_effect=[100 * second, 500 * second, 900 * second]),
            patch.object(clocks.time, "clock_gettime_ns", side_effect=[0, 0, 430 * second, 430 * second,
                                                                       860 * second, 860 * second]),
            clocks.linux_clock() as (check, _),
        ):
            for self.state in (0, 1, 4):
                clock.sample(check)
        self.assertEqual(clock.high, 900 * second)

    def test_step_notification_checks_real_issuance_instead_of_tripping_on_any_adjustment(self):
        with (
            clocks.linux_clock() as (check, fd),
            patch.object(clocks.select, "select", return_value=([fd], [], [])),
            patch.object(clocks.os, "read", side_effect=OSError(errno.ECANCELED, "clock changed")),
            patch.object(clocks.time, "time_ns", return_value=1000 * clocks._SECOND),
        ):
            clock = clocks.PublicClock(self.cluster)
            clock.sample(check)  # A small correction, no token ahead.
            self.cluster.sql.return_value = "3000"  # Issued during an excursion entirely between samples.
            with self.assertRaisesRegex(RuntimeError, "recorded LOGIN"):
                clock.sample(check)
            self.assertEqual(clock.high, 3000 * clocks._SECOND)
        self.assertEqual(self.libc.timerfd_settime.call_args.args[1], 3)  # ABSTIME | CANCEL_ON_SET

    def test_large_rollback_survives_a_new_service_then_needs_360_seconds_past_the_high(self):
        now = [1000 * clocks._SECOND]

        def answering(stopped):
            now[0] += 800 * clocks._SECOND
            stopped(0)
            now[0] -= 700 * clocks._SECOND
            stopped(0)

        with (
            patch.object(opened.LocalPort, "start") as start,
            patch.object(opened.LocalPort, "keep", return_value=True),
            patch.object(clocks.time, "time_ns", lambda: now[0]),
        ):
            with self.assertRaisesRegex(RuntimeError, "clock"):
                self.service(answering)
            self.assertEqual(clocks.PublicClock(self.cluster).high, 1800 * clocks._SECOND)
            now[0] = 2160 * clocks._SECOND - 1
            with self.assertRaisesRegex(RuntimeError, "1 more second"):
                clocks.clear_clock_hold(self.cluster)
            now[0] += 1
            start.reset_mock()
            with self.assertRaisesRegex(RuntimeError, "clear-clock-hold"):
                self.service(self.fail)
            start.assert_not_called()
            clocks.clear_clock_hold(self.cluster)
            self.service(lambda stopped: stopped(0))
            self.assertFalse(clocks.PublicClock(self.cluster).held)

    def clear(self):
        with (
            patch.object(installer.FirstWalkInstall, "bind", return_value=self.cluster),
            patch.object(opened.LocalPort, "start") as start,
            redirect_stderr(io.StringIO()) as error,
            redirect_stdout(io.StringIO()) as out,
        ):
            code = installer.main(["clear-clock-hold", "--folder", str(self.folder)])
        start.assert_not_called()
        return code, error.getvalue() + out.getvalue()

    def test_command_never_guesses_past_uncertain_evidence_or_a_far_ahead_issuer(self):
        clocks.PublicClock(self.cluster).save(True)
        with patch.object(clocks.time, "time_ns", return_value=5000 * clocks._SECOND):
            for result in ("", "missing", "-1"):
                self.cluster.sql.return_value = result
                self.assertIn("cannot establish", self.clear()[1])
            self.cluster.sql.side_effect = OSError()
            self.assertIn("cannot establish", self.clear()[1])
            self.cluster.sql.side_effect = None
            self.cluster.sql.return_value = "90000000"
            code, detail = self.clear()
            self.assertEqual(code, 1)
            self.assertIn("ahead", detail)
            self.assertIn("no override", detail)
            self.assertTrue(clocks.PublicClock(self.cluster).held)
        self.cluster.sql.return_value = "0"  # A later restore cannot lower the saved high point.
        with patch.object(clocks.time, "time_ns", return_value=90000360 * clocks._SECOND):
            self.state = 5
            self.assertEqual(self.clear()[0], 1)
            self.state = 0
            with state.install_lock(self.folder):
                self.assertEqual(self.clear()[0], 1)
            self.assertTrue(clocks.PublicClock(self.cluster).held)
            self.assertEqual(self.clear()[0], 0)
            self.assertFalse(clocks.PublicClock(self.cluster).held)

    def test_crash_leaves_an_armed_hold_and_private_play_still_works(self):
        now = [1000 * clocks._SECOND]
        with patch.object(clocks.time, "time_ns", lambda: now[0]), clocks.watch_clock(self.cluster) as watch:
            # Snapshot the durable bytes after a new high, before the normal exit records it.
            now[0] += 180 * clocks._SECOND
            watch.check()
            path = self.folder / "public-clock.json"
            crashed = path.read_bytes()
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertGreaterEqual(clocks.PublicClock(self.cluster).high, now[0])
        path.write_bytes(crashed)
        with patch.object(opened.LocalPort, "start") as start, self.assertRaisesRegex(RuntimeError, "clear-clock-hold"):
            self.service(self.fail)
        start.assert_not_called()
        with patch.object(opened.LocalPort, "start") as start, patch.object(opened, "write_sign_ins", return_value=path):
            opened.keep_open(self.cluster, SimpleNamespace(root=self.folder), SimpleNamespace(keep_answering=lambda _: None),
                             page=lambda _: None, out=lambda _: None)
        self.assertEqual(start.call_count, 2)
        self.assertEqual(path.read_bytes(), crashed)
        with patch.object(clocks.time, "time_ns", return_value=now[0] + 359 * clocks._SECOND):
            self.assertEqual(self.clear()[0], 1)
        self.cluster.sql.return_value = "5000"
        with patch.object(clocks.time, "time_ns", return_value=5100 * clocks._SECOND):
            self.assertEqual(self.clear()[0], 1)
        self.assertEqual(clocks.PublicClock(self.cluster).high, 5000 * clocks._SECOND)

    def wait(self, now, **options):
        """Runs the service's own wait with a clock that only its sleep moves. Returns what it slept and said."""
        slept, said = [], []

        def sleep(seconds):
            self.assertTrue(clocks.PublicClock(self.cluster).held or self.state)
            slept.append(seconds)
            now[0] += int(seconds * clocks._SECOND)
            options.get("later", lambda: None)()

        with patch.object(clocks.time, "time_ns", lambda: now[0]):
            clocks.wait_for_clock(self.cluster, said.append, waiting=lambda: slept.append("alive"), sleep=sleep)
        return slept, said

    def test_after_an_abrupt_end_the_next_start_waits_as_long_as_the_command_and_opens_by_itself(self):
        now = [1000 * clocks._SECOND]
        with patch.object(clocks.time, "time_ns", lambda: now[0]), clocks.watch_clock(self.cluster) as watch:
            watch.check()
            crashed = (self.folder / "public-clock.json").read_bytes()
        (self.folder / "public-clock.json").write_bytes(crashed)
        self.cluster.sql.return_value = "1100"  # The clock was ahead between two reads, and a LOGIN used that.
        now[0] += 60 * clocks._SECOND
        slept, said = self.wait(now)
        self.assertEqual(now[0], (1100 + 360) * clocks._SECOND)
        self.assertEqual(slept[0], "alive")
        self.assertLessEqual(max(seconds for seconds in slept if seconds != "alive"), 30)
        self.assertEqual(len(said), 2)
        self.assertFalse(clocks.PublicClock(self.cluster).held)
        self.assertEqual(self.wait(now), ([], []))  # After an orderly end nothing has to be waited for.

    def test_a_start_waits_until_the_clock_is_synchronized(self):
        for held in (False, True):
            with self.subTest(held=held):
                now = [5000 * clocks._SECOND]
                clock = clocks.PublicClock(self.cluster)
                clock.high = 1000 * clocks._SECOND
                clock.save(held)
                self.state = 5
                slept, said = self.wait(now, later=lambda: setattr(self, "state", 0))
                self.assertEqual(slept, ["alive", 10])
                self.assertIn("unsynchronized", said[0])
                self.assertFalse(clocks.PublicClock(self.cluster).held)

    def test_only_a_clock_that_moved_back_needs_a_person(self):
        for back in (False, True):
            with self.subTest(back=back):
                now = [10_000 * clocks._SECOND]

                def answering(stopped, now=now, back=back):
                    stopped(0)
                    if back:
                        now[0] -= 100 * clocks._SECOND
                    else:
                        self.state = 5
                    stopped(0)

                with (
                    patch.object(opened.LocalPort, "start"), patch.object(opened.LocalPort, "keep", return_value=True),
                    patch.object(clocks.time, "time_ns", lambda now=now: now[0]),
                    self.assertRaisesRegex(RuntimeError, "clock"),
                ):
                    self.service(answering)
                self.state = 0
                if not back:
                    self.wait(now)
                    self.assertGreaterEqual(now[0], 10_360 * clocks._SECOND)
                    (self.folder / "public-clock.json").unlink()
                    continue
                now[0] = 90_000 * clocks._SECOND  # However long ago it was.
                with self.assertRaisesRegex(RuntimeError, "clear-clock-hold"):
                    self.wait(now)
                with patch.object(clocks.time, "time_ns", lambda now=now: now[0]):
                    self.assertEqual(self.clear()[0], 0)
                self.assertEqual(self.wait(now), ([], []))

    def test_a_clock_that_moved_back_after_a_crash_needs_a_person_too(self):
        now = [10_000 * clocks._SECOND]
        path = self.folder / "public-clock.json"
        with patch.object(clocks.time, "time_ns", lambda: now[0]), clocks.watch_clock(self.cluster) as watch:
            watch.check()
            crashed = path.read_bytes()
        for back, person in ((50, False), (51, True), (9000, True)):
            with self.subTest(back=back):
                path.write_bytes(crashed)
                now[0] = (10_000 - back) * clocks._SECOND
                if not person:
                    self.wait(now)
                    self.assertFalse(clocks.PublicClock(self.cluster).held)
                    continue
                with self.assertRaisesRegex(RuntimeError, "clear-clock-hold"):
                    self.wait(now)
                now[0] = 90_000 * clocks._SECOND  # Waiting, or a corrected clock, does not end it.
                with self.assertRaisesRegex(RuntimeError, "clear-clock-hold"):
                    self.wait(now)
                with patch.object(clocks.time, "time_ns", lambda: now[0]):
                    self.assertEqual(self.clear()[0], 0)
                self.assertFalse(clocks.PublicClock(self.cluster).held)

    def test_a_start_never_guesses_when_the_last_login_is_unknown(self):
        clocks.PublicClock(self.cluster).save(True)
        self.cluster.sql.return_value = "missing"
        with self.assertRaisesRegex(RuntimeError, "cannot establish"):
            self.wait([5000 * clocks._SECOND])
        clocks._save(self.folder, True, None)
        with self.assertRaisesRegex(RuntimeError, "cannot be cleared"):
            self.wait([5000 * clocks._SECOND])

    def test_unreadable_clock_and_interrupted_final_write_cannot_reopen_the_game(self):
        with patch.object(clocks.time, "time_ns", side_effect=OSError()), self.assertRaises(OSError):
            self.service(self.fail)
        self.assertTrue(clocks.PublicClock(self.cluster).held)
        write = clocks.write_private

        def interrupt_clear(path, contents):
            write(path, contents)
            if not json.loads(contents)["held"]:
                raise OSError("interrupted before replacement")

        with patch.object(clocks, "write_private", interrupt_clear), self.assertRaisesRegex(OSError, "before replacement"):
            clocks.clear_clock_hold(self.cluster)
        self.assertTrue(clocks.PublicClock(self.cluster).held)
        with patch.object(opened.LocalPort, "start") as start, self.assertRaisesRegex(RuntimeError, "clock hold"):
            self.service(self.fail)
        start.assert_not_called()

    def test_fault_during_a_slow_attestation_kills_forwards_and_prevents_reopening(self):
        children, killed, ports = [], Event(), []

        def spawn(*_args, **_kwargs):
            child = Mock()
            child.poll.return_value = None
            children.append(child)
            if len(children) == 3:
                child.kill.side_effect = killed.set
            return child

        def port(*_args):
            child = SimpleNamespace(name="forward", stop=lambda: None, keep=lambda: True)
            child.start = lambda: child.launch(["kubectl"])
            ports.append(child)
            return child

        def answering(stopped):
            self.assertFalse(stopped(0))
            os.write(self.write, b"step")
            self.assertTrue(killed.wait(3))  # No further call to stopped() to make this happen.
            for child in children:
                child.kill.assert_called_once()
            with self.assertRaisesRegex(RuntimeError, "clock"):
                ports[0].start()
            self.assertEqual(len(children), 3)
            stopped(0)

        with patch.object(opened, "pod_port", port), patch.object(clocks.subprocess, "Popen", spawn), \
                patch.object(opened, "_tell_systemd") as notify, self.assertRaisesRegex(RuntimeError, "clock"):
            self.service(answering)
        notify.assert_called_once_with("READY=1")

    def test_sync_loss_gets_no_kubernetes_retry_or_readiness(self):
        def answering(stopped):
            self.state = 5
            stopped(0)

        with patch.object(opened.LocalPort, "start"), patch.object(opened, "_tell_systemd") as notify, \
                self.assertRaisesRegex(RuntimeError, "clock"):
            self.service(answering)
        notify.assert_not_called()


class ServiceTest(unittest.TestCase):
    def setUp(self):
        self.folder, self.ports, self.said, self.now = private_temporary(self), [], [], 0
        self.running, self.closed = lambda: ["a"], set()
        slow = patch.object(opened, "_STOP_SECONDS", 60)  # Only the test of a slow read needs the watcher.
        slow.start()
        self.addCleanup(slow.stop)

    def serve(self, answering, **options):
        def pod_port(_cluster, _deployment, name, port, local):
            return SimpleNamespace(name=name, start=lambda: self.ports.append((name, port, local)), keep=lambda: name not in self.closed,
                                   stop=lambda: self.ports.append("stop " + name))

        with patch.object(opened, "pod_port", pod_port), patch.object(opened, "watch_clock", return_value=nullcontext()):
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
        self.assertEqual(self.ports, [("Telnet", 2323, 1), ("The Gateway", 8080, 2), *["stop The Gateway", "stop Telnet"] * 2])
        self.assertEqual([path.name for path in self.folder.iterdir()], ["notify"])  # No password file.

    def test_a_stop_closes_the_ports_before_the_last_checks(self):
        for while_waiting in (True, False):
            with self.subTest(while_waiting=while_waiting):
                stop, self.ports = Event(), []

                def wait(_seconds, stop=stop):
                    stop.set()
                    return True

                def answering(stopped, stop=stop, while_waiting=while_waiting):
                    if not while_waiting:
                        stop.set()
                    self.assertTrue(stopped(5))
                    self.ports.append("last checks")

                signals = SimpleNamespace(is_set=stop.is_set, wait=wait)
                self.serve(answering, signals=lambda signals=signals: nullcontext(signals))
                self.assertEqual(self.ports[2:5], ["stop The Gateway", "stop Telnet", "last checks"])

    def test_a_stop_during_a_slow_read_closes_the_ports_and_announces_nothing(self):
        for answer in ("same", "restarted", "none"):
            with self.subTest(answer):
                stop, self.ports = Event(), []

                def running(stop=stop, answer=answer):
                    stop.set()
                    for _ in range(200):
                        if "stop Telnet" in self.ports:
                            break
                        time.sleep(0.01)
                    self.ports.append("read ends")
                    if answer == "none":
                        raise RuntimeError("no answer")
                    return ["a"] if answer == "same" else ["b"]

                self.running = running
                with patch.object(opened, "_STOP_SECONDS", 0.01), patch.object(opened, "_tell_systemd") as notify:
                    self.serve(lambda stopped: self.assertTrue(stopped(5)), signals=lambda stop=stop: nullcontext(stop))
                self.assertEqual(self.ports[2:5], ["stop The Gateway", "stop Telnet", "read ends"])
                notify.assert_called_once_with("STOPPING=1")

    def test_a_stop_starts_no_forward_again_and_reads_nothing(self):
        kept, waiting = [], Event()

        def pod_port(_cluster, _deployment, name, *_):
            def keep():
                kept.append(name)
                waiting.set()  # The stop comes while the first forward is down.
                return False
            return SimpleNamespace(name=name, start=lambda: None, keep=keep, stop=lambda: None)

        def answering(stopped):
            self.assertTrue(stopped(5))
            self.assertTrue(stopped(5))

        with patch.object(opened, "pod_port", pod_port), patch.object(opened, "watch_clock", return_value=nullcontext()):
            opened.serve(SimpleNamespace(folder=self.folder), SimpleNamespace(keep_answering=answering), telnet_port=1,
                         gateway_port=2, registered=["a"], processes=self.fail, out=self.said.append,
                         signals=lambda: nullcontext(waiting))
        self.assertEqual((kept, self.said), (["Telnet"], ["play: closed"]))

    def test_a_stop_while_the_ports_open_opens_nothing_more_and_never_plays(self):
        started, stop = [], Event()

        def pod_port(_cluster, _deployment, name, *_):
            return SimpleNamespace(name=name, start=lambda: (started.append(name), stop.set()), keep=self.fail,
                                   stop=lambda: started.append("stop " + name))

        cluster = SimpleNamespace(folder=self.folder)
        attestor = SimpleNamespace(keep_answering=lambda _: self.fail("answers"))
        options = {"before_play": lambda: self.fail("plays"), "out": self.said.append, "signals": lambda: nullcontext(stop)}
        with patch.object(opened, "pod_port", pod_port), patch.object(opened, "watch_clock", return_value=nullcontext()):
            opened.serve(cluster, attestor, telnet_port=1, gateway_port=2, proxy_port=3, registered=["a"],
                         processes=self.fail, **options)
            self.assertEqual(started, ["Telnet", "stop Telnet for the proxy", "stop The Gateway", "stop Telnet"])
            started.clear()
            stop.clear()
            opened.keep_open(cluster, None, attestor, page=lambda _: None, **options)
        self.assertEqual(started, ["Telnet", "stop The Gateway", "stop Telnet"])
        self.assertEqual([line.split()[0] for line in self.said], ["play:", "Closed."])
        self.assertEqual([*self.folder.iterdir()], [])

    def test_a_port_closes_when_the_tool_is_killed(self):
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            number = probe.getsockname()[1]
        child = os.fork()
        if not child:
            try:
                opened.LocalPort("Telnet", number, lambda: [
                    sys.executable, "-m", "http.server", str(number), "--bind", "127.0.0.1"], self.folder / "log").start()
                (self.folder / "open").touch()
                signal.pause()
            finally:
                os._exit(1)
        port = opened.LocalPort("Telnet", number, None, None)
        try:
            for _ in range(100):
                if (self.folder / "open").exists():
                    break
                time.sleep(0.1)
            self.assertTrue(port._answers())
        finally:
            os.kill(child, signal.SIGKILL)
            os.waitpid(child, 0)
        for _ in range(50):
            if not port._answers():
                break
            time.sleep(0.1)
        self.assertFalse(port._answers())

    def test_a_port_stops_waiting_for_its_program(self):
        for during_lookup in (True, False):
            with self.subTest(during_lookup=during_lookup):
                stop, launched = Event(), []

                def command(stop=stop, during_lookup=during_lookup):
                    if during_lookup:
                        stop.set()
                    return ["sleep", "60"]

                def launch(*args, stop=stop, launched=launched, **options):
                    stop.set()
                    launched.append(installer.subprocess.Popen(*args, **options))
                    return launched[-1]

                with socket.socket() as probe:
                    probe.bind(("127.0.0.1", 0))
                    number = probe.getsockname()[1]
                port = opened.LocalPort("Telnet", number, command, self.folder / "log")
                port.launch, port.stopping = launch, stop.is_set
                with patch.object(opened.time, "sleep", side_effect=AssertionError("it still waits")):
                    port.start()
                port.stop()
                self.assertEqual([process.poll() is not None for process in launched], [] if during_lookup else [True])

    def test_the_start_rooms_are_given_up_after_the_ports_open_and_before_any_answer(self):
        self.serve(lambda _stopped: self.ports.append("answering"), before_play=lambda: self.ports.append("given up"))
        self.assertEqual(self.ports[1:4], [("The Gateway", 8080, 2), "given up", "answering"])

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

    def test_status_never_writes_a_journal(self):
        """It takes no lock, so an installation can begin while it reads."""
        with patch("builtins.print"):
            self.assertEqual(installer.main(["status", "--folder", str(self.folder)]), 0)
        self.assertEqual([*self.folder.iterdir()], [])
        early = state.Journal(self.folder)
        state.Journal(self.folder).finish("keys", {"complete": True})
        self.assertIsNone(early.state("keys"))
        self.assertEqual(state.Journal(self.folder).state("keys"), "DONE")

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
            folder=self.folder, get=lambda kind, name: {"kind": kind, "metadata": {"name": name}}, data_can_be_copied=lambda _bytes=0: True, data_bytes=lambda: 1,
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

    def test_before_restore_can_resume_it_preserves_an_ahead_issuer_even_after_a_crash(self):
        target = private_temporary(self)
        backups.backup(self.tool, target)
        self.data = b"changed"
        self.cluster.sql = Mock(return_value="9000")
        clocks.PublicClock(self.cluster).save(True)
        with patch.object(backups, "finish_restore", side_effect=OSError("cut off")), self.assertRaises(OSError):
            backups.restore(self.tool, target)
        saved = clocks.PublicClock(self.cluster)
        self.assertTrue(saved.held)
        self.assertEqual(saved.high, 9000 * clocks._SECOND)
        self.assertEqual(self.data, b"changed")
        self.tool.journal = state.Journal(self.folder)
        self.assertEqual(self.tool.journal.state("restore"), "ATTEMPTED")
        self.cluster.sql.side_effect = AssertionError("must use the saved high point")
        backups.finish_restore(self.tool)
        self.assertEqual(self.data, b"world")
        self.assertEqual(clocks.PublicClock(self.cluster).high, saved.high)
        self.assertTrue(clocks.PublicClock(self.cluster).held)

    def test_missing_issuance_evidence_keeps_the_hold_but_allows_the_restore(self):
        target = private_temporary(self)
        backups.backup(self.tool, target)
        self.data = b"changed"
        self.cluster.sql = Mock(side_effect=RuntimeError("old primary is unavailable"))
        clocks.PublicClock(self.cluster).save(True)
        self.tool.out = self.events.append
        backups.restore(self.tool, target)
        self.assertEqual(self.data, b"world")
        self.assertIn(clocks._LOST, self.events)
        self.cluster.sql = Mock(return_value="0")
        with self.assertRaisesRegex(RuntimeError, "cannot be cleared"):
            clocks.clear_clock_hold(self.cluster)
        self.cluster.sql.assert_not_called()

    def test_replacing_an_interrupted_backup_or_restore_keeps_the_latest_login(self):
        for command in ("restore", "backup"):
            with self.subTest(command):
                good, issued = private_temporary(self), 4_000_000_000
                backups.backup(self.tool, good)
                clocks.PublicClock(self.cluster).save(True)
                self.cluster.sql = Mock(return_value=str(issued))
                self.tool.stop_services = Mock(side_effect=RuntimeError("cut off"))
                with self.assertRaisesRegex(RuntimeError, "cut off"):
                    if command == "restore":
                        backups.restore(self.tool, good)
                    else:
                        backups.backup(self.tool, private_temporary(self))
                # PostgreSQL is stopped now.
                self.cluster.sql = Mock(side_effect=RuntimeError("unavailable"))
                self.tool.stop_services = lambda: None
                self.tool.journal = state.Journal(self.folder)
                self.tool.options = SimpleNamespace(source=good, to=None, discard_current=True)
                self.tool.restore()
                clock = clocks.PublicClock(self.cluster)
                self.assertEqual((clock.held, clock.high), (True, issued * 1_000_000_000))
                (self.folder / "public-clock.json").unlink()

    def test_a_backup_during_a_hold_stops_nothing_if_the_latest_login_is_unknown(self):
        clocks.PublicClock(self.cluster).save(True)
        record = (self.folder / "public-clock.json").read_bytes()
        self.cluster.sql = Mock(side_effect=RuntimeError("unavailable"))
        with self.assertRaisesRegex(RuntimeError, "LOGIN issuance"):
            backups.backup(self.tool, private_temporary(self))
        self.assertEqual((self.events, self.tool.journal.backup_attempted()), ([], False))
        self.assertEqual((self.folder / "public-clock.json").read_bytes(), record)
        # A record that is already lost can't get worse, so it doesn't stand in a backup's way.
        clocks._save(self.folder, True, None)
        backups.backup(self.tool, private_temporary(self))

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

    def test_discard_replaces_a_backup_whose_world_never_starts_again(self):
        good = private_temporary(self)
        backups.backup(self.tool, good)
        self.data = b"cannot start"

        def start():
            if self.data == b"cannot start":
                raise RuntimeError("failed to start")
            self.events.append("start services")

        self.tool.start_services, self.cluster.has_copy = start, lambda: self.copy is not None
        self.tool.options = SimpleNamespace(source=good, to=private_temporary(self), discard_current=False)
        with self.assertRaisesRegex(RuntimeError, "failed to start"):
            self.tool.restore()
        self.tool.journal = state.Journal(self.folder)
        self.assertTrue(self.tool.journal.backup_attempted())
        # Without the explicit word the present world is what counts, also while the replacement isn't ready.
        self.tool.options = SimpleNamespace(source=good, to=None, discard_current=True)
        self.whole = False
        with self.assertRaisesRegex(RuntimeError, "misses a part"):
            self.tool.restore()
        with patch.object(updates, "put_back", side_effect=RuntimeError("starts it again")), \
                self.assertRaisesRegex(RuntimeError, "starts it again"):
            self.tool._finish_update()
        self.whole = True
        self.events.clear()
        self.tool.restore()
        self.assertEqual((self.data, self.events[-1]), (b"world", "reregister"))
        journal = state.Journal(self.folder)
        self.assertEqual((journal.state("update"), journal.state("restore")), ("DONE", "DONE"))
        self.assertIsNone(self.copy)

    def test_restore_retry_reclaims_only_the_inactive_slot_if_space_is_low(self):
        target = private_temporary(self)
        backups.backup(self.tool, target)
        for active in (None, 0, 1):
            with self.subTest(active=active):
                self.tool.journal.finish("restore", {})
                inactive = 1 if active == 0 else 0
                self.staged = {inactive: b"unfinished"}
                if active is not None:
                    self.staged[active] = b"previous"
                    self.tool.journal.attempt_restore(active)
                self.events.clear()
                checked = []

                def enough_space(_bytes, checked=checked, inactive=inactive):
                    checked.append(dict(self.staged))
                    return inactive not in self.staged

                self.cluster.data_can_be_copied = enough_space
                with patch.object(backups, "finish_restore", side_effect=OSError("cut off")), self.assertRaises(OSError):
                    backups.restore(self.tool, target)
                retained = {} if active is None else {active: b"previous"}
                self.assertEqual(checked, [{**retained, inactive: b"unfinished"}, retained])
                self.assertEqual(self.staged, {**retained, inactive: b"world"})
                self.assertEqual(self.tool.journal.restore_slot(), inactive)
                self.assertEqual(self.events, [])

    def test_restore_retry_refuses_if_reclaiming_inactive_slot_is_not_enough(self):
        target = private_temporary(self)
        backups.backup(self.tool, target)
        self.staged = {0: b"previous", 1: b"unfinished"}
        self.tool.journal.attempt_restore(0)
        self.events.clear()
        self.cluster.data_can_be_copied = Mock(return_value=False)
        with self.assertRaisesRegex(RuntimeError, "too little free disk space"):
            backups.restore(self.tool, target)
        self.assertEqual(self.cluster.data_can_be_copied.call_count, 2)
        self.assertEqual((self.events, self.staged, self.tool.journal.restore_slot()), ([], {0: b"previous"}, 0))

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

    def test_a_copy_that_cannot_be_removed_costs_neither_the_backup_nor_the_first_error(self):
        forget, said = self.cluster.forget_copy, []
        self.tool.out = said.append

        def stays():
            if self.copy:
                raise RuntimeError("no answer")

        self.cluster.forget_copy = stays
        target = private_temporary(self)
        backups.backup(self.tool, target)
        self.assertEqual(len([line for line in said if "could not be removed" in line]), 1)
        forget()
        self.cluster.save_copy = Mock(side_effect=RuntimeError("the disk is full"))
        with self.assertRaisesRegex(RuntimeError, "disk is full"):
            backups.backup(self.tool, private_temporary(self))
        self.cluster.forget_copy = forget
        backups.restore(self.tool, target)
        self.assertEqual((self.data, self.events[-1]), (b"world", "reregister"))

    def test_a_backup_keeps_the_name_of_every_new_folder(self):
        root = private_temporary(self)
        with patch.object(backups, "_keep_names") as keep:
            backups.backup(self.tool, root / "new/deeper/backup")
        self.assertEqual([call.args[0] for call in keep.call_args_list],
                         [root / "new/deeper/backup", root / "new/deeper", root / "new", root])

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

    def test_a_backup_from_before_the_new_realm_policy_only_returns_to_a_version_from_before_it(self):
        older, newer = private_temporary(self), private_temporary(self)
        backups.backup(self.tool, older)
        self.packaged = {**ROWS, (1039,): ROWS[(1,)]}
        with patch.object(backups, "applied_migrations", lambda *_: self.packaged):
            backups.backup(self.tool, newer)
        self.tool.journal.finish("images", {**self.tool.journal.receipt("images"), "head": "b"})
        self.data = b"later"
        self.events.clear()
        with self.assertRaisesRegex(RuntimeError, f"{layout.GAME_DESIGN}'s migrations differ.*V1039"):
            backups.restore(self.tool, older)
        self.assertEqual((self.events, self.staged, self.data), ([], {}, b"later"))
        backups.restore(self.tool, newer)
        self.assertEqual(self.data, b"world")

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
        cluster._run = lambda argv, _body, **_k: installer.subprocess.run(
            argv, check=True, capture_output=True, text=True).stdout
        with patch.object(clusters, "_IDENTITY", str(kept)), patch.object(clusters, "_COPY", str(root / "copy")):
            with self.assertRaises(installer.subprocess.CalledProcessError):
                cluster.save_identity(root / "file")
            self.assertEqual(sorted(path.name for path in root.iterdir()), ["copy.lock", "crictl", "file", "tar"])
            kept.touch()
            cluster.forget_copy()
            self.assertFalse(kept.exists())

    def test_the_next_snapshot_waits_for_an_interrupted_one(self):
        root = private_temporary(self)
        # The tool that started it is gone. It goes on in the node until this test lets it end.
        (root / "crictl").write_text(f"""#!/bin/sh
[ "$1" = ps ] && exit
echo whole > {root}/snapshot
[ -e {root}/started ] && exit
touch {root}/started
while [ ! -e {root}/go ]; do sleep 0.05; done
""", encoding="ascii")
        (root / "tar").write_text(f"#!/bin/sh\ncat {root}/snapshot\n", encoding="ascii")
        for name in ("crictl", "tar"):
            (root / name).chmod(0o700)
        cluster = object.__new__(clusters.FirstWalkCluster)
        cluster.dock = ["env", f"PATH={root}:{os.environ['PATH']}"]
        cluster._run = lambda argv, _body, **_k: installer.subprocess.run(
            argv, check=True, capture_output=True, text=True).stdout
        waits = []

        def sleep(_seconds):
            if not waits:  # Once let go, the first removes its snapshot shortly before it frees the lock.
                waits.append((root / "snapshot").read_text(encoding="ascii"))
                (root / "go").touch()
            time.sleep(0.05)

        with patch.object(clusters, "_IDENTITY", str(root / "snapshot")), \
                patch.object(clusters, "_COPY", str(root / "copy")):
            first = Thread(target=cluster.save_identity, args=(root / "first",), daemon=True)
            first.start()
            for _ in range(200):
                if (root / "started").exists():
                    break
                time.sleep(0.05)
            with patch.object(clusters, "time", SimpleNamespace(monotonic=time.monotonic, sleep=sleep)):
                cluster.save_identity(root / "second")
            first.join(10)
        self.assertEqual(waits[0], "whole\n")
        self.assertEqual([(root / name).read_text(encoding="ascii") for name in ("first", "second")], ["whole\n"] * 2)
        self.assertFalse((root / "snapshot").exists())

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
        self.assertFalse((folder / "journal.json").exists())


if __name__ == "__main__":
    unittest.main()
