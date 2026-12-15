# SDD Dynamo Constitution

## Core Principles

### I. Document Clearly

- Every component MUST have documentation stating what it does, how it is used, and which
  section of `design_spec.md` it implements.
- Every public interface (HTTP endpoint, TCP message, or exported function) MUST document its
  inputs, outputs, and errors.
- Every configuration parameter MUST document its meaning, default value, and tradeoffs.
- Every design decision MUST be recorded with its reason. Departures from the Dynamo paper MUST
  be labeled as departures and MUST state what is gained and what is given up.
- Known gaps and accepted risks MUST be written down where a reader will meet them.
- Documentation MUST use plain language, define each term on first use, and use the same name
  for a concept in the spec, the code, and the UI.
- A change that makes documentation inaccurate MUST update it in the same change.

**Rationale**: Dynamo's behavior depends on subtle tradeoffs. A reader must be able to learn
what the system does, and why, without reverse-engineering the code.

### II. The Design Spec Is the Source of Truth

- `design_spec.md` defines the intended behavior of the system. Feature specs, plans, tasks, and
  code MUST agree with it and MUST cite the sections they rely on.
- Where `design_spec.md` and the Dynamo paper disagree, `design_spec.md` governs. The paper is
  background reference, not a requirement.
- If implementation shows that the design is wrong or incomplete, `design_spec.md` MUST be
  updated before or together with the code. Code MUST NOT silently diverge from it.
- An item marked **To fill** is an open decision. It MUST be resolved by the authors and recorded
  in `design_spec.md` before work that depends on it is implemented. It MUST NOT be filled by an
  unstated assumption, whether by a person or an LLM agent.

**Rationale**: This project uses Spec Driven Development. Generating an implementation from a
spec only works if the spec is accurate, current, and explicit about what is undecided.

## Project Constraints

The project rebuilds Amazon Dynamo as a highly available, eventually consistent key-value store.
Design details and parameter values live in `design_spec.md` and are not repeated here, so that
there is one place to change them.

Reference material, including the Dynamo paper, lives in `docs/`.

## Development Workflow

- Work MUST follow the Spec Kit order: constitution → specify → clarify → plan → tasks →
  implement.
- Open questions MUST be settled during specify or clarify, not during implement.
- Each plan's Constitution Check MUST confirm that the plan cites the relevant `design_spec.md`
  sections, depends on no unresolved **To fill** item, and includes its documentation work.
- A task is complete only when its documentation is complete and matches the implemented behavior.

## Governance

This constitution governs how the project is developed and takes precedence over other project
practices. `design_spec.md` governs what the system does.

- **Amendments**: A change to this constitution MUST be agreed by both authors, committed to the
  repository, and accompanied by a reason in the commit message.
- **Versioning**: Versions follow MAJOR.MINOR.PATCH. MAJOR removes or redefines a principle
  incompatibly, MINOR adds a principle or section or materially expands guidance, and PATCH
  clarifies wording without changing meaning.
- **Compliance**: Every plan and every change review MUST check compliance with these principles.
  A violation MUST be fixed, or justified in writing in the plan, before the change is merged.

**Version**: 1.0.0 | **Ratified**: 2026-12-15 | **Last Amended**: 2026-12-15
