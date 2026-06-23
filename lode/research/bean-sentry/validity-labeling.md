# bean-sentry validity labeling (Phase 3.4 / #64) — design, deferred build

**Status: designed, unbuilt.** This is the one bean-sentry intelligence task that is a genuine
multi-week build rather than a wiring job, and this note records *why* and *how* so it can be picked
up cleanly. Every other phase (1, 2, 4, 5 + pool attribution + fork resolution + lost-tx fate) is
**live + verified**; this one is the deliberate remainder.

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
