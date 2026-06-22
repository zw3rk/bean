---
type: Plan
title: "bean-index — Leios/Dijkstra support (endorser-block + RB indexing)"
---

# bean-index — Leios/Dijkstra support

> **Purpose.** Make `bean-index` work on a Leios/Dijkstra network and index the
> Leios-specific data. Today `bean-index` is **Conway-only**: both ingest paths
> gate on `BlockView.isConway()` and **silently skip** every Dijkstra block, so
> pointed at magic-164 (Dijkstra from genesis) it indexes **nothing**. This plan
> (a) makes the existing UTxO/ledger/handle projections cross the Conway→Dijkstra
> hard fork, then (b) adds a Leios endorser-block (EB) index — EBs, votes, voter
> participation — and (c, deferred) the on-chain RB→certificate link.

- **Status:** planned (grounded by a 2026-06-22 source audit; no code yet).
- **Date:** 2026-06-22.
- **Spec/wire basis:** [../research/leios/testnet-wire.md](../research/leios/testnet-wire.md)
  (the live prototype wire — read first), [../research/leios/cip-0164.md](../research/leios/cip-0164.md),
  [../research/leios/bls-vote.md](../research/leios/bls-vote.md).
- **Depends on / relates to:** [leios-implementation.md](leios-implementation.md) (the Leios
  master plan), [dijkstra-hardfork.md](dijkstra-hardfork.md), [bean-index-roadmap.md](bean-index-roadmap.md).

## 1. Decisions (rationale up front)

- **Two independent data sources, sequenced by value/risk:**
  - **(A) On-chain Dijkstra RB ledger ingest — foundational, mandatory.** Stop skipping
    arm-8 blocks; route their (Conway-shaped) txs into the *existing* projections. Without
    this, `bean-index` is blind on any Leios net and on every future Dijkstra net once
    Preview/Preprod fork. Low risk.
  - **(B) Off-chain EB-layer index — the Leios-specific value.** A new follower over
    `LeiosNotify` (mux 18) / `LeiosFetch` (mux 19) feeding a new `LeiosEbIndex` projection.
    Demo-wire, synthetic-tx-limited.
  - **(C) On-chain RB→cert link — deferred.** The on-chain `leios_cert`/`peras_cert`
    segments are null/placeholder on the prototype (near-zero value until the cert CDDL
    freezes).
- **No new module dependency.** Everything is reachable from `bean-index`'s existing deps:
  `network-protocols` (`BlockView`/`BlockHeader`, and all EB types) + `ledger-conway`
  (`ConwayBlockBody`/`ConwayTx`) + `crypto` (Blake2b). `SegwitBlock`/`DijkstraBlock` and
  the cert/committee verifiers live in `consensus` — **we do not depend on it**; the
  ~5-line StrictMaybe segment split is replicated locally. `bean-index` is a dependency
  leaf, so the dep-direction gate is unaffected.
- **Isolate the demo wire behind one adapter.** Index *normalized* records (EB hash,
  tx-refs, slot, voterId, signature) — never the `DemoLeios*` wire types — so the
  eventual CIP-wire migration touches one adapter, not the index/query/storage.

## 2. Grounding (the seams — so the implementer needn't re-explore)

### 2a. bean-index pipeline (ingest → project → store → query)
- **Block sources (SPI `BlockSource`):** `ingest/N2nBlockSource.java` (live N2N) +
  `ingest/ImmutableDbBackfill.java` (offline). **Era gate to change:**
  `N2nBlockSource.emitRollForward` rejects non-Conway at `:113` (`!header.isConway()`)
  and `:122` (`!view.isConway()`); `ImmutableDbBackfill.conway()` returns `Optional.empty()`
  at `:50`.
- **Events → mutation:** `ingest/ChainEvent.java` (`RollForward(IngestBlock)` /
  `RollBackward(IndexPoint)` / `RollBackwardToOrigin`) → `ingest/IndexIngestor.java:44`
  (`index.apply` + `bus.publish`).
- **Per-block record:** `IngestBlock.java:31` =
  `(IndexPoint point, long blockNo, List<ConwayBlockBody.BlockTransaction> transactions)`,
  built from a `ConwayBlockBody`.
- **Projection seam (no registry — manual wiring):** subscribe a projection to
  `ingest/ChainEventBus.java:34` (`subscribe(Consumer<ChainEvent>)`), wired in
  `BeanIndexMain` (~`:79`/`:130`). Projections implement `apply(IngestBlock)` +
  `rollbackTo(IndexPoint)` + `rollbackToOrigin()` (see `InMemoryIndex`, `LedgerProjection`,
  `HandleIndex`).
- **Decode Dijkstra body without `consensus`:** `BlockView` (network-protocols) already
  decodes arm 8 — `BlockView.java:52` (`DIJKSTRA_BLOCK`), `:59` (`isDijkstra()`), `:106`
  (decode accepts Conway **or** Dijkstra), and exposes `bodySegments()`. Decode txs from
  the first four segments: `ConwayBlockBody.decode(view.bodySegments().subList(0, 4))`
  (the proven `NodeFollower` pattern). Segments 4–5 are the Leios segments.
- **Storage/resume:** `IndexPoint` (slot+hash), `IndexSnapshot` save/load, off-heap
  `SegmentMatchStore`. No WAL; each projection keeps its own `k`-bounded undo log.
- **Query:** `http/OgmiosRpc.java:103` dispatch switch (+ Kupo REST, UtxoRPC). Add methods
  → thread the projection through `OgmiosServer`→`Servers`→`BeanIndexMain`.

### 2b. Leios decode surface (what to index, and from where)
All EB types are in `network-protocols` (already a dep). Consensus types are
verification-only (not needed for indexing).

| Artifact | Type (pkg) | Source in follow path | Notes |
|---|---|---|---|
| EB body | `EndorserBlock` (network-protocols/.../leios) | `LeiosRelayStore.block(point)` | `id()` = Blake2b256 over verbatim EB-map bytes; `references()`, `totalTxBytes()` |
| EB point/key | `DemoPoint(slot, ebHash)` (…/leios/demo) | `LeiosRelayStore.ebOrder` | stable key = 32-byte EB hash (+slot) |
| Vote (demo wire) | `DemoLeiosNotify.Vote(slot, ebHash, voterId, sig)` | `LeiosRelayStore.putVotes` | normalize away the wire type |
| EB tx refs | `EndorserBlock.references()` (`TxRef(txHash, txSize)`) | `EndorserBlock` | |
| EB tx bodies | `List<byte[]>` | `LeiosRelayStore.txs(point, bitmaps)` | **synthetic on prototype** — `0/N` decode as Conway |
| RB trailing segs | `Optional<byte[]>` ×2 | `BlockView.bodySegments()` segs 4,5 | raw/null; **mislabeled** in `DijkstraBlock` — see Phase 0 |
| Follower driver | `LeiosEbFollower.followInto(...)` (…/leios/demo) | drains 18/19 → `LeiosRelayStore` | reuse; bean-index supplies the connection+loop |

> **Mislabel landmine.** `consensus/.../leios/DijkstraBlock.java:22-23,72-73` labels body
> seg4=`announcedEb`, seg5=`certificate`. The 2026-06-22 upstream review (authoritative
> `cardano-ledger@leios-prototype`) says they are `leios_cert` + **`peras_cert`**, with the
> EB *announcement* in the **Praos header** (which `BlockHeader.decodeDijkstra` does not
> parse). On the prototype both are null/placeholder, so the *valuable* EB data is the
> off-chain layer. Use **neutral names** for the raw segments; resolve identity in Phase 0.

## 3. Phase 0 — pre-flight verification (cheap; do first)

- **0.1** Capture a live Dijkstra RB carrying a **non-null** Leios segment (extend
  `DijkstraBlockTest`/`LeiosRankingBlockIT`); confirm empirically which trailing segment is
  the Leios cert vs Peras, and whether any EB-announcement bytes live in the header.
- **0.2** Fix the source mislabel: rename `DijkstraBlock` seg4→`leiosCert`, seg5→`perasCert`
  (+ Javadoc) and correct the "On-chain Ranking Block" section of
  [../research/leios/testnet-wire.md](../research/leios/testnet-wire.md). (Consensus-side,
  separable; bean-index uses neutral names regardless.)
- **0.3** Confirm the EB follower needs a **dedicated N2N connection**: `testnet-wire.md`
  records the relay withholding `LeiosNotify` when the same connection also runs continuous
  chain-sync/block-fetch. Phase B must not share bean-index's ledger-follow mux.

## 4. Phase A — Dijkstra ledger ingest (foundational)

- **A.1** Generalize the era gate (accept Conway **or** Dijkstra) in
  `N2nBlockSource.emitRollForward` (`:113`,`:122`) and `ImmutableDbBackfill` (`:50`); rename
  the `conway()` decoder factory to era-neutral `cardano()` (keep `conway()` delegating).
- **A.2** When `view.isDijkstra()`, decode txs from `view.bodySegments().subList(0, 4)` via
  `ConwayBlockBody.decode`; capture segs 4–5 as `Optional<byte[]>` via a local
  `strictMaybe()` (null `0xf6` ⇒ empty), with **neutral names** pending 0.1.
- **A.3** Extend `IngestBlock` (`:31`) with an optional Leios carrier
  (`Optional<RbLeios>`), defaulted empty for Conway via a delegating constructor. Existing
  projections ignore it → zero behavioral change.
- **A.4** Verify the computed body hash matches the header before applying; log+skip on
  mismatch (defense-in-depth, never corrupt the index).
- **A.5** Tests (TDD): synthetic Dijkstra `BlockView` fixtures (6 segments, Conway txs in
  0–3, null Leios 4–5) + a **real captured RB golden** from 0.1; prove txs flow into
  `InMemoryIndex`/`LedgerProjection`/`HandleIndex` identically to Conway, tip advances,
  rollback works, and a Conway→Dijkstra HF boundary indexes continuously. Negatives:
  wrong segment count, truncated body, body-hash mismatch.
- **A.6 DoD:** point bean-index at magic-164 and confirm it indexes UTxO/handles from
  genesis (not skipping); cross-check `query utxo` count vs the running node oracle.

## 5. Phase B — off-chain EB-layer index (the Leios-specific value)

- **B.1** New EB-layer follower in `bean-index` (own `…/index/leios/` package): opens a
  **dedicated** N2N connection (handshake v15 / magic 164), mux 18/19, runs
  `LeiosEbFollower.followInto(...)` depositing into a `LeiosRelayStore`. Reuse the follower;
  supply only connection + loop (the part `LeiosFollowMain` does in node-app, rewritten
  minimally).
- **B.2** `LeiosEbIndex` projection + `LeiosWireAdapter`. Apply EB-layer events (not
  `ChainEvent` — off-chain, not RB-rollback-coupled). Normalize at the boundary:
  - `EbRecord(ebHash, slot, refCount, totalTxBytes, firstSeenSlot)`
  - `VoteRecord(ebHash, voterId, slot, sig, blsValidShape)` — `blsValidShape` = on-curve
    prime-order G1 (cheap, no committee). Dedupe by `(ebHash, voterId)`.
  - `EbTxRefs(ebHash, List<txHash>)`.
  - EB-tx content **gated**: `ConwayTx.decodeTransaction` in try/catch; record
    `decodedTxs/totalTxs` per EB (`0/N` on the synthetic prototype — never fail; surface the
    rate so we *see* when real txs arrive).
- **B.3** Retention-bounded storage (last-N-slots / last-M-EBs, configurable) — the EB layer
  is off-chain and not `k`-rollback-coupled. Optional best-effort CBOR sidecar (not the
  UTxO-shaped `SegmentMatchStore`).
- **B.4** `queryLeios/*` on `OgmiosRpc.dispatch` (`:103`): `endorserBlocks?slot=`,
  `votes?ebHash=`, `voterParticipation?from=&to=` (per-voterId histogram), `ebTxRefs?ebHash=`.
  Thread `LeiosEbIndex` through `OgmiosServer`→`Servers`→`BeanIndexMain`. Optional Kupo REST.
- **B.5** Config: `--leios` (enable), `--leios-relay-host/-port`, `--leios-retention-slots`.
  Off by default → no change for non-Leios nets.
- **B.6** Tests: `LeiosEbIndexTest` (apply→query histograms; retention eviction; idempotent
  re-delivery deduped by `ebHash`/`(ebHash,voterId)`); a loopback IT mirroring
  `DemoLeiosRelayLoopbackTest`; a gated live `LeiosEbIndexTestnetIT` (separate connection).
- **B.7 DoD:** against the live relay, `queryLeios/endorserBlocks` + `voterParticipation`
  return real EB hashes + voter histograms matching `LeiosFollowTestnetIT`; `decodedTxs`
  reported as `0/N` (correctly identifying synthetic load).

## 6. Phase C — on-chain RB→cert link (deferred)

- **C.1** Once 0.1 confirms segment identity and the cert CDDL freezes (stops being null):
  index `leiosCert` presence + the certified EB hash per RB slot, joined to Phase B's EB
  records. Until then store raw segment bytes + a presence flag only; **do not parse**.
- **C.2** Cert-quorum / voterId→pool verification needs `consensus`' `LeiosCommittee`/
  `EbCertVerifier` + the magic-164 stake distribution (stake-gated) — **out of scope**;
  surface raw signer indices only.

## 7. Cross-cutting

- **Rollback:** Phase A projections roll back with the chain (existing `k`-bounded undo);
  the Phase B EB index does **not** (off-chain) → retention-bounded, no chain-rollback
  coupling. Document this distinction (a common bug source).
- **Demo-wire isolation:** a single `LeiosWireAdapter` converts `DemoLeios*`/`LeiosVote` →
  the normalized records; CIP-wire migration swaps the adapter only. Comment-cite the re-pin
  triggers (mux numbers, CDDL freeze, the RbHash-vote PR #2086).
- **Synthetic-tx honesty:** never assume EB txs decode; always `log()` the undecodable count
  (no silent caps).
- **Build:** `bean-index/build.gradle.kts` unchanged (no new `project(...)`). Re-run
  `make dep-direction-check` + `native-access-check` (bean-index gains no native access; keep
  the BLS shape-check to a pure on-curve test if it would otherwise pull `crypto-ffi-sodium`).
- **Gates / DoD per phase:** red→green TDD, positive + negative tests, regression test per
  bug, `make verify-rules` green, files <1000 lines, `lode/` updated (this doc + the
  `testnet-wire.md` correction).

## 8. Risks / gotchas

- **Relay withholds `LeiosNotify`** alongside chain-sync ⇒ Phase B uses a separate connection
  (0.3). If still flaky, fall back to the focused-IT demonstration and document it.
- **`DijkstraBlock` mislabel** ⇒ verify with a captured RB (0.1) before Phase C; bean-index
  uses neutral names meanwhile.
- **Demo-wire churn** (PR #2086 RbHash vote; CDDL freeze; mux renumber) ⇒ the adapter isolates
  it; the pre-launch watch tracks #2086/w26.
- **Synthetic txs** ⇒ metadata/votes only today; real per-tx index auto-activates when
  `decodedTxs>0`.
- **Rebuild-while-running** ⇒ build/restart the indexer as a separate process; never rebuild
  jars under a running follower.
- **magic-164 `d=1`** blocks *forging*, not indexing — irrelevant here.

## 9. Sequencing + definition of done

1. **Phase 0** (verification) — unblocks correct Phase A/C.
2. **Phase A** (independently shippable) — bean-index works on *any* Dijkstra net
   (Preview/Preprod will fork too). DoD = indexes magic-164 from genesis, UTxO matches the
   node oracle.
3. **Phase B** (the Leios deliverable, behind `--leios`) — DoD = live `queryLeios/*` matches
   the EB layer the ITs observe.
4. **Phase C** — gated on the upstream cert freeze.

Nothing requires a new module dependency or touches the dep-direction gate.
