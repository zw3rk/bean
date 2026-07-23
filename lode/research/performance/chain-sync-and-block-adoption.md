---
type: Research
title: "Chain sync & block adoption — where the time goes, and how to get it back"
---

# Chain sync & block adoption — where the time goes, and how to get it back

> **Thesis.** bean's live follow path is fast today mainly because it does **no
> mandatory validation** — CONS-1 (Praos header) and CONS-2 (phase-1 ledger) are
> both *monitor-only* (`NodeFollower.java:289-306`: they log divergences and never
> reject). So "make sync faster" and "turn validation on without it becoming
> unusably slow" are **the same engineering problem**, and the second is the one
> the security audits care about ([../../audit-2026-06-12-security.md](../../audit-2026-06-12-security.md),
> [../../audit-2026-06-13-security.md](../../audit-2026-06-13-security.md), memory
> `security-audit-2026-06-12`, `second-audit-2026-06-13-findings`). This document
> maps the hot path from source, surveys how Daedalus Turbo and the production
> nodes go faster, answers the "probabilistic block adoption" question honestly,
> and lays out a tiered performance plan. The companion measurement plan —
> **build this first** — is [../../plan/sync-measurement-harness.md](../../plan/sync-measurement-harness.md).
>
> Reference-node digests this builds on: [../reference-nodes/cardano-node-haskell.md](../reference-nodes/cardano-node-haskell.md),
> [../reference-nodes/amaru-rust.md](../reference-nodes/amaru-rust.md),
> [../reference-nodes/dingo-gouroboros-go.md](../reference-nodes/dingo-gouroboros-go.md),
> [../reference-nodes/comparison.md](../reference-nodes/comparison.md). Storage:
> [../../decisions/0010-off-heap-ledger-storage.md](../../decisions/0010-off-heap-ledger-storage.md).
> Consensus: [../consensus/header-and-forge.md](../consensus/header-and-forge.md),
> [../crypto/praos-nonce.md](../crypto/praos-nonce.md). Mithril: [../mithril/native-mithril-support.md](../mithril/native-mithril-support.md).

---

## 0. Two regimes — do not conflate them

bean has two sync regimes with **different bottlenecks**. Optimising for one while
measuring the other is the classic way to waste effort.

| Regime | Observed today | Bound by | What helps |
|---|---|---|---|
| **Bulk catch-up** (snapshot → tip) | **~39 slots/s ≈ 2300 blocks/min**, so an epoch (~283k slots on PreProd) is *many hours* — [../ledger/vanrossem-soak-result.md](../ledger/vanrossem-soak-result.md) §4 (lines 93-95) | CPU (crypto + repeated decode) **and** one network round-trip per block | parallelism · decode-once · batched fetch · assume-valid-below-k |
| **Live tip-following** (~1 block / 20 s mainnet, ~1 / 20 s Preview) | keeps up trivially | latency, with ~20 s of slack per block | pipelining · cheap-header-first; **not the bottleneck** |

The vanrossem soak doc already names the gap explicitly: *"add a faster
follow/validation mode for catch-up"* (line 190-191). **Catch-up is the problem
worth solving.** The live tip has 20 s of slack per block — even full serial
validation fits comfortably — so do not over-invest there.

A second framing that matters: the ~39 slots/s figure is from a run that *does*
pay "full Conway phase-1 validation + off-heap UTxO decode-on-demand" (vanrossem
soak §4) — i.e. the **mempool/N2C** validation path, not the follow path. The
follow path itself currently validates almost nothing (§2). When CONS-1/CONS-2
move from monitor to enforce, the follow path inherits that cost. The plan below
is what makes that affordable.

---

## 1. The block-adoption hot path (verified from source)

Entry: `node-app/.../node/FullNodeMain.java` wires `NodeFollower.follow(...)`,
whose inner loop is **strictly serial**:

```
NodeFollower.java:224-253   while (running) {
                              update = chainSync.requestNext();   // one header
                              if (RollForward) persistRolledForwardBlock(...);  // fetch+validate+persist+apply, fully, before next
                            }
```

`persistRolledForwardBlock` (`NodeFollower.java:275-334`) does, per block, in order:

1. **Decode header** — `BlockHeader.decode(rollForward.header())` (`:283`); skip non-Conway (`:284`).
2. **CONS-1 header check (monitor only)** — `headerMonitor.check(rollForward.header())` (`:289-291`). Validates op-cert (Ed25519), KES (448 B `Sum6KES`), VRF, leader election — *logs* divergences, never rejects. Serial, one header.
3. **Fetch the block** — `fetchValidatedBlock(...)` (`:293`) → `blockFetch.fetchRange(point, point)` (`:365`): **one block, point-to-point.** Inside, `validateFetchedBlock` re-decodes via `BlockView.decode` and checks the **body hash** (CONS-3: Blake2b-256 over the concatenated segment hashes, `BlockView.java:102-125`) and header-hash identity. Retries up to 3× on corrupt bytes (`BLOCK_FETCH_ATTEMPTS`, `:350`).
4. **CONS-2 phase-1 check (monitor only)** — `BlockView.decode(raw)` **again** then `blockValidator.check(slot, ConwayBlockBody.decode(...))` (`:301-306`). In monitor mode logs divergence; would-be-enforce throws. This is where witness/UTXO/value rules run.
5. **Persist** — `persistFollowedBlock(...)` (`:315-316`) → `chainDb.addBlock(block)` (`synchronized`, settles oldest to `ImmutableDb` past *k*) and `ledger.applyBlock(point, raw)` (the `BlockSink`).
6. **Mempool maintenance** — `mempool.setCurrentSlot` + `BlockView.decode(raw)` **again** + `pruneMempool(ConwayBlockBody.decode(...))` (`:321-323`) + `mempool.revalidate()` (`:328`, re-applies the whole mempool against the new tip). All `synchronized`.
7. **Log** — one `printf` per block (`:331-333`) — the *only* progress signal that exists.

### Where the crypto lives

| Operation | Site | Per block | Parallel? | On the *enforced* path? |
|---|---|---|---|---|
| Header hash (Blake2b-256) | `BlockView.java:102-108` | 1 | no | yes (identity) |
| Body-hash binding (Blake2b-256 ×4 segs) | `BlockView.java:111-125` | ~5 | no | yes (CONS-3) |
| KES verify (448 B `Sum6KES`) | `HeaderValidator`/`Sum6Kes` via `HeaderMonitor` | 1 | no | **monitor only** (CONS-1) |
| VRF verify (libsodium FFM) | `HeaderValidator` via `HeaderMonitor` | 1 | no | **monitor only** (CONS-1) |
| **Ed25519 witness verify** | `Witnessing.java:51-58` (`for` loop, inside `synchronized` `LedgerValidator`) | ~Σ witnesses (thousands for a full block) | **no — serial** | monitor (follow) / enforced (mempool) |
| Blake2b-224 key-hash | `Witnessing.java:60-68` | ~Σ witnesses | no | with the above |

`Witnessing.vkeyWitnessesValid` is the cost that dominates once CONS-2 is
enforced: a full block can carry thousands of independent Ed25519 verifications,
run one at a time inside a single `synchronized` validator.

### UTxO storage — already sound

The off-heap `RawUtxoStore` (sorted mmap index, `(txId,ix)→raw TxOut bytes`,
**O(log n)** binary search, 52-byte index entries, zero value duplication) backs
by-txin lookups; the post-snapshot overlay is a small bounded on-heap map
([ADR-0010](../../decisions/0010-off-heap-ledger-storage.md);
`SnapshotUtxo.java:94-96`). This is **not** a bottleneck and is a genuine
differentiator. **Now measured** (`UtxoLookupBench`, same laptop): one lookup is
**0.198 µs @1k → 0.376 µs @100k → 0.482 µs @1M** entries — a 1000× larger store
costs only ~2.4× the time (textbook O(log n)), sub-µs even at ≈Preview UTxO scale.
At ~0.5 µs versus a busy block's ~217 ms of witness crypto (§2 #3), a UTxO lookup
is ~5 orders of magnitude below the adopt-path bottleneck — storage is confirmed
out of scope for this effort. The one explicit perf TODO is `byAddress`, an **O(n)
full-table scan** (`SnapshotUtxo.java:~247`) — off the adopt path (it serves N2C
`query utxo --address`), so out of scope here but worth an address index eventually.

---

## 2. The bottlenecks, ranked

1. **No pipelining whatsoever.** Fetch(N) only begins after adopt(N-1) fully
   completes (`:224-253`), and the fetch is one block at a time
   (`fetchRange(point, point)`, `:365`). Every block pays a full
   ChainSync→BlockFetch round-trip *serialised with* CPU work. cardano-node
   pipelines **200/300** headers deep; gouroboros/Dingo **75/100**. This is
   almost certainly the largest catch-up loss.
2. **The block is fully re-decoded ≥3×** on the adopt path — `BlockView.decode`
   at `:302`, again at `:321`, and again inside `fetchValidatedBlock`
   (`validateFetchedBlock`); `ConwayBlockBody.decode` at least twice (`:304`,
   `:323`); plus a decode inside `ledger.applyBlock(point, raw)` (the `BlockSink`
   takes raw bytes). ~3 redundant full CBOR traversals of a 2 MB block, on the
   critical path. Pure waste.
3. **Serial Ed25519 witness verification** (`Witnessing.java:51-58`) inside a
   `synchronized` validator — the cost that appears the moment CONS-2 is enforced.
   **Now measured** (`WitnessVerifyBench`, `make bench BENCH_ARGS="… WitnessVerify"`,
   Apple-silicon laptop, 2026-06-14): one verify ≈ **212 µs** (matches
   `Ed25519VerifyBench`'s ~231 µs), so a busy block's witnesses run **serial: 3.0 ms
   @16, 47 ms @256, 217 ms @1024** vs **parallel (fork/join): 1.3 / 13.8 / 54.5 ms** —
   a **2.4× → 3.4× → 4.0×** speed-up that grows with the witness count. At ~217 ms of
   pure serial crypto for a busy block, this dominates enforced-validation latency.
4. **Per-block `synchronized` mempool churn** — `pruneMempool` + full
   `revalidate()` (`:323-328`) re-applies the entire mempool against each new tip,
   holding the mempool lock.
5. **No measurement** — there is no blocks/s, bytes/s, or per-stage timing
   anywhere (only the `printf` at `:331`). You cannot responsibly optimise this
   until the harness in [../../plan/sync-measurement-harness.md](../../plan/sync-measurement-harness.md)
   exists (§7, T0).

---

## 3. How Daedalus Turbo syncs ~210× faster — and the caveat that decides what's transferable

Alex Sierkov's project (repo `sierkov/daedalus-turbo` → now
`r2rationality/turbocardano`) is the most aggressive parallel design in the
ecosystem. **Measured** (author-reported, his *Parallelized Ouroboros Praos*
paper, 2024, on one rented 24c/48t EPYC server; cross-checked for *correctness*
against stock-node snapshots, but never independently reproduced for *speed*):
full mainnet sync to epoch 465 in **8.9 min (24c) / 18.9 min (8c) vs Mithril 32.8
min vs cardano-node ~1869 min (~31 h)** — "210× Cardano Node, 3.7× Mithril".

> **The caveat that matters: it is a wallet bulk-sync engine, not a block
> producer.** It explicitly accepts that *"in the worst case, an attack will be
> detected after processing the whole blockchain."* Its parallelism is only
> sound because it works over the **immutable, append-only chain** — chunks parse
> independently *because settled history cannot reorg*. This is not a recipe for
> live tip validation or block production. It informs bean's **catch-up** regime,
> not its volatile tail.

Transferable techniques (sources: Sierkov's *Parallelized Ouroboros Praos* and
*On the Security of Wallet Nodes*, 2024; the `lib/turbo/` tree):

- **A thin sequential path feeding a background low-priority crypto thread pool.**
  Core insight: the ledger-state transition *must* be sequential, but *"it is
  sufficient for the sequential path to be fast enough to not starve the parallel
  execution of CPU-heavy computations."* Crypto is pushed to a background pool and
  **deferred until the sequential path needs the result**.
- **Crypto parallelised + deferred, never sampled (on the validated "core").**
  KES checked per-chunk in parallel, cross-chunk *monotonicity* finalised in one
  global pass. VRF leadership pushed to the background queue in **batches of 250**
  once the epoch nonce + stake distribution are known.
- **The trust shortcut is at the transaction layer ("Turbo validation").** For
  blocks confirmed by enough relative stake, ≥1 honest signer is *mathematically
  guaranteed*, so **transaction-witness (Ed25519) re-validation is skipped as
  redundant** — only consensus crypto (KES/VRF) is checked. His "core vs tail"
  model (defined by accumulated confirming stake, *not* literally k=2160). This is
  the real basis for "probabilistic adoption" (§5).
- **On-disk, first-byte-partitioned, fixed-size sorted-array indices** + a
  **hybrid radix/merge sort** exploiting the uniform first-byte distribution of
  Blake2b hashes (2 passes vs 33–39 for byte-radix). Compact **5-byte offsets**
  into a unified address space reference any tx. (bean's `RawUtxoStore` is the
  same family of idea — sorted mmap over raw bytes.)
- **ZStandard compression** (level 22, ~4.5×) so that with ≥8 cores the **network,
  not the CPU, becomes the bottleneck** — folded into a proposed extension of
  BlockFetch as **CIP-0150** ("Block Data Compression", authored by Sierkov).
- He **rejects Mithril** for bulk-sync, arguing direct full validation is *more*
  secure than verifying a sampled threshold signature.

What is *not* transferable: the BitTorrent/Epoch-Sync/Segment-Sample P2P
distribution layer (largely a proposal), and the wallet-only deferred-attack
security posture.

---

## 4. What the production nodes do

The decisive cross-node finding: **none of the production-grade nodes get speed
from parallel multicore block validation.** Throughput comes from pipelining, the
header/body split, and trust-skipping settled blocks. Daedalus Turbo's
parallelism is the outlier — and it's only safe because it doesn't produce
blocks.

**cardano-node / ouroboros-consensus (Haskell)** — see [../reference-nodes/cardano-node-haskell.md](../reference-nodes/cardano-node-haskell.md):
- **ChainSync header pipelining**, low/high marks **200/300** in-flight headers
  (`MkPipelineDecision`; confirmed in `NodeToNode.hs`).
- **Header/body split is the central lever**: header validation ≈ **1 ms** (incl.
  the VRF leader proof, checked against the projected `LedgerView` + epoch-(e-2)
  stake) vs full body ≈ **30 ms** — ~30× cheaper. Validate *all* headers far
  ahead (up to the `3k/f` forecast horizon); fetch bodies only for the chain you'd
  prefer.
- **`reapply` fast-path**: already-validated settled blocks are *reapplied*
  "skipping eg validation of signatures and Plutus scripts." Same trick powers
  mempool revalidation.
- **`FetchMode` split**: `BulkSync` (catch-up — dedup across peers, long
  fragments, reapply path) vs `Deadline` (tip).
- **UTxO-HD / LedgerDB**: UTxO off-heap (LMDB or in-mem backing store +
  `DbChangelog` finger-tree of the last *k* diffs). Trades throughput for memory.
- **But ledger application itself is serial** — one `AddBlockRunner`, no parallel
  crypto/script verification.

**Amaru (Rust)** — see [../reference-nodes/amaru-rust.md](../reference-nodes/amaru-rust.md):
explicit multi-stage **pipeline** (`validate_header`/`fetch_block`/`validate_block`/
`select_chain` as concurrent actor stages over its own `amaru-pure-stage`
framework); **RocksDB** for finalized ledger + in-memory volatile diff window;
`rayon` present in the consensus/crypto crates (parallel verify *plausible* but
unconfirmed at source); bootstraps from a **3-epoch Mithril snapshot** via
cardano-node's `db-analyser` (no genesis replay).

**Dingo (Go)** — see [../reference-nodes/dingo-gouroboros-go.md](../reference-nodes/dingo-gouroboros-go.md):
**header-first then batched BlockFetch** with an *adaptive* header-batch size;
gouroboros pipelines ≤75/≤100 `RequestNext`; **dual store** (badger blob for raw
block CBOR via 52-byte offset refs + SQL for indexed metadata); **phase-2
trust-skip** — `shouldSkipPhase2ValidationForBlock` trusts the producer's
`isValid` flag and skips Plutus execution for blocks at/below the Mithril/immutable
tip during replay. Otherwise **sequential** validation; goroutine pools only *off*
the critical path.

---

## 5. "Probabilistic block adoption" — the honest answer

The precise truth, grounded in Ouroboros:

**True Praos does *not* let you adopt unvalidated bodies into the *selected* chain
at the tip.** k=2160 bounds *rollback depth* (Common Prefix), **not** *body
validity* — a valid header can sit atop an invalid body, which simply is not a
valid chain extension. The header/body split is a **look-ahead / pipelining**
optimisation (validate cheap headers ahead to choose *what to fetch*), not a
deferral of correctness for blocks you adopt. cardano-node validates the body
before a block joins the selected chain.

The **legitimate** trust shortcuts, and where each is safe:

1. **Assume-valid below settlement depth (the strong one).** For blocks deeper
   than *k* from the tip — i.e. the entire **catch-up region from a snapshot** —
   the honest-majority argument (Daedalus Turbo's "core") makes transaction-witness
   re-validation *redundant*: enough confirming stake proves ≥1 honest node already
   validated them. You still verify **consensus** crypto (KES/VRF) and
   structural/UTxO rules, but you may **skip or background the Ed25519 tx-witness
   checks**. This is exactly cardano-node's `reapply` and Dingo's `isValid`-skip.
   **Safe for catch-up; never for the volatile window.**
2. **Mithril certificate** to trust the bootstrap snapshot (bean already starts
   from a Mithril snapshot via `make snapshot`; [../mithril/native-mithril-support.md](../mithril/native-mithril-support.md)).
   Incremental Mithril certs (built partly for Amaru) could extend this to ongoing
   settled-region sync.
3. **Stake-weighted sampling of the tail** (Daedalus Turbo) — genuinely
   probabilistic, but the author calls it weak against reorgs and it currently
   leans on a centralized IOG relay. **Not recommended for bean.**

**Conclusion for bean:** the safe, high-value "probabilistic" form is
**assume-valid below *k* during catch-up** (verify consensus + structure, defer or
skip tx-witness crypto), then **fully validate the volatile tail**. That is not
cutting corners — it is what cardano-node and Dingo already do, and it is the only
form with a sound security argument.

---

## 6. The performance plan (tiered)

Each tier is gated on the measurement harness existing first (T0). Tiers 1–2 are
behaviour-preserving; Tier 3 is the strategic move that also closes the CONS-1
audit hole.

### T0 — Measurement (gates everything)
Build [../../plan/sync-measurement-harness.md](../../plan/sync-measurement-harness.md):
a fixed block corpus, JMH micro-benchmarks, a network-free replay macro-benchmark,
per-stage instrumentation, and a committed baseline + A/B compare. **No
optimisation lands without a before/after number from this harness.**

### T1 — Quick wins, pure refactors, no security change *(do under "make validation cheap")*
1. **Decode each block once.** Thread a single decoded `BlockView` /
   `ConwayBlockBody` through header-check → CONS-2 → persist → apply →
   mempool-prune instead of re-decoding ≥3× (`:302`, `:321`, `fetchValidatedBlock`,
   `applyBlock`). Removes ~3 full CBOR traversals/block from the critical path.
   Lowest risk, immediate.
2. **Pipeline fetch ahead of apply.** bean already runs mini-protocols on virtual
   threads — fetch blocks N+1..N+W concurrently with validate/apply of N, via a
   bounded queue (start W≈50–100, matching gouroboros). Biggest catch-up win;
   mirrors cardano-node 200/300.
3. **Batch BlockFetch ranges.** Replace `fetchRange(point, point)` (`:365`) with
   real ranges during catch-up (cardano-node `BulkSync` mode). Collapses per-block
   protocol round-trips.

### T2 — Parallelism, needed the moment CONS-2 is enforced
4. **Parallel Ed25519 witness verification.** Fan the independent per-witness
   verifications across a **sized platform-thread pool / fork-join data-parallelism**
   — **not virtual threads**: each `Ed25519.verify` is CPU-bound (no blocking I/O), so
   virtual threads multiplex onto the same carrier set and give *no* speed-up; the
   throughput comes from spreading verifies across physical cores. **Measured win:
   ~4× at a busy block (1024 witnesses), 2.4–3.4× at 16–256** (`WitnessVerifyBench`,
   §2 #3). This is what makes *enforced* validation affordable (Daedalus Turbo
   "witnesses = parallel loop"). **Seam:** both callers verify *per-transaction*
   (`LedgerValidator.java:547` UTXOW, `Mempool.java:454`), and a single tx carries
   only a handful of witnesses — so the win is in **batching the verifications across
   the block's whole tx loop** (collect every `(vkey, txId, sig)` triple, verify the
   batch in parallel, then run the per-tx completeness checks), *not* in
   parallelising one tx's `vkeyWitnessesValid`.
   **Implemented (2026-06-14):** (a) `Witnessing.allVkeyWitnessesValid(batch)` — the
   pure fork/join batch primitive (flattens to per-witness verifications, `allMatch`,
   short-circuits); (b) a **pre-pass in the `BlockValidator` orchestrator** (CONS-2)
   that batch-verifies the *whole block's* witnesses up front, ahead of the
   sequential UTxO apply; (c) a single guarded line + a `setVkeyWitnessesPreVerified`
   flag in `LedgerValidator` so the per-tx UTXOW check skips the now-redundant serial
   re-verify **only when the batch confirmed all valid** — on any failure it falls
   back to the per-tx path, which pinpoints the offending tx, so behaviour is
   identical (the batch covers a superset of the per-tx set; proven by
   `WitnessingTest`/`LedgerValidatorTest`/`BlockValidatorTest`). Landed mostly in the
   *non-contended* `Witnessing`/`BlockValidator`; the `LedgerValidator` touch is one
   guarded condition + a flag. The speed-up is live on the CONS-2 monitor path today
   and carries over the moment enforce is switched on.
5. **Stage decode → verify(parallel) → apply(sequential)** with crypto on a
   background pool, so the sequential UTxO apply isn't blocked on signature math
   (Sierkov's core architecture).

### T3 — The strategic move
6. **Two-mode follow: assume-valid bulk catch-up + fully-validated tail.** Below
   *k* from tip (the snapshot catch-up region), **enforce CONS-1** (consensus
   crypto) + structure + UTxO rules but **background/skip tx-witness crypto**
   (honest-majority `reapply`). Within the volatile window, full enforced
   validation. This simultaneously closes the CONS-1 audit finding *and* keeps
   catch-up fast — the two goals are one.
7. *(Ecosystem horizon)* Track **CIP-0150** (ZStandard BlockFetch compression) and
   **incremental Mithril certs** — both shift the bottleneck off bean's CPU.

---

## 7. Open questions

- **ANSWERED** (macro baseline, 2026-06-14 — [baselines/README.md](baselines/README.md)):
  Where is bean's CPU going per block? On a 512-block real-Preview corpus, network-free
  replay does **7857 blocks/s with no validation** (decode ≈ 17 ms + apply ≈ 34 ms over
  512 blocks — that's the whole cost) vs the live ~39 slots/s soak: **the network, not
  bean's compute, was the bottleneck.** With CONS-2 on (`monitor`) throughput drops ~5×
  to **1488 blocks/s** and **`witness_verify` dominates (~188 ms)** — exactly what T2
  (parallel batch witness verify, §6) attacks. So the first optimisation to *measure* is
  T2 under the macro harness; decode-once (T1.1) already landed. (`enforce` replay is
  blocked on a min-fee parity gap — CONS-2 is monitor-only until that closes.)
- **OPEN:** What is the safe pipeline depth W before memory/peer pressure bites on
  a laptop-class machine? Measure, don't guess.
- **OPEN:** Does enforcing CONS-1 (KES+VRF per header) alone — without T2 — keep
  the live tip within its 20 s budget? If yes, the live path needs no parallelism,
  only catch-up does.
- **ANSWERED** (mempool profile, 2026-07-23 —
  [mempool-scalability-profiling.md](mempool-scalability-profiling.md)): it is material at scale.
  At 100k held transactions, incremental revalidation measured 121.8 ms and 657.0 MB allocated per
  pass; full revalidation measured 8.120 s and 3.467 GB. Because the O(N) work holds the shared
  `Mempool` monitor, a revalidation storm raised ingest p99 from 15.01 ms to 347.71 ms and produced
  a 1.65 s maximum stall. The implementation work is tracked in
  [mempool-scalability-fix.md](../../plan/mempool-scalability-fix.md).

---

## Sources

- **bean source (verified):** `node-app/src/main/java/com/zw3rk/bean/node/NodeFollower.java`
  (follow loop `224-253`; `persistRolledForwardBlock` `275-334`; `fetchRange`
  `365`); `ledger-conway/.../ledger/conway/Witnessing.java:51-68`;
  `node-app/.../node/localclient/SnapshotUtxo.java:94-96,~247`;
  `network-protocols/.../blockfetch/BlockView.java:102-125`; `Makefile` (`soak`
  `131`, `node` `121`, `oracle` `128`, `snapshot` `125`; no bench target);
  `scripts/soak-crosscheck.sh` (functional cross-check, not perf).
- **bean docs:** [../ledger/vanrossem-soak-result.md](../ledger/vanrossem-soak-result.md)
  (§4 ~39 slots/s, "add a faster follow/validation mode for catch-up");
  [../../decisions/0010-off-heap-ledger-storage.md](../../decisions/0010-off-heap-ledger-storage.md);
  [../../audit-2026-06-12-security.md](../../audit-2026-06-12-security.md),
  [../../audit-2026-06-13-security.md](../../audit-2026-06-13-security.md).
- **Daedalus Turbo / TurboCardano** (Alex Sierkov, all author-published, not
  independently reproduced for speed):
  - *Parallelized Ouroboros Praos* (2024): `https://raw.githubusercontent.com/sierkov/daedalus-turbo/main/doc/2024-sierkov-parallelized-ouroboros-praos.pdf`
  - *On the Security of Wallet Nodes in the Cardano Blockchain* (2024): `https://raw.githubusercontent.com/sierkov/daedalus-turbo/main/doc/2024-sierkov-on-wallet-security.pdf`
  - *Highly Parallel Reconstruction of Wallet History* (2023): `https://raw.githubusercontent.com/sierkov/daedalus-turbo/main/doc/2023_Sierkov_WalletHistoryReconstruction.pdf`
  - *Scalability of Bulk Synchronization* (2023): `https://raw.githubusercontent.com/sierkov/daedalus-turbo/main/doc/2023_Sierkov_CardanoBulkSynchronization.pdf`
  - Repo / README: `https://github.com/sierkov/daedalus-turbo` (now `https://github.com/r2rationality/turbocardano`)
  - CIP-0150 (Block Data Compression): `https://cips.cardano.org/cip/CIP-0150`
- **cardano-node / ouroboros-consensus:** ChainSync pipelining `NodeToNode.hs`
  (200/300); UTxO-HD `https://ouroboros-consensus.cardano.intersectmbo.org/docs/references/miscellaneous/utxo-hd/`;
  glossary (header/body split, forecast horizon, k) `https://ouroboros-consensus.cardano.intersectmbo.org/docs/references/glossary/`;
  `reapply` & serial `AddBlockRunner` — consensus tech-report `chainselection.tex`/`ledgerdb.tex`.
- **Amaru:** `https://github.com/pragma-org/amaru` (READMEs, EDR-011/012/021, `docs/BOOTSTRAP.md`).
- **Dingo / gouroboros:** `https://github.com/blinklabs-io/dingo` (`ARCHITECTURE.md`,
  `DATABASE.md`, `ledger/state.go`, `ledger/chainsync.go`),
  `https://github.com/blinklabs-io/gouroboros`.
- **Mithril:** `https://docs.cardano.org/developer-resources/scalability-solutions/mithril`;
  incremental certs / Amaru issue `https://github.com/input-output-hk/mithril/issues/2704`.
