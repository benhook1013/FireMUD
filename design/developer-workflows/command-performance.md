# Testing LOOK and MOVE performance

The everyday goal is smooth play for **about 200 players across a few worlds on a small machine**. Watch how long players wait and whether unanswered commands pile up.

For the proposed regional scheduler, at four ticks a second, the target for planning, sealing and dispatching a batch of steps is **80 ms in total**. The planned behavior is for a slower batch to raise the `firemud.regions.slow` counter and for the scheduler to keep the result. Each planning, dispatch or settlement call has a **two-second deadline**. An unanswered MOVE follows the [recovery rules](../architecture/system-architecture-ticks.md#planning-sealing-and-finishing).

## What runs in CI

The checks below run when full CI tests the [affected modules](../architecture/system-architecture-cicd.md#pull-request-runtime-and-preview-chain). Quick checks on stacked PRs compile those modules and their test sources but skip these tests. See the [validation guide](validation-and-runtime-proof.md) for when the `full-ci` label applies.

These tests fail on excess work. Elapsed time on a shared runner is diagnostic.

| Check | What it catches | What it leaves out |
| --- | --- | --- |
| [Game Session](../../services/game-session-service/src/test/java/integration/net/firedevops/firemud/gamesession/region/RegionCommandPostgresIntegrationTest.java) | Counts SQL statements for save, pick, seal and finish for 1 and 50 moves. Checks rows read over 12 ticks with 20,000 idle characters, including when PostgreSQL last collected statistics before they arrived. | World work and network delays |
| [World plans](../../services/world-management-service/src/test/java/integration/net/firedevops/firemud/worldmanagement/service/impl/WorldLookupPlansPostgresIntegrationTest.java) and [batch calls](../../services/world-management-service/src/test/java/integration/net/firedevops/firemud/worldmanagement/tenant/RegionMovePostgresProof.java) | Checks custom and reusable plans with fresh and stale statistics, 20,000 idle characters and one large or many smaller worlds. Counts route and apply statements for 1 and 200 moves. | End-to-end player latency |
| **Planned, not in current CI:** `RegionPlayerLookIntegrationTest`, `RegionLookResolverTest`, `RegionRunTest` and `MovePlannerTest` | With the regional player path installed, a ready LOOK takes one Game Session query and one call to Game Logic, which reads World and Entity once each. MOVE plans and applies the batch once. Planned: the World plan check will also cover LOOK. | The extra calls needed for corrections or recovery |
| [CommandSpeedCrossServiceTest](../../services/game-session-service/src/test/java/crossservice/net/firedevops/firemud/gamesession/CommandSpeedCrossServiceTest.java) | `quick` limits [SQL, transactions, Redis and gRPC calls](../../services/game-session-service/src/test/resources/command-speed.properties) for 12 single moves and ticks of 1 and 50 moves on the earlier engine. Regional ordering, pacing and restart coverage (`regionalWalk`) is planned, not yet implemented. | A capacity estimate or sustained load |

The earlier engine fixture stops after ten seconds without progress, including while queueing a batch one move at a time. It waits for cancelled workers to finish before returning the driver or closing its stores. The test database limits statements to 11 seconds. A 12-second JDBC read timeout covers a silent server. These are per-operation limits, so cleanup can extend past the measurement window.

## When the command path changes

Run the player tests by hand with Docker. The regional driver and the `regionalOneWorld` and `regionalTenWorlds` scenarios below are planned, not available in the current test. Once implemented, run both arrival patterns in one world from the repository root. Use a duration divisible by four seconds.

```bash
FIREMUD_COMMAND_SPEED=regional FIREMUD_SPEED_SECONDS=120 \
  bash dev-tools/validation/run-locked-gradle.sh :game-session-service:crossServiceTest \
  --tests '*CommandSpeedCrossServiceTest.regionalOneWorld' --rerun -i
```

- `regionalOneWorld` sends one command per player per second for 50 players, alternating LOOK and MOVE. Always run **SPREAD** as well as **TOGETHER**. When everyone types at once the engine can combine work that arrives separately during ordinary play.
- `regionalTenWorlds` uses 1,000 players in ten worlds **only to compare versions**. There is no pass mark at that load.
- For the earlier engine, select `steady` with `FIREMUD_COMMAND_SPEED=steady` and set `FIREMUD_SPEED_PLAYERS`, `FIREMUD_SPEED_WORLDS` and `FIREMUD_SPEED_SECONDS` to match the spread run. The optional `full` run measures idle ticks and players who wait for each answer before typing again. That pause can hide a growing queue.

Alternate old, new, old, new on the same machine within the same hour. Machine speed can vary by as much as half. Keep player counts, worlds, command mix, duration and arrival pattern fixed. Record both commit IDs, the machine, commands sent, answers, refusals, outstanding commands each second and latency from the scheduled send time. Compare LOOK and MOVE p99 separately where available. Count commands still waiting at cutoff even if they finish later.

These fixtures start with admitted players. Performance on the Hetzner server, logins, real player connections, items and combat under load remain unmeasured.
