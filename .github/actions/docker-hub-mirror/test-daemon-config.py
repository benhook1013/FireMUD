"""Regression checks for preserved config, idempotence and live verification."""
import json
from pathlib import Path
import subprocess
import sys
import unittest

MIRROR = "https://mirror.gcr.io"
SCRIPT = Path(__file__).with_name("merge-daemon-config.py")


def run(data, *args):
    return subprocess.run(
        [sys.executable, SCRIPT, *args], input=data, text=True, capture_output=True, check=False
    )


class MirrorTests(unittest.TestCase):
    def test_preserve_config_and_priority(self):
        config = {"tlsverify": True, "registry-mirrors": ["https://existing.invalid"]}
        expected = {**config, "registry-mirrors": [*config["registry-mirrors"], MIRROR]}
        result = run(json.dumps(config))
        self.assertEqual(result.returncode, 0)
        self.assertEqual(json.loads(result.stdout), expected)

    def test_missing_config_keys(self):
        self.assertEqual(json.loads(run("{}").stdout), {"registry-mirrors": [MIRROR]})

    def test_idempotence(self):
        data = f'{{ "registry-mirrors": ["{MIRROR}/"] }}'
        self.assertEqual(run(data).stdout, data)

    def test_malformed_fail_closed(self):
        for data in ("{", "[]", '{"registry-mirrors":"private-text"}', '{"registry-mirrors":[null]}'):
            result = run(data)
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stdout, "")
            self.assertNotIn("private-text", result.stderr)

    def test_active_exact_https_origin(self):
        for items, code in (([MIRROR + "/"], 0), ([], 1), (None, 1), ([MIRROR + ".invalid"], 1)):
            self.assertEqual(run(json.dumps(items), "--check-active").returncode, code)


if __name__ == "__main__":
    unittest.main()
