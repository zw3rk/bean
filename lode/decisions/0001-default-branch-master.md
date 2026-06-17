---
type: ADR
title: "ADR-0001: Default branch is `master`"
---

# ADR-0001: Default branch is `master`

- **Status:** Accepted
- **Date:** 2026-06-07

## Context

Project guidance is internally contradictory on the default branch (it says both
"never main / assume master" and "default to main"). Every IOG reference repo we
mirror and cross-reference (`cardano-node`, `cardano-base`, `cardano-ledger`,
`ouroboros-consensus`) uses `master`.

## Decision

We will use **`master`** as the default branch, gated behind `MAIN_BRANCH ?=
master` in the Makefile so it is a one-line change if ever needed.

## Consequences

- Zero cognitive friction when moving between cardano-bean and the IOG repos.
- Tooling (`repo-init.sh`, CI) keys off `$MAIN_BRANCH`.

## Alternatives considered

- `main` — rejected: diverges from the dominant convention in the ecosystem we
  mirror, and contradicts the stronger "never main / assume master" instruction.
