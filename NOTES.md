# Walking route: hand-off notes from the authoring thread (25 Dec 2026)

Read `pr-map.md` beside this for the order of the PRs. The design decisions behind it are FireController messages, so they are not copied into Git.

## Unfinished: #3651's first review

Evidence `review_evidence_2a361c053c13bd922b98a770e0776d1f` (command line, 9 findings, nothing recorded yet). `claude/startup-review-fixes-20261225` holds #3650's head 082f209ee5 merged in, plus a change for every finding:

| Finding | Change |
| --- | --- |
| 0 Quiesce before the hold check | Account's `runtime-and-data.md`: end creator access first, and check again after switching off |
| 1 Advisory lock on a bad binding | `AccountFirstWalkCoordinationQualification` owns the lock before it reads the file; the application integration test covers it |
| 2 Failed sweep is retried | `AccountFirstWalkServingTest` waits for a second sweep |
| 3 Redis users depend on test order | Created before each test |
| 4, 5 Key match and certificate renewal | New `FirstWalkWorkloadKeys`: every new handshake uses the mounted pair, and an unusable pair is refused while the previous one stays. `GrpcChannelFactory.presenting(keys)` does the same for long-lived channels |
| 6 Bind failure | New test in `FirstWalkWorkloadTest` |
| 7 `ABORTED` from World | Reported as `UNAVAILABLE`, which Account repeats |
| 8 Timeout accepted by the World test | Requires `UNIMPLEMENTED` |

It also fixes the `spotbugsTestFixtures` finding in `AccountFirstWalkApplicationFixture` that CI showed on #3652.

Tested on this commit: the first-walk tests of `common-security`, Entity, Game Session and Game Design, and Account's `OrdinaryFirstWalkApplicationIntegrationTest`. The World and Account unit tests passed just before the last small test edits. Code analysis was stopped partway with no failure so far, so it still has to run.

## LOOK and MOVE (75 files)

Unit and integration tests, the Telnet cross-service test and code analysis passed on 111ddd8ec4, apart from two failing tests and two analysis findings that belong to first admission.

## Crash recovery for MOVE (50 files)

Game Session movement, executor and catalog integration tests, World's catalog and migration tests, World's cross-service movement test (10) and the Python tool tests passed. Code analysis has not run on it.

## Commands and traps

- Run Gradle as `FIREMUD_LOCK_GRADLE_WAIT=1 bash dev-tools/validation/run-locked-gradle.sh --continue <tasks>`. Never pipe it to `head`, which kills it.
- Analysis: `-PfullCheck=true spotlessCheck lintMarkdown :<service>:checkstyleMain :<service>:spotbugsMain`, also `spotbugsTest`, `spotbugsTestFixtures`, `spotbugsIntegrationTest` and `spotbugsCrossServiceTest`. CI doesn't print SpotBugs findings; read `services/*/build/reports/spotbugs/*.xml`.
- Integration tests skip silently without Docker and the build cache keeps the skip. Check `skipped=` and use `--no-build-cache`.
- A second public constructor on `GrpcChannelFactory` breaks `registerBean(..., GrpcChannelFactory::new)`, so it has a static factory instead.
- TLS session resumption shows a server the old client certificate. A renewal test needs a restarted listener to force a full handshake.
- A new World or Game Session migration changes pins in the catalog tests, `native_owner_migrations.py`, `stage_world.py`, `kind_smoke_legacy_migration.py` and their tests. Take the counts from a run.
- Command-line review rounds wake nobody: look for `finalized: false` in FireController's `review_pull`.
