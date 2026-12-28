# Developer Workflows

[AGENTS.md](../../AGENTS.md) explains how we work on FireMUD. These guides cover individual tasks.

## Development Process And Repository Stewardship

- [pr-lifecycle.md](./pr-lifecycle.md) – FireMUD's own PR rules: the stack and queue, the PR template and LOC report, Renovate, and merge readiness.
- [Repo health check](../../.agents/skills/firemud-repo-health-check/SKILL.md) – At the user's request, check the mistakes log, CI, hosted environments, Renovate and worktrees.
- [validation-and-runtime-proof.md](./validation-and-runtime-proof.md) – Formatting, scoped checks, documentation hygiene, and canonical runtime/smoke proof selection.
- [ADR review format](./adr-review-format.md) – Status, supersession and review evidence for the ADR checker.
- [ai-delegation-and-review.md](./ai-delegation-and-review.md) – Who coordinates, how to delegate work and when to commission a review.
- [model-routing.md](./model-routing.md) – Model selection by task role across Codex and Claude, by `provider_mode`, with quota hand-off.

## Testing And Playtesting

- [login-session-smoke-tests.md](./login-session-smoke-tests.md) – Walks through the `LOGIN` + `LOOK` path over both WebSocket and Telnet, including expected transcripts and pointers back to the corresponding architecture and implementation-tracking documents.
- [player-playtest-checklist.md](./player-playtest-checklist.md) – Manual player-facing feature and cross-transport playtest workflow.
