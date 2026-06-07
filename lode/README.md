# lode/ — living documentation

> *Lode*: a vein of ore. This is where we mine and refine knowledge about
> Cardano so the code can stay small and sharp. Everything we research, decide,
> or discover lands here (rule 2). Code comments link here; docs here link to
> source + upstream specs.

## Layout

- `glossary.md` — domain vocabulary (UTxO, KES, VRF, slot/epoch, mux, …).
- `research/` — digests of specs and reference implementations.
  - `reference-nodes/` — cardano-node (Haskell), Amaru (Rust), Dingo (Go).
  - `ouroboros-network/` — mux wire format, mini-protocols, handshake.
  - `cbor-cddl/` — the CBOR subset we implement; where the CDDL lives.
  - `crypto/` — VRF/KES/hashing notes (rule 10 reference trail).
- `decisions/` — Architecture Decision Records (ADRs). Start at `0000` template.
- `runbooks/` — operational how-tos (connect to Preview, the tech-debt ritual).

## Conventions

- Multi-agent research is reconciled in a `REVIEW.md` per topic before coding (rule 11).
- Every non-obvious design choice gets an ADR.
- Mark open questions explicitly with **OPEN:** so they are easy to grep.

## Index

Run `make docs` to regenerate the block below.

<!-- INDEX:BEGIN -->
<!-- INDEX:END -->
