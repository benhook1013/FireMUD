#!/usr/bin/env python3
"""Exercise offline kind application hold and cleanup transitions."""

import json
import unittest

from kind_application_owner import KindApplicationOwner, KindApplicationOwnerUnavailable

RUN_ID = "run-1"
INSTALLATION_DIGEST = "sha256:" + "a" * 64
OTHER_DIGEST = "sha256:" + "b" * 64
OPERATION_ID = "launch-1"


class KindApplicationOwnerTest(unittest.TestCase):
    def setUp(self):
        self.owner = KindApplicationOwner(RUN_ID, INSTALLATION_DIGEST)

    def test_cleanup_before_acquire_and_unbound_terminal_are_refused(self):
        with self.assertRaises(KindApplicationOwnerUnavailable):
            self.owner.cleanup(INSTALLATION_DIGEST)
        with self.assertRaises(KindApplicationOwnerUnavailable):
            self.owner.record_terminal(OPERATION_ID, INSTALLATION_DIGEST, "aborted")
        with self.assertRaises(KindApplicationOwnerUnavailable):
            self.owner.disconnect(OPERATION_ID)

    def test_exact_commit_and_abort_each_allow_one_cleanup_instruction(self):
        for outcome in ("committed", "aborted"):
            with self.subTest(outcome=outcome):
                owner = KindApplicationOwner(RUN_ID, INSTALLATION_DIGEST)
                owner.acquire(OPERATION_ID)
                owner.record_terminal(OPERATION_ID, INSTALLATION_DIGEST, outcome)
                owner.record_terminal(OPERATION_ID, INSTALLATION_DIGEST, outcome)
                with self.assertRaises(KindApplicationOwnerUnavailable):
                    owner.acquire("another-operation")
                with self.assertRaises(KindApplicationOwnerUnavailable):
                    owner.cleanup(OTHER_DIGEST)
                instruction = owner.cleanup(INSTALLATION_DIGEST)
                self.assertEqual(
                    json.loads(json.dumps(instruction)),
                    {
                        "action": "cleanup",
                        "runId": RUN_ID,
                        "installationDigest": INSTALLATION_DIGEST,
                        "operationId": OPERATION_ID,
                        "outcome": outcome,
                    },
                )
                with self.assertRaises(KindApplicationOwnerUnavailable):
                    owner.cleanup(INSTALLATION_DIGEST)
                with self.assertRaises(KindApplicationOwnerUnavailable):
                    owner.acquire(OPERATION_ID)

    def test_disconnect_retains_hold_until_exact_commit_or_positive_abort(self):
        for outcome, conflicting_outcome in (("committed", "aborted"), ("aborted", "committed")):
            with self.subTest(outcome=outcome):
                owner = KindApplicationOwner(RUN_ID, INSTALLATION_DIGEST)
                owner.acquire(OPERATION_ID)
                with self.assertRaises(KindApplicationOwnerUnavailable):
                    owner.disconnect("another-operation")
                owner.disconnect(OPERATION_ID)
                owner.disconnect(OPERATION_ID)
                for operation_id in (OPERATION_ID, "another-operation"):
                    with self.assertRaises(KindApplicationOwnerUnavailable):
                        owner.acquire(operation_id)
                for evidence in (
                    ("another-operation", INSTALLATION_DIGEST, outcome),
                    (OPERATION_ID, OTHER_DIGEST, outcome),
                    (OPERATION_ID, INSTALLATION_DIGEST, "absent"),
                ):
                    with self.assertRaises(KindApplicationOwnerUnavailable):
                        owner.record_terminal(*evidence)
                    with self.assertRaises(KindApplicationOwnerUnavailable):
                        owner.cleanup(INSTALLATION_DIGEST)
                owner.record_terminal(OPERATION_ID, INSTALLATION_DIGEST, outcome)
                with self.assertRaises(KindApplicationOwnerUnavailable):
                    owner.record_terminal(OPERATION_ID, INSTALLATION_DIGEST, conflicting_outcome)
                self.assertEqual(owner.cleanup(INSTALLATION_DIGEST)["outcome"], outcome)


if __name__ == "__main__":
    unittest.main()
