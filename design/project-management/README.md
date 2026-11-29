# Project Management Docs

This section records implementation status, design/code reconciliation, reusable review material, and project history. It does not own product requirements or technical target-state contracts: use [product documentation](../product/README.md) and [architecture](../architecture/README.md) for those authorities.

## Document Roles And Routing

- Implementation trackers record current capability implementation and proof status; they do not define product or technical behavior.
- Design-alignment files record allocation, inventory, review, and application status; they are non-normative coordination artifacts.
- The AI task prompt library, review checklists, and recurring sweeps provide reusable review material and procedures; they do not create a second backlog or authority surface.
- AI observations are a short-lived inbox for reusable process, tooling, environment, and design lessons. Testing focus areas record recurring risk families and canonical proof surfaces, not individual bugs or current jobs.
- Use [developer workflows](../developer-workflows/README.md) for repeatable contributor procedures. Product, architecture, operations, and user-guide documents remain in their respective owning directories.

## Current Implementation Status

Domain-centric [implementation tracking](./implementation-tracking/README.md) is the canonical active status surface. The `slice-support/` directory remains a partial supplemental collection of capability-specific proof and playtest material; its legacy path name is retained pending a separate rename-only cleanup.

Key files include:

- [**AGENTS.md**](../../AGENTS.md) – Repository-wide AI coding and documentation guidelines.
- [**Product documentation**](../product/README.md) – Canonical product requirements, capability taxonomy, and observable user journeys.
- [**implementation-tracking/**](./implementation-tracking/README.md) – Domain-centric implementation status and the canonical surface for active capability tracking.
- [**design-alignment/**](./design-alignment/README.md) – Capability allocation, consequential-decision inventory, and point-in-time design/code/proof reconciliation.
- [**project-shape-history.md**](./project-shape-history.md) – Append-only dated assessments of overall implementation shape and convergence risk.
- [**slice-support/**](./slice-support/README.md) – Capability-specific regression notes, instrumentation references, and playtesting support docs.
- [**player-playtest-checklist.md**](../developer-workflows/player-playtest-checklist.md) – High-level manual player-facing feature verification workflow.
- [**ai-task-prompt-library/**](./ai-task-prompt-library/) – Reusable prompt material for architecture and implementation review workflows.
- [**ai-observations.md**](./ai-observations.md) – Append-only inbox for reusable AI process, tooling, environment, and design observations.
- [**recurring-code-review-sweeps.md**](./recurring-code-review-sweeps.md) – Reusable convergence and safety sweep patterns distilled from recurring review findings.
- [**review-checklists.md**](./review-checklists.md) – Architecture and completion-review criteria applied before calling a slice complete, content-checked by repository validation.
- [**design-assumptions.md**](./design-assumptions.md) – Product and implementation assumptions that inform planning.
- [**testing-focus-areas.md**](./testing-focus-areas.md) – Testing priorities and quality-risk areas.
