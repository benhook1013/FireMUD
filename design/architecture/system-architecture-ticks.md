# FireMUD System Architecture: Tick System and Runtime Design

📄 This document expands on the [Game Loop / Tick Model](./system-architecture-overview.md#game-loop--tick-model) section of the FireMUD System Architecture Overview. It defines how ticks execute, resolve concurrency, handle crashes, and preserve deterministic, fair game logic under load.

Cross-service operations triggered by ticks rely on Redis scripts and gRPC; sagas are unnecessary for these gameplay actions as explained in [Transaction Strategies](./system-architecture-transactions.md).

Automation/timer work is a tick input, not a second tick authority. Game Session owns the authoritative exact `(scriptPatchVersion, scriptPinEpoch)` selection; the [Scripting Scheduler and Timers](./system-architecture-scripting-scheduler-and-timers.md) and [Scripting Contracts](./system-architecture-scripting-contracts.md) own schedule continuity and exact-tuple propagation/fence consequences. This document owns only region execution, fairness, and effect-fence consequences. Routine epoch-fenced script rollback keeps ordinary gameplay ticks running.

> 🔗 For Redis keys, Lua-based atomicity, and operational guarantees, see the [Redis Architecture](./system-architecture-redis.md).

---

## Who Should Read What

The tick system serves multiple audiences. Use these companion docs to jump directly to the level of detail you need:

- **Concepts & invariants** – high-level mental model, fairness, locks, and idempotency rules.  
  See: `design/architecture/system-architecture-tick-concepts-and-invariants.md`.
- **Execution flows** – per-command phases, staging/commit, and cross-region flows.  
  See: `design/architecture/system-architecture-tick-execution-flows.md`.
- **Failures & operations** – crash recovery, replay rules, stuck entries, and design checklists.  
  See: `design/architecture/system-architecture-tick-failures-and-operations.md`.
- **[Testing LOOK and MOVE performance](../developer-workflows/command-performance.md)** covers the step deadlines, CI checks and how to compare two engine versions.

This file provides a **condensed overview and anchor headings** so other docs can deep-link into specific topics. Detailed narrative and worked examples now live primarily in the audience-focused documents.

## Implementation Notes

Under the accepted December amendments, the regional direction keeps waiting commands, sealed batches and committed ticks in PostgreSQL. The Redis staging, staging-specific entity locks, tick metadata and cleanup rules below apply only to the legacy executor that stages in Redis. Operation-specific actor locks, including the [DROP/PICKUP actor lock and MOVE barrier contract](./system-architecture-transactions.md#droppickup-targeting-and-actor-fence-critical-section), remain required. The regional owner still needs the Redis lease and the durable executor fence. The detailed [regional command path](#proposed-regional-command-contract) remains proposed; this direction does not establish cutover approval.

The target-state tick architecture in this document is intentionally broader than the current live runtime boundary.

Current live substrate to keep in mind while reading:

- Target-state `regionId` is an opaque logical runtime-coordination identifier scoped by `{tenantId, gameInstanceId}`. The complete region scope is `{tenantId, gameInstanceId, regionId}`; it is not a World Management numeric row ID, design-time region template ID, room ID, or slug.
- `tenantRegionTag` is the canonical opaque Redis hash-tag projection of that complete region scope. Every region-scoped queue, lease, lock, timer, retry, event, and pending key must include `tenantId`, `gameInstanceId`, and `regionId`; a tenant-plus-region tag is insufficient when two game instances reuse a region ID.
- the live durable ownership and command-status boundary is currently keyed by `{tenantId, gameInstanceId}`, not true `regionId` partitioning;
- the live control-plane/status APIs are `GetRuntimeOwnershipStatus` and the canonical `GetGameplayCommandStatus`; the live scheduler progress feed is `ObserveRuntimeTickProgress` carrying `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)`; `StreamTickHeartbeats` and `GetRegionTickStatus` remain target-state follow-through;
- the live `executorFence` is an opaque generation token used for compare-and-match stale-fence protection, not yet the richer numeric ordering model used in some target-state examples;
- the live `tick_batch` / `tick_effect` substrate is real, and the current gameplay-command manifest now carries current-boundary `enqueueSeq`, `sourceType`, `dueTickId`, and explicit claimed-source state plus digest-checked replay reuse. The live `enqueueSeq` comes from one database-wide sequence; target `entity_enqueue_seq` is monotonic within the entity's current region epoch under accepted [ADR 0065](./decisions/adr-0065-deterministic-fair-entity-tick-scheduling.md). Timer/retry/remote-follow-up source-claim breadth and the cross-region result-return contract described below are also target-state follow-through rather than fully shipped behavior.
- the live Game Session automation handoff carries `scriptPatchVersion`, positive `scriptPinEpoch`, and `scriptPinControlPlaneRequestId` on `EnqueueAutomationCommandIfAbsentRequest`; Game Session compares the tuple with authoritative owner state and rejects incomplete or stale evidence before staging or duplicate replay. Exact tuple checks also remain at the live instance-bound Automation ingress, timer, and work-item admission boundaries. The handoff still lacks `commandOrdinal` and the full Trigger Identity required for target-state per-command diagnostics. Live gameplay staging requires a present, nonblank durable `commandId` before Redis enqueue or durable batch staging, and `TickStagingService` derives `effectKey` as `command:<commandId>`; complete source/target binding and remote final-effect fence proof remain implementation gaps.
- Deterministic command-plan ordering, `planOrdinal`, and command-root allocation are accepted under [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md). The current `tickBatchId`/`effectKey` derivation does not implement that allocation behavior.

---

## Proposed regional command contract

The [26 December decision inventory](../project-management/design-alignment/consequential-decision-inventory.md#post-archive-revisions-of-existing-decisions) records approval of the named amendments to ADRs 0009, 0052, 0058, 0065 and 0071 (PostgreSQL-only regional command and tick storage), and ADR 0056 (Game Session dispatches MOVE to World and owns the deadline while Game Logic plans). Accepted fairness, identity, authority and recovery constraints still apply.

[ADR 0191](./decisions/adr-0191-regional-command-execution.md) is **Proposed - Pending Human Review**. All detailed regional designs in this section and its following subsections through LOOK and contract checks, including their lock, ordering, session, recovery, retention, manual resend and cutover rules, are proposed implementation contracts for review rather than additional accepted decisions. A proposal, schema, receiving RPC or test does not authorize activation.

The acknowledgement in the proposed regional-only flow concerns durable storage of the saved command, not acknowledgement of an allocated work-bearing root `EffectId`. The proposed allocation at seal therefore differs from the existing accepted [work-bearing target acknowledgement boundary](./system-architecture-tick-execution-flows.md). This distinction requires explicit human review under pending [ADR 0191](./decisions/adr-0191-regional-command-execution.md); it does not amend the accepted rule or authorize activation.

The playable-dev path uses this contract for movement, speech, items, LOOK and INVENTORY. A place-dependent command is eligible only once the ones typed before it are done. ADR 0065 still orders eligible commands.

| Owner | Contract |
| --- | --- |
| Game Session | [Forwarding, region ownership, picked commands and LOOK evidence](../../protos/game-session/v1/region_command.proto). [Cutoff, region, session, actor, working command, history, batch and notice tables](../../services/game-session-service/src/main/resources/db/migration/V1094__region_commands.sql). [Actor places, actions and Entity work](../../services/game-session-service/src/main/resources/db/migration/V1095__region_actions.sql). [Commands by actor](../../services/game-session-service/src/main/resources/db/migration/V1097__region_command_actor_index.sql). |
| Game Logic | [Planning and LOOK composition](../../protos/game-logic/v1/region_planning.proto). |
| World | [Route facts, sealed moves, answers, settlement and room reads](../../protos/world-management/v1/region_moves.proto). [Region owner and retained answer sets](../../services/world-management-service/src/main/resources/db/migration/V1081__region_move_answers.sql). |
| Entity | [Room entity and ground reads](../../protos/entity-management/v1/region_look.proto). [Item facts, carried items, changes and settlement](../../protos/entity-management/v1/region_items.proto). |

Game Session V1094 and World V1081 install the tables through Flyway and register them in the services' runtime catalogs. Game Session validates each attached history piece's parent, fixed shape and exact bounds. An unexpected table, detached piece or changed shape fails validation. World retains the V1078 movement receipts, their uniqueness and recovery readers.

[Shared examples](../../services/common-platform-core/src/testFixtures/java/net/firedevops/firemud/common/command/RegionCommandExamples.java) exercise the same inputs and outcomes for each owner. The predicates below describe permitted transitions on validated, scoped inputs. Each service must authenticate its caller, enforce the exact method allowlist, validate the complete player and domain context, and apply the transitions atomically under its own locks.

In the proposed private `playable-dev` configuration, enabling the existing [first-walk settings](microservices/game-session-service/api-contracts.md) selects the private listeners and regional scheduler together. These settings are off by default. Other profiles retain their existing command paths. Keep the existing player path and private-listener boundary until the review, implementation and cutover evidence required by [ADR 0191](./decisions/adr-0191-regional-command-execution.md) are complete. This wiring authorizes neither a private nor a public cutover.

### Saving a group

Game Session owns admission, the durable queue, scheduling, dispatch, retry and the whole tick deadline. The connection holder assigns a canonical UUIDv7, a sequence within the connection generation and the current path number when the player types a command. Send one group of consecutive sequences at a time per generation, in typed order. A skipped lock or lost reply keeps the group in place. Resolve each outcome by ID or retry the group with the same IDs and sequences before sending the next group. Only committed decisions count as settled.

[Admission](../../services/common-platform-core/src/main/java/net/firedevops/firemud/common/command/CommandIntake.java) runs in a short transaction. Use short lock deadlines and release connections before remote calls.

1. Lock regions `FOR KEY SHARE` in ID order, skipping a region whose owner is changing. This lets ticks and other intake run alongside, as set out under [region locks](#region-locks). Then lock sessions and actors for update, each in ID order. Check the installed region epoch, opaque fence and owner count, then the served session, open binding generation and front-end generation, then the next positive sequence. A wrong owner or stale binding changes nothing. On a definite wrong-owner answer refresh the route and resend the original IDs. Ahead of the next sequence is a GAP. At or below the last settled sequence is REPEATED. Neither settles a sequence, takes a place or breaks a path.
2. Take `FOR SHARE` on the single durable ID cutoff after the other locks and hold it through commit. `FOR KEY SHARE` would let the cutoff advance. Fail closed on a missing cutoff. Check UUIDv7 time against the cutoff and fresh database time, including on retries. Never execute an expired ID or one beyond the future allowance. Look up tenant, game instance and ID in both working rows and history in the same snapshot as the locked sequence. Require the same subject, actor and 32-byte SHA-256 fingerprint of the versioned normalized request. Return a match without charging a place. Never reveal a mismatch's status.
3. For a new ID, refuse place-dependent commands at or below the actor's broken path as an earlier step failure. Check capacity and reserve one place under the same locks. A matching non-null group key lets the new command reuse the place of that actor's WAITING player command. On acceptance, release the old place, record NOT_APPLIED with reason REPLACED and save the replacement in one transaction. Group replacement never displaces sealed work. Allocate the next persistent actor order under the actor lock. Set the first eligible tick no earlier than the next tick this transaction read. A tick may close before the command commits, so this is a lower bound. The next open tick picks the command up. Store the nullable realm for planning and the original connection server, session and generations for output. Acknowledge only after commit.
4. Settle the next sequence for an acceptance, a matching existing record or a definite refusal (refused ID, no place or earlier step failed). A definite refusal of place-dependent input breaks its own path in this transaction. Never settle a gap or a repeated sequence.

REPEATED and an authorized status lookup both return a matching stored record, even for an expired ID or when a database clock correction puts a saved ID beyond the future allowance. Both are read-only. Validate the UUIDv7 and request content and require the scoped subject, actor and fingerprint match before revealing any stored result. Refuse an unknown ID beyond the future allowance. For an otherwise valid request with no working or history row, only a replay under the sequence lock can prove refusal.

| Missing ID | REPEATED under the settled sequence lock | Standalone status |
| --- | --- | --- |
| Within the admission window | `REFUSED_NEVER_SAVED` | `UNKNOWN` |
| Past the cutoff | `EXPIRED_UNKNOWN` | `EXPIRED_UNKNOWN` |

A status miss cannot settle the group. `EXPIRED_UNKNOWN` from a replay under the sequence lock does let the holder move on, because that sequence is already settled. The holder reports the outcome as unknown, never sends that command again under a new ID by itself, and continues with the next sequence in the same connection generation. `EXPIRED_UNKNOWN` from a standalone status lookup does not. Never infer that a timed-out step failed. For example, NORTH is refused and EAST on the next path is saved. The group reply is lost. While the IDs are in the window, retrying the same group returns the refusal for NORTH and EAST's original record, so the holder can advance without saving either again.

The [command transitions](../../services/common-platform-core/src/main/java/net/firedevops/firemud/common/command/CommandTransitions.java) fit the [command status lifecycle](decisions/adr-0016-canonical-gameplay-command-status-lifecycle.md). Input before save is volatile. A saved WAITING row survives a pre-staging crash and remains work to recover. WAITING can become IN_BATCH or end as NOT_APPLIED with an explicit reason (canonical ABANDONED) only when the locked record proves it is unclaimed and unapplied and the applicable lifecycle permits cancellation. The same conditional transition competes with sealing, so only one wins. LOST_BEFORE_STAGING with NOT_APPLIED is reserved for proven-lost, unbound ACCEPTED_VOLATILE input under the accepted lifecycle; a surviving saved command is not lost. Durable intake follows its feature-specific replay or post-abandon re-drive contract. IN_BATCH finishes as APPLIED with the new location version, REFUSED with a reason, or NEVER. Release capacity once on a terminal transition. A timeout proves no outcome.

### Region locks

One region row has three users, and only an owner change may stop intake.

| Work | Region lock | Runs alongside |
| --- | --- | --- |
| Intake and every other producer of due work, on ACTIVE regions only | `FOR KEY SHARE` | Intake, ticks and session changes |
| Pick, idle, seal, finish, retry and stall, plus opening, transferring or ending a session, breaking a path, and entering `CLOSING` | `FOR NO KEY UPDATE` | Intake |
| Installing an owner, asking its holders about waiting commands and activating it | `FOR UPDATE` | Nothing |

Intake must not take `FOR SHARE`. With steady typing some intake always holds the region, so every pick would skip it and its clock would stop.

PostgreSQL lets new intake join while an owner change waits, so that wait could last as long as people type. An installation by a new owner therefore first commits the region as CLOSING under its recorded owner. Intake then answers from an unlocked read, and the owner change waits only for intake already under way. The change itself records the new owner and moves the region to SETTLING, and only that owner's activation makes it ACTIVE. Repeating an installation that already committed changes nothing. In the existing implementation, entering `CLOSING` belongs to the update row above, and subsequent owner installation belongs to the separate installation row. Intake rechecks the recorded state and owner after acquiring its existing lock. This is a serialization requirement, not a fairness or time-to-close guarantee. The accepted [ADR 0052](./decisions/adr-0052-redis-liveness-lease-with-durable-executor-fence.md) governs the existing contract; [ADR 0191](./decisions/adr-0191-regional-command-execution.md) remains proposed.

The prior owner can finish its sealed batch in a CLOSING region but can never activate it again, however late its request arrives. If the installer stops between the two steps, the next installation starts from the prior owner. Should that owner still hold a lease, it withdraws at its next discovery scan, so the region never stays closed.

A transaction waits at most 500 ms for a lock. A shorter wait rolls back and repeats whole groups under load, which costs more than waiting.

The region lock no longer keeps intake away from a tick, so the session and actor locks do. Everyone takes the region first, then sessions, then actors, each in ID order. When selection must refuse a waiting command, it locks the session and actor, skips busy ones until the next tick, and checks that the command is still waiting before releasing its slot. Seal locks the picked actors, and nothing in it touches a session. Finish and a path break lock the sessions and actors they touch. Each then reads the commands in a later statement, whose fresh view includes whatever intake saved while it waited. A step saved during a finish is therefore paced or dropped by that finish, and a command being replaced is either sealed or replaced, never both.

### Sessions and path numbers

The same server can keep a PLAY connection across a verified local regrant in the same region epoch. After it verifies installation and the fence in a higher epoch, it retires the old PLAY connection and its unsent input. The player stays signed in and must use PLAY again. Settle old commands and complete admission teardown under the existing recovery rules, including when the first installation reply was lost.

Keep the front-end generation across same-epoch installations only when the exact prior owner matches. Retain that predecessor alongside the proposed fence so an uncommitted retry cannot hide a lost installation reply.

When output stops for a transfer, release the exact socket registration so an abort can reopen it. Its absence alone cannot confirm a notice. Check the committed binding for replacement or teardown.

Create the session row when the binding opens and refuse intake if it is missing. Keep the actor row across empty queues, owner crashes and connection changes. Transfer closes its old binding generation before the final transfer step, then opens the new generation on success or restores the old one on abort. The sequence belongs to the binding. The actor order, pace, saved commands, original output addresses and path survive. Suppress output to superseded bindings. A successor sees the character's movement and resumes at the greater of the last path and broken path plus one.

Under [ADR 0133](./decisions/adr-0133-fresh-edge-reconnect-without-client-input-replay.md#already-admitted-work-and-reconstruction), a saved move remains eligible under its original identity when the connection drops. For example, if the player loses their connection after Game Session saves NORTH, the step can still happen under the usual execution fences. Reconnecting never resubmits it. The same rule applies to other durably admitted commands.

On ENDED_BY_ACCOUNT, UNCONFIRMED, CONTINUITY_OVER, LOGOUT or DISCONNECTED, mark the session ended. When Account ends an admission, start closing the socket and end the registered regional generation without waiting for a running command or its LOGIN borrower. If PLAY has yet to return, retain the pinned opening address for cleanup when the attempt drains. If a disconnect already started closing the connection, still record this end for the exact original generation. DISCONNECTED closes intake and leaves saved commands charged to the original binding until they finish. An independent end such as ENDED_BY_ACCOUNT can still settle waiting work for that binding before it drains. Under the region lock, mark a waiting command NOT_APPLIED only when an independent lifecycle reason permits cancellation and the locked record proves the command is unclaimed and unapplied. Record that reason. Finish sealed work, suppress its output and notify teardown for that generation only when the last sealed batch finishes. A local NOT_SERVED from `AdmittedSessions.current` means only a lookup miss. Refuse new input there and consult the actual holder. Never send NOT_SERVED as an end reason.

A session owes teardown only when it has an end reason, zero places used and verified absence of sealed work for that binding generation. Scan for these rows on startup and takeover and recheck all three conditions before notifying teardown. Acknowledgement deletes the drained row by scope, session ID and binding generation. A repeated acknowledgement is harmless. Opening another session for that character waits for deletion. Only transfer can replace a live binding in place.

On region handoff ask the governing connection holder about waiting commands. It checks service in memory. Measure elapsed time from the first query to that holder on the local monotonic clock. Retrying the same holder does not restart the clock. Under the actor lock recheck the queried session and generations before acting. Hold during transfer and ask the successor if control changed. SERVED keeps the work. GONE and a proven front-end restart keep saved work. NO_REPLY holds activation for up to 50 seconds and then also keeps the work. Keep the saved work recoverable under its original execution and reconciliation rules.

A proven server restart still requires a separate lifecycle reason to cancel work. Only unclaimed, unapplied waiting commands from the lost front-end generation of sessions that did not transfer are eligible. Match the original connection server, session, binding and front-end generation. Record the explicit NOT_APPLIED reason. For each step cancelled during handoff, break its path and queue the notice before a returning holder can continue that path. Advance the actor’s broken path to the greatest such path before writing the notices. Commit the results, capacity release, path breaks, notices and activation together.

Only steps are paced. When a step succeeds, save its tick and the earliest next step tick on the actor. Use the successful step's sealed delay rounded up to whole ticks, with a minimum of one tick. Both newly admitted steps and steps already waiting at finish must wait until the latest of the next tick, their own due tick and that saved tick. A step at tick 10 with a one-second delay and 250 ms ticks allows the next step at tick 14 even if the next step has a different delay. Empty queues, transfers and failed steps preserve this timing. Clear both step ticks on an epoch change.

A failed step, damage or combat start breaks the affected path. In the same transaction (finish for a step), write `broken_path = greatest(broken_path, failed_path)` under the actor lock, drop waiting place-dependent commands on the failed path and lower paths, and write the broken path for the current holder as described under [delivery](#delivering-results-and-path-breaks). Refuse later arrivals on broken paths. A notice for path n advances the connection to the greater of its current path and n + 1. A step back increments the path at typing, consumes the actor's turn and drops only lower waiting paths on acceptance. Refusing the step back breaks its own path without dropping older waiting work. Never cancel sealed work this way.

### Commands without a player session

Every command requires an actor. A working row with `source_kind = 'PLAYER'` requires subject, session ID, binding and front-end generations, session sequence, connection server and path number together. All seven are null for any other source. History allows a null subject. A result version is optional for APPLIED except that finish must verify it for a successful step. Other outcomes carry no version. Release a place only when the command has one.

The [current Game Session implementation](microservices/game-session-service/runtime-and-data.md#regional-command-storage) picks and seals player actions. It supports step-back path changes, sessionless storage, cancellation, service notices and cleanup. Step-back execution, timers and effects still need their own planners. If selection finds unsupported due work, it marks that region STALLED and leaves its clock unchanged. A sealed batch awaiting either participant follows the [retry rule](#planning-sealing-and-finishing).

### Choosing work and advancing idle ticks

The full scheduler must support pick, seal, idle, finish and cleanup without a session. Use the same eligibility query for pick and idle. For each actor, determine the eligible place-dependent candidate by taking the first waiting command in that dependency queue by actor order alone, across priorities and due times. Test that head's first tick only after choosing it. A higher-priority HIT behind a paced NORTH cannot pass it or keep an idle clock from advancing. Place-independent work has its own order per actor and lane. This head check filters eligibility; it does not replace the accepted priority ordering among eligible candidates. Apply [fair scheduling](decisions/adr-0065-deterministic-fair-entity-tick-scheduling.md) using the [persisted ordering tuple](#scheduling-lanes-and-phase-order) with actor order as `entity_enqueue_seq`, at most one intentional action per actor and reserved effect capacity. Include timers, retries and follow-ups.

Every producer of due work first takes the [intake region lock](#region-locks). For idle, lock free due regions and check eligibility in a second statement with a fresh view. Work that commits after that view waits for the next tick. Require the current lease, matching owner, active state, immediate next tick and no open batch. If nothing is eligible advance only the clock. Retry busy regions within milliseconds.

The region's `(region_epoch, last_tick)` is the latest committed progress. Every tick through that number has committed. Update it in the idle transaction and return the regions and ticks advanced. Paused and stalled regions stand still. Use `gs_tick_notice` for command answers, path breaks and lines for other players.

With timers, each owner will send the latest progress for many regions in one call about once a second and immediately after takeover or reconnect. Skipped numbers are normal. The next send replaces a lost one.

### Planning, sealing and finishing

Pick once in a short read. Record the owner, tick and ordered immutable commands with revisions. SAY, WHISPER, GET, DROP, PUT and TAKE wait behind earlier steps and place commands. TELL, WEAR and REMOVE keep their own order independently of walking speed. Each consumes one turn, with no step delay or replacement group. AFK changes the connection's away mark immediately. Any other command clears it.

PLAY records the room, location version and lifecycle epoch issued by World. PLAY and a successful step finish replace the actor's place only for a higher (lifecycle epoch, location version) pair. A late refusal of an older route leaves a newer confirmed place alone. Keep the old movement engine off for that world. All subsequent moves, including future staff actions, must go through the region. Include the place with each speech and item command. Supply Game Logic with the visible connected actors in the relevant rooms and the exact same-world name match for TELL. Never give it connection addresses. After World refuses a route as stale, Game Session's record of that player's place is unconfirmed until their next successful step or PLAY. Until then they are in no room for SAY, WHISPER or LOOK, neither speaking, hearing nor listed, and their item commands are refused. TELL still works both ways.

With no database connection held, Game Logic plans the whole tick from the state before it. Read route facts from World for steps and item facts from Entity for item actions at most once each, in parallel under one deadline. Return one bound plan per pick with cost and a route, an item change, speech listeners or a refusal. Game Session dispatches sealed item changes to Entity. That and the item read are [proposed for ADR 0056](decisions/adr-0056-one-hot-path-fan-out-owner.md#proposed-revision-of-27-december-2026). A step also carries its delay. Speech needs no participant call. This is a temporary gap: regional speech does not yet go through Social & Groups for chat mutes, bans and history ([ADR 0146](decisions/adr-0146-owner-local-moderation-enforcement.md), [ADR 0147](decisions/adr-0147-explicit-communication-classes-and-owner-delivery.md)), and it must before anyone but the owner plays.

[Seal](../../services/common-platform-core/src/main/java/net/firedevops/firemud/common/command/BatchTransitions.java) under the [region and actor locks](#region-locks) for the same owner and tick with no open batch. Keep only unchanged WAITING picks in order. Never substitute a later command. Omission is safe only for independent plans. Replan dependent operations. An empty seal consumes no tick. Recheck eligibility and pick again on this tick if needed. Otherwise persist fairness for actual members, original zero-based batch ordinals, local refusals, one root effect UUIDv7 per step or item change and the exact ordered subsets for World and Entity. Local refusals and speech occupy ordinals without effects or participant members. A batch of only these finishes locally.

Store a [World manifest](../../services/common-platform-core/src/main/java/net/firedevops/firemud/common/command/MoveBatchContract.java) and an [Entity manifest](../../services/common-platform-core/src/main/java/net/firedevops/firemud/common/command/ItemBatchContract.java) for the respective nonempty subsets. Each has a count and a distinct version tag. The format fixes field order, big-endian integers, 16-byte UUIDs and UTF-8 strings with 32-bit byte lengths. Tenant and instance occur once in the header and must match every player. Realm absence uses a nil UUID. SHARED and ISOLATED use byte values 0 and 1. Trace `request_id` is excluded. The wire digest is lowercase `sha256:` plus hex over the entire versioned manifest. SQL keeps the 32 digest bytes. Replay the same sealed bytes and identities. Never reconstruct the subset from current queues.

Revalidate the Redis lease after installing the fence and before every send. Dispatch the two subsets in parallel. Reserve one attempt for the round, including when both need a send. Retain verified replies and retry only unanswered participants. A missing answer from either service holds the tick and counts as an outage for retry timing. Once dispatch may have happened, the outcome remains unknown under [ADR 0076](decisions/adr-0076-failure-class-specific-durable-tick-retries.md). Keep the batch open and repeat only the exact sealed subset with the same batch ID, effect IDs and digest. Keep the same owner for an Apply retry. After a change of owner, use [settlement](#ownership-settlement-and-retention).

Wait 250 ms after the first unanswered attempt, then 500 ms, 1 s, 2 s, 4 s and 5 s thereafter. Alert after the third unanswered attempt. Measure age from `gs_command_batch.sealed_at` using PostgreSQL time. Preserve the seal time, `attempts` and `last_attempt_at` across restarts and ownership changes.

Stop automated retries and mark the region STALLED if the batch remains unanswered 24 hours after sealing or exhausts the 17,284 sends allowed by that schedule, including the first. On contradictory evidence such as a mismatched digest, Game Session writes the stall before returning from the call, even if the Redis lease was lost. PostgreSQL checks the exact installed owner under lock. If this write fails, the scheduler retries only the stall while that owner remains installed. In both cases keep the batch open for reconciliation, leave its tick uncommitted and never report that the command failed.

Record the reason on the open batch in `gs_command_batch.retry_state`. It starts null. Only a stall at the age or attempt limit qualifies for EXHAUSTED. Record CONFLICT for contradictory evidence. A conflict never permits a manual send.

Manual resend is proposed under pending ADR 0191, not authorized or implemented. The accepted [operator write ingress policy](./system-architecture-overview.md#architecture-decisions-canonical) requires external tick-remediation mutations to enter via Gateway through Logging & Admin for validation and audit. A direct database authorization mechanism would be a separate proposed policy exception requiring explicit human approval, with the exact held batch and separately provisioned operator authority unavailable to Game Session. The [SQL proof](../../dev-tools/validation/test-region-command-contract.sql) shows the separate roles and grants. That test proof does not authorize a policy exception. This proposal grants neither role provisioning nor a resend; absent qualified audited authorization the region remains STALLED.

Under the pending proposal, and only after a qualified audited operator grant, Game Session would verify the current lease and installed owner with the exact open batch before sending. Atomically change MANUAL to SENT and increment `attempts` once, leaving every other header field unchanged. Commit before sending the identical sealed subset. If the worker stops after consumption or no answer arrives, return the batch to EXHAUSTED and the region to STALLED. Only a fresh operator grant allows another send. Finish a verified answer normally and clear the retry state at the next seal. No player-facing resend API is proposed; the operator authorization and audit boundary remains mandatory.

Finish requires the current writer, this exact open batch in the same epoch and the immediately preceding committed tick. Join all required World and Entity answers with local refusals and speech in ordinal order. Advance the work tick only for a service with members. Commit all results, command and actor updates, service work ticks, region watermarks, closed batch and tick notice together. Every terminal transition deletes the working row and inserts one immutable history row in that same transaction. Retain identity, fingerprint, effect, tick, batch, ordinal, completion time and result. Discard the request and scheduling fields. Keep requests and manifest immutable until finish. Clear each finished manifest and retain its digest on the batch header until the next seal replaces that header. History carries no session, generation, server or path.

The region keeps `last_finished_batch_id` across idle ticks and the next seal. For a repeated finish, read the actual terminal results in order by tenant, instance, region, epoch, tick and batch ID. Require the complete original membership and ordinals before returning the stored outcome. The last ID alone cannot prove the answers. Never write twice, touch the next batch, or manufacture success if evidence is missing. A repeated finish creates no notices and reconstructs no addresses. Later status requests by command ID read the stored result. Keep all pieces needed for outstanding recovery. Outside the retention promise missing results are unknown.

### Delivering results and path breaks

In the transaction that ends commands with output due or breaks a path, insert one `gs_tick_notice` per recipient in a single statement. This covers finish, session end where output remains allowed, a path break, group replacement and epoch change. Each UUIDv7 notice records scope, region, epoch, optional tick, recipient kind and name, creation time and a serialized `TickNoticePayload`. Delivery needs no history lookup and never prevents dropping a piece.

A command answer carries the command ID, terminal state, reason and, for an applied move, the new location version and destination room. Send a player's answer to its original connection server, session and generations. Never redirect the answer to a successor.

Include typed lines for other players only on success. Store one copy of each spoken line per server with tick, ordinal and recipient indexes into the notice's list of exact connection generations. A `TELL` can reach another region of the same world, so the list also names a listener's region when it differs. Compare ticks for repeats only within one source region and epoch. The speaker's answer can reference the same line. Use the sealed listeners for speech. Show departures to those remaining in the old room and arrivals to everyone else in the destination after the tick. Skip movement and item lines in rooms over 100. Store speech text only in the live command and notice. Never put it in logs, history, metrics or errors.

At seal, Game Session records the listener’s region, server, session and both connection generations alongside the private speech plan. Finish and recovery omit a listener whose current address differs. They keep every other sealed listener, however crowded the room has become, and still deliver the line, with its speaker's name, if the speaker has disconnected. A mover who has disconnected is no longer shown in the room, so their saved step or item command produces no line for others. When counting the destination crowd, include arrivals and allow for every departure from the room. If an away update loses its reply, the next command must write the requested mark for the exact holder again.

Deliver other players' lines at most once in tick order. Discard them after ten seconds or when the connection is gone. Combine a tick into one socket write with the player's own answers first. An answer that must wait for an earlier command holds back neither the answers before it nor the other players' lines. When 16 writes are pending, drop only lines from others and report the gap once when space returns. Queue acceptance confirms delivery.

Every transaction that breaks a path also writes the broken path for the holder on the locked session row, even after transfer or when damage breaks a path with nothing waiting. Include it in an answer for that holder if there is one. Otherwise write a `CONNECTION` entry with only the current holder and broken path. Omit the command ID. For example, if NORTH from the old connection hits a wall after reconnect, the new connection advances its path without receiving NORTH's reply.

- For `CONNECTION`, check the addressed session and both generations. Apply the greatest broken path even on a repeated delivery. Answer only a command ID that has not already been answered. An entry without an ID only advances the path. Retry until the server confirms delivery or every remaining holder is proven gone or superseded, then delete the notice.
- For `SERVICE`, entries omit the holder. Delete the notice only on confirmation by the recipient.

### Ownership, settlement and retention

Game Session increments its persistent owner count by one on every installation, even across epochs. Each new fence is opaque and compared only for equality. At installation alone, also record `owner_server` and a separate non-secret `lease_token_correlation`. Use these to recognize a committed installation after a lost reply without increasing the count again. Never store the lease token or derive the fence from it. Ordinary ownership checks compare epoch, fence and owner count. Always settle World on installation. Settle Entity during takeover only for an open Entity subset. Otherwise settle Entity in the background before picking any items for that owner. Only an open subset can have an unresolved change. A finished subset already has answers or is covered by Entity's watermark.

While Entity is unavailable before seal, leave item commands waiting. The owner repeats its own settlement in the background, and items count as ready again only once Entity answers it. Other players can walk and talk. The same player's later place commands wait behind a blocked place command. After five seconds refuse the unsealed item command without breaking the path. An already sealed item batch still holds the tick. Within each service, Apply and Settle lock the same region until commit.

- Apply verifies the sealed subset and digest. For a known batch ID return matching stored answers regardless of current owner or world lifecycle. Refuse a digest conflict. For new work require the exact installed owner (a missing row means wrong owner) and a tick above this epoch's last batch tick. Validate active world, lifecycle, source version, room and exact exit. Commit all answers, successful location changes, receipts and the batch watermark together. In the existing V1078 movement receipt, store the positive owner count in `executor_fence` and the batch digest including its `sha256:` prefix in `request_digest`. The digest binds the exact opaque fence, which remains on `world_move_region`.
- Settle with a higher count retains stored answers or records NEVER for unanswered members and installs the new owner atomically. Counts may skip owners that never reached World. An equal count requires the same installation and subset ID and digest, or the same empty installation. Return the original answers. Reject a lower count. Send `nothing_for_world` or `nothing_for_entity` only after the installed Game Session owner checks that there is no open subset for that service. Finish a batch without a subset for either service locally.
- A new owner must settle and finish an open batch **in its original epoch** before changing epochs. Reject a different-epoch open batch. Install a higher epoch only with no open batch and an empty World settlement. Settle Entity in the background for the new epoch. Reset Game Session's tick, batch and work watermarks and each participant's last batch tick to -1 so tick zero is legal. Reconcile every waiting command under its original epoch and the [old-epoch evidence policy](./system-architecture-tick-failures-and-operations.md#inconclusive-old-epoch-reconciliation-policy) before reopening. A conclusively unclaimed, unapplied waiting command that cannot remain valid may end as NOT_APPLIED (canonical ABANDONED) with an explicit reset reason where its lifecycle permits it. Inconclusive work stays fenced and pending reconciliation; do not mark surviving durable rows LOST_BEFORE_STAGING or silently rebind them. Clear actor last served to -1 and last successful step to null when the actor changes epoch. Preserve actor order, binding, sequence and path numbers. Break cancelled steps’ paths and queue the notices in the same transaction as the results and watermark reset.

For the current player queue, admission writes an ordinary PLAYER action with a charged session place, actor order and sequence. Only seal can bind that row to a batch and effect, dispatch requires the committed seal, and no transition unseals a member. Under the exclusive region lock, check that the last batch header and completion watermark agree, then account for every working row against the locked actors and sessions in its original epoch. A matching WAITING row with its original admission evidence, no claim or competing outcome and a verified binding or transfer is still unclaimed. A missing batch pointer alone proves nothing. An unfinished restore, incomplete evidence or work requiring another intake contract blocks the transition. A feature with durable intake needs a distinct, identifiable source and its own recovery rule before sharing this queue.

World keeps exactly two answer slots on its locked region row. Each holds a batch ID and the complete serialized `MoveBatchAnswers`, including the digest. Search both before live checks. A fresh Apply replaces the latest slot only. A higher Settle with moves atomically sets both slots to its answer, while an empty installation clears only the settled slot. Replays change neither slot. The current owner's settlement therefore survives subsequent applies. Only a finished batch can be displaced because Game Session cannot seal again until finish commits. Older unretained sends get a stale tick or wrong owner, never an invented NEVER. Keep the epoch and tick watermark even after answers are replaced.

Entity uses the same two slots with `ItemBatchAnswers`. They are the sole apply-once record for these changes. Apply in ordinal order. Check the expected holder and version for an individual item and the remaining quantity for a stack. A refusal leaves earlier changes intact. A create member awards the specified quantity exactly once and has no player command.

### Command retention and recovery

Game Session configures two windows, initially two hours each. Admission uses the timestamp in the command ID. Result retention starts at completion. Pre-create 15-minute history pieces partitioned by range on `command_id` using the UTC millisecond prefix of UUIDv7 and half-open bounds. No foreign keys enter or leave history. Monitor missing pieces and cleanup lag. Run cleanup periodically. Before starting Game Session on a restored database, set `gs_command_cutoff.restore_pending` to true. Continue preparing pieces so unfinished work can still complete. Clear the flag only after reconciling the common restore point, sender fences, work and outstanding references.

1. Advance the cutoff in its own short transaction to the greater of the stored value and database time minus the admission window. Commit before considering a drop. Clock rollback or extending the window cannot lower it. Consider only pieces with exclusive upper bound at or below the committed cutoff.
2. In one consistent view skip the whole range while any working row can finish into it or an effect, recovery, reconciliation or hold refers to it. Serialize reference changes with cleanup. Respect [service retention obligations](decisions/adr-0163-service-owned-retention-classes-with-cross-service-safety.md).
3. After no further insert can enter the piece, require its newest completion to be at least the configured result window old. A move sealed at 10:01 and finished at 13:00 must have a place to finish and keep its answer until at least 15:00.
4. Drop the whole eligible piece using a short lock timeout. Retry busy pieces later.

### LOOK and contract checks

Only the original holder receives a successful move's notice. While an inherited step blocks LOOK, the successor rechecks within the original two seconds even if the player types nothing else. Save and finish notifications and timed checks share a limit of six Game Session snapshots, leaving four reads for World and Entity including a room correction. The last inherited check still runs when the successor has an unanswered, paced step. Each SQL statement uses at most the remaining LOOK time. Expiry settles the request once, even during a blocked read. A late LOOK cannot display an old snapshot or overwrite a newer move, even one back to the original room. If the room revision changes during the read, the room must still match and every intervening change must come from a step notice on this binding covered by the snapshot.

After a successful step, the original connection queues one answer with the move line followed by a brief view of the destination. Set `firemud.movement.post-move-look-enabled` to `false` to send only the line. A refusal never requests a view. A numbered step refused before storage has no notice. Queue its reply after all earlier steps have reserved their output positions. Everyone moved by one notice shares one read, in groups of up to 64 players. It starts when the notice arrives and has one second. Each player is still checked at their own applied room and version, and one player without a view does not affect the others. A failed or late read, a different room or a newer move leaves the original success line intact. Neither the move nor the read is repeated to recover a missed view. A duplicate notice cannot reserve another answer. An explicit LOOK that sees a finished step waits for its notice to reserve output, within the original LOOK deadline. A later step waiting for its pace does not delay this answer.

Typed LOOKs keep their own Game Session snapshots and admission slots. If one Game Logic call is already in flight for the same region, epoch, committed tick and World and Entity work spans, the overlapping reads share the next call. The first reader starts immediately. Nothing waits for a batch to fill. Each player keeps the original two-second deadline. Skip cancelled and expired readers before dispatch and send the earliest remaining deadline downstream. Check each answer against its own request before delivery. A correction repeats only that player's read, and a disconnect cannot cancel another player's call.

The connection holder tracks preceding unanswered commands, including unsaved input. LOOK and INVENTORY recheck after each save and finish. Wait only for unsaved, sealed or next-tick-due commands. INVENTORY needs only the Entity proof. At timeout, LOOK reports a step under way without showing an old room; INVENTORY reports a command under way. In one read obtain the common scope, epoch, room and finished tick, each service's last work tick and coverage of the intervening idle span. For LOOK, Game Logic reads World and Entity in parallel. Each proves its own work through that span and the common floor with an independent component version. A LOOK room correction returns to Game Session, which repeats the snapshot and both reads once for the corrected room. INVENTORY reads only Entity.

From the repository root, run the [SQL examples](../../dev-tools/validation/test-region-command-contract.sql) and [steady storage check](../../dev-tools/validation/measure-region-command-contract.sql) against disposable PostgreSQL clusters. The scripts read the table definitions from the Flyway migrations and leave service catalog setup to the integration tests. The [input generator](../../services/common-platform-core/src/testFixtures/java/net/firedevops/firemud/common/command/RegionCommandStorageSample.java) uses the actual manifest and notice encoders. Run each layout for three ten-minute windows at 500 moves per second, with one busy region and with 100 regions receiving one or two moves each per tick. Count all Game Session working and history files including indexes and TOAST under normal automatic vacuuming. Report WAL separately. The budget is 600 bytes per retained command plus 110 MB for working tables. This measures storage, excluding World and service throughput.

### Regional scheduler and move planner

The playable-dev composition imports Game Session's `RegionalSchedulingConfiguration` and Game Logic's `RegionalPlanningConfiguration` together. These components have no independent activation switch. Startup rejects a second tick scheduler. Game Session supplies the command store, a separately connected recovery store, the assigned regions and connection-holder callbacks. Game Logic binds both methods of the private planning service on one mutual TLS listener. Only Game Session in that namespace can call it.

One [server clock](../../services/game-session-service/src/main/java/net/firedevops/firemud/gamesession/region/RegionScheduler.java) discovers assignments at startup and one second after each periodic scan finishes. On the single playable-dev server, a replacement also checks for newly installed regions every five seconds. Its predecessor could have installed one after the startup read. This adds candidates only. Each still requires normal lease acquisition and settlement. It groups up to 128 due regions for selection and idle advancement, retries a skipped lock in milliseconds and isolates a failed group on retry. It rotates among worlds, taking the oldest due region in each and limiting parallel work for each world. A late tick advances by one interval. When more than a second behind, the scheduler bases the next interval on the current time and still advances the tick number by exactly one. No player command starts a tick. The default `firemud.regions.interval-ms` is 250. A different interval is valid only to finish an open batch at its original cadence. The scheduler checks the assignment again after finishing that batch and admits no new work in an outdated epoch. Follow [ADR 0073](decisions/adr-0073-evidence-calibrated-tick-budgets-and-lock-ttls.md) to change cadence at an epoch boundary.

Discovery reports whether a batch is open. Game Session rechecks this under lock before closing intake and again before installing the successor. On takeover the scheduler checks the assignment before each attempt to activate, even if the prior writer finished the batch during installation.

A region has one [serial execution](../../services/game-session-service/src/main/java/net/firedevops/firemud/gamesession/region/RegionRun.java). The [move planner](../../services/game-logic-service/src/main/java/net/firedevops/firemud/gamelogic/region/MovePlanner.java) reads routes once for the ordered picks. It checks each returned command and version, charges one action unit and includes the configured step delay for a valid route. The clients start their TLS connections at startup. Game Session, Game Logic and World also initialize MOVE serializers locally when constructing their regional components. This uses empty messages, opens no database connection and sends no command. If initialization fails, the first real request still follows the normal validation and retry rules. A new owner on the same process reuses the serializers. Every planning call, dispatch and settlement has two seconds, on the first try and on each repeat. The 80 ms target for planning, sealing and dispatch together is only watched. The scheduler counts each finished batch that took longer in `firemud.regions.slow`, but never throws a slow answer away. Repeating the work would put the region further behind. Separate action and effect budgets leave capacity for inbound and generated effects. The movement path consumes only the action budget.

Recovery and lease renewal have separate workers and connections. Preparing a region for items has its own workers too, with a limit per world, so a world whose item service answers slowly cannot hold up the others. The [command lease](../../services/game-session-service/src/main/resources/redis/lua/game-session-command-lease.lua) checks only the scoped Redis token and expiry. The command row in PostgreSQL supplies the epoch, owner and progress. The scheduler checks the Redis principal once per connection, including after a reconnect. Grouped selection and idle advancement use the last proven lease lifetime and the PostgreSQL fence. A dispatch to World requires a fresh token check. An unanswered read or renewal suspends dispatch while the renewal worker retries the same token. A mismatch or expiry of the last proven lifetime requires a new installation and settlement. On withdrawal or shutdown, the scheduler asks Redis to delete the key only if the token still matches. Spring closes player input and drains admission teardown first. The same 15-second limit covers regional sessions with no saved or sealed work left. Others wait for the next owner. The scheduler stops dispatch, allows two seconds total for admitted work, withdraws the grants and allows two seconds for releases before the Redis factory stops and the database pools close. An unfinished sealed batch remains open for the next owner. A lost release still requires expiry or proof that the token changed. Region recovery neither reads nor recreates the older tick metadata.

PLAY can hand over a retained grant once. It first excludes in-flight renewal, relinquishes renewal, then passes the grant privately to the scheduler's lease owner. A renewal with its own background worker counts as in flight until the worker releases its resources, even if its caller stopped waiting. A renewal that borrows the installation or FINAL worker stays in flight until that operation releases its resources, including any shared connection. Local cleanup alone cannot confirm the outcome of a command sent to Redis. An unanswered renewal prevents another renewal or handoff of that grant even after local cleanup. A later positive read cannot settle the missing reply. If the receiver cannot verify the grant, the same admission can retry that exact grant with the same scheduler. PLAY never resumes renewal. Without a successful handoff the key expires. After FINAL, if Redis confirms that the exact grant is gone, repeating PLAY requests scheduler discovery in the original region epoch. Only the scheduler can acquire the replacement lease. PLAY reuses the verified admission and waits for an active owner as on restart. If another admission has already installed a successor in the same epoch, a verified FINAL can finish its notification after confirming the original grant is gone and the scheduler is active on the newer fence for the same source and storage incarnation. This does not transfer the stale grant or open a new binding. An inconclusive read still refuses handoff. Transfer checks, including scheduler confirmation during recovery and renewal, share the operation deadline. Releasing the PLAY reference never deletes the key. A new owner settles with World and finishes any open batch before resolving waiting holders and admitting another tick. The [retry rule](#planning-sealing-and-finishing) preserves the pick during planning and the sealed subset after dispatch. The pause starts at 250 ms and doubles up to five seconds, without occupying a worker. The scheduler logs the first failure with its cause and SQLSTATE, the third consecutive failure and the recovery, and counts the last two in `firemud.regions.retry` by phase. While failures last it logs an error once a minute with the number of attempts and counts the event `stuck`, which an alert can watch. A finish that keeps failing is repeated for as long as it takes, because it ends each command exactly once.

The same owner retries a seal with the same pick after pool exhaustion, lock or statement timeout, deadlock or serialization failure. Other definite SQL rollbacks, including constraint violations, stall the region immediately with the commands still waiting. After a lost connection or commit reply the seal may exist, and the next owner has to look. The seal reserves the first World send. Before repeating Apply or settling the same open World subset, Game Session locks the region, checks the current owner and open batch ID, and enforces the stored pause and [retry limits](#planning-sealing-and-finishing) using PostgreSQL time. It records the next attempt before the call. A lost commit reply may consume a reservation. No transaction spans a call to World. Only an exhausted batch qualifies for [one operator-authorized settlement](system-architecture-tick-incident-runbook.md#unanswered-regional-moves-in-playable-dev). New moves receive a busy response from the third consecutive failure until the work succeeds. They also receive it once a tick finishes more than a second after it was due, until a tick finishes within its interval. This refusal happens in memory, before any database work, and keeps the queue bounded when people type faster than the region can work. Accepted commands keep their identities. LOOK, HELP and LOGOUT remain available. LOGOUT discards pending regional output so an obsolete write cannot close the socket before the logout reply. If ending the session fails, the connection can accept output again. Repeated LOGOUT failures share one session-end retry per connection address until the end is confirmed.

After restart, the scheduler may have acquired the lease before PLAY. A validated PLAY transfer registers the region and epoch before waiting, so a restart before the first command row can recover too. Requests for missing or retired owners share a prompt discovery scan. This hint starts no tick, cannot shorten an active retry pause and never overrides an unexpired lease. The existing frozen transfer may borrow this grant only after the local scheduler has finished settlement and the active command row matches the region, epoch, owner count, fence, server and token correlation. Recheck the physical grant and release all locks before transfer. PLAY still requires its own timeline evidence. Only the transfer's bounded exact-token renewal may extend the grant for its SQL deadline. Other bounded admissions can verify coverage of their deadline. Only the scheduler renews periodically, and its renewal never shortens a longer remaining lifetime.

Notice delivery and generation-specific teardown run independently of ticking. Both scan for outstanding work on startup and retry until confirmed. Each scan reads up to 128 notices and immediately reads one more group if the first was full. It skips duplicates when the cursor wraps and acknowledges each group’s confirmed notices in one transaction. A connection holder suppresses output immediately on session end and deduplicates replies by command ID. When the original admission has recorded an end for its callback, discard queued output and let that callback supply the close reason. A missing session alone does not establish why it ended.

Game Session records an end on the exact command session and closes intake before archiving waiting commands. A previously selected move cannot seal across a recorded cancellation. If the worker stops between those commits, a one-second sweep finds recorded cancellations with waiting work and settles each under the original binding. A disconnect alone leaves saved moves eligible. A sealed move always finishes through its batch. The admission owner can also record and settle the end atomically with its own intent.

Game Session scans for ended sessions one second after the previous teardown scan finishes. A scan does not wait for earlier callbacks. Up to four teardowns run concurrently, with new work ahead of retries. While new work keeps arriving, a due retry still gets the next start after three new ones, on at most one worker. Each worker stays occupied through acknowledgement and cleanup. Look up the exact binding’s transition in a separate transaction with a 500 ms lock timeout and a two-second statement timeout. The recovery and admitted teardown pools also cap each PostgreSQL network read at five seconds, retaining any shorter driver timeout. This covers setup and transaction completion. A timeout does not confirm an end. Release the lookup connection before calling the admission owner. If teardown or its acknowledgement fails, only that exact session generation waits. Its next attempt becomes eligible after one second, then two, four and at most five seconds. Confirmation or absence from a complete scan clears the delay. The delays are local to the process. A restart tries outstanding work immediately. Each scheduler logs the first failure, then a cumulative failure count at most once every 30 seconds, and one recovery when a successful scan finds no outstanding failures.

## Hybrid Tick Model

FireMUD uses a **hybrid tick model** to balance real-time responsiveness with deterministic action resolution:

- Root actor actions are queued per entity (players, NPCs, scripted automation), while passive and inbound effects have a separate bounded lane.
- At each tick, the region executor selects at most one root actor action per eligible entity. Incoming work must not consume that actor-action slot merely because its target is the entity.
- From the player’s perspective, state changes appear as a single, coherent “tick of work” per region, even though they are implemented as multiple service-local transactions plus idempotent retries.

Conceptually, FireMUD treats time as **localized pulses** rather than a single global clock: each tick is a self-contained logical transaction for its region that composes safely with others. Internally, that logical transaction is realized as:

- Per-service database transactions guarded by effect identity and idempotency, and
- Replayable coordination via Redis and the tick effect ledger rather than a single cross-service ACID boundary.

The command-plan order, `planOrdinal`, and command-root allocation are defined by accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md). Tick selection, staging, and replay retain their separate roles. The accepted effect contract continues to require one persisted mutation identity and immutable request digest across retries and participant guards; any conserved multi-participant operation still follows ADR 0053 atomicity, co-location, or reservation semantics.

For the precise cross-service transaction model and when sagas are required, see `system-architecture-transactions.md`.

See `system-architecture-tick-concepts-and-invariants.md` for the full description of fairness guarantees and queueing rules.

### Scheduling Lanes and Phase Order

The canonical scheduler has two independently bounded lanes:

- The **actor-action lane** admits at most one root intentional action per eligible entity per tick. Player commands, AI decisions, automation commands, timers explicitly defined as making an actor act, and retries of those actions compete in this lane. A retry preserves the original action identity and does not create another same-tick root action.
- The **passive/inbound-effect lane** admits status pulses, environmental effects, incoming remote effects, actor-generated consequences, and retries of already-admitted effects. These effects do not consume the target entity's actor-action slot.

The phases are ordered as follows: (1) due start-of-tick passive effects, (2) one selected actor action for each still-eligible entity, and (3) effects generated by those selected actor actions. Only phase-1 effects completed before phase-2 eligibility evaluation may change same-tick eligibility; work selected but not completed, or deferred by lane, per-entity, cost, or region budget overflow, affects a later tick. Passive or inbound work that becomes due after start selection is also deferred to a later tick; phase 3 does not drain it. A completed start-of-tick effect may make an entity ineligible to act. An actor-generated effect does not retrospectively remove an action that already executed, and neither lane may recursively grant another root actor action in the same tick.

Every work source declares its phase, lane, and cost class before admission. Within one entity's eligible queue, the persisted manifest orders work by `(priority, due_tick_id, entity_enqueue_seq, source_kind, commandId_or_effectKey)`, with due points normalized before selection. `entity_enqueue_seq` is allocated within the complete entity scope `(tenantId, gameInstanceId, playableStateNamespaceId, regionId, regionEpoch, entityId)`; it is not a region-global or instance-only sequence. Across eligible entities, persisted rotating/deficit scheduling accounts for declared cost and advances only with the durable selected batch; bounded aging or `maxDeferralTicks` applies where declared. Each lane has separate per-entity count and cost caps, region-wide work budgets, bounded carry-over/backoff, and pressure metrics. Overflow is deferred without changing its persisted ordering inputs or retry/action/effect identity; a new source cannot silently introduce a custom scheduler. See [ADR 0065](./decisions/adr-0065-deterministic-fair-entity-tick-scheduling.md).

---

## Tick Events & Heartbeat Stream

Two related concepts:

- **Tick execution** – the authoritative per-region loop inside the Game Session Service.
- **Target-state tick heartbeat** – a gRPC stream (`StreamTickHeartbeats`) whose subscription and every heartbeat message carry the complete `(tenantId, gameInstanceId, regionId)` scope plus `regionEpoch` and `tickId` progression so external services (for example Automation & Scripting) can align timers and quotas to the canonical tick timeline.
- **Current-live progress adapter** – `ObserveRuntimeTickProgress` is the current internal Game Session progress feed. It carries `(tenantId, gameInstanceId, regionId, regionEpoch, tickId, observedAtMs)` so Automation can advance durable tick-aligned schedules; it is not a `StreamTickHeartbeats` subscription.

The tick heartbeat is the **canonical timeline** for each `<tenantId, gameInstanceId, regionId>`:

- The canonical coordination timeline is the pair `(regionEpoch, tickId)`; within a given `regionEpoch`, `tickId` is monotonic per region.
- Heartbeats represent **committed tick progression**:
  - A heartbeat `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)` is emitted only after the tick is considered committed for that region (as defined by the staging/commit model and the tick effect ledger), not merely after a tick begins or stages work.
  - Consumers must treat the heartbeat as the authoritative “last committed tick” watermark and must not infer commit from Redis `pending` keys or from observer event streams.
- Consumers must be able to reconstruct their view of progress and scheduling purely from the heartbeat stream plus durable domain state; no Redis structure is treated as an authoritative log of past ticks.
- **Target state only; current live absent:** Consumer checkpoint and offset state is physically stored under region-scoped Redis keys but has one explicit authority per consumer: because checkpoints are per consumer, the target event-offset record `tick-events-offset:{tenantRegionTag}:{consumerId}` owns `streamOffset` and stores `{tenantId, gameInstanceId, regionId, consumerId, region_epoch, latestTickId, streamOffset}`. Its stable logical identity is `(tenantId, gameInstanceId, regionId, consumerId)`; `region_epoch`, `latestTickId`, and `streamOffset` are mutable timeline state, not identity fields. Durable schedule identity remains separately due-point-aware. Consumers must compare the event-offset record's stored epoch with the authoritative epoch before using its `streamOffset` or `latestTickId`; an epoch mismatch is a reset boundary, so the old record is discarded and rebuilt from the active canonical status/progress adapter before resuming. Current-live consumers do not persist or read this target offset record; they use `ObserveRuntimeTickProgress` and durable owner state instead.
- The logical API/contract field `regionEpoch` is serialized as the Redis offset field `region_epoch` in this target record (and `latestTickId`/`streamOffset` retain their serialized spellings). Producers, readers, and validators must apply this explicit `regionEpoch` -> `region_epoch` mapping rather than treating the two names as competing fields.

Consumers that persist offsets must key stable consumer identity by `(tenantId, gameInstanceId, regionId, consumerId)` and store `regionEpoch` and `latestTickId` as mutable timeline state. For durable schedules, `scheduleInstanceId` is the immutable physical row-generation identity allocated under the materializing operation; it is not the stable logical continuity identity and is not sufficient for trigger uniqueness. The scheduler-owned stable continuity identity is mode-qualified as `(isDryRun, {stableOwnerKind, stableOwnerId, scheduleDefinitionId, playableStateNamespaceId, targetScopeType, targetScopeId})`, as owned by [Scripting Scheduler and Timers](./system-architecture-scripting-scheduler-and-timers.md#target-state-design) under [ADR 0110](./decisions/adr-0110-explicit-opt-in-schedule-continuity-across-script-transitions.md); compatible transitions may retain the same row generation, while reset or incompatible replacement can allocate a fresh `scheduleInstanceId` under that continuity model. Mutable runtime-region metadata (`runtimeRegionId`, `runtimeRegionEpoch`), due point, and exact pin/provenance remain schedule state or evidence rather than continuity identity. Trigger-instance de-duplication and candidate-audit identity instead use the complete event-scope due-candidate/firing identity owned by [Scripting Scheduler and Timers](./system-architecture-scripting-scheduler-and-timers.md#target-state-design) and [Normative Table 1](./system-architecture-scripting-normative-contract-tables.md#table-1-trigger-identity-required-fields), including applicable runtime region/epoch, event/schema, exact patch/pin, dry-run, trigger mode, target selector, exactly one tagged due point (`dueTickId` or `dueAt`), catch-up `resumeWindowId`, and schedule-owned script/plugin fields. A wall-clock source may carry a separately assigned admission `due_tick_id` for tick ordering, but it does not become or alias the source `dueAt`; tick IDs and epoch-millisecond values are never compared. This document does not redefine that schema or mutate the schedule itself. Any observed epoch jump is a reset boundary: state derived from the old epoch is discarded or reconciled from PostgreSQL before resuming.

### Tick Commit Definition (Heartbeat Watermark)

On the proposed [regional path](#planning-sealing-and-finishing), pending [ADR 0191](./decisions/adr-0191-regional-command-execution.md), tick N+1 requires `durable_committed` for N, with no Redis staging cleanup gate. This does not remove the independent [old-epoch safety gate](./system-architecture-tick-failures-and-operations.md#inconclusive-old-epoch-reconciliation-policy): inconclusive prior-epoch work remains non-terminal outside the current-epoch commit predicate and must block unsafe next-tick progression, reset-scope convergence or reopening until authoritative evidence permits it. A work tick commits the batch, results and watermark together in PostgreSQL. A [genuinely idle tick](#choosing-work-and-advancing-idle-ticks) commits the fenced watermark without a batch. Publish the heartbeat after either commit. An open batch blocks the next tick until the owner finishes it.

The Redis staging executor uses two explicit tick boundaries for `<tenantId, gameInstanceId, regionId, regionEpoch, tickId>`:

- **`durable_committed`** (authoritative commit boundary):
  - The current-epoch commit predicate: terminal (`APPLIED` or `ABANDONED`) evidence is required, where the evidence policy permits terminalization, for every eligible ledger row in that tick's complete expected current-epoch participant set. Required-versus-optional classification affects command-result aggregation, not tick commit. Inconclusive old-epoch rows remain non-terminal reconciliation work outside this current-epoch commit predicate; they may still block unsafe next-tick progression, reset-scope convergence, or reopening. There are no remaining `SCHEDULED` ledger rows for that tick's batch.
  - **Target-state only:** For a non-empty batch, `tick_batch.status` is `COMMITTED` in this same fenced durable visibility boundary; a `CREATED`, `REDIS_STAGED`, or otherwise non-committed batch cannot advertise committed progress. The current-live code retains `APPLIED` as its batch terminal status and uses the committed tick fields on `RuntimeOwnershipStatus` as its commit-authority watermark under the same opaque fence; `ObserveRuntimeTickProgress` is the progress feed and does not replace that durable authority.
  - Target-state `RegionStatus.lastCommittedTickId` has been advanced to the complete `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)` scope as part of that same durable visibility boundary.
- **`coordination_cleared`** (in-flight clearance boundary):
  - Redis staging/lock state for that tick is no longer in flight (for example, `tick:{tenantRegionTag}:pending` is cleared/abandoned and lock cleanup has completed).

Heartbeat emission and consumer semantics are tied to `durable_committed`, not to Redis cleanup:

- A heartbeat `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)` is emitted only after `durable_committed` has been reached.
- Consumers treat heartbeat as the authoritative “last committed tick” watermark and must not infer commit from Redis `pending` state.
- Target-state only: a truly empty cadence boundary may reach `durable_committed` through one lightweight fenced durable watermark/heartbeat transition without an effect batch, domain RPC, entity lock, Redis `pending`, or effect-batch creation. It advances exactly one canonical tick; tick/game time freezes only while the region is `PAUSED` or `STALLED`. The target transition and its `StreamTickHeartbeats` emission are not current-live behavior: current live uses `ObserveRuntimeTickProgress` and has neither the empty-cadence status transition nor `StreamTickHeartbeats` until that target ships.

If a crash occurs after `durable_committed` but before `coordination_cleared`, recovery finishes cleanup under idempotent replay rules. This is an operational lag window, not a commit regression.

### In-Flight Clearance Boundary (Scheduler Behavior)

The proposed regional execution contract (pending ADR 0191, not active) has no `coordination_cleared` transition. Recovery reads the PostgreSQL watermark and settles any open batch in its original epoch. The owner rechecks the Redis lease after installing its durable fence and before every domain dispatch. When a check finds the lease lost, the owner stops at once and dispatches nothing more. The check cannot recall a request already sent or stop a paused owner from resuming, so the durable fence comparison rejects stale writes, as [ADR 0052](./decisions/adr-0052-redis-liveness-lease-with-durable-executor-fence.md) requires.

Only the Redis staging executor waits for `coordination_cleared` before advancing.

- The region scheduler may treat `<tenantId, gameInstanceId, regionId>` as busy while previous tick coordination state remains uncleared.
- The scheduler does not start the next tick for a region until the previous tick reaches `coordination_cleared` (or recovery explicitly resolves the stale coordination state).
- This preserves the single in-flight tick invariant without redefining commit semantics away from the durable watermark.

Target-state only (currently unavailable): once implemented, the Game Session Service will expose a **tick event stream** in addition to the gRPC heartbeat for schedulers and observers. The current live deployment has no `tick-events:*` producer, stream-offset store, or consumer lease; current Automation integration uses `ObserveRuntimeTickProgress` and durable PostgreSQL schedules. The contract below defines the future stream and its reset-tolerant behavior and is not a current runtime surface:

- Events are keyed by `<tenantId, gameInstanceId, regionId>` and each event explicitly carries `tenantId`, `gameInstanceId`, and `regionId`, then includes:
  - `regionEpoch` and `tickId` (the canonical coordination timeline for the region).
  - shard metadata.
  - The timestamp when the tick began.
  - The `activeVersionId` pinned for that tick.
- Consumers (for example, schedulers or reconnection logic) typically:
  - Acquire a small lease such as `tick-events-lease:{tenantRegionTag}` to avoid duplicate processing.
  - Persist one canonical event-offset record per consumer, `{tenantId, gameInstanceId, regionId, consumerId, region_epoch, latestTickId, streamOffset}`, in **Coordination Redis** under `tick-events-offset:{tenantRegionTag}:{consumerId}`. This record is the sole owner of that consumer's `streamOffset`; scheduler hints must not copy or compete with it. Its stable logical scope is `(tenantId, gameInstanceId, regionId, consumerId)`, while `region_epoch`, `latestTickId`, and `streamOffset` are mutable timeline state. Consumers can resume from the last observed stream entry only after the stored epoch matches the authoritative epoch. If the record is missing, epoch-mismatched, or the stream has been truncated/reset, that consumer discards its record and bootstraps from the active deployment's canonical status/progress adapter (`GetRuntimeOwnershipStatus` plus `ObserveRuntimeTickProgress` currently, `GetRegionTickStatus` plus `StreamTickHeartbeats` at target state), then establishes a new offset rather than assuming the stream is a complete history.
- The event stream is a **best-effort coordination structure**, not a durable log of record:
  - Once implemented, it will use Coordination Redis under a region-scoped prefix such as `tick-events:{tenantRegionTag}`.
  - Production-like target profiles that persist offsets will use **Redis Streams** for this prefix so consumers can resume from an offset; pub/sub is reserved for fire-and-forget observers that never track offsets or history.
  - Target producers must cap stream retention (for example via `XADD ... MAXLEN ~ tick_events_maxlen`, default `tick_events_maxlen = 2048` per `<tenantId, gameInstanceId, regionId>`) so `tick-events:*` cannot grow without bound; consumers must treat “offset too old / trimmed” as normal truncation and re-bootstrap from the active deployment's canonical status/progress baseline.
  - Events may be dropped, duplicated, or reordered relative to the heartbeat; correctness must not rely on seeing every past event.
  - Events represent **tick start notifications** (a “tick began” signal), not a commit guarantee:
    - A tick may begin and later be retried or abandoned due to failures; consumers must use the active deployment's heartbeat/status adapter as the commit watermark.
  - Once implemented, it is classified as **reset-tolerant** in the Redis reset policy matrix: region/tenant/cluster resets may drop both the event stream and any stored offsets without violating correctness.
  - Consumers must treat missing or truncated history as a signal to re-establish their baseline from the active deployment's canonical status/progress adapter and domain state rather than assuming every past event is available. The current live adapter is `GetRuntimeOwnershipStatus` plus `ObserveRuntimeTickProgress`; target-state deployments use `GetRegionTickStatus` plus `StreamTickHeartbeats`.

This event stream is an observer/wakeup hint used for reconnection timer replay hints and other out-of-band reporting. “Every N ticks” scheduling correctness comes from the active deployment's committed status/progress timeline (target-state heartbeat/RegionStatus) plus durable PostgreSQL schedules; tick events may reduce latency by prompting quicker work discovery, but missing or duplicated events must not silently drop correctness-bearing one-shot intent or eligible durable work. Policy-governed recurring and advisory missed occurrences may be skipped as specified by the scheduler recovery policy.

Durable automation schedules and trigger-instance de-duplication remain PostgreSQL/domain-owned. In the target state, Account owns plan-driven quota values through tenant entitlement and plan-limit authority; the current Automation implementation instead uses service configuration for its limits. Live per-script and tenant-tier quota reservations/counters are Redis-backed enforcement state (for example, `automation:tenant-budget:<tenantId>:tier:<tier>`). Redis quota counters are reset-tolerant and a reset may temporarily relax fairness; it does not change durable schedule or work truth. The target `tick-events:{tenantRegionTag}` stream and its offsets, once implemented, are separate best-effort coordination hints only; losing or resetting those hints must not silently drop correctness-bearing one-shot intent or eligible durable work or create duplicate durable claims, but may affect discovery timing and policy-governed missed recurring/advisory firings, including declared `SKIP_MISSED`, cap-excluded, or terminal capacity-denial outcomes. The `script-scheduler:{tenantRegionTag}:lastTickId` projection is target-only and unimplemented, with no current reset operation; once delivered, it will be a similarly reset-tolerant discovery hint rather than an authority for automation work.

Automation & Scripting Service instances typically:

- In target-state deployments, establish long-lived gRPC subscriptions to `StreamTickHeartbeats` with `tenantId`, `gameInstanceId`, and `regionId`; every message must repeat that complete scope so consumers cannot rely on an implicit stream binding to disambiguate instances.
- In the current live deployment, consume `ObserveRuntimeTickProgress` with the same complete runtime scope instead of assuming `StreamTickHeartbeats` is available.
- In target-state deployments, once implemented, maintain per-region scheduler state in Redis as a derived discovery hint (for example `script-scheduler:{tenantRegionTag}:lastTickId`). Its value stores `{regionEpoch, latestTickId}` and never owns or persists `streamOffset`; the canonical per-consumer event-offset record remains `tick-events-offset:{tenantRegionTag}:{consumerId}`. The target scheduler must reject the hint when its epoch differs from the authoritative current epoch, discard it on reset, and rebuild it from the current canonical status/progress observation. This Redis projection is currently unimplemented and has no current reset operation; current live Automation instances must use `ObserveRuntimeTickProgress` and durable PostgreSQL schedules without reading or writing it. If the event stream is truncated, only each affected consumer's canonical event-offset record is invalidated for resumption; a target scheduler still validates or rebuilds its separate hint from canonical progress rather than using the hint as a stream offset. The event-offset identity is `(tenantId, gameInstanceId, regionId, consumerId)`, while `regionEpoch`, `tickId`, and the stream event offset are never key dimensions.
- After a due candidate passes the applicable schedule-admission checks, claim or insert a durable PostgreSQL trigger-instance/outbox row keyed by an **instance-aware** uniqueness projection before enqueueing any `onInterval` or other tick-derived trigger so duplicate heartbeat consumers or failover cannot create duplicate logical gameplay actions. Discovery of a due candidate alone does not create a firing claim or `scriptEventId`; a terminal/permanent or declared pre-admission skip is recorded as an immutable event-scope candidate audit under a deterministic `scheduleCandidateId` derived from the complete canonical event-scope due-candidate fields, while only owner-defined transient retryable reload, reconciliation, or authority-fence failures retain the original exact-tuple due candidate as fenced, retry-eligible nonterminal state with no firing claim or `scriptEventId` until settlement. The schedule's canonical natural-key fields participate as defined by the scheduler owner; a surrogate `scheduleInstanceId` is only physical row-generation metadata and is not an identity input or substitute.
  - The complete trigger-instance due-candidate/firing/candidate-audit identity and its field-presence rules are owned by [Scripting Scheduler and Timers](./system-architecture-scripting-scheduler-and-timers.md#target-state-design) and [Normative Table 1](./system-architecture-scripting-normative-contract-tables.md#table-1-trigger-identity-required-fields): applicable runtime region/epoch, event/schema, exact patch/pin, dry-run, trigger mode, target selector, exactly one tagged due point (`dueTickId` or `dueAt`), catch-up `resumeWindowId`, and schedule-owned script/plugin fields. `automationDispatchId` plus `commandOrdinal` remains the per-command child identity and is not a replacement for the parent Trigger Identity.

Target-state only: Before schedule admission resumes under a new `scriptPinEpoch`, an atomic durable or resumable-idempotent reconciliation must fence pending occurrences/claims from the old `scriptPinEpoch` and make old-epoch enqueue attempts fail. Reconciliation separates scheduler candidate-audit state from linked durable tick/effect/source-claim state: when durable evidence proves the linked effect was applied, its original durable identity remains terminal `APPLIED`; when evidence proves no firing/effect was accepted or applied, the linked effect/source claim may terminalize `ABANDONED` with its owner-defined explicit reset/reconciliation reason, while an applicable scheduler candidate is recorded only with its owner-defined canceled/permanent-skip outcome and bounded reason, never `APPLIED` or `ABANDONED`. An ambiguous or unreadable claim remains nonterminal/reconciliation-required under its original identity until reconciled. The new epoch cannot enqueue the same schedule occurrence unless it is explicitly represented by a distinct durable logical occurrence/due identity; candidate-audit identity and outcome remain immutable. Detailed transition and recovery semantics remain with [Scripting Scheduler and Timers](./system-architecture-scripting-scheduler-and-timers.md), [Transaction Strategies](./system-architecture-transactions.md#tick-effects-are-at-least-once-idempotency-is-mandatory), and the [Inconclusive Old-Epoch Reconciliation Policy](./system-architecture-tick-failures-and-operations.md#inconclusive-old-epoch-reconciliation-policy). See [current scripting runtime status](./system-architecture-scripting-runtime-execution.md#current-implementation-status) and the [Game Session implementation status](../project-management/implementation-tracking/game-session-runtime-and-tick-coordination.md#script-pin-epoch-and-rollout-history-reconciliation).

### Bootstrap vs Stream (Authoritative Timeline Source)

For any consumer or operator that needs to locate “where a region is” on the `(regionEpoch, tickId)` timeline:

- **Bootstrap** from a durable view:
  - Target-state, Game Session exposes `GetRegionTickStatus` backed by a PostgreSQL `RegionStatus` or equivalent table that records the latest committed `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)` for each region.
  - Current-live adapter: consumers and operational tools bootstrap owner/status from `GetRuntimeOwnershipStatus` over the current `{tenantId, gameInstanceId}` ownership row, using its stored `regionId` and committed tick fields when a region is selected. The live scheduler receives its progress baseline through `ObserveRuntimeTickProgress` with the same tenant/game-instance/region scope; it must not call target-state `GetRegionTickStatus` as though that surface were already live.
- Minimum `RegionStatus` contract (required for consumers and admission control):
  - Timeline: `regionEpoch`, `lastCommittedTickId`, and an `updatedAt`/`lastCommitTimestamp`.
  - Ownership fencing: a durable `executorFence` (or equivalent name) recorded on tick batches and other durable tick-control writes.
    - Target-state may choose a monotonic numeric fence.
    - Current live boundary uses an opaque generation token and exact compare-and-match semantics rather than numeric old/new ordering; callers must not increment, order, or otherwise interpret the token numerically.
  - Health: a bounded `status`/`health` value (for example `RUNNING`, `DEGRADED`, `PAUSED`, `STALLED`).
  - Backlog indicators:
    - Minimum required when cross-region gameplay, replay-driven admission control, or backlog-based shedding is enabled: retry depth and remote follow-up lag/backlog so origin-side admission control can shed load without relying on Redis hints.
    - Optional only for deployments/features that do not use backlog-aware admission or cross-region shedding; such profiles must document that reduced contract explicitly rather than assuming the main control-plane surface can omit these fields silently.
  - Update rule: `lastCommittedTickId` advances only after a tick is committed; it is monotonic within an epoch and resets only when `regionEpoch` is bumped by a scoped reset or explicit timeline-severing maintenance. In steady state it advances by exactly `+1` per committed tick. Direct “fast-forward” of `lastCommittedTickId` within a live epoch is forbidden because follow-up eligibility, remote deadlines, and automation schedules derive from the committed timeline.
  - Epoch-start sentinel: on a newly created epoch, `lastCommittedTickId = -1` (default), so the first committable tick in that epoch is `tickId=0`.
  - Illustrative response shape:

    ```json
    {
      "tenantId": "7b3b074e-d597-4e9b-b96f-4f5946d26120",
      "gameInstanceId": "9a2bb6d1-74c7-4f81-a9e8-418e65f6ad78",
      "regionId": "room:starter-village",
      "regionEpoch": 14,
      "lastCommittedTickId": 9284,
      "executorFence": "7f4a1f1e-5bf5-4cc4-9a52-81e79fd6f2ab",
      "status": "RUNNING",
      "retryQueueDepth": 2,
      "remoteFollowupOldestAgeMs": 180,
      "updatedAt": "2026-03-22T04:15:26Z"
    }
    ```

- **Target-state follow** via streaming heartbeats:
  - After bootstrapping, consumers attach to `StreamTickHeartbeats` with the same `(tenantId, gameInstanceId, regionId)` subscription and treat the combination of the bootstrap status and the live, scope-complete heartbeat as the authoritative progression of the timeline.
  - If the heartbeat stream drops or a reset bumps `regionEpoch`, consumers use the new `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)` from the stream plus durable state to re-establish their position through the active deployment's status/progress adapter.

Redis coordination keys remain a volatile buffer; neither `tick:*` nor event-stream prefixes are considered sources of truth for epoch or tick counters.

Tick execution never depends on external buses. In target-state deployments, external services consume the heartbeat stream and/or tick event stream only; current-live Automation uses the unary `ObserveRuntimeTickProgress` progress adapter. See `system-architecture-tick-concepts-and-invariants.md`, `system-architecture-scripting-dsl-reference-and-lifecycle.md`, and `system-architecture-scripting-runtime-execution.md` for details.

---

## Region Authority and Tick Executor

Target-state region authority: for each `<tenantId, gameInstanceId, regionId>` there is exactly one active tick executor (Game Session Service worker) at any given time. True per-region durable `RegionStatus` ownership remains incomplete in the live runtime; the current durable ownership row is instance-scoped at `{tenantId, gameInstanceId}`. The target contract below must not be read as evidence that the target region-partitioned implementation is shipped.

The target executor:

- Owns tick queues, timers, and retries for that region.
- Holds the region lease in Redis.
- Drives staging and commit for that region’s ticks.

Other workers may be running but do not process ticks for that region while the lease is held. See `system-architecture-tick-concepts-and-invariants.md` for the full authority and lease model.

The current-live durable ownership boundary remains instance-scoped at `{tenantId, gameInstanceId}`. Its `RuntimeOwnershipStatus` row carries the selected runtime region fields and opaque `executorFence`, but it is not yet a separate durable ownership row for every region. The region-scoped lease and target-state `GetRegionTickStatus` model above must not be treated as replacing that live instance-scoped boundary until the target surfaces are shipped.

### Ownership Identities and Fences

These identities are distinct and must not be substituted for one another:

- `regionEpoch` is the durable semantic timeline generation for `<tenantId, gameInstanceId, regionId>`. It changes only for a scoped reset, topology replacement, or another intentional severance of the timeline.
- Target-state `executorFence` is a never-reused durable ownership generation installed once for each successful new lease ownership generation. It may be opaque in the current live boundary, where exact compare-and-match is the contract; it is not a Redis TTL, and renewal never advances it.
- The Redis region-lease token is an opaque ephemeral proof of current liveness possession. Only a non-secret correlation of it may be persisted; it is not a durable fence or timeline identity.
- An entity-lock identity is the complete region scope plus `entityId`; its opaque lock token proves only that individual Redis lock. It is not region ownership and cannot authorize durable tick writes.

Current-live ownership facts are enforced through the existing instance-scoped two-part fence; this is not the complete TICK-02 handshake. Target-state status surfaces must not be read as though they replace these live semantics until their implementation is shipped:

- Redis remains the fast-path lease and liveness mechanism.
- PostgreSQL `RuntimeOwnershipStatus.executorFence` is the durable ownership fence for current-live tick-control writes:
  - Every successful current-live ownership acquisition publishes a fresh opaque generation token for the instance-scoped `{tenantId, gameInstanceId}` row; `regionId` and `regionEpoch` are attributes of the selected runtime region, not additional live row-key fields.
  - Every durable tick-control write (`tick_batch`, ledger transitions, `lastCommittedTickId`, and equivalent recovery/control rows) records the expected token plus its region/timeline fields and succeeds only when the stored instance ownership token matches exactly.
  - Rows written under a different or missing fence are stale by definition and must not advance or continue tick execution.

This durable fence is the canonical protection against stale executors that lost Redis lease ownership but still have in-flight SQL work.

The following accepted ADR 0052 contract is target-state and is not shipped behavior: acquire/install/revalidate, the pre-dispatch lease check, bounded outage restrictions, and takeover reconciliation. It supplements the current-live facts above rather than asserting that the current implementation proves the complete handshake.

### Target Acquire/Install/Revalidate Protocol (ADR 0052)

1. The executor acquires the region Redis lease with a unique opaque token and bounded TTL. A renewal compares the same token and retains the current `executorFence`; it never advances the fence. Lease acquisition alone does not authorize work.
2. For a new ownership generation, Game Session compare-and-sets the authoritative durable status for the expected `regionEpoch` and prior ownership state, installs a fresh never-reused `executorFence`, and records only a non-secret lease-token correlation.
3. The executor revalidates that the same Redis lease token and expected `regionEpoch` are still current after fence installation. If it lost the lease before revalidation, it remains inert even if the fence transaction committed.
4. Only after successful revalidation may the executor stage work. Every durable batch creation, ledger transition, commit watermark, recovery write, and region-control mutation compares the current `regionEpoch` and `executorFence`; stale or missing fences fail closed.
5. Immediately before dispatching an authoritative domain effect, the executor revalidates Redis lease possession and the expected epoch. Stable effect identity and domain guards protect the residual lease-loss race after dispatch.

PostgreSQL outage handling is bounded: an executor may renew an already-held Redis lease for a bounded renewal window to avoid unnecessary ownership churn, but it may not install a new fence, create a durable batch, dispatch an effect, advance a commit watermark, or return a success result until the durable fence is revalidated. If the renewal window expires, or Redis is unavailable or lease possession is uncertain, execution stops and no unfenced fallback is permitted.

### Target Lease and Fence Ownership Handoff (ADR 0052)

Ownership handoff is ordered so a new executor cannot overlap a still-valid persisted fence:

1. The outgoing executor stops renewing the Redis lease and drains or recovers its in-flight work to the documented safe boundary. Each effect is reconciled under authoritative evidence (`APPLIED` only when proven applied, `ABANDONED` only when proven unapplied); inconclusive work remains nonterminal/reconciliation-required, with no bulk abandonment.
2. After the old lease expires or is relinquished, the successor acquires the Redis lease but remains unable to stage or commit durable work.
3. The successor installs a newer never-reused durable `executorFence` and revalidates the same lease token. From fence installation, every durable stage/commit/recovery write carrying the old fence fails closed; lease acquisition alone is not proof that the old SQL writer is harmless.
4. Before staging a new tick, the successor reconciles unfinished batches and effect-ledger rows from prior fences from durable PostgreSQL state. Redis `pending`, retry, timer, and lock keys are optional hints; they cannot authorize replay or abandonment.
5. The successor may stage or commit only after reconciliation and lease revalidation, and every write must compare that fence plus the expected region/timeline fields.

Fence replacement is one serialized control-plane transaction. The externally observable contract remains that the old fence is no longer valid before the new generation can stage or commit. A failed or ambiguous replacement leaves the successor unable to write and the region paused; it does not permit either generation to continue.

Redis lease outage, partition, expiry, or uncertainty stops region execution immediately: the executor must not stage, mutate durable tick state, dispatch effects, or treat an old lease token as current. Redis recovery does not by itself prove ownership; the acquire/install/revalidate sequence must complete again.

An ordinary executor handoff changes only `executorFence`; it does not bump `regionEpoch` and preserves the current timeline and durable identities. A reset first advances `regionEpoch`, invalidates or advances durable ownership, then clears or rebuilds Redis coordination state from durable intent. Old-epoch queues, locks, timers, retries, and pending entries are not silently replayed into the new epoch.

---

## Distributed Locking

Tick execution uses **per-entity locks** in Redis to coordinate concurrent actions within a region. Locks:

- Are acquired one entity at a time by default.
- Every Redis Lua invocation acquires at most one entity lock; piecemeal acquisition and multi-lock scripts are prohibited. Multi-entity correctness belongs to owning transactions or durable effect/workflow legs as described in `system-architecture-tick-concepts-and-invariants.md` and ADR 0074.
- Are scoped to a single region; cross-region flows never share locks.

Region executors rely on **lock-on-demand** rather than fixed thread ownership: no region or room is permanently bound to a single worker thread; instead, workers acquire and release Redis-backed locks and leases as they process tick work.

The detailed lock naming, TTL rules, and examples live in `system-architecture-tick-concepts-and-invariants.md`.

---

## Smart Retry and Conflict Resolution

When lock acquisition fails or conflicts arise, the tick engine:

- Classifies failures (transient vs structural).
- Schedules retries under bounded budgets.
- Uses conflict metadata to avoid livelock between competing commands.

See `system-architecture-tick-concepts-and-invariants.md` for conflict categories and retry patterns.

---

## Tick Regions and Parallel Execution

Tick work is partitioned into **regions** so that:

- Regions can advance independently.
- Failures are isolated to a region.
- Horizontal scaling is possible by assigning regions to different workers.

 Region sizing, sharding strategies, and how global effects and idle/background ticks behave are documented in `system-architecture-tick-concepts-and-invariants.md`.

---

## Region Sizing and Ownership

Region boundaries are chosen to:

- Minimize cross-region traffic for common player flows.
- Keep per-region tick load within safe bounds.

Ownership changes (moving a region between executors) follow the lease rules:

- A scheduler or consistent-hash layer maps `<tenantId, gameInstanceId, regionId>` to Game Session instances.
- To rebalance load, the current executor:
  - Stops renewing the region lease for selected regions.
  - Drains in-flight work to a safe boundary (for example, after the current `pending` tick is committed or recovered), reconciling each effect under authoritative evidence rather than bulk-abandoning old work.
- Another instance acquires the released or expired lease, installs and revalidates its fresh durable fence, reconciles unfinished work from PostgreSQL, and only then continues tick processing. Existing Redis state is an optional coordination hint, not authority for replay.

Normal lease handoff/rebalancing does **not** bump `regionEpoch`: `regionEpoch` is reserved for scoped coordination resets and explicit maintenance operations that intentionally sever the old region timeline. Redis lease state provides liveness proof, while the durable `executorFence` provides stale-writer fencing; the opaque lease token is valid only while Redis confirms possession.

For most deployments, region topology changes (splits, merges, or reassignments between executors) are applied between game instances or during maintenance windows so active sessions are not disrupted.

World Management owns region topology (layout and `<regionId>` assignments scoped by `{tenantId, gameInstanceId}`) and may, over time, support “drain and split” or “merge” flows. These flows and the protocol below are target-state tooling, not current operator capabilities: the live durable ownership boundary remains instance-scoped, and no shipped split/merge cutover or region-scoped reset/rebuild controller currently exists.

- Split flows establish an admission barrier covering player front ends, supported Logging & Admin operator effect admission/forwarding, automation, timers, and remote-follow-up producers before freezing scheduling and new command intake; they then reconcile each in-flight and durable effect under authoritative evidence, bump `regionEpoch` when the ownership mapping changes, move entities to new `<tenantId, gameInstanceId, regionId>` assignments, and reset/rebuild coordination state from durable state before ticks resume. They do not move live Redis queues by renaming them under new prefixes.
- Merge flows consolidate lightly used regions into a single region to reduce overhead.

### Topology Changes (Split/Merge) Protocol (Target-State Required Invariants)

Region split/merge operations interact directly with tick idempotency, Redis key ownership, and cross-region follow-ups. Once the target topology cutover and recovery tooling is implemented and proven, topology changes must follow a single, explicit protocol:

1. **Admission barrier, freeze, and fence**
   - Establish an admission barrier covering player front ends, supported Logging & Admin operator effect admission/forwarding, automation, timers, and remote-follow-up producers. Effects admitted before the barrier drain or reconcile under their owning lifecycle; no post-barrier effect is admitted until the cutover reopens.
   - Pause tick scheduling and new command intake for the affected region(s).
   - Wait for any in-flight `tick:{tenantRegionTag}:pending` work to commit or be recovered effect-by-effect to an evidence-qualified terminal state; inconclusive effects remain nonterminal/reconciliation-required.
2. **Converge durable outcomes**
   - Run the tick effect ledger replay controller/reconcile tooling for the affected scope so each lingering `SCHEDULED` effect is reconciled by authoritative evidence: `APPLIED` only when proven applied, `ABANDONED` only when proven unapplied, and inconclusive effects remain nonterminal/reconciliation-required before moving queues or entities.
   - During the same reset/topology scope, only command records with `ackLevel` = `ACCEPTED_VOLATILE` in `RECEIVED`/`ENQUEUED` and no surviving batch/binding converge to `executionOutcome = LOST_BEFORE_STAGING`; `ACCEPTED_DURABLE` records follow their feature-specific durable replay or post-abandon re-drive contract, while inconclusive batch-bound work remains nonterminal/reconciliation-required. See the [canonical command outcome convergence](./system-architecture-tick-execution-flows.md#command-outcome-convergence-required).
   - If any old-epoch effect remains inconclusive, wait for the authority-fenced attestation under its original `EffectId` before changing the topology or reassigning ownership. It remains nonterminal/reconciliation-required and cannot be bulk-abandoned or treated as ordinary convergence; any exceptional maintenance path must preserve that state and the required follow-up reconciliation.
3. **Sever the old timeline for any mapping change (required)**
   - If the operation changes region boundaries or re-homes entities to a different region mapping, bump `regionEpoch` for all affected `<tenantId, gameInstanceId, regionId>` pairs as part of the topology change (the same epoch-severing mechanism used by scoped coordination resets).
   - Only topology operations that preserve entity-to-region ownership exactly may skip an epoch bump, and those exceptions must be explicitly documented and audited in the maintenance record.
4. **Reset or migrate coordination state using shared key builders**
   - Target-state first implementation resets/rebuilds coordination state from durable PostgreSQL state after the epoch bump instead of moving live Redis keys; this is unavailable until the reset/rebuild controller and its focused proof exist.
   - Future in-place migration may move only reset-tolerant, purely coordination structures (queues, timers, retry metadata) using versioned tooling that uses the shared key builders and Lua Script Registry descriptors.
   - Queue entries, timers, and retry records that are purely coordination state are not reconstructed from old Redis keys unless dedicated migration tooling re-derives them from durable intent under the new mapping. The default fate for accepted-but-unbound queued commands is the explicit command outcome above, not silent replay on the new epoch.
   - Do not hand-edit `tick:*`, `timer:*`, `retry:*`, or lease/lock keys.
5. **Handle cross-region follow-ups explicitly**
   - Durable follow-up rows in PostgreSQL are the source of truth for cross-region work. Topology changes must ensure follow-ups are either:
     - **Target state:** Rewritten through an atomic durable rollover that creates and durably links the new target-leg/follow-up identity, then marks the old identity `ABANDONED` only after effect-by-effect authoritative evidence proves it unapplied. If evidence proves it applied, it remains `APPLIED`; inconclusive work remains nonterminal/reconciliation-required.
     - **Target-state fallback:** If one transaction cannot cover the records, persist a fenced durable rollover intent containing the old/new identities, desired mapping, and sealed follow-up context; recovery retries/reconciles that intent until the new identity and link are durable and effect-by-effect evidence proves the old identity unapplied before marking it `ABANDONED`. Inconclusive work remains nonterminal/reconciliation-required.
     - Mark the old identity `ABANDONED` with a topology-change reason only when authoritative evidence proves it unapplied, replaying it under the new mapping is invalid, and no new target identity is required; otherwise preserve `APPLIED` or nonterminal/reconciliation-required state.
   - **Current drift:** The current follow-up path does not yet claim the complete atomic or recoverable rollover boundary. Until it is proven, a mapping-changing operation remains paused/fenced and must not mark an old follow-up `ABANDONED` solely because the mapping changed.
6. **Resume (target-state release)**
   - Re-enable tick scheduling and command intake only after the target mapping, durable reconciliation, coordination reset/rebuild, and owner-defined health/release evidence are complete.

See `system-architecture-tick-concepts-and-invariants.md` and the World Management service docs for detailed topology guidance and operational runbooks.

### Current Topology Cutover Fallback

The current runtime has no supported split/merge operation, region-partitioned durable ownership boundary, or topology reset/rebuild/resume controller. Do not move or rename live Redis queues, hand-edit coordination keys, flush/rebuild a topology scope, or invoke the target protocol. For an actual topology or reset incident, use only the shipped instance-scoped `PauseTicksForScope` / `GetRuntimeOwnershipStatus` boundary and read-only inspection, keep the affected instance paused/fenced or stopped, and escalate through [Redis Reset & Recovery](./system-architecture-redis-reset-and-recovery.md#current-operator-fallback). The current instance-scoped resume endpoint is an ordinary pause control, not evidence that a mapping-changing cutover or reset/rebuild completed; it must not be used to release this fallback.

---

## Per-Command Execution Phases

Tick-driven commands typically follow phased execution:

1. Resolve targets and required locks.
2. Stage effects in Redis under the region lease.
3. Apply effects in domain services with idempotent handlers.
4. Finalize and clean up staging metadata.

The full phase breakdown and examples (such as cross-region lifesteal) live in `system-architecture-tick-execution-flows.md`.

---

## Tick Execution Flow

At each tick for a region, the executor:

- Drains due start-of-tick passive effects under the passive/effect budget.
- Selects at most one root actor action for each entity that remains eligible.
- Drains only effects generated by the selected phase-2 actor actions under the passive/effect budget; all other passive/inbound work, including work that becomes due after start selection, is deferred to a later tick.
- Drives staging and commit for all selected work under the current lease and durable fence, with a lease revalidation immediately before authoritative effect dispatch.

See `system-architecture-tick-execution-flows.md` for the detailed algorithm, including lane classification, retry identity, ADR 0065's exact persisted ordering tuple, fair scheduler state, and bounded carry-over.

---

## Tick Staging and Commit Flow

Under the proposed contract pending ADR 0191, [regional commands](#planning-sealing-and-finishing) seal their selected work in PostgreSQL and retain the exact batch through settlement. They create no Redis pending entry.

The Redis staging executor follows these steps.

- Stage: compute intended effects and write them into Redis (`tick:{tenantRegionTag}:pending`) via Lua under the region lease.
- Commit: call into domain services, which apply changes under the root/participant guard contract; the region-scoped tick timeline `(regionEpoch, tickId)` supplies ordering and fencing context across replays and resets.

Full commit-pattern details are in `system-architecture-tick-execution-flows.md` and the Redis docs.

The Game Session Service owns the full tick transaction lifecycle, including durable batch/source intent, commit, and cleanup/abandon semantics. Redis holds disposable coordination state inside that lifecycle but is not a co-owner or proof of commit; the Game Logic Service remains stateless with respect to tick transactions and is responsible only for deterministic resolution of actions, not for managing tick commit or post-failure cleanup.

Some commands (for example, heavy runtime procedural generation) declare `requiresSoloTick: true`. For these commands:

- The scheduler runs the command alone in its own tick so it does not compete with other player actions.
- If the command needs more than the normal `tick_budget_ms`, it must use the explicit `solo_tick_budget_ms` mode defined in `system-architecture-tick-concepts-and-invariants.md` rather than informally exceeding the shared formulas.

This keeps expensive operations predictable without introducing special-case fallbacks in the tick engine.

---

## Timeout and Fairness Policy

Tick execution is bounded by timeouts and fairness rules so that:

- Long-running commands do not starve other entities.
- Regions that approach unsafe tick durations are treated as degraded and surfaced via metrics.

See `system-architecture-tick-concepts-and-invariants.md` and the Entity Management design docs for the exact policies and operational thresholds.

---

## Isolation and Replay Safety

Isolation and replay guarantees rely on:

- Per-region leases and locks in Redis.
- A shared coordination timeline `(regionEpoch, tickId)` per `<tenantId, gameInstanceId, regionId>` as described in the Redis architecture docs.
- Domain-level idempotency rules use root/participant guards and namespace-complete effect projections for logical identity; `(regionEpoch, tickId)` remains ordering and fencing context rather than a universal mutation token.

Crash recovery re-invokes a domain handler for a staged effect only when durable evidence proves that the `SCHEDULED` effect was unapplied and replay is safe under its owner contract; a missing response or ambiguous guard leaves the effect `SCHEDULED` and reconciliation-required. Replays must not double-apply logical effects. Redis loss is evaluated against the measured `redis_unreplicated_write_window_slo_ms`; `ticks_exposed` is diagnostic only. The namespace-complete storage projection tuple `(tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope, regionId, regionEpoch, tickId, effectKey, targetAggregateType, targetAggregateId)` identifies the ledger/storage view; durable projections also retain the persisted mutation `EffectId`, enclosing root lineage where applicable, typed operation, immutable request digest, and required command/source bindings where allocated. `playableStateScope` is separately persisted and exact-validated evidence, while `regionEpoch` and `tickId` provide ordering/timeline context rather than guard uniqueness. Participant-guard logical uniqueness is the owner-declared runtime-family partition plus the persisted mutation `EffectId`, typed operation, and exact target aggregate. S1/S2 uses `(tenantId, playableStateNamespaceId)` and only an explicitly owner-classified S3 family uses `(tenantId, gameInstanceId)`; the partition must be sealed and exact-validated and cannot create a second guard or fork the same logical mutation. For S1/S2, `gameInstanceId` is separately exact-validated active-runtime authorization/fence evidence; for all families, `playableStateScope`, timeline, digest, and lineage remain immutable bound projection evidence rather than additional uniqueness dimensions. Command-root allocation follows accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md); implementation and proof remain incomplete. The combination of the coordination timeline, tick effect ledger, and per-service idempotency guards applies the ADR 0058 class-specific outcomes: each projection converges to a single terminal outcome (`APPLIED` or `ABANDONED`) only when the evidence policy permits terminalization; an inconclusive old-epoch projection remains reconciliation-required and non-terminal under its original mutation `EffectId`, with enclosing root lineage retained as reconciliation context. See [ADR 0058](./decisions/adr-0058-class-specific-redis-loss-outcomes.md) and [Tick Failure and Operations](./system-architecture-tick-failures-and-operations.md#inconclusive-old-epoch-reconciliation-policy).

---

## Timers and Time Scaling

Every scheduler/timer source carries exactly one tagged, persisted source due point: `dueTickId` for tick-based scheduling or immutable `dueAt` for wall-clock scheduling; it carries neither both nor neither as its source due point. Tick-based queued commands, retries, remote follow-ups, and tick timers use their persisted `dueTickId` directly. A wall-clock timer remains eligible from its immutable `dueAt` (`now >= dueAt`). Only wall-clock timer admission assigns a separate tick-ordering coordinate: once eligible, one durable firing-claim/admission transaction reads the authoritative target timeline and assigns/persists exactly one target `regionEpoch` and `due_tick_id` (normally the next committable tick), together with the source claim. Tick timers reuse their persisted `dueTickId` as both source due point and ordering coordinate. Retries and replays reuse the persisted target epoch and ordering coordinate and never recompute them from cadence or wall time. An epoch change follows old-epoch reconciliation and new admission; it never rebinds the old firing. The within-entity tuple uses the persisted admission `due_tick_id` for wall-clock timers and the persisted `dueTickId` for tick timers. Wall-clock timestamps and tick IDs are different domains and must not be compared numerically or aliased.

Timer projections are stored and scheduled via Redis timer keys and remain aligned with the tick heartbeat and tick cadence. Time-scaling rules may speed up or slow down perceived time while preserving ordering, but a later cadence or time-scale change never rewrites an existing due point. Wall-clock eligibility uses caller-supplied `now_ms` in Lua (never Redis `TIME`); tick eligibility uses the committed region timeline.

Tick-region timers and retry queues are **volatile coordination structures**, not durable schedules. After coordination resets or data loss, only timers/schedules that are also represented durably elsewhere (for example PostgreSQL-backed automation schedules or other explicit domain state) are expected to be recovered or re-derived. Gameplay features that require timers to survive resets must store the underlying intent durably and treat Redis timer entries as derived coordination indexes rather than as the only record of the timer.

### Scheduler Recovery Semantics

Script schedule identity, clock selection, reload preservation, and recovery policy are owned by [Scripting Scheduler and Timer Lifecycle](./system-architecture-scripting-scheduler-and-timers.md#script-timers-vs-tick-timers) and the [normative timer semantics matrix](./system-architecture-scripting-normative-contract-tables.md#table-3-timer-semantics-matrix). This document retains only the Game Session integration consequences:

- Game Session supplies the authoritative runtime ownership and tick-progress context for tick-aligned script schedules; Automation consumes that context without owning tick execution.
- Tick-aligned script due points remain bound to the supplied `(regionEpoch, tickId)` timeline. Wall-clock script eligibility is not compared with `currentTickId`; the scheduler converts an eligible wall-clock timer into the next canonical tick-driven trigger under its owner contract.
- Redis timer keys, scheduler hints, and retry queues remain volatile coordination projections. Durable script schedules, trigger identity, declared clock/recovery policy, and recovery outcomes remain outside this tick document and are rebuilt or reconciled through the scripting owner contracts above.

Details of timer key shapes and scaling strategies live in `system-architecture-tick-concepts-and-invariants.md` and `system-architecture-scripting-scheduler-and-timers.md`.

---

## Crash Recovery and Replay

On executor crash or failover, a new worker:

- Acquires the region lease.
- Reads the durable tick-batch, tick effect ledger, and follow-up tables plus the active deployment's authoritative status surface for the affected `(tenantId, gameInstanceId, regionId, regionEpoch)`: target-state `RegionStatus`/`GetRegionTickStatus`, or current-live `GetRuntimeOwnershipStatus` with `ObserveRuntimeTickProgress` progress.
- Inspects any surviving Redis coordination state (`tick:{tenantRegionTag}:pending`, `retry:{tenantRegionTag}`, timers, leases) only as optional hints that may accelerate or narrow replay scope.
- Replays or resumes work from the durable PostgreSQL record of staged or claimed work plus domain idempotency tables; Redis coordination state must not be treated as the sole persisted recovery basis.

See `system-architecture-tick-failures-and-operations.md` for the full crash-recovery algorithm and failure modes.

---

## Domain Idempotency Rules (Timeline Context + Owner Guards)

Domain services use the region-scoped tick timeline `(regionEpoch, tickId)` for ordering and fencing, not as the canonical idempotency token for a logical effect. The default mutation boundary is the mutation's stable persisted `EffectId` plus a participant guard containing the typed operation, exact target aggregate, and immutable request digest. A child mutation retains its persisted child `EffectId` and enclosing-root lineage. A narrow last-tick watermark is permitted only for an explicitly documented aggregate proven to receive at most one logical mutation per tick timeline; it must not replace the effect/participant guard for general command effects. Command-plan ordering and root-allocation details are defined by accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md).

- Single-aggregate updates may use an epoch-aware “last applied tick” pattern (for example storing and comparing `(last_region_epoch, last_tick_id)` for the aggregate) only when the owning contract proves that at most one logical update for that aggregate can occur in each tick. Without that one-update-per-aggregate-per-tick invariant, each logical effect requires a participant guard derived from its persisted mutation `EffectId` (the root for a root mutation or the recorded child `EffectId` for a generated mutation), typed operation, and target aggregate; an enclosing root is lineage for a child mutation, and a root-only ledger or guard is insufficient. The timeline tuple is ordering/fence context and is not sufficient idempotency identity.
- Multi-aggregate operations use explicit `tick_effect_guard` storage projections that retain the namespace-complete fields (for example `(tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope, regionId, regionEpoch, tickId, effectKey, targetAggregateType, targetAggregateId)`) and link each row to the enclosing root lineage plus the mutation's persisted root-or-child `EffectId` and derived typed operation/target guard identity. The guard uniqueness identity follows the owner-declared runtime family: S1/S2 uses the `(tenantId, playableStateNamespaceId)` partition plus `EffectId`, typed operation, and exact target aggregate, while only an explicit S3 family uses `(tenantId, gameInstanceId)` plus those identity fields. For S1/S2, `gameInstanceId` is separately exact-validated active-runtime authorization/fence evidence; `playableStateScope`, timeline, digest, and lineage remain immutable evidence, not uniqueness dimensions. Unknown or unclassified families fail closed and are never inferred to be S3.

### Tick Effect Identity and Idempotency Contract

Effect identity and idempotency rules are defined jointly by:

- The `(regionEpoch, tickId)` carried on tick-driven calls as ordering/fencing context.
- **Target-state effect identity:** Tick work carries the persisted mutation `EffectId`, typed operation, exact target aggregate, and immutable request digest used by the participant guard. Tick scheduling and `(regionEpoch, tickId)` provide ordering and fencing context; they do not replace that mutation identity. Command-plan ordering, `planOrdinal`, and root-allocation details are defined by accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md). Script-generated command handoff identity remains distinct from handler correlation identity under the scripting owner contract.

The root identity and generated-child identity distinction is canonical in `system-architecture-transactions.md`; ledger records retain the enclosing root lineage, while participant guards use the mutation's persisted root-or-child `EffectId` with its deterministic operation/target projection rather than ad-hoc keys. Accepted allocation and replay binding are defined by [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md); this document records tick-local consequences.

For the complete contract, ledger schema, and endpoint semantics, see `system-architecture-tick-failures-and-operations.md` and `system-architecture-transactions.md`.

---

## Tick Execution and Redis Integration

Under the proposed regional contract pending ADR 0191, Redis supplies [lease and wake-up coordination](./system-architecture-redis.md#regional-command-storage). Only the Redis staging executor uses the following staging structures; independent operation-specific actor-lock and durable barrier obligations remain unchanged.

- Per-entity command queues.
- Staging keys for tick effects.
- Locks and retry metadata.

Tick execution relies on a canonical “commit pattern” implemented via Lua and described in `system-architecture-tick-execution-flows.md` and the Redis architecture docs.

---

## Cross-Region Command Execution and Result Relay

Cross-region actions (for example, one player affecting another in a different region) are modeled as **messages between region executors**, not shared locks:

- The origin region enqueues follow-up work for the target region.
- The target region drains and executes those follow-ups under its own lease.
- Results are relayed back to the origin region or player session.

PostgreSQL follow-up/result records are authoritative. The payload carries exact target identity plus required ownership, location, and aggregate-version preconditions; a matching epoch alone is insufficient. Result admission and timeout arbitration are serialized in one origin coordinator transaction and lock domain: a durably admitted result wins before timeout, a timeout terminal outcome is immutable, and any later result is recorded separately as late. Paused/stalled origin gameplay suspends tick-clock deadlines; an operational maximum-real-wait policy may terminalize stranded coordination only with its operational reason. See [ADR 0066](./decisions/adr-0066-durable-asynchronous-cross-region-result-arbitration.md).

See `system-architecture-tick-execution-flows.md` for the detailed cross-region flow, budgets, and backpressure rules.

---

## Service Responsibilities

At a high level:

- **Game Session Service** – orchestration of tick scheduling, staging, commit, and leases.
- **Game Logic Service** – deterministic resolution of actions and movement.
- **World Management Service** – region layout and world topology.
- **Automation & Scripting Service** – injects scripted commands and consumes tick heartbeats.

Each service’s detailed responsibilities and invariants are captured in its own architecture doc and referenced from the audience-focused tick docs.

---

## Model Benefits

The tick model is designed to provide:

- Parallel, fault-isolated tick execution per region.
- Lock-on-demand using Redis instead of fixed thread ownership, allowing regions to move between workers without changing the programming model.
- Deterministic recovery via idempotent replays.
- Fair scheduling across entities.
- Clear boundaries between coordination state (Redis) and authoritative state (PostgreSQL).
- No long-lived, in-service volatile tick state: tick coordination and session/timer state can be rebuilt from Redis and authoritative domain stores after failures. The one exception is declared volatile combat bookkeeping under [ADR 0186](./decisions/adr-0186-volatile-combat-bookkeeping-and-per-tick-hp.md), with the loss consequences that ADR states.

See the introduction of `system-architecture-tick-concepts-and-invariants.md` for a more narrative discussion of these benefits.

---

## Related Documentation

- [Redis Architecture](./system-architecture-redis.md)
- [Transaction Strategies](./system-architecture-transactions.md)
- [System Architecture Overview](./system-architecture-overview.md)
- [Scripting & Automation](./system-architecture-scripting.md)
- [Redis Incident Runbook](./system-architecture-redis-incident-runbook.md)
