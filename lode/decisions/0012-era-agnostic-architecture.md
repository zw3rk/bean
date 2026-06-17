---
type: ADR
title: "ADR-0012: Era-agnostic architecture (Conway → Dijkstra hard-fork readiness)"
---

# ADR-0012: Era-agnostic architecture (Conway → Dijkstra hard-fork readiness)

<!-- Numbered 0012: 0011 is taken by the in-flight bean-wallet branch's
     0011-bean-index-component.md (worktree-golden-spinning-simon). -->


- **Status:** Accepted — **M7.0 implemented** (the `Era` model + registry, the
  block/header decode seam, and all era constants derived from `Era`; commits
  76d54f3, b090d35, 953b903). M7.1+ (Dijkstra byte codecs) remain deferred until the
  Dijkstra ledger CDDL freezes (plan §7).
- **Date:** 2026-06-11
- **Related:** execution plan [../plan/dijkstra-hardfork.md](../plan/dijkstra-hardfork.md);
  [ADR-0004](0004-conway-snapshot-bootstrap.md) ("adding Dijkstra is a new union
  arm, not a rewrite"); [ADR-0009](0009-extract-consensus-module.md) (consensus
  separation). Spec grounded upstream: `IntersectMBO/cardano-ledger@cd8b7fab`
  (2026-06-03), `IntersectMBO/ouroboros-consensus@04a5353c` (2026-06-10).

## Context

bean is statically Conway. The era is hard-coded in a few constants
(`BlockHeader.CONWAY_ERA=6`, `BlockView.CONWAY_BLOCK=7`, `GenTx`/`LocalStateQueryDispatcher.CONWAY_ERA_INDEX=6`,
the `ForgeLoop` wrappers) and every CBOR codec is a static method on a
`Conway*`-named class. There is **no era abstraction**. At a Conway→Dijkstra fork
bean stays *connected* (all eras share the N2N wire version) but **stalls** at the
first era-8 block (`requireConway()` fails loud — no corruption, no advance).

Upstream confirms Dijkstra is **not** "Conway with a new tag": it is `CardanoEras`
index 7 / block arm 8 / `ns8` index 7, **protocol major version 12**, and it
changes the block body (CIP-176 non-segregated), the tx body (`guards`,
`sub_transactions`, `direct_deposits`, `account_balance_intervals`), redeemers
(map-only + tag 6), pparams (keys 34–37), and adds Plutus V4. The **consensus**
layer (Praos header/nonce/KES/VRF, state carry-over) is, by contrast, a *soft*
transition (≈ identity). bean is **downstream of enactment** — the network performs
the HardForkInitiation; bean only recognises the era on the wire and carries its
own state across.

## Decision

Make the era an **explicit dimension** rather than an implicit Conway assumption:

1. An `Era` enum (`CONWAY`, `DIJKSTRA`, …) and a single **era registry** owning the
   wire identity (block arm, `ns` index, protocol-version window) and resolving an
   `EraCodec` facade (header decode/verify + body-hash, block-body decode, tx-body/
   witness decode, TxOut encode, pparams decode).
2. Decode/follow/serve/forge **dispatch on the decoded era tag** via the registry
   instead of asserting Conway. Conway and Dijkstra are sibling implementations of
   the same interfaces (likely a thin `ledger-api` module + `ledger-conway` /
   `ledger-dijkstra` siblings — to be confirmed; plan §10).
3. Roll out in stages (plan §5): **M7.0** registers only Conway — a
   behaviour-preserving refactor with **zero spec risk**, done now; **M7.1+** add
   Dijkstra additively, gated on the ledger CDDL freezing.

## Consequences

- **+** bean can traverse the fork (follow → validate → forge) without a rewrite;
  the scattered Conway constants collapse to one registry; future eras are additive.
- **+** M7.0 is decoupled from the (still-moving) Dijkstra spec, so progress starts
  immediately and safely.
- **−** A new abstraction layer + a second era module is real surface area; the
  per-era codecs (esp. the CIP-176 block-body hash and CIP-118 sub-transactions)
  are non-trivial and must be golden-tested against upstream before committing
  byte formats.
- **−** The Dijkstra spec is pre-freeze (V4 witnessing, Peras cert, `is_valid`,
  V4 cost model all in flux) — codecs must be (re-)pinned to an upstream commit at
  implementation time, not now.

Supersedes the implicit "Conway-only, fail-loud at other eras" stance for the
follow/validate/serve paths; the fail-loud guard remains the correct behaviour for
any era **not yet registered**.
