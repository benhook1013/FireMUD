# Model Routing

Use this guide when choosing a model for a task, a subagent, or an independent review. It is the only place in the repository that names model families. [AI delegation and review](./ai-delegation-and-review.md) owns how delegation and review work; this guide only picks the model.

FireMUD runs on two providers: Codex (Astra, Sol and Luna) and Claude (Opus). Either can run low on usage or go down, so each role has a model for every provider mode.

## Principles

- Use the table as a starting point for the role and provider mode. Match effort to the work.
- Use the latest available version of each family, as reported by the tool's model metadata. Do not pin version identifiers.
- An explicit human model choice always wins. Keep the model and reasoning settings the human chose for a task.
- Use Codex efficiently. Choose Astra or Sol to suit the work. Luna is for subagents only.
- When starting a FireController worker, name both the model and reasoning effort. Use the names the runtime accepts.
- Prefer a reviewer or arbiter from the other provider (Codex versus Claude) when the mode allows, because different providers miss different things. That reviewer runs as a separate task, since a host cannot spawn the other provider's models. Otherwise use a different, stronger model from the same provider in a fresh context, or the author's own model in a fresh context when nothing stronger is eligible.
- Within one host, subagents use that host's models: a Codex orchestrator delegates to Codex models, a Claude orchestrator to Claude models. Work for the other provider goes through a separate task (a t3code thread or a FireController job), not a subagent. That includes table entries naming the other provider's model, such as Opus work under a Codex orchestrator in `codex_low`.

## Provider Mode

The FireController operator variable `provider_mode` says which providers to lean on. The human sets it; agents read it and never check usage or quota themselves. If it is unset or cannot be read, use `both`.

- `both`: both providers have room.
- `codex_low`: Codex usage is low; move work to Claude.
- `claude_low`: Claude usage is low; move work to Codex.

## Routing Table

| Role | What it covers | `both` | `codex_low` | `claude_low` |
| --- | --- | --- | --- | --- |
| Orchestrator | Plans and runs a workstream, integrates and verifies subagent work, owns PRs | Astra, Sol or Opus | Opus | Astra or Sol |
| Bulk executor (subagent) | Bounded investigation, mechanical edits, straightforward test updates | Astra or Luna `high` under Codex, Opus `medium` under Claude | Opus `medium` | Astra or Luna `high` |
| Deep executor (subagent or task) | Substantial multi-file implementation, wide reading, documentation rewrites | Astra, Luna `xhigh` or Sol `medium` under Codex, Opus `high` under Claude | Opus `high` | Astra, Luna `xhigh` or Sol `medium` |
| Independent reviewer | Fresh-context review or commissioned audit | Astra, Sol or Opus at `high`, preferably from the other provider | Opus `high`, fresh context | Astra or Sol at `high`, fresh context |
| Arbiter | Conflicting evidence, competing options, consequential analysis | Astra, Sol or Opus at `high`, preferably independent of the evidence | Opus `high` | Astra or Sol at `high` |

Codex offers `low`, `medium`, `high` and `xhigh`. Claude also offers `max`, which we don't use.

## Escalation

- Start with the effort suited to the role and raise it if needed.
- After two inconclusive passes, change model family if the provider mode allows it, rather than climbing further on the same model.

## Capacity, Quota, And Outages

- **Model at capacity** (a temporary capacity error): wait 30 to 60 seconds and retry the same model once. If that fails, use the next model the role allows in the current mode and tell the human when the substitution starts.
- **Usage or quota limit, or provider down:** stop starting new work on that provider. Bring the current step to a safe checkpoint, record the state and next step in the FireController job (or, for a task without one, in its own thread), and hand off to the remaining provider using the column for that situation (`codex_low` when Codex is out, `claude_low` when Claude is out). Tell the human when the substitution starts; the human decides whether to change `provider_mode`.
- When a provider is back, do not redo finished work. New assignments follow the current mode.
- If no permitted model is available, report a capacity blocker and continue any other authorized work.
- Report every substitution in the end-of-round delegation line, separately from reasoning-driven escalation.

## Host Notes

These are harness mechanics, not policy.

- **Codex:** `agent thread limit reached` is a harness slot limit, not model capacity. Do not change models; recover a slot without discarding useful active threads, or report the blocker. When editing a non-default worktree with `apply_patch`, use absolute paths.
- **Claude Code:** reads [CLAUDE.md](../../CLAUDE.md), which imports `AGENTS.md`. Subagents run through the Agent tool; pass the model and effort from the table. Repository skills are visible through `.claude/skills`, which links to `.agents/skills`.
