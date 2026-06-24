---
type: ADR
title: "ADR-0024: bean-sentry deep dry-run validator — host, live-UTxO source, feed, quarantine"
---

# ADR-0024: bean-sentry deep dry-run validator

- **Status:** **Accepted** (2026-06-24). Scopes the buildable seam #74/#75/#76 + #85–#89; the
  `tx_validation_result` table + at-tip semantics already exist (`config/sentry-clickhouse/schema.sql`).
- **Date:** 2026-06-24
- **Grounding:** [lode/research/bean-sentry/validity-labeling.md](../research/bean-sentry/validity-labeling.md)
  (the design this ADR decides the open architectural questions for).
- **Related:** [ADR-0011](0011-bean-index-component.md) (bean-index — the *rejected* host alternative),
  [ADR-0004](0004-conway-snapshot-bootstrap.md) (snapshot bootstrap), [ADR-0022](0022-layered-utxo-storage-engine.md)
  + [ADR-0010](0010-off-heap-ledger-storage.md) (the off-heap LSM UTxO we reuse),
  [ADR-0008](0008-confine-native-access.md) (native-access confinement),
  [ADR-0009](0009-extract-consensus-module.md) (dependency direction),
  [ADR-0015](0015-split-ledger-validator-utxo-utxow.md) (the phase-1 validators we reuse).

## Context

The sentry already labels captured **blocks** by the param-free **UTXO rule** (input-existence +
double-spend) over a self-accumulated bounded window — `SentryValidator` in `sentry-enricher`,
writing `block_validation_result`. That is the cheap first rung. It has **zero** witness, value,
fee, or script signal, because those require the *full ledger state*: a real UTxO with resolvable
output **values**, protocol **parameters**, and the witness/conservation/script rules.

The valuable signal a sentry exists to catch is a peer pushing a **structurally-fine but
ledger-invalid** tx — which is strictly a ledger-level verdict. So we need a **deep dry-run
validator**: judge each captured *tx* with the full Conway rules against a real, live UTxO + pparams.

Three architectural questions were left open by the design note for this ADR to settle:

1. **Where does it run?** Coupled into bean-index, into the live node, or standalone?
2. **Where does the live UTxO + pparams come from**, and in what shape?
3. **What is the quarantine + "reject" contract** so a verdict can never act as a gate?

Forces: the node must **never** be influenced (rule 3 — cardano-node keeps such side-analysis out of
the node). Throughput — every captured tx is resolved against the UTxO, so the resolve must be
O(1)-ish, not a scan (the design's stated risk). Per-network state (mainnet/preprod/preview) — three
live UTxOs on the idx box, so memory must be bounded. Reuse over reinvention (rules 3, 10): bean
already has phase-1 (`LedgerValidator`/`ValueConservation`), phase-2 (`Phase2Validator`), snapshot
load (`SnapshotLoader`), and an off-heap LSM UTxO (`LsmUtxoStore`) — all tested.

**The shape constraint that decides it.** Both reuse points need *resolved inputs as full outputs +
pparams*, not just coin:

- `Phase2Validator.evaluateScripts(tx, witnessSet, pparams, Map<Transaction.Input, UtxoEntry>, SlotTime)`
- `LedgerValidator` (UTXO/UTXOW + `ValueConservation`) resolves each input's payment credential and
  value, i.e. needs the `UtxoEntry`, plus `ProtocolParams` for min-fee/min-UTxO/max-size.

So the foundation must expose **`resolve(TxIn) → UtxoEntry`** (the whole output) **and** the current
**`ProtocolParams`**. bean-index's UTxO is a *Match index* (`output-ref → Match`, a query projection)
— the wrong shape and not pparams-bearing. node-app's `SnapshotUtxo`/`SnapshotUtxoLsm` *is* the right
shape but is an **N2C-coupled assembly inside `node-app`** (it emits the CBOR map `cardano-cli`
expects). The *primitives* underneath it, however, are independently reusable and live below both:
`SnapshotLoader.forEachUtxo` (in `ledger-conway`) + `LsmUtxoStore`/`RawUtxoStore` (in `storage`).

## Decision

**1. Host: a standalone, quarantined validator — a new `sentry-validator` Gradle module + its own
process** (`DryRunValidatorMain`), running on the central/idx box alongside the ingest. **Not** in the
live node, **not** coupled into bean-index's serving path, **not** the existing `sentry-enricher`.

- *Quarantine is structural, not disciplinary:* a separate process with a **read-only** ledger view
  and **no code path** to a mempool, a provider, the wire, forging, or chain selection. It physically
  *cannot* influence anything.
- *Restart isolation:* bean-index / the node restart independently of the dry-run, and vice-versa.
- *Why not `sentry-enricher`:* that module is the structural tx-id decoder; the deep validator adds a
  heavy dependency surface (`storage` LSM + `plutus-uplc`) and a heavy bootstrap that should not gate
  the enricher. The block-level `SentryValidator` **stays** in `sentry-enricher` (cheap, live, the
  first rung); the deep tx-level `DryRunValidator` is the new module. They coexist with distinct
  tables: `block_validation_result` (param-free block summary) vs `tx_validation_result` (full-rule,
  at-tip, tx-level — the authoritative verdict).

**2. Live UTxO + pparams: bootstrap from a Mithril Conway snapshot and evolve by applying
winning-chain blocks, resolving `TxIn → UtxoEntry` off-heap via the LSM.** Build the foundation from
the **primitives**, not from node-app's wrapper:

- Bootstrap: `SnapshotLoader.forEachUtxo` (ledger-conway) loads the snapshot UTxO into an
  `LsmUtxoStore` base (storage). pparams are read from the snapshot's protocol parameters (the same
  deployed-Conway pparams the node serves over LSQ), hashed into `protocol_params_hash`.
- Evolve: apply winning-chain blocks in **consensus order** (from the sentry **forktracker's**
  resolved winning chain) — spend consumed inputs, create new outputs — into the LSM overlay, so the
  heap stays bounded to the volatile window however long it runs (ADR-0022). Bodies come from the
  coordinator (R2). This mirrors `SnapshotUtxo`'s bootstrap+evolve **pattern** without depending on
  `node-app`.
- pparams currency: update on **enacted** governance param-changes (the `LedgerProjection` already
  tracks governance) and re-pin from a refreshed snapshot at HF boundaries. Cost-model currency is a
  tracked risk (below).

**3. Captured-tx feed:** consume the sentry's `tx_body_seen`, fetch each body from the coordinator
(`GET /v1/bodies/<net>/tx/<txid>`), decode with `ConwayTx.decodeTransaction`. Idempotent and
deduped by object key (mirroring `SentryValidator`'s multi-sensor dedup), so a tx seen by ~12 sensors
is validated once.

**4. Quarantine + at-tip contract** (already encoded in `sentry.tx_validation_result`): every verdict
row carries `(tip_hash, tip_slot)` and `protocol_params_hash`. **`result='reject'` always means "at
this tip", never "invalid everywhere"** — the same tx may `accept` once the UTxO catches up. A reject
is a *signal* fed to analytics and alerting, never a gate, never dropped. `validation_mode='dryrun'`.

**5. Cross-check oracle (regression gate, #76):** on the **settled** winning chain, every tx in an
adopted block is valid by consensus, so the dry-run must `accept` it; any `reject` on an adopted
block is a **validator bug**. This mirrors the node's from-genesis replay and is the standing
correctness gate (a synthetic, CI-able soak per the project's "synthesize soaks" principle).

## Consequences

- **Positive.** Quarantine is guaranteed by construction (separate process, read-only). Reuses every
  tested ledger/crypto/storage primitive — no new rules, no new crypto (rule 10), O(1)-ish off-heap
  resolve (the throughput risk addressed). The `tx_validation_result` schema + at-tip semantics
  already exist, so the contract is fixed. The block-level rung keeps running unchanged.
- **Dependency direction (ADR-0009).** `sentry-validator` depends **downward only** on `ledger-conway`,
  `storage`, `plutus-uplc`, `cbor`, `network-protocols` (`BlockView`), and `sentry-event` (feed
  types). Nothing depends on it — it is a leaf. No upward / node / ledger→native edge is introduced.
- **Native access (ADR-0008).** mmap/LSM native calls stay **inside `storage`**; `sentry-validator`
  uses storage's API, so it needs **no** new `--enable-native-access` grant.
- **Negative / costs.** A new module + process to deploy and supervise. Three per-network live UTxOs
  on the idx box (memory budget — mitigated by the LSM, but still three bootstraps). Snapshot
  bootstrap is heavy (minutes) on (re)start; the validator is eventually-consistent against the tip.
- **Foreclosed.** Resolving inputs by HTTP against bean-index (rejected for throughput + availability
  coupling + pparams gaps). Hosting in the node (rejected — quarantine).

## Alternatives considered

1. **Host in bean-index** (the design note's tentative lean). Rejected: bean-index's UTxO is a Match
   *index* (wrong shape, not pparams-bearing); the captured-tx feed lives on the sentry/coordinator
   side; and coupling restart/quarantine to the index is worse than a standalone process. We reuse
   bean-index's *governance projection pattern* for pparams currency, not its serving path.
2. **Extend `node-app`'s `SnapshotUtxo`.** Rejected as a *dependency*: it is an N2C-coupled assembly
   in node-app. We reuse the **primitives** it is built from (`SnapshotLoader` + `LsmUtxoStore`)
   directly — same byte-exact bootstrap, no upward dependency.
3. **Resolve inputs over HTTP from bean-index / a node's LSQ.** Rejected: per-input network round-trip
   kills throughput (the design's explicit O(1) risk) and couples to that service's availability;
   pparams beyond what bean serves are not available.
4. **Host in the live node (a "quarantined mempool").** Rejected for now — any in-node ledger state
   risks influencing chain selection. Reserved as the future `validation_mode='quarantined_mempool'`.
5. **Extend the existing `sentry-enricher` `SentryValidator` in place.** Rejected: conflates the cheap
   live block-summary with the heavy stateful tx-level validator; worse restart isolation and a
   bloated dependency surface for the structural decoder.

## Status / next steps

The buildable work items, ordered (→ the todo list):

| # | Item | Depends on |
|---|------|------------|
| #85 | This ADR + design | — |
| #86 | Live UTxO + pparams at the tip (`SnapshotLoader` + `LsmUtxoStore`; `resolve(TxIn)→UtxoEntry` + pparams) | #85 |
| #87 | Captured-tx ingestion (`tx_body_seen` → coordinator fetch → `ConwayTx.decodeTransaction`) | #85 |
| #74 | Phase-1 dry-run (`LedgerValidator`/`ValueConservation` → `accept`/`reject(reason)` at the tip) | #86, #87 |
| #88 | `tx_validation_result` feed + ClickHouse load (table exists) | #74 |
| #75 | Phase-2 (Plutus) dry-run (`Phase2Validator` + cost models from pparams) | #74 |
| #76 | Node cross-check oracle (settled-chain replay must `accept` every adopted tx — regression gate) | #74 |
| #89 | Surface (`/v1/tx-validation` + observatory panel + reject alerting on a would-be-invalid captured tx) | #88 |

Tracked risks for the build: per-network memory budget on the idx box; cost-model currency across
HFs (must track live pparams); snapshot-bootstrap restart cost.
