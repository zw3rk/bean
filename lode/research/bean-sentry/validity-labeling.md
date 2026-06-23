---
type: Research
title: "bean-sentry validity labeling (Phase 3.4 / #64)"
---

# bean-sentry validity labeling (Phase 3.4 / #64)

**Status: BUILT + live (UTXO-rule core); phase-1-with-params + phase-2 are the documented deepening.**

The quarantined validator is implemented and running (`sentry-validator` service): it replays the
captured stream, fetches each block body from the coordinator (R2), decodes it with bean's *own*
ledger codec (`BlockView` + `ConwayBlockBody` + `ConwayTx.decodeBody`), and runs every tx through a
per-network, self-accumulated, **bounded** UTxO — the param-free **UTXO rule** (input-existence +
double-spend). It writes one `sentry.block_validation_result` row per captured block (accepted /
double_spent / unresolved tx counts), served publicly at `/v1/validation`.

Live verdicts (first 1000 blocks): mainnet 383 blk / 1434 tx → 550 accepted, 25 double_spent, 859
unresolved; preprod + preview similar. The shape is the cross-check that it is *correct*: `accepted`
= spends resolvable to an in-window output; `unresolved` = inputs created before the capture window
(the bootstrap gap, the early majority); `double_spent` = an input spent by two captured blocks (real
contention — but also fork branches, since we apply in capture order, see below).

Code: `LedgerView` (pure, TDD'd — verdicts + boundedness), `SentryValidator` (fetch + bean-codec
decode + classify; in-order, dedup-by-object-key so a block seen by ~12 sensors is applied once,
halt-on-unavailable, capped per pass), `ValidatorMain`. Tests in `sentry-enricher` incl. the
multi-sensor dedup regression.

## The deepening (still to do — its own milestone)

1. **Fork-aware double-spend.** `double_spent` currently counts "spent twice in the captured stream",
   which on a forking chain includes competing-branch contention (consensus orphans one). Isolating a
   *true* adversarial double-spend = apply only the winning chain (cross-reference the fork tracker's
   loser set), or label the contender by whether its block is a fork-loser.
2. **Witness rule (UTXOW) + value conservation.** Needs the resolved input values + protocol params
   (deposits/min-fee), i.e. a snapshot-bootstrapped ledger state — reuse `LedgerValidator` /
   `ValueConservation` against a real UTxO rather than the self-built window. This is the
   `tx_validation_result` (tx-level, with `tip_hash`) home; the block-level summary here is the first
   rung.
3. **Plutus phase-2** (`Phase2Validator`) once phase-1-with-state lands.

Below is the original design that this build realizes the first stage of.

---

This is the one bean-sentry task that was a genuine build rather than a wiring job. The rest of this
note is the design; the UTXO-rule stage above is now implemented against it.

## Goal

Label each captured block (and ultimately each captured tx) **accept** / **reject** by *validity* —
not by network consensus. The fork tracker already gives the **consensus** verdict (which branch the
network built on; losers + lost-tx fate). What's missing is the **ledger-validity** verdict: *would a
correct node accept this block's body?* That is the signal that catches an **adversarial peer** pushing
a structurally-fine but ledger-invalid block — the core reason a sentry exists.

## Why a shallow version is worthless

A structural/decode-only labeler (does it decode as a Conway block?) has **~zero signal on a live
network**: consensus already filters malformed blocks, so on mainnet/preprod/preview essentially every
captured block decodes. The valuable signal is strictly *ledger-level* invalidity, which **requires the
full ledger state** (UTxO + protocol params + the witness/value-conservation rules). There is no
cheap proxy; this is why the task is large and why no stub is shipped.

## Design — quarantined validator

1. **Quarantine.** A standalone component (own process / isolated ledger state), never the live node.
   It must never be able to influence forging or the public node's chain selection.
2. **Ledger state.** Bootstrap from a Conway snapshot (Mithril, as the node does) per network, then
   evolve it by applying the blocks the sentry observes *in consensus order* (the fork tracker already
   establishes the winning chain order). Reuse bean's existing **M2 phase-1** `LedgerValidator`
   (UTXO/UTXOW, value conservation, witnesses) — and later **M5 phase-2** Plutus — unchanged. This is
   the heavy part: it is essentially running a validating node's ledger layer over the captured feed.
3. **Label.** For each captured block at the tip, run phase-1 (then phase-2) validation against the
   evolving state → `accept` / `reject(reason)`. Write `tx_validation_result` /
   (a new) `block_validation_result` rows; surface via the API + observatory ("blocks a peer offered
   that a correct node would reject").
4. **Cross-check oracle.** A real bean node following the same network is the eventual oracle: any
   block bean *adopts* is accept; the validator's verdict must agree on the settled chain (a
   regression gate, mirroring the node's own from-genesis replay).

## Scope estimate

Multi-week: snapshot bootstrap + state evolution per network, the quarantine isolation, wiring
`LedgerValidator` over the captured/ordered feed, the result schema + API + viz, and the node
cross-check. It reuses bean's validators (no new crypto/ledger rules), but the plumbing to run them
over the sentry feed in isolation is substantial and warrants its own milestone.

## Dependencies (all already in place)

- Block bodies: the enricher fetches them from the coordinator (R2) — `block_contents` proves the
  decode path works end-to-end.
- Consensus order: the fork tracker's winning-chain resolution gives the apply order.
- Validators: `ledger-conway` phase-1 (+ `plutus-uplc` phase-2) exist and are tested.
