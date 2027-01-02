"""The playtest server's own steps, with a real git history and fake programs, and its public entrance in a real HAProxy."""

import base64
import fcntl
import hashlib
import importlib.util
import json
import os
import re
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.client import HTTPSConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock

SERVER = Path(__file__).resolve().parents[1] / "hosted/playtest/server"
_SPEC = importlib.util.spec_from_file_location("playtest_server", SERVER / "playtest_server.py")
playtest = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(playtest)

DIGEST = "sha256:" + "a" * 64
WEB = f"{playtest.REGISTRY}/firemud-web-client@{DIGEST}"


def needs(*programs):
    """CI installs them, and a missing one fails there instead of skipping the test."""
    return unittest.skipUnless(os.environ.get("CI") or all(map(shutil.which, programs)), f"needs {programs}")


def self_signed(name, certificate, key, days=1, more=""):
    subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
                    "-days", str(days), "-subj", f"/CN={name}", "-addext", f"subjectAltName=DNS:{name}{more}",
                    "-keyout", str(key), "-out", str(certificate)], check=True, capture_output=True)


def release_text(commit, **images):
    names = {name: f"{playtest.REGISTRY}/{name}@{DIGEST}" for name in playtest.IMAGES}
    return json.dumps({"schema": playtest.SCHEMA, "commit": commit, "images": {**names, **images}})


class ReleaseFile(unittest.TestCase):
    def test_refuses_anything_but_exact_images_of_one_commit(self):
        commit = "b" * 40
        self.assertEqual(commit, playtest.read_release(release_text(commit))["commit"])
        name = "account-service"
        for text in (release_text("develop"), release_text(commit, extra="x"),
                     release_text(commit, **{name: f"{playtest.REGISTRY}/{name}:latest"}),
                     release_text(commit, **{name: f"ghcr.io/other/{name}@{DIGEST}"}),
                     release_text(commit, **{name: f"{playtest.REGISTRY}/tcp-proxy-service@{DIGEST}"}), "[]"):
            with self.subTest(text=text[-90:]), self.assertRaises(playtest.Stopped):
                playtest.read_release(text)


class RecordedReleaseState(unittest.TestCase):
    def test_desired_rebuild_preserves_installed_manifest(self):
        commit = "b" * 40
        old = playtest.read_release(release_text(commit))
        old_record = playtest.release_record(old, WEB)
        rebuilt_web = f"{playtest.REGISTRY}/firemud-web-client@sha256:{'b' * 64}"
        rebuilt = playtest.read_release(release_text(
            commit, **{"world-management-service": f"{playtest.REGISTRY}/world-management-service@sha256:{'c' * 64}"}))
        original = {"commit": commit, "installedRelease": old_record, "backup": "fixture"}
        changed = playtest.with_desired_release(original, rebuilt, rebuilt_web)
        retained = json.loads(json.dumps(changed))
        self.assertNotIn("desiredRelease", original)
        self.assertEqual(retained["installedRelease"], old_record)
        self.assertEqual(retained["backup"], "fixture")
        desired = retained["desiredRelease"]
        self.assertNotEqual(desired["serviceRelease"], old_record["serviceRelease"])
        self.assertEqual(desired["manifest"], rebuilt)
        self.assertEqual(desired["webImage"], rebuilt_web)
        expected = "sha256:" + hashlib.sha256(json.dumps(
            rebuilt, sort_keys=True, separators=(",", ":")).encode("utf-8")).hexdigest()
        self.assertEqual(desired["serviceRelease"], expected)
        self.assertEqual(playtest.observed_release_record(retained, expected, rebuilt_web), desired)
        self.assertEqual(playtest.observed_release_record(retained, old_record["serviceRelease"], WEB), old_record)
        self.assertIsNone(playtest.observed_release_record(retained, expected, WEB))

    def test_web_only_rebuild_requires_a_web_observation(self):
        release = playtest.read_release(release_text("b" * 40))
        old_record = playtest.release_record(release, WEB)
        rebuilt_web = f"{playtest.REGISTRY}/firemud-web-client@sha256:{'b' * 64}"
        state = playtest.with_desired_release({"installedRelease": old_record}, release, rebuilt_web)
        desired = state["desiredRelease"]
        service = old_record["serviceRelease"]
        self.assertEqual(service, desired["serviceRelease"])
        self.assertIsNone(playtest.observed_release_record(state, service, None))
        self.assertEqual(playtest.observed_release_record(state, service, WEB), old_record)
        self.assertEqual(playtest.observed_release_record(state, service, rebuilt_web), desired)
        self.assertIsNone(playtest.observed_release_record({"commit": release["commit"]}, service, WEB))


    def test_independent_release_observation_requires_both_reports(self):
        release = playtest.read_release(release_text("b" * 40))
        desired = playtest.release_record(release, WEB)
        state = {"desiredRelease": desired}
        status = (f"images: DONE\nversion: {release['commit']}\n"
                  f"recorded-service-release: {desired['serviceRelease']}\n")
        self.assertIsNone(playtest.match_release_observation(state, status))
        self.assertEqual(playtest.match_release_observation(state, status, WEB), desired)
        for incomplete in (f"version: {release['commit']}\n", status + "update: was cut off; notice\n",
                           status + "restore: incomplete. Notice\n", status + "backup: was cut off; notice\n",
                           status + "recorded-service-release: unavailable\n"):
            self.assertIsNone(playtest.match_release_observation(state, incomplete, WEB))
        self.assertIsNone(playtest.match_release_observation(
            state, status.replace(release["commit"], "a" * 40), WEB))


    def test_retry_requires_recorded_service_receipt_for_existing_release(self):
        release = playtest.read_release(release_text("b" * 40))
        commit = release["commit"]
        record = playtest.release_record(release, WEB)
        server = mock.Mock()
        server.state = {"commit": commit}
        server.current.resolve.return_value = Path("/fixture/releases") / commit
        server.release_at.return_value = record
        server.tool.return_value = subprocess.CompletedProcess(
            [], 0, f"images: DONE\nversion: {commit}\n", "")
        with self.assertRaises(playtest.Stopped):
            playtest.Server.retry(server)
        server.use.assert_not_called()
        server.save.assert_not_called()
        server.start_services.assert_not_called()

    def test_owned_web_image_observation_compares_the_running_container(self):
        identifier = "sha256:" + "b" * 64
        result = subprocess.CompletedProcess([], 0, f"/firemud-playtest-web true {WEB} {identifier}\n", "")
        with (mock.patch.object(playtest, "run", return_value=result) as inspect,
              mock.patch.object(playtest, "image_id", return_value=identifier) as image_id):
            self.assertEqual(playtest.observed_owned_web_image([WEB]), WEB)
            inspect.assert_called_once_with(
                ["docker", "container", "inspect", "--format",
                 "{{.Name}} {{.State.Running}} {{.Config.Image}} {{.Image}}", "firemud-playtest-web"],
                check=False, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            image_id.assert_called_once_with(WEB)
        release = playtest.read_release(release_text("b" * 40))
        desired = playtest.release_record(release, WEB)
        status = (f"images: DONE\nversion: {release['commit']}\n"
                  f"recorded-service-release: {desired['serviceRelease']}\n")
        with (mock.patch.object(playtest, "run", return_value=result),
              mock.patch.object(playtest, "image_id", return_value=identifier)):
            self.assertEqual(playtest.observe_owned_release_record({"desiredRelease": desired}, status),
                             desired)

    def test_owned_web_observation_remains_unknown_without_matching_identity(self):
        identifier = "sha256:" + "b" * 64
        for status in (
                subprocess.CompletedProcess([], 1, "", ""),
                subprocess.CompletedProcess([], 0, f"/firemud-playtest-web false {WEB} {identifier}\n", ""),
                subprocess.CompletedProcess([], 0, f"/different-fixture true {WEB} {identifier}\n", "")):
            with (mock.patch.object(playtest, "run", return_value=status),
                  mock.patch.object(playtest, "image_id") as image_id):
                self.assertIsNone(playtest.observed_owned_web_image([WEB]))
                image_id.assert_not_called()
        status = subprocess.CompletedProcess([], 0, f"/firemud-playtest-web true {WEB} {identifier}\n", "")
        for actual in (None, "sha256:" + "c" * 64):
            with (mock.patch.object(playtest, "run", return_value=status),
                  mock.patch.object(playtest, "image_id", return_value=actual)):
                self.assertIsNone(playtest.observed_owned_web_image([WEB]))
        with mock.patch.object(playtest, "run", side_effect=OSError("unavailable")):
            self.assertIsNone(playtest.observed_owned_web_image([WEB]))
        with mock.patch.object(playtest, "run") as inspect:
            self.assertIsNone(playtest.observed_owned_web_image([]))
            inspect.assert_not_called()


    def test_release_records_are_persisted_before_candidate_metadata_changes(self):
        commit = "b" * 40
        old = playtest.read_release(release_text(commit))
        old_record = playtest.release_record(old, WEB)
        rebuilt_web = f"{playtest.REGISTRY}/firemud-web-client@sha256:{'b' * 64}"
        desired = playtest.release_record(old, rebuilt_web)
        server = playtest.Server.__new__(playtest.Server)
        server.state = {"commit": commit, "backup": "fixture"}
        server.state_file, server.releases = Path("state-fixture"), Path("release-fixture")
        server.current = server.releases / commit
        original = dict(server.state)
        with (mock.patch.object(server, "release_at", return_value=old_record),
              mock.patch.object(server, "_release_observation", return_value=old_record),
              mock.patch.object(playtest, "write_atomic") as persist):
            server.retain_desired_release(old, rebuilt_web)
            persist.assert_called_once()
            path, text, mode = persist.call_args.args
            self.assertEqual((path, mode), (server.state_file, 0o644))
            self.assertEqual(json.loads(text), server.state)
        self.assertEqual(server.state["installedRelease"], old_record)
        self.assertEqual(server.state["previousReleaseMetadata"], old_record)
        self.assertEqual(server.state["desiredRelease"], desired)
        self.assertEqual(server.state["backup"], original["backup"])

        with (mock.patch.object(server, "_release_observation", return_value=None),
              mock.patch.object(playtest, "write_atomic") as persist):
            server.refresh_recorded_release()
            persist.assert_not_called()
        self.assertEqual(server.state["installedRelease"], old_record)
        self.assertEqual(server.state["desiredRelease"], desired)
        server.state["desiredDirectory"] = server.current.name
        with (mock.patch.object(server, "_release_observation", return_value=desired),
              mock.patch.object(server, "release_at", return_value=desired),
              mock.patch.object(server, "publish_status"),
              mock.patch.object(playtest, "write_atomic") as persist):
            server.refresh_recorded_release()
            persist.assert_called_once()
            self.assertEqual(json.loads(persist.call_args.args[1]), server.state)
        self.assertEqual(server.state["installedRelease"], desired)
        self.assertEqual(server.state["previousReleaseMetadata"], old_record)
        self.assertNotIn("desiredRelease", server.state)

    def test_legacy_metadata_is_retained_without_claiming_installation(self):
        commit = "b" * 40
        old = playtest.read_release(release_text(commit))
        previous = playtest.release_record(old, WEB)
        server = playtest.Server.__new__(playtest.Server)
        server.state = {"commit": commit}
        server.state_file, server.releases = Path("state-fixture"), Path("release-fixture")
        server.current = server.releases / commit
        with (mock.patch.object(server, "release_at", return_value=previous),
              mock.patch.object(server, "_release_observation", return_value=None),
              mock.patch.object(playtest, "write_atomic") as persist):
            server.retain_desired_release(old, WEB)
            persist.assert_called_once()
        self.assertEqual(server.state["previousReleaseMetadata"], previous)
        self.assertNotIn("installedRelease", server.state)


    def test_distinct_release_directory_identity_keeps_same_commit_records_separate(self):
        commit = "b" * 40
        old = playtest.read_release(release_text(commit))
        prior = playtest.release_record(old, WEB)
        rebuilt_web = f"{playtest.REGISTRY}/firemud-web-client@sha256:{'b' * 64}"
        web_only = playtest.release_record(old, rebuilt_web)
        rebuilt = playtest.read_release(release_text(
            commit, **{"world-management-service": f"{playtest.REGISTRY}/world-management-service@sha256:{'c' * 64}"}))
        service_only = playtest.release_record(rebuilt, WEB)
        keys = [playtest.release_directory_name(record) for record in (prior, web_only, service_only)]
        self.assertEqual(len(set(keys)), 3)
        self.assertTrue(all(re.fullmatch(commit + r"-[0-9a-f]{64}", key) for key in keys))
        self.assertEqual(playtest.release_directory_name(json.loads(json.dumps(prior))), keys[0])

        status = (f"images: DONE\nversion: {commit}\n"
                  f"recorded-service-release: {prior['serviceRelease']}\n")
        both = {"installedRelease": prior, "desiredRelease": web_only}
        self.assertEqual(playtest.recorded_service_match(both, status),
                         ("installedRelease", "desiredRelease"))
        separate = {"installedRelease": prior, "desiredRelease": service_only}
        self.assertEqual(playtest.recorded_service_match(separate, status), ("installedRelease",))
        self.assertEqual(playtest.recorded_service_match(separate,
                         status.replace(prior["serviceRelease"], service_only["serviceRelease"])),
                         ("desiredRelease",))
        self.assertEqual(playtest.recorded_service_match(separate, f"version: {commit}\n"), ())


    def test_distinct_existing_commit_directory_is_not_reused_for_rebuilt_web(self):
        commit = "b" * 40
        prior = playtest.release_record(playtest.read_release(release_text(commit)), WEB)
        rebuilt_web = f"{playtest.REGISTRY}/firemud-web-client@sha256:{'b' * 64}"
        desired = playtest.release_record(prior["manifest"], rebuilt_web)
        server = playtest.Server.__new__(playtest.Server)
        server.releases = Path("/fixture/releases")
        legacy = server.releases / commit
        expected = server.releases / playtest.release_directory_name(desired)
        with (mock.patch.object(Path, "exists", lambda path: path in (legacy, legacy / "release.json")),
              mock.patch.object(Path, "is_symlink", return_value=False),
              mock.patch.object(server, "release_at", return_value=prior)):
            self.assertEqual(server.target_for_release(prior), legacy)
            self.assertEqual(server.target_for_release(desired), expected)

    def test_same_commit_selection_keeps_prior_observation_until_new_readiness(self):
        commit = "b" * 40
        previous = playtest.release_record(playtest.read_release(release_text(commit)), WEB)
        candidate = playtest.release_record(playtest.read_release(release_text(
            commit, **{"world-management-service": f"{playtest.REGISTRY}/world-management-service@sha256:{'c' * 64}"})), WEB)
        server = playtest.Server.__new__(playtest.Server)
        server.releases = Path("/fixture/releases")
        server.current = server.releases / commit
        target = server.releases / playtest.release_directory_name(candidate)
        server.state = {"commit": commit, "installedRelease": previous,
                        "installedDirectory": commit, "selectedDirectory": commit}

        def save(**changes):
            server.state.update(changes)
            server.state = {name: value for name, value in server.state.items() if value is not None}

        def prepare(*args):
            save(desiredRelease=candidate, desiredDirectory=target.name)
            return target

        def report(record):
            return subprocess.CompletedProcess([], 0,
                f"images: DONE\nversion: {commit}\nrecorded-service-release: {record['serviceRelease']}\n", "")

        responses = [report(previous), subprocess.CompletedProcess([], playtest.UPDATED), report(candidate)]
        with (mock.patch.object(server, "release_at", return_value=previous),
              mock.patch.object(server, "fetch_release", return_value=(
                  candidate["manifest"], json.dumps(candidate["manifest"]), WEB)),
              mock.patch.object(server, "prepare", side_effect=prepare),
              mock.patch.object(server, "tool", side_effect=responses),
              mock.patch.object(server, "save", side_effect=save),
              mock.patch.object(server, "discard_old_releases"),
              mock.patch.object(server, "playing", return_value=False),
              mock.patch.object(server, "stop_game"),
              mock.patch.object(server, "use") as use,
              mock.patch.object(server, "stamp", return_value="fixture"),
              mock.patch.object(server, "start_services"),
              mock.patch.object(server, "remember_backing")):
            server.update()
            use.assert_called_once_with(target)
        self.assertEqual(server.state["installedRelease"], previous)
        self.assertEqual(server.state["previousReleaseMetadata"], previous)
        self.assertEqual(server.state["selectedDirectory"], target.name)
        self.assertEqual(server.state["desiredRelease"], candidate)


    def test_manual_preparation_preserves_unobserved_selection_metadata(self):
        old, selected, newer = "a" * 40, "b" * 40, "c" * 40
        prior = playtest.release_record(playtest.read_release(release_text(old)), WEB)
        desired = playtest.release_record(playtest.read_release(release_text(selected)), WEB)
        newer_release = playtest.read_release(release_text(newer))
        prepared = playtest.release_record(newer_release, WEB)
        server = playtest.Server.__new__(playtest.Server)
        server.root = Path("/fixture")
        server.source = server.root / "source.git"
        server.releases = server.root / "releases"
        server.current = server.releases / selected
        server.state_file = server.root / "state.json"
        target = server.releases / newer
        original = {"commit": selected, "installedRelease": prior, "installedDirectory": old,
                    "desiredRelease": desired, "desiredDirectory": selected,
                    "selectedDirectory": selected, "previousReleaseMetadata": prior,
                    "starting": "game-and-page", "newWorld": True}
        server.state = dict(original)
        with (mock.patch.object(playtest.shutil, "disk_usage", return_value=mock.Mock(free=playtest._FREE_BYTES + 1)),
              mock.patch.object(playtest, "run", return_value=subprocess.CompletedProcess([], 0)),
              mock.patch.object(playtest, "output", return_value=newer),
              mock.patch.object(server, "target_for_release", return_value=target),
              mock.patch.object(Path, "exists", return_value=True),
              mock.patch.object(server, "release_at", return_value=prepared),
              mock.patch.object(playtest, "write_atomic") as persist):
            self.assertEqual(server.prepare(newer_release, release_text(newer), WEB), target)
            persist.assert_called_once()
            self.assertEqual(json.loads(persist.call_args.args[1]), server.state)
        self.assertEqual(server.state, {**original, "preparedRelease": prepared, "preparedDirectory": newer})
        selected_report = (f"images: DONE\nversion: {selected}\n"
                           f"recorded-service-release: {desired['serviceRelease']}\n")
        prepared_report = (f"images: DONE\nversion: {newer}\n"
                           f"recorded-service-release: {prepared['serviceRelease']}\n")
        self.assertEqual(playtest.recorded_service_match(server.state, selected_report), ("desiredRelease",))
        self.assertEqual(playtest.recorded_service_match(server.state, prepared_report), ())

    def test_public_status_does_not_claim_unobserved_selected_release(self):
        old, new = "a" * 40, "b" * 40
        prior = playtest.release_record(playtest.read_release(release_text(old)), WEB)
        desired = playtest.release_record(playtest.read_release(release_text(new)), WEB)
        server = playtest.Server.__new__(playtest.Server)
        server.public = Path("/fixture/public")
        server.state = {"commit": new, "installedRelease": prior, "desiredRelease": desired,
                        "selectedDirectory": new, "desiredDirectory": new}
        with mock.patch.object(playtest, "write_atomic") as persist:
            server.publish_status()
            public = json.loads(persist.call_args.args[1])
        self.assertEqual((public["commit"], public["state"]), (old, "starting"))
        server.state = {"commit": new, "installedRelease": desired, "selectedDirectory": new}
        with mock.patch.object(playtest, "write_atomic") as persist:
            server.publish_status()
            public = json.loads(persist.call_args.args[1])
        self.assertEqual((public["commit"], public["state"]), (new, "ok"))


class Tick(unittest.TestCase):
    def setUp(self):
        # The setup guide clones with this one, whatever this test was started with.
        self.addCleanup(os.umask, os.umask(0o022))
        self.root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root)
        origin = self.root / "origin"
        self.git("init", "--quiet", "--initial-branch", "develop", origin)
        self.commits = []
        for number in range(3):
            self.git("-C", origin, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "--quiet",
                     "--allow-empty", "--message", str(number))
            self.commits.append(self.git("-C", origin, "rev-parse", "HEAD"))
        for name in ("releases", "backups", "public", "world", "home"):
            (self.root / name).mkdir()
        self.git("clone", "--quiet", "--bare", origin, self.root / "source.git")
        self.clock = 1_800_000_000
        self.players, self.codes, self.calls = 0, {}, []
        self.remote, self.upload_works, self.broken = {}, True, None
        self.game = "ActiveState=active\nExecMainStatus=0"
        self.secret, self.edge = self.make_certificate(), "".join(self.make_certificate(days=90))
        self.signed, self.built_from = True, None
        self.tags = {}
        self.in_the_journal, self.goes_in = self.commits[0], None
        self.journal_record, self.running_web = None, WEB
        os.umask(0o077)  # As in firemud-playtest-tick.service.
        real = playtest.run
        patches = (mock.patch.object(playtest, "run", lambda command, **options: self.program(real, command, options)),
                   mock.patch.object(playtest.os, "chown"),
                   mock.patch.object(playtest.Server, "tool", lambda _, checkout, *arguments, **options: self.tool(checkout, arguments)))
        for patch in patches:
            patch.start()
            self.addCleanup(patch.stop)
        self.server = self.new_server()
        self.publish(self.commits[0])
        prepared = self.server.prepare(*self.server.fetch_release())
        self.journal_record = self.server.release_at(prepared)
        self.tag_images(self.commits[0])
        self.server.adopt(self.commits[0])
        (self.root / "entrance.pem").write_text("".join(self.secret), encoding="ascii")
        (self.root / "world/telnet-edge").mkdir()
        for name in ("client.pem", "ca.crt"):
            (self.root / "world/telnet-edge" / name).write_text(self.edge, encoding="ascii")
        self.server.save(certificate=self.certificate_digest(), backup="20250101T000000Z", takenTime=self.clock)
        self.calls.clear()

    @staticmethod
    def git(*arguments):
        return subprocess.run(["git", *map(str, arguments)], check=True, text=True, capture_output=True).stdout.strip()

    def new_server(self):
        return playtest.Server({
            "root": self.root, "uid": 1000, "gid": 1000, "dockerGid": 999, "python": "python3",
            "certificateSecret": "space/name", "backupRecipient": "age1x", "backupSigningKey": self.root / "signing-key",
            "backupRemote": "one:folder"}, now=lambda: self.clock)

    def publish(self, commit):
        self.published = {"release.json": release_text(commit), "web-client": WEB + "\n"}

    def tag_images(self, commit):
        for name in playtest.IMAGES | {"postgres", "redis", "redis-cache"}:
            identifier = "sha256:" + hashlib.sha256(name.encode()).hexdigest()
            self.tags[f"firemud-playable-dev-{name}:{commit}"] = identifier
            if name in playtest.IMAGES:
                self.tags[f"{playtest.REGISTRY}/{name}@{DIGEST}"] = identifier

    def certificate_digest(self):
        return hashlib.sha256(("".join(self.secret) + self.edge * 2).encode()).hexdigest()

    @staticmethod
    def make_certificate(name=playtest.HOST, days=30):
        """The certificate and its key."""
        with tempfile.TemporaryDirectory() as folder:
            files = Path(folder) / "crt", Path(folder) / "key"
            self_signed(name, *files, days=days)
            return tuple(file.read_text(encoding="ascii") for file in files)

    def program(self, real, command, options):
        name, text = str(command[0]), ""
        if name == "git":
            return real(command, **options)
        if name == "ss":
            text = "connection\n" * self.players
        elif name == "docker":
            if command[1] == "cp":
                Path(command[-1]).write_text(self.published[command[-2].rsplit("/", 1)[1]], encoding="utf-8")
            if command[1:3] == ["image", "rm"]:
                self.tags.pop(command[-1], None)
            elif command[1:3] == ["container", "inspect"]:
                identifier = "sha256:" + hashlib.sha256(self.running_web.encode()).hexdigest()
                text = f"/firemud-playtest-web true {self.running_web} {identifier}"
            elif command[1:3] == ["image", "inspect"] and "{{.Id}}" in command:
                if "/firemud-web-client@sha256:" in command[-1]:
                    text = "sha256:" + hashlib.sha256(command[-1].encode()).hexdigest()
                else:
                    text = self.tags.get(command[-1], "")
                return subprocess.CompletedProcess(command, int(not text), text, "")
            elif command[1:3] == ["image", "inspect"]:
                text = (f"{playtest.REGISTRY}/firemud-playable-release@{DIGEST}" if command[-1] == playtest.POINTER
                        else self.built_from or json.loads(self.published["release.json"])["commit"])
            else:
                text = "container"
        elif name == "gh":
            self.assertEqual(command, ["gh", "attestation", "verify",
                                      f"oci://{playtest.REGISTRY}/firemud-playable-release@{DIGEST}",
                                      "--repo", "benhook1013/FireMUD", "--bundle-from-oci",
                                      "--signer-workflow", playtest.PUBLISHER, "--source-ref", "refs/heads/develop",
                                      "--predicate-type", "https://slsa.dev/provenance/v1", "--deny-self-hosted-runners"])
            playtest.require(self.signed, "gh failed (1)")
        elif name == "k3s":
            crt, key = (base64.b64encode(part.encode()).decode() for part in self.secret)
            text = json.dumps({"data": {"tls.crt": crt, "tls.key": key}})
        elif name in ("openssl", "ssh-keygen"):
            return real(command, **options)
        elif name == "rclone":
            if command[1] == "copyto":
                playtest.require(self.upload_works, "rclone failed (1)")
                self.remote[str(command[3]).rsplit("/", 1)[1]] = Path(command[2]).stat().st_size
            elif command[1] == "deletefile":
                del self.remote[str(command[2]).rsplit("/", 1)[1]]
            else:
                text = json.dumps([{"Name": key, "Size": size} for key, size in self.remote.items()])
        elif command[1] == "show":
            text = self.game
        else:
            self.calls.append(" ".join(map(str, command[:3])))
            failed = self.calls[-1] == self.broken
            playtest.require(not failed or options.get("check") is False, "systemctl failed (1)")
            if not failed and command[:3] == ["systemctl", "restart", playtest.WEB_UNIT]:
                self.running_web = (self.root / "web.env").read_text().strip().removeprefix("WEB_IMAGE=")
            return subprocess.CompletedProcess(command, int(failed), text, "")
        return subprocess.CompletedProcess(command, 0, text, "")

    def tool(self, checkout, arguments):
        """`goes_in` says whether an update leaves the new version installed, which its exit code alone doesn't tell."""
        if arguments[0] == "status":
            record = self.journal_record
            if not record or record["manifest"]["commit"] != self.in_the_journal:
                matching = self.server.records_for_commit(self.in_the_journal) if re.fullmatch(r"[0-9a-f]{40}", self.in_the_journal) else []
                record = matching[0][1] if len(matching) == 1 else None
            identity = record["serviceRelease"] if record else "unavailable"
            return subprocess.CompletedProcess(arguments, 0, f"images: DONE\nversion: {self.in_the_journal}\nrecorded-service-release: {identity}\n")
        record = self.server.release_at(Path(checkout).parent.resolve())
        commit = record["manifest"]["commit"]
        self.calls.append(f"tool {arguments[0]} {commit[:7]}")
        if arguments[0] == "backup":
            (Path(arguments[2]) / "world.sql").write_text("world", encoding="utf-8")
        code = self.codes.get(arguments[0], 0)
        if arguments[0] == "update":
            self.tag_images(commit)
        if arguments[0] == "update" and (code == 0 if self.goes_in is None else self.goes_in):
            self.in_the_journal = commit
            self.journal_record = record
        return subprocess.CompletedProcess(arguments, code)

    def leave_sealed(self, *stamps):
        for stamp in stamps:
            for end in ("", ".sig"):
                (self.server.backups / f"firemud-playtest-{stamp}.tar.age{end}").write_text("sealed", encoding="utf-8")

    def installed(self):
        return self.server.state["commit"], self.server.release_at(self.server.current.resolve())["manifest"]["commit"]

    def status(self):
        return json.loads((self.root / "public/status.json").read_text(encoding="utf-8"))

    stop, start = f"systemctl stop {playtest.GAME_UNIT}", f"systemctl start {playtest.GAME_UNIT}"

    def test_installs_a_newer_release_once_nobody_plays(self):
        old, new = self.commits[0], self.commits[2]
        self.publish(new)
        self.players = 1
        self.server.tick()
        self.assertEqual((old, old), self.installed())
        self.assertNotIn(self.stop, self.calls)
        self.assertEqual(new, self.status()["waitingCommit"])

        self.players = 0
        self.calls.clear()
        self.server.tick()
        self.assertEqual((new, new), self.installed())
        self.assertEqual([self.stop, f"tool update {new[:7]}", self.start, f"systemctl restart {playtest.WEB_UNIT}"], self.calls)
        self.assertEqual(new, self.git("-C", self.server.current / "checkout", "rev-parse", "HEAD"))
        self.assertFalse((self.server.releases / old).exists())
        self.assertEqual({"commit": new, "waitingCommit": None, "state": "ok"},
                         {key: self.status()[key] for key in ("commit", "waitingCommit", "state")})
        self.calls.clear()
        self.server.tick()
        self.assertEqual([], self.calls)

    def test_a_service_that_did_not_start_is_started_again(self):
        page = f"systemctl restart {playtest.WEB_UNIT}"
        for commit, broken in zip(self.commits[1:], (self.start, page)):
            with self.subTest(broken=broken):
                self.publish(commit)
                self.broken = broken
                for _ in range(2):
                    with self.assertRaisesRegex(playtest.Stopped, "systemctl failed"):
                        self.server.tick()
                    self.assertEqual("starting", self.status()["state"])
                    self.server = self.new_server()
                self.broken = None
                self.calls.clear()
                self.server.tick()
                self.assertEqual([self.start, page], self.calls)
                self.assertEqual((commit,) * 2, self.installed())
                self.assertEqual("ok", self.status()["state"])

        self.clock += 25 * 3600
        self.broken = self.start
        stamp = self.server.stamp()
        with mock.patch.object(self.server, "seal", side_effect=self.leave_sealed) as seal:
            with self.assertRaisesRegex(playtest.Stopped, "systemctl failed"):
                self.server.tick()
            seal.assert_called_once_with(stamp)
        self.assertEqual({f"firemud-playtest-{stamp}.tar.age", f"firemud-playtest-{stamp}.tar.age.sig"},
                         {path.name for path in self.server.backups.iterdir()})
        self.assertEqual(self.clock, self.server.state["takenTime"])
        self.broken = None
        self.calls.clear()
        self.server.tick()
        self.assertEqual([self.start], self.calls)

    def test_a_mark_is_on_the_disk_before_the_change_it_warns_of(self):
        steps, real_sync, real_replace = [], playtest.sync, os.replace

        def sync(path):
            steps.append("folder" if Path(path).is_dir() else "file")
            real_sync(path)

        def rename(*paths):
            steps.append("rename")
            real_replace(*paths)

        with mock.patch.object(playtest, "sync", sync), mock.patch.object(playtest.os, "replace", rename):
            playtest.write_atomic(self.server.state_file, "{}\n")
        self.assertEqual(["file", "rename", "folder"], steps)

    def test_reads_its_state_only_once_no_other_run_can_change_it(self):
        config = self.root / "config.json"
        config.write_text(json.dumps({"root": str(self.root)}), encoding="utf-8")
        with mock.patch.object(playtest, "CONFIG", config), mock.patch.object(playtest, "Server") as server, \
                open(self.root / "lock", "w", encoding="utf-8") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertEqual(1, playtest.main(["retry"]))
            server.assert_not_called()
            fcntl.flock(lock, fcntl.LOCK_UN)
            self.assertEqual(0, playtest.main(["retry"]))
            server.return_value.retry.assert_called_once()

    def test_a_stranger_who_stays_connected_cannot_hold_up_updates_for_ever(self):
        self.publish(self.commits[1])
        self.players = 1
        for _ in range(2):
            self.server.tick()
            self.clock += 12 * 3600
            self.server = self.new_server()
        self.assertNotIn(self.stop, self.calls)
        self.server.save(takenTime=self.clock)
        with mock.patch.object(playtest.Server, "seal"):
            self.server.tick()
        self.assertEqual((self.commits[1],) * 2, self.installed())
        self.calls.clear()
        self.publish(self.commits[2])
        self.server = self.new_server()
        self.server.tick()
        self.assertEqual(self.calls, [])
        self.assertEqual(self.server.state["busySince"], self.clock)

    def test_a_daily_backup_does_not_restart_a_waiting_updates_deadline(self):
        self.publish(self.commits[1])
        self.players = 1
        self.server.save(takenTime=self.clock)
        self.server.tick()
        self.assertEqual(self.commits[1], self.server.state["waiting"])
        self.clock += 25 * 3600
        self.server = self.new_server()
        with mock.patch.object(playtest.Server, "seal"):
            self.server.tick()
        self.assertEqual((self.commits[1],) * 2, self.installed())
        self.assertIn(f"tool backup {self.commits[0][:7]}", self.calls)
        self.assertIn(f"tool update {self.commits[1][:7]}", self.calls)

    def test_waiting_releases_reclaim_only_superseded_candidates(self):
        old, middle, new = self.commits
        self.players = 1
        self.publish(middle)
        self.server.tick()
        self.assertTrue((self.server.releases / old).exists())
        self.assertTrue((self.server.releases / middle).exists())
        self.publish(new)
        self.server.tick()
        self.assertEqual(new, self.server.state["waiting"])
        self.assertTrue((self.server.releases / old).exists())
        self.assertTrue((self.server.releases / new).exists())
        self.assertFalse((self.server.releases / middle).exists())

    def test_a_backup_ends_the_wait_for_the_old_connections(self):
        self.players = 1
        self.server.save(busySince=self.clock)
        self.clock += 25 * 3600
        with mock.patch.object(playtest.Server, "seal"):
            self.server.tick()
        self.assertIn(self.stop, self.calls)
        self.calls.clear()
        self.publish(self.commits[1])
        self.server = self.new_server()
        self.server.tick()
        self.assertEqual(self.calls, [])
        self.assertEqual(self.server.state["busySince"], self.clock)

    def test_a_version_that_needs_a_new_world_leaves_the_old_one_open_and_backed_up(self):
        self.publish(self.commits[1])
        self.codes["update"] = 10
        self.server.tick()
        self.assertEqual((self.commits[0],) * 2, self.installed())
        self.assertEqual(self.start, self.calls[-1])
        self.assertEqual("needs-new-world", self.status()["state"])
        self.publish(self.commits[2])
        self.clock += 25 * 3600
        self.calls.clear()
        with mock.patch.object(playtest.Server, "seal"):
            self.server.tick()
        self.assertEqual([self.stop, f"tool backup {self.commits[0][:7]}", self.start], self.calls)

        # A person has installed a newer version with a new world.
        self.server.prepare(*self.server.fetch_release())
        self.in_the_journal = self.commits[2]
        self.server.adopt(self.commits[2])
        self.calls.clear()
        self.server = self.new_server()
        self.server.retry()
        self.assertEqual(self.calls, [self.start, f"systemctl restart {playtest.WEB_UNIT}"])
        self.codes["update"] = 0
        self.server.tick()
        self.assertEqual((self.commits[2],) * 2, self.installed())
        self.assertEqual("ok", self.status()["state"])

    def test_only_the_retired_releases_own_tags_are_removed(self):
        old, middle, new = self.commits
        moved = {f"firemud-playable-dev-{name}:{old}" for name in ("redis", "account-service", "unrelated")}
        for tag in moved:
            self.tags[tag] = "sha256:" + "f" * 64
        for commit in (middle, new):
            self.publish(commit)
            self.server.tick()
            self.assertEqual({tag for tag in self.tags if tag.startswith("firemud-playable-dev-") and not tag.endswith(commit)},
                             moved)
            self.assertEqual(sum(tag.endswith(commit) for tag in self.tags), len(playtest.IMAGES) + 3)

    def test_unreadable_retired_release_is_kept_without_blocking_other_retirement(self):
        old, middle, new = self.commits
        self.publish(middle)
        self.players = 1
        self.server.tick()
        self.server.save(waiting=None)
        self.publish(new)
        self.server.prepare(*self.server.fetch_release())
        retired = self.server.releases / middle
        valid = self.server.releases / new
        self.tag_images(middle)
        before = set(self.tags)
        (retired / "release.json").write_text('{"schema": "obsolete"}')
        with mock.patch.object(playtest.sys, "stderr") as warning:
            self.server.discard_old_releases()
        self.assertIn(middle, str(warning.write.call_args_list))
        self.assertTrue(retired.is_dir())
        self.assertTrue(valid.exists())  # The exact explicitly prepared desired release remains retained.
        self.assertTrue({tag for tag in before if tag.endswith((old, middle))} <= set(self.tags))
        (retired / "release.json").write_text("{")
        with mock.patch.object(playtest.sys, "stderr") as warning:
            self.server.discard_old_releases()
        self.assertIn(middle, str(warning.write.call_args_list))
        self.assertTrue(retired.is_dir())

    def test_unreadable_installed_release_still_stops_retirement(self):
        current = self.server.releases / self.commits[0]
        (current / "release.json").write_text("{")
        before = set(self.tags)
        with self.assertRaises(ValueError):
            self.server.discard_old_releases()
        self.assertEqual(before, set(self.tags))
        self.assertTrue(current.is_dir())

    def test_a_rollback_keeps_the_running_tags_and_never_removes_waiting_tags(self):
        old, middle, _ = self.commits
        self.publish(middle)
        self.players = 1
        self.server.tick()
        self.tag_images(middle)
        before = set(self.tags)
        self.server.discard_old_releases()
        self.assertEqual(before, set(self.tags))
        self.players = 0
        self.codes["update"] = 20
        self.server.tick()
        self.assertEqual(self.installed(), (old, old))
        self.assertEqual(set(self.tags), {tag for tag in before if not tag.endswith(middle)})

    def test_skips_a_version_that_failed_but_tries_the_next(self):
        self.publish(self.commits[1])
        self.codes["update"] = 20
        self.server.tick()
        self.assertEqual("update-failed", self.status()["state"])
        self.calls.clear()
        self.server.tick()
        self.assertEqual([], self.calls)
        self.publish(self.commits[2])
        self.codes["update"] = 0
        self.server.tick()
        self.assertEqual((self.commits[2],) * 2, self.installed())
        self.assertEqual("ok", self.status()["state"])

    def test_waits_an_hour_after_a_fixable_stop(self):
        self.publish(self.commits[1])
        self.codes["update"] = 1
        self.server.tick()
        self.calls.clear()
        self.server.tick()
        self.assertEqual([], self.calls)
        self.clock += 3601
        self.server.tick()
        self.assertIn(f"tool update {self.commits[1][:7]}", self.calls)

    def test_the_install_tools_own_record_decides_which_version_opens(self):
        self.publish(self.commits[1])
        self.codes["update"], self.goes_in = 1, True
        self.server.tick()
        self.assertEqual((self.commits[1],) * 2, self.installed())
        self.assertIn(self.start, self.calls)

        self.publish(self.commits[2])
        for code, goes_in in ((0, False), (20, True), (10, True)):
            with self.subTest(code=code):
                self.codes["update"], self.goes_in, self.in_the_journal = code, goes_in, self.commits[1]
                if code == 0:
                    self.in_the_journal = "unknown"
                self.calls.clear()
                with self.assertRaises(playtest.Stopped):
                    self.server.tick()
                self.assertNotIn(self.start, self.calls)
                self.assertEqual("needs-a-person", self.status()["state"])
                self.server.save(blocked=None, changing=None)

    def test_retry_follows_an_update_that_was_cut_off_after_it_went_in(self):
        # Confirm the fixture's initial selected release before preparing an update.
        self.server.refresh_recorded_release()
        self.assertEqual(self.server.state["installedRelease"], self.journal_record)
        self.publish(self.commits[1])
        self.server.prepare(*self.server.fetch_release())
        self.server.save(changing="update", blocked="needs-a-person")
        self.in_the_journal = self.commits[2]
        with self.assertRaises(playtest.Stopped):
            self.server.retry()
        self.assertEqual("needs-a-person", self.status()["state"])
        self.in_the_journal = self.commits[1]
        self.server.retry()
        self.assertEqual((self.commits[1],) * 2, self.installed())
        self.assertEqual([self.start, f"systemctl restart {playtest.WEB_UNIT}"], self.calls)
        self.server.tick()
        self.assertEqual("ok", self.status()["state"])

    def test_an_unknown_end_or_a_cut_off_change_keeps_the_game_closed_for_a_person(self):
        self.publish(self.commits[1])
        self.codes["update"] = 30
        with self.assertRaises(playtest.Stopped):
            self.server.tick()
        self.assertNotIn(self.start, self.calls)
        self.server.retry()
        self.assertEqual(self.start, self.calls[-1])
        self.assertEqual("ok", self.status()["state"])
        self.server.save(changing="update")
        self.server = self.new_server()
        self.calls.clear()
        with self.assertRaises(playtest.Stopped):
            self.server.tick()
        self.assertEqual([], self.calls)
        self.assertEqual("needs-a-person", self.status()["state"])

    def test_lost_data_keeps_the_game_closed_and_every_backup_until_a_restore(self):
        stamps = [f"202701{day:02}T000000Z" for day in range(1, 10)]
        self.leave_sealed(*stamps)
        self.server.save(backup=stamps[-1])
        self.clock += 25 * 3600
        lost = "ActiveState=failed\nExecMainStatus=40"

        def from_update():
            self.server.save(takenTime=self.clock)
            self.publish(self.commits[1])
            self.codes["update"] = 40

        def from_backup():
            self.codes["backup"] = 40

        def from_the_running_game():
            self.game = lost

        def from_the_next_start():
            self.server.save(starting="game", takenTime=self.clock)
            self.broken = self.start
            self.game = lost

        for cause in (from_the_running_game, from_backup, from_the_next_start, from_update):
            with self.subTest(cause=cause.__name__):
                self.calls.clear()
                cause()
                for _ in range(2):  # The next run changes nothing either.
                    with self.assertRaisesRegex(playtest.Stopped, "restore"):
                        self.server.tick()
                    self.assertEqual("needs-restore", self.status()["state"])
                self.assertEqual(int(cause is from_the_next_start), self.calls.count(self.start))
                self.assertEqual(stamps, [name[17:33] for name in self.server.sealed()])
                self.codes.clear()
                self.broken = None
                self.server = self.new_server()
                self.server.retry()  # systemd still shows the old end here.
                self.game = "ActiveState=active\nExecMainStatus=0"
                self.assertEqual("ok", self.status()["state"])
                self.server.save(takenTime=0)

    def test_uploads_continue_but_every_remote_pair_stays_until_healthy(self):
        self.remote = {f"firemud-playtest-202601{day:02}T000000Z.tar.age{end}": 1
                       for day in range(1, 15) for end in ("", ".sig")}
        self.game = "ActiveState=failed\nExecMainStatus=40"
        for day in (15, 16):
            self.leave_sealed(f"202601{day}T000000Z")
            with self.assertRaisesRegex(playtest.Stopped, "restore"):
                self.new_server().tick()
            self.assertEqual(len(self.remote), 2 * day)
        self.game = "ActiveState=active\nExecMainStatus=0"
        self.new_server().retry()
        self.game = "ActiveState=inactive\nExecMainStatus=0"
        self.new_server().tick()
        self.assertEqual(len(self.remote), 32)
        self.game = "ActiveState=active\nExecMainStatus=0"
        unsigned = "firemud-playtest-20260117T000000Z.tar.age"
        self.remote[unsigned] = 1
        self.new_server().tick()
        self.assertEqual(len(self.remote), 2 * playtest._KEEP_REMOTE + 1)
        self.assertIn(unsigned, self.remote)
        self.assertIn("firemud-playtest-20260116T000000Z.tar.age.sig", self.remote)

    def test_the_service_and_the_server_agree_on_the_exit_code_for_lost_data(self):
        unit = (SERVER / "firemud-playtest.service").read_text(encoding="utf-8")
        self.assertIn(f"\nRestartPreventExitStatus={playtest.LOST_DATA}\n", unit)

    def test_refuses_a_release_that_is_not_newer_develop(self):
        self.publish(self.commits[1])
        self.server.tick()
        self.calls.clear()
        for commit in (self.commits[0], "c" * 40):
            self.publish(commit)
            with self.assertRaises(playtest.Stopped):
                self.server.tick()
        self.assertNotIn(self.stop, self.calls)

    def test_refuses_a_release_that_is_not_signed_or_mixes_commits(self):
        self.publish(self.commits[1])
        for changes in ({"signed": False}, {"signed": True, "built_from": self.commits[0]}):
            for name, value in changes.items():
                setattr(self, name, value)
            with self.assertRaises(playtest.Stopped):
                self.server.tick()
            self.assertFalse((self.server.releases / self.commits[1]).exists())
        self.assertEqual([], self.calls)

    def test_the_games_user_can_read_but_not_change_a_new_version(self):
        self.publish(self.commits[2])
        self.server.tick()
        for top in (self.server.releases / self.commits[2], self.server.source):
            for path in (top, *top.rglob("*")):
                mode, needed = path.lstat().st_mode & 0o777, 0o555 if path.is_dir() else 0o444
                self.assertEqual((needed, 0), (mode & needed, mode & 0o022), path)

    def test_installer_can_sync_both_directories_without_writing_to_the_parent(self):
        guide = (SERVER.parent / "README.md").read_text(encoding="utf-8")
        mode = re.search(r"install -d -m ([0-7]+) -o root -g firemud \$root/backups", guide)
        self.assertIsNotNone(mode)
        self.assertEqual(int(mode[1], 8), 0o750)
        parent = self.server.backups
        child = parent / "20270115T080000Z"
        child.mkdir(mode=0o700)
        # Give the current process only the group bits that the guide gives the installer on the host.
        parent.chmod((int(mode[1], 8) & 0o070) << 3)
        try:
            playtest.sync(child)
            playtest.sync(parent)
        finally:
            parent.chmod(0o700)

    def test_the_game_opens_only_when_nothing_was_cut_off(self):
        with mock.patch.object(playtest.os, "execve") as opened, mock.patch.object(playtest.os, "chdir"):
            for mark in ({"changing": "update"}, {"changing": None, "blocked": "needs-a-person"},
                         {"blocked": None, "commit": self.commits[1]}):
                self.server.save(**mark)
                with self.assertRaises(playtest.Stopped):
                    self.server.open()
            opened.assert_not_called()
            self.server.save(commit=self.commits[0])
            self.server.open()
            opened.assert_called_once()
            env = opened.call_args.args[-1]
            checkout = self.server.current.resolve() / "checkout"
            self.assertEqual((env["GIT_CONFIG_COUNT"], env["GIT_CONFIG_KEY_0"], env["GIT_CONFIG_VALUE_0"]),
                             ("1", "safe.directory", str(checkout)))
            result = subprocess.run(["git", "-C", str(checkout), "status", "--porcelain"], check=True, capture_output=True,
                                    env={**env, "GIT_TEST_ASSUME_DIFFERENT_OWNER": "1", "GIT_CONFIG_GLOBAL": "/dev/null"})
            self.assertEqual(result.stdout, b"")

    def test_hands_over_a_renewed_certificate_once_even_while_somebody_plays(self):
        self.secret, self.players = self.make_certificate(), 1
        self.server.tick()
        self.assertEqual(["systemctl try-reload-or-restart haproxy.service"], self.calls)
        self.assertEqual("".join(self.secret), (self.root / "entrance.pem").read_text(encoding="utf-8"))
        self.assertEqual(0o600, (self.root / "entrance.pem").stat().st_mode & 0o777)
        self.calls.clear()
        self.server.tick()
        self.assertEqual([], self.calls)
        (self.root / "world/telnet-edge/ca.crt").write_text(
            "".join(self.make_certificate(days=59)), encoding="ascii")
        with self.assertRaisesRegex(playtest.Stopped, "within 60 days"):
            self.server.tick()
        self.assertEqual(["systemctl try-reload-or-restart haproxy.service"], self.calls)

    def test_keeps_the_old_certificate_when_the_new_one_is_unusable(self):
        first, other = self.secret, self.make_certificate()
        for secret in ((first[0], other[1]), self.make_certificate("elsewhere.test"), self.make_certificate(days=1)):
            self.secret = secret
            with self.assertRaises(playtest.Stopped):
                self.server.tick()
        self.assertEqual("".join(first), (self.root / "entrance.pem").read_text(encoding="ascii"))
        self.assertEqual([], self.calls)

    def test_renews_the_certificate_while_updates_wait_for_a_person(self):
        self.server.save(blocked="needs-a-person")
        self.secret = self.make_certificate()
        with self.assertRaises(playtest.Stopped):
            self.server.tick()
        self.assertEqual(["systemctl try-reload-or-restart haproxy.service"], self.calls)

    @needs("age", "ssh-keygen", "zstd")
    def test_a_backup_is_encrypted_and_a_failed_upload_does_not_close_the_game_again(self):
        with tempfile.TemporaryDirectory() as folder:
            key = Path(folder) / "key"
            subprocess.run(["age-keygen", "-o", str(key)], check=True, capture_output=True)
            self.server.recipient = subprocess.run(
                ["age-keygen", "-y", str(key)], check=True, text=True, capture_output=True).stdout.strip()
            subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", str(self.root / "signing-key")], check=True)
            self.remote = {f"firemud-playtest-202601{day:02}T000000Z.tar.age{end}": 1 for day in range(1, 21) for end in ("", ".sig")}
            self.remote["mine.txt"] = 1
            self.clock += 25 * 3600
            self.upload_works = False
            with self.assertRaises(playtest.Stopped):
                self.server.tick()
            self.assertEqual(1, self.calls.count(self.stop))
            sealed = sorted(self.server.backups.iterdir())
            self.assertEqual([".age", ".sig"], [path.suffix for path in sealed])
            signers = Path(folder) / "signers"
            signers.write_text("firemud-playtest " + (self.root / "signing-key.pub").read_text(encoding="ascii"), encoding="ascii")
            verify = ["ssh-keygen", "-Y", "verify", "-f", signers, "-I", "firemud-playtest", "-n", "firemud-backup", "-s", sealed[1]]
            for content, accepted in ((sealed[0].read_bytes(), True), (sealed[0].read_bytes() + b"x", False)):
                self.assertEqual(accepted, subprocess.run(verify, input=content, check=False, capture_output=True).returncode == 0)
            self.clock += 24 * 3600
            with self.assertRaises(playtest.Stopped):
                self.server.tick()
            self.assertEqual(2, self.calls.count(self.stop))
            self.assertEqual(2, len(self.server.sealed()))
            self.upload_works = True
            self.server.tick()
            self.assertEqual(2, self.calls.count(self.stop))
            plain = subprocess.run(["age", "--decrypt", "--identity", str(key), str(sealed[0])],
                                   check=True, capture_output=True).stdout
            names = subprocess.run(["tar", "--list", "--zstd"], input=plain, check=True, capture_output=True).stdout
            self.assertIn(b"world.sql", names)
            self.assertIn(b"release.json", names)
        self.assertIn("mine.txt", self.remote)
        self.assertEqual(1 + 2 * playtest._KEEP_REMOTE, len(self.remote))
        self.assertLessEqual(set(self.server.sealed()), set(self.remote))
        self.leave_sealed(*(f"2025010{number}T000000Z" for number in range(playtest._KEEP_LOCAL + 2)))
        (self.server.backups / "20250101T000000Z").mkdir()
        (self.server.backups / "something-else").mkdir()
        self.clock += 24 * 3600
        with mock.patch.object(playtest.Server, "seal"):
            self.server.tick()
        self.assertEqual(playtest._KEEP_LOCAL, len(self.server.sealed()))
        self.assertEqual({f"{name}.sig" for name in self.server.sealed()}, {path.name for path in self.server.backups.glob("*.sig")})
        self.assertEqual({"something-else"}, {path.name for path in self.server.backups.iterdir() if path.is_dir()})
        self.assertIn(f"firemud-playtest-{self.server.state['backup']}.tar.age", self.remote)

    def test_a_cut_off_backup_leaves_nothing_unencrypted_while_it_waits_for_a_person(self):
        left = self.server.backups / "20270115T080000Z"
        left.mkdir()
        (left / "world.sql").write_text("world", encoding="utf-8")
        (self.server.backups / "firemud-playtest-20270114T080000Z.tar.age").write_text("sealed", encoding="utf-8")
        self.server.save(changing="backup")
        with self.assertRaises(playtest.Stopped):
            self.new_server().tick()
        self.assertEqual(["firemud-playtest-20270114T080000Z.tar.age"], [path.name for path in self.server.backups.iterdir()])

    def test_finished_backups_are_sent_whatever_else_is_wrong(self):
        self.clock += 25 * 3600
        for number, state in enumerate(({}, {"starting": "game"}, {"blocked": "needs-a-person"})):
            with self.subTest(state=state):
                self.leave_sealed(f"2026010{number + 1}T000000Z")
                self.server.save(**state)
                self.broken = self.start
                with mock.patch.object(playtest.shutil, "disk_usage", return_value=mock.Mock(free=0)), \
                        self.assertRaisesRegex(playtest.Stopped, "disk space|systemctl failed|for a person"):
                    self.server.tick()
                self.assertLessEqual({path.name for path in self.server.backups.iterdir()}, set(self.remote))
        self.assertNotIn(self.stop, self.calls)

        # Both reasons are told when both go wrong.
        self.server.save(blocked=None, starting=None)
        self.leave_sealed("20260104T000000Z")
        self.upload_works = False
        with mock.patch.object(playtest.shutil, "disk_usage", return_value=mock.Mock(free=0)), \
                self.assertRaisesRegex(playtest.Stopped, "rclone failed.*disk space"):
            self.server.tick()
        self.server.save(blocked="needs-a-person")
        with self.assertRaisesRegex(playtest.Stopped, "rclone failed.*for a person"):
            self.server.tick()

    def test_a_failed_backup_opens_the_game_and_waits_an_hour(self):
        self.clock += 25 * 3600
        self.codes["backup"] = 1
        with self.assertRaises(playtest.Stopped):
            self.server.tick()
        self.assertEqual(self.start, self.calls[-1])
        self.assertEqual([], list(self.server.backups.iterdir()))
        self.calls.clear()
        self.server.tick()
        self.assertEqual([], self.calls)


class Echo(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def answer(self):
        body = json.dumps({"from": self.server.name, "headers": {k.lower(): v for k, v in self.headers.items()}}).encode()
        self.rfile.read(int(self.headers.get("Content-Length") or 0))
        if self.server.name == "game" and self.path == "/ws/game/connect-token/revoke":
            self.server.revocation = json.loads(body)
            self.send_response(204)
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    do_GET = do_POST = do_PUT = do_HEAD = answer

    def log_message(self, *_):
        pass


def free_port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


class HAProxy(unittest.TestCase):
    shorter = ()

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        ports = {}
        for name in ("game", "page"):
            server = ThreadingHTTPServer(("127.0.0.1", 0), Echo)
            server.name = name
            if name == "game":
                self.game = server
            threading.Thread(target=server.serve_forever, daemon=True).start()
            self.addCleanup(server.server_close)
            self.addCleanup(server.shutdown)
            ports[name] = server.server_port
        self.telnet_backend = socket.create_server(("127.0.0.1", 0))
        self.addCleanup(self.telnet_backend.close)
        self.web, self.telnet = free_port(), free_port()
        certificate = Path(self.folder.name) / "entrance.pem"
        self_signed("play.test", certificate, certificate)
        edge, listener = Path(self.folder.name) / "edge.pem", Path(self.folder.name) / "listener.pem"
        self_signed("telnet-edge", edge, edge)
        proxy = "tcp-proxy-service.playable-dev.svc.cluster.local"
        self_signed(proxy, listener, listener, more=f",DNS:*.telnet-edge.{proxy}")
        self.proxy_tls = ssl.create_default_context(ssl.Purpose.CLIENT_AUTH, cafile=edge)
        self.proxy_tls.verify_mode = ssl.CERT_REQUIRED
        self.proxy_tls.load_cert_chain(listener)
        self.names = []  # What HAProxy asked for in TLS.
        self.proxy_tls.sni_callback = lambda _socket, name, _context: self.names.append(name)
        self.tls = ssl.create_default_context(cafile=certificate)
        self.page_tls = ssl.create_default_context(cafile=certificate)
        self.page_tls.check_hostname = False
        text = (SERVER / "haproxy.cfg").read_text(encoding="utf-8")
        for old, new in ((":8443 ssl", f"127.0.0.1:{self.web} ssl"), (":32016", f"127.0.0.1:{self.telnet}"),
                         ("127.0.0.1:8080", f"127.0.0.1:{ports['game']}"), ("127.0.0.1:18081", f"127.0.0.1:{ports['page']}"),
                         (" /var/lib/firemud-playtest/entrance.pem", f" {certificate}"),
                         ("/var/lib/firemud-playtest/world/telnet-edge/client.pem", str(edge)),
                         ("/var/lib/firemud-playtest/world/telnet-edge/ca.crt", str(listener)),
                         ("127.0.0.1:2325", f"127.0.0.1:{self.telnet_backend.getsockname()[1]}"),
                         ("    user haproxy\n    group haproxy\n    chroot /var/lib/haproxy\n    log /dev/log local0\n", "")):
            self.assertEqual(2 if old.endswith("entrance.pem") else 1, text.count(old), old)
            text = text.replace(old, new)
        for old, new in self.shorter:
            self.assertIn(old, text)
            text = text.replace(old, new)
        config = Path(self.folder.name) / "haproxy.cfg"
        config.write_text(text, encoding="utf-8")
        process = subprocess.Popen(["haproxy", "-db", "-f", str(config)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.addCleanup(process.wait)
        self.addCleanup(process.terminate)
        for _ in range(100):
            with socket.socket() as probe:
                if probe.connect_ex(("127.0.0.1", self.web)) == 0:
                    return
            time.sleep(0.05)
        self.fail("HAProxy didn't start")

    def ask(self, method, path, headers=None, body=None, source="127.0.0.1"):
        connection = HTTPSConnection("127.0.0.1", self.web, timeout=5, context=self.page_tls, source_address=(source, 0))
        try:
            connection.putrequest(method, path, skip_host=True)
            sent = {"Host": "dev.preview.firedevops.net:8443", "Cookie": "Firemud-Connect-Token=t", **(headers or {})}
            if body is not None:
                sent.setdefault("Content-Length", str(len(body)))
            for item in sent.items():
                connection.putheader(*item)
            connection.endheaders(body)
            response = connection.getresponse()
            data = response.read()
            return response.status, json.loads(data) if response.status == 200 and data else None
        finally:
            connection.close()

    def connect(self, source="127.0.0.1", port=None):
        context = self.page_tls if port else self.tls
        return context.wrap_socket(
            socket.create_connection(("127.0.0.1", port or self.telnet), timeout=5, source_address=(source, 0)),
            server_hostname="play.test")

    def refused(self, source="127.0.0.1", port=None):
        """The refusal can arrive before or after connect() returns."""
        try:
            with self.connect(source, port) as client:
                client.settimeout(0.3)
                return not client.recv(1)
        except TimeoutError:
            return False
        except OSError:
            return True


@needs("haproxy")
class Entrance(HAProxy):
    def test_the_page_can_finish_both_parts_of_logout(self):
        origin = "https://dev.preview.firedevops.net:8443"
        revoke = "/ws/game/connect-token/revoke"
        headers = {"Origin": origin, "X-CSRF-Token": "proof", "X-Forwarded-For": "10.1.2.3",
                   "X-Forwarded-Proto": "http", "Forwarded": "for=10.1.2.3", "X-Tenant-Id": "t"}
        status, first = self.ask("POST", "/api/account/auth/logout",
                                 {**headers, "Authorization": "Bearer t", "Idempotency-Key": "request"})
        self.assertEqual((status, first["from"], first["headers"]["authorization"]), (200, "game", "Bearer t"))
        self.assertEqual(first["headers"]["idempotency-key"], "request")
        self.assertNotIn("x-csrf-token", first["headers"])
        self.assertEqual(self.ask("POST", revoke, headers)[0], 204)
        second = self.game.revocation
        self.assertEqual((second["headers"]["cookie"], second["headers"]["origin"]), ("Firemud-Connect-Token=t", origin))
        self.assertEqual({key: value for key, value in second["headers"].items() if key.startswith("x-") or key == "forwarded"},
                         {"x-csrf-token": "proof", "x-forwarded-for": "127.0.0.1", "x-forwarded-proto": "https"})
        self.assertEqual(self.ask("POST", revoke, {**headers, "x-csrf-token": "second"})[0], 400)
        for method, path in (("GET", revoke), ("PUT", revoke), ("POST", revoke + "/"), ("POST", revoke + "?x")):
            with self.subTest(method=method, path=path):
                self.assertEqual(self.ask(method, path, headers)[0], 404)

    def test_only_the_players_paths_get_through(self):
        account = "/api/account/auth"
        for method, path, owner in (
                ("GET", "/play", "page"), ("GET", "/firemud.svg", "page"), ("GET", "/frontend-assets/a-1_b.js", "page"),
                ("GET", "/server-status/status.json", "page"),
                ("POST", f"{account}/player-bootstrap", "game"), ("POST", f"{account}/bootstrap/join", "game"),
                ("POST", f"{account}/connect-token", "game"), ("POST", f"{account}/logout", "game"), ("GET", f"{account}/bootstrap/worlds", "game"),
                ("GET", f"{account}/bootstrap/worlds/small/realms?tenantSlug=t%20x", "game"),
                ("GET", f"{account}/bootstrap/worlds/small/realms/main/characters?tenantSlug=t", "game"),
                ("GET", "/ws/game", "game")):
            with self.subTest(path=path):
                status, answer = self.ask(method, path, body=b"{}" if method == "POST" else None)
                self.assertEqual((200, owner), (status, answer and answer["from"]))
        for method, path in (
                ("POST", f"{account}/register"), ("POST", "/api/account/accounts"), ("POST", f"{account}/login"),
                ("POST", f"{account}/request-password-reset"), ("POST", f"{account}/complete-password-reset"),
                ("GET", f"{account}/player-bootstrap"), ("PUT", f"{account}/connect-token"), ("GET", f"{account}/logout"), ("GET", "/actuator/health"),
                ("GET", "/api/account/actuator/env"), ("GET", "/index.html"), ("GET", "/api/design/games"),
                ("POST", "/play"), ("GET", "/ws/game/other"), ("GET", "/ws"), ("GET", f"{account}/bootstrap/worlds/"),
                ("POST", f"{account}/player-bootstrap/"), ("GET", "/frontend-assets/../api/account/auth/login"),
                ("GET", "/play/../actuator"), ("POST", "//api/account/auth/login"), ("POST", "/%61pi/account/auth/login"),
                ("POST", f"{account}/bootstrap/join;/../../register"), ("GET", "/play%2f..%2factuator")):
            with self.subTest(refused=path):
                self.assertIn(self.ask(method, path, body=b"{}" if method == "POST" else None)[0], (400, 404))
        self.assertEqual(421, self.ask("GET", "/play", {"Host": "controller.firedevops.net"})[0])
        self.assertEqual(302, self.ask("GET", "/")[0])
        self.assertEqual(413, self.ask("POST", f"{account}/connect-token", body=b"x" * 20_000)[0])

    def test_nobody_outside_can_send_headers_the_game_trusts(self):
        _, answer = self.ask("GET", "/ws/game", {
            "X-Forwarded-For": "10.1.2.3", "X-Firemud-Connect-Context": "a", "X-Tenant-Id": "t", "Forwarded": "for=10.1.2.3",
            "X-Proxy-Client-IP": "10.1.2.3", "Authorization": "Bearer t"})
        headers = answer["headers"]
        self.assertEqual("127.0.0.1", headers["x-forwarded-for"])
        self.assertEqual("Bearer t", headers["authorization"])
        self.assertEqual({"x-forwarded-for", "x-forwarded-proto"},
                         {name for name in headers if name.startswith("x-") or name == "forwarded"})

    def test_sign_ins_and_game_connections_are_limited_separately(self):
        path = "/api/account/auth/player-bootstrap"
        for _ in range(12):
            self.assertEqual(403, self.ask("GET", "/ws/game", {"Cookie": "other=t"})[0])
        answers = [self.ask("POST", path, body=b"{}")[0] for _ in range(12)]
        self.assertEqual([200] * 10 + [429] * 2, answers)
        # Its own count, so that sign-ins can't use up the game connections or the other way round.
        answers = [self.ask("GET", "/ws/game")[0] for _ in range(32)]
        self.assertEqual([200] * 30 + [429] * 2, answers)
        self.assertEqual(200, self.ask("GET", "/play")[0])
        # One address never uses up another's.
        self.assertEqual(200, self.ask("POST", path, body=b"{}", source="127.0.0.2")[0])
        self.assertEqual(200, self.ask("GET", "/ws/game", source="127.0.0.2")[0])

    def test_one_address_cannot_use_up_the_web_entrance(self):
        held = [self.connect(port=self.web) for _ in range(30)]
        try:
            self.assertTrue(self.refused(port=self.web))
            self.assertEqual(200, self.ask("GET", "/play", source="127.0.0.2")[0])
        finally:
            for client in held:
                client.close()

    def test_telnet_limits_how_often_one_address_connects(self):
        self.telnet_backend.listen(128)
        for _ in range(20):
            self.connect().close()
        self.assertTrue(self.refused())
        self.assertFalse(self.refused("127.0.0.2"))

    def test_both_entrances_have_a_total(self):
        self.telnet_backend.listen(128)
        for port, each, total in ((None, 5, 60), (self.web, 30, 200)):
            with self.subTest(total=total):
                held = [self.connect(f"127.0.1.{number // each + 1}", port) for number in range(total)]
                try:
                    # One more waits outside HAProxy until somebody leaves.
                    with socket.create_connection(("127.0.0.1", port or self.telnet), timeout=5,
                                                  source_address=("127.0.2.1", 0)) as waiting:
                        waiting.settimeout(0.5)
                        with self.assertRaises(TimeoutError):
                            self.page_tls.wrap_socket(waiting, server_hostname="play.test")
                    held.pop().close()
                    time.sleep(0.2)
                    self.connect("127.0.2.2", port).close()
                finally:
                    for client in held:
                        client.close()

    def test_telnet_ends_tls_passes_the_address_on_and_limits_one_address(self):
        clients, arrived = [], []
        self.telnet_backend.settimeout(5)
        try:
            for number in range(6):
                source = "127.0.0.2" if number == 0 else "127.0.0.1"
                clients.append(self.connect(source))
                clients[-1].sendall(str(number).encode())
                arrived.append(self.telnet_backend.accept()[0])
                arrived[-1].settimeout(5)
                header = arrived[-1].recv(28, socket.MSG_WAITALL)
                self.assertEqual(b"\r\n\r\n\0\r\nQUIT\n\x21\x11\0\x0c", header[:16])  # Version 2, TCP over IPv4.
                self.assertEqual(socket.inet_aton(source), header[16:20])
                self.assertEqual(clients[-1].getsockname()[1], int.from_bytes(header[24:26], "big"))
                arrived[-1] = self.proxy_tls.wrap_socket(arrived[-1], server_side=True)
                self.assertEqual(f"{header[16:20].hex()}.telnet-edge.tcp-proxy-service.playable-dev.svc.cluster.local",
                                 self.names[-1])
                self.assertIn(((("commonName", "telnet-edge"),),), (arrived[-1].getpeercert()["subject"],))
                self.assertEqual(str(number).encode(), arrived[-1].recv(1))
            for _ in range(3):
                # The refusal can arrive before or after connect() returns.
                with (
                    self.assertRaises((ConnectionError, EOFError)),
                    self.connect() as refused,
                ):
                    if not refused.recv(1):
                        raise EOFError
            self.telnet_backend.settimeout(1)
            with self.assertRaises(TimeoutError):
                self.telnet_backend.accept()
        finally:
            for client in (*clients, *arrived):
                client.close()


@needs("haproxy")
class EntranceAfterAWhile(HAProxy):
    """The same limits with seconds in place of minutes."""

    shorter = (("rate(1m)", "rate(2s)"),)

    def test_a_limit_ends_by_itself(self):
        path = "/api/account/auth/player-bootstrap"
        self.telnet_backend.listen(128)
        for _ in range(20):
            self.connect().close()
        self.assertIn(429, [self.ask("POST", path, body=b"{}")[0] for _ in range(14)])
        self.assertTrue(self.refused())
        time.sleep(4.5)
        self.assertEqual(200, self.ask("POST", path, body=b"{}")[0])
        self.assertFalse(self.refused())


# One network for this server, one for everybody else. `outside`, `docker` and `k3s` are the ways between them.
FIREWALL = """
set -eu
rules=$1 python=$2 six=/proc/sys/net/ipv6/conf/default/disable_ipv6
if [ -e $six ]; then echo 0 > $six; fi
ip link set lo up
nft -f "$rules"
nft -f "$rules"
servers=
unshare --net sleep 300 > /dev/null 2>&1 & other=$!
trap 'kill $other $servers' EXIT
until [ "$(readlink /proc/$other/ns/net)" != "$(readlink /proc/self/ns/net)" ]; do sleep 0.05; done
number=0
for name in outside br-1 cni0; do
    number=$((number + 1))
    ip link add "$name" type veth peer name "peer$number"
    ip link set "peer$number" netns "$other"
    ip address add "10.9.$number.1/24" dev "$name"
    ip link set "$name" up
    nsenter --target "$other" --net ip address add "10.9.$number.2/24" dev "peer$number"
    nsenter --target "$other" --net ip link set "peer$number" up
    if [ -e $six ]; then
        nsenter --target "$other" --net bash -c "echo 0 > /proc/sys/net/ipv6/conf/peer$number/disable_ipv6"
        ip address add "fd00:$number::1/64" dev "$name" nodad
        nsenter --target "$other" --net ip address add "fd00:$number::2/64" dev "peer$number" nodad
    fi
done
"$python" -c '
import socket, sys, time
held = [socket.create_server(("", port), family=family) for port in (22, 2325, 6443, 8443, 32016)
        for family in (socket.AF_INET, socket.AF_INET6)[:int(sys.argv[1]) + 1]]
print("up", flush=True)
time.sleep(300)' "$([ -e $six ] && echo 1 || echo 0)" > "$rules.up" & servers=$!
until [ -s "$rules.up" ]; do sleep 0.05; done
probe='
import os, socket, sys
os.setuid(int(sys.argv[1]))
for target in sys.argv[2:]:
    host, port = target.rsplit("/", 1)
    try:
        socket.create_connection((host, int(port)), 0.5).close()
        print(target, "open")
    except OSError:
        print(target, "closed")'
from_outside() { nsenter --target "$other" --net "$python" -c "$probe" 0 "$@"; }
for port in 22 8443 32016; do from_outside "10.9.1.1/$port" "fd00:1::1/$port"; done
from_outside 10.9.2.1/6443 fd00:2::1/6443 10.9.3.1/6443 fd00:3::1/6443
for user in 0 1000 1002 1234; do echo "user $user"; "$python" -c "$probe" "$user" 127.0.0.1/2325 127.0.0.1/8443; done
grep -v 'iifname != "lo" tcp dport' "$rules" > "$rules.open"
nft -f "$rules.open"
echo opened
from_outside 10.9.1.1/8443 fd00:1::1/32016 10.9.2.1/6443
"""


@needs("nft", "ip", "unshare", "nsenter")
class Firewall(unittest.TestCase):
    @unittest.skipUnless(os.environ.get("CI") or os.geteuid() == 0, "needs root")
    def test_the_entrance_stays_closed_and_the_games_own_ports_private(self):
        with tempfile.TemporaryDirectory() as folder:
            rules = Path(folder) / "rules.nft"
            text = (SERVER / "firemud-playtest.nft").read_text(encoding="utf-8")
            self.assertIn("{ root, haproxy, firemud }", text)
            rules.write_text(text.replace("{ root, haproxy, firemud }", "{ 0, 1002, 1000 }"), encoding="utf-8")
            command = ["unshare", "--net", "bash", "-c", FIREWALL, "firewall", str(rules), sys.executable]
            if os.geteuid():
                command = ["sudo", "--non-interactive", *command]
            result = subprocess.run(command, check=False, text=True, capture_output=True, timeout=120)
        self.assertEqual(0, result.returncode, result.stderr)
        # CI has IPv6. A kernel without it can only show the rest.
        six = os.environ.get("CI") or Path("/proc/sys/net/ipv6").exists()
        self.assertEqual([line for line in (
            "10.9.1.1/22 open", "fd00:1::1/22 open",
            "10.9.1.1/8443 closed", "fd00:1::1/8443 closed", "10.9.1.1/32016 closed", "fd00:1::1/32016 closed",
            "10.9.2.1/6443 closed", "fd00:2::1/6443 closed", "10.9.3.1/6443 open", "fd00:3::1/6443 open",
            "user 0", "127.0.0.1/2325 open", "127.0.0.1/8443 open",
            "user 1000", "127.0.0.1/2325 open", "127.0.0.1/8443 open",
            "user 1002", "127.0.0.1/2325 open", "127.0.0.1/8443 open",
            "user 1234", "127.0.0.1/2325 closed", "127.0.0.1/8443 open",
            "opened", "10.9.1.1/8443 open", "fd00:1::1/32016 open", "10.9.2.1/6443 closed",
        ) if six or not line.startswith("fd00")],
            [line for line in result.stdout.splitlines() if six or not line.startswith("fd00")])


if __name__ == "__main__":
    unittest.main()
