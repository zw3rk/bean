---
type: ADR
title: "ADR-0011: A separate `bean-index` component for transaction history"
---

# ADR-0011: A separate `bean-index` component for transaction history

- **Status:** Proposed (scoping only; not implemented)
- **Date:** 2026-06-11
- **Related:** [ADR-0006](0006-off-heap-storage.md) and
  [ADR-0010](0010-off-heap-ledger-storage.md) (off-heap/mmap storage ethos),
  [ADR-0007](0007-node-to-client-interface.md) (N2C transport we reuse to ingest
  and to serve), [../research/ouroboros-network/node-to-client.md](../research/ouroboros-network/node-to-client.md),
  the wallet's local index (`bean-wallet/.../engine/WalletTxIndex.java`).

## Context

A node tracks **state**, not **history**. bean (like cardano-node) keeps the
current UTxO set plus a short volatile window of recent blocks — exactly what it
needs to validate and follow consensus. Over LSQ it answers *tip*, *protocol
parameters*, and *UTxO* (by-txin, and by-address as a full scan of the live set).
It deliberately does **not** keep: "every transaction that ever touched address
X", tx-by-id, output-reference → creating-tx, or asset/policy → holders. There is
no transaction index behind the node, by design — adding one trades memory and
scope against the node's minimal-state goal (the by-address scan being O(table),
and the missing address index, are already noted as deliberate deferrals).

Durable, backfillable, queryable history is the job of an **indexer** (Kupo,
db-sync, Blockfrost, Carp, Marconi). An indexer consumes the chain over
chain-sync — the *same* path our wallet's `ChainFollower` already uses — and
builds derived, queryable indexes.

Two consumers want history today:

1. **The wallet's flow graph / confirmations.** Its `ChainFollower` is a *minimal
   embedded indexer*: it materialises only the wallet-relevant slice in memory,
   and `WalletTxIndex` now persists that slice per-wallet on disk. But it is
   **forward-only** (intersects at the tip; the gap before first run and during
   downtime is never seen) and cannot answer asset queries.
2. **$adahandle and richer views.** Resolving `$handle → holder` is an
   asset → holder lookup — inherently an index query, not derivable from the
   UTxO-state the node serves.

Pushing a general history index *into the node core* would bloat its
minimal-state design and is rejected (rule 3: cardano-node keeps this out of the
ledger/node too). So history belongs in a **separate component**.

## Decision

Scope (not yet build) a standalone **`bean-index`** component: a first-party
indexer that runs *alongside* a bean node, consumes its chain, and serves
historical/derived queries. The node does not depend on it; it is optional.

### Boundary

| | Node (bean) | `bean-index` |
|---|---|---|
| Answers | current **state** | **history** + derived facts |
| Examples | tip, pparams, live UTxO, submit, chain-sync stream | address→txs, tx-by-id, output-ref→creating-tx, asset/policy→holders, datum-by-hash |
| Lifetime data | UTxO set + k-deep volatile | full append-only index from a chosen origin |

### Ingest

- Consume blocks from a bean node over **N2C LocalChainSync** (the path the
  wallet follower already drives) — forward + rollback. Decode with
  `ledger-conway` (blocks/txs) + `cbor`.
- **Checkpoint a resume point *with its block hash*** so it resumes precisely and
  replays only the gap (unlike the wallet's tip-only resume). Handle rollbacks by
  reversing index entries within the volatile window (k-deep), settling beyond it.
- **Backfill from an origin:** replay from a Mithril/Conway snapshot point (or
  genesis) to build full history; the snapshot bootstrap (ADR-0004) gives a
  natural start.

### Indexes (initial set)

- `output-reference (txid#ix) → creating tx + spending tx` — resolve a UTxO's
  provenance and fate (the wallet graph's missing upstream/downstream hops).
- `address (payment / stake credential) → [tx, slot, role(in|out)]` — history by
  address.
- `tx-id → {slot, blockNo, raw tx bytes}` — tx-by-id.
- `policy-id / asset-name → {current holders, mint/burn events}` — enables
  `$adahandle` (the handle policy → asset-name → holder address) and general
  native-asset views. Requires asset-aware decoding of TxOut value bundles
  (`[coin, multiasset]`), which the wallet's UTxO model does not track yet.
- (later) `datum-hash → datum`, for Plutus tooling.

### Storage

Reuse bean's off-heap/mmap storage ethos (ADR-0006/0010): sorted key→value
segments on disk, append-mostly, with the small volatile overlay for rollbacks.
Keep heap footprint to offsets/indices, values on disk.

### Query interface

A local query surface; the exact wire is **open** (sketched):

- a Unix-socket **CBOR RPC** consistent with our N2C/CBOR ethos (preferred for
  first-party clients like bean-wallet), and/or
- a thin **HTTP/JSON** read API for external tooling, and/or
- later, a **Kupo-compatible** surface so existing tools interoperate.

### Wallet ↔ bean-index backfill (the future link)

`WalletTxIndex` keeps a *gap* (pre-first-run + downtime, because the follower
resumes at the tip). When a `bean-index` is reachable, the wallet will **backfill
that gap**: query bean-index by its derived addresses for transactions in
`[firstActivity, lastLocalPoint)` and merge them (as settled, pre-loaded history)
into its local index. The wallet stays fully usable **without** bean-index —
degraded only to forward-only history. This keeps the wallet light by default and
complete when an index is present.

## Consequences

- **Node stays minimal.** History never pollutes the node's state-only design or
  its module graph.
- **Unlocks** full per-address history, tx provenance for the flow graph, and
  `$adahandle` / native-asset views — none of which the node should serve.
- **Optional + first-party.** Ships and runs independently; the wallet degrades
  gracefully without it. We control the format and can later expose a
  Kupo-compatible surface for interop rather than depending on a third party.
- **Cost.** A new component (ingest + storage + query) and an asset-aware decode
  path. Larger surface; justified by being the *correct* home for history.

## Alternatives considered

1. **Index inside the node core.** Rejected — bloats the minimal-state node,
   against its design and rule 3 (cardano-node keeps history out of ledger/node).
2. **Only the wallet's embedded index.** Insufficient: no backfill from genesis,
   no asset→holder, duplicated per wallet.
3. **Depend on an external indexer (Kupo / db-sync).** Viable interop and a fine
   stopgap (Kupo already pairs with a node and indexes by address/policy/
   output-reference). We still want a first-party, FFM/CBOR-idiomatic option we
   control; `bean-index` can *expose* a Kupo-compatible surface rather than
   *require* Kupo.

## Status / next steps

Scoping only. Implementation is deferred behind: (a) asset-aware TxOut decoding
(prerequisite for asset indexes and `$adahandle`), (b) a precise hash-bearing
resume point in the ingest path, (c) a storage layer reusing the off-heap work.
The wallet's local `WalletTxIndex` is the seed of the embedded side; this ADR
records where the *general* index lives when we build it.
