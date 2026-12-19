"""Synthetic header checks for the TCP test JVM crash report allowlist."""

import importlib.util
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[2] / ".github/scripts/summarize-tcp-test-jvm-crash.py"
SPEC = importlib.util.spec_from_file_location("tcp_jvm_crash_summary", SCRIPT)
assert SPEC is not None and SPEC.loader is not None
SUMMARY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SUMMARY)


def header(name):
    return (
        b"# JRE version: OpenJDK Runtime Environment Temurin-25.0.1+8 (25.0.1+8)\n"
        b"# Problematic frame:\n# C  [libc.so.6+0x12]  free+0x4\n"
        b'Current thread (0xABC): JavaThread "' + name + b'" [_thread_in_native, id=8]\n'
    )


class CrashThreadTests(unittest.TestCase):
    def test_current_gradle_worker_name(self):
        self.assertEqual(
            SUMMARY.summarize(header(b"Test worker")),
            {
                "jre_version": "25.0.1+8",
                "native_library": "libc.so.6",
                "native_symbol": "free",
                "thread_name": "Test worker",
                "thread_state": "_thread_in_native",
            },
        )

    def test_existing_gradle_executor_name(self):
        self.assertEqual(
            SUMMARY.summarize(header(b"Gradle Test Executor 3"))["thread_name"],
            "Gradle Test Executor 3",
        )

    def test_hotspot_vm_frame_retains_only_known_library(self):
        sample = header(b"Test worker").replace(
            b"# C  [libc.so.6+0x12]  free+0x4", b"# V  [libjvm.so+0x12]"
        )
        result = SUMMARY.summarize(sample)
        self.assertEqual(result["native_library"], "libjvm.so")
        self.assertNotIn("native_symbol", result)
        self.assertIsNone(SUMMARY.summarize(sample.replace(b"libjvm.so", b"libc.so.6")))

    def test_demangled_hotspot_label_is_not_emitted(self):
        sample = header(b"Test worker").replace(
            b"# C  [libc.so.6+0x12]  free+0x4",
            b"# V  [libjvm.so+0x12]  Fixture::label()+0x4",
        )
        result = SUMMARY.summarize(sample)
        self.assertEqual(result["native_library"], "libjvm.so")
        self.assertNotIn("native_symbol", result)
        self.assertIsNone(SUMMARY.summarize(sample.replace(b"libjvm.so", b"other.so")))

    def test_unlisted_symbol_is_never_emitted(self):
        sample = header(b"Test worker").replace(b" free+0x4", b" cfree+0x4")
        result = SUMMARY.summarize(sample)
        self.assertEqual(result["native_library"], "libc.so.6")
        self.assertNotIn("native_symbol", result)
        self.assertIsNone(SUMMARY.summarize(sample.replace(b"libc.so.6", b"other.so.1")))

    def test_worker_prefix_does_not_allow_arbitrary_names(self):
        for name in (b"Test worker private", b"Test Worker", b"custom-test-thread"):
            with self.subTest(name=name):
                self.assertIsNone(SUMMARY.summarize(header(name)))
