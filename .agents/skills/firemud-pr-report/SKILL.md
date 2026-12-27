---
name: firemud-pr-report
description: Use for a FireMUD "PR report", review-count history, or merge-readiness summary; do not use for implementing fixes or requesting CodeRabbit reviews.
metadata:
  short-description: Report FireMUD PR review history
---

# FireMUD PR reporting

For a read-only PR report, use `firecontroller-reviews` to check the live base, head, review history and readiness (`reviews runs`, `reviews readiness`). Read every unresolved thread, including outdated ones, and the latest review summary. For each round, report the reviewed head, raw and useful finding counts, new and repeated findings, decisions and remaining work.

When the user asks whether reviews are converging, why findings keep recurring or whether more rounds would help, the coordinator uses `firecontroller-review-health-check` for that analysis.

Judge readiness against [Review Completion Criteria](../../../design/developer-workflows/pr-lifecycle.md#review-completion-criteria). Missing evidence means readiness is unconfirmed. Do not request reviews, touch CI, resume paused tasks or merge.
