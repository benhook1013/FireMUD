"""Check installed catalogue staging order without importing either launcher."""

import ast
import unittest
from pathlib import Path

SMOKE = Path(__file__).resolve().parents[1] / "hosted" / "account-bootstrap" / "installed-smoke"


def source(name):
    return ast.parse((SMOKE / name).read_text(encoding="utf-8"))


def function(tree, name):
    (result,) = (
        node for node in tree.body
        if isinstance(node, ast.FunctionDef) and node.name == name
    )
    return result


def statement_index(body, predicate):
    (index,) = (i for i, statement in enumerate(body) if predicate(statement))
    return index


def has_call(statement, name, arg=None):
    return any(
        isinstance(node, ast.Call)
        and isinstance(node.func, ast.Name)
        and node.func.id == name
        and (arg is None or any(
            isinstance(value, ast.Constant) and value.value == arg
            for argument in node.args for value in ast.walk(argument)
        ))
        for node in ast.walk(statement)
    )


class InstalledCatalogueModeOrderTest(unittest.TestCase):
    def test_staged_catalogue_mode_precedes_startup_marker_release(self):
        launcher = function(source("run_installed_smoke.py"), "qualify_installed_smoke")
        (runner_owned,) = (statement for statement in launcher.body if isinstance(statement, ast.With))
        qualify = statement_index(runner_owned.body, lambda stmt: has_call(stmt, "stage_script", "qualify"))
        release = statement_index(runner_owned.body, lambda stmt: has_call(stmt, "stage_script", "release-game-session"))
        self.assertLess(qualify, release)

        receiver = source("kind_smoke_receivers.py")
        for mode, expected_callback in (
            ("qualify", "qualify_lineages"), ("release-game-session", "release_game_session"),
        ):
            (branch,) = (
                node for node in ast.walk(receiver)
                if isinstance(node, ast.If)
                and ast.unparse(node.test) == f"sys.argv[3] == {mode!r}"
            )
            statement_index(branch.body, lambda stmt, expected_callback=expected_callback: has_call(stmt, expected_callback))

        qualify = function(receiver, "qualify_lineages")
        restore = statement_index(qualify.body, lambda stmt: has_call(stmt, "run", "00700"))
        durable_mode = statement_index(
            qualify.body,
            lambda stmt: isinstance(stmt, ast.Assert) and ast.unparse(stmt.test)
            == "private.split(':')[4:] == ['700', 'directory']",
        )
        same_mount = statement_index(
            qualify.body,
            lambda stmt: isinstance(stmt, ast.Assert)
            and ast.unparse(stmt.test) == "private == run(pod_prefix + stat + [catalog_mount]).strip()",
        )
        self.assertLess(restore, same_mount)
        self.assertLess(same_mount, durable_mode)

        release = function(receiver, "release_game_session")
        marker = statement_index(release.body, lambda stmt: ast.unparse(stmt) == "print(apply(marker), end='')")
        observe = statement_index(release.body, lambda stmt: has_call(stmt, "observe_game_session_start"))
        self.assertLess(marker, observe)


if __name__ == "__main__":
    unittest.main()
