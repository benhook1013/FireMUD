# FireMUD Tick Incident Runbook

Manual resend remains proposed and disabled pending separate human policy approval. Until then, keep the batch stalled.

This runbook describes operator actions for **tick-related incidents**, including stalled regions, replay storms, durable commit/coordination cleanup divergence, and stuck tick effect ledger entries.

For the detailed tick design, see:

- `design/architecture/system-architecture-ticks.md`
- `design/architecture/system-architecture-tick-concepts-and-invariants.md`
- `design/architecture/system-architecture-tick-failures-and-operations.md`

Validation and runtime-proof selection for changes to this runbook follows the shared [Validation and Runtime Proof workflow](../developer-workflows/validation-and-runtime-proof.md); record execution results in PR/CI evidence, and update the owning implementation tracker when capability or proof status changes.

Redis coordination behavior and reset flows are defined in:

- `design/architecture/system-architecture-redis.md`
- `design/architecture/system-architecture-redis-operations.md`
- `design/architecture/system-architecture-redis-reset-and-recovery.md`

## Implementation Notes

This runbook is written for the target tick/region model (`tenantId` + `gameInstanceId` + `playableStateNamespaceId` + `playableStateScope` + `regionId` + `regionEpoch`). Incident queries must carry that complete tuple together, using exact storage projections such as `game_instance_id`, `playable_state_namespace_id`, `playable_state_scope`, and `region_epoch` where applicable. If your current deployment only exposes coarser tick pause controls (for example pausing by `tenantId` + `gameInstanceId`), follow the same decision logic but apply it at the closest available scope and record the scope mismatch in the incident timeline for follow-up.

When applying scope substitution, use a deterministic authoritative mapping source (control-plane lookup or game-instance registry) to resolve the complete namespace/scope/region tuple, bind the resolved region set to that source's mapping generation or a maintenance lease, and keep that lease held through the complete operation. Where a lease cannot be held, every mutating step must use a CAS check against the captured mapping generation and complete set. Revalidate the generation/lease and complete set immediately before execution and at each CAS-fenced step. If the generation changes, the lease expires or is lost, or the set no longer matches, fail closed without executing any further stale substitution. Record the version-validated namespace/scope/region set and mapping evidence in the incident notes so post-incident reconciliation is auditable. Resolve each region's current `regionEpoch` and lease fence separately from authoritative control-plane/runtime-health evidence.

If regional pause or reset controls are unavailable and a broader tenant/game-instance control is proposed as a substitute, the operator must first enumerate every affected game instance, namespace/scope pair, and region from the deterministic mapping source, bind that enumeration to its mapping generation or maintenance lease, and record the expected blast radius. Keep the lease held through the broader action or CAS-fence every mutating step to that generation and complete set. Revalidate the generation/lease and complete namespace/scope/region set immediately before execution and at each CAS-fenced step; a changed, expired, lost, or mismatched binding fails the operation. The broader action requires an explicit blast-radius impact approval/gate before execution; the incident record must retain the approval identity, control request, version-validated resolved instance/namespace/scope/region set, reason, and timing. Never silently substitute a broader pause or reset merely because a regional control is unavailable.

Bounded metrics identify the operational bucket (for example, stalled, replay pressure, or cleanup divergence); they do not by themselves authorize an exact region action. Before pausing or resetting a specific region, the operator must resolve the exact `<tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope, regionId, regionEpoch>` through the deterministic mapping source and authoritative runtime evidence, then obtain the current lease fence. If the mapping, namespace/scope evidence, health evidence, epoch, or fence is unavailable, stale, or mismatched, do not claim exact containment: preserve any active broader containment, block further mutations, mark the exact containment state unverified, and escalate through the broader-scope approval gate rather than guessing from metric labels or Redis keys.

Canonical API and workflow scope names in this runbook use `tenantId`, `gameInstanceId`, `playableStateNamespaceId`, `playableStateScope`, `regionId`, and `regionEpoch`. SQL and storage examples may use `tenant_id`, `game_instance_id`, `playable_state_namespace_id`, `playable_state_scope`, `region_id`, and `region_epoch`; these are aliases for the same fields, not different scopes.

Prometheus labels in this runbook are bounded categories only. `scope_class` is one of the controlled aggregation classes `region`, `game_instance`, `tenant`, or `cluster`; it never contains a raw identifier or identifies an individual region. Operators resolve the exact tuple and current epoch/fence from durable tick-batch/ledger and control-plane records before taking action. Metrics select the incident family; they do not establish which game instance or region is authoritative.

The canonical mode-aware execution/TTL/ratio metric families are target-only and currently unavailable in the live Game Session producer: absent or stale `tick_execution_time_ms_*`, `tick_lock_ttl_ms`, `solo_lock_ttl_ms`, or derived ratio series are `unknown` and cannot authorize a pause, reset, degradation, or resume decision. Use authoritative runtime-health/control-plane evidence and structured logs until producer and bounded-label proof exists.

The `tick_effects_*` replay-ledger metric families referenced below are also target-only. Use them only when the deployment advertises and proves the replay-ledger capability and all required series are present and fresh; absent, stale, or unadvertised/unproved series are `unknown`. In the current-live deployment, use authoritative durable tick-ledger, domain/runtime-health, and structured-log evidence instead.

## Incident Types

- **Stalled tick region** (lease held but no forward progress)
- **Tick replay storm or excessive replays**
- **Durable commit/coordination cleanup divergence**
- **Stuck tick effect ledger entries** (`SCHEDULED` rows that never converge)

Each scenario below assumes Redis/database metrics are wired according to the Redis and tick operations docs. If Grafana/Prometheus/Kibana/Jaeger is degraded, use fallback procedures from `system-architecture-observability-incident-runbook.md` and prioritize authoritative tick controls and service logs.

## Trace Preconditions (For Tick Root Cause)

Tick incidents often benefit from trace-level diagnosis, but mitigation must not block on trace availability.

All trace-specific guidance in this runbook is conditional on the environment advertising and proving the named workflow-tracing capability, following the shared [Validation and Runtime Proof](../developer-workflows/validation-and-runtime-proof.md) guidance. Without that proof, use metrics and structured logs for detection, diagnosis, and mitigation.

Normal incident escalation groups by `<tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope>`; `regionId` and `regionEpoch` remain diagnostic and reset-selection dimensions within that exact namespace/scope group. Any wider tenant or cluster escalation must first enumerate the affected game instances, namespace/scope pairs, and regions from the authoritative mapping source and carry that exact version-validated blast radius through approval and execution.

- Metrics and structured logs are the dependable baseline in every environment; mitigation must proceed without traces.
- Use `tick_execute` / `tick_apply_effect` traces only when the environment advertises and proves the named workflow-tracing capability. The approximately 1% value is only a calibration seed for high-volume entry paths, not a universal sampling rule or correctness boundary; use that seed only when the named capability is advertised and proven. Otherwise do not use tracing or the calibration seed; no explicit disable action is required.
- Apply temporary service-scoped sampling escalation only when that control is advertised and proved, with a positive TTL/lease, durable rollback/reconciliation that survives operator loss, safe policy reload/rollback, the exact affected service/workflow scope, incident identity, start time, volume budget, automatic expiry, recorded completion, and verified reversion. Remove the elevated policy automatically at the declared deadline. If removal, reload, or rollback fails, the expired elevated configuration is not terminal “last valid” state: continue durable reconciliation, use an emergency disable-to-baseline path when available (with safe reload/rollback and verification), and keep completion pending until measured baseline sampling is restored and proven.
- Use collector tail-sampling by the exact `tenantId`/`gameInstanceId`/`playableStateNamespaceId`/`playableStateScope`/`regionId`/`regionEpoch` tuple only when the environment advertises and proves scoped escalation; require a positive TTL/lease, durable rollback/reconciliation that survives operator loss, safe policy reload/rollback, and record the exact scope, incident identity, start time, volume budget, automatic expiry, completion, and verified reversion. Remove the policy automatically at the declared deadline. If removal, reload, or rollback fails, the expired elevated policy is not terminal “last valid” state: continue durable reconciliation, use an emergency disable-to-baseline path when available (with safe reload/rollback and verification), and keep completion pending until measured baseline sampling is restored and proven.
- If the relevant capability is absent or traces remain unavailable, continue with metrics and logs. In target deployments, use authoritative runtime-health evidence plus runbook thresholds for the target-only region/tenant reset decision; in current deployments, thresholds are diagnostic only and do not authorize a reset. Preserve evidence, keep the affected scope fenced or stopped, use read-only inspection, and escalate through the fail-closed [Current Operator Fallback](./system-architecture-redis-reset-and-recovery.md#current-operator-fallback).
- Missing sampled traces are not evidence that a tick/effect did not execute.

## Stalled Tick Region

### Unanswered regional moves in playable-dev

Use this procedure only for the [regional command scheduler](system-architecture-ticks.md#regional-scheduler-and-move-planner). An unanswered World or Entity batch can reach its [automatic retry limit](system-architecture-ticks.md#planning-sealing-and-finishing) after some or all changes have already applied. Keep the commands open. Never infer failure from elapsed time, delete the Redis key, edit a manifest or result, submit another command, or set a stalled region directly to ACTIVE.

1. Confirm the exact environment, tenant, instance, region, epoch and affected namespace and scope pairs from the incident record and the current assignment. Find the scheduler log for the unresolved batch. In Game Session's database, set the matching psql variables and inspect the following read-only query. Use the configured Game Session schema.

   ```sql
   SELECT r.owner_count, r.executor_fence, r.last_tick, r.open_batch_id,
          b.tick_id, b.retry_state, b.sealed_at, b.last_attempt_at, b.attempts,
          b.member_count, b.world_count, b.entity_count,
          coalesce(encode(b.world_digest, 'hex'), '') AS world_digest,
          coalesce(encode(b.entity_digest, 'hex'), '') AS entity_digest,
          c.namespace_id, c.playable_state_scope, count(*) AS members
   FROM gs_command_region r
   JOIN gs_command_batch b USING (tenant_id, game_instance_id, region_id, region_epoch)
   JOIN gs_region_command c USING (tenant_id, game_instance_id, region_id, batch_id)
   WHERE r.tenant_id = :'tenant_id'::uuid AND r.game_instance_id = :'game_instance_id'::uuid
     AND r.region_id = :'region_id'::uuid AND r.region_epoch = :'region_epoch'::bigint
     AND r.state = 'STALLED' AND r.open_batch_id = b.batch_id
     AND b.finished_at IS NULL AND (b.world_count > 0 OR b.entity_count > 0) AND c.state = 'IN_BATCH'
   GROUP BY r.tenant_id, r.game_instance_id, r.region_id, b.tenant_id,
            b.game_instance_id, b.region_id, c.namespace_id, c.playable_state_scope;
   ```

2. Match every scope to the assignment and confirm the member counts sum to the sealed count. The open tick must immediately follow the committed tick. Preserve the identifiers, counts, digests, timing and attempts in the incident record. For each nonzero count compare both retained batch IDs and the matching answers in the corresponding region row. Check World’s `world_move_region` for moves and Entity’s `entity_item_region` for item changes. Check both for a mixed tick. A missing answer does not prove the outcome. If the scheduler reported contradictory evidence, the digest or identity conflicts, or the scope cannot be established, keep the region stalled and escalate for owner reconciliation.
3. Restore each affected dependency and verify service health and routing. Confirm that no reset or restore is in progress and that the previous worker has withdrawn. Leave a still-live foreign grant alone.

A batch with item changes, alone or together with moves, has no manual resend here. Stop at this point and leave the region STALLED with its batch open until the [audited operator route](system-architecture-ticks.md#planning-sealing-and-finishing) exists and authorizes that exact batch.

The rest of this section is the proposed procedure for a batch with only moves. Do not run it yet: manual resend is [not authorized](system-architecture-ticks.md#planning-sealing-and-finishing), so that batch stays STALLED too. Once a human approves the policy, it would apply only to `EXHAUSTED` with an `entity_count` of 0, after the operator's authorization for this exact batch is recorded with the incident. In `playable-dev` the [install tool](../../dev-tools/hosted/account-bootstrap/first-walk/README.md#stuck-moves) creates the dedicated `NOLOGIN` role `firemud_command_operator`; elsewhere a DBA provisions it separately. It needs schema usage, SELECT on `gs_command_region` and `gs_command_batch`, and UPDATE on just `gs_command_region.state` and `gs_command_batch.retry_state`. Grant membership only to authorized database operators. Game Session must have no access to this role.

Use a fresh psql session with the same schema and scope variables. Set `batch_id` from the observed `open_batch_id`, plus `owner_count`, `executor_fence`, `world_count`, `world_digest` (hex), `tick_id` and `attempts` from the reviewed record. Each `\gset` requires exactly one row. On any error roll back and inspect again. If the connection drops at commit, check the state before taking any other action.

```sql
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '5s';
SET LOCAL ROLE firemud_command_operator;

SELECT b.batch_id AS locked_batch
FROM gs_command_region r
JOIN gs_command_batch b USING (tenant_id, game_instance_id, region_id, region_epoch)
WHERE r.tenant_id = :'tenant_id'::uuid AND r.game_instance_id = :'game_instance_id'::uuid
  AND r.region_id = :'region_id'::uuid AND r.region_epoch = :'region_epoch'::bigint
  AND r.owner_count = :'owner_count'::bigint AND r.executor_fence = :'executor_fence'
  AND r.state = 'STALLED' AND r.open_batch_id = b.batch_id
  AND b.batch_id = :'batch_id'::uuid AND b.retry_state = 'EXHAUSTED'
  AND b.finished_at IS NULL AND b.world_count > 0 AND b.entity_count = 0
  AND b.world_count = :'world_count'::integer AND b.world_digest = decode(:'world_digest', 'hex')
  AND b.tick_id = :'tick_id'::bigint AND b.tick_id = r.last_tick + 1
  AND b.attempts = :'attempts'::integer
FOR UPDATE OF r, b
\gset

UPDATE gs_command_batch SET retry_state = 'MANUAL'
WHERE batch_id = :'locked_batch'::uuid AND retry_state = 'EXHAUSTED'
RETURNING batch_id AS armed_batch
\gset

UPDATE gs_command_region SET state = 'SETTLING'
WHERE open_batch_id = :'armed_batch'::uuid AND state = 'STALLED'
RETURNING open_batch_id AS resuming_batch
\gset
COMMIT;
```

The assigned scheduler must acquire the lease, install a fresh owner and settle the original batch. If Game Session started while the region was stalled, its startup roster may omit the region. Use the normal controlled Game Session restart after the transaction to reload that assignment if needed. Do not force a takeover.

Check the same scope and batch on the primary. `MANUAL` means the authorization is still pending. `SENT` means the scheduler consumed it and incremented the attempt count before calling World. A crash can consume the authorization even before the request arrives. Neither value proves that the moves happened.

On success, verify Game Session committed at least the recorded tick in that epoch, cleared that open batch and recorded exactly one outcome per original command in `gs_command_history`. Check that service returns to ACTIVE and progress resumes. A newer seal can replace the finished header. If no answer was established, expect STALLED with the same open batch and `EXHAUSTED` again. Repeat the investigation and obtain a new authorization before another attempt. A `CONFLICT` requires reconciliation, even after the age limit passes.

### Detect (Stalled tick region)

- Alerts fire on tick health, for example:
  - `tick_status{scope_class=~"^(region|game_instance|tenant|cluster)$",status="STALLED"}` or `tick_status{scope_class=~"^(region|game_instance|tenant|cluster)$",status="DEGRADED"}` being `1` for a sustained window; this is a bounded class-level detection/escalation rollup, not an individual-region status.
  - Only when the target-only mode-aware metric capability is advertised and proven, and all required series are present and fresh, use p95 or p99 mode-specific ratios with the canonical bounded join: normal uses `tick_execution_time_ms_p99{scope_class=~"^(region|game_instance|tenant|cluster)$",tick_mode="normal"} / on (scope_class, tick_mode) label_replace(tick_lock_ttl_ms{scope_class=~"^(region|game_instance|tenant|cluster)$"},"tick_mode","normal","scope_class",".*")`, while solo uses `tick_execution_time_ms_p99{scope_class=~"^(region|game_instance|tenant|cluster)$",tick_mode="solo"} / on (scope_class, tick_mode) label_replace(solo_lock_ttl_ms{scope_class=~"^(region|game_instance|tenant|cluster)$"},"tick_mode","solo","scope_class",".*")`; apply the same branch shape when substituting the p95 recording. These ratios identify pressure for investigation, not the authoritative region or action. If the capability or any required series is unavailable or stale, treat the ratios as unknown and direct current incidents to authoritative runtime-health/control-plane evidence and structured logs.
- Redis coordination metrics and dashboards show:
  - A region holding `tick-executor-lease:{tenantRegionTag}` for longer than expected without advancing `tickId`.
  - Growing `tick_retry_queue_depth{scope_class}` or `tick_command_queue_depth{scope_class}` for an approved bounded pressure bucket; `scope_class` is not the exact `<tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope, regionId, regionEpoch>` tuple. Before any region action, resolve that exact tuple from the durable tick ledger and authoritative runtime-health/control-plane records.
- Logs and optional workflow traces:
  - Game Session logs show repeated retries or warnings for the affected region.
  - When the Trace Preconditions are satisfied, Jaeger traces for `tick_execute` or equivalent spans show long durations or repeated retries for the same region.

### Decide (Stalled tick region)

- If the stall is brief and authoritative runtime-health evidence shows recovery to `RUNNING` with queues draining, continue to monitor without intervention. Use class-level execution-time ratios as supporting evidence only when the deployment advertises and proves the metric capability and the required series are present and fresh; otherwise rely on authoritative runtime-health evidence and queue drain.
- **Target state only, once implemented and proven:** If the authoritative runtime-health/control-plane record reports the exact region as `STALLED` or `DEGRADED` long enough to require action, use the class-level tick-health paging conditions as supporting detection/escalation evidence and plan a **region-scoped** coordination reset for the affected `<tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope, regionId, regionEpoch>` as described in `system-architecture-redis-reset-and-recovery.md`.
  - **Current deployments:** These thresholds classify the incident and escalation severity only; they do not authorize a reset. Use read-only inspection, preserve AOF and incident evidence, keep the affected scope fenced or stopped, and escalate through the fail-closed [Current Operator Fallback](./system-architecture-redis-reset-and-recovery.md#current-operator-fallback).
  - In shared rulesets, sustained `tick_status{scope_class,status="STALLED"} == 1`, a prolonged `DEGRADED` rollup, or continued queue/ratio pressure starts exact-scope enumeration and authoritative status lookup; none of these class-level signals alone identifies a region, sets its status, or authorizes intervention.
  - Treat the control-plane/runtime-health status and its forward-progress evidence as the intervention threshold. The current live authority is `GetRuntimeOwnershipStatus` with `ObserveRuntimeTickProgress`; target state is `RegionStatus` through `GetRegionTickStatus`.
  - **Target state only, once implemented and proven:** Treat `tick_status{scope_class,status="STALLED"} == 1` sustained through the environment’s alert hold time as a class-level trigger for exact-scope enumeration and authoritative status lookup, not as an intervention threshold by itself. Sustained `DEGRADED` plus over-threshold execution-time ratios or queue growth may raise escalation priority, but region action still requires the exact authoritative region tuple/status above; current deployments treat these class-level signals as diagnostic/escalation evidence only.
- **Target state only, once implemented and proven:** Only escalate to a **tenant-scoped** or **cluster-wide** reset if multiple regions for the same `<tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope>` group show similar symptoms or if Redis incident runbooks indicate broader coordination corruption, and only after enumerating every affected game instance, namespace/scope pair, and region and passing the explicit blast-radius approval/gate required above.
- **Current deployments:** A broader tenant/cluster blast-radius determination is evidence and escalation only; it does not authorize a reset or broader pause. Enumerate the affected scope from authoritative mapping evidence, preserve evidence, keep affected scopes fenced, and use the fail-closed [Current Operator Fallback](./system-architecture-redis-reset-and-recovery.md#current-operator-fallback).

### Act (Stalled tick region)

1. **Quiesce tick work for the region**
   - **Current-live branch:**
     1. Use only the deployed containment/fencing controls available at the supported `<tenantId, gameInstanceId>` boundary; the shipped `PauseTicksForScope`/`ResumeTicksForScope` control is currently an instance-wide administrative pause/resume, rejects `regionId`, and is not an exact regional or ADR-0048-complete control. After the broader-scope approval gate below, this instance-wide `PauseTicksForScope` may be applied as an initial emergency fence when immediate tick containment is required, but it is not exact regional containment, Automation containment, or recovery authorization. Do not infer or invoke an exact regional pause.
     2. Because the live containment boundary is not namespace/region-qualified, enumerate every region and namespace/scope under the affected `<tenantId, gameInstanceId>`.
     3. Record the exact scope mismatch and expected blast radius, and obtain the broader-scope approval gate before any mutating containment action.
     4. Use `GetRuntimeOwnershipStatus` plus `ObserveRuntimeTickProgress` only as status and forward-progress evidence.
     5. Escalate if a safe deployed containment control is unavailable, and do not claim that this substitutes for an exact regional action.
   - **Target-state branch:** pause tick scheduling for the affected `<tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope, regionId, regionEpoch>` using the Game Session controls described in the tick architecture and Redis reset docs; missing or mismatched namespace/scope/epoch evidence fails closed.
   - **Executor fencing/drain gate:** The current owner-authoritative read is `GetRuntimeOwnershipStatus`, including its opaque `executorFence`; it does not itself pause or drain an executor. The live service has no exact regional executor-disable or drain API, so do not claim that the instance-wide pause or `ObserveRuntimeTickProgress` provides that control. Keep available admission/containment controls active, ensure no new executor instances attempt to acquire the region lease while inspecting metrics, and before any reset or recovery mutation verify from owner status plus the deployed control-plane/log readback that the current executor has stopped claiming work and relinquished the applicable lease/fence. If no current-live control can establish or maintain that pause/fence, preserve any active broader containment, block further mutations, mark exact containment unverified, and escalate. In the target region model, require the Game Session owner’s exact region `executorFence` and an owner-supported drain acknowledgement before reset; do not synthesize either from Redis keys or metrics.
2. **Inspect metrics and optional workflow traces**
   - Use the Tick Health dashboard to confirm:
     - The authoritative runtime-health/control-plane record identifies the exact region as stalled or degraded.
     - When the target-only mode-aware metric capability is advertised and all required series are fresh, `tick_status` rollups, `tick_execution_time_ms_*` ratios, and queue depths support the diagnosis. If those ratios are unavailable or stale in the current-live deployment, treat them as unknown and use authoritative forward-progress evidence, available queue evidence, and structured Game Session logs instead.
   - When the Trace Preconditions are satisfied, use Jaeger to inspect `tick_execute` spans for this region to verify whether the stall is due to downstream services, coordination, or domain logic. Otherwise, use the correlated metrics and Game Session logs.
3. **Apply a region-scoped coordination reset (target-state branch only)**
   - **Current-live branch:**
     1. Do not perform a region reset or resume based on the instance-scoped control alone.
     2. Enumerate every affected region and namespace/scope under the affected `<tenantId, gameInstanceId>`, record the exact scope mismatch and expected blast radius, and obtain the broader-scope approval gate.
     3. The region-qualified, ADR-0048-complete `PauseTicksForScope` write is not a currently routable operator control, so do not invoke it as a current-live reset action.
     4. Keep protected admission, command intake, and affected coordination writers fenced or stopped only where a deployed containment control provides authoritative scope evidence. Use `GetRuntimeOwnershipStatus` plus `ObserveRuntimeTickProgress` as status and forward-progress evidence only, never as a pause action, and do not claim either provides exact regional pause proof. If no current-live control can establish or maintain the containment, preserve any active broader containment, block further mutations, mark exact containment unverified, and escalate.
     5. For any reset or recovery mutation, Automation must be contained before relying on Game Session tick/region containment; Game Session containment alone does not stop Automation. The instance-wide `PauseTicksForScope` emergency fence permitted in step 1 may be applied first when immediate tick containment is required, but it is only a containment fence and never recovery proof. `SetAutomationAdmissionMode` persists the successful exact-scope request result and resulting admission epoch. `GetAutomationDrainStatus` returns the request ID, target mode, immutable fingerprint, outcome, and acknowledgement timestamp, but its `admissionEpoch` is mutable current state and the response does not expose the acknowledged resulting epoch separately. The acknowledged epoch therefore cannot be matched in current readback, and recovery must fail closed. Any available identity evidence must still match the request and cover the complete affected-scope enumeration. Do not treat a successful RPC, mutable admission mode/epoch, fresh `observedAt`, or zero drain counts alone as containment proof; keep the fence in place and escalate when required evidence is unavailable, missing, stale, or contradictory. For the current fallback, first resolve the complete affected scope set from the authoritative durable PostgreSQL/runtime inventory, then use deployment-wide Automation containment only with explicit impact approval, complete affected-scope enumeration, and a distinct durable deployment/owner acknowledgement plus authoritative readback that no executor claims or unsafe `rebuildPendingWorkItemIndex` invocations continue before relying on Game Session containment for reset/recovery. The callable method has no live scheduled caller but remains unsafe; a per-scope admission pause or readiness observation alone is insufficient. Exact pin-epoch, process-cessation, and safe-rebuild proof remain unavailable, so reset/resume stays fail-closed. Preserve this containment and escalation path while recovery evidence is incomplete. See the [production recovery fallback](../operations/deployments/production/recovery/README.md#current-operator-fallback) for the canonical current-live procedure.
     6. Treat enumerated `regionId` values as exact affected-scope, blast-radius, and scope-mismatch evidence. The live per-scope Set/Get sequence must enumerate every regional and existing empty/unscoped scope, use the exact normalized scope and workflow request identity, and require durable request-result/fingerprint/acknowledgement readback before recovery proceeds for the available fields; omitted/blank `regionId` is only the exact empty/unscoped row, never a wildcard or aggregate. The current Get response does not separately expose the acknowledged resulting admission epoch, so epoch-match proof remains unavailable and this gap fails closed. Matching Set/Get evidence is required but is not complete recovery authorization: exact pin-epoch, process-cessation, and safe-rebuild proof remain unavailable, so do not use a region-qualified or instance-wide Automation row to authorize reset or resume; preserve the current deployment-wide containment fallback and escalate.
     7. This admission barrier does not itself stop the executor from claiming already-pending work, and current queue-pointer discovery failures can fall back to durable scans.
     8. If no per-scope executor-disable control exists, stopping/scaling the Automation deployment to zero is a deployment-wide containment action. Before taking it, obtain an explicit deployment-wide impact approval, authoritatively enumerate and record every affected tenant/game-instance scope and the expected availability impact, then verify from logs/metrics and control-plane readback that no executor claims or unsafe `rebuildPendingWorkItemIndex` invocations continue.
     9. Where deployed controls establish containment, keep Automation stopped/non-accepting, the affected live deployment non-accepting, and the instance paused while Automation's queue/timer projection recovery remains unavailable. If no current-live control can establish or maintain that state, preserve any active broader containment, block further mutations, mark exact containment unverified, and escalate. Before restoring a deployment-wide replica count, verify restoration/readback for unrelated tenant/game-instance scopes as well as the affected scope.
     10. Exact regional `PauseTicksForScope` plus any per-scope target executor-disable control remain target-state branches and must carry the exact scope/fence evidence.
     11. Escalate to the Automation owner instead of inferring recovery from Redis contents. **This current-live branch terminates step 3; do not follow the reset flow below.**
   - **Target state only, once implemented and proven:** Follow the **Per-region reset** flow in `system-architecture-redis-reset-and-recovery.md`, scoping the Job to:
     - `tick:{tenantRegionTag}:meta`
     - `tick:{tenantRegionTag}:pending`
     - `tick:{tenantRegionTag}:queue:<entityId>`
     - `tick:{tenantRegionTag}:lock:<entityId>`
     - `tick:{tenantRegionTag}:session-binding:<entityId>` (the narrow region-authoritative session-to-region bridge; preserved gameplay sessions must rebind after cleanup)
     - `timer:{tenantRegionTag}`
     - `retry:{tenantRegionTag}`
     - `tick-executor-lease:{tenantRegionTag}`
     - **Target state only, once implemented and proven:** after Game Session cleanup, invoke an Automation & Scripting-scoped cleanup/rebuild for `automation:timer:{tenantRegionTag}` and `script-scheduler:{tenantRegionTag}:lastTickId`; Automation & Scripting will own those prefixes and rebuild them from durable schedules, trigger-instance rows, and the active status/progress adapter. These target projections are not implemented in the current runtime, so current deployments must not attempt this cleanup/rebuild; keep the affected scope fenced and use the fail-closed [Current Operator Fallback](./system-architecture-redis-reset-and-recovery.md#current-operator-fallback) instead.
     - `tick-events-lease:{tenantRegionTag}`, `tick-events:{tenantRegionTag}`, and all per-consumer `tick-events-offset:{tenantRegionTag}:<consumerId>` keys as reset-tolerant observer hints; consumers reacquire leases and re-establish baselines from the active status/progress adapter and durable domain state.
   - **Target state only, once implemented and proven:** Do not delete domain data or non-coordination prefixes.
4. **Resume ticks and verify recovery**
   - **Target state only, once implemented and proven:** Resume tick scheduling for the region only after Game Session coordination cleanup and, **once the target Automation projections exist**, executable owner-reconciled Automation cleanup/rebuild, exact readback, the canonical post-reset smoke gate, and all applicable recovery release gates have completed. Target-state resume additionally requires Automation admission-mode readback to show the intended post-incident mode and a verified executor start/drain gate; Game Session resume is not sufficient evidence that Automation has resumed safely. The current-live instance/deployment remains paused and non-accepting while that Automation recovery is unavailable; the current operator fallback has no executable Automation cleanup/rebuild and must not claim this target gate is complete.
   - Confirm via dashboards that:
     - The authoritative runtime-health/control-plane record reports the exact region as `RUNNING`.
     - When the target-only mode-aware metric capability and fresh required series are present, `tick_status{scope_class,status="RUNNING"}` and `tick_execution_time_ms_*` ratios fall back into healthy class-level envelopes. Otherwise, use authoritative forward-progress/runtime-health readback, available queue evidence, and structured logs; unavailable ratios remain unknown and do not block current-live verification.
     - Command and retry queue depths stabilize.
   - When the replay-ledger capability is advertised and proved, the required `tick_effects_*` metric families and bounded-label proof are current, and every required series is present and fresh, review `tick_effects_pending_total{scope_class}` for the approved bounded scope bucket to ensure the ledger is draining and not accumulating new stuck rows. If that capability or any metric/freshness proof is absent, stale, invalid, or unproved, treat the metric as `unknown` and use exact complete-scope durable tick-ledger/batch state, `GetRuntimeOwnershipStatus` with `ObserveRuntimeTickProgress`, and structured Game Session logs instead. Replay-batch/controller-progress evidence is target-only and may be used only after its controller is implemented and proved.
   - **Current deployments:** Do not resume or reopen the affected scope after this reset path. Use the fail-closed [Current Operator Fallback](./system-architecture-redis-reset-and-recovery.md#current-operator-fallback): keep the scope fenced or stopped, use only the shipped pause/status surface and read-only inspection, preserve evidence, and escalate.

## Tick Scheduler Pressure

### Detect (Tick scheduler pressure)

- Alerts fire from the scheduler-pressure family:
  - `TickSchedulerRejectingWork`
  - `TickSchedulerQueueDepthHigh`
  - `TickSchedulerMergeRateHigh`
- Metrics show the bounded scheduler staying above its configured pressure thresholds rather than only showing a one-off burst:
  - `game_session_tick_scheduler_rejection_consecutive_cycles`
  - `game_session_tick_scheduler_merge_consecutive_cycles`
  - `game_session_tick_scheduler_queue_depth_consecutive_cycles`
- Compare those gauges with the exported threshold metrics instead of assuming defaults:
  - `game_session_tick_scheduler_rejection_alert_threshold_cycles`
  - `game_session_tick_scheduler_merge_alert_threshold_count`
  - `game_session_tick_scheduler_merge_alert_threshold_cycles`
  - `game_session_tick_scheduler_queue_depth_alert_threshold_count`
  - `game_session_tick_scheduler_queue_depth_alert_threshold_cycles`
- Supporting diagnosis should also inspect:
  - `game_session_tick_scheduler_executor_queue_depth`
  - `game_session_tick_scheduler_pending_sessions`
  - `game_session_tick_scheduler_rejected_total`
  - `game_session_tick_scheduler_merged_total`

### Decide (Tick scheduler pressure)

- If the consecutive-cycle gauges fall back below threshold quickly and queue depth drains, treat it as a transient burst and keep monitoring.
- If scheduler-pressure alerts remain active:
  - treat the issue as capacity/saturation pressure in the current bounded fan-out model, not as a signal to change gameplay timing automatically;
  - investigate executor saturation, active session count, downstream tick duration, and recent deployment/configuration changes before changing thresholds;
  - prefer scaling or reducing the pressure source over loosening alert thresholds without evidence.
- If scheduler pressure is sustained together with stalled-region symptoms, follow the stalled-region flow first for the affected scopes and then revisit scheduler capacity once region health recovers.

### Act (Tick scheduler pressure)

1. **Confirm the pressure shape**
   - Check whether the alert is driven mainly by rejections, merge cycles, queue depth cycles, or all three together.
   - Confirm the live threshold values from the exported threshold gauges so you are not triaging against stale defaults.
2. **Measure capacity pressure**
   - Inspect `game_session_tick_scheduler_executor_queue_depth` and `game_session_tick_scheduler_pending_sessions`.
   - Correlate with tick execution duration metrics and any recent increase in active session count.
3. **Inspect runtime cause**
   - Review Game Session logs for scheduler-pressure summaries and threshold-reached warnings.
   - When the Trace Preconditions are satisfied, use workflow traces and dashboards to determine whether pressure is caused by long tick execution, downstream service latency, or unusually high command volume. Otherwise, use correlated metrics and structured logs.
4. **Mitigate**
   - If pressure is caused by degraded downstream dependencies, handle those dependencies first.
   - If pressure is caused by sustained player/runtime load, scale the Game Session runtime or reduce the concurrent session load on the affected deployment.
   - Do not introduce ad hoc gameplay-timing changes during the incident; the current scheduler policy is observability-first rather than auto-throttling.
5. **Verify recovery**
   - Confirm the consecutive-cycle gauges return to `0`.
   - Confirm queue depth returns to a normal envelope and alert counters stop increasing.
   - Record which metric crossed threshold first so later threshold tuning has real evidence.

## Tick Replay Storm or Excessive Replays

The replay-ledger metrics in this section are target-only supporting evidence and require an advertised and proved capability with all required series fresh. If they are absent, stale, or unproved, treat them as `unknown` and use authoritative durable ledger/runtime evidence and structured logs.

### Detect (Tick replay storm)

- Metrics and dashboards show:
- Elevated `gamesession_tick_replayed_total{scope_class}` relative to `gamesession_tick_executed_total{scope_class}` (or equivalent service-specific counters) for one or more approved bounded scope buckets; high counters alone may represent bounded draining and are not a domain idempotency/design finding.
  - `tick_effect_outcome_total{outcome="replay_ok"}` significantly higher than `tick_effect_outcome_total{outcome="first_apply"}` for specific `effect_type` or services.
  - Durable-work evidence shows `tick_effects_replay_slo_breached{scope_class}` asserted and/or `tick_effects_pending_oldest_age_seconds{scope_class}` growing or remaining elevated; this is the evidence required to distinguish a replay breach from bounded draining.
  - The measured Redis unreplicated-write metric (`redis_unreplicated_write_window_ms` or its deployment-specific equivalent) repeatedly approaching or breaching `redis_unreplicated_write_window_slo_ms`, indicating frequent coordination replays.
- Logs and optional workflow traces:
  - Game Session and domain services log frequent idempotent replays or guard conflicts.
  - When the Trace Preconditions are satisfied, Jaeger traces for tick-driven flows show the same effect identities being attempted repeatedly.

### Decide (Tick replay storm)

- If replays are elevated only during a short-lived Redis incident already covered by the Redis incident runbook, prioritize resolving the underlying Redis problem and apply ADR 0058 class-specific outcomes while accepting a temporary increase in replays.
- If Redis exposure has normalized but `tick_effects_replay_slo_breached{scope_class}` remains asserted and/or `tick_effects_pending_oldest_age_seconds{scope_class}` remains elevated across the replay convergence window, with `gamesession_tick_replayed_total{scope_class}` rates still high:
  - Before drawing a domain conclusion, obtain fresh controller evidence for the affected complete recovery scope; the bounded class rollups are escalation triggers and cannot distinguish that scope by themselves. Check the replay controller in this order:
    1. **Unfair/starved or scan lag:** if replay batches advance for another complete recovery scope while the affected scope remains pending and `tick_effects_replay_scan_lag_ms{scope_class}` rises or starvation is asserted, classify the controller as unfair/starved and remediate fairness first. `TickReplayScanLagHigh` is a supplemental scan/claim trigger, distinct from the replay SLO and starvation alerts.
    2. **Global controller idle:** if pending work exists for the affected scope and no replay batches advance across active complete recovery scopes, classify the controller as idle and follow the stuck-ledger replay-controller remediation flow. Do not infer global idleness from a flat bounded class rollup without exact controller evidence.
    3. **Fair progress:** only when the affected scope is making fresh fair progress, starvation is absent or cleared, and scan lag is healthy may sustained replays be treated as a domain-level idempotency or design issue in the services contributing the most `replay_ok` outcomes.
  - Focus on those services and effect types only after that fairness check; do not attempt broad coordination resets unless the ledger or coordination metrics also indicate corruption.

### Act (Tick replay storm)

1. **Identify hot services and effect types**
   - Use `tick_effect_outcome_total` dashboards to find:
     - Services with the highest `replay_ok` counts.
     - `effect_type` values that dominate replay traffic.
2. **Inspect domain idempotency behavior**
   - Review the relevant domain service docs and code to ensure:
     - Per-aggregate `last_tick_id` or operation-level guard tables (`tick_effect_guard`) are implemented as described in the tick architecture docs.
     - External side effects are separated via saga/outbox flows rather than being executed directly in tick-driven handlers.
3. **Use proved workflow traces to pinpoint replays**
   - When the Trace Preconditions are satisfied, search Jaeger for spans tagged with the effect identity for the hot `effect_type` and inspect:
     - How many times the same effect identity is attempted.
     - Whether replays are driven by Redis unreplicated-write exposure, downstream timeouts, or domain-level classification of errors.
   - Otherwise, use replay counters, Redis exposure metrics, and structured service logs for the same diagnosis.
4. **Mitigate and follow up**
   - For infrastructure-driven replays:
     - Investigate Redis unreplicated-write exposure, database timeouts, or service saturation using the Redis and scaling runbooks.
   - For domain-driven replays:
     - Fix idempotency guards, error classification, or handler logic so that effects converge to `first_apply` with fewer retries.
   - Consider temporarily reducing tick fan-out or region density for heavily affected regions until replay rates normalize.

## Durable Commit/Coordination Cleanup Divergence

Use this procedure only for ticks staged in Redis. The documented counters have no proved separation of regional and staging commits within a shared `scope_class`; the comparisons below are valid only when the measured series are proved to cover staging ticks exclusively. Treat mixed or unproved series as `unknown`. For unknown series, the counter comparisons below cannot establish incident scope or convergence, including any apparent re-alignment. Base those conclusions only on the authoritative runtime and durable ledger evidence already required below; if that evidence is insufficient, keep the corresponding conclusion unknown and retain the existing approval, containment, and recovery gates. A bounded separation contract and proof remain unresolved prerequisites to regional activation under pending [ADR 0191](./decisions/adr-0191-regional-command-execution.md). The proposed regional recovery procedure is target-only; current deployments follow the existing [staging recovery guidance](./system-architecture-tick-failures-and-operations.md#crash-recovery-and-replay).

When this section uses target-only `tick_effects_*` replay-ledger metrics, require an advertised and proved capability with fresh required series. If unavailable, stale, or unproved, treat them as `unknown` and use authoritative durable ledger/runtime evidence and structured logs.

### Detect (durable commit/coordination cleanup divergence)

- Alert: `TickCleanupLagHigh` fires (`tick_cleanup_lag_ms{scope_class}` sustained above the configured threshold).
- Metrics and dashboards show:
  - `tick_durable_commit_total{scope_class}` continues increasing, but `tick_coordination_cleared_total{scope_class}` lags for the same approved bounded scope buckets.
  - `tick_cleanup_lag_ms{scope_class}` remains elevated for a bounded class rollup; use durable ledger/runtime records to identify affected `<tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope, regionId, regionEpoch>` scopes.
- Logs and optional workflow traces:
  - Game Session logs show repeated cleanup retries or failed transitions from durable commit to coordination-cleared.
  - When the Trace Preconditions are satisfied, `tick_execute` traces show long or repeated cleanup-related phases after durable state has been committed.

### Decide (durable commit/coordination cleanup divergence)

- If lag clears quickly and counters re-align, continue monitoring without intervention.
- If lag persists:
  - Treat as a coordination cleanup incident first (not a domain correctness incident) unless ledger/backlog signals also indicate stuck effects.
  - Prefer region-scoped remediation before tenant- or cluster-scoped actions.
- **Target state only, once implemented and proven:** If cleanup lag is coupled with growing ledger backlog (`tick_effects_pending_total{scope_class}`) and stale `SCHEDULED` age, the recovery controller may run replay-controller and ledger remediation flows in parallel. Current operators must use the fail-closed [Current Operator Fallback](./system-architecture-redis-reset-and-recovery.md#current-operator-fallback) instead.

### Act (durable commit/coordination cleanup divergence)

1. **Scope affected regions**
   - Identify approved bounded scope buckets where `tick_durable_commit_total{scope_class} - tick_coordination_cleared_total{scope_class}` stays non-zero and growing.
   - Correlate with `tick_cleanup_lag_ms{scope_class}` to confirm sustained divergence.
2. **Inspect cleanup path**
   - Check Game Session logs for cleanup-token mismatches, Redis write failures, or retry exhaustion in cleanup phases. When the Trace Preconditions are satisfied, correlate those findings with workflow traces.
   - Validate Redis health (latency, memory pressure, and unreplicated-write exposure) using Redis coordination dashboards.
3. **Apply scoped remediation**
   - Resolve each affected scope from authoritative runtime/control-plane records and carry the complete tuple `<tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope, regionId, regionEpoch>` plus the current executor fence; the bounded metrics bucket is not sufficient evidence.
   - **Current-live branch:** because any deployed containment boundary is at most instance-scoped, enumerate and record every affected region and namespace/scope under the `<tenantId, gameInstanceId>`, obtain the broader-scope approval gate, and apply only a deployed containment/fencing control that provides authoritative scope evidence; if none is available, preserve any active broader containment, block further mutations, mark exact containment unverified, and escalate under the current-live [executor fencing/drain gate](#act-stalled-tick-region). Use `GetRuntimeOwnershipStatus` plus `ObserveRuntimeTickProgress` only as evidence-only status and forward-progress reads. Require authoritative readback of that full enumeration and fence before any cleanup action; do not describe this as an exact regional pause or reset.
   - **Target state only, once implemented and proven:** use the exact namespace/region-qualified pause and cleanup controls, with CAS/readback proving the carried tuple and executor fence at each mutating step. If a region remains stuck, execute the region-scoped coordination reset flow in `system-architecture-redis-reset-and-recovery.md`; missing or mismatched evidence fails closed.
   - Keep current-live instances/deployments paused and non-accepting while Automation projection recovery is unavailable. Resume only after executable owner-reconciled recovery, authoritative full-scope readback, and the canonical smoke gate; ledger backlog does not authorize replay-controller remediation on the current-live branch, which remains fail-closed containment and escalation. Target-state deployments may trigger replay-controller remediation only after the capability/proof gate in the canonical [Ledger Replay Controller](./system-architecture-tick-failures-and-operations.md#ledger-replay-controller) contract passes for the resolved scope.
4. **Verify convergence**
   - Confirm `tick_cleanup_lag_ms{scope_class}` returns to normal envelope.
   - Confirm `tick_coordination_cleared_total{scope_class}` catches up with durable commits for affected approved bounded scope buckets.
   - Confirm the exact complete-scope durable tick-ledger/batch state has no unresolved rows and owner readback/evidence shows convergence. When the replay-ledger capability is advertised and proved and all required series are fresh, use `tick_effects_pending_total{scope_class}` only as a supporting trend for the approved bounded scope bucket; a pending metric alone never proves ledger convergence.

## Stuck Tick Effect Ledger Entries

### Replay-controller evidence gate

Before **Detect**, **Decide**, or **Act** interprets any target-only `tick_effects_*` replay-ledger metric or derived relationship, verify that the deployment advertises and proves the replay-ledger capability, the required metric-family and bounded-label proof is current, and every required series is present and fresh. If any part of that gate is missing, stale, or unproved, treat each affected metric and relationship as `unknown`; absence or a flat/missing series is not evidence of an idle, starved, or fair/progressing controller. For the current-live deployment, use the exact complete-scope durable ledger age/status, authoritative runtime-health/ownership evidence, and structured Game Session logs instead. Replay-batch/controller-progress evidence is available only after the replay controller is implemented and its capability/proof gate passes. Bounded `scope_class` metrics remain supporting detection or escalation evidence only after this gate passes; they cannot identify an exact scope or authorize remediation. The owner contract remains [Ledger Replay Controller](./system-architecture-tick-failures-and-operations.md#ledger-replay-controller).

### Detect (Stuck tick effect ledger entries)

- Dashboards and metrics show:
  - When the replay-controller evidence gate passes, `tick_effects_pending_total{scope_class}` remains high for an approved bounded scope bucket even after coordination and domain metrics suggest normal operation.
  - When the replay-controller evidence gate passes, `tick_effects_pending_oldest_age_seconds{scope_class}` exceeds `tick_effects_replay_convergence_budget_seconds{scope_class}`.
  - When the replay-controller evidence gate passes, `tick_effects_replay_slo_breached{scope_class}` indicates replay is outside the normative convergence budget.
  - Replay fairness signals distinguish two failure shapes:
    - When the replay-controller evidence gate passes, `tick_effects_pending_total{scope_class} > 0` while `tick_effects_replay_batches_total{scope_class}` does not advance for the same approved bounded scope bucket, or `tick_effects_replay_starved{scope_class}` becomes `1`.
    - When the replay-controller evidence gate passes, `tick_effects_replay_scan_lag_ms{scope_class}` grows for a bounded class rollup even though the controller is still making progress elsewhere; use exact durable ledger/controller-progress and runtime-health records to identify any affected regions.
    - When the gate does not pass, use the exact complete-scope durable ledger age/status, authoritative runtime-health/ownership evidence, and structured Game Session logs from the evidence gate; do not interpret missing, stale, or flat metric series as a fairness signal.
- Logs and optional workflow traces:
  - Game Session logs may show repeated attempts to process the same effects or gaps in processing for certain tick IDs.
  - When the Trace Preconditions are satisfied, traces for those tick IDs show missing or incomplete spans for expected domain calls.

### Decide (Stuck tick effect ledger entries)

- Apply the replay-controller evidence gate before using any metric to classify the backlog or controller. If the gate does not pass, treat target-only replay metrics as `unknown` and make the decision from exact complete-scope durable ledger age/status, authoritative runtime-health/ownership evidence, and structured Game Session logs.
- Determine whether:
  - The ledger reflects truly stuck work (the domain effects have not been applied), or
  - Domain state has already converged and the ledger simply has not been updated to `APPLIED` or `ABANDONED`.
- If the backlog is confined to a single region and limited to a small number of tick IDs, prefer targeted remediation over broad resets.
- If many ticks across multiple regions share the same symptoms, consider whether a schema, deployment, or coordination issue is preventing ledger updates, and consult the Redis and tick architecture docs before taking action.

### Act (Stuck tick effect ledger entries)

Normal replay and re-enqueue in this section apply only to effects from the current authoritative `regionEpoch`. An old-epoch effect is never replayed through the current-epoch handlers merely because it remains `SCHEDULED`.

1. **Inspect ledger and domain state**
   - For target-state S1/S2, use SQL or service-level admin APIs to query `tick_effects` (or the equivalent ledger table) for the exact affected `<tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope, regionId, regionEpoch>` scope; do not mix rows from another `playableStateNamespaceId`, `playableStateScope`, or `regionEpoch`. The current-live schema may expose only the documented narrower `<tenantId, gameInstanceId, playableStateScope, regionId, regionEpoch>` scope; that limitation must remain explicit rather than being treated as namespace-complete S1/S2 evidence:
     - Identify the oldest `SCHEDULED` entries and, for target-state S1/S2, carry and exact-validate each complete `tick_effects` ledger projection: `<effect_id, root_effect_id, typed_operation, tenant_id, game_instance_id, playable_state_namespace_id, playable_state_scope, region_id, region_epoch, tick_id, effect_key, target_aggregate_type, target_aggregate_id>`. This storage projection is keyed by the persisted mutation `EffectId` and retains any enclosing root `EffectId` as lineage/reconciliation context; `playableStateNamespaceId` is a required exact-bound S1/S2 field, and `effectKey` is a ledger/lookup field, not a replacement for the other tuple fields. Current-live may lack that namespace field at its boundary and therefore cannot claim the target-state projection is complete.
   - The complete ledger projection, together with its linked mutation `EffectId`, enclosing-root lineage, and participant-guard evidence, is authoritative for effect-level replay and reconciliation only. Phase-specific execution identities remain authoritative in their owning phase records; do not use an `EffectId` to replace admission, staging, commit, or follow-up-leg identity.
   - When the replay-ledger capability is advertised and proven and all required series are fresh, compare `tick_effects_pending_oldest_age_seconds{scope_class}` with `tick_effects_replay_convergence_budget_seconds{scope_class}` to distinguish “brief replay delay” from “budget breach that requires active remediation”. Otherwise, treat that comparison as `unknown` and use the exact durable ledger age/status, runtime-health, and structured-log evidence; do not infer a budget breach from missing or stale metrics.
   - For a small sample, inspect domain state (for example entity HP, inventory, room state) to determine whether the effects have already been applied.
2. **Classify outcomes**
   - If complete authoritative domain state or participant-guard evidence clearly reflects the intended effect:
     - Treat those ledger rows as **logically applied but not marked**; state or guard evidence must be bound to the complete ledger projection and current authority before reconciliation.
   - If domain state does not reflect the effect, do not infer that it is unapplied from empty coordination queues, a missing response, a timeout, or retry exhaustion:
     - Re-enqueue work only after durable authoritative evidence proves that no required mutation succeeded and replay is safe under the applicable current-epoch policy.
     - Mark a row `ABANDONED` only after durable authoritative evidence proves that no required mutation succeeded and the existing recovery policy says the effect is no longer valid (expired sessions, deleted entities, or invalid commands).
     - Otherwise retain the row non-terminal as `SCHEDULED`/reconciliation-required and escalate for evidence-qualified reconciliation.
   - Inspect replay fairness before choosing remediation:
   - When the replay-controller evidence gate passes, if `tick_effects_replay_batches_total{scope_class}` is flat for the affected approved bounded scope bucket, treat the controller as not servicing that bucket at all.
   - When the target-only replay-ledger capability is advertised and proved and its required series are fresh, if replay batches are increasing elsewhere but `tick_effects_replay_scan_lag_ms{scope_class}` continues rising for the affected approved bounded scope bucket, or `tick_effects_replay_starved{scope_class}` is asserted, treat the controller as unfair/starved rather than idle. If those series are absent, stale, or unproved, treat them as `unknown` and use authoritative durable ledger/runtime evidence instead.
3. **Apply targeted remediation**
   - For “applied but not marked” rows:
     - Do not update ledger rows directly to `APPLIED` from ad hoc SQL, a generic admin endpoint, or a one-off script.
     - Select the verifier/reconcile branch from the deployment mode; do not require target-state fields from the current-live schema or weaken the target-state gate:
       - **Maintenance admission applies to both branches:** Before a maintenance verifier CAS may mutate a ledger row, validate the exact ADR 0085 external maintenance handoff, durably persist it, and pass it unchanged with the reconciliation evidence. An owner may omit that maintenance handoff only for a specifically classified non-conflicting routine replay with durably recorded classification/evidence and applicable fence, epoch, and scope proof, as allowed by [Tick Failures & Operations](./system-architecture-tick-failures-and-operations.md); never infer this exemption from owner, epoch, executor, manifest, or participant proof alone. If neither the exact handoff nor the owner-recorded routine-replay evidence is complete, make no mutation and use the existing fail-closed [Current Operator Fallback](./system-architecture-redis-reset-and-recovery.md#current-operator-fallback) and escalate. See [Redis Reset & Recovery](./system-architecture-redis-reset-and-recovery.md#coordination-reset-model) and [ADR 0085](./decisions/adr-0085-evidence-gated-coordination-replay-and-fenced-reset.md).
       - **Current-live:** Run the service-owned verifier for the exact current-live ledger projection and its persisted mutation `EffectId` (retaining any enclosing root as lineage), including `effectKey` and target aggregate identity, within the narrower `<tenantId, gameInstanceId, playableStateScope, regionId, regionEpoch>` scope. Because `playableStateNamespaceId` is not persisted at this current-live boundary, this branch cannot establish namespace-complete S1/S2 binding and must not infer the namespace from `gameInstanceId`. Read `GetRuntimeOwnershipStatus` (the current instance-scoped ownership boundary) and require the current `regionEpoch` and opaque `executorFence` to match the batch/ledger ownership snapshot. Verify that the current selected-work manifest and its `manifest_digest` match the durable source and ledger projections and the expected participant evidence. This branch may be processed without `sealed_execution_context_digest` or `sealed_execution_context_ref`, which are not present at the current-live boundary. The service-owned verifier must atomically CAS the current owner/epoch/fence, require complete manifest and participant-evidence set equality, transition the matching `SCHEDULED` row(s) to `APPLIED`, and record replay-verification evidence (including the evidence digest/reference and `replay_ok` audit) in one durable transaction. Missing, extra, or conflicting evidence, or any owner/epoch/fence mismatch, affects zero rows and fails closed with no ledger mutation. The owning domain must prove the effect is already reflected in authoritative state or in its durable participant guard; a replay no-op is not a third ledger status.
       - **Target-state:** Read the current region authority from `RegionStatus`/`GetRegionTickStatus` and require exact current `regionEpoch`/`executorFence` equality. For S1/S2, require the complete namespace-bound projection `<effect_id, root_effect_id, typed_operation, tenant_id, game_instance_id, playable_state_namespace_id, playable_state_scope, region_id, region_epoch, tick_id, effect_key, target_aggregate_type, target_aggregate_id>` and exact-compare `playableStateNamespaceId` (as well as every other immutable scope, identity, timeline, and target field) across the ledger, manifest, sealed context, and participant set. Require exactly one immutable sealed execution-context binding: either `sealed_execution_context_digest` or `sealed_execution_context_ref` resolved to its immutable digest, with the referenced context and digest matching the batch and replay request. The complete participant-projection set, sealed context, current authority/fence, and every `SCHEDULED` ledger transition must pass the same evidence-qualified CAS; a missing, stale, mismatched, incomplete, extra, or conflicting value affects zero rows and fails closed with no ledger mutation.
       - In either branch, replay no-op is an attempt outcome, not a third ledger status, and the verifier must not reconcile a mutation under a different persisted `EffectId` across region epochs; any enclosing `rootEffectId` remains lineage and reconciliation context rather than the effect-level identity.
     - If no verifier exists for that effect family, treat the row as not safely proven: retain it non-terminal as `SCHEDULED`/reconciliation-required and escalate to the owning service for positive evidence. Do not re-run or mark `ABANDONED` merely because a verifier is absent.
   - For current-epoch rows with positive durable evidence that the effect is unapplied and an evidence-qualified service-owned replay path:
     - If replay is safe, enqueue follow-up commands or trigger replay using the same idempotent handlers that tick execution uses.
     - If effects are no longer valid, mark rows `ABANDONED` with precise reasons (for example `EXPIRED`, `INVALID_TARGET`, `REGION_RESET_SCOPED`) only after the evidence proves no required mutation succeeded and the recovery policy permits terminalization.
   - Empty queues, missing responses or verifiers, timeouts, and retry exhaustion never qualify as evidence for re-enqueue or `ABANDONED`; retain reconciliation-required/non-terminal state until the required proof exists.
   - For old-epoch rows, first enumerate every durable old-epoch effect and follow-up independently of Redis hints. Use the authority-fenced attestation under the original `EffectId` described in [Inconclusive Old-Epoch Reconciliation Policy](./system-architecture-tick-failures-and-operations.md#inconclusive-old-epoch-reconciliation-policy); the affected scope cannot reopen while any row remains unresolved. A new epoch lineage may be created only after both the original effect and its source claim are authority-fenced terminal `ABANDONED`; an explicitly approved maintenance or saga/outbox flow may then create a fresh current-epoch identity with durable lineage and revalidated scope. No normal replay may create or drive that new lineage, and the original effect identity must not be re-driven across the epoch boundary.
   - For replay-controller starvation:
     - Reduce per-region replay batch monopolization or other hot-region pressure first.
     - **Target state only, once implemented and proven:** If the region remains starved, run scoped replay-controller remediation for the affected complete `(tenantId, gameInstanceId, playableStateNamespaceId, playableStateScope, regionId, regionEpoch)` after authoritative enumeration and exact validation; this incident remediation is maintenance, not ordinary crash replay. Before its first mutation, validate the exact ADR 0085 external maintenance handoff, durably persist it, and pass it unchanged; ledger, owner, epoch, executor, or participant evidence alone does not authorize the maintenance operation. Missing or unproved handoff means no mutation: use the fail-closed [Current Operator Fallback](./system-architecture-redis-reset-and-recovery.md#current-operator-fallback) and escalate. See [Redis Reset & Recovery](./system-architecture-redis-reset-and-recovery.md#coordination-reset-model) and [ADR 0085](./decisions/adr-0085-evidence-gated-coordination-replay-and-fenced-reset.md). Incomplete or caller-supplied namespace/scope evidence must also fail closed before any replay or maintenance mutation. Escalate to broader reset actions only after that exact scope evidence is qualified. Current operators must use the fail-closed [Current Operator Fallback](./system-architecture-redis-reset-and-recovery.md#current-operator-fallback) instead.
4. **Prevent recurrence**
   - Review Game Session and domain handlers to ensure:
     - Ledger status transitions happen atomically with domain commits where required.
     - Errors that prevent ledger updates are surfaced clearly via logs and metrics, with workflow traces when the Trace Preconditions are satisfied.

   - Add or tighten alerts on `tick_effects_pending_total{scope_class}`, `tick_effects_replay_batches_total{scope_class}`, and `tick_effects_replay_scan_lag_ms{scope_class}` so both idle and unfair replay-controller behavior are detected earlier.

## Deployment-Mode Correlation for Replay Verification

Correlation is a lookup aid, not proof of application. Always establish the exact deployment mode before selecting an identity, and verify the candidate against the complete durable ledger projection, current ownership boundary, and participant/domain evidence.

- **Current-live correlation:** Prefer the durable `commandId` when it is present in the command ledger and selected-work manifest. When it is absent from a legacy selected-work manifest, operators may use the documented `command-text:<hash>:slot:<index>` fallback only to locate a candidate. Newly created durable batches and selections reject entries without durable command IDs in `createBatchForTick` and `commandSelections`; this fallback is not a batch-creation or selection path. The text-and-slot value is only non-authorizing correlation: verify it against the exact scope and epoch, the batch `manifest_digest`, the ledger row, its linked root `EffectId` and participant guards, and authoritative domain state before invoking the service-owned verifier. The fallback is mutable implementation metadata, never a canonical identity, replacement for a missing root `EffectId`, or authority to transition a row to `APPLIED`.
- **Target-state correlation:** Use only the persisted mutation `EffectId` and its complete concrete ledger/participant projection, retaining any enclosing root `EffectId` as lineage/reconciliation context (including the typed participant-guard identity and target aggregate). `commandId`, `effectKey`, command text, and trace attributes may narrow a search but cannot establish identity, authorize reconciliation, or permit an `APPLIED` transition.

## Using Proved Workflow Traces During Tick Incidents

For all of the scenarios above, workflow traces are optional diagnostics rather than the operational baseline:

For target-state S1/S2 effect-level replay and reconciliation, the exact correlation input is the complete namespace-bound durable ledger projection keyed by the persisted mutation `EffectId` and retaining any enclosing root lineage: `<effect_id, root_effect_id, typed_operation, tenant_id, game_instance_id, playable_state_namespace_id, playable_state_scope, region_id, region_epoch, tick_id, effect_key, target_aggregate_type, target_aggregate_id>`. Exact comparison must include `playableStateNamespaceId` and every other projection field before correlation or reconciliation. Current-live may use only its narrower documented projection without `playableStateNamespaceId`; that implementation limitation is not target-state S1/S2 proof and must not be silently filled by `gameInstanceId`. `effectKey`, `targetAggregateType`, and the exact `targetAggregateId` remain required ledger/lookup fields; `effect_type` and other trace attributes are exploratory filters only and cannot establish an exact effect match, authorize reconciliation, or justify a ledger transition. Command, source-claim, coordinator, and completion identities remain authoritative for their own execution phases and must not be replaced by `EffectId`.

- Only when the environment advertises and proves the named workflow-tracing capability, use Jaeger to search for spans representing tick scheduling and execution (for example `tick_schedule`, `tick_execute`) filtered by `tenantId`, `gameInstanceId`, `playableStateNamespaceId`, `playableStateScope`, `regionId`, `regionEpoch`, and, where available, `tickId`; trace filters are diagnostic and never replace authoritative exact-scope validation.
- When that capability is proved, inspect stalled regions for long-running or repeated spans for the same tick IDs and cross-reference domain service spans to identify downstream bottlenecks.
- When that capability is proved, use trace attributes such as `effect_type`, `effectKey`, and target fields only to find candidate spans, then verify every candidate against the full durable ledger projection and its linked root/participant-guard evidence before correlating or reconciling it.
- If the capability is absent or unproved, use metrics and structured logs for each of these investigations and do not delay mitigation for trace collection.

The Tracing architecture doc (`system-architecture-tracing.md`) includes example Jaeger queries and attribute conventions to make these investigations repeatable.
