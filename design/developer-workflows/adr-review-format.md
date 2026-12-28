# ADR review format

The [ADR checker](../../dev-tools/validation/check-adr-review-status.py) compares each record with the checked decision queue. See the [status rules and registry](../architecture/decisions/README.md) for when to use each status. Example paths inside code blocks are relative to the ADR or the decision inventory where the example belongs.

## Machine-Readable Status Grammar

The value immediately following `## Status` is exactly one of these strings:

```text
Status ::= "Proposed - Pending Human Review"
         | "Accepted"
         | "Superseded"
         | "Withdrawn"
```

Status values do not contain replacement links, parentheticals, or other prose. When replacement detail is needed, the ADR may contain this separate machine-readable section with exactly one line:

```text
## Supersession

- Replacement ADR: [ADR NNNN](./adr-NNNN-example.md)
```

The replacement link must use the exact `ADR NNNN` label and an `adr-NNNN-*.md` target whose number matches the label in the canonical ADR directory. A formal `Superseded` ADR must contain exactly one strict `Supersession` entry with one valid replacement entry. A `Withdrawn` ADR may omit this section but must state its rationale for withdrawal; when present, it uses the same exact one-entry grammar. The pre-formal ADRs `0001` through `0011` retain their existing historical replacement prose as a validation-only legacy exception; that prose is not part of the grammar and is not permitted for reviewed ADRs.

## Status-to-Review Mapping

Every formal ADR must obey the status-to-review mapping below. Terminal statuses require checked queue evidence and completed review metadata; `Proposed - Pending Human Review` is the sole no-queue exception and must retain the exact pending metadata shape. Pre-formal ADRs `0001` through `0011` remain the separate historical exception:

| ADR Status | Human review status | Allowed human review disposition |
| --- | --- | --- |
| `Proposed - Pending Human Review` | `Pending` | `Pending`, with no checked provenance row |
| `Accepted` | `Completed` | `Accepted`, `Revised`, or `Deferred` when the record explicitly defines the current non-support boundary and revisit trigger |
| `Superseded` | `Completed` | `Superseded` |
| `Withdrawn` | `Completed` | `Withdrawn` |

`Deferred` is not a standalone ADR status. A checked `deferred` queue row may either record a canonical-design outcome without ADR provenance or link an `Accepted` ADR whose decision explicitly records the current non-support boundary and revisit trigger. In the latter case the ADR's completed review disposition is `Deferred` and must match the checked row exactly. A pending ADR cannot carry completed queue evidence.

## Review Metadata Contract

The `Decision Record` section of a reviewed ADR is machine-readable. A completed record must contain exactly one line for each of these fields:

- `Human review status: Completed`
- `Human review date: YYYY-MM-DD`
- `Human review disposition: Accepted`, `Revised`, `Deferred`, `Superseded`, or `Withdrawn` for an ADR provenance record
- `Review source:` followed by one or more backtick-delimited checked-queue decision keys separated by commas

For a formal `Withdrawn` ADR, the same `Decision Record` section must also contain exactly one non-empty `Withdrawal rationale:` field, whether or not `## Supersession` is present. Its value is normalized as single-spaced text by validation and must explain why the proposal was withdrawn.

Completed review metadata is distinct from the pending proposal shape: for `Accepted`, `Superseded`, or `Withdrawn` records, and for an `Accepted` record whose reviewed disposition is `Deferred`, `Review source` contains only one or more checked-queue decision keys and must never be `AI-AUTHORED-PENDING`. `AI-AUTHORED-PENDING` is metadata reserved exclusively for an ADR whose status is `Proposed - Pending Human Review` and whose review metadata has the exact pending shape below. It is not a completed review source, checked provenance, or human review evidence.

The authoritative provenance is the checked review queue in the [consequential decision inventory](../project-management/design-alignment/consequential-decision-inventory.md), not the ADR metadata alone. A checked queue row has this exact shape:

```text
- [x] `DECISION-KEY` — `accepted|revised|deferred|superseded|withdrawn` on YYYY-MM-DD; OUTCOME
- [x] `DECISION-KEY` — `accepted` on YYYY-MM-DD by [ADR NNNN](../../architecture/decisions/adr-NNNN-example.md)
- [x] `DECISION-KEY` — `accepted` on YYYY-MM-DD; [canonical contract](../../architecture/system-architecture-transactions.md#saga-vs-temporal-boundary); no ADR required
```

`OUTCOME` must be non-empty, use either the semicolon or `by` form shown in the queue, and contain one or more Markdown links. Provenance is label-based, not disposition-based: an ADR provenance reference is specifically a link labeled `[ADR NNNN]` whose target filename is `adr-NNNN-*.md`, and every such ADR link in any checked row receives that row's source key, date, and disposition. Every checked non-alias `accepted` or `revised` row with no exact `[ADR NNNN]` link may use the ordinary strict no-ADR form shown above: exactly one link labeled `[canonical contract]`, targeting an existing Markdown file inside `design/architecture` but outside the canonical ADR directory, with the outcome ending exactly `; no ADR required`. A checked `deferred` row without exact `[ADR NNNN]` provenance uses that same strict no-ADR form: exactly one link labeled `[canonical contract]`, targeting an existing Markdown file inside `design/architecture` but outside the canonical ADR directory, and the outcome must end exactly `; no ADR required`. A formal checked non-alias `superseded` row requires exact `[ADR NNNN]` provenance. A superseded replacement-map row is the narrow exception for a reviewed decision that is superseded by other decisions without creating its own ADR: it must use the documented `by` replacement-key form with backtick-delimited `DECISION-KEY` values, one or more non-provenance links labeled `[replacement ADR NNNN]`, each targeting the matching existing ADR in the canonical ADR directory, and the exact final suffix `; no ADR required`. These replacement links do not contribute ADR review metadata, and exact `[ADR NNNN]` or arbitrary labels are invalid in that form. A valid no-ADR row contributes no ADR review metadata. Checked non-alias rows with a `withdrawn` disposition always require exact `[ADR NNNN]` provenance. The deliberate deferred exception is an `Accepted` ADR that records the deferred non-support boundary and revisit trigger, in which case the row may carry one exact `[ADR NNNN]` link and the ADR's completed disposition must be `Deferred`. A superseded scan alias is a separate historical replacement mapping, not a superseded decision: every Markdown link in its outcome must be a replacement decision with either a non-provenance `[replacement ADR NNNN]` label targeting that exact canonical ADR, or a decision-key label such as `[JWT-01]` targeting an existing Markdown decision document. Exact `[ADR NNNN]` labels, arbitrary labels, external targets, and non-Markdown replacement references are invalid. Alias links do not contribute provenance to the historical row, and a replacement ADR receives provenance only from its own checked row. The sole superseded scan-alias key is `MS-AA-TOKEN-REVOCATION`; its outcome must end exactly `; retained as a historical service-scan alias.`. Other outcome prose may follow outcome links, but in strict no-ADR and superseded scan-alias rows it must precede the required final suffix. Distinct coupled queue rows may reference the same ADR only when their date and disposition agree. Duplicate source keys, conflicting duplicate ADR provenance, duplicate ADR links in one row, malformed checked rows, and checked rows without an outcome link are invalid. Unchecked rows are not parsed as completed review evidence.

For any ADR linked by an exact `[ADR NNNN]` provenance label in a checked queue row, all four completed review fields are mandatory and must match the aggregate queue evidence exactly:

- `Human review status: Completed`
- `Human review date: YYYY-MM-DD`
- `Human review disposition: Accepted`, `Revised`, `Deferred`, `Superseded`, or `Withdrawn` for an ADR provenance record
- `Review source:` followed by one or more backtick-delimited queue keys, for example `` `DECISION-KEY` `` or `` `DECISION-KEY`, `OTHER-KEY` ``

The pre-formal records `0001` through `0011` are the explicit exception only when no checked queue row links them; those historical records may omit review metadata. An AI-authored pending record is not completed review evidence and must use this exact shape instead; `AI-AUTHORED-PENDING` is valid only in this pending shape:

```text
## Status

Proposed - Pending Human Review

## Decision Record

- Human review status: Pending
- Human review date: Not yet reviewed
- Human review disposition: Pending
- Review source: `AI-AUTHORED-PENDING`
```

Validation precedence is fixed: first parse every checked queue row and validate its ADR references; then aggregate the checked rows for each ADR and require the ADR's completed metadata to match that aggregate exactly; finally validate the ADR `Status` independently. A terminal status requires checked queue evidence except for pre-formal ADR records `0001` through `0011`, while a pending proposal must retain the exact pending metadata shape above. The validator never infers human review from a terminal ADR status or from an unchecked queue row.
