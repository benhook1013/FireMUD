import json
import os
import re
import stat
import sys
from pathlib import Path

LIMIT = 32768
DIRECTORY = Path("services/tcp-proxy-service")
FILENAME = re.compile(r"hs_err_pid[1-9][0-9]{0,9}\.log", re.ASCII)
VERSION = re.compile(
    rb"^# JRE version: OpenJDK Runtime Environment(?: Temurin-[0-9.+]{1,35})? "
    rb"\(([0-9]{1,3}(?:\.[0-9]{1,4}){0,3}\+[0-9]{1,5})\)(?: |$)",
    re.MULTILINE,
)
FRAME = re.compile(
    rb"^# Problematic frame:\n# ([CV])  \[((?:libc|libjvm|libpthread|libnet|libnio)"
    rb"\.so(?:\.[0-9]{1,3})?)(?:\+0x[0-9a-fA-F]{1,16})?\]"
    rb"(?:[ \t]+([\x20-\x7e\t]{1,256}))?[ \t]*$",
    re.MULTILINE,
)
SYMBOL = re.compile(rb"([A-Za-z_.$][A-Za-z0-9_.$]{0,95})(?:\+0x[0-9a-fA-F]{1,16})?")
NATIVE_SYMBOLS = frozenset(
    (b"malloc", b"free", b"realloc", b"calloc", b"pthread_join",
     b"pthread_mutex_lock", b"pthread_mutex_unlock")
)
THREAD = re.compile(
    rb'^Current thread \([^\n]{1,64}\):[ \t]+JavaThread "'
    rb'(Gradle Test Executor [0-9]{1,4}|Test worker|'
    rb'Common-Cleaner|Reference Handler|Finalizer|Signal Dispatcher|DestroyJavaVM|'
    rb'SpringApplicationShutdownHook)"(?:[ \t]+daemon)?[ \t]+\[(_thread_in_native|_thread_in_Java|'
    rb'_thread_in_vm|_thread_blocked)(?=[,\]])',
    re.MULTILINE,
)


def summarize(header):
    matches = [pattern.findall(header) for pattern in (VERSION, FRAME, THREAD)]
    if not all(len(values) == 1 for values in matches):
        return None
    (version,), ((kind, library, tail),), ((name, state),) = matches
    if kind == b"V" and library.split(b".so", 1)[0] != b"libjvm":
        return None
    result = {
        "jre_version": version.decode(),
        "native_library": library.decode(),
        "thread_name": name.decode(),
        "thread_state": state.decode(),
    }
    tail = tail.strip(b" \t")
    symbol = SYMBOL.fullmatch(tail)
    # HotSpot VM labels can be demangled. Keep the known library but never
    # retain that free-form label. Preserve the ordinary C-frame grammar.
    if tail and symbol is None and kind != b"V":
        return None
    if symbol and symbol[1] in NATIVE_SYMBOLS:
        result["native_symbol"] = symbol[1].decode()
    return result


def main():
    with os.scandir(DIRECTORY) as entries:
        matches = []
        for entry in entries:
            if FILENAME.fullmatch(entry.name):
                matches.append(entry.name)
                if len(matches) != 1:
                    return
    if not matches:
        return
    fd = os.open(DIRECTORY / matches[0], os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as f:
        info = os.fstat(f.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            return
        if info.st_mtime_ns < int(sys.argv[1]):
            return
        # Inspect only the header and Java-thread preamble, not memory or process sections.
        lines = []
        left = LIMIT
        while left:
            line = f.readline(left)
            if not line or not line.endswith(b"\n"):
                break
            if line.startswith(
                (
                    b"Stack:",
                    b"Native frames:",
                    b"Java frames:",
                    b"Registers:",
                    b"siginfo:",
                    b"---------------  P R O C E S S",
                )
            ):
                break
            lines.append(line)
            left -= len(line)
    result = summarize(b"".join(lines))
    if result is None:
        return
    out = DIRECTORY / "build/reports/tests"
    if not out.is_dir() or out.resolve() != out.absolute():
        return
    with (out / "tcp-jvm-crash-summary.json").open("x", encoding="ascii") as f:
        json.dump(result, f, sort_keys=True)
        f.write("\n")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError):
        pass  # Missing or unreadable diagnostics must not change the original result.
