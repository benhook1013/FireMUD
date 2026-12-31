#!/usr/bin/env python3
"""Synthetic lifecycle ordering only: no real Docker, PostgreSQL or Gradle."""
import json
import os
import pathlib
import shlex
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest

REPO = pathlib.Path(__file__).resolve().parents[2]
LOCK_DECLARATION = "local lock_dir=/tmp/firemud-compose-postgres-restore.lock"

# Each executable records only symbolic operations. It never delegates to a
# real container, SQL client, migration executable or network service.
FAKE_COMMON = """import os, pathlib, sys, time
def trace(event):
    with open(os.environ["TRACE"], "a") as stream:
        stream.write(os.environ["ROLE"] + " " + event + "\\n")
def event(name):
    trace(name)
    if os.environ.get("BLOCK") == name:
        pathlib.Path(os.environ["STARTED"]).touch()
        deadline = time.monotonic() + 10
        while not pathlib.Path(os.environ["RELEASE"]).exists():
            if time.monotonic() >= deadline:
                raise SystemExit(3)
            time.sleep(0.01)
    if os.environ.get("FAIL") == name:
        raise SystemExit(1)
"""
FAKE_IDENTITY = """import json
state_file = pathlib.Path(os.environ["STATE"])
def state():
    return json.loads(state_file.read_text())
def change(**updates):
    current = state()
    current.update(updates)
    state_file.write_text(json.dumps(current))
def identity(database, user, endpoint=False):
    current = state()
    if endpoint and (current["closed"] or os.environ.get("FAULT") == "unreadable"):
        raise SystemExit(1)
    system = "200" if endpoint and os.environ.get("FAULT") == "mismatch" else "100"
    print("|".join((system, "10", database, user, str(current["run"]))))
    if endpoint and os.environ.get("FAULT") == "recreated":
        change(recreated=True)
def container():
    return ("b" if state()["recreated"] else "a") * 64
def service_container():
    return "d" * 64
"""
FAKE_DOCKER = FAKE_COMMON + FAKE_IDENTITY + r"""
args = sys.argv[1:]
if args[:2] == ["context", "show"]:
    print("fixture-context")
    raise SystemExit(0)
if args[:2] == ["context", "inspect"]:
    print("tcp://not-local" if os.environ.get("FAULT") == "remote-context" else "unix:///fixture/docker.sock")
    raise SystemExit(0)
assert args[:2] == ["--context", "fixture-context"]
command, *args = args[2:]
if command == "compose":
    while args and args[0] == "-f":
        del args[:2]
    assert args[:2] == ["-p", "fixture"]
    command, *args = args[2:]
    if command == "ps":
        if args[-1] == "postgres":
            print(container())
            if os.environ.get("FAULT") == "ambiguous":
                print("c" * 64)
        else:
            event("service-status")
            if os.environ.get("FAULT") != "absent-service" and (state()["service_running"] or "-a" in args):
                print(service_container())
                if os.environ.get("FAULT") == "ambiguous-service":
                    print("e" * 64)
    else:
        raise AssertionError("unexpected fake Compose command")
elif command == "inspect":
    fmt = args[args.index("--format") + 1]
    if args[-1] == container():
        if "NetworkSettings.Networks" in fmt:
            assert "(json .GlobalIPv6Address)" in fmt
            ipv6 = "2001:db8::2" if os.environ.get("FAULT") == "dual-stack" else ""
            print("172.20.0.2", json.dumps(ipv6))
        else:
            print(container() + "|true|fixture|postgres")
    else:
        assert args[-1] == service_container()
        if "Config.Entrypoint" in fmt:
            if os.environ.get("FAULT") != "custom-entrypoint":
                print("standard")
        elif ".Mounts" in fmt:
            if os.environ.get("FAULT") == "custom-mount":
                print("unsupported")
        elif "Config.Env" in fmt:
            print("FIREMUD_POSTGRES_HOST=postgres")
            print("FIREMUD_POSTGRES_PORT=5432")
            print("FIREMUD_POSTGRES_DB=" + ("other" if os.environ.get("FAULT") == "wrong-service-db" else os.environ["FIREMUD_POSTGRES_DB"]))
            print("FIREMUD_POSTGRES_USER=" + os.environ["FIREMUD_POSTGRES_USER"])
            schema = "account_service" if os.environ["SERVICE"] == "account-service" else "gateway"
            print("SERVICE_SCHEMA=" + ("other" if os.environ.get("FAULT") == "wrong-effective-schema" else schema))
            if os.environ.get("FAULT") != "default-binding":
                print("FIREMUD_POSTGRES_DATABASE=" + ("other" if os.environ.get("FAULT") == "wrong-effective-db" else os.environ["FIREMUD_POSTGRES_DB"]))
                print("FIREMUD_POSTGRES_USERNAME=" + os.environ["FIREMUD_POSTGRES_USER"])
            if os.environ.get("FAULT") == "unsupported-override":
                print("unsupported-override")
        else:
            print(service_container() + "|" + str(state()["service_running"]).lower() + "|fixture|" + os.environ["SERVICE"])
elif command == "port":
    assert args == [container(), "5432/tcp"]
    print("0.0.0.0:5433" if os.environ.get("FAULT") == "wrong-port" else "0.0.0.0:5432")
elif command == "stop":
    assert args == [service_container()] and state()["service_running"]
    event("service-stop")
    change(service_running=False)
elif command == "start":
    assert args == [service_container()] and not state()["service_running"]
    event("service-restart")
    change(service_running=True)
elif command == "restart":
    assert args == [container()]
    event("postgres-restart")
    change(run=state()["run"] + 1)
elif command == "exec":
    if args[0] == service_container():
        assert args[1:] == ["getent", "ahosts", "postgres"]
        address = "172.20.0.3" if os.environ.get("FAULT") == "wrong-service-dns" else "172.20.0.2"
        print(address + " STREAM postgres")
        print(address + " DGRAM")
        raise SystemExit(0)
    assert args[:2] == ["-i", container()]
    assert args[2:4] == ["sh", "-ec"] and args[5] == "sh"
    if args[4].startswith("test "):
        assert args[6:] == [os.environ["FIREMUD_POSTGRES_USER"]]
        raise SystemExit(0)
    client, user, database, *arguments = args[6:]
    assert user == os.environ["FIREMUD_POSTGRES_USER"]
    if client == "pg_restore":
        event("load")
        assert sys.stdin.read() == "synthetic fixture\n"
    elif client == "psql":
        if any("pg_control_system()" in arg for arg in arguments):
            identity(database, user)
        elif any("current_setting(" in arg for arg in arguments):
            event("verify-closed")
            if state()["closed"]:
                print("closed")
        elif any("pg_file_settings" in arg for arg in arguments):
            assert database == "postgres" and not state()["closed"]
            print({"listener-override": "1", "listener-unreadable": ""}.get(os.environ.get("FAULT"), "0"))
        elif any("RESET listen_addresses" in arg for arg in arguments):
            event("open")
            change(closed=False)
        elif any("SET listen_addresses" in arg for arg in arguments):
            event("close")
            change(closed=True)
        elif any("CREATE SCHEMA" in arg for arg in arguments):
            event("drop")
        else:
            assert database == "postgres"
            event("ready")
    else:
        raise AssertionError("unexpected fake client")
else:
    raise AssertionError("unexpected fake Docker command")
"""
FAKE_ENDPOINT = FAKE_COMMON + FAKE_IDENTITY + """
args = sys.argv[1:]
assert args[args.index("-h") + 1] == "127.0.0.1"
assert args[args.index("-p") + 1] == "5432"
assert any("pg_control_system()" in arg for arg in args)
identity(args[args.index("-d") + 1], args[args.index("-U") + 1], endpoint=True)
"""
FAKE_FLOCK = FAKE_COMMON + """
import fcntl
event("lock-request")
assert sys.argv[1] == "-x"
descriptor = int(sys.argv[2])
try:
    fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
except BlockingIOError:
    trace("lock-wait")
    fcntl.flock(descriptor, fcntl.LOCK_EX)
trace("lock-acquired")
"""
FAKE_GRADLE = FAKE_COMMON + FAKE_IDENTITY + """
assert sys.argv[1:] in (
    ["--no-configuration-cache", ":account-service:flywayMigrate"],
    ["--no-configuration-cache", ":spring-cloud-gateway:flywayMigrate"],
)
event("migrate-start")
event("migrate-end")
if os.environ.get("FAULT") == "recreated-after-repair":
    change(recreated=True)
"""


class ResetRestoreLockContract(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = pathlib.Path(temporary.name)
        self.scripts = self.root / "dev-tools/restores"
        self.scripts.mkdir(parents=True)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.trace = self.root / "trace"
        self.trace.touch()
        self.dump = self.root / "fixture"
        self.dump.write_text("synthetic fixture\n")
        self.release = self.root / "release"
        self.started = self.root / "started"
        self.state = self.root / "state"
        self.state.write_text(json.dumps({"closed": False, "run": 1, "recreated": False, "service_running": True}))
        self.children = []
        self.addCleanup(self.stop_children)

        for filename in ("reset-service-db.sh", "restore-db.sh"):
            shutil.copy(REPO / "dev-tools/restores" / filename, self.scripts)
        helper = (REPO / "dev-tools/restores/closed-postgres.shlib").read_text()
        # Keep the production lock identity unchanged; only the disposable
        # fixture uses a private OS lock directory.
        self.assertEqual(helper.count(LOCK_DECLARATION), 1)
        helper = helper.replace(
            LOCK_DECLARATION, "local lock_dir=" + shlex.quote(str(self.root / "lock"))
        )
        (self.scripts / "closed-postgres.shlib").write_text(helper)
        for project in ("account-service", "spring-cloud-gateway"):
            migrations = self.root / "services" / project / "src/main/resources/db/migration"
            migrations.mkdir(parents=True)
            (migrations / "V1__fixture.sql").write_text("CREATE TABLE fixture (id integer);\n")
        self.fake(self.bin / "docker", FAKE_DOCKER)
        self.fake(self.bin / "flock", FAKE_FLOCK)
        self.fake(self.bin / "psql", FAKE_ENDPOINT)
        self.fake(self.root / "gradlew", FAKE_GRADLE)

    @staticmethod
    def fake(path, code):
        path.write_text("#!" + sys.executable + "\n" + code)
        path.chmod(0o700)

    def launch(self, role, service=None, block="", fail="", fault="", overrides=None):
        command = (
            [str(self.scripts / "restore-db.sh"), str(self.dump)]
            if service is None
            else [str(self.scripts / "reset-service-db.sh"), service]
        )
        env = {
            "PATH": str(self.bin) + os.pathsep + os.defpath,
            "HOME": str(self.root),
            "TMPDIR": str(self.root),
            "TRACE": str(self.trace),
            "ROLE": role,
            "STARTED": str(self.started),
            "RELEASE": str(self.release),
            "BLOCK": block,
            "FAIL": fail,
            "FAULT": fault,
            "SERVICE": service or "",
            "STATE": str(self.state),
            "FIREMUD_POSTGRES_HOST": "127.0.0.1",
            "FIREMUD_POSTGRES_PORT": "5432",
            "FIREMUD_POSTGRES_DB": "fixture_db",
            "FIREMUD_POSTGRES_USER": "fixture_user",
            "COMPOSE_PROJECT_NAME": "fixture",
        }
        env.update(overrides or {})
        child = subprocess.Popen(command, env=env, stdin=subprocess.DEVNULL,
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                 start_new_session=True)
        self.children.append(child)
        return child

    def stop_children(self):
        self.release.touch()
        for child in self.children:
            if child.poll() is None:
                os.killpg(child.pid, signal.SIGTERM)
            child.communicate(timeout=5)

    def events(self):
        return self.trace.read_text().splitlines()

    def wait_until(self, predicate):
        deadline = time.monotonic() + 5
        while not predicate():
            if time.monotonic() >= deadline:
                self.fail("synthetic operation did not reach its expected trace boundary")
            time.sleep(0.01)

    def assert_waiting_before_mutation(self, child, role):
        def reached():
            return child.poll() is not None or any(
                event.startswith(role + " ") and event not in
                (role + " lock-request", role + " service-status")
                for event in self.events()
            )
        self.wait_until(reached)
        trace = [event for event in self.events() if event.startswith(role + " ")]
        self.assertEqual(trace, [role + " lock-request", role + " lock-wait"])
        self.assertIsNone(child.poll())

    def finish(self, child, expected=0):
        stdout, stderr = child.communicate(timeout=30)
        self.assertEqual(child.returncode, expected, (stdout, stderr, self.events()))

    def restore_then_reset(self, service):
        first = self.launch("first", block="load")
        self.wait_until(self.started.exists)
        second = self.launch("second", service)
        self.assert_waiting_before_mutation(second, "second")
        self.release.touch()
        self.finish(first)
        self.finish(second)
        events = self.events()
        self.assertLess(events.index("first open"), events.index("second service-stop"))

    def reset_then_restore(self, service):
        first = self.launch("first", service, block="migrate-start")
        self.wait_until(self.started.exists)
        second = self.launch("second")
        self.assert_waiting_before_mutation(second, "second")
        self.release.touch()
        self.finish(first)
        self.finish(second)
        events = self.events()
        self.assertLess(events.index("first service-restart"), events.index("second close"))

    def test_account_reset_waits_before_any_mutation(self):
        self.restore_then_reset("account-service")

    def test_other_reset_waits_before_any_mutation(self):
        self.restore_then_reset("gateway")

    def test_account_reset_holds_lock_through_repair_and_restart(self):
        self.reset_then_restore("account-service")

    def test_other_reset_holds_lock_through_repair_and_restart(self):
        self.reset_then_restore("gateway")

    def test_failed_account_lock_never_mutates(self):
        child = self.launch("first", "account-service", fail="lock-request")
        self.finish(child, 1)
        self.assertEqual(self.events(), ["first lock-request"])

    def test_failed_other_lock_never_mutates(self):
        child = self.launch("first", "gateway", fail="lock-request")
        self.finish(child, 1)
        self.assertEqual(self.events(), ["first lock-request"])

    def test_failed_account_load_does_not_reopen_or_repair(self):
        child = self.launch("first", "account-service", fail="drop")
        self.finish(child, 1)
        self.assertIn("first close", self.events())
        for forbidden in ("open", "migrate-start", "service-restart"):
            self.assertNotIn("first " + forbidden, self.events())

    def test_failed_migration_does_not_restart_service(self):
        child = self.launch("first", "account-service", fail="migrate-start")
        self.finish(child, 1)
        self.assertIn("first open", self.events())
        self.assertNotIn("first service-restart", self.events())

    def assert_identity_refusal(self, service=None, fault="", overrides=None):
        child = self.launch("first", service, fault=fault, overrides=overrides)
        self.finish(child, 1)
        for event in ("service-stop", "postgres-up", "close", "postgres-restart",
                      "drop", "load", "open", "migrate-start", "service-restart"):
            self.assertNotIn("first " + event, self.events())

    def test_restore_refuses_ambiguous_or_unreadable_identity(self):
        for fault in ("mismatch", "unreadable", "wrong-port", "remote-context", "ambiguous", "recreated",
                      "listener-override", "listener-unreadable"):
            with self.subTest(fault=fault):
                self.trace.write_text("")
                self.state.write_text(json.dumps({"closed": False, "run": 1, "recreated": False, "service_running": True}))
                self.assert_identity_refusal(fault=fault)

    def test_reset_refuses_ambiguous_or_recreated_identity(self):
        for service in ("account-service", "gateway"):
            for fault in ("mismatch", "unreadable", "recreated", "listener-override"):
                with self.subTest(service=service, fault=fault):
                    self.trace.write_text("")
                    self.state.write_text(json.dumps({"closed": False, "run": 1, "recreated": False, "service_running": True}))
                    self.assert_identity_refusal(service, fault=fault)

    def test_explicit_target_required_without_guessing(self):
        for override in ({"FIREMUD_POSTGRES_HOST": ""},
                         {"FIREMUD_POSTGRES_DB": ""},
                         {"COMPOSE_PROJECT_NAME": ""},
                         {"FIREMUD_POSTGRES_PORT": "0"},
                         {"PGHOSTADDR": "ambiguous"}):
            with self.subTest(override=override):
                self.trace.write_text("")
                self.assert_identity_refusal(overrides=override)
                self.assertEqual(self.events(), [])

    def test_already_closed_target_is_not_automatically_reopened(self):
        self.state.write_text(json.dumps({"closed": True, "run": 1, "recreated": False, "service_running": True}))
        self.assert_identity_refusal()
        self.assertTrue(json.loads(self.state.read_text())["closed"])

    def test_replacement_after_repair_prevents_service_restart(self):
        child = self.launch("first", "gateway", fault="recreated-after-repair")
        self.finish(child, 1)
        self.assertIn("first migrate-end", self.events())
        self.assertNotIn("first service-restart", self.events())

    def test_ambiguous_or_mismatched_running_service_is_not_stopped(self):
        for fault in ("ambiguous-service", "wrong-service-db", "wrong-service-dns", "dual-stack",
                      "wrong-effective-db", "wrong-effective-schema", "default-binding", "unsupported-override",
                      "custom-entrypoint", "custom-mount"):
            with self.subTest(fault=fault):
                self.trace.write_text("")
                self.state.write_text(json.dumps({"closed": False, "run": 1, "recreated": False, "service_running": True}))
                self.assert_identity_refusal("gateway", fault=fault)
                self.assertTrue(json.loads(self.state.read_text())["service_running"])

    def test_canonical_effective_defaults_remain_supported(self):
        child = self.launch("first", "gateway", fault="default-binding",
                            overrides={"FIREMUD_POSTGRES_DB": "firemud",
                                       "FIREMUD_POSTGRES_USER": "firemud"})
        self.finish(child)
        self.assertIn("first service-restart", self.events())

    def test_previously_stopped_or_absent_service_refuses_without_mutation(self):
        for service in ("account-service", "gateway"):
            for fault in ("", "absent-service"):
                with self.subTest(service=service, fault=fault):
                    self.trace.write_text("")
                    initial = {"closed": False, "run": 1, "recreated": False, "service_running": False}
                    self.state.write_text(json.dumps(initial))
                    self.assert_identity_refusal(service, fault=fault)
                    self.assertEqual(json.loads(self.state.read_text()), initial)
                    self.assertNotIn("first migrate-end", self.events())


if __name__ == "__main__":
    unittest.main(verbosity=2)
