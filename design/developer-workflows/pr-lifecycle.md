# Pull Request Lifecycle

FireMUD's own PR rules. FireController's `firecontroller-reviews` skill covers how reviews, findings, stacks and CI waits work, and [AGENTS.md](../../AGENTS.md) covers merging, closing and draft.

## Branch And PR Hygiene

- Product PRs go on top of the one open stack. Only dependency updates and urgent fixes target `develop` directly.
- Never rebase a stack branch. Merge the updated parent into the child when the stack needs updating. After the parent merges into `develop`, retarget the child to `develop` before pushing it.
- Plan feature PRs at around 80 files, to leave room for fixes under the 100-file limit.
- Add every PR you open to the FireController queue when it opens, drafts included (not Renovate or throwaway proof PRs). Enqueue tiny docs-only PRs with review closed.
- Never enable paid review capacity.
- Every PR body follows the [PR template](../../.github/pull_request_template.md) headings. Avoid needless title or body edits: each one starts metadata-only gate runs.
- The [PR LOC Report](../../.github/workflows/pr-loc-report.yml) workflow owns the generated LOC section: keep the `firemud:cloc-report` marker block intact and never write counts by hand. It isn't a readiness gate.
- [CI/CD](../architecture/system-architecture-cicd.md#pull-request-runtime-and-preview-chain) owns CI coverage for stacked bases, required gate names, preview limits, what each workflow result proves, and when a retarget or metadata edit [needs fresh proof](../architecture/system-architecture-cicd.md#required-gate-preservation).
- Use `dev-tools/validation/report-worktree-pr-topology.sh` for branch, worktree, and PR inventory (`--pr <number>` for one stack, `--json` for machine output, `--include-renovate` to include Renovate PRs).

For CI, use FireController. Go directly to GitHub for failed job logs or the read-only exact full-run and comparison verification required by [validation and runtime proof](./validation-and-runtime-proof.md#stacked-pr-quick-checks), including successful runs. When an authorized manual CI action is needed, follow only the existing [PR Smoke](./validation-and-runtime-proof.md#pr-smoke) and [stacked full-CI](./validation-and-runtime-proof.md#stacked-pr-quick-checks) label, rerun and comparison-refresh procedures; use FireController's automation where it covers them. This does not grant additional action authority. Report FireController faults and missing access with `health_issue_report` (kind `controller_fault`).

## Renovate

- Renovate opens or refreshes two grouped PRs, routine and major, only at night, NZ time, even when a branch conflicts with `develop`. Security updates come separately, at any time. Renovate PRs join the review queue by themselves with reviews closed.
- When one update breaks its group, hold it back in `renovate.json` with `allowedVersions` and a description naming the FireMUD job that tracks when to lift it (as TypeScript 7 is), so the rest can merge.
- Failing Renovate PRs are maintenance: push the smallest compatible fix to the Renovate branch, or use a replacement branch when needed. Kubectl, Helm, and Velero CLI updates change exact versions with publisher checksums; Velero runtime image and Terraform Helm updates stay digest-pinned and grouped with the CLI release.

## Review Completion Criteria

A PR is ready for the user's merge decision when:

- FireController shows its reviews finished, with no finding, routed finding or review thread still open. Reviews closed from the start (Renovate, tiny docs-only PRs) count as finished; reviews stopped early don't, unless the user waived Hosted;
- required CI is green on the exact head. A stacked PR may have no required checks, so confirm the relevant workflows really ran with the full tests against this PR's current base and head ([quick checks](./validation-and-runtime-proof.md#stacked-pr-quick-checks) never count). For same-repository PRs, require the green `Full CI` status on the exact head and verify its linked run. For fork PRs, which cannot publish that status, verify the successful full-test run directly against the same exact comparison. Confirm the branch contains any workflow changes it relies on;
- the proof in [validation and runtime proof](./validation-and-runtime-proof.md) is complete.

Check these before any merge or auto-merge the user asked for.

## Until FireController Covers These

These aren't specific to FireMUD. Each line is deleted once FireController has it, as skill guidance or a project setting.

The user's preferences:

- Give each PR a clear boundary and a reasonable size to review, with room for review fixes. Group small or related changes inside that boundary, even across domains; doing a different job isn't by itself a reason for a separate PR. Split when a PR gets hard to review or mixes in unrelated risk.
- Workers may split, add or retarget their own PRs within assigned work without asking. Take a much more fragmented stack, or an unclear owner, to the coordinator.
- Only the user adds rounds beyond a cap, removes a PR from the queue, or waives Hosted review. The waiver is for one oversized PR whose feature work CodeRabbit has already substantially covered; record the waived review as not run.
- Leave routed findings unassigned on the open list unless the receiving PR is clear. The coordinator or the user reviews that list at milestones and may prioritise deferred findings later.
