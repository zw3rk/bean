---
type: Research
title: "Off-heap LSM UTxO — live verification (2026-06-23)"
---

# Off-heap LSM UTxO — live verification (2026-06-23)

What was actually run on this branch to validate the off-heap UTxO engine
([ADR-0022](../../decisions/0022-layered-utxo-storage-engine.md), `--lsm-utxo`) and
the N2C path, plus the honest limits of the environment. Grounded in command output,
not inference.

## Summary

| Check | Result |
|---|---|
| **N2C tx submission (M4.5)** | ✅ a stock `cardano-cli 10.15.1` submitted a Conway tx through bean's socket; **ids match** |
| **`--lsm-utxo` boots on live Preview** | ✅ bootstrapped the off-heap UTxO, activated the LSM overlay, followed the chain |
| **Off-heap UTxO scale** | ✅ **3,069,406** entries bootstrapped; **653 MB** of UTxO held **off-heap** (mmap), not on the Java heap |
| **Live follow on the off-heap path** | ✅ **471** Preview blocks followed (4409043 → 4409514), self-healing through 2 peer reconnects, **no engine errors** |
| **Live RSS/heap timeseries** | ⚠️ **not captured** — hardened macOS blocks process-memory introspection (see Caveats) |
| **Heap-bound proof** | ✅ deterministic — the test suite (below); the live run corroborates functionally |

## 1. N2C tx submission — M4.5 (`make verify-n2c-cli`)

```
✓ M4.5: cardano-cli submitted 8455dbb004fe958f6113a1fd56c5313f87d99bf0f3d31a21a157d1a93523f1f3
  through cardano-bean; ids match
```

A **stock `cardano-cli 10.15.1`** (pulled from the haskell-nix cache) submitted a
Conway transaction through cardano-bean's Node-to-Client socket; bean unwrapped the
`GenTx`, admitted it to the mempool, and computed the **byte-identical transaction
id**. The N2C handshake + LocalTxSubmission path is intact.

## 2. Live `--lsm-utxo` run on Preview

Bring-up (`run-node.sh LSM_UTXO=1`, the codified path) against a fetched Preview
snapshot (`db/preview/db/ledger/115507926`, slot 115507926):

```
built off-heap UTxO base: 3069406 entries (db/preview/utxo)
live UTxO: off-heap LSM overlay (--lsm-utxo)
⛓  followed block 4409043 …
⛓  followed block 4409514 at slot 115522198      ← 471 blocks later, still following
```

- **Off-heap base: 3,069,406 entries.** The whole Preview UTxO bootstrapped from the
  snapshot's `tables` (629 MB MemPack map) into the sorted mmap index without
  materialising on the heap.
- **On disk: `db/preview/utxo` = 653 MB** (`utxo.idx` + `utxo.dat`). This is the UTxO
  living **off the Java heap** — memory-mapped, paged by the OS, zero Java-heap
  scaling. That 653 MB is exactly the state the canonical node would otherwise hold
  resident.
- **LSM overlay active.** `db/preview/utxo-overlay-lsm/MANIFEST` was written; the
  overlay stayed tiny (~4 KB) — 471 post-snapshot blocks is far short of a memtable
  flush, so the volatile window sat in a bounded in-heap memtable exactly as designed.
- **Followed 471 live Preview blocks** (4409043 → 4409514) on the off-heap path. The
  only log noise was two `mux channel 2 closed` reconnects (a peer dropping ChainSync)
  — the node reconnected within 5 s and kept following; **no off-heap-engine error**.

This is the end-to-end functional proof: the off-heap LSM live-UTxO path boots,
bootstraps a 3M-entry UTxO off-heap, and keeps up with the live network.

## 3. Caveats — why there is no live RSS/heap curve

The plan called for an RSS/heap timeseries (`scripts/rss-sample.sh`). It could **not**
be captured here, for environment reasons, not engine reasons:

- **Hardened macOS blocks process-memory introspection of another process:**
  `ps -o rss` returns *"rss: requires entitlement"*; `top`/`footprint` report a bogus
  ~1.6 MB; and `jcmd … GC.heap_info` fails with *"state is not ready to participate in
  attach handshake"* against the gradle-forked JVM. So `heap_used` (the figure that
  proves "heap stays flat while the UTxO grows") was unreadable.
- **The box was heavily loaded** — two other concurrent worktrees were running
  (`bean-enforce`'s `GenesisStakingReplayMain` at `-Xmx12g`, and a `bean-index-adr`
  indexer session). Not a clean perf environment.

`scripts/rss-sample.sh` works on Linux (`ps` rss is unrestricted) and is wired into
`soak-crosscheck.sh` via `MEM_CSV`; the clean curve belongs on a Linux perf box.

## 4. The rigorous heap-bound proof is the test suite

Independent of the live run, the bound is proven **deterministically**:

- `LsmUtxoStoreTest.flushBoundsMemtableAcrossManyBlocks` — the memtable stays ≤ the
  window across 500 blocks while runs accumulate on disk.
- `SnapshotUtxoLsmTest.overlayStaysBoundedWhileBaseSpendsAccumulate` — the node-level
  overlay's memtable stays ~window across 200 applied blocks while runs flush.
- The differential `LsmUtxoStoreProperties` / `UtxoViewConformanceTest` pin
  correctness (and the two live-UTxO paths to each other).

The 653 MB-off-heap + bounded-overlay live result is the corroboration; the tests are
the guarantee.

## 5. Genesis-first / snapshot-fallback codified

Per the owner directive, genesis sync is now the **preferred** bootstrap and the
Mithril snapshot an explicit **fallback** —
[ADR-0018](../../decisions/0018-genesis-sync-full-historical-validation.md). CLAUDE.md no
longer reads "bootstrap from a Conway snapshot … never implement Byron"; `make
snapshot` is labelled the fallback; `run-node.sh`/`make node` carry the policy and the
`LSM_UTXO=1` (`--lsm-utxo`) switch. The off-heap engine is genesis-ready by
construction (a null base ⇒ the engine *is* the whole UTxO). The multi-era from-genesis
validating engine itself (with `ledger-byron`) lives on the `bean-enforce` worktree
(M8); this Conway-only branch exercises the engine via the snapshot path.

## 6. Next steps (gated, operational)

- The **byte-exact ≥1-epoch (~1 day) soak** vs a stock-cardano-node oracle, on a Linux
  perf box, with `MEM_CSV` capturing the RSS/heap curve — the gate that flips
  `--lsm-utxo` to default and retires the proven path.
- The **genesis-path RSS** (the real to-tip-at-scale target) runs where the multi-era
  engine lives (`bean-enforce`), wiring `--lsm-utxo` the same way (null base).

## 7. Addendum — darwin-3 footprint curve (off-heap, live, self-reported)

Captured on `aarch64-darwin-3.lan` (macOS 26.5, 8c/16 GB, CI runner stopped) with the
new self-report (`ProcessMemory` → `📊 mem:` → `scripts/mem-csv.sh`) — the box-
independent path that clears the metric wall of §3. Bean on `--lsm-utxo` with a Preview
snapshot, `-Xmx4g`; **40 samples over ~20 min** (30 s apart), **627 blocks** followed,
base = **3,069,406** off-heap entries.

| metric | start | steady-state | shape |
|---|---|---|---|
| **rss** | 1310 MiB | **~1321 MiB** | flat after ~4 min |
| footprint (macOS phys) | 1287 MiB | ~1297 MiB | flat |
| **heap_used** | 837 MiB | **~943 MiB** | rises ~100 MiB on warm-up, then **flat** |
| heap_committed | 1194 MiB | 1194 MiB | constant (well under the 4 GiB cap) |

Reading it:

- **Bounded — no creep.** Both `rss` and `heap_used` plateau and stay flat across 627
  blocks. The off-heap engine's overlay flushes, so nothing accumulates on the heap.
  (The proven on-heap overlay would, by construction, climb with every post-snapshot
  block — the blocker ADR-0022 fixes.)
- **The UTxO is off the heap.** The 3 M-entry / 653 MB base is memory-mapped — it shows
  up in `rss` (resident mapped pages), not in `heap_used`. A 3 M-entry UTxO node sits at
  **~1.3 GB RSS total** under a 4 GiB heap cap — versus the canonical node's multi-GB
  resident UTxO this design exists to avoid.
- **The self-report is correct on the target box** — `proc_pid_rusage` values are
  stable and self-consistent (`rss ≳ footprint > heap_used`), matching
  `ProcessMemoryTest`.

Caveat: 20 min / 627 blocks is a short window — it shows *no leak and a bounded
footprint on real data*, not the asymptotic bound (that is the deterministic tests,
§4). It is the live, on-the-target-box corroboration, captured box-independently. The
full ≥1-epoch byte-exact gate (with the stock-node oracle) is the remaining day-long
run — `lode/runbooks/lsm-utxo-soak.md`.
