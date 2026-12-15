import unittest

from kind_shared_backing import declarations, verify


class SharedBackingTest(unittest.TestCase):
    def setUp(self):
        pairs = declarations("fixture-one", "kind-node")
        self.pvs, self.claims = map(list, zip(*pairs))
        for n, (pv, claim) in enumerate(pairs):
            pv["metadata"]["uid"] = f"pv-{n}"
            claim["metadata"]["uid"] = f"claim-{n}"
            pv["spec"]["claimRef"]["uid"] = claim["metadata"]["uid"]
            for entry in (pv, claim):
                entry["status"] = {"phase": "Bound"}

    def proof(self, reader=lambda path: ("node-1", path)):
        return verify("fixture-one", "kind-node", "node-1", self.pvs, self.claims, reader)

    def test_exact_distinct_prebound_claims(self):
        self.assertEqual(len(self.proof()), 3)

    def test_refuses_unowned_or_shared_directory(self):
        for reader in (lambda path: ("other", path), lambda path: ("node-1", "same")):
            with self.assertRaises(ValueError):
                self.proof(reader)

    def test_refuses_different_claim_or_location(self):
        self.pvs[0]["spec"]["claimRef"]["uid"] = self.claims[1]["metadata"]["uid"]
        with self.assertRaises(ValueError):
            self.proof()
        self.pvs[0]["spec"]["claimRef"]["uid"] = self.claims[0]["metadata"]["uid"]
        self.pvs[0]["spec"]["local"]["path"] = "/unowned"
        with self.assertRaises(ValueError):
            self.proof()


if __name__ == "__main__":
    unittest.main()
