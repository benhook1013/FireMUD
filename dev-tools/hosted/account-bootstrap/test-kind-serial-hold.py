import socket
import unittest
from contextlib import nullcontext
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from kind_installation_hold import private_hold_socket
from kind_serial_hold import TerminalHoldUnavailable, _serve_serial, serve_bound_until_terminal


class Listener:
    def __init__(self, *connections):
        self.connections = iter(connections)

    def settimeout(self, value):
        self.timeout = value

    def accept(self):
        try:
            return next(self.connections), None
        except StopIteration:
            raise TimeoutError from None


class Hold:
    def __init__(self):
        self.scopes = []

    def serve(self, connection, *, idle_seconds):
        self.scopes.append(connection.enter_result)


class SerialHoldTest(unittest.TestCase):
    def test_two_legitimate_scopes_then_exact_terminal(self):
        hold = Hold()
        exact = ("op", "digest", "committed")
        reads = iter((None, None, exact))
        self.assertEqual(
            _serve_serial(
                Listener(nullcontext("register"), nullcontext("launch")),
                hold,
                "op",
                "digest",
                lambda: next(reads),
                3,
                1,
            ),
            exact,
        )
        self.assertEqual(hold.scopes, ["register", "launch"])

    def test_uses_the_open_listener_after_the_owner_seals_its_inode(self):
        exact = ("op", "digest", "committed")
        with TemporaryDirectory() as directory:
            path = Path(directory) / "installation.sock"
            with private_hold_socket(path) as listener:
                sealed_inode = path.lstat().st_ino

                outcomes = iter((None, exact))

                def verify_terminal():
                    self.assertEqual(path.lstat().st_ino, sealed_inode)
                    return next(outcomes)

                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as receiver:
                    receiver.connect(str(path))
                    hold = Hold()
                    with patch.object(hold, "serve") as served:
                        self.assertEqual(
                            serve_bound_until_terminal(
                                listener,
                                hold,
                                operation_id="op",
                                digest="digest",
                                verify_terminal=verify_terminal,
                            ),
                            exact,
                        )
                        served.assert_called_once()
                self.assertEqual(path.lstat().st_ino, sealed_inode)
            self.assertFalse(path.exists())

    def test_no_or_wrong_terminal_never_returns_cleanup_evidence(self):
        for invalid in (False, ("other", "digest", "committed"), ("op", "digest", "open")):
            with self.subTest(invalid=invalid), self.assertRaises(TerminalHoldUnavailable):
                _serve_serial(Listener(), Hold(), "op", "digest", lambda value=invalid: value, 3, 1)
        with (
            patch("kind_serial_hold.time.monotonic", side_effect=[0, 0, 0, 4]),
            self.assertRaises(TerminalHoldUnavailable),
        ):
            _serve_serial(Listener(), Hold(), "op", "digest", lambda: None, 3, 1)


if __name__ == "__main__":
    unittest.main()
