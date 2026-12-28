---
name: firemud-repo-health-check
description: Use when the user requests a FireMUD repo health check, repository health check or repo maintenance process. For PR review reporting or convergence questions, see firemud-pr-report.
---

# FireMUD repository health check

Run this check only at the user's request. It has no schedule and is separate from routine PR review.

## Scope And Inspection Window

Use a period specified by the human when provided. Otherwise, when the previous completed health check is known, inspect the gap since that check; use the preceding seven days as the routine fallback when the previous check is unknown. Establish the current `main` and `develop` heads before interpreting historical results, and inspect the latest relevant run even when it falls outside the selected period so an old failure is not mistaken for current state. Treat a queued or running job as potentially stalled after 60 minutes or when it materially exceeds comparable recent runs.

Follow [AGENTS.md](../../../AGENTS.md), [PR lifecycle](../../../design/developer-workflows/pr-lifecycle.md), [validation and runtime proof](../../../design/developer-workflows/validation-and-runtime-proof.md) and the [infrastructure docs](../../../design/architecture/infrastructure/README.md). Use `firecontroller-use` for notes and jobs and `firecontroller-reviews` for PRs and findings.

## Mistakes Log

Review the open entries in the mistakes log (FireController notes with phase `friction`, listed for all workers). Group repeats and fix the cause where the request and normal validation rules allow it. Close each entry as fixed, turned into a job, or dropped with a reason.

## Unattended Automation And CI

Inspect workflows triggered directly by pushes to `main` and `develop`, scheduled workflows, and relevant manually dispatched platform-maintenance workflows. For `workflow_run` chains, identify the originating workflow, event, branch, and head SHA before assigning a branch lane. Inspect current failures, `timed_out` and `action_required` conclusions, missing expected downstream runs, repeated signatures, and possible stalls. Compare failures with later runs for the same workflow and target SHA or branch so superseded history is not treated as current breakage.

Report each actionable result with its workflow, run URL, target identity, concise cause, and current owner or next decision when known. Use the workflow's event provenance rather than GitHub's displayed branch alone.

## Shared Hosted Environments

Resolve the current `develop` SHA. Confirm that dev-demo records it as its reconciled target, that a real rollout and hosted `LOGIN`/`LOOK` smoke completed for that target, and that the dev-demo reconciler is not repeatedly dispatching the same unhealthy target. Inspect preview reconciler and namespace-janitor health for systemic cluster access, reconciliation, or capacity problems. Use workflow summaries, deployment stages, and reconciled-target evidence alongside top-level workflow conclusions.

## Aged Renovate Work

Inspect every open Renovate PR older than 24 hours. For each one, check its head SHA, last update time, mergeability, required checks, and relevant automerge configuration. Explain whether CI, conflicts, stale base state, update policy, compatibility waiting, or Renovate scheduling/behavior prevents automerge, and state whether waiting remains reasonable or focused manual attention is likely to help.

Before fixing a failed update, distinguish upstream incompatibility from a repository update-model gap. When version authorities, package groups, lockfiles, hashes, or image digests drift, prefer a single authoritative version source with Renovate-supported grouping and lockfile, hash, or digest management, or integrate an existing canonical updater where feasible. Make a bounded durable improvement that prevents repeat failures while preserving checksum integrity, compatibility bounds, and privilege safeguards. Use a manual patch when automation cannot safely express the update, and record the concrete limitation and a revisit trigger. Do not assume Renovate supports every source or invent a separate post-upgrade process.

When checking dependency management, compare actual native Renovate extraction with explicit runtime, build, tool, and container dependency declarations across the repository. Verify enabled managers, file patterns, and ignored paths, including real service `src/test` image authorities; distinguish deliberately maintained compatibility/promotion boundaries, upstream-owned defaults, and generated locks from unmanaged direct pins. Check that canonical version sources and their consuming validation/provenance projections stay aligned. Open update PRs or successful configuration parsing alone do not prove coverage.

## Worktrees And Branches

Include branch and worktree cleanup in the maintenance pass. Follow the Shared PC rule in [AGENTS.md](../../../AGENTS.md#firm-limits) and use `bash dev-tools/validation/report-worktree-pr-topology.sh --json` for the canonical inventory; do not delete by age alone.

Before removal, check for dependent open PRs, active worktrees, live controller or service pins, and retained unrecovered review evidence. Preserve dirty, unpublished, and unmerged work. Report removals and the specific reason each candidate was retained.

## Recurring Operational Friction

Compare only evidence encountered during the mistakes log, CI, hosted-environment, and Renovate checks. Treat a pattern as recurring only when at least two independent examples support the same underlying cause. Report the shared seam, examples, operational cost, and likely durable prevention. Route a human-accepted follow-up through [recurring code-review sweeps](../../../design/project-management/recurring-code-review-sweeps.md) rather than creating another sweep process.

## Report

Return one concise report containing actions completed from the mistakes log, actionable findings, items waiting on an external condition or deliberate postponement, healthy surfaces and evidence checked, recurring-pattern candidates supported by multiple examples, and anything that could not be inspected. Classify validation and runtime evidence as `confirmed`, `unrun`, `partial`, or `unavailable`.
