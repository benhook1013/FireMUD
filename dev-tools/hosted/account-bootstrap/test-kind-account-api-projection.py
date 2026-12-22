import hashlib
import subprocess
import sys
import tempfile
import unittest
from copy import deepcopy
from dataclasses import replace
from itertools import product
from pathlib import Path
from unittest.mock import patch

from kind_account_api_projection import (
    ACCOUNT,
    TOKEN_ROOT,
    TOKEN_STAGE_ROOT,
    TRUST_ROOT,
    AccountApiProjectionPin,
    AccountApiProjectionPlan,
    AccountApiProjectionStage,
    _references_trust_config_map,
    _verify_trust,
    account_owned_stage_command,
    verify_account_api_projection,
    verify_account_api_projection_plan,
    verify_account_api_projection_stage,
    verify_staged_account_api_projection,
)
from kind_shared_backing import ACCOUNT_SIGNER_READER_GID


class AccountProjectionTest(unittest.TestCase):
    def test_trust_config_map_reference_classifier(self):
        name = "test-catalog"
        for spec in (
            {"volumes": [{"configMap": {"name": name}}]},
            {"volumes": [{"projected": {"sources": [{"configMap": {"name": name}}]}}]},
            {"initContainers": [{"envFrom": [{"configMapRef": {"name": name}}]}]},
            {"ephemeralContainers": [{"env": [{"valueFrom": {"configMapKeyRef": {"name": name}}}]}]},
        ):
            with self.subTest(spec=spec):
                self.assertTrue(_references_trust_config_map(spec, name))
                self.assertFalse(_references_trust_config_map(spec, "different-catalog"))
        self.assertFalse(_references_trust_config_map({}, name))

    @staticmethod
    def bearer_functions(entrypoint):
        return "pending_retirement=" + entrypoint.split("pending_retirement=", 1)[1].split(
            "# A kubelet generation", 1,
        )[0]

    @unittest.skipUnless(sys.platform == "linux", "requires Linux shell")
    def test_inert_pending_predecessor_is_retried_without_touching_current(self):
        entrypoint = Path(__file__).with_name("kind-account-owned-entrypoint.sh").read_text(encoding="utf-8")
        with tempfile.TemporaryDirectory() as directory:
            script = """
set -euo pipefail
protected=$1
projected=$1/projected
""" + self.bearer_functions(entrypoint) + """
mkdir "$protected/..current" "$protected/..previous" "$projected"
touch "$protected/..current/token" "$protected/..previous/token" "$protected/..previous/extra"
ln -s ..current/token "$protected/token"
ln -s ..current "$projected/..data"
pending_retirement=..previous
if refresh_bearer; then exit 1; fi
[[ "$pending_retirement" == ..previous && -f "$protected/..current/token" ]]
rm -- "$protected/..previous/extra"
refresh_bearer
[[ ! -e "$protected/..previous" && -z "$pending_retirement" ]]
pending_retirement=..current
if refresh_bearer; then exit 1; fi
[[ -f "$protected/..current/token" && "$(readlink "$protected/token")" == ..current/token ]]
"""
            result = subprocess.run(
                ["bash", "-c", script, "retirement-fixture", directory],
                check=False, capture_output=True, text=True, timeout=10,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout, "")

    @unittest.skipUnless(sys.platform == "linux", "requires Linux shell and atomic symlink rename")
    def test_refresh_retries_failed_publish_without_reusing_staging(self):
        entrypoint = Path(__file__).with_name("kind-account-owned-entrypoint.sh").read_text(encoding="utf-8")
        refresh = self.bearer_functions(entrypoint)
        cases = (*product(("mktemp", "ln", "mv"), (False, True)), ("rotate-during-copy", True))
        for fail_stage, rotated in cases:
            with self.subTest(fail_stage=fail_stage, rotated=rotated), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                projected = root / "projected"
                protected = root / "protected"
                (projected / "..failed").mkdir(parents=True)
                (projected / "..failed" / "token").write_text("failed inert fixture", encoding="utf-8")
                (projected / "..new").mkdir()
                (projected / "..new" / "token").write_text("new inert fixture", encoding="utf-8")
                (projected / "..data").symlink_to("..failed")
                (protected / "..old").mkdir(parents=True)
                (protected / "..old" / "token").write_text("old inert fixture", encoding="utf-8")
                (protected / "token").symlink_to("..old/token")
                (protected / ".next-token").symlink_to("foreign-stage")
                (protected / ".token-publish.foreign").mkdir()

                script = (
                    """
set -euo pipefail
projected=$1
protected=$2
stat() { [[ "$1" == "-c" && "$2" == "%u" ]] && echo 0; }
install() {
  if [[ "$1" == "-d" ]]; then
    command install -d -m "$7" "$8"
  else
    command install -m "$6" "$7" "$8" || return 1
    if [[ "$fail_stage" == rotate-during-copy ]]; then
      command ln -sfn -- ..new "$projected/..data"
    fi
  fi
}
fail_stage=$3
mktemp() {
  [[ "$fail_stage" != mktemp ]] || return 1
  command mktemp "$@"
}
ln() {
  [[ "$fail_stage" != ln ]] || return 1
  command ln "$@"
}
mv() {
  [[ "$fail_stage" != mv ]] || return 1
  command mv "$@"
}
"""
                    + refresh
                    + """
if refresh_bearer; then
  exit 1
fi
[[ $(readlink "$protected/token") == "..old/token" ]]
[[ $(cat "$protected/token") == "old inert fixture" ]]
[[ ! -e "$protected/..failed/token" ]]
[[ ! -d "$protected/..failed" ]]
if [[ "$fail_stage" == rotate-during-copy ]]; then
  [[ $(readlink "$projected/..data") == "..new" ]]
fi
if [[ "$4" == true ]]; then
  command ln -sfn -- ..new "$projected/..data"
fi
fail_stage=
refresh_bearer
    """
                )
                completed = subprocess.run(
                    ["bash", "-c", script, "refresh-fixture", str(projected), str(protected), fail_stage, str(rotated).lower()],
                    check=False,
                    capture_output=True,
                    text=True,
                    timeout=10,
                )
                self.assertEqual(completed.returncode, 0, completed.stderr)
                self.assertEqual(completed.stdout, "")
                generation = "..new" if rotated else "..failed"
                self.assertEqual((projected / "..data").readlink(), Path(generation))
                self.assertEqual((protected / "token").readlink(), Path(generation) / "token")
                self.assertEqual(
                    (protected / "token").read_text(encoding="utf-8"),
                    "new inert fixture" if rotated else "failed inert fixture",
                )
                self.assertEqual((protected / generation / "token").stat().st_mode & 0o777, 0o440)
                self.assertFalse((protected / "..old").exists())
                self.assertEqual((protected / ".next-token").readlink(), Path("foreign-stage"))
                self.assertEqual(list(protected.glob(".token-publish.*")), [protected / ".token-publish.foreign"])

    @unittest.skipUnless(sys.platform == "linux", "requires Linux shell and stat semantics")
    def test_launcher_preserves_image_groups_and_requires_the_exact_backing_group(self):
        entrypoint = Path(__file__).with_name("kind-account-owned-entrypoint.sh").read_text(encoding="utf-8")
        groups = entrypoint.split("signer_groups() {", 1)[1].split("\n}\n", 1)[0]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "slot").mkdir()
            (root / "alias").symlink_to("slot")
            script = (
                """
set -euo pipefail
export FIREMUD_PRE_V1_SIGNER_READER_GID="$2"
metadata="$2:750"
fixture_lookup_status=2
stat() { printf '%s\n' "$metadata"; }
getent() { return "$fixture_lookup_status"; }
id() { printf '%s\n' '999 1001'; }
signer_groups() {"""
                + groups
                + """
}
[[ "$(signer_groups "$1/slot")" == "999,1001,$2" ]]
if signer_groups "$1/alias"; then exit 1; fi
for metadata in 999:750 "$2:770"; do
  if signer_groups "$1/slot"; then exit 1; fi
done
metadata="$2:750"
for fixture_lookup_status in 0 1; do
  if signer_groups "$1/slot"; then exit 1; fi
done
fixture_lookup_status=2
unset FIREMUD_PRE_V1_SIGNER_READER_GID
if (signer_groups "$1/slot"); then exit 1; fi
"""
            )
            completed = subprocess.run(
                ["bash", "-c", script, "signer-group-fixture", str(root), str(ACCOUNT_SIGNER_READER_GID)],
                check=False,
                capture_output=True,
                text=True,
                timeout=10,
            )
            self.assertEqual(completed.returncode, 0, completed.stderr)
        self.assertIn('exec setpriv --reuid=firemud --regid=firemud --groups="$groups"', entrypoint)

    def setUp(self):
        data = {
            name: "inert fixture " + name
            for name in (
                "binding.json",
                "serving-ca.pem",
                "validator-inventory.json",
            )
        }
        self.trust = {
            "immutable": True,
            "metadata": {
                "name": "account-api-trust",
                "namespace": "dev",
                "uid": "trust-uid",
            },
            "data": data,
        }
        self.pin = AccountApiProjectionPin(
            namespace="dev",
            pod_name="account-fixture",
            pod_uid="pod-uid",
            service_account=ACCOUNT,
            audience="fixture-api",
            expiration_seconds=600,
            token_volume="api-token",
            trust_volume="api-trust",
            trust_config_map="account-api-trust",
            trust_uid="trust-uid",
            trust_sha256={name: hashlib.sha256(content.encode()).hexdigest() for name, content in data.items()},
        )
        self.pod = {
            "metadata": {"namespace": "dev", "name": "account-fixture", "uid": "pod-uid"},
            "spec": {
                "automountServiceAccountToken": False,
                "serviceAccountName": ACCOUNT,
                "containers": [
                    {
                        "name": ACCOUNT,
                        "volumeMounts": [
                            {"name": "api-token", "mountPath": TOKEN_ROOT, "readOnly": True},
                            {"name": "api-trust", "mountPath": TRUST_ROOT, "readOnly": True},
                        ],
                    }
                ],
                "volumes": [
                    {
                        "name": "api-token",
                        "projected": {
                            "defaultMode": 0o440,
                            "sources": [
                                {
                                    "serviceAccountToken": {
                                        "path": "token",
                                        "audience": "fixture-api",
                                        "expirationSeconds": 600,
                                    }
                                },
                            ],
                        },
                    },
                    {
                        "name": "api-trust",
                        "configMap": {
                            "name": "account-api-trust",
                            "defaultMode": 0o440,
                        },
                    },
                ],
            },
        }

    def check(self, pods=None):
        return verify_account_api_projection(
            [self.pod] if pods is None else pods,
            self.trust,
            pin=self.pin,
        )

    def test_empty_authored_trust_is_rejected_before_digest_comparison(self):
        trust = deepcopy(self.trust)
        trust["data"]["binding.json"] = ""
        with patch("kind_account_api_projection.hashlib.sha256") as digest:
            digest.return_value.hexdigest.return_value = self.pin.trust_sha256["binding.json"]
            with self.assertRaisesRegex(ValueError, "live immutable trust"):
                _verify_trust(trust, self.pin, trust_uid=self.pin.trust_uid)
            digest.assert_not_called()

    def test_exact_projected_readback(self):
        self.assertEqual(self.check(), ("pod-uid", "api-token"))

    def test_mount_paths_must_be_canonical_before_projection_checks(self):
        mounts = self.pod["spec"]["containers"][0]["volumeMounts"]
        unrelated = {"name": "cache", "mountPath": "/fixture/cache"}
        mounts.append(unrelated)
        self.assertEqual(self.check(), ("pod-uid", "api-token"))
        for path in ("//fixture-cache", "/fixture//cache", "/fixture/cache/"):
            with self.subTest(path=path):
                unrelated["mountPath"] = path
                with self.assertRaisesRegex(ValueError, "noncanonical absolute mount path"):
                    self.check()

    def test_plan_and_pin_keep_an_immutable_copy_of_the_trust_digests(self):
        original = dict(self.pin.trust_sha256)
        supplied = dict(original)
        pin = replace(self.pin, trust_sha256=supplied)
        plan_values = {key: value for key, value in vars(pin).items() if key not in {"pod_uid", "trust_uid"}}
        plan = AccountApiProjectionPlan(**{**plan_values, "trust_sha256": supplied})
        supplied.clear()
        for snapshot in (pin, plan):
            self.assertEqual(snapshot.trust_sha256, original)
            with self.assertRaises(TypeError):
                snapshot.trust_sha256["binding.json"] = "0" * 64
        self.assertEqual(verify_account_api_projection([self.pod], self.trust, pin=pin), ("pod-uid", "api-token"))

    def test_render_identity_is_not_live_identity(self):
        plan_values = {key: value for key, value in vars(self.pin).items() if key not in {"pod_uid", "trust_uid"}}
        plan = AccountApiProjectionPlan(**plan_values)
        pod, trust = deepcopy(self.pod), deepcopy(self.trust)
        del pod["metadata"]["uid"]
        del trust["metadata"]["uid"]
        self.assertEqual(verify_account_api_projection_plan([pod], trust, plan=plan), ("account-fixture", "api-token"))
        with self.assertRaisesRegex(ValueError, "immutable trust"):
            verify_account_api_projection([pod], trust, pin=self.pin)
        with self.assertRaisesRegex(ValueError, "immutable trust"):
            verify_account_api_projection_plan([self.pod], self.trust, plan=plan)
        pod["spec"]["serviceAccountName"] = "default"
        with self.assertRaisesRegex(ValueError, "service identity"):
            verify_account_api_projection_plan([pod], trust, plan=plan)

    def staged_objects(self):
        stage_values = {
            key: value for key, value in vars(self.pin).items() if key not in {"pod_uid", "trust_uid", "trust_sha256"}
        }
        pod = deepcopy(self.pod)
        pod["spec"]["volumes"][1]["configMap"]["optional"] = True
        pod["spec"]["containers"][0]["command"] = account_owned_stage_command()
        pod["spec"]["containers"][0]["volumeMounts"][0]["mountPath"] = TOKEN_STAGE_ROOT
        return AccountApiProjectionStage(**stage_values), pod

    def test_exact_stage_command_can_schedule_before_trust_exists(self):
        stage, pod = self.staged_objects()
        del pod["metadata"]["uid"]
        self.assertEqual(verify_account_api_projection_stage([pod], stage=stage), ("account-fixture", "api-token"))
        container = pod["spec"]["containers"][0]
        for name, invalid in (("command", ["/bin/bash", "-c", "exit 0"]), ("args", ["other"])):
            with self.subTest(name=name):
                changed = deepcopy(pod)
                changed["spec"]["containers"][0] = {**container, name: invalid}
                with self.assertRaisesRegex(ValueError, "staging command"):
                    verify_account_api_projection_stage([changed], stage=stage)

    def test_stage_rejects_even_matching_non_account_service_identity(self):
        stage, pod = self.staged_objects()
        del pod["metadata"]["uid"]
        pod["spec"]["serviceAccountName"] = "fixture-account"
        with self.assertRaisesRegex(ValueError, "invalid independent pins"):
            verify_account_api_projection_stage([pod], stage=replace(stage, service_account="fixture-account"))

    def test_stage_requires_the_separate_read_only_token_source(self):
        stage, pod = self.staged_objects()
        del pod["metadata"]["uid"]
        token = pod["spec"]["containers"][0]["volumeMounts"][0]
        for changed in ({"mountPath": TOKEN_ROOT}, {"readOnly": False}):
            with self.subTest(changed=changed):
                original = dict(token)
                token.update(changed)
                with self.assertRaisesRegex(ValueError, "not exclusive"):
                    verify_account_api_projection_stage([pod], stage=stage)
                token.update(original)

    def test_stage_cannot_use_default_mandatory_trust_exception(self):
        _, pod = self.staged_objects()
        with self.assertRaisesRegex(ValueError, "unexpected trust projection"):
            self.check([pod])

    def test_staged_live_projection_requires_immutable_and_effective_trust(self):
        _, pod = self.staged_objects()
        self.assertEqual(
            verify_staged_account_api_projection(
                [pod],
                self.trust,
                pin=self.pin,
                effective_trust_sha256=dict(self.pin.trust_sha256),
            ),
            ("pod-uid", "api-token"),
        )
        for trust in (
            None,
            {**self.trust, "immutable": False},
            {**self.trust, "metadata": {**self.trust["metadata"], "uid": "replacement"}},
        ):
            with self.subTest(trust=trust), self.assertRaisesRegex(ValueError, "immutable trust"):
                verify_staged_account_api_projection(
                    [pod],
                    trust,
                    pin=self.pin,
                    effective_trust_sha256=self.pin.trust_sha256,
                )
        for effective in ({}, {**self.pin.trust_sha256, "validator-inventory.json": "0" * 64}):
            with self.subTest(effective=effective), self.assertRaisesRegex(ValueError, "effective trust"):
                verify_staged_account_api_projection(
                    [pod],
                    self.trust,
                    pin=self.pin,
                    effective_trust_sha256=effective,
                )

    def test_incomplete_readback_keeps_default_closed(self):
        with self.assertRaisesRegex(ValueError, "not observed"):
            self.check([])
        with self.assertRaisesRegex(ValueError, "implicit API token"):
            self.pod["spec"]["automountServiceAccountToken"] = True
            self.check()

    def test_identity_mount_and_trust_must_match_owner_pins(self):
        changed = deepcopy(self.pod)
        changed["spec"]["serviceAccountName"] = "default"
        with self.assertRaisesRegex(ValueError, "service identity"):
            self.check([changed])
        changed = deepcopy(self.pod)
        changed["spec"]["containers"][0]["volumeMounts"][0]["readOnly"] = False
        with self.assertRaisesRegex(ValueError, "not exclusive"):
            self.check([changed])
        self.trust["data"]["serving-ca.pem"] = "changed fixture"
        with self.assertRaisesRegex(ValueError, "immutable trust"):
            self.check()

    def test_token_projection_must_match_all_pins(self):
        for key, value in (("path", "other"), ("audience", "other"), ("expirationSeconds", 601)):
            with self.subTest(key=key):
                changed = deepcopy(self.pod)
                changed["spec"]["volumes"][0]["projected"]["sources"][0]["serviceAccountToken"][key] = value
                with self.assertRaisesRegex(ValueError, "unexpected API token projection"):
                    self.check([changed])

    def test_account_requires_isolated_process_namespace(self):
        self.pod["spec"]["shareProcessNamespace"] = True
        with self.assertRaisesRegex(ValueError, "wrong or ambiguous Account"):
            self.check()

    def test_additional_fixture_container_must_not_share_api_projection(self):
        self.pod["spec"]["initContainers"] = [
            {
                "name": "setup",
                "volumeMounts": [{"name": "api-token", "mountPath": "/tmp", "readOnly": True}],
            }
        ]
        with self.assertRaisesRegex(ValueError, "wrong or ambiguous Account"):
            self.check()


if __name__ == "__main__":
    unittest.main()
