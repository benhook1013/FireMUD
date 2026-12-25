#!/usr/bin/env python3
"""Check the read order of the installed initial Account attestor."""

import importlib
import sys
import unittest
from pathlib import Path
from threading import Barrier, Event
from unittest.mock import Mock, patch


class InitialAccountBarrierAttestorTest(unittest.TestCase):
    def test_initial_account_owner_reads_overlap_between_local_check_and_sql_rereads(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            module = importlib.import_module("kind_initial_account_barrier_attestor")

        exact_binding = {name: name for name in module._BINDING_FIELDS}
        private_key = Mock()
        private_key.sign.return_value = b"fixed test signature"
        local = Mock()
        attestor = module.InstalledInitialAccountAttestor(
            Mock(), {}, private_key, "key", lambda: exact_binding, lambda: None, Mock(),
            require_local_current=local,
        )
        owner_reads = Barrier(3)
        custody_calls = iter((owner_reads,))
        owner = {"originalRequestId": "request", "accountId": "account"}
        target = {"tenantGameplayTag": "tenant", "playableStateNamespaceId": "namespace"}
        original_owner = Mock(return_value=(owner, target))

        def custody():
            local.assert_called_once()
            original_owner.assert_called_once()
            next(custody_calls).wait(2)

        def deployment():
            original_owner.assert_called_once()
            owner_reads.wait(2)
            return exact_binding

        def permissions(*identity):
            original_owner.assert_called_once()
            self.assertEqual(identity, ("tenant", "account", "namespace"))
            owner_reads.wait(2)

        attestor.require_current = custody
        attestor.read_current_binding = deployment
        attestor.require_initial_account_access = permissions
        now = module._now_millis()
        challenge = {
            **exact_binding, "schema": module._REQUEST, "owner": owner, "target": target,
            "observationNonce": "a" * 43, "observationIssuedAtEpochMillis": now,
            "observationExpiresAtEpochMillis": now + 10_000,
        }
        with patch.object(module, "read_original_initial_account_context", original_owner):
            attestor._reply(challenge, Event(), lambda phase: None)
        self.assertEqual(original_owner.call_count, 2)
        private_key.sign.assert_called_once()
        self.assertEqual(attestor.original_request_id, "request")
        self.assertEqual(list(custody_calls), [])


if __name__ == "__main__":
    unittest.main()
