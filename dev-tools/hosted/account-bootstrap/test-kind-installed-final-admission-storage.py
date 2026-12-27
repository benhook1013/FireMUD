#!/usr/bin/env python3
"""Check the storage grants of the installed admission owners."""

import importlib
import re
import sys
import unittest
from pathlib import Path
from unittest.mock import Mock, patch


class InstalledFinalAdmissionStorageTest(unittest.TestCase):
    def test_ordinary_issuer_open_does_not_grant_bootstrap_or_cutoff_writes(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            storage = importlib.import_module("kind_installed_final_admission_storage")
        with patch.object(storage, "provision_pinned_game_session_storage") as provision:
            storage.provision_final_admission_storage(Mock())

        grants = provision.call_args.kwargs
        prefix = "game_session_canonical_"
        initializer = prefix + "issuer_admission_initializer"
        receipt = prefix + "issuer_admission_initializer_receipt"
        control = prefix + "issuer_admission_control"
        self.assertIn(initializer, grants["table_select"])
        self.assertIn(receipt, grants["table_select"])
        self.assertEqual(grants["column_grants"]["UPDATE"][initializer], ("initialization_state",))
        self.assertEqual(grants["column_grants"]["UPDATE"][receipt], ("operation_id",))
        self.assertEqual(grants["column_grants"]["UPDATE"][control], ("issuer_id",))
        counter = "game_session_canonical_issuer_binding_local_ack_gen_counter"
        self.assertEqual(
            grants["column_grants"]["SELECT"][counter],
            ("issuer_id", "last_issued_binding_local_acknowledgement_generation"),
        )
        self.assertNotIn(counter, grants["table_select"])
        issuer_inserts = {
            table for table in grants["column_grants"]["INSERT"]
            if table.startswith(prefix + "issuer_")
        }
        self.assertEqual(issuer_inserts, {initializer, receipt})
        cutoff = prefix + "issuer_admission_cutoff_target"
        self.assertNotIn(cutoff, grants["table_select"])
        self.assertFalse(any(cutoff in tables for tables in grants["column_grants"].values()))

    def test_region_bridge_acknowledgement_may_update_every_column_it_sets(self):
        repository = (
            Path(__file__).resolve().parents[3]
            / "services/game-session-service/src/main/java/net/firedevops/firemud/gamesession/repository"
            / "CanonicalGameplayBindingInventoryRepository.java"
        ).read_text(encoding="utf-8")
        statements = [
            assignments for assignments in re.findall(
                r'"UPDATE "\s*\+ REGION_OBLIGATION\s*\+ " SET (.*?) WHERE ', repository, re.DOTALL)
            if "'ACKNOWLEDGED'" in assignments
        ]
        self.assertEqual(len(statements), 1)
        updated = set(re.findall(r"\b([a-z_]+) = ", statements[0]))
        self.assertIn("redis_readback_digest", updated)
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            storage = importlib.import_module("kind_installed_final_admission_storage")
        with patch.object(storage, "provision_pinned_game_session_storage") as provision:
            storage.provision_final_admission_storage(Mock())
        granted = provision.call_args.kwargs["column_grants"]["UPDATE"]
        self.assertLessEqual(updated, set(granted["game_session_canonical_binding_region_bridge_obligation"]))

    def test_both_admission_owners_read_only_the_fence_columns_of_the_fixture_completion(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        completion = "game_session_run_owned_fixture_runtime_completion"
        migration = (
            Path(__file__).resolve().parents[3]
            / "services/game-session-service/src/main/resources/db/migration"
            / "V1073__run_owned_fixture_binding_runtime_fence.sql"
        ).read_text(encoding="utf-8")
        compared = set(re.findall(r"\bcompletion\.([a-z_]+)", migration))
        self.assertTrue(compared)
        for module, provision_name in (
            ("kind_installed_original_new_storage", "provision_original_new_storage"),
            ("kind_installed_final_admission_storage", "provision_final_admission_storage"),
        ):
            with self.subTest(module=module):
                with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
                    storage = importlib.import_module(module)
                with patch.object(storage, "provision_pinned_game_session_storage") as provision:
                    getattr(storage, provision_name)(Mock())
                grants = provision.call_args.kwargs
                columns = grants["column_grants"]
                self.assertEqual(set(columns["SELECT"][completion]), compared)
                self.assertNotIn(completion, grants["table_select"])
                self.assertNotIn(completion, columns["INSERT"])
                self.assertNotIn(completion, columns["UPDATE"])

    def test_both_admission_owners_read_what_marks_an_attempt_as_ended(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        migrations = (
            Path(__file__).resolve().parents[3] / "services/game-session-service/src/main/resources/db/migration"
        )
        sql = "".join(
            (migrations / name).read_text(encoding="utf-8")
            for name in ("V1091__original_new_admitted_teardown.sql", "V1092__settle_expired_gameplay_admission.sql")
        )
        for module, provision_name in (
            ("kind_installed_original_new_storage", "provision_original_new_storage"),
            ("kind_installed_final_admission_storage", "provision_final_admission_storage"),
        ):
            with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
                storage = importlib.import_module(module)
            with patch.object(storage, "provision_pinned_game_session_storage") as provision:
                getattr(storage, provision_name)(Mock())
            columns = provision.call_args.kwargs["column_grants"]
            for table in (
                "game_session_original_new_admitted_logout_intent",
                "game_session_original_new_admitted_teardown",
                "game_session_expired_admission_settlement",
            ):
                with self.subTest(module=module, table=table):
                    aliases = set(re.findall(rf"\b(?:FROM|JOIN) {table} ([a-z]+)\b", sql))
                    compared = set(re.findall(rf"\b(?:{'|'.join(aliases)})\.([a-z_]+)", sql))
                    self.assertTrue(compared)
                    self.assertLessEqual(compared, set(columns["SELECT"][table]))
                    self.assertNotIn(table, columns["INSERT"])
                    self.assertNotIn(table, columns["UPDATE"])


if __name__ == "__main__":
    unittest.main()
