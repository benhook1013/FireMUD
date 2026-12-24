# Pull Request Lifecycle

What FireMUD adds to FireController's own guidance on PRs, reviews and CI. FireController runs reviews and is the official record of them. Its `firecontroller-reviews` skill covers the queue, deciding and routing findings, review threads, pushing during a review, stack updates and CI waits; follow it. [AGENTS.md](../../AGENTS.md) has the rules on merging, closing and draft.

## Review And Status

- Review channels: Hosted is CodeRabbit on GitHub, CLI is the CodeRabbit CLI run by FireController. FireController starts both from its queue; CodeRabbit's own automatic reviews are off. Never ask CodeRabbit for a review directly.
- The user's holds, pauses and review limits on a PR stand until the user changes them. Only the user adds rounds beyond a cap. Never enable paid review capacity.
- Don't loop on `gh` for CI status: every agent shares one GitHub rate limit.

## Finding Triage

The skill defines accept, route, defer and reject. FireMUD's fix policy:

- Check a finding against the code before deciding it. Reject duplicates and ones already handled, and say which.
- A defect this PR introduces (a regression, a security or data-integrity problem, or a broken documented contract) is always fixed here. Don't route or defer work this PR needs to be correct or proven: fix it here, or split the PR under [Change And Merge Policy](#change-and-merge-policy).
- When a finding lands on an earlier fix, or in an area that already drew findings, fix the cause: simplify or delete there, and use the real tool rather than imitating it, instead of adding another special case.
- The Overseer or the user reviews routed findings at milestones so they don't pile up unowned, and may prioritize deferred ones later.

## Review Orchestration

- Run focused checks of the changed behavior before marking a PR ready.
- Finished reviews still count after the head moves, so FireController won't ask for another look at later code. New functionality, a changed contract, materially broader risk, or a base change that alters the PR's own diff needs another round; if none are left, ask the user. Fixes and restacks that do none of these don't.
- Don't retarget a PR while its Hosted review is running.
- Subagent review isn't part of normal PR work and never replaces a Hosted review; [when to use it](./ai-delegation-and-review.md#independent-review-evidence).

## Review Completion Criteria

A PR is ready for the user's merge decision when:

- every finding is decided, every accepted one, including those routed here, is fixed at the current head, and every thread is resolved, outdated ones included (people close their own);
- every required review channel has used its rounds or tapered out, unless its reviews were closed from the start (Renovate, tiny docs-only PRs) or the user waived Hosted. Reviews stopped early don't count as finished;
- required CI is green on the exact head. A stacked PR may have no required checks, so confirm the relevant workflows really ran, and that the branch contains any workflow changes it relies on;
- the proof in [validation and runtime proof](./validation-and-runtime-proof.md) is complete, including focused tests for important changed behavior that patch coverage shows is untested;
- the title and body are current.

GitHub `CLEAN`, zero threads or green CI alone isn't readiness. Don't call a head reviewed if it wasn't.

Check these criteria before any merge or auto-merge the user asked for. GitHub requires no approving review, so a push after auto-merge is armed can merge unreviewed: turn it off before pushing new functionality, and check the new head before turning it back on.

## Change And Merge Policy

- Prefer the fewest PRs that stay reviewable. Group related or small changes, even across domains. Split only when a combined PR would be hard to review or would mix unrelated risk, such as a risky runtime change with routine docs. State the grouped scope in the PR Summary.
- Hosted reviews at most 100 changed files. Plan feature PRs at around 80 to leave room for fixes. A review skipped for size isn't coverage: split the PR or report the blocker. Only the user can waive Hosted review, for one oversized PR whose feature work CodeRabbit has already substantially covered. Record the waived review as not run.
- A file limit changes how work is split, never what is correct. Don't drop needed changes, move code to the wrong owner, or mix unrelated risk to fit under it.
- You may split, add or retarget your own PRs within your assigned work without asking. When a finding or proof moves to another PR, note it in both PR bodies. If a parent needs behavior its child supplies, the parent isn't ready until that behavior lands: make the child an independent PR into `develop`, or merge it into the parent and revalidate. Take a much more fragmented stack, or an unclear owner, to the coordinator.
- Renovate opens or refreshes two grouped PRs, routine and major, only at night, NZ time, even when a branch conflicts with `develop`. Security updates come separately, at any time. Renovate PRs join the review queue by themselves with reviews closed. When one update breaks its group, hold it back in `renovate.json` with `allowedVersions` and a description naming the FireMUD job that tracks when to lift it (as TypeScript 7 is), so the rest can merge.
- Failing Renovate PRs are maintenance: push the smallest compatible fix to the Renovate branch, or use a replacement branch when needed. Kubectl, Helm, and Velero CLI updates change exact versions with publisher checksums; Velero runtime image and Terraform Helm updates stay digest-pinned and grouped with the CLI release.

## Branch And PR Hygiene

- Open or update a PR when a branch reaches a coherent checkpoint so CI can run. Product PRs go on top of the one open stack; only dependency updates and urgent fixes target `develop` directly. Don't open placeholder PRs.
- Add every PR you open to the FireController queue when it opens, drafts included (not Renovate or throwaway proof PRs). Enqueue tiny docs-only PRs with review closed. Removing a PR from the queue needs the user's OK.
- After a parent merges, make sure its child targets `develop` before you push to the child; FireController usually retargets it.
- Every PR body, draft included, follows the [PR template](../../.github/pull_request_template.md) headings. Pass the Markdown through a file or stdin, not literal `\n` strings. Avoid needless title or body edits: each one starts metadata-only gate runs.
- The [PR LOC Report](../../.github/workflows/pr-loc-report.yml) workflow owns the generated LOC section: keep the `firemud:cloc-report` marker block intact and never write counts by hand. It isn't a readiness gate.
- [CI/CD](../architecture/system-architecture-cicd.md#pull-request-runtime-and-preview-chain) owns CI coverage for stacked bases, required gate names, preview limits, what each workflow result proves, and when a retarget or metadata edit [needs fresh proof](../architecture/system-architecture-cicd.md#required-gate-preservation).
- Use `dev-tools/validation/report-worktree-pr-topology.sh` for branch, worktree, and PR inventory (`--pr <number>` for one stack, `--json` for machine output, `--include-renovate` to include Renovate PRs).
