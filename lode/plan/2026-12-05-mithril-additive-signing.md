# Native Mithril Signing on Pruned `cardano-bean` Nodes: `full` vs `additive` Mode

**Date:** 2026-12-05  
**Status:** Proposed design note (companion to `lode/plan/bean-native-mithril.md` and `lode/plan/2026-10-04-mithril-full-signer-implementation.md`)  
**Motivation:** Live mainnet deployment of `[BEAN]` (`bp-de`, 4 EPYC vCPU, 8 GiB RAM + 150% zram, 128 GiB NVMe, `--history-retention 4epochs`, €28.20/mo fleet) showed that snapshot-bootstrapped producers can run native `--mithril-sign` with zero extra disk for `MithrilStakeDistribution` (σ-only), while self-skipping `CardanoDatabase` and `CardanoTransactions` because they do not retain `[0, N]` on disk.

---

## 1. Signed Entity Matrix

| # | Signed Entity Type | Current Status on Pruned/Snapshot-Booted Producer | Proposed `full` vs `additive` Behavior |
|---|---|---|---|
| 1 | **`MithrilStakeDistribution`** | **Signed natively** (`MithrilSignerLoop`, live `σ`, fail-closed `stake > 0` gate). | Unchanged (`0 B` extra history). |
| 2 | **`CardanoStakeDistribution`** | Not yet emitted. | **Always signable from live `σ`** in both `full` and `additive` modes (`0 B` extra history, zero format coupling — pure second entity builder in `MithrilSignerLoop`). |
| 3 | **`CardanoTransactions`** | Self-skipped on snapshot-booted nodes. | **`full`:** build `MKMap` from genesis `[0, tip]`. **`additive`:** bootstrap from certified `MKMap` frontier at `B₀`, append canonical Blake2b-256 `txid`s for `B₀+1 .. tip`, prune raw blocks normally. |
| 4 | **`CardanoDatabase` (v2)** | Self-skipped on snapshot-booted nodes (needs `[0, N]`). | **`full`:** hash all `00000..N` chunks on disk. **`additive`:** bootstrap from certified per-chunk Merkle frontier at `K` (`~20` hashes, `< 1 KB`), stream-hash each newly settled chunk `K+1 .. N` on seal in Haskell ImmutableDB format, update frontier, prune old chunks. |

---

## 2. Explicit Mode Flag

```text
--mithril-mode <sigma-only | full | additive>
```

- **`sigma-only` (default on snapshot-booted / pruned nodes):** Signs `MithrilStakeDistribution` and `CardanoStakeDistribution` from live `σ` only. Zero historical disk requirement, zero inductive trust beyond bootstrapping.
- **`full` (default on archival `[0, N]` nodes):** Independently validates and signs all four entity types from genesis.
- **`additive` (explicit opt-in for pruned / `<€30/mo` nodes):** Chains off certified Merkle frontiers at snapshot height `K` / `B₀` so pruned nodes can sign `CardanoTransactions` and `CardanoDatabase` v2 with `< 5 MB` of persistent frontier state and zero NVMe expansion.

---

## 3. Technical Details per Entity

### 3.1 `CardanoStakeDistribution` (Lowest Effort — Ship First)
- Requires only the live epoch stake distribution (`σ`) already resident in `cardano-bean`'s ledger state.
- Add entity builder alongside `MithrilStakeDistribution` in `MithrilSignerLoop`. Zero external dependencies, zero format coupling, immediate win for both archival and pruned producers.

### 3.2 `CardanoTransactions` (`additive` Mode — Format-Independent)
- **Cryptographic structure:** Mithril's `CardanoTransactions` digest is a **Merkle Map (`MKMap`)** of 15-block Merkle sub-trees over canonical Blake2b-256 transaction hashes (`txid`s).
- **Why additive works cleanly:** Completely independent of Haskell `cardano-node`'s on-disk ImmutableDB binary format. Once seeded with the certified block-range roots / frontier up to `B₀`, `cardano-bean` simply extracts `txid`s from each validated block `B₀ + 1 .. tip` and appends completed 15-block sub-tree roots.
- **Bootstrap prerequisite:** Either an aggregator-published certified `MKMap` frontier checkpoint at `B₀`, or a one-time verified import of pre-computed block-range roots up to `B₀`.

### 3.3 `CardanoDatabase` v2 (`additive` Mode — Merkle Frontier + On-Seal Chunk Hashing)
- **Why v2 (not legacy v1):** Legacy `CardanoImmutableFilesFull` v1 computes a single linear SHA-256 over `[0, N]`, whose final padded digest cannot be resumed without an unpadded SHA-256 midstate. **`CardanoDatabase` v2** instead builds a **Merkle tree over per-chunk hashes** (`H(chunk_0), H(chunk_1), ..., H(chunk_N)`), so the state at chunk `K` is just an append-only Merkle frontier (`~20` hashes = `< 1 KB`).
- **Format coupling constraint:** Mithril v2 hashes the exact on-disk bytes of Haskell `cardano-node`'s ImmutableDB chunk triplet (`*.chunk`, `*.primary`, `*.secondary`). A pruned `cardano-bean` node does **not** need to retain old chunks on disk, but it *must* compute the byte-identical Haskell ImmutableDB chunk-triplet digest as each chunk `K + 1 .. N` becomes immutable, update the Merkle frontier, and then let `--history-retention` prune the chunk.

---

## 4. Security & Trust-Model Implications

1. **Inductive vs. From-Genesis Attestation:**
   - `full` mode independently attests `[0, N]` from genesis.
   - `additive` mode inductively trusts the prior epoch's Mithril quorum for `[0, K]` / `[0, B₀]` (the same trust boundary already accepted when bootstrapping via `mithril-download`).
   - Safe for the ecosystem while a healthy fraction of archival SPOs remain in `full` mode; making `--mithril-mode=additive` an explicit opt-in prevents silent erosion of archival verification.
2. **Dark-BP Privacy & Non-Consensus Isolation:**
   - `--mithril-aggregator` supports routing over a private WireGuard reverse proxy (e.g. `http://10.67.0.2:8080/aggregator` on a relay) so a Dark-BP producer's IP is never exposed to the public Mithril Aggregator.
   - Signing stays isolated on a non-consensus virtual thread with fail-closed `stake > 0` σ-gating; aggregator outages or bad responses never impact block forging.

---

## 5. Recommended Implementation Sequence

1. **`CardanoStakeDistribution` in `MithrilSignerLoop`** (σ-only, works immediately on all nodes).
2. **`--mithril-mode` CLI/config plumbing** (`sigma-only | full | additive`).
3. **`CardanoTransactions` `additive` frontier** (format-independent `MKMap` accumulator).
4. **`CardanoDatabase` v2 `additive` frontier** (on-seal ImmutableDB chunk-triplet stream hasher + Merkle frontier).
