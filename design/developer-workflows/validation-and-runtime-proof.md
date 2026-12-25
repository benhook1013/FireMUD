# Validation And Runtime Proof

Use this guide when selecting or reporting formatting, checks, documentation validation, runtime proof, or smoke tests.

## Code And Documentation

- Java 25 is the build/test toolchain and compile target, matching the production JRE major. Java 25 bytecode is not a Java 21 compatibility target, and compiler and focused-test proof do not replace fresh-image runtime qualification.
- The orchestrator selects required proof by changed boundary. Use focused affected formatting and tests for quick feedback on an implementation or fix, and an appropriate broader integration or merge gate when contract or runtime impact requires it. Independent lanes and helper handoffs alone do not broaden proof.
- Use canonical commands as relevant: `spotlessApply` with the relevant `spotlessCheck -PfullCheck` or `spotlessJavaCheck -PfullCheck` for formatting-sensitive files (these check tasks are disabled unless `fullCheck` is enabled), and `:<service>:check -PfullCheck` or `check` for a broader gate, through the [local Gradle wrapper](#local-gradle-execution) for heavy local checks.
- Do not launch separate Gradle processes concurrently when tasks may share generated-source dependencies; use one combined Gradle invocation or the wrapper's serialized path. Independent read-only checks such as script linting may still run in parallel.
- For focused shell-script checks, from the repository root run `shellcheck -x <scripts>` so sourced repository helpers are followed.
- After adding a Flyway migration, run the owning service's `generateJooq` and independently prove the migration against PostgreSQL with existing-data cases. Prefer declarative preflight constraints when they express the invariant; when necessary procedural SQL is rejected by jOOQ's DDL parser, use targeted jOOQ ignore markers around only that block. Ignore markers do not replace PostgreSQL migration proof.
- Markdown or design documentation changes require `bash dev-tools/validation/run-locked-gradle.sh linkCheck lintMarkdown` and fixes for hygiene failures, including pre-existing failures in the changed scope.
- If CI exposes multiple related failures in one area, stop relying on incremental remote feedback and run fuller affected proof. After branch reconciliation changes the local head or validated scope, re-run the affected canonical proof and record any unavailable or partial local validation.
- A test that runs for ten minutes fails by name with a dump of every thread. If nothing in a service's test JVM starts or finishes for fifteen minutes, `StuckTestGuard` prints the same dump (`STUCK TEST`) and ends that JVM. Start from the dump, not a rerun. The limits are in the root `build.gradle.kts`.
- If a required local gate cannot run, report the unrun check and why. Matching exact-head and exact-scope GitHub CI can satisfy that gate. Publish a coherent checkpoint so CI can run when local infrastructure is unavailable, but not while a Hosted review is running on it (see the `firecontroller-reviews` skill). Use alternative proof only when it materially shortens iteration; do not add a broad mandatory pre-publication proof phase. Local infrastructure unavailability does not authorize starting Docker or provisioning remote resources; follow the user's environment constraints and [remote change authorization](../../AGENTS.md#firm-limits).
- Do not fabricate, weaken, or bypass required proof. Do not claim completion or merge readiness while required proof is missing. Only work explicitly excluded from the merged scope may be deferred; record its owner, missing evidence, and reconsideration trigger.

Optional local Renovate extraction and daemon JDK link maintenance are documented in the [maintenance tools README](../../dev-tools/maintenance/README.md).

## Local Gradle Execution

Run heavy local Gradle proof, documentation validation, and service boot-jar builds through `bash dev-tools/validation/run-locked-gradle.sh <tasks>`; direct `./gradlew` bypasses its cross-worktree serialization and cleanup. It needs Linux with `/proc` and pidfd support and fails explicitly elsewhere. Complete local runtime proofs run inside `--resource-session`, which runtime wrappers enter automatically. Local runs force `--no-daemon`. Under `CI=true`, runs without an inherited resource-session lease are exempt from the local resource guard and run budget. Children with an inherited lease retain local policy and its run budget. Internals are in the [validation tools README](../../dev-tools/validation/README.md).

For a local machine with a shared heavy-job queue, set `HEAVY_JOB_RUNNER` to the optional space-, tab-, or newline-separated executable and argument prefix supplied by its operator. FireMUD enters that queue before its own lock and runtime budgets, clears the variable on the admitted command, and skips re-entry for an inherited resource session. CI and print-only lock queries do not queue; an unset or missing runner preserves the ordinary local path. Exit 75 from the configured queue means the command was not started. Direct installed Kind smoke enters the same queue after argument and checkout qualification, before creating a cluster; the queued command clears the variable before nested Gradle work. Explicit cleanup-only invocations never wait for the queue. A launch already holding the PC-wide queue uses its normal nested-call handling.

| Setting | Default | Effect |
| --- | --- | --- |
| `FIREMUD_LOCK_GRADLE_WAIT` | Unset | Fail immediately on lock contention; set to `1` to wait within one total acquisition budget. |
| `FIREMUD_LOCK_GRADLE_WAIT_SECONDS` | `300` | Positive lock-acquisition budget in seconds when waiting is enabled, shared across all acquired locks. |
| `FIREMUD_LOCK_GRADLE_RUN_SECONDS` | `7200` | Positive local budget in seconds before cancellation begins; increase explicitly for a longer legitimate proof. Unlimited local runs are unavailable. |
| `FIREMUD_LOCK_GRADLE_CANCEL_SECONDS` | `30` | Positive local cancellation grace in seconds before escalation from TERM to KILL. |
| `FIREMUD_LOCK_GRADLE_RESOURCE_DIR` | `${XDG_CACHE_HOME:-$HOME/.cache}/firemud/gradle-validation` | Override only for isolated tooling tests or an explicitly separate resource boundary; changing this directory bypasses contention with the default guard. |

SIGKILL, WSL shutdown, unresponsive Docker, and cleanup exceeding the cancellation grace do not establish successful stack disposal, and an owned process that survives KILL keeps the locks held. State these limits in proof reports, and do not claim complete orphan cleanup beyond the process boundary actually tested.

## Runtime And Smoke Changes

- Prefer canonical scripts under `dev-tools/` over ad hoc `docker compose` loops.
- Redis lease-script validation also follows the owner and registration contract in [Redis Ops Access](../architecture/system-architecture-redis-ops-access.md#coordination-redis-access-rules); this workflow selects proof without redefining that contract.
- For source-built bootstrap or restart behavior, use `dev-tools/verify-fresh-bootstrap.sh` or `dev-tools/verify-restart-state.sh`. For image-tag smoke, use `SMOKE_IMAGE_TAG=<tag> dev-tools/verify-smoke-images.sh`.
- In baseline mode, fresh-bootstrap and image-tag smoke run the read-only `LOGIN` → `PLAY` → `LOOK` flow on both transports. With `FIREMUD_SMOKE_ADMISSION_QUALIFICATION=held`, they qualify the direct backend WebSocket flow and fail-closed gateway and Telnet admission. Restart proof uses its dedicated fixture. Mutation smoke is off, with preconditions in [Testing: player-flow smoke and reset boundaries](../architecture/system-architecture-testing.md#player-flow-smoke-and-reset-boundaries).
- Fresh-bootstrap and image-tag verification clean up their claimed project by default on completion, failure, and handled signals. Restart-state arms cleanup immediately before its first Compose mutation; a preflight refusal before that point retains the original project and claim for the original owner's scoped teardown. Explicit `--keep-running` transfers final authenticated teardown responsibility to the caller retaining the original capability. Automated continuation stays inside one local resource session until final teardown; completed automated stacks must not remain parked. Successful probes with failed or ambiguous cleanup fail the overall invocation, and failed proof keeps its original exit status beside the cleanup disposition.
- Fresh-bootstrap and image-tag teardown are limited to an explicitly claimed run-owned Compose project; restart requires its matching claim. These operations dispose a test deployment, not Coordination Redis reset authority. Use the canonical Redis reset/recovery sequence for Coordination Redis operations.
- Changes affecting runtime behavior, startup, authentication, wiring, migrations, or packaged artifacts require proof that rebuilds and boots fresh images rather than reusing containers or images.
- For the local installed `PLAY` proof on kind, use `dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh` in two steps, each its own heavy-queue run: `build RUN_DIR` makes the bootJars, readiness tests and runtime images, then `run RUN_DIR` proves Telnet and WebSocket, each on its own fresh cluster with its own players and clean-up check. `run` accepts only images that `build` made from the checkout's exact clean commit, with unchanged image IDs and the commit as their source label, so a failed cluster run can be repeated without rebuilding. Use a `RUN_DIR` outside the checkout or in an already-ignored directory with no tracked files; the resolved path is checked before entering the build queue. The build and run use the same local Docker daemon at `unix:///var/run/docker.sock`; `FIREMUD_PLAY_DOCKER` may name the executable or that executable with the exact local `--host` flag. Other Docker endpoints, contexts and arguments are refused before queue admission. Its settings are listed at the top of the script; `test-play-proof.sh` beside it checks the refusals.
- If a local `PLAY` run stops after owner work starts but before its termination receipt, disposal refuses and keeps the cluster. To remove it, run `python3 dev-tools/hosted/account-bootstrap/installed-smoke/run_installed_smoke.py --abandon-run ATTEMPT_DIR RUN_ID`, where `ATTEMPT_DIR` is the attempt's own folder, such as `RUN_DIR/telnet`, and `RUN_ID` is the cluster name in its `scope.json`. It saves the database, Redis files and pod logs in that folder first, deletes nothing if a save fails or an installed store is missing, and records the run as abandoned with an unknown outcome. It refuses in CI and never counts as a passed or verified run. The database dump is taken just before the cluster is paused, so it can miss the last few writes. The database's own files are copied during the pause with the rest, and hold those writes too. The saved files can hold run credentials, so keep them private.
- Treat `77.42.29.156` (`firemud`, runner label `preview`) as preview infrastructure; check live host or runner state before heavier use.

## PR Smoke

PR Smoke runs the real `LOGIN`, `PLAY` and `LOOK` through the installed services, once over Telnet and once over WebSocket. One job builds the PR's images. Each transport is then its own job: it loads that same set, installs it in a temporary Kind cluster, plays, and then proves its cleanup. Telnet enters through the public Telnet listener. WebSocket connects straight to Game Session as the run's fixture, so it does not cover the browser's public route through Gateway. Both must pass. Preview images are published only after that, and they are the images both transports tested. The jobs run `run_installed_smoke.py --transport <telnet|websocket>`; [`play-proof.sh`](../../dev-tools/hosted/account-bootstrap/installed-smoke/play-proof.sh) runs the same proof locally.

When it runs, for a change that affects the running services:

| PR | When |
| --- | --- |
| Into `main`, or labelled `preview:priority` | Every push |
| Into `develop` | Once, when its reviews close |
| Stacked on another PR | Not until it targets `develop` or `main` |

A `develop` PR shows a pending `PR Smoke` status and no `Smoke Gate` until then, so it counts as waiting, not passed. The `run-smoke` label starts the run. For now, add it yourself once the reviews close; take it off and add it again for a fresh run and images of the current merge. While the label is on, every push runs Smoke, so take it off when the run reports. Any later push then waits again and needs its own run. FireController is planned to add and remove the label itself.

After a push to `develop` or `main`, [`smoke-full.yml`](../../.github/workflows/smoke-full.yml) runs the same proof on the exact image digests just built. The commit and branch tags are assigned only if both transports pass.

## Develop Push Reuse

Develop pushes currently run their own validation checks. The merge-push reuse helper ([develop-push-reuse.cjs](../../.github/scripts/develop-push-reuse.cjs)) declines reuse until an immutable source-run proof binds both the actual tested tree and all validation required for that push. A successful PR Validation Gate can cover only selected modules; matching merge parents, PR association, and a run creation time after a retarget do not establish the missing evidence.

## Diagnostics

- If a heavy Gradle run becomes quiet after test execution, use `dev-tools/validation/inspect-test-results.sh <service>` to inspect fresh parsed XML. It is diagnostic evidence, not proof that the task completed cleanly.
- The CI module runner separately requires executed Logging and Social UUID migration proof after a successful full check, with build and configuration caches disabled for those modules. It invalidates that module's generated JUnit XML before Gradle starts and forces its `integrationTest --rerun`, so a skipped/no-source task or retained prior XML cannot satisfy the current invocation. Its explicit `--strict --require-suite ... --require-case ...` inspector mode rejects missing, duplicate, malformed, empty, skipped, failed or errored required reports/cases. Logging uses the published moderation V1003 and report V1008 suites; Social requires every retained-table parameter as well as empty-storage and concurrent-writer cases. This selected-case evidence does not replace the Gradle exit status, prove an unsupported owner capability, or establish live activation. Ordinary inspector calls retain their diagnostic-only behavior.
