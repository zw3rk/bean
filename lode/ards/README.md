---
type: Overview
title: "Architecture requirements and product requirements documents"
---

# Architecture requirements and product requirements documents

`lode/ards/` collects higher-level requirements artifacts that should be
preserved as source material before they are split into concrete plans, ADRs,
runbooks, or implementation work packages. New requirements documents here
default to `type: PRD`; this README is the directory overview.

`lode/plan/` remains the home for active plans and PRDs that are already wired
into the roadmap or linked from operating guidance. Do not move existing PRDs
from `lode/plan/` into this directory just to normalize naming; keep them where
downstream links already expect them unless a move is trivial and all references
can be updated safely.
