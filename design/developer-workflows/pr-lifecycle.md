# Pull Request Lifecycle

What FireMUD adds to FireController's own guidance on PRs, reviews and CI. FireController runs reviews and is the official record of them. Its `firecontroller-reviews` skill covers the queue, deciding and routing findings, review threads, pushing during a review, stack updates and CI waits; follow it, and don't restate it here. [AGENTS.md](../../AGENTS.md) has the rules on merging, closing and draft.

## Review And Status

- Review channels: Hosted is CodeRabbit on GitHub, CLI is the CodeRabbit CLI run by FireController. CodeRabbit's automatic reviews are off. Reviews run only through the FireController queue; never ask CodeRabbit for one directly.
- The user's holds, pauses and review limits on a PR stand until the user changes them. Only the user adds rounds beyond a cap. Never enable paid review capacity.
- Don't loop on `gh` for CI status: every agent shares one GitHub rate limit. Read GitHub directly only for failed-job logs.

## Finding Triage

The skill defines accept, route, defer and reject. FireMUD's fix policy:

- Check a finding against the code before deciding it.
- Fix what belongs in this PR's purpose, including cheap worthwhile improvements and nits. A defect this PR introduces (a regression, a security or data-integrity problem, or a broken documented contract) is always fixed here.
- Don't route or defer work this PR needs to be correct or proven. Split the PR instead, under [Change And Merge Policy](#change-and-merge-policy).
- Default to the smallest correct fix. When findings keep landing in the same area or on an earlier fix, fix the cause: simplify or delete there, and use the real tool rather than imitating it, instead of adding another special case. If that needs a component replaced or a cross-module change, raise it with the Overseer or the user.
- The Overseer or the user reviews the routed and deferred backlog at milestones.

## Review Orchestration

- Run focused checks of the changed behavior before marking a PR ready. Reviews start then and don't wait for CI.
- Finished reviews still count after the head moves, so FireController doesn't ask for another look at later code. If you add new functionality, change a contract, broaden the risk or change the diff's base after the reviews finish, the PR needs another review round. Direct fixes to findings don't.
- Don't retarget a PR while its Hosted review is running.
- Subagent review isn't part of normal PR work and never replaces a Hosted review. [AI delegation and review](./ai-delegation-and-review.md#independent-review-evidence) lists when to use it.

## Review Completion Criteria

A PR is ready for the user's merge decision when:

- every finding is decided, every accepted one is fixed at the current head, every finding routed to this PR is settled, and every thread is resolved, outdated ones included;
- every required review channel has finished its configured rounds. A round cap or stop that cuts reviews short doesn't count as finished;
- required CI is green on the exact head. A stacked PR may have no required checks, so confirm the relevant workflows really ran, and that the branch contains any workflow changes it relies on;
- the proof in [validation and runtime proof](./validation-and-runtime-proof.md) is complete, including focused tests for important changed behavior that patch coverage shows is untested;
- the title and body are current.

GitHub `CLEAN`, zero threads or green CI alone isn't readiness. Don't call a head reviewed if it wasn't.

GitHub requires no approving review, so a push after auto-merge is armed can merge unreviewed. Turn auto-merge off before pushing new functionality, and re-check these criteria on the new head before turning it back on.

## Change And Merge Policy

- Prefer the fewest PRs that stay reviewable. Group related or small changes, even across domains. Split only when a combined PR would be hard to review or would mix unrelated risk, such as a risky runtime change with routine docs. State the grouped scope in the PR Summary; Finding Triage judges what belongs against it.
- Hosted reviews at most 100 changed files. Plan feature PRs at around 80 to leave room for fixes. A review skipped for size isn't coverage: split the PR or report the blocker. Only the user can waive Hosted review, for one oversized PR whose feature work CodeRabbit has already substantially covered. Record the waived review as not run.
- A file limit changes how work is split, never what is correct. Don't drop needed changes, move code to the wrong owner, or mix unrelated risk to fit under it.
- You may split, add or retarget your own PRs within your assigned work without asking. When a finding or proof moves to another PR, note it in both PR bodies. If a parent needs behavior its child supplies, the parent isn't ready until that behavior lands: make the child an independent PR into `develop`, or merge it into the parent and revalidate. Take a much more fragmented stack, or an unclear owner, to the Overseer.
- Renovate opens or refreshes two grouped PRs only at night, NZ time, even when a branch conflicts with `develop`: routine updates and major updates. They join the review queue by themselves with reviews closed. When one update breaks its group, hold it back in `renovate.json` with `allowedVersions` and a description naming the FireMUD job that tracks when to lift it (as TypeScript 7 is), so the rest can merge.
- Failing Renovate PRs are maintenance: push the smallest compatible fix to the Renovate branch, or use a replacement branch when needed. Kubectl, Helm, and Velero CLI updates change exact versions with publisher checksums; Velero runtime image and Terraform Helm updates stay digest-pinned and grouped with the CLI release.

## Branch And PR Hygiene

- Open or update a PR when a branch reaches a coherent checkpoint so CI can run. Product PRs go on top of the one open stack; only dependency updates and urgent fixes target `develop` directly. Don't open placeholder PRs.
- Add every PR you open to the FireController queue when it opens, drafts included (not Renovate or throwaway proof PRs). Enqueue tiny docs-only PRs with review closed. Removing one needs the user's OK.
- After a parent merges, retarget its child to `develop` before pushing to the child, unless FireController has already done it.
- Every PR body, draft included, follows the [PR template](../../.github/pull_request_template.md) headings. Pass the Markdown through a file or stdin, not literal `\n` strings. Avoid needless title or body edits: each one starts metadata-only gate runs.
- The [PR LOC Report](../../.github/workflows/pr-loc-report.yml) workflow owns the generated LOC section: keep the `firemud:cloc-report` marker block intact and never write counts by hand. It is informational, not a readiness gate. If it is stale, re-run LOC from the latest non-metadata `CI — Validation` run on the current head and base once no Hosted review is active. If no such run exists for the current comparison, run substantive Validation first.
- [CI/CD](../architecture/system-architecture-cicd.md#pull-request-runtime-and-preview-chain) owns CI coverage for stacked bases, required gate names, preview limits, what each workflow result proves, and when a retarget or metadata edit [needs fresh proof](../architecture/system-architecture-cicd.md#required-gate-preservation).
- Use `dev-tools/validation/report-worktree-pr-topology.sh` for branch, worktree, and PR inventory (`--pr <number>` for one stack, `--json` for machine output, `--include-renovate` to include Renovate PRs). Keep unmerged branches.
