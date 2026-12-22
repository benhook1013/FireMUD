"use strict";

const assert = require("node:assert/strict");
const test = require("node:test");

const {
  ALL_SERVICES,
  ALL_MODULES,
  classifyChangeScope,
  classifyGithubChangeScope,
} = require("./classify-change-scope.cjs");

async function classifyGithubFiles(files, changedFiles) {
  const pullRequest = { number: 1 };
  if (changedFiles !== undefined) {
    pullRequest.changed_files = changedFiles;
  }
  const github = {
    paginate: async () =>
      files.map((file) => (typeof file === "string" ? { filename: file } : file)),
    rest: { pulls: { listFiles() {} } },
  };
  const context = {
    eventName: "pull_request",
    repo: { owner: "example", repo: "firemud" },
    payload: { pull_request: pullRequest },
  };

  return classifyGithubChangeScope(github, context);
}

test("documentation-only changes use the lightweight path", () => {
  const result = classifyChangeScope([
    "design/architecture/README.md",
    "mkdocs.yml",
  ]);

  assert.equal(result.lightweightOnly, true);
  assert.equal(result.docsChanged, true);
  assert.equal(result.designDocsChanged, true);
  assert.deepEqual(result.affectedServices, []);
});

test("known service and shared-module documentation selects no heavy module proof", async () => {
  for (const module of ALL_MODULES.filter((module) => module !== "load-testing")) {
    for (const path of [`services/${module}/README.md`, `services/${module}/design/README.md`]) {
      const result = await classifyGithubFiles([path], 1);

      assert.equal(result.runAll, false, path);
      assert.equal(result.lightweightOnly, true, path);
      assert.equal(result.docsChanged, true, path);
      assert.deepEqual(result.affectedModules, [], path);
      assert.deepEqual(result.affectedServices, [], path);
      assert.deepEqual(result.bootableModules, [], path);
    }
  }
});

test("Markdown packaged under known service source retains module proof", () => {
  for (const [path, module, service] of [
    ["services/account-service/src/main/resources/content/README.md", "account-service", "account-service"],
    ["services/account-service/src/test/resources/fixtures/README.md", "account-service", "account-service"],
  ]) {
    const result = classifyChangeScope([path]);

    assert.equal(result.runAll, false, path);
    assert.equal(result.lightweightOnly, false, path);
    assert.equal(result.docsChanged, true, path);
    assert.deepEqual(result.affectedModules, [module], path);
    assert.deepEqual(result.affectedServices, service ? [service] : [], path);
    assert.deepEqual(result.bootableModules, service ? [service] : [], path);
  }

  const sharedPath = "services/common-platform-core/src/main/resources/schema/README.md";
  const sharedResult = classifyChangeScope([sharedPath]);
  assert.equal(sharedResult.runAll, true, sharedPath);
  assert.equal(sharedResult.lightweightOnly, false, sharedPath);
  assert.equal(sharedResult.docsChanged, true, sharedPath);
  assert.deepEqual(sharedResult.affectedModules, ALL_MODULES, sharedPath);
});

test("service documentation does not add modules to a cumulative runtime diff", async () => {
  const result = await classifyGithubFiles([
    "services/common-platform-core/README.md",
    "services/world-management-service/README.md",
    "services/account-service/src/main/java/example/Account.java",
  ], 3);

  assert.equal(result.runAll, false);
  assert.equal(result.lightweightOnly, false);
  assert.equal(result.docsChanged, true);
  assert.deepEqual(result.affectedModules, ["account-service"]);
  assert.deepEqual(result.affectedServices, ["account-service"]);
  assert.deepEqual(result.bootableModules, ["account-service"]);
});

test("service docs never suppress shared runtime, toolchain, or workflow inputs", () => {
  for (const path of [
    "services/common-platform-core/src/main/java/example/Shared.java",
    "gradle/libs.versions.toml",
    "protos/account.proto",
    ".github/workflows/ci.yml",
  ]) {
    const result = classifyChangeScope(["services/account-service/README.md", path]);

    assert.equal(result.runAll, true, path);
    assert.equal(result.lightweightOnly, false, path);
    assert.deepEqual(result.affectedModules, ALL_MODULES, path);
  }
});

test("stacked PRs check only directly changed modules for shared paths", () => {
  for (const [paths, modules] of [
    [["services/common-platform-core/src/main/java/example/Shared.java"], ["common-platform-core"]],
    [["protos/world-management/v1/world.proto", "services/game-session-service/src/main/java/A.java"],
      ["world-management-service", "game-session-service", "account-service"]],
    [["protos/spring-cloud-gateway/v1/gateway.proto"], ["spring-cloud-gateway"]],
    [[".github/workflows/ci.yml"], []],
  ]) {
    const result = classifyChangeScope(paths, { stacked: true });
    assert.equal(result.runAll, false, paths[0]);
    assert.deepEqual(result.affectedModules, modules, paths[0]);
    // The same paths keep complete proof once the PR targets develop or main.
    assert.equal(classifyChangeScope(paths).runAll, true, paths[0]);
  }
  for (const path of ["gradle/libs.versions.toml", "protos/shared/v1/common.proto", "build.gradle.kts",
    "services/common-library/x.java"]) {
    assert.equal(classifyChangeScope([path], { stacked: true }).runAll, true, path);
  }
  assert.equal(classifyChangeScope(["protos/world-management/v1/world.proto"], { stacked: true, forceAll: true }).runAll, true);
});

test("forced and incomplete service-documentation inventories retain complete proof", async () => {
  const path = "services/common-platform-core/README.md";
  const forced = classifyChangeScope([path], { forceAll: true });
  assert.equal(forced.runAll, true);
  assert.equal(forced.lightweightOnly, false);
  assert.deepEqual(forced.affectedModules, ALL_MODULES);

  for (const count of [undefined, 2, "1"]) {
    const result = await classifyGithubFiles([path], count);
    assert.equal(result.runAll, true);
    assert.equal(result.lightweightOnly, false);
    assert.deepEqual(result.affectedModules, ALL_MODULES);
  }
  const malformed = await classifyGithubFiles([{ filename: path, previous_filename: "" }], 1);
  assert.equal(malformed.runAll, true);
  assert.deepEqual(malformed.affectedModules, ALL_MODULES);
});

test("unknown-service documentation still fails closed", async () => {
  const result = await classifyGithubFiles(["services/unknown-service/README.md"], 1);

  assert.equal(result.runAll, true);
  assert.deepEqual(result.affectedModules, ALL_MODULES);
  assert.deepEqual(result.affectedServices, ALL_SERVICES);
});

test("renaming runtime inputs to service docs retains their old runtime selection", async () => {
  for (const [previous, expectedModules, runAll] of [
    ["services/account-service/src/main/java/Account.java", ["account-service"], false],
    ["services/game-session-service/src/main/java/Session.java",
      ["game-session-service", "account-service"], false],
    ["services/common-platform-core/src/main/java/Shared.java", ALL_MODULES, true],
    ["services/unknown-service/src/main/java/Owner.java", ALL_MODULES, true],
  ]) {
    const result = await classifyGithubFiles([{
      filename: "services/account-service/README.md",
      previous_filename: previous,
    }], 1);

    assert.equal(result.runAll, runAll, previous);
    assert.equal(result.lightweightOnly, false, previous);
    assert.deepEqual(result.affectedModules, expectedModules, previous);
  }
});

test("ERD generation remains docs-affecting but never uses the lightweight path", () => {
  const result = classifyChangeScope(["dev-tools/docs/generate-erd.sh"]);

  assert.equal(result.docsChanged, true);
  assert.equal(result.lightweightOnly, false);
  assert.equal(result.runAll, false);
  assert.deepEqual(result.affectedServices, []);
});

test("validation Python remains lightweight but requests Python proof", () => {
  const result = classifyChangeScope([
    "dev-tools/validation/check-example.py",
    "dev-tools/validation/test_check_example.py",
  ]);

  assert.equal(result.lightweightOnly, true);
  assert.equal(result.pythonChanged, true);
  assert.equal(result.validationPythonChanged, true);
  assert.equal(result.docsChanged, false);
});

test("script tests avoid service validation but retain normal tooling proof", () => {
  const testResult = classifyChangeScope([
    ".github/scripts/classify-change-scope.test.cjs",
  ]);
  assert.equal(testResult.runAll, false);
  assert.equal(testResult.lightweightOnly, false);
  assert.deepEqual(testResult.affectedServices, []);

  const runtimeResult = classifyChangeScope([
    ".github/scripts/classify-change-scope.cjs",
  ]);
  assert.equal(runtimeResult.runAll, true);
  assert.equal(runtimeResult.lightweightOnly, false);
  assert.deepEqual(runtimeResult.affectedServices, ALL_SERVICES);
});

test("Game Session changes also select Account owner-composition validation", () => {
  for (const path of [
    "services/game-session-service/src/main/java/Owner.java",
    "services/game-session-service/src/main/resources/db/migration/V1038__owner.sql",
  ]) {
    const result = classifyChangeScope([path]);
    assert.equal(result.runAll, false);
    assert.deepEqual(result.affectedServices, ["game-session-service", "account-service"]);
    assert.deepEqual(result.affectedModules, ["game-session-service", "account-service"]);
    assert.deepEqual(result.bootableModules, ["game-session-service", "account-service"]);
  }
});

test("operational Python forces the normal validation path", () => {
  const result = classifyChangeScope([
    "dev-tools/hosted/preview/render-preview-values.py",
  ]);

  assert.equal(result.lightweightOnly, false);
  assert.equal(result.pythonChanged, true);
});

test("Python dependency inputs request the normal validation path", () => {
  const result = classifyChangeScope(["config/python/smoke-requirements.in"]);

  assert.equal(result.lightweightOnly, false);
  assert.equal(result.pythonChanged, true);
});

test("runtime authorities select their documentation and frontend consumers", async () => {
  const pythonResult = classifyChangeScope([".python-version"]);
  assert.equal(pythonResult.docsChanged, true);
  assert.equal(pythonResult.frontendChanged, true);
  assert.equal(pythonResult.lightweightOnly, false);
  assert.equal(pythonResult.pythonChanged, false);
  assert.deepEqual(pythonResult.affectedServices, []);

  const nodeResult = classifyChangeScope([".node-version"]);
  assert.equal(nodeResult.docsChanged, true);
  assert.equal(nodeResult.frontendChanged, true);
  assert.equal(nodeResult.lightweightOnly, false);
  assert.equal(nodeResult.pythonChanged, false);
  assert.deepEqual(nodeResult.affectedServices, []);

  for (const [path, docsChanged, frontendChanged] of [
    [".python-version", true, true],
    [".node-version", true, true],
  ]) {
    const result = await classifyGithubFiles([path], 1);
    assert.equal(result.docsChanged, docsChanged, path);
    assert.equal(result.frontendChanged, frontendChanged, path);
    assert.equal(result.lightweightOnly, false, path);
    assert.deepEqual(result.affectedServices, [], path);
  }
});

test("documentation requirements are docs but not Python dependencies", () => {
  const result = classifyChangeScope(["config/docs/requirements.txt"]);

  assert.equal(result.docsChanged, true);
  assert.equal(result.pythonChanged, false);
  assert.equal(result.lightweightOnly, true);
});

test("workflow and Gradle wrapper changes force all module validation", () => {
  for (const path of [
    ".github/workflows/ci.yml",
    ".github/workflows/security.yml",
    ".github/workflows/preview.yml",
    ".github/workflows/zap-baseline.yml",
    ".github/scripts/classify-change-scope.cjs",
    "gradlew",
    "gradlew.bat",
    "dev-tools/validation/run-gradle-with-dependency-recovery.sh",
    "dev-tools/validation/run-locked-gradle.sh",
    "dev-tools/validation/heavy-job-runner.sh",
    "dev-tools/validation/gradle-run-supervisor.py",
  ]) {
    const result = classifyChangeScope([path]);
    assert.equal(result.runAll, true, path);
    assert.equal(result.lightweightOnly, false, path);
    assert.deepEqual(result.affectedServices, ALL_SERVICES, path);
    assert.deepEqual(result.affectedModules, ALL_MODULES, path);
  }
});

test("mixed documentation and runtime changes never use the fast path", () => {
  const result = classifyChangeScope([
    "design/product/requirements.md",
    "services/account-service/src/main/java/example/Account.java",
  ]);

  assert.equal(result.lightweightOnly, false);
  assert.deepEqual(result.affectedServices, ["account-service"]);
});

test("non-PR runs always execute the complete path", () => {
  const result = classifyChangeScope([], { forceAll: true });

  assert.equal(result.runAll, true);
  assert.equal(result.lightweightOnly, false);
  assert.equal(result.pythonChanged, true);
  assert.deepEqual(result.affectedServices, ALL_SERVICES);
});

test("GitHub non-PR non-push events always execute the complete path", async () => {
  const result = await classifyGithubChangeScope({}, {
    eventName: "repository_dispatch",
    payload: {},
  });

  assert.equal(result.runAll, true);
  assert.equal(result.lightweightOnly, false);
  assert.equal(result.pythonChanged, true);
  assert.equal(result.postgresRuntimeProofChanged, false);
  assert.deepEqual(result.affectedServices, ALL_SERVICES);
});

test("PostgreSQL physical proof follows PostgreSQL, backup, guard, and CI paths", async () => {
  for (const path of [
    "docker/docker-compose.yml",
    "docker/pg-dump-cron.Dockerfile",
    "docker/postgres-data-layout-entrypoint.sh",
    "dev-tools/backups/pg-dump-rotate.sh",
    "dev-tools/restores/restore-latest-db.sh",
    "k8s/helm/firemud/templates/stateful-core.yaml",
    "k8s/postgres/pg-dump-cronjob.yaml",
    "dev-tools/tests/postgres-runtime-upgrade-contract.sh",
    ".github/workflows/ci.yml",
  ]) {
    assert.equal(
      classifyChangeScope([path]).postgresRuntimeProofChanged,
      true,
      path,
    );
  }

  for (const path of [
    "design/architecture/README.md",
    "docker/Dockerfile",
    "k8s/helm/firemud/templates/identity-controller.yaml",
    "services/account-service/src/main/java/example/Account.java",
  ]) {
    assert.equal(
      classifyChangeScope([path]).postgresRuntimeProofChanged,
      false,
      path,
    );
  }

  const before = "1".repeat(40);
  const after = "2".repeat(40);
  const compareRequests = [];
  const push = await classifyGithubChangeScope({
    rest: {
      repos: {
        compareCommitsWithBasehead: async (parameters) => {
          compareRequests.push(parameters);
          return {
            data: {
              status: "ahead",
              base_commit: { sha: before },
              merge_base_commit: { sha: before },
              files: [{ filename: "design/architecture/README.md", status: "modified" }],
            },
          };
        },
      },
    },
  }, {
    eventName: "push",
    repo: { owner: "example", repo: "firemud" },
    payload: {
      before,
      after,
      forced: false,
    },
  });
  assert.equal(push.postgresRuntimeProofChanged, false);
  assert.deepEqual(compareRequests, [{
    owner: "example",
    repo: "firemud",
    basehead: `${before}...${after}`,
    per_page: 100,
  }]);

  const relevantRename = await classifyGithubChangeScope({
    rest: {
      repos: {
        compareCommitsWithBasehead: async () => ({
          data: {
            status: "ahead",
            base_commit: { sha: before },
            merge_base_commit: { sha: before },
            files: [{
              filename: "design/operations/postgres.md",
              previous_filename: "k8s/postgres/pg-dump-cronjob.yaml",
              status: "renamed",
            }],
          },
        }),
      },
    },
  }, {
    eventName: "push",
    repo: { owner: "example", repo: "firemud" },
    payload: { before, after, forced: false },
  });
  assert.equal(relevantRename.postgresRuntimeProofChanged, true);

  const failedComparisons = [
    { status: "diverged", base_commit: { sha: before }, merge_base_commit: { sha: before }, files: [] },
    { status: "ahead", base_commit: { sha: after }, merge_base_commit: { sha: before }, files: [] },
    { status: "ahead", base_commit: { sha: before }, merge_base_commit: { sha: before }, files: Array(300).fill({ filename: "design/README.md", status: "modified" }) },
    { status: "ahead", base_commit: { sha: before }, merge_base_commit: { sha: before }, files: [{ filename: "", status: "modified" }] },
  ];
  for (const comparison of failedComparisons) {
    const incompletePush = await classifyGithubChangeScope({
      rest: { repos: { compareCommitsWithBasehead: async () => ({ data: comparison }) } },
    }, {
      eventName: "push",
      repo: { owner: "example", repo: "firemud" },
      payload: { before, after, forced: false },
    });
    assert.equal(incompletePush.postgresRuntimeProofChanged, true);
  }

  for (const payload of [
    { before, after, forced: true },
    { before: "0".repeat(40), after, forced: false },
    { before: "not-a-sha", after, forced: false },
    { before, after },
    { before, after, forced: false },
  ]) {
    let requestCount = 0;
    const incompletePush = await classifyGithubChangeScope({
      rest: { repos: { compareCommitsWithBasehead: async () => { requestCount += 1; throw new Error("API unavailable"); } } },
    }, {
      eventName: "push",
      repo: { owner: "example", repo: "firemud" },
      payload,
    });
    assert.equal(incompletePush.postgresRuntimeProofChanged, true);
    const shouldCompare =
      payload.forced === false &&
      /^[0-9a-f]{40}$/i.test(payload.before) &&
      !/^0{40}$/i.test(payload.before) &&
      /^[0-9a-f]{40}$/i.test(payload.after) &&
      !/^0{40}$/i.test(payload.after);
    assert.equal(requestCount, shouldCompare ? 1 : 0);
  }

  const docsPullRequest = await classifyGithubFiles(["design/architecture/README.md"], 1);
  assert.equal(docsPullRequest.postgresRuntimeProofChanged, false);

  const incompletePullRequest = await classifyGithubFiles(
    ["design/architecture/README.md"],
    2,
  );
  assert.equal(incompletePullRequest.postgresRuntimeProofChanged, true);
});

test("GitHub file-count mismatches fail closed to the complete path", async () => {
  const github = {
    paginate: async () => [{ filename: "design/README.md" }],
    rest: { pulls: { listFiles() {} } },
  };
  const context = {
    eventName: "pull_request",
    repo: { owner: "example", repo: "firemud" },
    payload: { pull_request: { number: 1, changed_files: 2 } },
  };

  const result = await classifyGithubChangeScope(github, context);

  assert.equal(result.runAll, true);
  assert.equal(result.lightweightOnly, false);
  assert.deepEqual(result.affectedServices, ALL_SERVICES);
});

test("GitHub complete documentation file lists retain the lightweight path", async () => {
  const github = {
    paginate: async () => [{ filename: "design/README.md" }],
    rest: { pulls: { listFiles() {} } },
  };
  const context = {
    eventName: "pull_request",
    repo: { owner: "example", repo: "firemud" },
    payload: { pull_request: { number: 1, changed_files: 1 } },
  };

  const result = await classifyGithubChangeScope(github, context);

  assert.equal(result.runAll, false);
  assert.equal(result.lightweightOnly, true);
  assert.deepEqual(result.affectedServices, []);
});

test("GitHub missing file counts fail closed to the complete path", async () => {
  const result = await classifyGithubFiles(["design/README.md"]);

  assert.equal(result.runAll, true);
  assert.equal(result.lightweightOnly, false);
  assert.deepEqual(result.affectedServices, ALL_SERVICES);
});

test("GitHub noninteger file counts fail closed to the complete path", async () => {
  const result = await classifyGithubFiles(["design/README.md"], "1");

  assert.equal(result.runAll, true);
  assert.equal(result.lightweightOnly, false);
  assert.deepEqual(result.affectedServices, ALL_SERVICES);
});

test("GitHub shared paths force the complete path", async () => {
  const result = await classifyGithubFiles([".github/actions/example/action.yml"], 1);

  assert.equal(result.runAll, true);
  assert.equal(result.lightweightOnly, false);
  assert.deepEqual(result.affectedServices, ALL_SERVICES);
});

test("GitHub unknown service paths force the complete path", async () => {
  for (const path of [
    "services/unknown-service",
    "services/unknown-service/README.md",
    "services/unknown-service/src/main.java",
  ]) {
    const result = await classifyGithubFiles([path], 1);

    assert.equal(result.runAll, true, path);
    assert.equal(result.lightweightOnly, false, path);
    assert.deepEqual(result.affectedServices, ALL_SERVICES, path);
    assert.deepEqual(result.affectedModules, ALL_MODULES, path);
  }
});

test("shared modules force every Gradle module, including common-temporal", () => {
  const result = classifyChangeScope([
    "services/common-temporal/src/main/kotlin/example/Temporal.kt",
  ]);

  assert.equal(result.runAll, true);
  assert.deepEqual(result.affectedModules, ALL_MODULES);
  assert.deepEqual(result.bootableModules, ALL_SERVICES.concat("recovery-controller-service", "hosted-environment-identity-controller"));
});

test("shared modules force every Gradle module, including common-redis-contracts", () => {
  const result = classifyChangeScope([
    "services/common-redis-contracts/src/main/java/example/RedisContract.java",
  ]);

  assert.equal(result.runAll, true);
  assert.ok(result.affectedModules.includes("common-redis-contracts"));
  assert.deepEqual(result.affectedModules, ALL_MODULES);
  assert.deepEqual(result.bootableModules, ALL_SERVICES.concat("recovery-controller-service", "hosted-environment-identity-controller"));
});

test("controller and load-testing changes receive their own module checks", () => {
  const controllerResult = classifyChangeScope([
    "services/hosted-environment-identity-controller/src/main/java/example/Controller.java",
  ]);
  assert.equal(controllerResult.runAll, false);
  assert.deepEqual(controllerResult.affectedServices, []);
  assert.deepEqual(controllerResult.affectedModules, ["hosted-environment-identity-controller"]);
  assert.deepEqual(controllerResult.bootableModules, ["hosted-environment-identity-controller"]);

  const loadTestingResult = classifyChangeScope([
    "dev-tools/load-testing/src/gatling/example/Simulation.java",
  ]);
  assert.equal(loadTestingResult.runAll, false);
  assert.deepEqual(loadTestingResult.affectedServices, []);
  assert.deepEqual(loadTestingResult.affectedModules, ["load-testing"]);
  assert.deepEqual(loadTestingResult.bootableModules, []);
});

test("GitHub complete docs and known Account service lists target Account only", async () => {
  const result = await classifyGithubFiles(
    ["design/README.md", "services/account-service/src/main.java"],
    2,
  );

  assert.equal(result.runAll, false);
  assert.equal(result.lightweightOnly, false);
  assert.deepEqual(result.affectedServices, ["account-service"]);
  assert.deepEqual(result.affectedModules, ["account-service"]);
});

test("GitHub rename classification includes both old and new paths", async () => {
  const github = {
    paginate: async (_method, _parameters, mapResponse) =>
      mapResponse({
        data: [
          {
            filename: "design/new-name.md",
            previous_filename: "services/account-service/src/main.java",
          },
        ],
      }),
    rest: { pulls: { listFiles() {} } },
  };
  const context = {
    eventName: "pull_request",
    repo: { owner: "example", repo: "firemud" },
    payload: { pull_request: { number: 1, changed_files: 1 } },
  };

  const result = await classifyGithubChangeScope(github, context);

  assert.equal(result.runAll, false);
  assert.deepEqual(result.affectedModules, ["account-service"]);
});

test("GitHub malformed file entries fail closed to the complete path", async () => {
  for (const file of [{}, { filename: "" }, { filename: "design/new.md", previous_filename: "" }]) {
    const result = await classifyGithubFiles([file], 1);

    assert.equal(result.runAll, true, JSON.stringify(file));
    assert.deepEqual(result.affectedModules, ALL_MODULES, JSON.stringify(file));
  }
});


test("source-only recovery controller is validated without joining runtime services", () => {
  const result = classifyChangeScope([
    "services/recovery-controller-service/src/main/java/example/Controller.java",
  ]);
  assert.equal(result.runAll, false);
  assert.deepEqual(result.affectedServices, []);
  assert.deepEqual(result.affectedModules, ["recovery-controller-service"]);
  assert.deepEqual(result.bootableModules, ["recovery-controller-service"]);
  assert.equal(ALL_SERVICES.includes("recovery-controller-service"), false);
});
