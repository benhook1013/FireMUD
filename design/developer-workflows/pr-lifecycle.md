# Pull Request Lifecycle

FireMUD's own PR rules. FireController's `firecontroller-reviews` skill covers how reviews, findings, stacks and CI waits work, and [AGENTS.md](../../AGENTS.md) covers merging, closing and draft.

## Branch And PR Hygiene

- Product PRs go on top of the one open stack. Only dependency updates and urgent fixes target `develop` directly.
- Add every PR you open to the FireController queue when it opens, drafts included (not Renovate or throwaway proof PRs). Enqueue tiny docs-only PRs with review closed.
- Every PR body follows the [PR template](../../.github/pull_request_template.md) headings. Avoid needless title or body edits: each one starts metadata-only gate runs.
- The [PR LOC Report](../../.github/workflows/pr-loc-report.yml) workflow owns the generated LOC section: keep the `firemud:cloc-report` marker block intact and never write counts by hand. It isn't a readiness gate.
- [CI/CD](../architecture/system-architecture-cicd.md#pull-request-runtime-and-preview-chain) owns CI coverage for stacked bases, required gate names, preview limits, what each workflow result proves, and when a retarget or metadata edit [needs fresh proof](../architecture/system-architecture-cicd.md#required-gate-preservation).
- Use `dev-tools/validation/report-worktree-pr-topology.sh` for branch, worktree, and PR inventory (`--pr <number>` for one stack, `--json` for machine output, `--include-renovate` to include Renovate PRs).

## Renovate

- Renovate opens or refreshes two grouped PRs, routine and major, only at night, NZ time, even when a branch conflicts with `develop`. Security updates come separately, at any time. Renovate PRs join the review queue by themselves with reviews closed.
- When one update breaks its group, hold it back in `renovate.json` with `allowedVersions` and a description naming the FireMUD job that tracks when to lift it (as TypeScript 7 is), so the rest can merge.
- Failing Renovate PRs are maintenance: push the smallest compatible fix to the Renovate branch, or use a replacement branch when needed. Kubectl, Helm, and Velero CLI updates change exact versions with publisher checksums; Velero runtime image and Terraform Helm updates stay digest-pinned and grouped with the CLI release.

## Review Completion Criteria

A PR is ready for the user's merge decision when:

- FireController shows its reviews finished, with no finding, routed finding or review thread still open. Reviews closed from the start (Renovate, tiny docs-only PRs) count as finished; reviews stopped early don't, unless the user waived Hosted;
- required CI is green on the exact head. A stacked PR may have no required checks, so confirm the relevant workflows really ran, and that the branch contains any workflow changes it relies on;
- the proof in [validation and runtime proof](./validation-and-runtime-proof.md) is complete, including focused tests for important changed behavior that patch coverage shows is untested;
- the title and body are current.

Check these before any merge or auto-merge the user asked for.

## Until FireController Covers These

These aren't specific to FireMUD. Each line is deleted once FireController has it, as skill guidance or a project setting.

Good practice for any project:

- Check a finding against the code before deciding it. Reject duplicates and ones already handled, and say which.
- Always fix a defect the PR introduces in that PR. Don't route or defer work the PR needs to be correct or proven: fix it there or split the PR.
- When findings keep hitting the same area, simplify or delete there instead of adding another special case.
- Finished reviews still count after new commits, so nothing asks for another look. New functionality, a changed contract, broader risk, or a base change that alters the PR's own diff needs another round. Direct fixes and plain restacks don't.
- Don't retarget a PR while its Hosted review is running.
- After a parent merges, make sure its child targets the main branch before you push to the child.
- When a finding or proof moves to another PR, note it in both PR bodies. A parent that needs behavior its child supplies isn't ready until that behavior lands.
- Turn auto-merge off before pushing new functionality, and check the new head before turning it back on.
- A review skipped for size isn't coverage. Don't drop needed changes, move code to the wrong owner or mix unrelated risk to fit under a file limit.
- Never ask CodeRabbit for a review directly, and never enable paid review capacity.
- Pass a PR body through a file or stdin, not literal `\n` strings.

The user's preferences:

- Plan feature PRs at around 80 files, to leave room for fixes under the 100-file limit.
- Prefer the fewest PRs that stay reviewable: group related or small changes, even across domains, and split only for unrelated risk or when a PR gets hard to review.
- Workers may split, add or retarget their own PRs within assigned work without asking. Take a much more fragmented stack, or an unclear owner, to the coordinator.
- Only the user adds rounds beyond a cap, removes a PR from the queue, or waives Hosted review. The waiver is for one oversized PR whose feature work CodeRabbit has already substantially covered; record the waived review as not run.
- The Overseer or the user reviews routed findings at milestones so they don't pile up unowned, and may prioritize deferred ones later.
