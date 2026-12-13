import contextlib
import copy
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT_PATH = ROOT / "dev-tools/validation/slow_service_ci_test_partition.py"
SPEC = importlib.util.spec_from_file_location("slow_service_ci_test_partition", SCRIPT_PATH)
PARTITION = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PARTITION)

SOURCE_SHA = "a" * 40
PR_HEAD_SHA = "b" * 40
PR_BASE_SHA = "c" * 40
RUN_ID = "70"
START = "2026-10-30T01:00:00Z"
MIDDLE = "2026-10-30T02:00:00Z"
END = "2026-10-30T03:00:00Z"


def make_plan(module="account-service", run_attempt="2"):
    plan = {
        "schema_version": 1,
        "module": module,
        "source_revision": SOURCE_SHA,
        "run_id": RUN_ID,
        "run_attempt": str(run_attempt),
        "partition_count": PARTITION.PARTITION_COUNTS[module],
        "tasks": {
            "test": {
                "class_universe": [
                    "net.example.KnownOneTest",
                    "net.example.KnownTwoTest",
                ],
                "assignments": {
                    "net.example.KnownOneTest": 1,
                    "net.example.KnownTwoTest": 2,
                },
                "expected_test_classes": [
                    "net.example.KnownOneTest",
                    "net.example.KnownTwoTest",
                ],
            }
        },
    }

    for partition in range(3, PARTITION.PARTITION_COUNTS[module] + 1):
        name = f"net.example.Known{partition}Test"
        plan["tasks"]["test"]["class_universe"].append(name)
        plan["tasks"]["test"]["expected_test_classes"].append(name)
        plan["tasks"]["test"]["assignments"][name] = partition
    return plan


def job(module, partition, attempt, conclusion="success", start=START, finish=MIDDLE, run_id=70, source=SOURCE_SHA):
    return {
        "id": attempt * 100 + partition,
        "run_id": run_id,
        "head_sha": source,
        "run_attempt": attempt,
        "name": f"Build and Test ({module} / {partition})",
        "status": "completed",
        "conclusion": conclusion,
        "started_at": start,
        "completed_at": finish,
    }


def artifact(
    module,
    partition,
    attempt,
    artifact_id,
    created=MIDDLE,
    run_id=70,
    source=SOURCE_SHA,
    native_head=None,
):
    name = (
        f"slow-service-ci-partition-{run_id}-{source}-attempt-{attempt}-"
        f"{module}-partition-{partition}"
    )
    return {
        "id": artifact_id,
        "name": name,
        "expired": False,
        "size_in_bytes": 1024,
        "created_at": created,
        "workflow_run": {"id": run_id, "head_sha": native_head or source},
    }


def classfile_bytes(internal_name):
    def u2(value):
        return value.to_bytes(2, "big")

    def utf8(value):
        encoded = value.encode("utf-8")
        return b"\x01" + u2(len(encoded)) + encoded

    constant_pool = (
        b"\x07\x00\x02"
        + utf8(internal_name)
        + b"\x07\x00\x04"
        + utf8("java/lang/Object")
    )
    return (
        b"\xca\xfe\xba\xbe"
        + u2(0)
        + u2(61)
        + u2(5)
        + constant_pool
        + u2(0x0021)
        + u2(1)
        + u2(3)
        + u2(0)
        + u2(0)
        + u2(0)
        + u2(0)
    )


MAIN_CLASS_BYTES = {
    "net/example/MeasuredService.class": classfile_bytes("net/example/MeasuredService"),
    "net/example/MeasuredService$Nested.class": classfile_bytes(
        "net/example/MeasuredService$Nested"
    ),
}


def make_provenance(
    module="account-service",
    *,
    native_head=SOURCE_SHA,
    tested_source=SOURCE_SHA,
    event_name="pull_request",
    api_pull_requests=None,
):
    if event_name == "pull_request":
        pull_request = {
            "number": 42,
            "base_sha": PR_BASE_SHA,
            "head_sha": native_head,
        }
        display_title = (
            f"CI — Validation pr-42 base-{PR_BASE_SHA} head-{native_head}"
        )
        associations = [] if api_pull_requests is None else api_pull_requests
    else:
        pull_request = None
        display_title = "CI — Validation develop"
        associations = []
    provenance = {
        "run": {
            "id": 70,
            "head_sha": native_head,
            "tested_source_sha": tested_source,
            "run_attempt": 2,
            "path": ".github/workflows/ci.yml",
            "name": "CI — Validation",
            "event": event_name,
            "event_name": event_name,
            "pull_request": pull_request,
            "api_pull_requests": associations,
            "display_title": display_title,
            "repository": "example/firemud",
        },
        "attempts": [
            {
                "attempt": 1,
                "total_count": 2,
                "jobs": [
                    job(module, 1, 1, source=native_head),
                    job(module, 2, 1, source=native_head),
                ],
            },
            {
                "attempt": 2,
                "total_count": 2,
                "jobs": [
                    job(module, 1, 2, start=START, finish=MIDDLE, source=native_head),
                    job(module, 2, 2, start=MIDDLE, finish=END, source=native_head)
                ],
            },
        ],
        "artifacts": {
            "total_count": 3,
            "items": [
                artifact(module, 1, 1, 701, source=tested_source, native_head=native_head),
                artifact(module, 2, 1, 702, source=tested_source, native_head=native_head),
                artifact(
                    module, 2, 2, 703, created=END,
                    source=tested_source, native_head=native_head,
                ),
            ],
        },
    }

    for partition in range(3, PARTITION.PARTITION_COUNTS[module] + 1):
        for snapshot in provenance["attempts"]:
            snapshot["jobs"].append(job(module, partition, snapshot["attempt"], source=native_head))
            snapshot["total_count"] += 1
        provenance["artifacts"]["items"].append(
            artifact(module, partition, 1, 700 + partition + 10, source=tested_source, native_head=native_head)
        )
        provenance["artifacts"]["total_count"] += 1
    return provenance


def write_artifact(root, plan, partition, attempt):
    name = (
        f"slow-service-ci-partition-{RUN_ID}-{SOURCE_SHA}-attempt-{attempt}-"
        f"{plan['module']}-partition-{partition}"
    )
    destination = root / name
    partition_dir = (
        destination
        / "slow-service-ci-partition"
        / plan["module"]
        / f"partition-{partition}"
    )
    partition_dir.mkdir(parents=True)
    manifest = PARTITION.partition_manifest({**plan, "run_attempt": str(attempt)}, partition)
    (partition_dir / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
    classes_dir = destination / "classes/java/main"
    for relative_path, contents in MAIN_CLASS_BYTES.items():
        class_file = classes_dir / relative_path
        class_file.parent.mkdir(parents=True, exist_ok=True)
        class_file.write_bytes(contents)
    (partition_dir / "test.txt").write_text(
        "".join(f"{item}\n" for item in manifest["tasks"]["test"]["selected_classes"]),
        encoding="utf-8",
    )
    (destination / "jacoco").mkdir()
    (destination / "jacoco/test.exec").write_bytes(b"execution data")
    report = destination / "reports/jacoco/test/jacocoTestReport.xml"
    report.parent.mkdir(parents=True)
    report.write_text("<report />\n", encoding="utf-8")
    class_name = manifest["tasks"]["test"]["selected_classes"][0]
    junit = destination / "test-results/test/TEST-results.xml"
    junit.parent.mkdir(parents=True)
    junit.write_text(
        f'<testsuite><testcase classname="{class_name}" name="runs" /></testsuite>\n',
        encoding="utf-8",
    )
    return destination


def prepare_aggregate(root, module, provenance):
    input_dir = root / "slow-service-ci-partition-inputs"
    input_dir.mkdir()
    plan = make_plan(module)
    artifacts = {
        partition: write_artifact(
            input_dir, plan, partition,
            provenance["resolved"]["partitions"][str(partition)]["attempt"],
        )
        for partition in PARTITION.partitions_for(module)
    }
    selection_path = root / "selection.json"
    selection_path.write_text(json.dumps(provenance), encoding="utf-8")
    return (
        input_dir,
        selection_path,
        root / "slow-service-ci-verified-classes",
        artifacts,
    )


def write_compiled_class(directory, class_name, access_flags):
    internal_name = class_name.replace(".", "/")

    def utf8_constant(value):
        encoded = value.encode("utf-8")
        return b"\x01" + len(encoded).to_bytes(2, "big") + encoded

    constant_pool = b"".join(
        (
            utf8_constant(internal_name),
            b"\x07\x00\x01",
            utf8_constant("java/lang/Object"),
            b"\x07\x00\x03",
        )
    )
    class_file = directory.joinpath(*class_name.split(".")).with_suffix(".class")
    class_file.parent.mkdir(parents=True, exist_ok=True)
    class_file.write_bytes(
        b"\xca\xfe\xba\xbe"
        + b"\x00\x00\x00\x41"
        + b"\x00\x05"
        + constant_pool
        + access_flags.to_bytes(2, "big")
        + b"\x00\x02\x00\x04\x00\x00\x00\x00\x00\x00\x00\x00"
    )
    return class_file


class SlowServiceCiPartitionTests(unittest.TestCase):
    def test_account_fork_order_uses_overrides_without_changing_shard_membership(self):
        selected = ["AlphaTest", "HeavyTest", "OtherHeavyTest", "SmallTest", "UnmeasuredTest"]
        history = {
            "classes": {
                "AlphaTest": {"weight_seconds": 7},
                "HeavyTest": {"weight_seconds": 1},
                "OtherHeavyTest": {"weight_seconds": 90},
                "SmallTest": {"weight_seconds": 3},
            },
            "fork_weight_overrides_seconds": {"HeavyTest": 100},
            "unknown_class_estimated_weight_seconds": 4,
        }
        order = PARTITION.account_integration_fork_order(selected, history)
        self.assertEqual(order, [
            "HeavyTest", "OtherHeavyTest", "UnmeasuredTest", "AlphaTest", "SmallTest"
        ])
        self.assertCountEqual(order, selected)

    def test_account_scan_roots_keep_selected_outer_and_nested_classes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            classes = root / "compiled"
            classes.mkdir()
            for filename in ("HeavyTest.class", "HeavyTest$Nested.class", "LightTest.class",
                             "Fixture.class", "OtherPartitionTest.class"):
                (classes / filename).write_bytes(filename.encode())
            shard = root / "partition-2"
            shard.mkdir()
            plan = {
                "selected_classes": ["Fixture", "LightTest", "HeavyTest"],
                "expected_test_classes": ["HeavyTest", "LightTest", "OtherPartitionTest"],
            }
            history = {"fork_weight_overrides_seconds": {"HeavyTest": 100}}
            PARTITION.write_account_integration_scan_roots(shard, plan, [classes], history)
            scan = root / "partition-2-integration-scan"
            self.assertEqual(
                sorted(str(p.relative_to(scan)) for p in scan.rglob("*.class")),
                ["000000/HeavyTest.class", "000001/LightTest.class",
                 "000002/Fixture.class", "000002/HeavyTest$Nested.class"],
            )
            self.assertEqual((shard / "integrationTest-fork-order.txt").read_text(),
                             "HeavyTest\nLightTest\n")

    def test_world_all_tasks_compiled_nested_groups_and_new_classes_are_complete(self):
        module = "world-management-service"
        historical = PARTITION.load_historical_plan(module)
        self.assertEqual(historical["partition_count"], 2)
        document = json.loads(PARTITION.PLAN_PATH.read_text())
        self.assertEqual(document["weight_provenance"][module]["artifact_id"], 13604416967)
        self.assertEqual(sum(len(task["classes"]) for task in historical["tasks"].values()), 145)
        self.assertEqual(sum(metric["cases"] for task in historical["tasks"].values()
                             for metric in task["metrics_by_partition"].values()), 1016)
        loads = {p: sum(entry["weight_seconds"] for task in historical["tasks"].values()
                        for entry in task["classes"].values() if entry["partition"] == p)
                 for p in (1, 2)}
        self.assertLess(abs(loads[1] - loads[2]), 0.5)
        self.assertEqual(set(historical["tasks"]), {"test", "integrationTest", "crossServiceTest"})
        with tempfile.TemporaryDirectory() as temporary:
            discovered, flags = {}, {}
            for task in historical["tasks"]:
                directory = Path(temporary) / task
                known = next(iter(historical["tasks"][task]["classes"]))
                for name in (known, known + "$Nested", "net.example.NewWorldTest", "net.example.NewWorldTest$Nested", "net.example.Fixture"):
                    write_compiled_class(directory, name, 0x0021)
                discovered[task] = PARTITION.class_names_from_directories([directory])
                candidates = {name for name in discovered[task] if PARTITION.is_test_class(name)}
                flags[task] = PARTITION.test_class_access_flags_from_directories([directory], candidates)
            plan = PARTITION.build_plan(discovered, SOURCE_SHA, "1", RUN_ID, module,
                                        class_access_flags_by_task=flags)
            repeated = PARTITION.build_plan(dict(reversed(list(discovered.items()))), SOURCE_SHA, "1", RUN_ID, module,
                                            class_access_flags_by_task=flags)
            self.assertEqual(plan, repeated)
            manifests = [PARTITION.partition_manifest(plan, p) for p in (1, 2)]
            PARTITION.validate_partitions(manifests)
            for task, names in discovered.items():
                selected = [set(m["tasks"][task]["selected_classes"]) for m in manifests]
                self.assertEqual(selected[0] | selected[1], names)
                self.assertFalse(selected[0] & selected[1])
                self.assertTrue(all("$" not in name for name in names))
            # Empty selections in an individual task are valid, never a reason to drop that task.
            empty = copy.deepcopy(manifests)
            task = "crossServiceTest"
            for manifest in empty:
                manifest["tasks"][task]["assignments"] = dict.fromkeys(discovered[task], 1)
                manifest["tasks"][task]["selected_classes"] = sorted(discovered[task]) if manifest["partition"] == 1 else []
            PARTITION.validate_partitions(empty)

    def test_world_two_way_provenance_and_aggregate_fail_closed(self):
        module = "world-management-service"
        provenance = make_provenance(module)
        selection = PARTITION.selection_document(provenance, module, RUN_ID, SOURCE_SHA, "2")
        self.assertEqual(set(selection["resolved"]["partitions"]), {"1", "2"})
        self.assertEqual(selection["resolved"]["partitions"]["1"]["attempt"], 1)
        self.assertEqual(selection["resolved"]["partitions"]["2"]["attempt"], 2)
        for conclusion in ("failure", "cancelled", "timed_out"):
            bad = copy.deepcopy(provenance)
            bad["attempts"][-1]["jobs"][1]["conclusion"] = conclusion
            with self.assertRaises(ValueError):
                PARTITION.resolve_effective_artifacts(bad, module, RUN_ID, SOURCE_SHA, "2")
        for mutation in ("missing_job", "missing_artifact", "wrong_source", "wrong_attempt"):
            bad = copy.deepcopy(provenance)
            if mutation == "missing_job":
                for attempt in bad["attempts"]:
                    attempt["jobs"] = attempt["jobs"][:1]
                    attempt["total_count"] = 1
            elif mutation == "missing_artifact":
                bad["artifacts"]["items"].pop()
                bad["artifacts"]["total_count"] -= 1
            elif mutation == "wrong_source":
                bad["run"]["tested_source_sha"] = "f" * 40
            else:
                bad["run"]["run_attempt"] = 3
            with self.subTest(mutation=mutation), self.assertRaises(ValueError):
                PARTITION.resolve_effective_artifacts(bad, module, RUN_ID, SOURCE_SHA, "2")
        for mutation in (None, "missing_manifest", "missing_junit", "missing_exec", "unequal_bytecode"):
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as temporary:
                input_dir, selection_path, verified, artifacts = prepare_aggregate(Path(temporary), module, selection)
                if mutation == "missing_manifest":
                    next(artifacts[2].rglob("manifest.json")).unlink()
                elif mutation == "missing_junit":
                    next(artifacts[2].glob("test-results/test/*.xml")).unlink()
                elif mutation == "missing_exec":
                    (artifacts[2] / "jacoco/test.exec").unlink()
                elif mutation == "unequal_bytecode":
                    next(artifacts[2].glob("classes/java/main/**/*.class")).write_bytes(b"mismatched bytes")
                args = (input_dir, selection_path, verified, module, RUN_ID, SOURCE_SHA, "2")
                if mutation:
                    with self.assertRaises(ValueError):
                        PARTITION.verify_aggregate(*args)
                else:
                    self.assertEqual(PARTITION.verify_aggregate(*args), 2)

    def test_account_plan_uses_service_owned_measured_four_way_split(self):
        module = "account-service"
        historical = PARTITION.load_historical_plan(module)
        plan = json.loads(PARTITION.ACCOUNT_PLAN_PATH.read_text(encoding="utf-8"))
        provenance = plan["weight_provenance"][module]
        self.assertEqual(historical, plan["services"][module])
        self.assertNotIn(module, json.loads(PARTITION.PLAN_PATH.read_text())["services"])
        self.assertEqual(provenance["integration_runs"], [48952137117, 48953426947])
        self.assertEqual(provenance["updated_integration_case_inventory_run"], 48955926319)

        integration = historical["tasks"]["integrationTest"]
        self.assertEqual(historical["partition_count"], 4)
        self.assertEqual({entry["partition"] for entry in integration["classes"].values()},
                         {1, 2, 3, 4})
        self.assertTrue(all(entry["weight_seconds"] > 0 for entry in integration["classes"].values()))
        measured_class = (
            "net.firedevops.firemud.accountservice.repository."
            "AccountGameSessionOriginalNewFinalAdmissionCompositionIntegrationTest"
        )
        self.assertIn(measured_class, integration["classes"])
        self.assertEqual(integration["classes"][measured_class]["weight_seconds"], 678.244)
        self.assertEqual(integration["classes"][measured_class]["partition"], 3)
        repository = "net.firedevops.firemud.accountservice.repository."
        for name, partition, weight in (
            ("AccountGameSessionDefinitiveAbortCompositionIntegrationTest", 1, 300.7075),
            ("AccountGameSessionNeverAdmittedAbortCompositionIntegrationTest", 2, 418.6905),
        ):
            with self.subTest(name=name):
                entry = integration["classes"][repository + name]
                self.assertEqual(entry["partition"], partition)
                self.assertEqual(entry["weight_seconds"], weight)
                self.assertNotIn("weight_is_estimate", entry)
        self.assertEqual(integration["unknown_class_estimated_weight_seconds"], 26.837)
        self.assertEqual(historical["tasks"]["test"]["unknown_class_estimated_weight_seconds"], 0.137)

    def test_historical_assignments_and_new_classes_form_complete_disjoint_plans_for_both_services(self):
        for module, task in (
            ("account-service", "integrationTest"),
            ("game-session-service", "crossServiceTest"),
        ):
            with self.subTest(module=module):
                historical = PARTITION.load_historical_plan(module)
                known_class, known_entry = next(
                    iter(historical["tasks"][task]["classes"].items())
                )
                discovered = {
                    task: {
                        known_class,
                        "net.example.NewDiscoveredTest",
                        "net.example.NewFixtureHelper",
                    }
                }
                access_flags = {
                    class_name: {class_name: 0x0021}
                    for class_name in discovered[task]
                    if PARTITION.is_test_class(class_name)
                }
                plan = PARTITION.build_plan(
                    discovered,
                    SOURCE_SHA,
                    "1",
                    RUN_ID,
                    module,
                    historical,
                    class_access_flags_by_task={task: access_flags},
                )
                manifests = [
                    PARTITION.partition_manifest(plan, partition)
                    for partition in PARTITION.partitions_for(module)
                ]
                PARTITION.validate_partitions(manifests)
                self.assertEqual(
                    plan["tasks"][task]["assignments"][known_class],
                    known_entry["partition"],
                )
                selected_groups = [
                    set(manifest["tasks"][task]["selected_classes"])
                    for manifest in manifests
                ]
                self.assertEqual(set().union(*selected_groups), discovered[task])
                self.assertEqual(sum(map(len, selected_groups)), len(discovered[task]))

    def test_nested_compiled_classes_stay_with_their_outer_class(self):
        with tempfile.TemporaryDirectory() as temporary:
            classes = Path(temporary) / "classes"
            package = classes / "net/example"
            package.mkdir(parents=True)
            (package / "NewServiceTest.class").write_bytes(b"outer")
            (package / "NewServiceTest$Nested.class").write_bytes(b"nested")
            (package / "FixtureHelper.class").write_bytes(b"helper")
            discovered = PARTITION.class_names_from_directories([classes])
        self.assertEqual(
            discovered,
            {"net.example.NewServiceTest", "net.example.FixtureHelper"},
        )

    def test_nested_runnable_group_survives_abstract_outer_and_nonrunnable_types_stay_excluded(self):
        with tempfile.TemporaryDirectory() as temporary:
            classes = Path(temporary) / "classes"
            marker = "net.firedevops.firemud.gamesession.controller.GameSessionIntegrationTest"
            interface_test = "net.example.InterfaceIntegrationTest"
            real_test = "net.example.RealIntegrationTest"
            abstract_test = "net.example.AbstractIntegrationTest"
            abstract_base = "net.example.AbstractBaseIntegrationTest"
            abstract_nested_only = "net.example.AbstractNestedOnlyIntegrationTest"
            helper = "net.example.FixtureHelper"
            write_compiled_class(classes, marker, 0x2601)
            write_compiled_class(classes, interface_test, 0x0621)
            write_compiled_class(classes, real_test, 0x0021)
            write_compiled_class(classes, f"{real_test}$Nested", 0x0021)
            write_compiled_class(classes, abstract_test, 0x0421)
            write_compiled_class(
                classes, f"{abstract_test}$NestedScenario$WhenConfigured", 0x0021
            )
            write_compiled_class(classes, abstract_base, 0x0421)
            write_compiled_class(classes, abstract_nested_only, 0x0421)
            write_compiled_class(
                classes, f"{abstract_nested_only}$NestedTemplate", 0x0421
            )
            write_compiled_class(classes, helper, 0x0021)

            discovered = PARTITION.class_names_from_directories([classes])
            candidates = {
                class_name for class_name in discovered if PARTITION.is_test_class(class_name)
            }
            access_flags = PARTITION.test_class_access_flags_from_directories(
                [classes], candidates
            )
            self.assertEqual(access_flags[marker][marker], 0x2601)
            self.assertTrue(PARTITION.is_runnable_test_class(real_test, access_flags[real_test]))
            self.assertFalse(
                PARTITION.is_runnable_test_class(marker, access_flags[marker])
            )
            self.assertFalse(
                PARTITION.is_runnable_test_class(
                    interface_test, access_flags[interface_test]
                )
            )
            self.assertTrue(
                PARTITION.is_runnable_test_class(
                    abstract_test, access_flags[abstract_test]
                )
            )
            self.assertFalse(
                PARTITION.is_runnable_test_class(
                    abstract_base, access_flags[abstract_base]
                )
            )
            self.assertFalse(
                PARTITION.is_runnable_test_class(
                    abstract_nested_only, access_flags[abstract_nested_only]
                )
            )

            historical = {"tasks": {"integrationTest": {}}}
            plan = PARTITION.build_plan(
                {"integrationTest": discovered},
                SOURCE_SHA,
                "1",
                RUN_ID,
                "game-session-service",
                historical,
                class_access_flags_by_task={"integrationTest": access_flags},
            )
            task_plan = plan["tasks"]["integrationTest"]
            self.assertEqual(set(task_plan["class_universe"]), discovered)
            self.assertEqual(set(task_plan["assignments"]), discovered)
            self.assertEqual(
                task_plan["expected_test_classes"], [abstract_test, real_test]
            )
            PARTITION.validate_partitions([
                PARTITION.partition_manifest(plan, partition)
                for partition in PARTITION.partitions_for(plan["module"])
            ])

            missing_metadata = dict(access_flags)
            missing_metadata.pop(marker)
            with self.assertRaisesRegex(ValueError, "compiled test class metadata is incomplete"):
                PARTITION.build_plan(
                    {"integrationTest": discovered},
                    SOURCE_SHA,
                    "1",
                    RUN_ID,
                    "game-session-service",
                    historical,
                    class_access_flags_by_task={
                        "integrationTest": missing_metadata
                    },
                )

            runnable_partition = task_plan["assignments"][abstract_test]
            runnable_manifest = PARTITION.partition_manifest(plan, runnable_partition)
            artifact_dir = Path(temporary) / f"partition-{runnable_partition}"
            (artifact_dir / "jacoco").mkdir(parents=True)
            (artifact_dir / "jacoco/integrationTest.exec").write_bytes(b"exec")
            junit = artifact_dir / "test-results/integrationTest/TEST-runnable.xml"
            junit.parent.mkdir(parents=True)
            selected_expected = set(runnable_manifest["tasks"]["integrationTest"]["expected_test_classes"]) & set(
                runnable_manifest["tasks"]["integrationTest"]["selected_classes"]
            )

            def write_reported_groups(reported_groups):
                test_cases = []
                for class_name in sorted(reported_groups):
                    report_name = (
                        f"{abstract_test}$NestedScenario$WhenConfigured"
                        if class_name == abstract_test
                        else class_name
                    )
                    test_cases.append(
                        f'<testcase classname="{report_name}" name="runs" />'
                    )
                junit.write_text(
                    "<testsuite>" + "".join(test_cases) + "</testsuite>\n",
                    encoding="utf-8",
                )

            write_reported_groups(selected_expected)
            report = artifact_dir / "reports/jacoco/test/jacocoTestReport.xml"
            report.parent.mkdir(parents=True)
            report.write_text("<report />\n", encoding="utf-8")
            self.assertEqual(
                PARTITION.verify_artifact_reports(artifact_dir, runnable_manifest),
                [artifact_dir / "jacoco/integrationTest.exec"],
            )
            self.assertIn(abstract_test, selected_expected)
            write_reported_groups(selected_expected - {abstract_test})
            with self.assertRaisesRegex(
                ValueError, f"JUnit reports miss integrationTest classes: {abstract_test}"
            ):
                PARTITION.verify_artifact_reports(artifact_dir, runnable_manifest)

    def test_game_session_isolated_class_keeps_exact_junit_and_jacoco_evidence(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            isolated = PARTITION.GAME_SESSION_ISOLATED_CLASS
            ordinary = "example.OrdinaryIntegrationTest"
            manifest = {
                "module": "game-session-service",
                "partition": 3,
                "tasks": {
                    "integrationTest": {
                        "class_universe": [ordinary, isolated],
                        "assignments": {ordinary: 3, isolated: 3},
                        "selected_classes": [ordinary, isolated],
                        "expected_test_classes": [ordinary, isolated],
                    },
                },
            }

            def write_report(task, classes):
                path = root / "test-results" / task / "TEST-suite.xml"
                path.parent.mkdir(parents=True, exist_ok=True)
                cases = "".join(f'<testcase classname="{name}" />' for name in classes)
                path.write_text(f"<testsuite>{cases}</testsuite>", encoding="utf-8")

            report = root / "reports/jacoco/test/jacocoTestReport.xml"
            report.parent.mkdir(parents=True)
            report.write_text("<report />", encoding="utf-8")
            ordinary_exec = root / "jacoco/integrationTest.exec"
            ordinary_exec.parent.mkdir()
            ordinary_exec.write_bytes(b"ordinary-exec")
            isolated_task = PARTITION.GAME_SESSION_ISOLATED_TASK
            isolated_exec = root / "jacoco" / f"{isolated_task}.exec"
            write_report("integrationTest", [ordinary])
            with self.assertRaisesRegex(ValueError, "isolated JUnit"):
                PARTITION.verify_artifact_reports(root, manifest)
            write_report(isolated_task, [isolated])
            with self.assertRaisesRegex(ValueError, "missing JaCoCo"):
                PARTITION.verify_artifact_reports(root, manifest)
            isolated_exec.write_bytes(b"isolated-exec")
            self.assertCountEqual(
                PARTITION.verify_artifact_reports(root, manifest), [ordinary_exec, isolated_exec],
            )
            write_report("integrationTest", [ordinary, isolated])
            with self.assertRaisesRegex(ValueError, "also ran in ordinary integrationTest"):
                PARTITION.verify_artifact_reports(root, manifest)
            write_report("integrationTest", [ordinary])
            manifest["tasks"]["integrationTest"]["selected_classes"] = [ordinary]
            with self.assertRaisesRegex(ValueError, "Unexpected isolated"):
                PARTITION.verify_artifact_reports(root, manifest)

    def test_account_isolated_class_keeps_partition_and_coverage_without_ordinary_scan(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            isolated = PARTITION.ACCOUNT_ISOLATED_CLASS
            ordinary = "example.OrdinaryAccountIntegrationTest"
            selected = [ordinary, isolated]
            task_plan = {
                "class_universe": selected,
                "assignments": {name: 3 for name in selected},
                "selected_classes": selected,
                "expected_test_classes": selected,
            }
            classes = root / "classes"
            for name in selected:
                compiled = classes / (name.replace(".", "/") + ".class")
                compiled.parent.mkdir(parents=True, exist_ok=True)
                compiled.write_bytes(b"compiled test placeholder")
            partition_dir = root / "partition-3"
            partition_dir.mkdir()
            PARTITION.write_account_integration_scan_roots(
                partition_dir, task_plan, [classes], {},
            )
            self.assertEqual(
                (partition_dir / "integrationTest-fork-order.txt").read_text().splitlines(),
                [ordinary],
            )
            self.assertEqual(
                [path.name for path in (root / "partition-3-integration-scan").rglob("*.class")],
                ["OrdinaryAccountIntegrationTest.class"],
            )
            execution_files = set()
            for task, name in (("integrationTest", ordinary), ("integrationTestIsolated", isolated)):
                report = root / "test-results" / task / "TEST-suite.xml"
                report.parent.mkdir(parents=True)
                report.write_text(f'<testsuite><testcase classname="{name}" /></testsuite>')
                execution = root / "jacoco" / f"{task}.exec"
                execution.parent.mkdir(exist_ok=True)
                execution.write_bytes(b"coverage")
                execution_files.add(execution)
            report = root / "reports/jacoco/test/jacocoTestReport.xml"
            report.parent.mkdir(parents=True)
            report.write_text("<report />")
            manifest = {
                "module": "account-service",
                "partition": 3,
                "tasks": {"integrationTest": task_plan},
            }
            self.assertEqual(set(PARTITION.verify_artifact_reports(root, manifest)), execution_files)

    def test_partial_retry_uses_latest_outcomes_and_physical_execution_attempts(self):
        module = "account-service"
        provenance = make_provenance(module)
        carried_first_partition = provenance["attempts"][1]["jobs"][0]
        original_first_partition = provenance["attempts"][0]["jobs"][0]
        self.assertEqual(carried_first_partition["run_attempt"], 2)
        self.assertNotEqual(carried_first_partition["id"], original_first_partition["id"])
        self.assertEqual(carried_first_partition["started_at"], original_first_partition["started_at"])
        self.assertEqual(carried_first_partition["completed_at"], original_first_partition["completed_at"])
        resolved = PARTITION.resolve_effective_artifacts(
            provenance, module, RUN_ID, SOURCE_SHA, "2"
        )
        self.assertEqual(set(resolved["partitions"]), {"1", "2", "3", "4"})
        self.assertEqual(resolved["partitions"]["1"]["attempt"], 1)
        self.assertEqual(resolved["partitions"]["2"]["attempt"], 2)
        self.assertEqual(resolved["partitions"]["1"]["artifact_id"], 701)
        self.assertEqual(resolved["partitions"]["2"]["artifact_id"], 703)
        self.assertEqual(resolved["partitions"]["1"]["job_id"], carried_first_partition["id"])
        self.assertIn("attempt-1-account-service-partition-1", resolved["partitions"]["1"]["artifact_name"])
        self.assertIn("attempt-2-account-service-partition-2", resolved["partitions"]["2"]["artifact_name"])
        reordered = copy.deepcopy(provenance)
        reordered["attempts"].reverse()
        self.assertEqual(
            PARTITION.resolve_effective_artifacts(
                reordered, module, RUN_ID, SOURCE_SHA, "2"
            ),
            resolved,
            "latest effective outcome is ordered by attempt number, not response order",
        )

        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            selection = PARTITION.selection_document(
                provenance, module, RUN_ID, SOURCE_SHA, "2"
            )
            input_dir, selection_path, verified_classes_dir, artifacts = prepare_aggregate(
                root, module, selection
            )
            self.assertEqual(
                PARTITION.verify_aggregate(
                    input_dir,
                    selection_path,
                    verified_classes_dir,
                    module,
                    RUN_ID,
                    SOURCE_SHA,
                    "2",
                ),
                4,
            )
            copied = {
                path.relative_to(verified_classes_dir).as_posix(): path.read_bytes()
                for path in verified_classes_dir.rglob("*.class")
            }
            self.assertEqual(copied, MAIN_CLASS_BYTES)
            self.assertEqual(
                {
                    path.relative_to(artifacts[2] / "classes/java/main").as_posix(): path.read_bytes()
                    for path in (artifacts[2] / "classes/java/main").rglob("*.class")
                },
                copied,
            )

    def test_pull_request_merge_source_is_distinct_from_native_api_head(self):
        module = "game-session-service"
        matching_api_association = {
            "number": 42,
            "base_sha": PR_BASE_SHA,
            "head_sha": PR_HEAD_SHA,
        }
        provenance = make_provenance(
            module,
            native_head=PR_HEAD_SHA,
            tested_source=SOURCE_SHA,
            api_pull_requests=[matching_api_association],
        )
        resolved = PARTITION.resolve_effective_artifacts(
            provenance, module, RUN_ID, SOURCE_SHA, "2"
        )
        self.assertEqual(resolved["partitions"]["1"]["attempt"], 1)
        self.assertEqual(
            resolved["partitions"]["1"]["artifact_name"],
            f"slow-service-ci-partition-{RUN_ID}-{SOURCE_SHA}-attempt-1-{module}-partition-1",
        )

        # Empty API associations remain valid when the trusted PR event and
        # canonical run title bind the exact PR/base/head tuple.
        empty_associations = make_provenance(
            module, native_head=PR_HEAD_SHA, tested_source=SOURCE_SHA
        )
        self.assertEqual(
            PARTITION.resolve_effective_artifacts(
                empty_associations, module, RUN_ID, SOURCE_SHA, "2"
            ),
            resolved,
        )

        wrong_identity_cases = []
        wrong_association = copy.deepcopy(provenance)
        wrong_association["run"]["api_pull_requests"][0]["number"] = 43
        wrong_identity_cases.append(wrong_association)
        wrong_title = copy.deepcopy(provenance)
        wrong_title["run"]["display_title"] = wrong_title["run"]["display_title"].replace(
            "pr-42", "pr-43"
        )
        wrong_identity_cases.append(wrong_title)
        wrong_job_head = copy.deepcopy(provenance)
        wrong_job_head["attempts"][0]["jobs"][0]["head_sha"] = SOURCE_SHA
        wrong_identity_cases.append(wrong_job_head)
        wrong_artifact_head = copy.deepcopy(provenance)
        wrong_artifact_head["artifacts"]["items"][0]["workflow_run"]["head_sha"] = SOURCE_SHA
        wrong_identity_cases.append(wrong_artifact_head)
        wrong_tested_source = copy.deepcopy(provenance)
        wrong_tested_source["run"]["tested_source_sha"] = PR_HEAD_SHA
        wrong_identity_cases.append(wrong_tested_source)
        for invalid in wrong_identity_cases:
            with self.subTest(provenance=invalid), self.assertRaises(ValueError):
                PARTITION.resolve_effective_artifacts(
                    invalid, module, RUN_ID, SOURCE_SHA, "2"
                )

    def test_push_and_dispatch_keep_one_native_tested_revision(self):
        for event_name in ("push", "workflow_dispatch"):
            with self.subTest(event_name=event_name):
                provenance = make_provenance(event_name=event_name)
                self.assertEqual(
                    PARTITION.resolve_effective_artifacts(
                        provenance, "account-service", RUN_ID, SOURCE_SHA, "2"
                    )["source_revision"],
                    SOURCE_SHA,
                )
                wrong_head = make_provenance(
                    native_head=PR_HEAD_SHA,
                    tested_source=SOURCE_SHA,
                    event_name=event_name,
                )
                with self.assertRaisesRegex(ValueError, "non-pull-request"):
                    PARTITION.resolve_effective_artifacts(
                        wrong_head, "account-service", RUN_ID, SOURCE_SHA, "2"
                    )

    def test_malformed_provenance_types_raise_type_error(self):
        malformed_cases = (
            ("top-level provenance", None),
            ("run", lambda data: data.update(run=[])),
            ("native head", lambda data: data["run"].update(head_sha=[])),
            ("attempt collection", lambda data: data.update(attempts={})),
            ("attempt entry", lambda data: data["attempts"].__setitem__(0, [])),
            ("jobs collection", lambda data: data["attempts"][0].update(jobs={})),
            ("job entry", lambda data: data["attempts"][0]["jobs"].__setitem__(0, [])),
            ("artifact collection", lambda data: data.update(artifacts=[])),
            ("artifact entries", lambda data: data["artifacts"].update(items={})),
            ("artifact entry", lambda data: data["artifacts"]["items"].__setitem__(0, [])),
            ("artifact name", lambda data: data["artifacts"]["items"][0].update(name=70)),
            ("artifact expiration", lambda data: data["artifacts"]["items"][0].update(expired=0)),
            (
                "artifact API provenance",
                lambda data: data["artifacts"]["items"][0].update(workflow_run=[]),
            ),
            ("pull-request identity", lambda data: data["run"].update(pull_request=[])),
            ("pull-request associations", lambda data: data["run"].update(api_pull_requests={})),
        )
        for description, make_malformed in malformed_cases:
            with self.subTest(description=description), self.assertRaises(TypeError):
                provenance = [] if make_malformed is None else make_provenance()
                if make_malformed is not None:
                    make_malformed(provenance)
                PARTITION.resolve_effective_artifacts(
                    provenance, "account-service", RUN_ID, SOURCE_SHA, "2"
                )

    def test_cli_reports_malformed_json_and_provenance_without_traceback(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            provenance_path = root / "provenance.json"
            for contents in ("[", "[]"):
                with self.subTest(contents=contents):
                    provenance_path.write_text(contents, encoding="utf-8")
                    stderr = io.StringIO()
                    with contextlib.redirect_stderr(stderr):
                        result = PARTITION.main(
                            [
                                "select-artifacts",
                                "--module", "account-service",
                                "--run-id", RUN_ID,
                                "--source-revision", SOURCE_SHA,
                                "--run-attempt", "2",
                                "--provenance-json", str(provenance_path),
                                "--selection-json", str(root / "selection.json"),
                                "--github-output", str(root / "github-output"),
                            ]
                        )
                    self.assertEqual(result, 1)
                    self.assertTrue(
                        stderr.getvalue().startswith("Slow-service CI partition error: ")
                    )
                    self.assertNotIn("Traceback", stderr.getvalue())

    def test_wrong_run_or_source_provenance_is_rejected(self):
        module = "game-session-service"
        for change in (
            lambda data: data["run"].update(head_sha="b" * 40),
            lambda data: data["attempts"][0]["jobs"][0].update(run_id=71),
            lambda data: data["artifacts"]["items"][0]["workflow_run"].update(head_sha="b" * 40),
        ):
            provenance = make_provenance(module)
            change(provenance)
            with self.subTest(provenance=provenance), self.assertRaisesRegex(
                ValueError, "provenance|identity|wrong-run|wrong-source"
            ):
                PARTITION.resolve_effective_artifacts(
                    provenance, module, RUN_ID, SOURCE_SHA, "2"
                )

    def test_missing_or_ambiguous_job_and_artifact_provenance_holds(self):
        module = "account-service"
        missing_attempt = make_provenance(module)
        missing_attempt["attempts"].pop()
        missing_job = make_provenance(module)
        for snapshot in missing_job["attempts"]:
            snapshot["jobs"] = [
                row for row in snapshot["jobs"] if not row["name"].endswith("/ 2)")
            ]
            snapshot["total_count"] = len(snapshot["jobs"])
        duplicate_job = make_provenance(module)
        duplicate_job["attempts"][0]["jobs"].append(
            copy.deepcopy(duplicate_job["attempts"][0]["jobs"][0])
        )
        duplicate_artifact = make_provenance(module)
        duplicate_artifact["artifacts"]["items"].append(
            copy.deepcopy(duplicate_artifact["artifacts"]["items"][0])
        )
        incomplete_artifact_page = make_provenance(module)
        incomplete_artifact_page["artifacts"]["total_count"] += 1
        incomplete_page = make_provenance(module)
        incomplete_page["attempts"][0]["total_count"] += 1

        for provenance in (
            missing_attempt,
            missing_job,
            duplicate_job,
            duplicate_artifact,
            incomplete_artifact_page,
            incomplete_page,
        ):
            with self.subTest(provenance=provenance), self.assertRaises(ValueError):
                PARTITION.resolve_effective_artifacts(
                    provenance, module, RUN_ID, SOURCE_SHA, "2"
                )

    def test_failed_newer_partition_never_falls_back_to_older_success(self):
        module = "game-session-service"
        provenance = make_provenance(module)
        provenance["attempts"][1]["jobs"][0]["name"] = (
            f"Build and Test ({module} / 1)"
        )
        provenance["attempts"][1]["jobs"][0]["id"] = 201
        provenance["attempts"][1]["jobs"][0]["conclusion"] = "failure"
        provenance["artifacts"]["items"].append(artifact(module, 1, 2, 704, created=END))
        provenance["artifacts"]["total_count"] += 1
        with self.assertRaisesRegex(ValueError, "older successful artifacts cannot replace it"):
            PARTITION.resolve_effective_artifacts(
                provenance, module, RUN_ID, SOURCE_SHA, "2"
            )

    def test_changed_outcome_for_same_physical_window_is_ambiguous(self):
        module = "account-service"
        provenance = make_provenance(module)
        provenance["attempts"][0]["jobs"][0]["conclusion"] = "failure"
        with self.assertRaisesRegex(ValueError, "physical execution outcome changed"):
            PARTITION.resolve_effective_artifacts(
                provenance, module, RUN_ID, SOURCE_SHA, "2"
            )

    def test_changed_physical_window_requires_its_own_partition_artifact(self):
        module = "game-session-service"
        provenance = make_provenance(module)
        carried_job = provenance["attempts"][1]["jobs"][0]
        carried_job["started_at"] = MIDDLE
        carried_job["completed_at"] = END
        with self.assertRaisesRegex(ValueError, "physical attempt 2 has missing"):
            PARTITION.resolve_effective_artifacts(
                provenance, module, RUN_ID, SOURCE_SHA, "2"
            )

    def test_carried_partition_does_not_fall_back_to_newer_attempt_artifact(self):
        module = "account-service"
        provenance = make_provenance(module)
        provenance["artifacts"]["items"] = [
            item
            for item in provenance["artifacts"]["items"]
            if "attempt-1-account-service-partition-1" not in item["name"]
        ]
        provenance["artifacts"]["items"].append(
            artifact(module, 1, 2, 704, created=MIDDLE)
        )
        provenance["artifacts"]["total_count"] = len(provenance["artifacts"]["items"])
        with self.assertRaisesRegex(ValueError, "physical attempt 1 has missing"):
            PARTITION.resolve_effective_artifacts(
                provenance, module, RUN_ID, SOURCE_SHA, "2"
            )

    def test_aggregate_rejects_incomplete_or_different_measured_classfiles(self):
        module = "account-service"
        cases = (
            (
                "missing class",
                lambda classes: (classes / "net/example/MeasuredService.class").unlink(),
                "class inventories differ",
            ),
            (
                "extra class",
                lambda classes: (classes / "net/example/Unexpected.class").write_bytes(
                    classfile_bytes("net/example/Unexpected")
                ),
                "class inventories differ",
            ),
            (
                "different bytes",
                lambda classes: (classes / "net/example/MeasuredService.class").write_bytes(
                    classfile_bytes("net/example/ChangedService")
                ),
                "class bytes differ",
            ),
            (
                "unknown nonclass payload",
                lambda classes: (classes / "resource.bin").write_bytes(b"not bytecode"),
                "not a class file",
            ),
        )
        for description, mutate_partition_two, message in cases:
            with self.subTest(description=description), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                selection = PARTITION.selection_document(
                    make_provenance(module), module, RUN_ID, SOURCE_SHA, "2"
                )
                input_dir, selection_path, verified_classes_dir, artifacts = prepare_aggregate(
                    root, module, selection
                )
                mutate_partition_two(artifacts[2] / "classes/java/main")
                with self.assertRaisesRegex(ValueError, message):
                    PARTITION.verify_aggregate(
                        input_dir,
                        selection_path,
                        verified_classes_dir,
                        module,
                        RUN_ID,
                        SOURCE_SHA,
                        "2",
                    )
                self.assertFalse(verified_classes_dir.exists())

    def test_aggregate_ignores_only_the_spring_metadata_sidecar(self):
        module = "game-session-service"
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            selection = PARTITION.selection_document(
                make_provenance(module), module, RUN_ID, SOURCE_SHA, "2"
            )
            input_dir, selection_path, verified_classes_dir, artifacts = prepare_aggregate(
                root, module, selection
            )
            sidecar = (
                artifacts[2]
                / "classes/java/main/META-INF/spring-configuration-metadata.json"
            )
            sidecar.parent.mkdir(parents=True)
            sidecar.write_text('{"groups": []}\n', encoding="utf-8")
            self.assertEqual(
                PARTITION.verify_aggregate(
                    input_dir,
                    selection_path,
                    verified_classes_dir,
                    module,
                    RUN_ID,
                    SOURCE_SHA,
                    "2",
                ),
                4,
            )
            copied_paths = {
                path.relative_to(verified_classes_dir).as_posix()
                for path in verified_classes_dir.rglob("*")
                if path.is_file()
            }
            self.assertEqual(copied_paths, set(MAIN_CLASS_BYTES))

    def test_aggregate_rejects_symlinked_measured_classfiles(self):
        module = "game-session-service"
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            selection = PARTITION.selection_document(
                make_provenance(module), module, RUN_ID, SOURCE_SHA, "2"
            )
            input_dir, selection_path, verified_classes_dir, artifacts = prepare_aggregate(
                root, module, selection
            )
            classes_dir = artifacts[2] / "classes/java/main"
            original = classes_dir / "net/example/MeasuredService.class"
            target = classes_dir / "net/example/MeasuredServiceTarget.class"
            original.rename(target)
            original.symlink_to(target.name)
            with self.assertRaisesRegex(ValueError, "contain a symlink"):
                PARTITION.verify_aggregate(
                    input_dir,
                    selection_path,
                    verified_classes_dir,
                    module,
                    RUN_ID,
                    SOURCE_SHA,
                    "2",
                )
            self.assertFalse(verified_classes_dir.exists())

    def test_aggregate_binds_measured_classes_to_source_and_retained_attempt(self):
        module = "account-service"
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            selection = PARTITION.selection_document(
                make_provenance(module), module, RUN_ID, SOURCE_SHA, "2"
            )
            input_dir, selection_path, verified_classes_dir, artifacts = prepare_aggregate(
                root, module, selection
            )
            carried_class = (
                artifacts[1] / "classes/java/main/net/example/MeasuredService.class"
            )
            carried_class.write_bytes(classfile_bytes("net/example/OldSource"))
            with self.assertRaisesRegex(ValueError, "class bytes differ"):
                PARTITION.verify_aggregate(
                    input_dir,
                    selection_path,
                    verified_classes_dir,
                    module,
                    RUN_ID,
                    SOURCE_SHA,
                    "2",
                )

        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            selection = PARTITION.selection_document(
                make_provenance(module), module, RUN_ID, SOURCE_SHA, "2"
            )
            input_dir, selection_path, verified_classes_dir, artifacts = prepare_aggregate(
                root, module, selection
            )
            manifest = (
                artifacts[1]
                / "slow-service-ci-partition/account-service/partition-1/manifest.json"
            )
            manifest_data = json.loads(manifest.read_text(encoding="utf-8"))
            manifest_data["source_revision"] = "b" * 40
            manifest.write_text(json.dumps(manifest_data), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "different source revision"):
                PARTITION.verify_aggregate(
                    input_dir,
                    selection_path,
                    verified_classes_dir,
                    module,
                    RUN_ID,
                    SOURCE_SHA,
                    "2",
                )
            self.assertFalse(verified_classes_dir.exists())

    def test_aggregate_rejects_missing_junit_for_a_selected_test_class(self):
        module = "account-service"
        provenance = make_provenance(module)
        selection = PARTITION.selection_document(
            provenance, module, RUN_ID, SOURCE_SHA, "2"
        )
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            input_dir, selection_path, verified_classes_dir, artifacts = prepare_aggregate(
                root, module, selection
            )
            second = artifacts[2]
            (second / "test-results/test/TEST-results.xml").unlink()
            with self.assertRaisesRegex(ValueError, "JUnit reports miss"):
                PARTITION.verify_aggregate(
                    input_dir,
                    selection_path,
                    verified_classes_dir,
                    module,
                    RUN_ID,
                    SOURCE_SHA,
                    "2",
                )

    def test_four_way_retry_requires_every_latest_effective_partition(self):
        module = "game-session-service"
        provenance = make_provenance(module, native_head=PR_HEAD_SHA)
        resolved = PARTITION.resolve_effective_artifacts(
            provenance, module, RUN_ID, SOURCE_SHA, "2"
        )
        self.assertEqual(set(resolved["partitions"]), {"1", "2", "3", "4"})
        self.assertEqual(
            [resolved["partitions"][str(partition)]["attempt"] for partition in range(1, 5)],
            [1, 2, 1, 1],
        )
        for partition in (3, 4):
            with self.subTest(partition=partition):
                failed = copy.deepcopy(provenance)
                failed["attempts"][1]["jobs"][partition - 1]["conclusion"] = "failure"
                with self.assertRaisesRegex(ValueError, f"partition {partition} latest effective.*failure"):
                    PARTITION.resolve_effective_artifacts(failed, module, RUN_ID, SOURCE_SHA, "2")
                missing = copy.deepcopy(provenance)
                missing["artifacts"]["items"] = [
                    item for item in missing["artifacts"]["items"]
                    if not item["name"].endswith(f"partition-{partition}")
                ]
                missing["artifacts"]["total_count"] -= 1
                with self.assertRaisesRegex(ValueError, f"partition {partition} physical attempt 1 has missing"):
                    PARTITION.resolve_effective_artifacts(missing, module, RUN_ID, SOURCE_SHA, "2")

    def test_own_complete_partitions_can_aggregate_before_unrelated_jobs_finish(self):
        for module in ("account-service", "game-session-service"):
            with self.subTest(module=module):
                provenance = make_provenance(module)
                latest = provenance["attempts"][-1]
                for index, status in enumerate(("queued", "in_progress")):
                    unrelated = copy.deepcopy(latest["jobs"][0])
                    unrelated.update(
                        id=9000 + index, name=f"Build and Test (unrelated-{index} / full)",
                        status=status, conclusion=None, completed_at=None,
                    )
                    latest["jobs"].append(unrelated)
                    latest["total_count"] += 1
                resolved = PARTITION.resolve_effective_artifacts(provenance, module, RUN_ID, SOURCE_SHA, "2")
                self.assertEqual(set(resolved["partitions"]), {"1", "2", "3", "4"})
                failed = copy.deepcopy(provenance)
                own = next(item for item in failed["attempts"][-1]["jobs"] if item["name"] == f"Build and Test ({module} / 1)")
                own["conclusion"] = "failure"
                with self.assertRaisesRegex(ValueError, "latest effective.*failure"):
                    PARTITION.resolve_effective_artifacts(failed, module, RUN_ID, SOURCE_SHA, "2")
                missing = copy.deepcopy(provenance)
                for attempt in missing["attempts"]:
                    attempt["jobs"] = [item for item in attempt["jobs"] if item["name"] != f"Build and Test ({module} / 4)"]
                    attempt["total_count"] = len(attempt["jobs"])
                with self.assertRaisesRegex(ValueError, "partition 4"):
                    PARTITION.resolve_effective_artifacts(missing, module, RUN_ID, SOURCE_SHA, "2")

    def test_four_way_union_and_measured_classes_include_later_partitions(self):
        module = "game-session-service"
        plan = make_plan(module)
        manifests = [PARTITION.partition_manifest(plan, partition) for partition in range(1, 5)]
        PARTITION.validate_partitions(manifests)
        with self.assertRaisesRegex(ValueError, "every module partition exactly once"):
            PARTITION.validate_partitions(manifests[:2])
        with self.assertRaisesRegex(ValueError, "every module partition exactly once"):
            PARTITION.validate_partitions([*manifests[:3], manifests[2]])
        overlap = copy.deepcopy(manifests)
        overlap[3]["tasks"]["test"]["selected_classes"].append("net.example.KnownOneTest")
        with self.assertRaisesRegex(ValueError, "overlap between partitions"):
            PARTITION.validate_partitions(overlap)
        for partition in (3, 4):
            with self.subTest(partition=partition), tempfile.TemporaryDirectory() as temporary:
                selection = PARTITION.selection_document(make_provenance(module), module, RUN_ID, SOURCE_SHA, "2")
                input_dir, selection_path, verified_classes_dir, artifacts = prepare_aggregate(Path(temporary), module, selection)
                (artifacts[partition] / "classes/java/main/net/example/MeasuredService.class").write_bytes(
                    classfile_bytes("net/example/ChangedService")
                )
                with self.assertRaisesRegex(ValueError, "class bytes differ"):
                    PARTITION.verify_aggregate(input_dir, selection_path, verified_classes_dir, module, RUN_ID, SOURCE_SHA, "2")
                self.assertFalse(verified_classes_dir.exists())

    def test_partition_union_rejects_incomplete_class_union(self):
        plan = make_plan()
        manifests = [
            PARTITION.partition_manifest(plan, partition)
            for partition in PARTITION.partitions_for(plan["module"])
        ]
        broken = copy.deepcopy(manifests[-1])
        broken["tasks"]["test"]["selected_classes"] = []
        with self.assertRaisesRegex(ValueError, "test class union is incomplete"):
            PARTITION.validate_partitions([*manifests[:-1], broken])


if __name__ == "__main__":
    unittest.main()
