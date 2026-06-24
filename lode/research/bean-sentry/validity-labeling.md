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

---

## Detailed implementation plan — the deep dry-run validator (#74 / #75 / #76)

Fork-aware double-spend (deepening #1) shipped as **#73**. What remains (#74/#75/#76) is the
*ledger-state* validator: judge a captured tx/block with the **full** Conway rules against a **real,
live UTxO + protocol params**, not the self-built window. Scoped here into ordered work items.

> **The architecture is decided in [ADR-0025](../../decisions/0025-sentry-dry-run-validator.md)**
> (2026-06-24). Summary below; the ADR is authoritative for the host/source/quarantine choices.

> **Status (2026-06-24): the `sentry-validator` module + surface are BUILT + tested.**
> - `LiveLedgerState` (#86) — off-heap LSM UTxO + pparams at the tip; resolve/applyBlock/applyTx.
> - `SnapshotUtxoScan` (#86) — Mithril-snapshot bootstrap of the off-heap UTxO (MemPack→Conway).
> - `CapturedTxFeed` (#87) — `tx_body_seen` → coordinator fetch → `decodeTransaction`.
> - `DryRunValidator` (#74 + #75) — phase-1 (`LedgerValidator`) + phase-2 (`Phase2Validator`) → at-tip verdict.
> - `VerdictWriter` (#88) — `tx_validation_result.jsonl` + `load.sh` ClickHouse load.
> - `OracleReplay` (#76) — settled-replay accept-side regression gate (validate-then-apply).
> - Surface (#89) — `GET /v1/tx-validation` (sentry-api-cf) + observatory panel + a cron that posts
>   each new reject to Telegram.
>
> **Remaining work** is analyzed in detail in
> [dry-run-validator-remaining.md](dry-run-validator-remaining.md): the headline gaps are
> `BlockEvolveFeed` winning-chain ordering + rollback (§1) and running the real accept-side soak (§2);
> then pparams currency, phase-1 DELEG/GOV completeness, deployment/durability, signal quality, and
> the snapshot-bootstrap tech-debt. `DryRunValidatorMain` assembles the (library-complete, unit-tested)
> components; the residual is fork-correctness + production hardening.

### Architecture

- **Host: a standalone, quarantined process — a new `sentry-validator` module** (`DryRunValidatorMain`),
  *not* bean-index and *not* the live node. Quarantine is structural (separate process, read-only
  ledger view, no path to mempool/wire/forging). The decisive force: phase-1/phase-2 need
  `resolve(TxIn) → UtxoEntry` + `ProtocolParams`, a shape bean-index's *Match index* does not have;
  node-app's `SnapshotUtxo` has the shape but is N2C-coupled inside `node-app`. So we reuse the
  **primitives** both are built from, not either wrapper. (Full rationale + rejected alternatives:
  ADR-0025.)
- **Live UTxO + pparams (the foundation).** Bootstrap from a Mithril Conway snapshot
  (`SnapshotLoader.forEachUtxo`, ledger-conway), evolve by the **winning-chain** blocks (consensus
  order from the forktracker; bodies from R2), and expose `resolve(TxIn) → UtxoEntry` + current
  `ProtocolParams`. Heap-bounded / off-heap via the `LsmUtxoStore` (storage; ADR-0022) — mirroring
  `SnapshotUtxo`'s bootstrap+evolve *pattern* without depending on `node-app` ([[utxo-lsm-engine-status]]).
- **Captured-tx feed.** Consume the sentry's `tx_body_seen` stream (now that **#71** captures the
  mempool), fetch each body from the coordinator `GET /v1/bodies/<net>/tx/<txid>`, decode with
  `ConwayTx.decodeTransaction`. Idempotent, ordered.
- **Quarantine (hard invariant).** The captured tx is validated against a **read-only** view of the
  UTxO and **never** admitted to a mempool, provider, or the wire. A `reject` is a *signal*, never a
  gate. Every row carries `(tip_hash, tip_slot)` because **reject means "at this tip"**, not "invalid
  everywhere" — the same tx may accept once the UTxO catches up.

### Phased work items (→ the todo list)

1. **ADR + design** (host decision, live-UTxO source, feed, quarantine, at-tip semantics). [#85]
2. **Live UTxO + pparams at the tip** — bootstrap + evolve + `resolve(TxIn)`/pparams, bounded. [#86]
3. **Captured-tx ingestion** — `tx_body_seen` → coordinator fetch → `decodeTransaction`. [#87]
4. **Phase-1 dry-run (UTXOW + value conservation)** — reuse `LedgerValidator`/`ValueConservation`
   (witnesses via Ed25519, value conservation, fees, min-ada, ttl/validity-interval, required signers,
   network id) → `accept`/`reject(reason)`. [#74]
5. **`tx_validation_result` feed + load** — write the verdict rows (the table already exists), load to
   ClickHouse. [#88]
6. **Phase-2 (Plutus) dry-run** — script context + `Phase2Validator`/CEK + cost models from pparams →
   `accept`/`reject`; over-budget = reject. [#75]
7. **Node cross-check oracle** — regression gate: on the **settled** chain (blocks bean-index adopted =
   valid by consensus), the dry-run must `accept` every tx; any reject on an adopted block is a
   validator bug. Mirrors the node's from-genesis replay. [#76]
8. **Surface** — `/v1/tx-validation` (accept/reject breakdown), an observatory panel ("captured txs a
   correct node would reject at the tip"), and extend the #81 alerting to fire on a rejected captured
   tx (a would-be-invalid tx a peer tried to push — the marquee adversarial finding). [#89]

### Risks / open questions (for the ADR)

- **Coupling to bean-index** vs a standalone validator (deployment, restart isolation, the quarantine
  guarantee). bean-index restarts must not be gated on the dry-run, and vice-versa.
- **Per-network state** (mainnet/preprod/preview) — three live UTxOs; memory budget on the idx box.
- **Throughput** — validating every captured tx against the full UTxO; the UTxO resolve must be O(1)-ish
  (LSM/mmap), not a scan.
- **Phase-2 cost-model currency** — the cost models must track the live pparams (they change at HFs).

---

Below is the original design that the UTXO-rule stage realizes the first rung of.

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
