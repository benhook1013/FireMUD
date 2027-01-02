"""Updating a kept first-walk world against fakes: what is refused, what is put back and what is kept. No cluster."""

import io
import json
import os
import stat
import subprocess
import sys
import tempfile
import unittest
from base64 import b64encode
from contextlib import contextmanager, redirect_stderr
from hashlib import sha256
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parent / "first-walk"))

import first_walk_cluster as clusters
import first_walk_install as installer
import first_walk_layout as layout
import first_walk_registration as registrations
import first_walk_release as releases
import first_walk_state as state
import first_walk_update as updates

OLD, NEW = "a" * 40, "b" * 40
DIGEST = "sha256:" + "0" * 64


def private_temporary(test):
    holder = tempfile.TemporaryDirectory()
    test.addCleanup(holder.cleanup)
    folder = Path(holder.name).resolve()
    folder.chmod(0o700)
    return folder


def release(**changes):
    return {"schema": releases.SCHEMA, "commit": NEW,
            "images": {name: f"ghcr.io/x/{name}@{DIGEST}" for name in releases.IMAGES}, **changes}


class ReleaseFileTest(unittest.TestCase):
    def read(self, body):
        path = private_temporary(self) / "release.json"
        path.write_text(json.dumps(body), encoding="utf-8")
        return releases.read_release(path)

    def test_only_a_complete_file_with_exact_images_is_read(self):
        self.assertEqual(self.read(release())["commit"], NEW)
        images = release()["images"]
        for wrong in (
            release(schema="other"), release(commit="develop"), release(extra=1),
            release(images={**images, "minio": f"x@{DIGEST}"}),
            release(images={name: value for name, value in images.items() if name != layout.WORLD}),
            release(images={**images, layout.WORLD: "ghcr.io/x/world:latest"}),
            release(images={**images, layout.WORLD: f"--privileged@{DIGEST}"}),
        ):
            with self.subTest(wrong), self.assertRaises(RuntimeError):
                self.read(wrong)


class RecordedServiceReleaseTest(unittest.TestCase):
    def test_identity_is_stable_for_the_complete_recorded_image_set(self):
        body = release()
        receipt = {"head": body["commit"], "release": body["images"], "local": {"ignored": "local"}}
        expected = "sha256:" + sha256(json.dumps(body, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        self.assertEqual(releases.recorded_service_release_identity(receipt), expected)
        self.assertEqual(releases.recorded_service_release_identity(
            {**receipt, "release": dict(reversed(list(body["images"].items())))}), expected)
        rebuilt = dict(body["images"])
        rebuilt[layout.WORLD] = f"ghcr.io/x/{layout.WORLD}@sha256:{'1' * 64}"
        rebuilt_identity = releases.recorded_service_release_identity({**receipt, "release": rebuilt})
        self.assertIsNotNone(rebuilt_identity)
        self.assertNotEqual(rebuilt_identity, expected)
        changed_commit = releases.recorded_service_release_identity({**receipt, "head": OLD})
        self.assertIsNotNone(changed_commit)
        self.assertNotEqual(changed_commit, expected)
        self.assertEqual(receipt["release"], release()["images"])

    def test_local_or_incomplete_receipts_report_unavailable(self):
        body = release()
        for receipt in ({"head": NEW}, {"head": NEW, "release": None},
                        {"head": NEW, "release": {}}, {"head": "develop", "release": body["images"]}):
            self.assertIsNone(releases.recorded_service_release_identity(receipt))

    def test_status_only_reports_the_recorded_service_identity(self):
        body = release()
        receipt = {"head": NEW, "release": body["images"]}
        for value in (receipt, {"head": NEW, "release": None}):
            messages = []
            journal = SimpleNamespace(
                state=lambda name: "DONE" if name == "images" else None,
                receipt=lambda name, value=value: value if name == "images" else None,
                registration=None)
            tool = SimpleNamespace(journal=journal, out=messages.append,
                                   address=SimpleNamespace(origin=None), keys=SimpleNamespace(complete=False))
            installer.FirstWalkInstall.status(tool)
            self.assertIn(f"version: {NEW}", messages)
            expected = releases.recorded_service_release_identity(value) or "unavailable"
            self.assertIn(f"recorded-service-release: {expected}", messages)


class MigrationTest(unittest.TestCase):
    def test_checksum_is_flyways_own(self):
        """The row Flyway 11 wrote for this repository's own file."""
        content = (layout.REPO / "services/common-saga/src/main/resources/db/migration/saga"
                   / "V1002__saga_step_table.sql").read_bytes()
        self.assertEqual(releases.checksum(content), 539193468)
        for other in (content.replace(b"\n", b"\r\n"), b"\xef\xbb\xbf" + content):
            self.assertEqual(releases.checksum(other), 539193468)

    def jar(self, own, shared):
        library = io.BytesIO()
        with ZipFile(library, "w") as archive:
            for name in shared:
                archive.writestr(name, "SELECT 1;")
        path = private_temporary(self) / "app.jar"
        with ZipFile(path, "w") as archive:
            for name in own:
                archive.writestr("BOOT-INF/classes/" + name, "SELECT 1;")
            archive.writestr("BOOT-INF/lib/common-saga-0.1.0.jar", library.getvalue())
            archive.writestr("BOOT-INF/lib/other.jar", b"never opened")
        return path

    def test_a_jar_holds_its_own_and_the_shared_migrations(self):
        found = releases.jar_migrations(self.jar(
            ["db/migration/V1.0__first_table.sql", "db/migration/V1001.1__x.sql", "db/migration/V1001.1__x.sql.conf",
             "application.yml"], ["db/migration/saga/V1000__saga.sql"]))
        self.assertEqual({version: row["description"] for version, row in found.items()},
                         {(1,): "first table", (1001, 1): "x", (1000,): "saga"})

    def test_a_migration_that_cannot_be_compared_is_refused(self):
        for own, shared in ((["db/migration/R__view.sql"], []), (["db/migration/V2__Code.class"], []),
                            (["db/migration/V1__a.sql", "db/migration/V1.0__b.sql"], []),
                            (["db/migration/V1__a.sql"], ["db/migration/saga/V1__a.sql"])):
            with self.subTest(own), self.assertRaises(RuntimeError):
                releases.jar_migrations(self.jar(own, shared))

    def test_only_newer_migrations_may_be_added(self):
        first, second = {"description": "one", "checksum": 1}, {"description": "two", "checksum": 2}
        applied = {(1,): first, (2,): second}
        self.assertEqual(releases.conflicts(applied, {**applied, (10,): first}), [])
        self.assertEqual(releases.pending(applied, {**applied, (10,): first, (9, 1): first}), ["V9.1", "V10"])
        for packaged, words in (
            ({(1,): first}, "no longer exists"), ({(1,): first, (2,): {**second, "checksum": 3}}, "has changed"),
            ({(1,): first, (2,): {**second, "description": "x"}}, "has changed"),
            ({**applied, (1, 5): first}, "comes before V2"),
        ):
            (reason,) = releases.conflicts(applied, packaged)
            self.assertIn(words, reason)


SCRIPTS = {"installedScript": {"scriptSha256": "1"}}
ROW = {(1,): {"description": "one", "checksum": 1}}
LOGOUT_LABEL = "net.firedevops.firemud.play.browser-logout"
LOGOUT_READER = "bootstrap-and-login-v1"
EFFECT_LABEL = "net.firedevops.firemud.play.tick-effects"
EFFECT_READER = "entity-dispatched-v1"


def pending_item():
    return {"tick_batch": "DRAINED", "tick_effect": "ENTITY_DISPATCHED", "effect_id": "take-1",
            "gameplay_command": "DRAINED", "gameplay_result": "PENDING"}


def reader_image(blobs, head, label, reader):
    """The node's content store, including the config selected by the pinned manifest."""
    def store(body):
        data = json.dumps(body).encode()
        digest = "sha256:" + sha256(data).hexdigest()
        blobs[digest] = data
        return digest

    labels = {"net.firedevops.firemud.play.source": head}
    if reader is not None:
        labels[label] = reader
    config = store({"config": {"Labels": labels}})
    manifest = store({"schemaVersion": 2, "config": {"digest": config}})
    return f"docker.io/library/firemud-playable-dev@{manifest}"


def reader_deployment(service, image, replicas=0):
    container = {"name": service, "image": image}
    return {"kind": "Deployment", "metadata": {"name": service},
            "spec": {"replicas": replicas, "template": {"spec": {"containers": [container]}}}}


def redis_files(users):
    return {name: b64encode(content.encode()).decode() for name, content in (
        ("redis.conf", "maxmemory 1"), ("users.acl", users))}


class FakeCluster:
    """Holds the data and the version as one value, so that putting back is visible."""

    def __init__(self, events):
        self.events = events
        self.ctr = ["test-node", "ctr"]
        self.blobs = {}
        self.account = {head: reader_image(self.blobs, head, LOGOUT_LABEL, LOGOUT_READER) for head in (OLD, NEW)}
        self.session = {head: reader_image(self.blobs, head, EFFECT_LABEL, EFFECT_READER) for head in (OLD, NEW)}
        self.running, self.data, self.copy, self.version = True, "old data", None, OLD
        self.where, self.refuse, self.room_left = {"c1": 1}, False, True
        self.kept, self.fixed = None, {}

    def sql(self, _database, _statement):
        return json.dumps(self.where)

    def admin_sql(self, database, statement):
        assert self.running and database == "game_session_service"
        if "CREATE ROLE firemud_command_operator" in statement:
            self.events.append("command operator")
            return
        assert "restore_pending = true" in statement
        self.events.append("mark restored")

    def exec(self, *_args):
        return "19\n"

    def find(self, kind, name):
        if kind == "deployment" and name in (layout.ACCOUNT, layout.GAME_SESSION):
            images = self.account if name == layout.ACCOUNT else self.session
            return reader_deployment(name, images[self.version], int(self.running))
        if name == "new":
            return None
        if name == "redis-coord-tls":
            users = f"user coord_ops_ro one\nuser gamesession_coord_app {self.version}\n"
            return {"kind": "Secret", "metadata": {"name": name, "uid": "u"}, "immutable": True, "data": redis_files(users)}
        return {"kind": "Deployment" if kind == "deployment" else "Secret",
                "metadata": {"name": name, "uid": "u", "resourceVersion": "1", "annotations": {
                    "deployment.kubernetes.io/revision": "3"}},
                "data": {"key": self.version},
                "spec": {"replicas": 1, "version": self.version}, "status": {"ready": 1}}

    def apply(self, objects, *, force=False, only_try=False):
        if only_try:
            assert "changed" not in [row["metadata"]["name"] for row in objects]
            if self.refuse:
                raise RuntimeError("immutable")
            return
        assert not self.running and force
        self.events.append("apply old")
        assert all("uid" not in row["metadata"] and "status" not in row for row in objects)
        (deployment,) = (row for row in objects if row["metadata"]["name"] == layout.WORLD)
        assert deployment["spec"]["replicas"] == 0
        self.version = deployment["spec"]["version"]

    def would_become(self, row):
        return {**self.find(row["kind"].lower(), row["metadata"]["name"]), **self.fixed}

    def change(self, verb, *args):
        self.events.append(" ".join((verb, *args[:2])))

    def stop(self, *names):
        if "postgres" in names:
            self.running = False
            self.events.append("stop data")

    def start(self, *names):
        if "postgres" in names:
            self.running = True

    def data_can_be_copied(self):
        return self.room_left

    def copy_data(self):
        assert not self.running
        self.copy = self.data

    def has_copy(self):
        return self.copy is not None

    def copy_back(self):
        assert not self.running
        self.data = self.copy

    def forget_copy(self):
        self.copy = None

    def forget_images(self, kept):
        self.kept = kept


class FakeTool:
    postgres = "19"
    update = installer.FirstWalkInstall.update

    def __init__(self, folder):
        self.folder, self.events, self.said = folder, [], []
        self.cluster, self.journal = FakeCluster(self.events), state.Journal(folder)
        self.keys, self.runner = SimpleNamespace(sign_in=lambda _person: self.maybe_miss("name")), None
        self.registration = registrations.Registration(self.cluster, None, self.journal)
        self.operators = SimpleNamespace(read_registration=lambda: {
            "artifact": json.dumps({"issuerCohort": {**SCRIPTS, "other": 1}})})
        self.redis, self.fails, self.no_key, self.observer = "redis@1", None, None, "one"
        self.journal.finish("images", self.images(OLD))
        self.journal.finish("characters", {"player": "Ash", "second-player": "Bryn"})

    def out(self, line):
        self.said.append(line)

    def bind(self):
        return self.cluster

    def images(self, head):
        return {"head": head, "release": release()["images"], "local": {name: name for name in layout.SERVICES}, "driver": f"d@{head}",
                "materializer": f"m@{head}", "workloads": {"redis-coord": "redis@1", layout.WORLD: f"w@{head}",
                                                         layout.ACCOUNT: self.cluster.account[head],
                                                         layout.GAME_SESSION: self.cluster.session[head]}}

    def import_images(self):
        images = self.images(NEW)
        images["workloads"]["redis-coord"] = self.redis
        return images

    def postgres_major(self):
        return self.postgres

    def objects(self, _images):
        self.maybe_miss("coord/new")
        secrets = [{"kind": "Secret", "metadata": {"name": name}, "immutable": True, "data": {"key": value}}
                   for name, value in (("same", OLD), ("changed", NEW))]
        users = f"user coord_ops_ro {self.observer}\nuser gamesession_coord_app {NEW}\n"
        secrets.append({"kind": "Secret", "metadata": {"name": "redis-coord-tls"}, "immutable": True,
                        "data": redis_files(users)})
        return [*secrets, reader_deployment(layout.ACCOUNT, self.cluster.account[NEW]),
                reader_deployment(layout.GAME_SESSION, self.cluster.session[NEW]),
                *({"kind": kind, "metadata": {"name": name}} for kind, name in (
            ("PersistentVolume", "v"), ("Deployment", layout.WORLD), ("ConfigMap", "new")))]

    def maybe_miss(self, key):
        if self.no_key == key:
            raise KeyError(key)

    def maybe_fail(self, name):
        if self.fails == name:
            self.fails = None
            raise RuntimeError(f"no {name}")

    def apply_objects(self, _objects, *, force):
        assert force
        assert not self.cluster.running and self.cluster.copy == self.cluster.data
        assert state.Journal(self.folder).update_copy_required()
        assert [line for line in self.events if "delete" in line] == [
            "delete secret changed", "delete secret redis-coord-tls"]
        self.cluster.version = NEW

    def stop_services(self):
        self.events.append("stop services")

    def start_services(self):
        assert self.cluster.running
        if self.cluster.version == NEW:
            self.cluster.data = "new data"
        self.events.append(f"start {self.cluster.version[0]} on {self.cluster.data}")
        self.maybe_fail("start")

    def open_browser(self):
        pass

    def require_whole_coordination(self):
        pass

    def ensure_registered(self):
        self.maybe_fail("registration")
        self.journal.registration = {"revision": 2, "digest": "x", "state": "ACTIVE"}

    @contextmanager
    def answering(self):
        yield SimpleNamespace(play=None)


class UpdateTest(unittest.TestCase):
    def setUp(self):
        self.tool = FakeTool(private_temporary(self))
        self.enterContext(patch.object(subprocess, "check_output", self.read_node))
        self.packaged = dict(ROW)
        self.probe = lambda *_a, **_k: self.tool.maybe_fail("play")
        for name, value in (
            ("installed_scripts", lambda: SCRIPTS), ("applied_migrations", lambda *_: ROW),
            ("image_migrations", lambda *_: self.packaged), ("still_there", lambda *a, **k: self.probe(*a, **k)),
        ):
            patcher = patch.object(updates, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def read_node(self, command, *, timeout):
        self.assertEqual(list(command[:-1]), [*self.tool.cluster.ctr, "content", "get"])
        return self.tool.cluster.blobs[command[-1]]

    def head(self):
        return self.tool.journal.receipt("images")["head"]

    def run_update(self, commit=NEW):
        path = self.tool.folder / "release.json"
        path.write_text(json.dumps(release(commit=commit)), encoding="utf-8")
        self.tool.options = SimpleNamespace(release=path)
        errors = io.StringIO()
        with patch.object(installer, "FirstWalkInstall", return_value=self.tool), redirect_stderr(errors):
            code = installer.main(["update", "--folder", str(self.tool.folder), "--release", str(path)])
        return code, errors.getvalue()

    def test_the_old_realm_policy_needs_a_new_world_before_shutdown(self):
        self.packaged[(1039,)] = ROW[(1,)]
        self.tool.journal.finish("assignment", {})
        path = self.tool.folder / "release.json"
        path.write_text(json.dumps(release()), encoding="utf-8")
        with (patch.object(installer.FirstWalkInstall, "update", lambda _: updates.update(self.tool, release())),
              redirect_stderr(io.StringIO()) as errors):
            code = installer.main(["update", "--folder", str(self.tool.folder), "--release", str(path)])
        self.assertEqual(code, 10)
        self.assertIn(f"{layout.GAME_DESIGN}: migration V1039", errors.getvalue())
        self.assertNotIn("stop services", self.tool.events)
        self.assertIsNone(self.tool.journal.state("update"))
        self.assertEqual(self.head(), OLD)
        self.assertEqual(updates.world_conflicts(layout.WORLD, ROW, self.packaged), [])
        self.assertEqual(updates.world_conflicts(layout.GAME_DESIGN, self.packaged, self.packaged), [])

    def test_a_newer_version_runs_on_the_kept_world(self):
        self.packaged[(2,)] = ROW[(1,)]
        self.assertTrue(updates.update(self.tool, release()))
        self.assertEqual(self.tool.events.count("command operator"), 1)
        cluster = self.tool.cluster
        self.assertEqual((self.head(), cluster.version, cluster.data, cluster.copy), (NEW, NEW, "new data", None))
        self.assertEqual(self.tool.journal.state("update"), "DONE")
        self.assertEqual(cluster.kept, {f"{name}@{head}" for name in "dmw" for head in (OLD, NEW)}
                         | {"redis@1", *cluster.account.values(), *cluster.session.values()})
        self.assertFalse((self.tool.folder / "update-before.json").exists())
        self.assertIn(f"update: {layout.WORLD} brings V2", self.tool.said)
        self.tool.events.clear()
        self.assertFalse(updates.update(self.tool, release()))
        self.assertEqual(self.tool.events, [])

    def test_other_images_of_the_installed_commit_are_a_new_version(self):
        rebuilt = {**release()["images"], layout.WORLD: f"ghcr.io/x/{layout.WORLD}@sha256:{'e' * 64}"}
        self.assertFalse(updates.update(self.tool, release(commit=OLD)))
        self.assertEqual(self.tool.events, [])
        self.assertTrue(updates.update(self.tool, release(commit=OLD, images=rebuilt)))
        self.assertEqual(self.tool.cluster.data, "new data")

    def test_a_move_before_the_services_stopped_counts(self):
        stop = self.tool.stop_services

        def moving():
            self.tool.cluster.where = {"c1": 2}
            stop()

        self.tool.stop_services = moving
        self.assertTrue(updates.update(self.tool, release()))

    def test_a_copy_left_by_an_earlier_command_is_never_put_back(self):
        self.tool.cluster.copy = "older data"
        self.tool.cluster.data = "old data"

        def cut_off():
            raise KeyboardInterrupt

        self.tool.stop_services, stop = cut_off, self.tool.stop_services
        with self.assertRaises(KeyboardInterrupt):
            updates.update(self.tool, release())
        self.tool.stop_services = stop
        with self.assertRaises(updates.PutBack):
            updates.update(self.tool, release())
        self.assertEqual(self.tool.cluster.data, "old data")

    def test_old_images_that_stay_do_not_make_an_update_fail(self):
        def busy(_kept):
            raise RuntimeError("in use")

        self.tool.cluster.forget_images = busy
        self.assertTrue(updates.update(self.tool, release()))
        self.assertEqual(self.head(), NEW)
        self.assertFalse((self.tool.folder / "update-before.json").exists())

    def test_what_needs_a_new_world_is_found_before_any_change(self):
        def scripts():
            self.enterContext(patch.object(updates, "installed_scripts", lambda: {"installedScript": {"scriptSha256": "2"}}))

        for words, spoil in (
            ("no longer exists", self.packaged.clear), ("Kubernetes refuses", lambda: setattr(self.tool.cluster, "refuse", True)),
            ("Coordination Redis", lambda: setattr(self.tool, "redis", "redis@2")),
            ("PostgreSQL 20", lambda: setattr(self.tool, "postgres", "20")), ("Redis scripts", scripts),
            ("other settings", lambda: setattr(self.tool, "observer", "two")),
            ("needs a key", lambda: setattr(self.tool, "no_key", "coord/new")),
            ("needs a key or password", lambda: setattr(self.tool, "no_key", "name")),
            ("before characters had names.*new installation", lambda: self.tool.journal.attempt("characters")),
        ):
            with self.subTest(words):
                self.tool = FakeTool(private_temporary(self))
                spoil()
                with self.assertRaisesRegex(updates.NeedsNewWorld, words):
                    updates.update(self.tool, release())
                self.assertEqual((self.tool.events, self.head(), self.tool.journal.state("update")), ([], OLD, None))
                self.packaged.update(ROW)

    def test_older_world_is_refused_before_stopping_services_or_copying_data(self):
        for service, version in ((layout.ACCOUNT, 1064), (layout.GAME_DESIGN, 1040), (layout.GAME_DESIGN, 1041),
                                 (layout.GAME_DESIGN, 1042), (layout.WORLD, 1082), (layout.WORLD, 1083)):
            with self.subTest(service=service, version=version):
                added = {**ROW, (version,): ROW[(1,)]}

                def migrations(image, _, owner=service, rows=added):
                    return rows if image == owner else ROW

                with (
                    patch.object(updates, "image_migrations", migrations),
                    self.assertRaisesRegex(updates.NeedsNewWorld, f"{service}.*V{version} requires a new installation"),
                ):
                    updates.update(self.tool, release())
                self.assertEqual((self.tool.events, self.head(), self.tool.journal.state("update")), ([], OLD, None))
                self.assertEqual(updates.world_conflicts(service, added, {**added, (version + 10,): ROW[(1,)]}), [])
                self.assertEqual(updates.world_conflicts(layout.GAME_SESSION, ROW, added), [])

    def test_too_little_disk_space_changes_nothing(self):
        self.tool.cluster.room_left = False
        with self.assertRaisesRegex(RuntimeError, "disk space"):
            updates.update(self.tool, release())
        self.assertEqual(self.tool.events, [])

    def test_both_images_must_enforce_browser_logout_before_the_update_stops_anything(self):
        self.packaged[(1062, 1)] = {"description": "browser logout", "checksum": 2}
        self.enterContext(patch.object(updates, "applied_migrations", return_value=self.packaged))
        for head in (OLD, NEW):
            for reader in (None, "bootstrap-only"):
                with self.subTest(head=head, reader=reader):
                    self.tool = FakeTool(private_temporary(self))
                    cluster = self.tool.cluster
                    cluster.account[head] = reader_image(cluster.blobs, head, LOGOUT_LABEL, reader)
                    self.tool.journal.finish("images", self.tool.images(OLD))
                    self.tool.journal.finish("assignment", {})
                    code, error = self.run_update()
                    self.assertEqual(code, 10)
                    self.assertIn("browser logout", error)
                    self.assertEqual((self.tool.events, self.head(), self.tool.journal.state("update")), ([], OLD, None))
                    self.assertFalse((self.tool.folder / "update-before.json").exists())

    def test_account_runtime_stage_declares_both_logout_checks(self):
        dockerfile = (layout.REPO / "services/account-service/Dockerfile").read_text()
        final_stage = dockerfile.rsplit("FROM ", 1)[1].splitlines()
        self.assertIn(f'LABEL {LOGOUT_LABEL}="{LOGOUT_READER}"', final_stage)

    def test_game_session_runtime_stage_declares_dispatch_recovery(self):
        dockerfile = (layout.REPO / "services/game-session-service/Dockerfile").read_text()
        self.assertIn(f'LABEL {EFFECT_LABEL}="{EFFECT_READER}"', dockerfile.rsplit("FROM ", 1)[1].splitlines())

    def test_identical_migrations_do_not_qualify_an_older_executor_on_either_side(self):
        for head in (OLD, NEW):
            for reader in (None, "drained-only", "other source"):
                with self.subTest(head=head, reader=reader):
                    self.tool = FakeTool(private_temporary(self))
                    cluster = self.tool.cluster
                    cluster.data, cluster.copy = pending_item(), "previous copy"
                    if reader == "other source":
                        cluster.session[head] = cluster.session[NEW if head == OLD else OLD]
                    else:
                        cluster.session[head] = reader_image(cluster.blobs, head, EFFECT_LABEL, reader)
                    self.tool.journal.finish("images", self.tool.images(OLD))
                    self.tool.journal.finish("assignment", {})
                    code, error = self.run_update()
                    self.assertEqual(code, 10)
                    self.assertIn("ENTITY_DISPATCHED", error)
                    self.assertEqual((self.tool.events, self.head(), self.tool.journal.state("update")), ([], OLD, None))
                    self.assertEqual((cluster.running, cluster.data, cluster.copy), (True, pending_item(), "previous copy"))
                    self.assertFalse((self.tool.folder / "update-before.json").exists())

    def test_a_substituted_executor_after_apply_cannot_start_on_an_unresolved_dispatch(self):
        cluster = self.tool.cluster
        cluster.data = pending_item()
        apply = self.tool.apply_objects

        def different_image(*args, **kwargs):
            apply(*args, **kwargs)
            cluster.session[NEW] = cluster.session[OLD]

        self.tool.apply_objects = different_image
        with self.assertRaisesRegex(updates.PutBack, "deployed Game Session"):
            updates.update(self.tool, release())
        self.assertNotIn("start b on new data", self.tool.events)
        self.assertEqual((cluster.version, cluster.running, cluster.data), (OLD, True, pending_item()))
        self.assertIn("mark restored", self.tool.events)

    def test_rollback_rechecks_the_live_executor_before_starting_on_the_restored_copy(self):
        cluster = self.tool.cluster
        cluster.data = pending_item()
        apply = cluster.apply

        def different_image(*args, **kwargs):
            apply(*args, **kwargs)
            if kwargs.get("force"):
                cluster.session[OLD] = cluster.session[NEW]

        self.tool.fails = "registration"
        with patch.object(cluster, "apply", different_image), self.assertRaisesRegex(RuntimeError, "deployed Game Session"):
            updates.update(self.tool, release())
        self.assertFalse(cluster.running)
        self.assertNotIn("mark restored", self.tool.events)
        self.assertEqual((cluster.data, cluster.copy), (pending_item(), pending_item()))
        self.assertEqual(self.tool.journal.state("update"), "ATTEMPTED")

    def test_interrupted_update_checks_the_installed_executor_even_for_a_same_version_request(self):
        for copied, wrong_source in ((False, False), (True, False), (True, True)):
            with self.subTest(copied=copied, wrong_source=wrong_source):
                self.tool = FakeTool(private_temporary(self))
                self.tool.journal.finish("assignment", {})
                cluster = self.tool.cluster
                cluster.data = pending_item()
                step = "open_browser" if copied else "stop_services"
                with patch.object(self.tool, step, side_effect=KeyboardInterrupt), self.assertRaises(KeyboardInterrupt):
                    self.run_update()
                # An older tool pinned an image with no dispatch support or from a different checkout.
                cluster.session[OLD] = (cluster.session[NEW] if wrong_source
                                        else reader_image(cluster.blobs, OLD, EFFECT_LABEL, None))
                self.tool.journal.finish("images", self.tool.images(OLD))
                path = self.tool.folder / "update-before.json"
                before = json.loads(path.read_bytes())
                for row in before["objects"]:
                    if row["metadata"]["name"] == layout.GAME_SESSION:
                        row["spec"]["template"]["spec"]["containers"][0]["image"] = cluster.session[OLD]
                path.write_text(json.dumps(before))
                self.tool.journal = state.Journal(self.tool.folder)
                self.tool.events.clear()
                self.tool.import_images = Mock()
                code, error = self.run_update(commit=OLD)
                self.assertEqual(code, 30)
                self.assertIn("saved Game Session" if copied else "deployed Game Session", error)
                self.assertIn("ENTITY_DISPATCHED", error)
                self.tool.import_images.assert_not_called()
                self.assertEqual(self.tool.events, ["stop services", "stop data"])
                self.assertFalse(cluster.running)
                self.assertEqual(cluster.copy if copied else cluster.data, pending_item())
                if copied:
                    self.assertEqual((cluster.version, cluster.data), (NEW, "new data"))
                self.assertEqual(self.tool.journal.state("update"), "ATTEMPTED")
                self.assertTrue(path.exists())

    def test_a_substituted_config_cannot_supply_the_logout_label(self):
        cluster = self.tool.cluster
        image = reader_image(cluster.blobs, NEW, LOGOUT_LABEL, None)
        config = json.loads(cluster.blobs[image.split("@")[1]])["config"]["digest"]
        good = json.loads(cluster.blobs[cluster.account[NEW].split("@")[1]])["config"]["digest"]
        cluster.blobs[config] = cluster.blobs[good]
        cluster.account[NEW] = image
        with self.assertRaisesRegex(RuntimeError, "configuration differs from its digest"):
            updates.update(self.tool, release())
        self.assertEqual(self.tool.events, [])

    def test_a_retained_object_that_would_change_is_refused_before_any_change(self):
        """Its rollback would leave the change, or would have to make the volume again."""
        cluster = self.tool.cluster
        cluster.fixed = {"spec": {"persistentVolumeReclaimPolicy": "Delete"}}
        with self.assertRaisesRegex(updates.NeedsNewWorld, "persistentvolume v would change"):
            updates.update(self.tool, release())
        cluster.fixed, find = {}, cluster.find
        cluster.find = lambda kind, name: None if kind == "persistentvolume" else find(kind, name)
        with self.assertRaisesRegex(updates.NeedsNewWorld, "persistentvolume v would change"):
            updates.update(self.tool, release())
        self.assertEqual((self.tool.events, self.tool.journal.state("update")), ([], None))

    def test_live_account_must_be_the_reader_the_journal_names(self):
        self.tool.cluster.account[OLD] = self.tool.cluster.account[NEW]
        with self.assertRaisesRegex(updates.NeedsNewWorld, "browser logout"):
            updates.update(self.tool, release())
        self.assertEqual(self.tool.events, [])

    def test_a_label_from_another_checkout_does_not_qualify_the_new_image(self):
        self.tool.cluster.account[NEW] = self.tool.cluster.account[OLD]
        with self.assertRaisesRegex(updates.NeedsNewWorld, "new Account image"):
            updates.update(self.tool, release())
        self.assertEqual(self.tool.events, [])

    def test_an_unexpected_image_after_apply_rolls_back_without_opening_the_browser(self):
        apply = self.tool.apply_objects

        def different_image(*args, **kwargs):
            apply(*args, **kwargs)
            self.tool.cluster.account[NEW] = self.tool.cluster.account[OLD]

        self.tool.apply_objects = different_image
        self.tool.open_browser = Mock()
        with self.assertRaisesRegex(updates.PutBack, "deployed Account"):
            updates.update(self.tool, release())
        self.assertNotIn("start b on new data", self.tool.events)
        self.tool.open_browser.assert_not_called()
        self.assertEqual((self.tool.cluster.version, self.tool.cluster.running), (OLD, True))

    def test_rollback_rechecks_the_deployed_image_before_starting_the_old_services(self):
        cluster = self.tool.cluster
        apply = cluster.apply
        pin = cluster.account[OLD]

        def different_image(*args, **kwargs):
            apply(*args, **kwargs)
            if kwargs.get("force"):
                cluster.account[OLD] = reader_image(cluster.blobs, OLD, LOGOUT_LABEL, None)

        self.tool.fails = "registration"
        with patch.object(cluster, "apply", different_image), self.assertRaisesRegex(RuntimeError, "deployed Account"):
            updates.update(self.tool, release())
        self.assertNotIn("start a on old data", self.tool.events)
        self.assertFalse(cluster.running)
        self.assertEqual(self.tool.journal.state("update"), "ATTEMPTED")
        cluster.account[OLD] = pin
        with self.assertRaises(updates.PutBack):
            updates.update(self.tool, release())
        self.assertEqual((cluster.version, cluster.running, self.tool.journal.state("update")), (OLD, True, "DONE"))

    def test_interrupted_rollback_keeps_an_old_reader_away_from_logged_out_credentials(self):
        # The stopped copy includes the logout intent in both cases. Old bootstrap checks still
        # accept a pending Redis key, and old LOGIN can exchange a token without that key.
        for credential in ("pending Redis deletion", "unexchanged connect token"):
            with self.subTest(credential=credential):
                self.tool = FakeTool(private_temporary(self))
                cluster = self.tool.cluster
                self.tool.journal.finish("assignment", {})
                self.probe = Mock(side_effect=KeyboardInterrupt)
                with self.assertRaises(KeyboardInterrupt):
                    self.run_update()
                # Resume an update begun by a tool that did not require logout-aware readers.
                path = self.tool.folder / "update-before.json"
                before = json.loads(path.read_bytes())
                cluster.account[OLD] = reader_image(cluster.blobs, OLD, LOGOUT_LABEL, None)
                self.tool.journal.finish("images", self.tool.images(OLD))
                for row in before["objects"]:
                    if row["metadata"]["name"] == layout.ACCOUNT:
                        row["spec"]["template"]["spec"]["containers"][0]["image"] = cluster.account[OLD]
                path.write_text(json.dumps(before))
                cluster.copy = {"logout": "pending", "redis": credential == "pending Redis deletion",
                                "unexchanged": credential == "unexchanged connect token"}
                self.tool.journal = state.Journal(self.tool.folder)
                self.tool.events.clear()
                code, error = self.run_update()
                self.assertEqual(code, 30)
                self.assertIn("browser logout", error)
                self.assertEqual(self.tool.events, ["stop services", "stop data"])
                self.assertFalse(cluster.running)
                self.assertEqual((cluster.version, cluster.data), (NEW, "new data"))
                self.assertIsNotNone(cluster.copy)
                self.assertEqual(self.tool.journal.state("update"), "ATTEMPTED")
                # An operator retrying play must hit the same barrier before browser admission.
                client = installer.FirstWalkInstall(self.tool.folder, SimpleNamespace(service=False), out=self.tool.out)
                client.cluster, client.registration = cluster, self.tool.registration
                client.clean_checkout = lambda: OLD
                client.open_browser = Mock()
                client.start_services = Mock()
                with self.assertRaisesRegex(RuntimeError, "browser logout"):
                    client.play()
                client.start_services.assert_not_called()
                client.open_browser.assert_not_called()

    def test_a_version_that_does_not_work_is_undone_with_its_data(self):
        def moved(*_args, **_kwargs):
            self.tool.cluster.where = {"c1": 2}

        for failing in ("start", "registration", "play", "a move"):
            with self.subTest(failing):
                self.tool = FakeTool(private_temporary(self))
                self.tool.fails = failing
                if failing == "a move":
                    self.probe = moved
                with self.assertRaisesRegex(updates.PutBack, "old version runs again"):
                    updates.update(self.tool, release())
                cluster = self.tool.cluster
                self.assertEqual((self.head(), cluster.version, cluster.data, cluster.copy, cluster.running),
                                 (OLD, OLD, "old data", None, True))
                self.assertEqual(self.tool.events[self.tool.events.index("apply old") - 3:][:3],
                                 ["delete configmap new", "delete secret changed", "delete secret redis-coord-tls"])
                # The old version's own tool registers it again.
                self.assertIsNone(self.tool.journal.registration)
                self.assertEqual(self.tool.journal.state("update"), "DONE")

    def test_a_failed_cleanup_does_not_hide_that_the_old_version_is_back(self):
        self.tool.fails = "play"
        forget = self.tool.cluster.forget_copy

        def full_once():
            self.tool.cluster.forget_copy = Mock(side_effect=RuntimeError("no answer"))
            forget()

        self.tool.cluster.forget_copy = full_once
        with self.assertRaisesRegex(updates.PutBack, "old version runs again"):
            updates.update(self.tool, release())
        self.assertEqual((self.tool.journal.state("update"), self.tool.cluster.data), ("DONE", "old data"))
        self.assertIn("still in the node", self.tool.said[-1])

    def test_a_cut_off_update_is_undone_by_the_next_command(self):
        for cut_off in ("copy_data", "copy_back"):
            with self.subTest(cut_off):
                self.tool = FakeTool(private_temporary(self))
                self.tool.fails = "play" if cut_off == "copy_back" else None
                with (patch.object(self.tool.cluster, cut_off, side_effect=KeyboardInterrupt),
                      self.assertRaises(KeyboardInterrupt)):
                    updates.update(self.tool, release())
                self.assertEqual(self.tool.journal.state("update"), "ATTEMPTED")
                with self.assertRaisesRegex(updates.PutBack, "cut off"):
                    updates.update(self.tool, release())
                self.assertEqual((self.head(), self.tool.cluster.version, self.tool.cluster.data),
                                 (OLD, OLD, "old data"))

    def test_a_cut_off_update_is_undone_without_the_new_versions_file(self):
        for release_option in ([], ["--release", str(self.tool.folder / "gone.json")]):
            with self.subTest(release_option):
                self.tool = FakeTool(private_temporary(self))
                self.tool.journal.finish("assignment", {})
                with (patch.object(self.tool.cluster, "copy_data", side_effect=KeyboardInterrupt),
                      self.assertRaises(KeyboardInterrupt)):
                    updates.update(self.tool, release())
                argv = ["update", "--folder", str(self.tool.folder), *release_option]
                self.tool.options = installer.arguments(argv)
                errors = io.StringIO()
                with patch.object(installer, "FirstWalkInstall", return_value=self.tool), redirect_stderr(errors):
                    self.assertEqual(installer.main(argv), installer.PUT_BACK, errors.getvalue())
                self.assertEqual((self.head(), self.tool.cluster.data), (OLD, "old data"))
                with patch.object(installer, "FirstWalkInstall", return_value=self.tool), redirect_stderr(errors):
                    self.assertEqual(installer.main(argv), 1)  # Nothing to undo: now the file is needed.

    def test_an_interrupted_update_cannot_claim_rollback_without_the_published_copy(self):
        self.tool.journal.finish("assignment", {})
        self.probe = Mock(side_effect=KeyboardInterrupt)
        with self.assertRaises(KeyboardInterrupt):
            self.run_update()
        cluster = self.tool.cluster
        self.assertEqual((cluster.version, cluster.data, cluster.copy), (NEW, "new data", "old data"))
        cluster.copy = None
        self.tool.journal = state.Journal(self.tool.folder)
        self.tool.events.clear()
        code, error = self.run_update()
        self.assertEqual(code, 30)
        self.assertIn("required update copy is missing", error)
        self.assertFalse(cluster.running)
        self.assertFalse(any(event.startswith("start ") for event in self.tool.events))
        self.assertEqual(state.Journal(self.tool.folder).state("update"), "ATTEMPTED")
        self.assertTrue((self.tool.folder / "update-before.json").exists())

    def test_unconfirmed_final_journal_write_never_reports_a_pre_update_failure(self):
        replace, sync = os.replace, os.fsync

        def finishing(path):
            return json.loads(path.read_bytes())["steps"].get("update", {}).get("state") == "DONE"

        def fail_replace(source, target):
            if finishing(source):
                raise OSError("full disk")
            replace(source, target)

        def fail_sync(fd):
            if stat.S_ISDIR(os.fstat(fd).st_mode) and finishing(self.tool.folder / "journal.json"):
                raise OSError("directory sync failed")
            sync(fd)

        for name, failure, visible in (("replace", fail_replace, "ATTEMPTED"), ("fsync", fail_sync, "DONE")):
            with self.subTest(name=name):
                self.tool = FakeTool(private_temporary(self))
                self.tool.journal.finish("assignment", {})
                with patch.object(os, name, failure):
                    code, _ = self.run_update()
                self.assertEqual(code, 30)
                self.assertEqual(self.tool.cluster.version, NEW)
                self.assertEqual(self.tool.cluster.copy, "old data")
                self.assertEqual(self.tool.journal.state("update"), "ATTEMPTED")
                self.assertEqual(self.head(), OLD)
                self.assertEqual(state.Journal(self.tool.folder).state("update"), visible)

    def test_game_session_keeps_old_commands_from_before_it_starts_on_data_put_back(self):
        self.tool.fails = "play"
        begin = self.tool.start_services
        self.tool.start_services = lambda: (self.tool.events.append("start services"), begin())
        with self.assertRaises(updates.PutBack):
            updates.update(self.tool, release())
        self.assertEqual(self.tool.events.count("mark restored"), 1)
        self.assertEqual(self.tool.events[self.tool.events.index("mark restored") + 1], "start services")

    def test_old_commands_are_cleaned_up_again_only_when_nothing_is_open(self):
        for marked, answers, tries, said in (
            ("f", [], 0, []), ("t", ["", "", "settled"], 3, []), ("t", ["", ""], 2, ["still open"]),
        ):
            with self.subTest(answers=answers):
                clear = Mock(side_effect=answers)
                tool = SimpleNamespace(
                    cluster=SimpleNamespace(sql=Mock(return_value=marked), uncovered_sql=clear), out=(lines := []).append)
                with patch.object(clusters.time, "sleep"), patch.object(
                        clusters.time, "monotonic", side_effect=range(10)):
                    updates.settle_restored(tool, seconds=len(answers))
                self.assertEqual(clear.call_count, tries)
                self.assertEqual(len(lines), len(said))
                self.assertTrue(all(part in line for part, line in zip(said, lines, strict=True)))


class CommandTest(unittest.TestCase):
    """The exit codes that an automatic updater acts on."""

    def run_command(self, command, failure=None, *, head=OLD, cut_off=False):
        folder = private_temporary(self)
        journal = state.Journal(folder)
        journal.finish("images", {"head": OLD})
        journal.finish("assignment", {})
        path = folder / "release.json"
        path.write_text(json.dumps(release()), encoding="utf-8")

        def act(tool):
            if cut_off:
                tool.journal.attempt("update")
            if failure:
                raise failure

        errors = io.StringIO()
        with (patch.object(installer.FirstWalkInstall, "clean_checkout", lambda _t: head),
              patch.object(installer.FirstWalkInstall, command, act), redirect_stderr(errors)):
            return installer.main([command, "--folder", str(folder), "--release", str(path)]), errors.getvalue()

    def test_exit_codes(self):
        for failure, cut_off, code in (
            (None, False, 0), (RuntimeError("no Docker"), False, 1), (updates.NeedsNewWorld("x"), False, 10),
            (updates.PutBack("x"), False, 20), (RuntimeError("x"), True, 30),
        ):
            self.assertEqual(self.run_command("update", failure, cut_off=cut_off)[0], code)

    def test_only_the_installed_versions_own_tool_runs_it(self):
        self.assertEqual(self.run_command("play")[0], 0)
        code, said = self.run_command("play", head=NEW)
        self.assertEqual(code, 1)
        self.assertIn(OLD, said)


@unittest.skipIf(os.name == "nt", "POSIX shell")
class CopyTest(unittest.TestCase):
    def test_copy_publication_syncs_the_rename_before_returning(self):
        cluster = object.__new__(clusters.FirstWalkCluster)
        cluster.forget_copy, cluster.change_node = Mock(), Mock()
        cluster.copy_data()
        command = cluster.change_node.call_args.args[-1]
        self.assertTrue(command.endswith(f"mv {clusters._COPY}.pending {clusters._COPY}; sync -f {clusters._COPY}"))

    def test_a_writer_that_outlives_its_command_is_waited_for(self):
        """Killing ``docker exec`` leaves its command running in the node."""
        root = private_temporary(self)
        for name in layout.BACKING:
            (root / "data" / name).mkdir(parents=True)
        cluster = object.__new__(clusters.FirstWalkCluster)
        cluster.dock, cluster._before_change = [], lambda: None
        cluster._run = lambda argv, _body, **_k: subprocess.run(argv, check=True, capture_output=True, text=True).stdout
        with patch.object(layout, "NODE_DATA", str(root / "data")), patch.object(clusters, "_COPY", str(root / "copy")):
            for then in (cluster.copy_data, cluster.copy_back, cluster.has_copy, cluster.forget_copy):
                with self.subTest(then.__name__):
                    left = subprocess.Popen(cluster._only_writer(
                        "sh", "-c", f"echo; sleep 1; touch {root}/ended"), stdout=subprocess.PIPE)
                    left.stdout.readline()
                    try:
                        with self.assertRaisesRegex(RuntimeError, "still writes"):
                            cluster.wait_for_writer(seconds=0)
                        with self.assertRaises(subprocess.CalledProcessError):  # It never queues.
                            subprocess.run(["flock", "--nonblock", f"{root}/copy.lock", "true"], check=True)
                        then()
                        self.assertTrue((root / "ended").exists())
                        (root / "ended").unlink()
                    finally:
                        left.wait()
                        left.stdout.close()

    def test_the_copy_is_complete_and_the_volume_directories_stay(self):
        root = private_temporary(self)
        data = root / "data"
        for name in layout.BACKING:
            (data / name / "deep").mkdir(parents=True)
            (data / name / "deep/.hidden").write_text("old", encoding="ascii")
        cluster = object.__new__(clusters.FirstWalkCluster)
        cluster.dock, cluster._before_change = [], lambda: None
        cluster._run = lambda argv, _body, **_k: subprocess.run(argv, check=True, capture_output=True, text=True).stdout
        with patch.object(layout, "NODE_DATA", str(data)), patch.object(clusters, "_COPY", str(root / "copy")):
            self.assertTrue(cluster.data_can_be_copied())
            self.assertFalse(cluster.has_copy())
            cluster.copy_data()
            before = [(data / name / "deep").stat().st_ino for name in layout.BACKING]
            for name in layout.BACKING:
                (data / name / "deep/.hidden").write_text("new", encoding="ascii")
                (data / name / "extra one/two").mkdir(parents=True)
                (data / name / "extra one/two/file").touch()
            cluster.copy_back()
            self.assertEqual([(data / name / "deep").stat().st_ino for name in layout.BACKING], before)
            for name in layout.BACKING:
                self.assertEqual([path.name for path in (data / name).iterdir()], ["deep"])
                self.assertEqual((data / name / "deep/.hidden").read_text(encoding="ascii"), "old")
            cluster.forget_copy()
            self.assertFalse(cluster.has_copy())


if __name__ == "__main__":
    unittest.main()
