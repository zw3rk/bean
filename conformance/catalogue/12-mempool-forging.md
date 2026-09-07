# Mempool and Block Forging/Production — Conformance Edge Cases

Scope: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/**`,
`Ouroboros/Consensus/Ledger/SupportsMempool.hs`, `Ouroboros/Consensus/MiniProtocol/LocalTxSubmission/**`,
`Ouroboros/Consensus/Block/Forging.hs`, `ouroboros-consensus-diffusion/.../NodeKernel.hs`, and the Shelley/Cardano
instances in `ouroboros-consensus-cardano`. Repo checkout is at commit including `0ce94ef21 High-throughput, double
buffered mempool (#2148)`.

All paths below are relative to `/Users/angerman/Projects/iohk/ouroboros-consensus/` unless prefixed `cardano-node/`
(relative to `/Users/angerman/Projects/iohk/cardano-node/`) or `cardano-ledger/` (relative to
`/Users/angerman/Projects/iohk/cardano-ledger/`, read at `a8202cd7f3`).

Every finding below was read back against the Haskell source on 2026-09-03; the review is
`conformance/reviews/review-12-mempool.md`.

---

## The ticking slot, settled

This is the one question the catalogue exists to answer: *which slot does the node validate a
transaction against?* There is no single answer. There are three, they disagree with each other by
design, and confusing any two of them is the largest single hazard in this domain.

**1. Mempool admission — `succ(tip slot)` of the LedgerDB tip the mempool last synced to.**
`tickLedgerState cfg (ForgeInUnknownSlot st)` picks `succ s` for `NotOrigin s` and
`minimumPossibleSlotNo` (0 for every Cardano block type) at `Origin`, and runs `applyChainTick` to
that slot (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:344-356`).
The result is cached as `isSlotNo` and consumed by `validateNewTransaction` as
`applyTx cfg wti isSlotNo tx st` (`Common.hs:382`); it reaches the ledger as `ledgerSlotNo` through
`SL.mkMempoolEnv innerSt slot`
(`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:311`), where
Allegra→Dijkstra check `start <= slot && slot < end`
(`cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:504-509`).
**The wall clock is never consulted on this path.** Upstream itself flags this:
`-- TODO: We should use time here instead` (`Common.hs:350-352`). See MEM-01, MEM-02.

**2. Revalidation on a new block — `succ(new tip slot)`.** The sync watcher fires on a change of
`ledgerTipPoint` only (`Init.hs:64-82`). `checkTodo` recomputes
`(slot, ls') = tickLedgerState cfg (ForgeInUnknownSlot ls0)` and proceeds only if the tip hash or
that slot differs from the cache (`Update.hs:596-605`); the off-lock seed and every delta round
reapply at that slot (`Update.hs:579-588`). Reapplication uses the ledger's
`ValidateSuchThat (notElem lblStatic)` policy
(`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:472-473`), and the
validity-interval check is **non-static**
(`cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:374`; Dijkstra
`cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:375`), so a transaction
whose interval has closed is dropped at the *first* tip change — not on a timer. Between tip changes
nothing moves (MEM-04). `removeTxsEvenIfValid` is the exception: it revalidates survivors at the
*cached* `isSlotNo`, not a fresh one (`Update.hs:489`).

**3. Forging — the wall-clock slot the node is leading.** `currentSlot` comes from
`knownSlotWatcher btime`
(`ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:561-562`).
`implGetSnapshotFor` returns the mempool's cached snapshot **only if** the cached tip hash equals the
forging tip **and** `isSlotNo is == currentSlot` (`Query.hs:30-36`) — i.e. only when the node leads
the slot immediately after its own tip. Otherwise it *reapplies* every mempool transaction at
`currentSlot` (`Query.hs:50` → `Common.hs:541-551`, `reapplyTxs @Discard`) without writing `istate`.
**On mainnet at `activeSlotsCoeff = 0.05` the expected gap to the previous block is 20 slots, so the
reapply is the normal path for roughly 19 of every 20 leader slots — it is not a fallback.** A
reimplementation must budget an `O(mempool)` reapplication on *every* leadership, and must not treat
the cache-hit branch as the common case. See MEM-03, MEM-22.

The one thing the forge-time reapply does *not* do is re-run the static checks: signatures, network
id, transaction size and output boot-attribute size are tagged `lblStatic` via `runTestOnSignal`/`?!#`
(`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Rules/ValidationMode.hs:71-104`) and
cannot change with the slot. Everything else — `BadInputsUTxO`, value conservation, the Conway
`MEMPOOL` "all inputs spent" check — does run.

## How this catalogue grades severity and compatibility class

Stated once, here, so that no finding re-argues it.

**Severity** follows `conformance/README.md`. The rule that decides most of this domain: *forging an
invalid block of your own costs you a slot.* Every other node rejects it uniformly, nothing forks,
and no valid block is refused. So "my own forged block would be invalid" is **VALIDITY**, not
CONSENSUS-CRITICAL, however alarming it sounds. A refusal to forge produces nothing at all and is
**COSMETIC** or **INTEROP**; a disconnect is **INTEROP** by the README's own wire-format rule. The
single finding in this file that keeps CONSENSUS-CRITICAL is **MEM-28**, because its *validation*
side decides whether a block produced by somebody else is accepted — that is a fork.

**Compatibility class** applies the same discipline: **CONSENSUS** only when a different choice makes
the node interpret chain data differently or produce a block others reject; **CLIENT-CONTRACT** only
when something a wallet, `cardano-cli`, or a peer can observe over a mini-protocol changes;
everything else is **POLICY**. Mempool contents are node-local — a valid block is valid regardless of
which valid subset of transactions it carries, and no two upstream nodes have the same mempool
either. That is why the size margins, the ticking choices, the double-buffer invariants, eager KES
evolution, refusing to forge on a future tip, and the invalid-block purge are all POLICY: they are
free choices upstream made, not rules the chain enforces.

---

## Slot semantics for mempool validation

### MEM-01: Mempool admission validates against `succ(tip slot)`, not the wall-clock slot
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the mempool's validation slot is node-local, and a transaction admitted at `tip+1` while the clock has moved on could never have reached a block anyway, so ticking to the real slot is stricter and safer.
- **Compatibility class**: POLICY (re-classed from CLIENT-CONTRACT by review 2026-09-03: nothing on the wire commits to `tip+1`, and a client relying on it would be relying on a bug — a tx admitted at `tip+1` while the wall clock is at `tip+50` can never land in a block, since every future block has slot ≥ wall clock. A stricter implementation is *more* useful to a wallet, not less.)
- **Applies to**: all eras, all node versions with this ticking scheme (long-standing behaviour)
- **Behaviour**: When a tx is submitted, the mempool's cached ledger state (`isLedgerState`/`isSlotNo`) was ticked via `tickLedgerState` with `ForgeInUnknownSlot`, which optimistically assumes the tx will land in the slot *right after* the current tip's slot: `succ s` where `s = ledgerTipSlot`. This is **not** the real current wall-clock slot. If the chain has stalled (missed slots) the mempool still validates against `tip+1`, potentially many slots behind wall-clock. The tick is a full `applyChainTick OmitLedgerEvents cfg slot st` (`Common.hs:345`), so an epoch boundary falling at `tip+1` — new protocol parameters, a new nonce — is processed for mempool validation *before* any block crosses it. Upstream regards the whole scheme as provisional: `-- TODO: We should use time here instead` (`Common.hs:350-352`, ouroboros-network#1298).
  The companion fact is MEM-04: because `isSlotNo` only moves when the tip moves, there is no periodic expiry anywhere in the mempool. These two findings are one behaviour seen from the admission and the staleness side; MEM-01 is the anchor.
- **Naive-implementation trap**: A reimplementer would likely tick to "the current slot per the wall clock" (which is what a human expects "next block" to mean), or re-derive the slot on every tx add from `SystemTime`. Both diverge from upstream: upstream freezes the validation slot to `tip+1` until the tip itself changes (see MEM-04), regardless of how much wall-clock time passes.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:336-356`
```haskell
tickLedgerState cfg (ForgeInUnknownSlot st) =
  (slot, applyChainTick OmitLedgerEvents cfg slot st)
 where
  -- Optimistically assume that the transactions will be included in a block
  -- in the next available slot
  slot :: SlotNo
  slot = case ledgerTipSlot st of
    Origin -> minimumPossibleSlotNo (Proxy @blk)
    NotOrigin s -> succ s
```
- **Consequence if wrong**: A reimplementation could accept/reject a tx near a validity-interval boundary differently than cardano-node, causing wallets to see inconsistent "will my tx be accepted" behaviour when talking to different node implementations, and could accept a tx into the mempool that the reimplementation would then refuse to forge (if it also re-checks at the real slot, see MEM-03).
- **Test vector**: Chain tip at slot 100 (no new block for 50 slots, wall clock now at slot 150). Submit a tx with `validityIntervalStart = 101, invalidHereafter = 102` (i.e. valid only in slot 101). cardano-node's mempool ticks to slot 101 (`succ 100`) and **accepts** it (slot 101 < 102). A "wall-clock slot" implementation ticking to 150 would **reject** it as expired. Ground truth: run a local `cardano-node` with an artificially stalled tip and `cardano-cli transaction submit`, or unit-test via `Test.Consensus.Mempool` harness driving `TestBlock` with a custom `ledgerTipSlot`.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs` (property tests over `TestSetup`/`TestSetupWithTxs`, no literal golden vectors but exercises the exact ticking function transitively).

### MEM-02: Genesis edge case — slot used before any block exists
- **Severity**: COSMETIC (re-graded from VALIDITY by review 2026-09-03: the value is 0 for every Cardano block type, so only a block-less devnet can observe it)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the genesis slot decides only what a block-less devnet validates against, and every Cardano block type answers 0.
- **Compatibility class**: POLICY (re-classed from CONSENSUS by review 2026-09-03: this only decides which slot a fresh, block-less chain validates mempool txs against; no chain data is interpreted differently)
- **Applies to**: all eras, node startup from genesis
- **Behaviour**: When the ledger tip is `Origin` (no blocks yet), `tickLedgerState` uses `minimumPossibleSlotNo (Proxy @blk)` rather than `succ Origin` (which is not expressible for `SlotNo`). It is block-type-defined, which is why the call is made at all — but **for every Cardano block type the answer is 0**: the HFC delegates to its first era (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Block.hs:241-243`), Byron answers 0 (`ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/HeaderValidation.hs:40`), and the class default is 0 (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:330-331`). The "EBB-adjusted first slot" reading is hypothetical: the only source hint is `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/Summary.hs:395-397` ("some ledgers might set it to 1"), and no Cardano block type does.
- **Naive-implementation trap**: Hard-coding `SlotNo 0` for the genesis case instead of calling the block type's own `minimumPossibleSlotNo`.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:353-356`
```haskell
  slot = case ledgerTipSlot st of
    Origin -> minimumPossibleSlotNo (Proxy @blk)
    NotOrigin s -> succ s
```
- **Consequence if wrong**: Mempool accepts/rejects txs incorrectly during the first slot(s) of a fresh chain (mostly a testnet/devnet issue, since mainnet's genesis is long past — but relevant for any private/testnet cardano-bean deployment).
- **Test vector**: Fresh chain, no blocks. Submit a tx valid only in slot 0. Expected: accepted iff `minimumPossibleSlotNo == 0` for the target block type. Ground truth: `cardano-testnet`/local devnet from genesis + `cardano-cli`.
- **Existing golden data**: NONE found (no dedicated genesis-mempool test located in the time available).

### MEM-03: Forge-time revalidation uses the *real* current slot, which can diverge from the mempool's cached slot
- **Severity**: VALIDITY (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: the only consequence is an invalid block *of your own*, rejected uniformly — a lost slot, no fork, no valid block refused)
- **Verified**: CORRECTED by review 2026-09-03 — the forge-time reapply is the normal path on mainnet, not a fallback, and it runs only the ledger's non-static checks
- **Deviation**: MECHANISM-FREE — every transaction in Bean's block must be valid at that block's own slot, but `getSnapshotFor` plus a throwaway recompute is one route to that; any route that revalidates at the forging slot is conformant.
- **Compatibility class**: CONSENSUS (the *requirement* — every tx in a forged block must be valid at the block's own slot — is a block-validity rule) / POLICY (`getSnapshotFor` plus a throwaway `computeSnapshot` is one way to meet it)
- **Applies to**: all eras
- **Behaviour**: `forkBlockForging` calls `getSnapshotFor mempool currentSlot tickedLedgerState (roforkerReadTables forker)` where `currentSlot` is the actual wall-clock slot for which the node is leader (from `knownSlotWatcher`), not `tip+1`. `implGetSnapshotFor` returns the cached snapshot **only when** the mempool's `isTip` equals the forging tip **and** `isSlotNo == currentSlot` (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Query.hs:30-36`) — the two conditions are a conjunction, and on mainnet that is the *exception*, hit in roughly 1 leader slot in 20 (expected block gap 20 slots at `activeSlotsCoeff = 0.05`, `cardano-node/configuration/cardano/mainnet-shelley-genesis.json:2`). Otherwise it **reapplies** every mempool tx at `currentSlot` (`Query.hs:50` → `Common.hs:541-551`, `reapplyTxs @Discard`, i.e. the ledger's non-static checks only — `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:472-473`), reusing the cached UTxO values when only the slot differs and re-reading them from the forker when the tip differs too (`Query.hs:42-49`). A tx whose interval has closed (`slot < invalidHereafter` fails, `cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:506-509`) is dropped from *this snapshot only*; `istate` is never written, so the mempool keeps the tx.
- **Naive-implementation trap**: Two traps, and the second is the one the earlier draft of this finding got wrong. (a) Reusing the "optimistic tip+1" validated tx set directly for block assembly instead of re-validating against the actual forging slot — the shortcut that produces an invalid self-forged block. (b) Treating the recompute as a rare fallback and budgeting accordingly: **it is the normal path**, so a reimplementation must be able to afford an `O(mempool)` reapplication on every single leadership. Note also that this is a *reapplication*, not a fresh application: scripts are not re-executed, signatures are not re-checked, and a reader should not expect them to be.
- **Evidence**: `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:697-710`
```haskell
          mempoolSnapshot <-
            lift $
              getSnapshotFor
                mempool
                currentSlot
                tickedLedgerState
                (roforkerReadTables forker)
          let (txs, txssz) =
                snapshotTake mempoolSnapshot $
                  blockCapacityTxMeasure (configLedger cfg) tickedLedgerState
          -- NB respect the capacity of the ledger state we're extending,
          -- which is /not/ 'snapshotLedgerState'
```
and `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Query.hs:29-50` (the `computeSnapshot` fallback path when tip/slot don't match the cache).
- **Consequence if wrong**: Forging a block containing a transaction whose validity interval has expired relative to the block's own slot → the ledger rejects the self-produced block (`TraceForgedInvalidBlock` in `NodeKernel.hs:770-783`) and the node loses its slot / block reward for nothing.
- **Test vector**: Node is leader for slot 100 but its tip is stuck at slot 90 (10 missed slots). Mempool contains a tx admitted at `tip+1=91` with `invalidHereafter=95`. Expected: `getSnapshotFor` at slot 100 excludes this tx from the forged block (still present in `getSnapshot`/general mempool state). Ground truth: instrument a local node/`db-synthesizer` to delay block adoption and inspect `TraceForgingMempoolSnapshot`/`TraceForgedBlock` trace events and the actual tx list in the produced block.
- **Existing golden data**: NONE found; would need a new ThreadNet/db-synthesizer scenario.

### MEM-04: Mempool re-sync is triggered only by a tip *point* change, never by a bare slot tick
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — resync timing is node-local: eagerly expiring transactions changes only what Bean advertises over TxSubmission, never a verdict.
- **Compatibility class**: POLICY (re-classed from CLIENT-CONTRACT by review 2026-09-03: peers can observe the advertised set over TxSubmission, but the protocol tolerates any set and nothing depends on an expired tx still being offered — same argument as MEM-01)
- **Applies to**: all eras
- **Behaviour**: The background sync thread watches `ledgerTipPoint` of the current ledger state (a `Watcher` keyed on `Point blk`), not the current slot. What TxSubmission reads is `getSnapshot` (`NodeKernel.hs:908`), which is a bare `readTMVar` (`Init.hs:116`) — there is no slot check of any kind on that path. So between blocks, no matter how many slots elapse, `isSlotNo`/`isTip` stay frozen at `tip+1` of the last-seen block. A tx that becomes invalid purely due to slot passage (e.g. `invalidHereafter` reached) is **not** proactively dropped from the persistent mempool state — it lingers until either (a) a new block arrives and triggers a real resync, or (b) a forge attempt calls `getSnapshotFor` at the real slot (MEM-03), which only affects that one throwaway snapshot.
- **Naive-implementation trap**: Adding a periodic "tick the mempool every slot and drop expired txs" background job. This would cause the mempool's advertised/`getSnapshot` contents to diverge from upstream cardano-node, which never does this — an expired-by-slot tx can sit in `snapshotTxs`/be advertised to peers via `getSnapshot` long after its `invalidHereafter`, right up until the next real resync.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Init.hs:64-77`
```haskell
forkSyncStateOnTipPointChange menv reg =
  void $ forkLinkedWatcher reg "Mempool.syncStateOnTipPointChange"
    Watcher { wFingerprint = id, wInitial = Nothing
            , wNotify = action, wReader = getCurrentTip }
 where
  action _a = implSyncWithLedger (const ()) menv
  getCurrentTip = ledgerTipPoint . mldViewState <$> getCurrentLedgerState (mpEnvLedger menv)
```
and the `checkTodo` early-exit in `Update.hs:596-605` (`Left is0` when tip hash and `isSlotNo` both already match).
- **Consequence if wrong**: A reimplementation that eagerly expires txs by wall-clock slot will advertise a smaller/different mempool to peers via `TxSubmission` (`mempoolTxIdsAfter`) than a real cardano-node in the same situation, potentially causing peers to expect a tx to be re-offered that upstream nodes still hold, or vice versa — a subtle interop/propagation divergence.
- **Test vector**: Stall block production for N slots after a tx with a soon-`invalidHereafter` is admitted; the real node still lists that tx via `LocalStateQuery`/`getSnapshot`-derived tooling until the next block. Compare `cardano-cli query tx-mempool` (if applicable) or trace output across the stall window. Ground truth: local devnet with forging paused.
- **Existing golden data**: NONE found.

---

## Mempool capacity and `TxMeasure` dimensions

### MEM-05: Mempool capacity defaults to 2× the ledger's block capacity; override is reinterpreted as a block-count multiplier
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — mempool capacity is a local admission bound; no peer and no block depends on how much Bean is willing to hold.
- **Compatibility class**: POLICY
- **Applies to**: all eras
- **Behaviour**: `computeMempoolCapacity` computes `oneBlock = blockCapacityTxMeasure cfg st` (the ledger's current per-block limit as a `TxMeasure`) and, absent an override, sets mempool capacity to `2 * oneBlock` via a `Measure`-typed `stimes`. If `MempoolCapacityBytesOverride bytes` is given, it is **not** used as a literal byte cap; it's converted to a block-count (`ceil(bytes / oneBlockBytes)`, minimum 1) and then that many multiples of the *current* per-dimension block capacity (bytes **and** ex-units **and** ref-script bytes) are used. This recalculates every time the ledger state's protocol parameters change (e.g. at an era/parameter-update boundary), so the effective mempool capacity is not static even with an override.
- **Naive-implementation trap**: Treating the override value as an absolute byte ceiling (ignoring the other `TxMeasure` dimensions), or caching the computed capacity permanently instead of recomputing it against the live ticked ledger state on every capacity check.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Capacity.hs:56-79`
```haskell
computeMempoolCapacity cfg st override = capacity
 where
  oneBlock = blockCapacityTxMeasure cfg st
  ByteSize32 oneBlockBytes = txMeasureByteSize oneBlock
  blockCount = case override of
    NoMempoolCapacityBytesOverride -> 2
    MempoolCapacityBytesOverride (ByteSize32 x) ->
      max 1 $ if x + oneBlockBytes < x then x `div` oneBlockBytes
              else (x + oneBlockBytes - 1) `div` oneBlockBytes
  SemigroupViaMeasure capacity = stimes blockCount (SemigroupViaMeasure oneBlock)
```
- **Consequence if wrong**: Wrong mempool capacity → txs wrongly accepted/rejected at the margin, and (for ex-unit/ref-script dimensions) a reimplementation that only scales bytes would allow far more ex-units/ref-script bytes into the mempool than upstream, changing DoS-resistance characteristics.
- **Test vector**: Set `MempoolCapacityBytesOverride (ByteSize32 (oneBlockBytes*3 + 1))` where `oneBlockBytes` is the current era's max block body size; expected `blockCount = 4` (ceil), so effective capacity = 4× current block's bytes **and** 4× current block's max ex-units **and** (Conway+) 4× `ppMaxRefScriptSizePerBlockG`. Ground truth: the config-file key `MempoolCapacityBytesOverride` (`cardano-node/src/Cardano/Node/Configuration/POM.hs:475-487`, accepting a byte count or the string `"NoOverride"`) plus inspecting `getCapacity`/tracer output. The CLI flag `--mempool-capacity-override` still exists but is **deprecated** (`cardano-node/src/Cardano/Node/Parsers.hs:268-270`) — do not build a vector on it.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:234` (`prop_Mempool_getCapacity`) and `:862` (`MempoolCapTestSetup`). The previously cited span `:229-254` is approximately right; these are the exact anchors.

### MEM-06: `getCapacity` (client-visible) excludes the `mempoolTimeoutCapacity` dimension
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — `getCapacity` is exposed over no mini-protocol and `cardano-node` never calls it, so its shape is a purely internal API choice.
- **Compatibility class**: POLICY (re-classed from CLIENT-CONTRACT by review 2026-09-03: `getCapacity` is not exposed over any mini-protocol and `cardano-node` never calls it — no hit for `getCapacity` under `cardano-node/cardano-node/src`. It is purely an internal API shape.)
- **Applies to**: eras where `MempoolTimeoutConfig` is active (see MEM-12), i.e. any node with mempool timeouts configured (default-on since introduction)
- **Behaviour**: The `Mempool.getCapacity` field returns only the `TxMeasure`-based capacity (bytes/ex-units/ref-script bytes). The cumulative-validation-time budget (`mempoolTimeoutCapacity`, tracked internally via `TxMeasureWithDiffTime`) is a *separate*, additional admission gate not reflected in `getCapacity`'s return value.
- **Naive-implementation trap**: A monitoring/metrics reimplementation that reports "mempool X% full" purely from `getCapacity` vs `snapshotMempoolSize` will look healthy while `addTx` is nonetheless refusing new transactions because the cumulative validation-time budget is exhausted. Note the word "refusing" is loose: in production `addTx` never *returns* a capacity rejection. `NotEnoughSpaceLeft` makes the caller **block** and retry when `MempoolSize` changes (`Update.hs:196-202,296-297,316`); only the test entry point `testTryAddTx` returns `Nothing` (`:317`).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/API.hs:201-215`
```haskell
  , getCapacity :: STM m (TxMeasure blk)
  -- ^ ... This capacity excludes the `mempoolTimeoutCapacity`.
```
- **Consequence if wrong**: Client breakage limited to observability/tooling accuracy, not chain validity.
- **Test vector**: Configure `mempoolTimeoutCapacity = 0.001s`; submit one tx that takes any measurable validation time. Expected: `getCapacity` unchanged, but a subsequent `addTx` **blocks** — it does not return — until the mempool's `MempoolSize` changes (`Update.hs:196-202,316`), because of the time budget rather than the byte/ex-unit budget. `testTryAddTx` in the same situation returns `Nothing`.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:1292-1339` (`prop_Mempool_timeout`).

### MEM-07: `TxMeasure` is a Phase1/Phase2 pair with per-era dimension counts, not a single opaque "size"
- **Severity**: VALIDITY (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: the failure mode is your own block being invalid — a lost slot, not a fork)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the per-dimension BBODY limits fix whether the block Bean forges is valid, but making the mempool multi-dimensional at 2× a block is Bean's own accounting.
- **Compatibility class**: CONSENSUS (the per-block limits are BBODY rules — `WrongBlockBodySizeBBODY`, `TooManyExUnits`, `BodyRefScriptsSizeTooBig`, `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:103-108` — and a forged block must respect them) / POLICY (making the *mempool* multi-dimensional at 2× a block, `Capacity.hs:68-69`, is a free choice)
- **Applies to**: Shelley→Dijkstra (dimension count varies by era, see table below)
- **Behaviour**: `TxMeasure blk = TxMeasure { tmPhase1 :: TxMeasurePhase1 blk, tmPhase2 :: TxMeasurePhase2 blk }`. Per era (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:522-784`):
  - Shelley/Allegra/Mary: Phase1 = `IgnoringOverflow ByteSize32` (bytes only); Phase2 = `TrivialTxMeasurePhase2` (no-op).
  - Alonzo/Babbage: Phase1 = `AlonzoMeasure { byteSize, exUnits :: ExUnits' Natural }` (bytes **and** mem/steps ex-units); Phase2 still trivial.
  - Conway/Dijkstra: Phase1 = `AlonzoMeasure` (same as above); Phase2 = `RefScriptSize` (a ref-script byte total). **Four** independent dimensions total: tx bytes, ex-unit memory, ex-unit steps, ref-script bytes.
  - Each dimension is a `Measure` and compared component-wise (no single scalar "size"); a tx can be rejected purely because it exceeds *one* dimension even while trivially fitting the others.
  - Reading trap in the source: the comment "We anachronistically use 'ConwayMeasure' in Babbage" (`ouroboros-consensus-cardano/.../Mempool.hs:751`) is **stale**. Babbage's Phase 2 is `TrivialTxMeasurePhase2` (`:757`), as the table above says. Trust the table, not the comment.
- **Naive-implementation trap**: Collapsing `TxMeasure` to a single byte count (as pre-Alonzo eras suggest) and forgetting ex-units and (Conway+) ref-script bytes entirely, or computing ref-script size as a per-tx-only cap and never enforcing the separate per-block ref-script cap (see MEM-08).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ledger/SupportsMempool.hs:316-343` (the `TxMeasure`/metrics classes) and `ouroboros-consensus-cardano/.../Mempool.hs:548-573` (`AlonzoMeasure`), `:681-686` (`RefScriptSize`).
```haskell
data TxMeasure blk = TxMeasure
  { tmPhase1 :: !(TxMeasurePhase1 blk)
  , tmPhase2 :: !(TxMeasurePhase2 blk)
  }
```
- **Consequence if wrong**: A reimplementation that ignores ex-units/ref-script bytes when deciding mempool admission or block assembly will forge blocks that violate `ppMaxBlockExUnitsL`/`ppMaxRefScriptSizePerBlockG` → invalid block, rejected by every other node → the reimplementation forks itself off mainnet.
- **Test vector**: Craft (or select from mainnet) a small-byte-size Plutus tx whose ex-units are near `ppMaxTxExUnitsL`; fill the mempool with N such txs until `sum(exUnits) ≈ ppMaxBlockExUnitsL` while total bytes are still far under the byte cap. Expected: the next tx is rejected/blocks on ex-units even though byte capacity remains. Ground truth: `cardano-cli query protocol-parameters` for the live limits + a local devnet.
- **Existing golden data**: NONE literal; behaviour is exercised abstractly by `Test.Consensus.Mempool` via the `TestBlock`'s own trivial measure (does not cover the multi-dimensional Alonzo/Conway case in this repo's mempool test suite — the multi-dimensional case is covered in `cardano-ledger`'s own conformance tests, out of scope here).

### MEM-08: Reference-script size limit is per-**tx** for admission but per-**block** for mempool capacity, and counts non-distinct occurrences
- **Severity**: VALIDITY (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: an over-limit tx makes your own block invalid — a lost slot, not a fork)
- **Verified**: CORRECTED by review 2026-09-03 — the Conway reference-script limits are hard-coded constants, not protocol parameters
- **Deviation**: MECHANISM-FREE — the per-tx and per-block ref-script bounds are ledger rules Bean's block must satisfy exactly, deduplication by script hash included; the consensus-side front-run that avoids paying for validation adds no rule and is free.
- **Compatibility class**: CONSENSUS — but for a different reason than the first draft gave. Both limits are *ledger* rules (LEDGER `ConwayTxRefScriptsSizeTooBig`, `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:479-485`; BBODY `BodyRefScriptsSizeTooBig`, `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:351-364`). The consensus-side check merely front-runs the ledger to avoid paying for validation; it adds no rule.
- **Applies to**: Conway, Dijkstra
- **Behaviour**: `txMeasureRefScripts` sums a *single tx's* ref-script contribution via `SL.txNonDistinctRefScriptsSize` and checks it against `ppMaxRefScriptSizePerTxG`; `blockCapacityConwayMeasure` separately sizes the *mempool/block* dimension from `ppMaxRefScriptSizePerBlockG` (`ouroboros-consensus-cardano/.../Mempool.hs:695-727`).
  **In Conway these two getters are not protocol parameters at all.** Both are `SimpleGetter`s returning hard-coded constants — 200 KiB per tx and 1 MiB per block — that are neither fields of `PParams` nor governance-updatable (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:195-196,982-983`):
  ```haskell
  ppMaxRefScriptSizePerTxG = L.to . const $ 200 * 1024
  ppMaxRefScriptSizePerBlockG = L.to . const $ 1024 * 1024
  ```
  Only **Dijkstra** turns them into genuine, governance-updatable parameters `maxRefScriptSizePerTx` / `maxRefScriptSizePerBlock` (`cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:363-364,664-678,940-941`).
  "Non-distinct" is counted **per input**, not per script: an input appearing in both `inputs` and `referenceInputs` contributes once, because the two sets are unioned before the sum (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:160-170`). Two *different* inputs carrying byte-identical script bytes contribute twice.
- **Naive-implementation trap**: Three, in descending order of likelihood. (a) Deduplicating identical reference scripts by script hash before summing — this under-counts relative to the ledger and lets an over-limit tx into the mempool and then into a block. (b) Modelling the Conway limits as protocol parameters read from `PParams` — in Conway they are constants, and a `PParams` field to read them from does not exist; a port that plumbs them as parameters will get zero, or whatever its default is, and enforce the wrong bound. Dijkstra is the era where that plumbing becomes correct. (c) Assuming the *same* number applies per-tx and per-block; they differ by 5×.
- **Evidence**: `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:688-727`
```haskell
blockCapacityConwayMeasure st =
  ( blockCapacityAlonzoMeasure st
  , RefScriptSize $ IgnoringOverflow $ ByteSize32 (pparams ^. SL.ppMaxRefScriptSizePerBlockG)
  )
...
txMeasureRefScripts st (ShelleyTx _txid tx') = RefScriptSize <$> refScriptBytes
 where
  txsz = SL.txNonDistinctRefScriptsSize (SL.UTxO $ coerceMapKeys utxo) tx' :: Int
  limit = fromIntegral @Word32 @Int (pparams ^. SL.ppMaxRefScriptSizePerTxG)
```
- **Consequence if wrong**: Either wrongly rejecting valid txs (using the block limit as the per-tx cap, which is 5× larger, so this direction under-rejects) or admitting an over-the-per-tx-limit tx (deduplicating scripts), producing an invalid block on forge.
- **Test vector**: Conway, script bytes `s` chosen so that `2s > 200*1024 >= s`.

  | case | inputs | expect |
  |---|---|---|
  | two-distinct-utxos-same-script | `referenceInputs = {A, B}`, both carrying `s` | reject `ConwayTxRefScriptsSizeTooBig {supplied = 2s, expected = 204800}` |
  | same-utxo-in-both-sets | `inputs = {A}`, `referenceInputs = {A}` | **accept** — counted once (`Conway/UTxO.hs:169`) |
  | dedup-trap | as case 1, but the implementation dedups by script hash | would accept — wrong |

  The first two cases together are what discriminate "non-distinct per input" from both "distinct per script" and "distinct per input". Add a Dijkstra case where `maxRefScriptSizePerTx` is a real protocol parameter and the expected constructor is `DijkstraTxRefScriptsSizeTooBig` wrapped in `LedgerFailure` (`ouroboros-consensus-cardano/.../Mempool.hs:741-749`). Ground truth: `cardano-ledger`'s own `txNonDistinctRefScriptsSize` tests plus a local Conway devnet transaction.
- **Existing golden data**: NONE found in this repo.

### MEM-09: Wire size (`txWireSize`) and in-block/mempool-capacity size (`txMeasurePhase1`) are two different formulas
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the in-block and wire figures use different lenses (`sizeTxF` vs `wireSizeTxF`) and the vector's arithmetic was wrong
- **Deviation**: MUST-INHERIT — the advertised wire size is checked by the receiving peer (±32, NET-30), so `wireSizeTxF` is fixed; only the in-block estimate feeding Bean's own capacity accounting is free.
- **Compatibility class**: POLICY (for the in-block figure — re-classed from CONSENSUS by review 2026-09-03: `txsz + perTxOverhead` is an *estimate* of block-space consumption that no other node ever compares against) / INTEROP (for the wire figure — the receiver does check it, fuzzily, ±32; see NET-30 in `13-network-mini-protocols.md`)
- **Applies to**: all eras
- **Behaviour**: The two formulas do not merely use different constants — **they read different lenses.**
  - `txWireSize` (advertised to peers over TxSubmission, `NodeKernel.hs:921-926`) is `wrapCBORinCBOROverhead (tx ^. wireSizeTxF)`, i.e. `2 + {1,2,3,5} + wireSizeTxF` by CBOR size class.
  - `txMeasurePhase1`'s byte component (`txInBlockSize`) is `tx ^. sizeTxF + perTxOverhead` with `perTxOverhead = 4`.

  For **Alonzo through Dijkstra these two lenses differ by one byte**: `sizeTxF` serialises `[body, wits, auxData]` via `toCBORForSizeComputation` (`encodeListLen 3`, **no `isValid` byte**, `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:432-443`), while `wireSizeTxF` serialises the full `encCBOR` — `[body, wits, isValid, auxData]` (`toCBORForMempoolSubmission`, `Tx.hs:496-503`; `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:670-676`). So `wireSizeTxF = sizeTxF + 1` whenever the memoised components re-serialise to their original bytes, which is the normal case. Shelley through Mary have no `isValid` flag and `sizeShelleyTxF` is likewise `toCBORForSizeComputation` over the same three components (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:165-173`), so there the two are expected to coincide for canonically encoded txs — confirm on a real Mary tx before pinning it.
  On top of all this, what a peer actually sees for a `CardanoBlock` is the **hard-fork envelope**: the era's `txWireSize` plus 2 bytes, or 3 when the era index exceeds 23 (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Mempool.hs:312-324`, "note that HFC might be disabled, then this gives an upperbound").
- **Naive-implementation trap**: Using one size formula for both purposes (e.g. always reporting `txWireSize` as the mempool-capacity consumption, or vice versa). They are numerically close but not equal, they diverge further at CBOR size-class boundaries (0x17, 0xff, 0xffff bytes), and — the trap the first draft of this finding fell into itself — **feeding `sizeTxF` into the wire formula**. The wire formula takes `wireSizeTxF`, which for every era since Alonzo is one byte larger.
- **Evidence**: `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:507-520` and `:402-415`
```haskell
wrapCBORinCBOROverhead size =
  2 + case size of
    _ | size <= 0x17 -> 1
      | size <= 0xff -> 2
      | size <= 0xffff -> 3
      | otherwise -> 5
    + fromIntegral size
...
txInBlockSize st (ShelleyTx _txid tx') =
  ... Just $ IgnoringOverflow $ ByteSize32 $ txsz + perTxOverhead
```
- **Consequence if wrong**: Mispriced mempool capacity accounting (using the larger wire-size formula) makes the reimplementation's mempool artificially smaller/larger than upstream's for the same tx set — a propagation/capacity divergence, not a chain-validity one, but affects the "same set of txs gets forwarded" assumption clients rely on.
- **Test vector**: Alonzo→Dijkstra, so `wireSizeTxF = sizeTxF + 1`; `txWireSize = 2 + hdr(wireSizeTxF) + wireSizeTxF`, in-block `= sizeTxF + 4`.

  | `sizeTxF` | `wireSizeTxF` | bytestring header | `txWireSize` | in-block |
  |---:|---:|---:|---:|---:|
  | 22 | 23 | 1 | 26 | 26 |
  | 23 | 24 | 2 | **28** | 27 |
  | 254 | 255 | 2 | 259 | 258 |
  | 255 | 256 | 3 | 261 | 259 |
  | 65534 | 65535 | 3 | 65540 | 65538 |
  | 65535 | 65536 | 5 | 65543 | 65539 |

  The `sizeTxF = 23` row is the one that catches the mistake: `wireSizeTxF = 24 > 0x17` forces the 2-byte bytestring header, so `txWireSize = 2 + 2 + 24 = 28`, **not** 26. (An earlier draft of this finding printed 26, by feeding `sizeTxF` into the wire formula.) For Shelley–Mary use `wireSizeTxF = sizeTxF`. Real txs are never this small; the vector is about the formulas (`ouroboros-consensus-cardano/.../Mempool.hs:511-520,407-412`). Add a `CardanoBlock` row that also applies the HFC envelope (+2, or +3 above era index 23) — that is the number a peer actually receives. Ground truth: unit-compute both functions on a fixed serialised tx and compare against a `cardano-node` trace of `TraceMempoolAddedTx`/the TxSubmission wire trace.
- **Existing golden data**: NONE literal; the two functions are directly readable and reproducible.

### MEM-10: Block-size safety margin — `fixedBlockBodyOverhead = 1024` and `perTxOverhead = 4` bytes
- **Severity**: VALIDITY (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: the worst case is an invalid block of your own. The "same mempool → different block hash" argument in the first draft is *not* a consensus consequence — two upstream nodes never have the same mempool either.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — a body that really fits `maxBBSize` is accepted by everyone, so the 1024/4 margin is Bean's estimation choice and only the resulting block must fit.
- **Compatibility class**: POLICY (re-classed from CONSENSUS by review 2026-09-03: 1024 and 4 are a safety margin. Any implementation whose real body fits `maxBBSize` produces a valid block, whatever margin it used to get there.)
- **Applies to**: Shelley through Dijkstra (Shelley-based eras); Byron has its own, different margin (see MEM-34)
- **Behaviour**: The mempool's notion of "block capacity in bytes" is `ppMaxBBSizeL - 1024`, and every individual tx's contribution to that budget is `serialisedSize + 4`, not its raw serialised size. Both constants exist purely as an estimation safety margin because the *actual* serialised block body (a CBOR sequence of txs plus witnesses framing) is not exactly the sum of individually-serialised tx sizes (referenced by the code comment as a real incident, cardano-node#1545). Note which pparams are read on the admission fast path: `txMeasurePhase1` is evaluated against the mempool's *post-tx* ledger state (`Update.hs:206`), not the tip's — identical for Cardano, since protocol parameters cannot change intra-block, but not identical in general.
- **Naive-implementation trap**: Computing block capacity as exactly `ppMaxBBSizeL` and per-tx cost as exactly the tx's serialised byte length — technically "more accurate", and *valid*: a block that really fits is accepted by everyone. What it costs you is reproducibility against upstream, not correctness. A byte-exact implementation fits more txs per block than upstream does, so the assembled block content (and its hash) for the same mempool contents differs. Decide deliberately which you want, and write it down; do not arrive at it by accident.
- **Evidence**: `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:159-181, 390-410`
```haskell
fixedBlockBodyOverhead :: Num a => a
fixedBlockBodyOverhead = 1024
perTxOverhead :: Num a => a
perTxOverhead = 4
...
txsMaxBytes ... = IgnoringOverflow $ ByteSize32 $ maxBlockBodySize - fixedBlockBodyOverhead
txInBlockSize st (ShelleyTx _txid tx') =
  ... Just $ IgnoringOverflow $ ByteSize32 $ txsz + perTxOverhead
```
- **Consequence if wrong**: Either (a) forging an oversized/invalid block if the margin is removed and estimation error runs the wrong way, or (b) systematically fitting fewer txs per block than upstream if the margin is applied more conservatively than upstream — a throughput/fee-market divergence that is externally observable (which txs get included, block fullness).
- **Test vector**: `kind: arithmetic`. Use the **live** mainnet `maxBlockBodySize = 90112`, raised by parameter update — genesis says 65536 (`cardano-node/configuration/cardano/mainnet-shelley-genesis.json:14`), so read the live value from `cardano-cli query protocol-parameters`, never from genesis. Capacity is then `90112 - 1024 = 89088`, and `N` txs of raw size `s` fit iff `N*(s + 4) <= 89088`.
  With `s = 1000`: `N = 88` fits (88 352 ≤ 89 088); `N = 89` does **not** (89 356 > 89 088) even though the raw bytes `89 000` are comfortably under `90 112`. That is the discriminating case — a byte-exact implementation takes 89, and even 90. Expected: upstream's `snapshotTake` excludes the 89th tx. Ground truth: `blockCapacityTxMeasure`/`snapshotTake` unit test with controlled tx sizes, or trace `TraceForgedBlock`'s reported `txssz` against actual body bytes on a real node.
- **Existing golden data**: NONE literal (no fixed test vector for the margin values); `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:947-1027` tests `splitAfterTxSize` generically but not against real Shelley overhead constants.

### MEM-11: No post-hoc block-body size assertion after assembly — the safety margin is the only defence
- **Severity**: VALIDITY (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: a margin failure costs a slot, not a fork)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the absence of a post-assembly size assertion is not a rule: adding one can only make Bean skip a slot it was going to lose, and cannot make a block invalid.
- **Compatibility class**: POLICY (re-classed from CONSENSUS by review 2026-09-03: the finding is the *absence* of a check. Adding a post-assembly assertion is harmless and cannot make a block invalid — it can only make you skip a slot you were going to lose anyway.)
- **Applies to**: all Shelley-based eras
- **Behaviour**: `forgeShelleyBlock` computes `actualBodySize = SL.blockBodySize protocolVersion body` and embeds it in the header, but **never compares it against `ppMaxBBSizeL`**. The only integrity check performed (`verifyBlockIntegrity`, wrapped in an `assert`) checks the KES/header signature and that the body matches the header's committed hash — not size. The only thing preventing an oversized block is that `snapshotTake` (MEM-10) picked a prefix that was estimated to fit. If that estimate is ever wrong (margin insufficient), the node forges — and only discovers *after the fact* via `ChainDB.addBlockAsync`'s normal validation — that its own block is invalid.
- **Naive-implementation trap**: Assuming the forging function itself enforces the size bound (e.g., adding an assertion or silently truncating the tx list) — upstream does neither; it trusts the pre-computed capacity accounting entirely and only relies on the general block-adoption path to catch a mistake, at the cost of a lost slot.
- **Evidence**: `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Forge.hs:58-89` and `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Integrity.hs:15-22`
```haskell
    let blk = mkShelleyBlock $ SL.Block hdr body
    return $ assert (verifyBlockIntegrity (configSlotsPerKESPeriod $ configConsensus cfg) blk) $ blk
```
```haskell
verifyBlockIntegrity spkp blk =
  verifyHeaderIntegrity spkp (shelleyHeaderRaw $ getHeader blk)
    && blockMatchesHeader (getHeader blk) blk
```
and the recovery path in `NodeKernel.hs:768-783` (`TraceForgedInvalidBlock` → drop all included txs from the mempool).
  Where the oversized body is actually caught is two places, not one, and neither is `forgeShelleyBlock`: the **protocol header** check (`ccMaxBBSize` from `plvMaxBodySize`, `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/Praos.hs:70-75`, run by `validateEnvelope`'s chain checks, `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:596`) rejects a body larger than the parameter, while the BBODY rule `WrongBlockBodySizeBBODY` is an *equality* check between the header-declared and the actual body size (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:265`, `RelEQ`) — a different failure, for a different mistake. Cite both; "the ledger rejects the self-produced block" is too coarse to reimplement from.
- **Consequence if wrong**: In upstream, a margin failure costs one lost slot (and the node purges the offending txs). In a reimplementation lacking *any* post-hoc size check or fallback drop, a margin bug could repeatedly forge (and fail to adopt) the same invalid block every time it is re-elected leader with the same stale mempool state, if the drop-on-failure path (MEM-31) is not also implemented.
- **Test vector**: Force `perTxOverhead`/`fixedBlockBodyOverhead` to zero in a test build and craft txs whose CBOR body encoding overhead exceeds 4 bytes/tx; the resulting `forgeShelleyBlock` output should fail `ChainDB` adoption with a body-too-large ledger error. Ground truth: local devnet + modified consensus build.
- **Existing golden data**: NONE found.

---

## Mempool timeout / DoS protection (`MempoolTimeoutConfig`)

### MEM-12: `MempoolTimeoutConfig` — soft/hard/capacity validation-time DoS defence, mainnet defaults 1s / 1.5s / 5s
- **Severity**: INTEROP (re-graded from "CONSENSUS-CRITICAL (hard timeout disconnects peers) / VALIDITY" by review 2026-09-03: a disconnect is INTEROP by the README's own wire-format rule, and the soft path drops a tx from a node-local mempool)
- **Verified**: CORRECTED by review 2026-09-03 — there are no CLI flags, the soft timeout is era-gated, and a Conway local client over the hard timeout is rejected gracefully
- **Deviation**: MAY-HARDEN — the timeout durations are node-local DoS defence, and this is the case where hardening is not optional: omitting the mechanism reopens a vector exploited on mainnet twice.
- **Compatibility class**: POLICY (the mechanism itself) with a CLIENT-CONTRACT edge at the Conway error shape (MEM-13)
- **Applies to**: all eras; introduced as a direct response to real mainnet incidents referenced in the source ("June 2024 incident", "November 2025 incident")
- **Behaviour**: Three durations, **set together in the node config file** (`MempoolTimeoutSoft` / `MempoolTimeoutHard` / `MempoolTimeoutCapacity`, `cardano-node/src/Cardano/Node/Configuration/POM.hs:400-402`, all-or-nothing at `:893-897`, defaults `(1, 1.5, 5)` seconds at `:896`), gate `addTx`:
  - exceeding **`mempoolTimeoutSoft`** rejects the tx *only in eras whose `ApplyTxErr` can carry the reason* — Conway today — and **admits it otherwise** (`Update.hs:291-295`, whose guard is `Just txerr <- mbTimeoutSoftTxErr`; see MEM-13);
  - exceeding **`mempoolTimeoutHard`** throws `ExnMempoolTimeout`, killing the connection, for remote peers in every era and for local clients in eras without the soft error — but **downgrades to the soft rejection for a local client in Conway** (`Update.hs:284-286`; the exception is thrown only for `(DoNotIntervene, _)` or `(_, Nothing)`, `:287-290`);
  - **`mempoolTimeoutCapacity`** is a cumulative admission gate (MEM-15).

  cardano-node ships these **on by default**, not opt-in.
- **Naive-implementation trap**: Treating tx validation as an unbounded, un-timed operation (the "obviously correct" design if you haven't read the June 2024 postmortem) — this reopens exactly the DoS vector this mechanism was added to close: an adversarial-but-technically-valid tx whose script execution is disproportionately slow to *validate* (not just to run) can stall the mempool/forging thread.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/API.hs:251-303` (doc + fields) and `cardano-node/src/Cardano/Node/Configuration/POM.hs:889-895` (defaults)
```haskell
data MempoolTimeoutConfig = MempoolTimeoutConfig
  { mempoolTimeoutSoft :: DiffTime
  , mempoolTimeoutHard :: DiffTime
  , mempoolTimeoutCapacity :: DiffTime
  }
```
```haskell
  (Nothing, Nothing, Nothing) -> pure (1, 1.5, 5)
```
- **Consequence if wrong**: Missing this entirely reopens a real, previously-exploited mainnet DoS vector against the mempool/forging critical path. Implementing it with different numeric defaults changes observable peer-disconnect behaviour (INTEROP concern) and, since disconnects are visible to the network topology, could look like differential censorship if the reimplementation is measurably more/less aggressive.
- **Test vector**: A synthetic tx type/script whose validation (`applyTx`) is instrumented to sleep a controlled time. With `soft = 1 s`, `hard = 1.5 s`, the discriminating matrix is era × caller × duration (`kind: transition`):

  | era | caller | validation time | expect |
  |---|---|---|---|
  | Conway | local | 1.2 s | `SubmitFail (ConwayApplyTxError [ConwayMempoolFailure "MempoolTxTooSlow (1.2s) <txid>"])`, trace `MempoolRejectedByTimeoutSoft` |
  | Conway | local | 2.0 s | same shape — graceful, **not** a disconnect (`Update.hs:284-286`) |
  | Conway | remote | 1.2 s | `MempoolTxRejected` (soft), connection kept |
  | Conway | remote | 2.0 s | `ExnMempoolTimeout` thrown → connection killed |
  | Babbage / Dijkstra | local | 1.2 s | **admitted**, `SubmitSuccess` |
  | Babbage / Dijkstra | local | 2.0 s | `ExnMempoolTimeout` → connection killed |
  | Babbage / Dijkstra | remote | 1.2 s | **admitted** |
  | any | any | 0.5 s | admitted; `DiffTimeMeasure` accumulates 0.5 s |

  The row that the first draft of this finding got wrong is the Conway-local-2.0 s one: it is graceful, not a disconnect. The `Babbage / Dijkstra` 1.2 s rows are the MEM-13 correction. Set the durations through the config file; **there are no CLI flags** — `cardano-node/src/Cardano/Node/Parsers.hs:123-125` sets all three to `mempty`. The exact `show dur` rendering (`Update.hs:281`) is part of the Conway contract; capture it from a live node.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:1292-1339` (`prop_Mempool_timeout`, `TestSetupWithTxsAndDiffTimes`).

### MEM-13: Only Conway *consensus* builds the soft-timeout error, so outside Conway a slow transaction is admitted rather than rejected — a live upstream TODO, not a rule to pin
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — Dijkstra's ledger can encode the error and consensus has not wired it, so a slow Dijkstra tx is admitted, not escalated
- **Deviation**: CLIENT-CONTRACT — the Conway error shape is what a wallet decodes, and the Conway-only era gate is an acknowledged upstream TODO rather than a rule: implement Conway's shape, do not pin Dijkstra's `Nothing`, and report the gap.
- **Compatibility class**: CLIENT-CONTRACT **for the Conway error shape only.** The behaviour outside Conway is an upstream gap; see the warning below.
- **Applies to**: Shelley, Allegra, Mary, Alonzo, Babbage, Dijkstra (consensus returns `Nothing`); Conway (supported)
- **Behaviour**: `mkMempoolApplyTxError` — which constructs the `ApplyTxErr` meaning "this tx was too slow to validate" — delegates to `mkEraMkMempoolApplyTxError`, which returns `Nothing` for every era except Conway. Conway constructs `ConwayApplyTxError (NE.singleton (Conway.ConwayMempoolFailure txt))`.
  Two corrections to the first draft of this finding, both material:
  1. **Dijkstra's ledger can carry the information.** `ApplyTxError DijkstraEra = DijkstraApplyTxError (NonEmpty (DijkstraMempoolPredFailure DijkstraEra))` (`cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:80`) and `DijkstraMempoolPredFailure` has a `MempoolFailure Text` constructor at CBOR sum tag 2 (`cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Mempool.hs:79-82,121`). It is **consensus** that returns `Nothing`, with an explicit TODO (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Eras.hs:230-233`), not the ledger that is unable.
  2. **There is no escalation.** The rejection guard is `Just txerr <- mbTimeoutSoftTxErr` (`Update.hs:291-295`); when the era yields `Nothing` the slow tx falls straight through to `Just (Processed …)` and is **added** (`:301-314`). So in Dijkstra — and in every pre-Conway era — a tx that takes longer than `mempoolTimeoutSoft` but less than `mempoolTimeoutHard` is admitted. It is not escalated to the hard path, as the first draft of this finding claimed.

  **Do not pin this.** It is a live upstream gap, expected to close with the one-line change `Just $ \txt -> DijkstraApplyTxError (NE.singleton (MempoolFailure txt))`, after which Dijkstra behaves exactly as Conway does. Write vectors that assert the *Conway* error shape; do not write a vector that asserts the current `Nothing`.
- **Naive-implementation trap**: Two, now pointing in opposite directions. (a) Assuming "the current/latest era" always supports graceful soft-timeout rejection just because Conway does. (b) Faithfully reproducing the Dijkstra `Nothing` as though it were a specification — it is a TODO, and a port that hard-codes it will be wrong as soon as upstream fixes it. Implement the Conway behaviour and treat the era gate as the accident it is.
- **Evidence**: `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Eras.hs:182-233`
```haskell
instance ShelleyBasedEra ConwayEra where
  ...
  mkEraMkMempoolApplyTxError _prx =
    Just $ \txt -> ConwayApplyTxError (NE.singleton (Conway.ConwayMempoolFailure txt))

instance ShelleyBasedEra DijkstraEra where
  ...
  -- TODO we'll need to change the mini protocol (backwards-incompatibly?) to
  -- use MempoolFailure type family instead of just PredicateFailure type family
  mkEraMkMempoolApplyTxError _prx = Nothing
```
- **Consequence if wrong**: Client breakage that is era-dependent and easy to miss in testing if tests only cover Conway (the current mainnet era) — a Dijkstra-targeting build would regress silently.
- **Test vector**: On a Conway testnet, submit (via local client) a tx crafted to take >`mempoolTimeoutSoft` but <`mempoolTimeoutHard` to validate. Expected: `SubmitFail (ConwayApplyTxError (ConwayMempoolFailure "MempoolTxTooSlow (...) <txid>"))`. On Dijkstra with the same setup: **`SubmitSuccess`, and the tx is in the next `getSnapshot`** — not an escalation. With `>hard`: connection killed, no `SubmitFail` (MEM-14). Ground truth: source inspection is definitive for the era gate (compile-time `Nothing` vs `Just`); a live Conway devnet confirms the client-visible message text. Mark any Dijkstra case as pinned to this revision only, per the warning above.
- **Existing golden data**: NONE found as a literal wire vector; text format `"MempoolTxTooSlow (" <> show dur <> ") " <> show (txId tx)` is at `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:277-282`.

### MEM-14: Hard-timeout with no representable soft-error kills the local client's connection via an exception, not a clean `SubmitFail`
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: CLIENT-CONTRACT — a failure's identity is CBOR-serialised to node-to-client, so "same verdict, cleaner route" is not free here: the wallet sees a torn-down socket where a `SubmitFail` would do, and that is the contract even though it is a defect.
- **Compatibility class**: CLIENT-CONTRACT
- **Applies to**: all pre-Conway eras and Dijkstra for the *local-client* case (per MEM-13); **remote peers in every era including Conway** — `DoNotIntervene` never downgrades
- **Behaviour**: When hard-timeout fires (`mbX == Nothing`), the code only downgrades to a graceful rejection if `(wti, mbTimeoutSoftTxErr) = (Intervene, Just txerr)` — i.e. only for a local client (`Intervene`) *and* only in an era that can construct the error (Conway). In every other combination (`DoNotIntervene`/remote peer, or an era where `mbTimeoutSoftTxErr == Nothing`), it unconditionally `throwIO $ MkExnMempoolTimeout dur tx` — even for a local wallet connection, in a non-Conway era. The exception propagates out of `withTMVarAnd` and the fairness-FIFO `withMVar`s, all of which are bracketed, so **the mempool state is left untouched**: no partial add, no lock held.
- **Naive-implementation trap**: Implementing only the "remote peer gets disconnected" half of this and assuming local clients are always protected by the `Intervene` fast-path — the protection is conditional on era support, not just on caller identity.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:283-296`
```haskell
                case mbX of
                  Nothing -> case (wti, mbTimeoutSoftTxErr) of
                    (Intervene, Just txerr) -> do
                      rejectBecauseOfTimeoutSoft txerr
                    _ -> do
                      -- Either they're not a local client or the era doesn't allow for
                      -- soft rejections.
                      throwIO $ MkExnMempoolTimeout dur tx
```
- **Consequence if wrong**: Client breakage — a wallet's local node-to-client socket is torn down instead of receiving a `SubmitFail`, forcing the wallet to reconnect and guess what happened.
- **Test vector**: On a pre-Conway or Dijkstra network, a local client submits a tx crafted to exceed `mempoolTimeoutHard`. Expected: the local connection is killed with an internal `ExnMempoolTimeout`, not a `SubmitFail` response. Ground truth: source-level (deterministic from era gating in MEM-13); confirmable on a Dijkstra devnet once activated.
- **Existing golden data**: NONE found.

### MEM-15: `mempoolTimeoutCapacity` deliberately admits one tx above its stated budget
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the one-transaction overshoot is a local budgeting artefact, and a strict cap is merely more conservative than upstream, though it narrows a DoS trade-off the recommended config already accounts for.
- **Compatibility class**: POLICY
- **Applies to**: all eras with `MempoolTimeoutConfig` configured
- **Behaviour**: Unlike the byte/ex-unit/ref-script capacity dimensions (which reject a tx that would push the *sum* over the limit), the cumulative-validation-time budget is checked *before* validating a new tx (you cannot know how long validation will take until you've done it), so the mempool can end up with `sum(validation times) up to mempoolTimeoutCapacity + (one tx's validation time)`, documented explicitly as unavoidable.
- **Naive-implementation trap**: "Fixing" this to be a strict upper bound by pre-validating in a sandbox/dry-run first — this changes the DoS-defence trade-off upstream deliberately made (recommended config value already accounts for this slop: `mempoolTimeoutCapacity = X - mempoolTimeoutSoft`).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/API.hs:283-302`
```haskell
  -- A potential minor surprise: unlike the other components of the capacity
  -- (ie those from `TxMeasure`), this component admits one tx above the
  -- given limit. ...
  -- Therefore, the recommended value of this parameter is @X -
  -- 'mempoolTimeoutSoft'@, where @X@ is the forging thread's limit ...
```
- **Consequence if wrong**: Minor — a reimplementation enforcing a hard cap here is *more* conservative than upstream, unlikely to cause chain-validity issues, but could reject txs upstream would accept (client-visible difference at the margin).
- **Test vector**: Fill the mempool to *exactly* `mempoolTimeoutCapacity = C` cumulative validation time, then add one more tx whose own validation takes `T > 0`. Expected: **admitted**, with post-add cumulative time `C + T` (over budget); the tx after that **blocks** — `addTx` does not return until `MempoolSize` changes (`Update.hs:196-202,316`). Say "blocks", not "is refused": only `testTryAddTx` returns `Nothing` (`:317`).
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:1292-1339`.

---

## Double-buffered mempool sync (commit `0ce94ef21`)

### MEM-16: Sync revalidates off the state lock, holding it only for a bounded residual reapply (`syncDeltaCap=256`, `syncMaxIters=8`)
- **Severity**: COSMETIC (performance-only; committed state is proven byte-identical — see MEM-18)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — off-lock revalidation is a concurrency strategy; only the committed result is externally meaningful (MEM-18), and any locking scheme reaching it is conformant.
- **Compatibility class**: POLICY
- **Applies to**: all eras — this is a consensus-agnostic implementation detail of the reference node
- **Behaviour**: On every tip change, `implSyncWithLedger` takes a `readTMVar` snapshot of the current internal state (`is0`), reads its LedgerDB inputs and revalidates the *entire* mempool against the new tip **without holding the writer lock** (`mpEnvStateVar`). It then loops (`revalidateDeltas`), off-lock, reapplying whatever txs were added/removed concurrently (the "delta", tracked by `TicketNo`) until the delta shrinks to ≤`syncDeltaCap` (256) or `syncMaxIters` (8) rounds are exhausted, at which point it takes the lock (`takeTMVar`) just long enough to reapply the final bounded residual and commit. This is a pure performance/concurrency refactor (readers — `getSnapshot`, forging — are no longer blocked for `O(occupancy)` time on every tip change); it does not change what set of txs ends up in the mempool.
- **Naive-implementation trap**: Not itself something a from-scratch implementation must replicate structurally (the *result* is what matters, per MEM-18), but if a reimplementation instead does an under-lock full revalidation on every block (blocking `getSnapshotFor`/forging for `O(mempool size)` time per block), it should be aware this is a **known throughput bottleneck** upstream specifically fixed (benchmarks in the commit message show 10–85× stall reduction at high occupancy), so a naive implementation may perform poorly / miss its forging slot under load even though it is behaviourally correct.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:510-523, 541-594`
```haskell
syncDeltaCap :: Int
syncDeltaCap = 256
syncMaxIters :: Int
syncMaxIters = 8
```
Commit message: `git show 0ce94ef21` — "double-buffers the sync: revalidate off the lock against a `readTMVar` snapshot, take the lock only for a bounded residual reapply (≤ syncDeltaCap) and commit."
- **Consequence if wrong**: Purely a liveness/performance risk (a slow forging-loop reader could miss its leadership window under sustained high mempool churn), not a correctness risk.
- **Test vector**: N/A for correctness; a throughput benchmark analogous to `mempool-state-bench` (`ouroboros-consensus/bench/mempool-state-bench`) would be the way to measure an equivalent implementation's reader-stall characteristics. The "10–85×" figures quoted above come from the commit message and were **not re-run** by the review — treat them as upstream's claim, not as measured ground truth.
- **Existing golden data**: `ouroboros-consensus/bench/mempool-state-bench` (exists, `Main.hs`) and `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool/StateMachine.hs` (QSM sequential/parallel tests). MEM-17 and MEM-18 are best read here as implementation notes on this same sync, not as separate conformance requirements.

### MEM-17: A sync is retried (never merged) if the tip moves again or a tx is force-removed while it was working off-lock
- **Severity**: COSMETIC (re-graded from VALIDITY by review 2026-09-03: an internal race inside one implementation strategy)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the removal-counter staleness check is internal to upstream's double-buffered design, and an implementation without that design has nothing to match, provided a force-removed transaction cannot resurrect.
- **Compatibility class**: POLICY (re-classed from CONSENSUS by review 2026-09-03: this is a concurrency-correctness property of upstream's own double-buffered design. A non-double-buffered implementation has nothing to match. The finding's own text already said "a within-node consistency property, not a cross-node one" — that is POLICY, by definition.)
- **Applies to**: all eras
- **Behaviour**: `InternalState` carries `isRemovalCounter`, a monotonic counter bumped only by `implRemoveTxsEvenIfValid` — and only when at least one of the listed ids was actually present (`length toKeep < length (isTxs is)`, `Update.hs:477-482`), so a removal request naming nothing does not invalidate a concurrent sync. A sync's off-lock candidate carries the removal-counter value it started from; both the off-lock loop and the final on-lock commit re-check `curTipHash /= tipHash0 || isRemovalCounter isNow /= isRemovalCounter cand` (`stale`) — if either changed, the *entire* sync is discarded and restarted from scratch (`goSync` loops), rather than trying to patch up the stale candidate. This prevents a subtle resurrection bug: without the counter check, a tx force-removed mid-sync could reappear in the committed state because the off-lock candidate was built before the removal was known.
- **Naive-implementation trap**: Implementing an optimistic-concurrency mempool sync using only a tip-hash check (the obvious "did the world change" signal) and missing that an explicit `removeTxsEvenIfValid` call (used by the forging loop itself on `TraceForgedInvalidBlock`, MEM-31) is a *second*, independent staleness source that doesn't move the tip.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:172-178` and `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:622-676`
```haskell
  , isRemovalCounter :: !Word64
  -- ^ A monotonic counter bumped each time 'implRemoveTxsEvenIfValid' drops a
  -- transaction. A sync carries it along its (off-lock) candidate and re-checks
  -- it against the committed state under the lock: a mismatch means a removal
  -- raced the sync, whose candidate may have resurrected the dropped tx, so it
  -- must retry.
```
```haskell
    stale cand isNow curTipHash =
      curTipHash /= tipHash0 || isRemovalCounter isNow /= isRemovalCounter cand
```
- **Consequence if wrong**: A manually/forcibly removed tx (e.g. one just proven to produce an invalid self-forged block, MEM-31) could resurrect into the mempool via a racing sync, causing the node to attempt forging the same invalid block again on its next leadership slot.
- **Test vector**: Concurrently (a) trigger a tip-change sync and (b) call `removeTxsEvenIfValid` for a tx that sync's off-lock candidate still contains, timed so the removal lands between the off-lock revalidation and the on-lock commit. Expected: the sync detects staleness and retries; the removed tx does **not** reappear in the post-sync snapshot. Ground truth: the regression test named below.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool/StateMachine.hs:864-905` — `prop_removeDuringSyncSM`, the deterministic removal-during-sync resurrection test, with an interleaving diagram in the comment at `:876-884`. This is the exact artefact to port a test from.

### MEM-18: Committed mempool state after a double-buffered sync is guaranteed byte-identical to a naive full-under-lock revalidation
- **Severity**: COSMETIC (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: this is an invariant between two *upstream* code paths, `Common.hs:437-441`. Nothing outside the node can observe which of the two ran.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the byte-identical equivalence holds between two upstream code paths nothing outside the node can tell apart; the requirement it stands in for is in-order reapplication, which is MEM-21.
- **Compatibility class**: POLICY (re-classed from CONSENSUS by review 2026-09-03). The reimplementation-facing requirement this finding gestures at — in-order reapplication, dependency order preserved — is already stated as MEM-21; that is where a port should look. Read MEM-16, MEM-17 and MEM-18 together as implementation notes on the same sync.
- **Applies to**: all eras
- **Behaviour**: This is the core correctness invariant of the whole double-buffering refactor: regardless of how many off-lock rounds a sync goes through, the final on-lock commit always reapplies the outstanding delta *again* under the lock (`revalidateTxsFor'`), and only commits if the staleness check (MEM-17) passes — so the **result** (which txs survive, their diffs, the resulting `isLedgerState`) is defined to be identical to what a single, atomic, full revalidation under the lock would have produced. `revalidateTxsFor` (used for a from-scratch revalidation) is explicitly implemented as a call to `revalidateTxsFor'` "onto an empty candidate at this base... Sharing the one implementation keeps the two byte-identical by construction."
- **Naive-implementation trap**: For a from-scratch (non-double-buffered) reimplementation, this finding is really a *correctness spec*: "whatever performance/locking strategy you use, the set of txs surviving a resync, in what order, with what resulting ledger diffs, must equal what a single-pass, in-order reapplication of the current mempool's txs against the new tip would produce." Any incremental/delta-based optimisation must preserve this exactly (e.g. must not silently reorder txs — see MEM-21 — or skip a tx whose upstream dependency was itself dropped).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:437-450`
```haskell
revalidateTxsFor frk capacityOverride cfg slot st lastTicketNo removalGen txTickets =
  -- A from-scratch revalidation is just 'revalidateTxsFor'' onto an empty candidate
  -- at this base: no prior txs, ledger = @st@. Sharing the one implementation
  -- keeps the two byte-identical by construction.
  revalidateTxsFor' frk capacityOverride cfg slot emptyResult lastTicketNo txTickets
```
- **Consequence if wrong**: If a reimplementation's incremental resync logic diverges from a full in-order reapplication (e.g. drops a tx that should have survived, or applies txs out of `TicketNo` order), the node's mempool contents — and hence the next block it forges — diverge from what a byte-accurate implementation would produce, risking an invalid or non-canonical self-forged block if a dependent tx ends up on the wrong side of the split.
- **Test vector**: Populate a mempool with a chain of dependent txs (tx B spends tx A's output) plus unrelated txs; trigger a tip change that invalidates some unrelated middle tx. Expected: A and B both survive (in that relative order) in the post-sync snapshot; the unrelated invalidated tx is removed; nothing downstream of it is spuriously dropped merely due to `TicketNo` gaps. Ground truth: `Test.Consensus.Mempool.StateMachine` model-based tests, or manual construction against `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs`'s test harness.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool/StateMachine.hs` (QSM sequential ×1000 / atomic linearizability ×100 per the commit's test plan).

### MEM-19: The mempool holds its own dedicated `ReadOnlyForker`, refreshed only by the sync, not reacquired per-validation
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — holding one forker across syncs rather than reacquiring per validation is a local consistency-model choice with no external effect.
- **Compatibility class**: POLICY
- **Applies to**: all eras
- **Behaviour**: `MempoolEnv` carries `mpEnvForker :: StrictMVar m (ReadOnlyForker m LedgerState blk)`, a single forker reused across all reads (tx admission's `roforkerReadTables`, revalidation) between syncs, replaced only at the end of a successful sync (`modifyMVar_ forkerMVar (\frkOld -> roforkerClose frkOld >> pure frk)`). This was a change from an earlier design where a forker was acquired fresh on each revalidation.
- **Naive-implementation trap**: Acquiring/releasing a LedgerDB read handle on every single tx validation (matching a naive reading of "the mempool validates against the ledger") is both slower and semantically slightly different — it would let concurrent tx admissions see a moving-target LedgerDB snapshot rather than one stable snapshot per sync-generation.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:271-273` and `ouroboros-consensus/CHANGELOG.md` (`0.28.0.0`, Patch section): "The mempool will now carry its own forker instead of acquiring one on each revalidation. This particularly implies that the mempool will no longer re-sync under the hood while trying to add a transaction, and only the background thread will perform such a re-sync."
```haskell
  , mpEnvForker :: StrictMVar m (ReadOnlyForker m LedgerState blk)
```
- **Consequence if wrong**: Not a chain-validity concern; a performance/consistency-model detail. Worth noting because it changes a subtle guarantee: tx admission never triggers an implicit resync anymore — that only happens via the dedicated background thread (see MEM-04).
- **Test vector**: N/A (implementation-detail finding); confirmable via code reading only.
- **Existing golden data**: NONE (changelog entry is the evidence).

---

## Ordering

### MEM-20: Add-fairness is a two-tier FIFO: local clients get weight `1/(M+1)`, all remote peers *combined* also get `1/(M+1)`
- **Severity**: INTEROP (re-graded from VALIDITY by review 2026-09-03: the consequence is wallet latency under load; no transaction is wrongly accepted or rejected)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — admission fairness is peer handling: the weights decide wallet latency under load, never whether a transaction is admitted.
- **Compatibility class**: POLICY
- **Applies to**: all eras
- **Behaviour**: `implAddTx` serialises admission through two `MVar`-based FIFOs: `mpEnvAddTxsRemoteFifo` (only remote-peer adds wait on this) and `mpEnvAddTxsAllFifo` (everyone waits on this). A remote-peer add must acquire *both* in order; a local-client add only needs the second. The documented fairness guarantee: with N remote peers and M local clients, each local client gets weight `1/(M+1)`, and all N remote peers *together* also get `1/(M+1)` (so each individual remote peer gets `1/(N*(M+1))`) — i.e., "a single local client has the same weight as all the remote peers put together."
- **Naive-implementation trap**: A single global FIFO/lock for all `addTx` callers (the "obviously correct" simple design) gives every caller equal weight, letting a large swarm of remote peers collectively starve local clients (or, at minimum, dilute their throughput far below what upstream guarantees) — a DoS/fairness regression relative to upstream, not a consensus-breaking one, but user-visible (a wallet's tx takes longer to be admitted under load).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/API.hs:84-112` (Haddock) and `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:78-113` (implementation)
```haskell
  case onbehalf of
    AddTxForRemotePeer ->
      withMVar remoteFifo $ \() -> withMVar allFifo $ \() -> implAddTx'
    AddTxForLocalClient ->
      withMVar allFifo $ \() -> implAddTx'
```
- **Consequence if wrong**: Client breakage under load (wallet tx submission latency), not chain invalidity.
- **Test vector**: N remote-peer threads and M local-client threads continuously calling `addTx`/`addLocalTxs` for a bounded time window; measure per-thread admitted-tx counts and compare against the `1/(N*(M+1))` vs `1/(M+1)` weighting.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool/Fairness.hs` (`testTxSizeFairness`, `tests`) — a concrete runnable fairness test, though it targets tx-size bias rather than the local/remote weighting directly; still directly reusable as a template.

### MEM-21: Mempool order = `TicketNo` = order of *successful validation*, not submission-arrival order; block body is an exact prefix of that same order
- **Severity**: VALIDITY (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: a dependency-order violation makes your own block invalid — a lost slot, not a fork. The finding's own last paragraph says as much.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the block body must respect intra-block spend dependencies, but `TicketNo` FIFO is only one order that does; a fee-priority selector is free if it proves that property holds.
- **Compatibility class**: POLICY for the ordering choice; CONSENSUS for the requirement that the chosen order must respect intra-block dependencies
- **Applies to**: all eras
- **Behaviour**: `TicketNo`s are assigned monotonically only inside `validateNewTransaction`, i.e. only once a tx has *passed* validation (`nextTicketNo = succ isLastTicketNo`) — a tx that is rejected, or that is still waiting in a fairness-FIFO queue (MEM-20), consumes no ticket. `TxSeq` is a `StrictFingerTree` ordered by `TicketNo`, append-only at the back (`:>`). `MempoolSnapshot.snapshotTake` (used by the forging loop, `NodeKernel.hs:705-707`) calls `TxSeq.splitAfterTxSize`, which takes the longest **prefix in `TicketNo` order** that fits the given capacity — no reordering, no priority/fee-based selection. `forgeShelleyBlock` then serialises the block body as `Seq.fromList (fmap extractTx txs)` in exactly that list order. So: mempool order (and thus block order, for this node's own forged blocks) is strictly FIFO-by-successful-admission.
- **Naive-implementation trap**: Implementing fee-based or size-based tx *prioritisation* for block assembly (a very natural design for a "better" mempool) — this is valid *only* if the reimplementation also proves the resulting order respects intra-block spend dependencies (a tx cannot precede one of its own inputs' producing tx in the same block); upstream's strict FIFO order gets this for free because a dependent tx cannot even be admitted to the mempool before its predecessor already validated (predecessor's output must exist in the ticked ledger state). A reimplementation that reorders by fee could easily place a spending tx before its funding tx within the same block, producing an invalid block.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:392` (append) and `:412` (`succ isLastTicketNo`) for ticket assignment, `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/TxSeq.hs:159-165` (append-only), `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:647-653` (`implSnapshotTake`), `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Forge.hs:85-87`
```haskell
  implSnapshotTake :: TxMeasure blk -> ([Validated (GenTx blk)], TxMeasureWithDiffTime blk)
  implSnapshotTake limit =
    (map (prj . TxSeq.txTicketTx) (TxSeq.toList x), TxSeq.toSize x)
   where
    (x, _y) = TxSeq.splitAfterTxSize txs $ MkTxMeasureWithDiffTime limit InfiniteDiffTimeMeasure
```
```haskell
    body = SL.mkBasicBlockBody & SL.txSeqBlockBodyL .~ Seq.fromList (fmap extractTx txs)
```
- **Consequence if wrong**: Forging an invalid block (dependency ordering violated) → block rejected network-wide, lost slot, potential adversarial-pattern detection. Note: since this is *this node's own* leadership choice, other honest nodes are unaffected by a different (but valid) order — this is not a network-wide consensus requirement, only a self-validity requirement.
- **Test vector**: Submit tx A (creates output O), then once A is admitted submit tx B (spends O). Force a leadership slot; expected: A appears strictly before B in the forged block body. Then: attempt to submit B before A is admitted (should be rejected, since O doesn't exist yet) — confirming the FIFO-implies-dependency-order property. Ground truth: any local devnet + `cardano-cli transaction submit` in sequence + inspect the forged block's tx list order (e.g. via `cardano-cli` block query or `db-analyser`).
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:1048` (`prop_Mempool_idx_consistency`) and `:1129` (`TicketAssignment`) exercise ticket-number/ordering invariants directly.

### MEM-22: Forge-time capacity uses the ledger state *being extended*, not the mempool's own cached `isCapacity`
- **Severity**: VALIDITY (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: an over-capacity block of your own is a lost slot, not a fork)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the forged block must respect the BBODY limits of the state it extends; recomputing capacity from `tickedLedgerState` at the call site is one way to guarantee that, not the only one.
- **Compatibility class**: CONSENSUS (the requirement that a forged block respect the BBODY limits of the state it extends) / POLICY (recomputing at the call site is one way to meet it). This is the capacity half of the same `getSnapshotFor` call MEM-03 covers; read MEM-03 first, and take this as its one-line rider: capacity comes from `tickedLedgerState`, never from `snapshotLedgerState`.
- **Applies to**: all eras
- **Behaviour**: `snapshotTake` at forge time is called with `blockCapacityTxMeasure (configLedger cfg) tickedLedgerState`, i.e. recomputed fresh from the *actual* ticked ledger state the block will extend — explicitly *not* `mempoolSnapshot`'s own cached capacity (which may have been computed against a stale/different ledger state, e.g. if the mempool hasn't resynced since the last tip change, per MEM-04). The code has an explicit comment flagging this distinction.
- **Naive-implementation trap**: Reusing `getCapacity`/the mempool snapshot's own capacity figure when deciding how many txs fit in the block about to be forged — if protocol parameters changed between the mempool's last sync and the actual forging ledger state (e.g. a parameter update just became active, or several eras/epochs elapsed with no new block), this uses a stale, possibly too-large or too-small capacity figure, risking an oversized/invalid block or under-filled block.
- **Evidence**: `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:705-710`
```haskell
          let (txs, txssz) =
                snapshotTake mempoolSnapshot $
                  blockCapacityTxMeasure (configLedger cfg) tickedLedgerState
          -- NB respect the capacity of the ledger state we're extending,
          -- which is /not/ 'snapshotLedgerState'
```
- **Consequence if wrong**: Forging an over-capacity block if the reimplementation uses a stale/looser capacity bound → invalid block, lost slot.
- **Test vector**: Trigger a protocol-parameter update lowering `maxBlockBodySize` such that it takes effect exactly at the epoch boundary the node is about to forge into, with a mempool whose cached capacity reflects the *old*, larger limit. Expected: `snapshotTake` at forge time correctly uses the *new*, lower limit (from `tickedLedgerState`), producing a smaller-than-mempool's-cached-capacity block. Ground truth: devnet epoch-boundary protocol-parameter-update scenario, or `ThreadNet` test harness.
- **Existing golden data**: NONE found as a dedicated test; would need a targeted ThreadNet scenario around a parameter-update epoch boundary.

---

## Duplicate detection and `TxId`

### MEM-23: Consensus never dedups by `TxId` — but since Conway the *ledger's* `MEMPOOL` rule rejects a fully-spent resubmission with a dedicated `ConwayMempoolFailure "All inputs are spent…"` (Dijkstra: `AllInputsAreSpent`), and only Shelley–Babbage report a `BadInputsUTxO`-headed list
- **Severity**: REFUTED
- **Verified**: REFUTED by review 2026-09-03
- **Deviation**: n/a — refuted
- **Compatibility class**: CLIENT-CONTRACT
- **Applies to**: Conway and Dijkstra (dedicated error); Shelley through Babbage (generic list). Mainnet is in Conway, so the original claim is false on the network that matters.
- **Behaviour**: The claim this finding was written to make — *"a resubmitted duplicate is rejected via a generic ledger double-spend error, not a distinct 'already known' error"* — is **false for every era since Conway**. Its consensus half survives; its ledger half does not.
  **What is still true (consensus half).** `doAddTx`/`pureTryAddTx`/`validateNewTransaction` never consult `isTxIds` before attempting validation (`Update.hs:182-318,335-450`; `Common.hs:364-412`); `isTxIds` exists solely to answer `snapshotHasTx`. A resubmission goes through `applyTx` again.
  **What is false (ledger half).** Conway and Dijkstra route `applyTx` — and `reapplyTx` — through the ledger's `"MEMPOOL"` rule, not `"LEDGER"` (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway.hs:57,59`; `cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:86,88`). That rule's *first* check is "is any input still unspent", and it fails with a dedicated constructor carrying a dedicated message:
  ```haskell
  notAllSpent = any (`Map.member` utxo) inputs
  notAllSpent
    ?! ConwayMempoolFailure
      "All inputs are spent. Transaction has probably already been included"
  ```
  `whenFailureFreeDefault ledgerState` then skips the entire LEDGER rule (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:116-126`), so the error a client receives is **exactly one element**: `ConwayApplyTxError (ConwayMempoolFailure "…" :| [])` (CBOR sum tag 7, `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:254`). Dijkstra maps the same text onto its own constructor `AllInputsAreSpent` at CBOR sum tag 3 (`cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Mempool.hs:82,93,122`), alongside `MempoolFailure Text` (tag 2) and `LedgerFailure …` (tag 1).
  A byte-identical resubmission always hits this branch: the mempool's ledger state is post-application (`Common.hs:137-143`), so *all* of the copy's inputs are already consumed. The check is an unlabelled `?!`, hence non-static, hence it runs on **reapply** too — after a block includes tx T, the resync removes T with this same reason in `TraceMempoolRemoveTxs`.
  **Where the original claim does hold**: Shelley through Babbage, which use `"LEDGER"` (`cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra.hs:45`, `…/Mary.hs:51`, `…/Babbage.hs:67`, `…/Alonzo.hs:95`; `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:342`) — and even there with a precision the original missed: the UTXO rule *accumulates* failures, so the error is a **list** headed by `BadInputsUTxO` and also containing `ValueNotConservedUTxO` (consumed value is 0 once the inputs are gone, `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:390,393`), not a lone `BadInputsUTxO`.
  A **partial** duplicate — a re-signed tx sharing only some inputs with a mempool tx — still has an unspent input, so `notAllSpent` holds, the MEMPOOL rule falls through to LEDGER, and Conway too yields the `BadInputsUTxO`-headed list.
- **Naive-implementation trap**: The trap **inverts**. The original text warned against adding a `TxId` fast path because it would invent an error upstream does not have. Since Conway, upstream *does* have that error — so a port that adds a `TxId` fast path must emit exactly `ConwayMempoolFailure "All inputs are spent. Transaction has probably already been included"` (Dijkstra: `AllInputsAreSpent`), as a **one-element** list with every other check suppressed, and must **not** emit it for a partial duplicate. A port that instead lets a Conway duplicate fall through to `BadInputsUTxO` is the one that now diverges.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:116-126` (quoted above), `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway.hs:57`, `cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:86`, `cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Mempool.hs:79-82,121-122`. The consensus half is `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:116-122` (field doc):
```haskell
  , isTxIds :: !(Set (GenTxId blk))
  -- ^ The cached IDs of transactions currently in the mempool.
  -- This allows one to more quickly lookup transactions by ID from a
  -- 'MempoolSnapshot' (see 'snapshotHasTx').
```
- **Consequence if wrong**: A wallet that pattern-matches Conway duplicate submissions against `BadInputsUTxO` never fires; one that matches `ConwayMempoolFailure` against a port emitting `BadInputsUTxO` never fires either. Both directions are client breakage, and both are what the original wording would have produced.
- **Test vector**: An era matrix, not a single case.

  | era | resubmission | expect |
  |---|---|---|
  | Conway | byte-identical | `ConwayApplyTxError [ConwayMempoolFailure "All inputs are spent. Transaction has probably already been included"]` — exactly one element |
  | Dijkstra | byte-identical | `DijkstraApplyTxError [AllInputsAreSpent]` |
  | Conway | shares 1 of 2 inputs with a mempool tx | list headed by `ConwayUtxowFailure (UtxoFailure (BadInputsUTxO {…}))`, also carrying `ValueNotConservedUTxO` |
  | Babbage | byte-identical | list headed by `BadInputsUTxO`, also carrying `ValueNotConservedUTxO` |

  Rows 1 and 3 together are what discriminate the MEMPOOL rule from the LEDGER rule. Ground truth: `cardano-cli transaction submit` the same signed tx twice against a Conway devnet and capture the CBOR.
- **Existing golden data**: NONE found as a literal wire vector (would need to be captured from a live node).
### MEM-24: The P2P inbound TxSubmission path *does* pre-filter already-known txs via `mempoolHasTx`, before calling `addTx` — asymmetric with the local-client path (MEM-23)
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — a peer cannot observe whether Bean re-validated a transaction it already held, so the P2P pre-filter is an efficiency choice, and omitting it is a real amplification cost rather than a divergence.
- **Compatibility class**: POLICY (re-classed from "CLIENT-CONTRACT / POLICY" by review 2026-09-03: a peer cannot observe whether the receiver re-validated a transaction it already held. It is an efficiency choice, not a contract.)
- **Applies to**: all eras
- **Behaviour**: `getMempoolReader`'s `mempoolGetSnapshot` exposes `mempoolHasTx = snapshotHasTx` to the (out-of-repo, `ouroboros-network`) TxSubmission inbound logic, which uses it to avoid re-requesting/re-validating txs the node already holds from peers. The enforcing sites are now verified, in `ouroboros-network` at `4b3ab76` read from the nix store: `ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2/State.hs:1409` skips the request when `mempoolHasTx`, `:1095` drops an already-held tx that arrived anyway, and V1 does the same at `ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V1.hs:365-368`. So the "no dedup" observation in MEM-23 applies specifically to the **local client** path (`localTxSubmissionServer`) — the **remote peer** path has dedup built in one layer up, before `addTx` is ever called for an already-known tx.
- **Naive-implementation trap**: Implementing dedup uniformly (e.g. inside the mempool's own `addTx`, applying to both callers) or omitting it entirely from the P2P path both diverge from upstream's asymmetric design. Omitting it from P2P entirely is also a real efficiency/DoS concern (redundant re-validation work from many peers all offering the same tx).
- **Evidence**: `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:905-930`
```haskell
getMempoolReader mempool =
  MempoolReader.TxSubmissionMempoolReader
    { mempoolZeroIdx = zeroTicketNo
    , mempoolGetSnapshot = convertSnapshot <$> getSnapshot mempool
    }
 where
  convertSnapshot MempoolSnapshot{ snapshotTxsAfter, snapshotLookupTx, snapshotHasTx } =
    MempoolReader.MempoolSnapshot
      { mempoolTxIdsAfter = ...
      , mempoolLookupTx = snapshotLookupTx
      , mempoolHasTx = snapshotHasTx
      }
```
- **Consequence if wrong**: Missing this dedup at the P2P layer means every peer offering an already-known tx triggers a full mempool `addTx` attempt — wasted validation work, amplified across many peers, a mild DoS amplification vector. (The earlier caveat that the enforcement point could not be verified no longer applies; see the line references above.)
- **Test vector**: Two peers both offer the same novel tx id in quick succession; expected: only one full validation attempt occurs (traced via `TraceMempoolAttemptingAdd`), and the id is not re-requested from the second peer once already held. Ground truth: packet/trace capture on a two-peer local testnet.
- **Existing golden data**: NONE found in this repo (the enforcing logic is in `ouroboros-network`, out of scope).

### MEM-25: `TxId` is computed once at `GenTx`/`Validated` construction time and cached, never recomputed on the hot path
- **Severity**: COSMETIC (re-graded from VALIDITY by review 2026-09-03: performance only, as the finding's own "Consequence" paragraph says)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — caching the id is a performance choice; the only fixed part is that the cached value stays the ledger's own `txIdTx`.
- **Compatibility class**: POLICY (performance) with a CONSENSUS-adjacent correctness requirement (the id must remain the ledger's own `txIdTx`)
- **Applies to**: Shelley-based eras (Byron has its own multi-constructor `TxId`, see evidence)
- **Behaviour**: `data instance GenTx (ShelleyBlock proto era) = ShelleyTx !SL.TxId !(Tx TopTx era)` — the id is stored as the *first* field, computed by `mkShelleyTx tx = ShelleyTx (txIdTx tx) tx` at construction, and `txId (ShelleyTx i _) = ShelleyTxId i` is a pure field projection (`O(1)`, no recomputation/rehash). The same pattern holds for `Validated (GenTx (ShelleyBlock proto era))`.
- **Naive-implementation trap**: Recomputing the tx id (a cryptographic hash over the tx body) on every mempool operation that needs it (ordering, dedup checks, tracing) instead of caching it once — a correctness-neutral but potentially significant performance trap under load, and a hint that any reimplementation's own `GenTx` representation should carry a pre-computed id field mirroring this design.
- **Evidence**: `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:127-140, 204-206, 231-232`
```haskell
data instance GenTx (ShelleyBlock proto era) = ShelleyTx !SL.TxId !(Tx TopTx era)
...
mkShelleyTx tx = ShelleyTx (txIdTx tx) tx
...
instance ShelleyBasedEra era => HasTxId (GenTx (ShelleyBlock proto era)) where
  txId (ShelleyTx i _) = ShelleyTxId i
```
- **Consequence if wrong**: Purely a performance concern if recomputed each time (as long as recomputation is deterministic and correct, chain validity is unaffected); a real bug only arises if the cached id and the ledger's own definition of `txIdTx` for that same serialised tx ever disagree (e.g. across an era-transition re-encoding), which is why `TxId` computation is explicitly delegated to the ledger's own `txIdTx`, not independently reimplemented by consensus.
- **Test vector**: N/A beyond "call the same ledger `txIdTx` function cardano-ledger exposes" — this is a delegation boundary, not novel logic, so the real conformance requirement is on cardano-bean matching cardano-ledger's `txIdTx` (out of this repo's scope).
- **Existing golden data**: NONE (delegates to cardano-ledger).

---

## Local tx submission wire contract

### MEM-26: `SubmitFail` carries the raw, era-specific `ApplyTxErr` verbatim — its CBOR encoding *is* the client contract
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: CLIENT-CONTRACT — the CBOR encoding of the era's `ApplyTxErr` is what every wallet and `cardano-cli` decodes, so a summarised error enum breaks them while Bean stays on the chain.
- **Compatibility class**: CLIENT-CONTRACT
- **Applies to**: all eras
- **Behaviour**: `localTxSubmissionServer`'s handler for `recvMsgSubmitTx` does nothing more than call `addLocalTxs` and forward the result: `MempoolTxAdded _ _ -> SubmitSuccess`, `MempoolTxRejected _ addTxErr -> SubmitFail addTxErr`. There is no error-message summarisation, translation, or stable "error code" layer — `addTxErr :: ApplyTxErr blk` is the era's own ledger predicate-failure type (e.g. `SL.ApplyTxError ConwayEra`, a `NonEmpty` list of Conway UTXOW/UTXO/LEDGER rule failures), sent CBOR-encoded exactly as-is over node-to-client. Any client (cardano-cli, a wallet backend) that wants to present a human-readable rejection reason must decode this exact structure.
- **Naive-implementation trap**: Inventing a simplified/summarised error enum for `SubmitFail` (e.g. `TxTooLarge | BadInputs | ScriptFailed | ...`) — this breaks every client that CBOR-decodes the precise upstream `ApplyTxError`/predicate-failure shape (cardano-cli's own error rendering, wallet backends, block explorers' submission endpoints) even if the reimplementation's *decision* (accept/reject) is correct.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LocalTxSubmission/Server.hs:29-38`
```haskell
      { recvMsgSubmitTx = \tx -> do
          traceWith tracer $ TraceReceivedTx tx
          MkSolo addTxRes <- addLocalTxs mempool (MkSolo tx)
          case addTxRes of
            MempoolTxAdded _tx _diff -> return (SubmitSuccess, server)
            MempoolTxRejected _tx addTxErr -> return (SubmitFail addTxErr, server)
```
- **Consequence if wrong**: Client breakage — any tooling relying on parsing the specific rejection reason (not just success/failure) fails against a reimplementation with a different error type, even for txs it correctly accepts/rejects.
- **Test vector**: Submit a tx with an obviously-too-large declared fee shortfall (or any single well-known Conway UTXOW predicate failure) to both a real `cardano-node` and the reimplementation via `cardano-cli transaction submit`; the CBOR/JSON-rendered error text must match structurally (same predicate-failure constructor and fields), not just "both reject". Ground truth: `cardano-cli`'s local-submission error rendering against a real Conway devnet.
- **Existing golden data**: `ouroboros-consensus-cardano/test/cardano-test/Test/Consensus/Cardano/MiniProtocol/LocalTxSubmission/Server.hs` exists, but it is a **per-era regression runner** (`tests` at `:62-76`), not an error-shape fixture. There are no golden `ApplyTxErr` bytes anywhere in `ouroboros-consensus`; every vector for this finding must be captured from a live node. Note also the exception to "the error is the ledger's, verbatim": the three consensus-side pre-checks construct their own one-element failures — see MEM-39.

---

## Forging: `checkShouldForge`, KES, and block assembly

### MEM-27: `checkShouldForge` always evolves the KES key every slot, *before* checking leadership
- **Severity**: COSMETIC (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: the on-chain output is identical whether the key is evolved every slot or only before signing. A lost slot arises only if an implementation forgets to evolve before signing, and that is MEM-28's territory.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the block on chain is identical whether the KES key is evolved every slot or only before signing, so eager evolution is a forward-secrecy choice; take the lazy route only with an unconditional evolve on the signing path.
- **Compatibility class**: POLICY (re-classed from CONSENSUS by review 2026-09-03: evolving eagerly is a **security** choice — forward secrecy, via `poisonState`/`forgetSignKeyKES` at `ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Ledger/HotKey.hs:359-370` — not a chain rule. Any implementation whose signing evolution equals `period − c0` produces the same block.)
- **Applies to**: TPraos and Praos (all Shelley-based eras)
- **Behaviour**: `checkShouldForge` unconditionally calls `updateForgeState cfg slot tickedChainDepState` first; only if that returns `ForgeStateUpdated info` does it proceed to check `checkIsLeader`. This means the KES hot key is evolved (or found to need evolving, or found expired) on *every* slot the node processes, regardless of whether it turns out to be leader — not lazily only when leadership is confirmed. Under the hard-fork combinator only the *current era's* forging state is updated (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Forging.hs:121-141`); the Praos body of that update is `HotKey.evolve hotKey (slotToPeriod curSlot)` (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Node/Praos.hs:83-85`).
- **Naive-implementation trap**: Only evolving the KES key when leadership is confirmed for a slot (an "only do work when needed" optimisation). This is **valid** — the block is identical either way — but it gives up forward secrecy between leadership slots, and it is only safe if the leadership path itself forces evolution before signing. If you take the lazy option, take it deliberately and make the signing path unconditional.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Block/Forging.hs:192-226`
```haskell
  checkShouldForge BlockForging{..} forgeStateInfoTracer cfg slot tickedChainDepState =
    updateForgeState cfg slot tickedChainDepState >>= \updateInfo ->
      case updateInfo of
        ForgeStateUpdated info -> handleUpdated info
        ForgeStateUpdateFailed err -> return $ ForgeStateUpdateError err
        ForgeStateUpdateSuppressed -> return NotLeader
```
- **Consequence if wrong**: `CannotForgeBecauseKeyIsNotLeader`-style rejection when the key was actually evolvable and should have allowed forging — i.e. spuriously missing a legitimate leadership slot because the KES key wasn't evolved to the right period in time.
- **Test vector**: Node becomes leader for slot S where `S` requires a KES evolution beyond the key's current period; the key's `updateForgeState` must be called (and succeed) for slot S *before* `checkCanForge`/`ShouldForge` is evaluated. Confirm via tracing `TraceForgeStateUpdateError`/`ForgeStateUpdated` ordering relative to `TraceNodeIsLeader`. Ground truth: local devnet with a KES key nearing its evolution boundary, or `HotKey` unit tests.
- **Existing golden data**: `Ouroboros.Consensus.Protocol.Ledger.HotKey`'s own test coverage was not located within the time available in this pass — check `ouroboros-consensus-protocol/test` if present (not confirmed).

### MEM-28: KES period arithmetic is `floor(slot / slotsPerKESPeriod)`; the valid-key check is a half-open interval `[start, end)`
- **Severity**: CONSENSUS-CRITICAL — **kept**, and the only finding in this file that keeps it. The review re-graded 19 other entries down because "my own block is invalid" costs a slot, not a fork; this one is different because its *validation* side decides whether a block produced by **somebody else** is accepted. Disagree about the half-open range and you accept a header the rest of the network rejects, or reject one it accepts. That is a fork.
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the validation half decides whether a header produced by somebody else is accepted, so the flooring division and the half-open `[start, end)` are fixed; only the forging half of the same arithmetic is free.
- **Compatibility class**: CONSENSUS
- **Applies to**: TPraos and Praos
- **Behaviour**: The wall-clock KES period for a slot is computed as integer (floor) division: `KESPeriod (unSlotNo curSlot `div` praosSlotsPerKESPeriod)`. A key is usable in a given period iff `kesStartPeriod <= period < kesEndPeriod` (upper bound *exclusive* — code comment explicitly cites the spec: `c0 <= kesPeriod s < c0 + MaxKESEvo`). If the wallclock period is `< kesStartPeriod`, forging is refused with `PraosCannotForgeKeyNotUsableYet` (not an error — this is the ordinary "key not valid yet" case). If the wallclock period is `>= kesEndPeriod`, that's instead caught earlier, during `updateForgeState`/`evolveKey`, which poisons the key and returns `UpdateFailed (KESCouldNotEvolve ...)`.
  **Both sides were read back independently, and they agree.** The forging side computes `kesEndPeriod = start + maxKESEvolutions` (`HotKey.hs:259-266`), `kesStatus` uses `cur >= hi → AfterKESEnd` (`HotKey.hs:116-118`), `evolveKey` poisons the key and returns `UpdateFailed (KESCouldNotEvolve …)` on `AfterKESEnd` (`HotKey.hs:407-410`) while returning `Updated` *without evolving* on `BeforeKESStart` (`:403-404`), and `praosCheckCanForge` rejects `startPeriod > wallclockPeriod` with `PraosCannotForgeKeyNotUsableYet` (`Praos.hs:702-717`; TPraos is identical plus a VRF-hash check, `ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/TPraos.hs:492-512`). The evolution count used for signing is `kesEvolution = cur − lo` (`HotKey.hs:118,336-343`), which is exactly validation's `t = kp − c0` (`Praos.hs:639`). So the half-open range `[c0, c0 + 62)` on mainnet is enforced identically at both ends of the wire.
  **What the forging side does *not* do is check the operational-certificate counter.** That gap is catalogued separately as MEM-36; do not read this finding as covering it.
- **Naive-implementation trap**: Off-by-one on the boundary — treating the end period as inclusive (`<=`) rather than exclusive (`<`), or rounding instead of flooring the slot/period division. Also: conflating the "before start" and "after end" cases into a single code path — upstream deliberately handles them at two *different* points in the forging pipeline (leadership-check-time vs. key-evolution-time), and they have different outcomes (a refusal that leaves the key intact versus a poisoned key).
- **Evidence**: `ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Ledger/HotKey.hs:104-118` and `ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:697-718`
```haskell
-- Note that the upper bound is exclusive, the spec says:
-- > c0 <= kesPeriod s < c0 + MaxKESEvo
kesStatus KESInfo{kesStartPeriod = lo'@(Absolute.KESPeriod lo), kesEndPeriod = hi'@(Absolute.KESPeriod hi)} cur'@(Absolute.KESPeriod cur)
  | cur < lo = BeforeKESStart cur' lo'
  | cur >= hi = AfterKESEnd cur' hi'
  | otherwise = InKESRange (cur - lo)
```
```haskell
praosCheckCanForge PraosConfig{praosParams} curSlot kesInfo
  | let startPeriod = HotKey.kesStartPeriod kesInfo, startPeriod > wallclockPeriod =
      throwError $ PraosCannotForgeKeyNotUsableYet wallclockPeriod startPeriod
  | otherwise = return ()
 where
  wallclockPeriod = OCert.KESPeriod $ fromIntegral $ unSlotNo curSlot `div` praosSlotsPerKESPeriod praosParams
```
- **Consequence if wrong**: A one-slot- or one-period-wide window where the node either wrongly refuses to forge (false negative — lost slot) or wrongly attempts to forge/sign with an expired key (false positive — produces a block with an invalid/unverifiable KES signature, rejected network-wide as it fails header validation on every other node). This directly gates block *header* validity, hence CONSENSUS-CRITICAL.
- **Test vector**: `slotsPerKESPeriod = 129600` (mainnet-typical order of magnitude — verify exact mainnet value via `cardano-node` config, not hard-coded here); a key with `kesStartPeriod = P`. At slot `S` such that `S div slotsPerKESPeriod == P - 1` (last slot of the period before start): expect `CannotForge (PraosCannotForgeKeyNotUsableYet)`. At `S div slotsPerKESPeriod == P` (first valid slot): expect successful forging. The exact mainnet values are `slotsPerKESPeriod = 129600` and `maxKESEvolutions = 62` (`cardano-node/configuration/cardano/mainnet-shelley-genesis.json:64,66`). Add the forging-side half, with `given: {certificateStartPeriod: 0, maxKESEvolutions: 62}`:

  | case | `evolve` to period | expect |
  |---|---|---|
  | forge-last-valid-period | 61 | `Updated`, `kesEvolution = 61`, header signed with `t = 61` |
  | forge-first-invalid-period | 62 | `UpdateFailed (KESCouldNotEvolve …)`, key poisoned (`HotKey.hs:407-410`), `TraceForgeStateUpdateError`, and **no leadership check at all** (`NodeKernel.hs:660-662`) |
  | forge-before-start | start 10, period 9 | `Updated` **without evolving** (`HotKey.hs:403-404`), then `CannotForge (PraosCannotForgeKeyNotUsableYet 9 10)` (`Praos.hs:706-708`) |

  Ground truth: `HotKey`/`Praos` unit tests, or a devnet with a short `slotsPerKESPeriod` for fast iteration.
- **Existing golden data**: NONE. `ouroboros-consensus-protocol/test` exists (`protocol-test`) but contains no `HotKey`/`kesStatus`/`evolve` test; `conformance/vectors/mempool/MEM-28.json` is the only vector. Correct that file's `appliesTo.note` — the period arithmetic and the half-open range govern **both** sides, but the counter predicates are validation-only (MEM-36).

### MEM-29: When another leader raced us in the same slot, we forge a *sibling* (same block number, same predecessor), never extend the existing same-slot block
- **Severity**: VALIDITY (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: extending a same-slot block gets your own block rejected — a lost slot, not a fork)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — never extending a same-slot non-EBB block is forced by header validation, but forging a sibling rather than skipping the slot is Bean's own choice and both are valid.
- **Compatibility class**: CONSENSUS (the invariant — never extending a same-slot non-EBB block — is forced by header validation, since slots must strictly increase along a chain) / POLICY (forging a *sibling* rather than skipping the slot is a free choice: skipping forfeits a block that could have won the Praos VRF tie-break, but is never invalid)
- **Applies to**: all eras
- **Behaviour**: `mkCurrentBlockContext` compares the current chain tip's slot to the slot we're about to forge for. If they're `EQ` (someone else already got a block into *this* slot before us) and that tip block is **not** an EBB, we forge an alternative block with the *same* `BlockNo` and the tip's *predecessor* as our own predecessor (i.e., a genuine same-height fork/sibling), rather than building on top of the existing same-slot block. If the existing same-slot tip *is* an EBB, we do build on top of it (EBBs share their predecessor's block number by convention, so this isn't really "the same slot" in the ordinary sense).
- **Naive-implementation trap**: Assuming "if there's already a block at the current slot, just build on top of it like any other tip" — this would silently create a chain with two blocks at the same slot in direct succession, which no other node would consider valid under Ouroboros's one-block-per-slot-per-branch model; upstream explicitly avoids this by forking instead.
- **Evidence**: `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:851-891`
```haskell
  c' :> hdr -> case blockSlot hdr `compare` currentSlot of
    LT -> Right $ blockContextFromPrevHeader hdr
    GT -> Left $ TraceBlockFromFuture currentSlot (blockSlot hdr)
    EQ ->
      Right $
        if isJust (headerIsEBB hdr)
          then blockContextFromPrevHeader hdr
          else BlockContext (blockNo hdr) $ castPoint $ AF.headPoint c'
```
- **Consequence if wrong**: Forging a block whose header claims a slot already occupied by its own claimed predecessor (or a `BlockNo` inconsistent with the fork it's building on) → invalid header, rejected by the network, and a wasted slot for a scenario (multiple leaders per slot) that is a *normal*, expected occurrence under Ouroboros, not a rare edge case.
- **Test vector**: Two ThreadNet nodes both elected leader for the same slot; the second to attempt local block-context construction (after having already seen the first's block adopted) must produce exactly `BlockContext { bcBlockNo = blockNo tip, bcPrevPoint = headPoint (fragment without tip) }` (`NodeKernel.hs:891`), traced as `TraceBlockContext currentSlot (blockNo tip) prevPoint`. Two more cases make the finding checkable: (a) **EBB** — the tip is an EBB at `currentSlot`, so `bcBlockNo = succ (blockNo tip)` and `bcPrevPoint = headerPoint tip` (`:885-888`, `:815-821`); (b) **empty fragment** — the anchor slot equals `currentSlot`, so `TraceSlotIsImmutable` and no block at all (`:846-850`). Ground truth: `ouroboros-consensus-diffusion`'s ThreadNet test suite (ties/multi-leader scenarios are a standard part of it).
- **Existing golden data**: `ouroboros-consensus-diffusion/src/unstable-diffusion-testlib/Test/ThreadNet/Network.hs` (ThreadNet harness, generically capable of generating multi-leader-per-slot scenarios; not confirmed to contain a dedicated test for this exact function in this pass).

### MEM-30: A chain tip already in the *future* relative to the slot we're forging for causes an unconditional refusal to forge
- **Severity**: COSMETIC (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: this is a refusal to forge. Nothing is produced, so nothing can be wrong.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — a refusal to forge produces nothing, so nothing can diverge; the direction that is not free is inventing the recovery path upstream considered and declined.
- **Compatibility class**: POLICY (re-classed from CONSENSUS by review 2026-09-03: refusing is the conservative option, and the source itself records that forging anyway was considered — `NodeKernel.hs:868-879`. A block built on the future tip's predecessor with a smaller slot would be perfectly valid.)
- **Applies to**: all eras
- **Behaviour**: If the chain tip's slot is *greater than* `currentSlot` (`GT` case in `mkCurrentBlockContext`), the node does not attempt any fallback (e.g. building on the tip's predecessor) — it simply traces `TraceBlockFromFuture` and gives up on forging for this slot entirely (`exitEarly`). The code's own comment notes this should not normally happen (ChainDB should not contain future blocks) except via a misconfigured clock leaving stale future blocks in the VolatileDB across a restart, or a benign race where slots advanced between reading `currentSlot` and querying the tip under heavy load.
- **Naive-implementation trap**: Implementing a "fall back to building on the tip's parent" recovery path here — upstream deliberately does *not* do this (see the `TODO` comment acknowledging the idea was considered and rejected pending further design work on slot-number and EBB handling), so matching upstream means matching its conservative refusal, not inventing a smarter recovery.
- **Evidence**: `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:856-880`
```haskell
    -- The block at the tip of our chain has a slot that lies in the
    -- future. ... At the moment, we simply don't produce a block if this
    -- happens.
    ...
    GT -> Left $ TraceBlockFromFuture currentSlot (blockSlot hdr)
```
- **Consequence if wrong**: A reimplementation that tries to "recover" by forging anyway (e.g. against the future tip's predecessor) could construct an internally inconsistent chain state or a block whose declared predecessor/slot ordering is wrong, especially interacting badly with EBB slot-number conventions upstream flags as unresolved even in its own design.
- **Test vector**: Seed a VolatileDB (or ThreadNet node) with a block whose slot is ahead of the node's current wall-clock slot (e.g. via clock skew at startup); attempt to forge. Expected: `TraceBlockFromFuture` traced, no block produced, node waits for the next slot. Ground truth: the design document `docs/website/contents/references/miscellaneous/handling_blocks_from_the_future.md`. **The path quoted in the source comment at `NodeKernel.hs:860` — `docs/website/contents/for-developers/HandlingBlocksFromTheFuture.md` — does not exist; the comment is stale.** Use the path above.
- **Existing golden data**: NONE found as a runnable test; the design document `docs/website/contents/references/miscellaneous/handling_blocks_from_the_future.md` is the closest artefact, and it does exist (verified 2026-09-03).

### MEM-31: A self-forged block later found invalid on adoption causes *every* tx it contained to be force-removed from the mempool, unconditionally
- **Severity**: INTEROP (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: without this recovery the operator loses slots repeatedly; the chain is unaffected)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — bulk removal after a self-forged invalid block is a recovery heuristic, and any scheme that stops the node re-forging the same block is conformant.
- **Compatibility class**: POLICY. The catalogue's own summary table used to list this finding under CONSENSUS, contradicting this bullet; the review caught that and the table below is now consistent. This is a recovery heuristic, not a rule.
- **Applies to**: all eras
- **Behaviour**: After `ChainDB.addBlockAsync` processes a just-forged block, if it was **not** adopted (`mbCurTip /= SuccesfullyAddedBlock ...`) and it is specifically flagged **invalid** (not just "not adopted because a better chain arrived"), the node calls `removeTxsEvenIfValid mempool` on the `txId`s of *every* tx that was included in that block — even txs that, individually, might still be perfectly valid. This is a blunt, conservative recovery: "we don't know exactly which tx (or which interaction between txs) caused the mismatch between what the mempool thought was valid and what the ledger actually rejected, so throw all of them out rather than risk repeating the same invalid block."
- **Naive-implementation trap**: A more "surgical" recovery — e.g. binary-searching for the single offending tx, or simply re-syncing the mempool and trusting the next sync to sort it out — diverges from upstream's unconditional bulk-removal, and (per MEM-17/MEM-18) matters for exactly reproducing subsequent mempool/block-forging behaviour after such an event. Note also this is the scenario MEM-17's `isRemovalCounter` staleness check exists to protect against races with.
- **Evidence**: `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:760-783`
```haskell
      when (mbCurTip /= SuccesfullyAddedBlock (blockPoint newBlock)) $ do
        isInvalid <- ...
        case isInvalid of
          Nothing -> trace blockForging $ TraceDidntAdoptBlock currentSlot newBlock
          Just reason -> do
            trace blockForging $ TraceForgedInvalidBlock currentSlot newBlock reason
            -- ... Remove all the transactions in that block, otherwise we'll
            -- run the risk of forging the same invalid block again. This
            -- means that we'll throw away some good transactions in the
            -- process.
            whenJust (NE.nonEmpty (map (txId . txForgetValidated) txs)) (lift . removeTxsEvenIfValid mempool)
        exitEarly
```
- **Consequence if wrong**: Without this, a node whose safety-margin/estimation logic (MEM-10/MEM-11) has a latent bug could repeatedly attempt to forge the *same* invalid block every time it's re-elected leader with an unchanged mempool, losing every such slot indefinitely instead of self-correcting after the first failure.
- **Test vector**: Engineer a forced block-body-size miscalculation (or any deterministic mempool/ledger validation mismatch) so that a forged block is guaranteed invalid on adoption; confirm all of that block's txs are absent from the mempool's next `getSnapshot` immediately after, even ones that in isolation are still valid against the current tip. Ground truth: fault-injection on a local devnet, or targeted unit test around `NodeKernel`'s forging loop (would require test doubles for `ChainDB`).
- **Existing golden data**: NONE found as a dedicated test in this pass.

---

## Hard-fork combinator boundary behaviour

### MEM-32: A tx from the wrong era is rejected at the mempool/HFC layer (`HardForkApplyTxErrWrongEra`), before any era-specific ledger rule runs
- **Severity**: INTEROP (re-graded from CONSENSUS-CRITICAL by review 2026-09-03: the transaction can never enter a block in *any* implementation, because the block-body decoder is era-specific. Only the error a client receives can differ.)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: CLIENT-CONTRACT — `HardForkApplyTxErrWrongEra` is the error a client decodes for an era-mismatched submission, and where in the pipeline the rejection happens is part of that identity.
- **Compatibility class**: CLIENT-CONTRACT (re-classed from CONSENSUS by review 2026-09-03, for the same reason: what varies is `HardForkApplyTxErrWrongEra` versus a decode error or an era ledger failure — a client-visible difference, not a chain-data one)
- **Applies to**: all eras, specifically the composed `CardanoBlock`/HardForkBlock instance
- **Behaviour**: `applyHelper` (shared by `applyTx`/`reapplyTx` for the `HardForkBlock`) first calls `matchTx (unwrapTx tx) hardForkState`; if the tx's era tag doesn't match the ledger state's currently-active era, it fails immediately with `HardForkApplyTxErrWrongEra mismatch` — a mempool/HFC-level error distinct from any era's own `SL.ApplyTxError`. Only on a match does it proceed to run the era-specific `applyTx`/ledger rules.
  Why the rejection lands there and not earlier: on an era mismatch `txMeasurePhase1`/`txMeasurePhase2` return `Measure.zero` (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Mempool.hs:359-360,399-400`, commented "safe b/c the tx will be found invalid"), so a wrong-era tx sails through the capacity gate consuming nothing and is caught in `applyTx` at `:464-465`. A port that instead rejects at the capacity gate reports the wrong error at the wrong altitude.
- **Naive-implementation trap**: Routing every tx straight into "whatever era the ledger state currently is" and letting era-specific decoding/CBOR-tag mismatches surface as a generic decode failure, rather than as this specific, structured `WrongEra` mempool error — again a client-contract/wire-format precision issue (MEM-26 applies here too: this error type is also what ends up inside `SubmitFail`).
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Mempool.hs:464-465`
```haskell
    case matchTx (unwrapTx tx) hardForkState of
      Left mismatch -> throwError $ HardForkApplyTxErrWrongEra mismatch
      Right matched -> ...
```
- **Consequence if wrong**: Client breakage (wrong error shape returned for an era-mismatched submission, e.g. a pre-Conway-formatted tx submitted after the Conway hard fork) and a subtly different rejection point relative to upstream (before vs. after attempting era-specific validation), which could matter for tooling that inspects *when*/*how* a tx was rejected.
- **Test vector**: Submit an Alonzo-era-formatted tx to a node whose ledger state has already transitioned to Babbage. Expected: `SubmitFail (HardForkApplyTxErrWrongEra ...)`, not a Babbage-era ledger predicate failure. Ground truth: construct such a tx against a devnet just past a hard-fork boundary (or a `ThreadNet`/HFC-combinator unit test using two dummy eras, e.g. `Test.Consensus.HardFork.Combinator.{A,B}`, already present in this repo's test suite).
- **Existing golden data**: `ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/HardFork/Combinator/A.hs` and `.../B.hs` (dummy-era HFC test infrastructure, directly reusable for this scenario; not independently exercised for this exact case in this pass).

---

## Naming/documentation drift

### MEM-33: `TxSizeInBytes` no longer exists in this codebase's source — the abstraction is `TxMeasure`/`ByteSize32`/`TxMeasurePhase{1,2}Metrics`
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — a renamed abstraction is a documentation hazard with no runtime behaviour to inherit or to change.
- **Compatibility class**: POLICY (documentation hazard only)
- **Applies to**: current `ouroboros-consensus` (post multi-dimensional-measure refactor)
- **Behaviour**: A repo-wide search for `TxSizeInBytes` returns **zero hits in source** — but not zero hits overall: five remain in `ouroboros-consensus/CHANGELOG.md:389-393`, the entries recording the rename. Those changelog lines are the trail, not a live symbol. Older design docs and onboarding material using that name describe a pre-refactor single-byte-count model; the current, correct target types are `Ouroboros.Consensus.Ledger.SupportsMempool.TxMeasure`/`ByteSize32`/`TxMeasurePhase1Metrics`/`TxMeasurePhase2Metrics` (see MEM-07).
- **Naive-implementation trap**: Searching this codebase (or writing cardano-bean code) against the name `TxSizeInBytes` from older documentation and concluding the concept has been removed/doesn't apply, rather than recognising it has been renamed and restructured into a multi-dimensional type.
- **Evidence**: `rg -n "TxSizeInBytes"` across the whole repo → five hits, all in `ouroboros-consensus/CHANGELOG.md:389-393`; zero in any `.hs` file. Positive replacement evidence: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ledger/SupportsMempool.hs:316-343`.
- **Consequence if wrong**: Wasted implementation effort or a mistaken belief that per-tx sizing is unimportant/unused; no runtime consequence by itself.
- **Test vector**: N/A (documentation-hygiene finding).
- **Existing golden data**: N/A.

### MEM-34: Byron's block-size safety margin is a single constant subtracted from the whole block, and Byron has *no* per-tx in-block addend at all — the `+2` belongs to the wire size
- **Severity**: COSMETIC (re-graded from VALIDITY by review 2026-09-03: these constants feed only `computeMempoolCapacity` and the forging loop, and Byron block production is dead on mainnet — this is dead code)
- **Verified**: CORRECTED by review 2026-09-03 — the `+2` is on the wire size, not the in-block size, and Byron's constants never reach block validation
- **Deviation**: MAY-HARDEN — these constants feed only mempool capacity and Byron block production, neither of which is live; validating historical Byron blocks never consults them, so Bean need not implement them at all.
- **Compatibility class**: POLICY (re-classed from CONSENSUS by review 2026-09-03: `blockCapacityTxMeasure` is consumed only by `computeMempoolCapacity` (`Capacity.hs:65`) and the forging loop (`NodeKernel.hs:707`). **Validating a historical Byron block never touches it.** The first draft's claim that a from-scratch implementation replaying Byron history "must still get this right" was wrong: replay does not use these numbers.)
- **Applies to**: Byron era only, and only for mempool capacity and block production — neither of which is live on mainnet
- **Behaviour**: Byron's `blockCapacityTxMeasure` is `getMaxBlockSize cvs − byronBlockEncodingOverhead`, where `byronBlockEncodingOverhead = 650 + 12 + 1024 = 1686` bytes — 650 for the header, 12 for body framing (`1+2+1+1+1+2+1+1+2`), 1024 as the safety margin (`ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Serialisation.hs:136-156`).
  `txMeasurePhase1` is the **raw `mempoolPayloadRecoverBytes` length with no addend at all** (`ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Mempool.hs:168-185`). Byron therefore has *no* per-tx in-block overhead, which is a sharper contrast with Shelley's `perTxOverhead = 4` than the first draft of this finding drew.
  The `+2` for the `AMempoolPayload ByteString` `EncCBOR` envelope is real, but it lives in **`txWireSize`** (`Mempool.hs:149-156`) — the advertised wire figure, not the in-block figure. The first draft put it in the wrong place. Compare MEM-09, which draws the same wire-versus-in-block distinction for Shelley.
- **Naive-implementation trap**: Two. (a) Assuming the Shelley-derived constants (1024 / 4) apply to Byron — Byron's block margin is 1686 and its per-tx addend is zero. (b) Applying the `+2` to Byron's in-block measure, which is what a reader of this finding's first draft would have done. And note the framing trap the draft itself set: **do not implement any of this for historical Byron replay.** Replaying Byron blocks does not consult these numbers; they matter only if you intend to *produce* Byron blocks, which nothing does.
- **Evidence**: `ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Mempool.hs:150-190`
```haskell
  blockCapacityTxMeasure _cfg st =
    TxMeasure
      (IgnoringOverflow $ ByteSize32 $ CC.getMaxBlockSize cvs - byronBlockEncodingOverhead)
      TrivialTxMeasurePhase2
   where cvs = tickedByronLedgerState st
  txMeasurePhase1 _cfg st tx =
    if txszNat > maxTxSize then throwError err
    else pure $ IgnoringOverflow $ ByteSize32 $ fromIntegral txsz
   where
    txsz = Strict.length $ CC.mempoolPayloadRecoverBytes $ toMempoolPayload tx
```
The exact application point of the `+2` was located by the review: it is in `txWireSize`, `ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Mempool.hs:149-156` — **not** in `txMeasurePhase1` above, which as the snippet shows adds nothing.
- **Consequence if wrong**: None for chain validity, in either direction. These numbers are never consulted when validating a block, historical Byron blocks included, and no node produces Byron blocks. Getting them wrong changes only how full a Byron mempool would get, on a network where that cannot happen.
- **Test vector**: Not worth building one. If you want to pin the constants anyway, assert `byronBlockEncodingOverhead == 1686` and that `txMeasurePhase1` returns exactly `Strict.length (mempoolPayloadRecoverBytes …)` while `txWireSize` returns that plus 2. Do **not** frame it as a Byron replay test; replay does not exercise this code.
- **Existing golden data**: NONE, and none is needed. The earlier suggestion to validate this against real Byron mainnet chain data was based on the mistaken belief that block validation consults these constants; it does not.

---

## Behaviours the first pass missed

Added 2026-09-03 from the review's gap analysis, written from the opened source. MEM-35 is the most
consequential thing in this file after the ticking slot, and the first pass did not mention it at all.

### MEM-35: Transactions from remote peers have their `isValid` flag forced to `True`, and a phase-2 failure is then *re-admitted* with `isValid = False` so the block can take the collateral
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: CLIENT-CONTRACT — the remote/local `isValid` rewrite decides which transactions Bean admits and forges, and whether a local client is warned before its collateral burns; no block is invalid either way, but rejecting instead of rectifying propagates a strictly smaller set than the network.
- **Compatibility class**: CLIENT-CONTRACT — this asymmetry is the entire reason `WhetherToIntervene` exists, and it is what separates a wallet's experience from a peer's. MEM-14 presents `WhetherToIntervene` as a timeout detail; that is the small half of it.
- **Applies to**: Alonzo through Dijkstra (every era with a phase-2 validity flag)
- **Behaviour**: `applyAlonzoBasedTx` does not validate the transaction it was given. It first rewrites the flag according to who sent it:
  - **`DoNotIntervene`** — a remote peer (`Update.hs:126-129`, `NodeKernel.hs:940-945`) — the tx is validated as `tx & Core.isValidTxL .~ IsValid True`, **whatever the sender claimed**.
  - **`Intervene`** — a local client — the tx keeps its flag.

  If the ledger then answers with that era's `ValidationTagMismatch` (recognised by `isIncorrectClaimedFlag`, `Eras.hs:290-300`), the handler does not reject. It re-applies the same transaction with `isValid = False` and **admits it** (`Eras.hs:253-286`). The comment says why: *"This either lets the ledger punish the script author for sending a bad script or else prevents our peer's buggy script validator from preventing inclusion of a valid script."* So a phase-2-failing transaction from a peer enters the mempool, is forged into a block, and its **collateral is taken**. Only a local client gets the rejection.
- **Naive-implementation trap**: Validating the transaction as submitted, and rejecting it when the claimed `isValid` disagrees with what the scripts actually do. That is the obvious reading of "validate the transaction", and it is wrong twice over: it drops transactions upstream propagates and forges, and it silently declines to collect collateral the chain expects to be collected. The rewrite is **not** symmetric — do not apply it to local clients, whose whole reason for using `Intervene` is to be told their transaction is broken before it costs them collateral.
- **Evidence**: `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Eras.hs:253-286`
```haskell
  intervenedTx = case wti of
    DoNotIntervene -> tx & Core.isValidTxL .~ Alonzo.IsValid True
    Intervene -> tx

  handler e = case (wti, e) of
    (DoNotIntervene, err)
      | isIncorrectClaimedFlag (Proxy @era) err ->
          -- rectify the flag and include the transaction
          defaultApplyShelleyBasedTx globals ledgerEnv mempoolState wti
            (tx & Core.isValidTxL .~ Alonzo.IsValid False)
    _ -> throwError e
```
- **Consequence if wrong**: A port that rejects instead of rectifying propagates a strictly smaller transaction set than the network, and forges blocks that omit collateral-consuming transactions every other node includes. A port that rectifies for *local* clients too silently burns a wallet's collateral on a transaction the wallet asked it to check first.
- **Test vector**: One transaction whose scripts fail phase 2, submitted twice with the same bytes and a claimed `isValid = True`. As a **remote peer** (`DoNotIntervene`): admitted, present in `getSnapshot`, and forged into the next block with `isValid = False` and its collateral consumed. As a **local client** (`Intervene`): `SubmitFail` carrying the era's `ValidationTagMismatch`. Then invert the claim (`isValid = False` on a transaction whose scripts *succeed*) and check the remote path admits it with the flag corrected to `True`. Ground truth: a Conway devnet with a deliberately failing Plutus script, submitted once over node-to-node and once over node-to-client.
- **Existing golden data**: NONE. `isIncorrectClaimedFlag` has a per-era instance (`Eras.hs:290-300` onward) that a port must mirror era by era.

### MEM-36: The forging side never checks the operational-certificate counter — a stale or over-incremented counter is discovered only when validators reject the block
- **Severity**: VALIDITY (re-graded from COSMETIC on 2026-09-03. Omitting the check, as the Haskell does, is free: forging a doomed block and refusing to forge cost the same slot. But the two implementation errors are not symmetric — a check that is too strict, demanding `n == m` where `n == m+1` is legal, refuses slots that would have succeeded. A block the node was entitled to forge and did not is a validity failure, not a cosmetic one.)
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — omitting the pre-forge counter check costs the same slot either way, so adding it is free — but only with the predicate exactly `m <= n <= m+1`, since a stricter one refuses slots that would have succeeded.
- **Compatibility class**: POLICY
- **Applies to**: TPraos and Praos
- **Behaviour**: `praosCheckCanForge` checks the KES **start period** and nothing else (`ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:702-717`); `tpraosCheckCanForge` is the same plus a VRF-hash check (`ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/TPraos.hs:492-505`). Neither consults the operational-certificate counter, and neither consults the stake distribution. `cardano-node`'s startup check verifies only that the certificate's hot-key hash matches the KES key it was given (`cardano-node/src/Cardano/Node/Protocol/Shelley.hs:214-225`). The counter predicate `m <= n <= m+1` exists **only on the validation side** (`Praos.hs:648-653`), so a node with a stale or over-incremented certificate forges happily and learns of the problem when every other node rejects the header.
- **Naive-implementation trap**: Adding the pre-forge counter check, which looks like an obvious improvement. It changes nothing on chain — the block was going to be rejected anyway — but it makes the node **refuse** slots that upstream would forge and lose, which shows up in operator dashboards as a different failure with a different name, and it risks refusing slots that would have *succeeded*: `n = m+1` is legal, so a check that demands `n == m` is too strict. If you add it, get the predicate exactly right and trace it distinctly.
- **Evidence**: `ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:700-717`
```haskell
praosCheckCanForge PraosConfig{praosParams} curSlot kesInfo
  | let startPeriod = HotKey.kesStartPeriod kesInfo
  , startPeriod > wallclockPeriod =
      throwError $ PraosCannotForgeKeyNotUsableYet wallclockPeriod startPeriod
  | otherwise = return ()
```
- **Consequence if wrong**: None for the chain. For an operator, the difference between `TraceForgedInvalidBlock … CounterOverIncrementedOCERT` and a silent `CannotForge` is the difference between diagnosing the problem in a minute and not knowing it exists. MEM-28 covers the period arithmetic, which *is* consensus-critical; this is the part of the certificate the forging side ignores.
- **Test vector**: Ledger counter 5, operational certificate counter 7. Expected: **forging proceeds** — no check at `Praos.hs:702-717` fires — and the block is rejected by validators with `CounterOverIncrementedOCERT 5 7`. This case belongs in `conformance/vectors/mempool/MEM-28.json` as `forge-counter-not-checked`, alongside the note that that file's period arithmetic governs both sides while the counter predicates are validation-only.
- **Existing golden data**: NONE.

### MEM-37: Forging is refused outright when the wall-clock slot is past the ledger-view forecast horizon
- **Severity**: COSMETIC (a refusal to forge produces nothing)
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — refusing to forge past the forecast horizon produces nothing; the three distinct traces are operator diagnostics, and collapsing them costs legibility only.
- **Compatibility class**: POLICY
- **Applies to**: all eras
- **Behaviour**: Before anything else, the forging loop needs a ledger view for `currentSlot`. `forecastFor (ledgerViewForecastAt …) currentSlot` fails with `OutsideForecastRange` once `currentSlot >= maxFor` — for Shelley the horizon is derived from the stability window `3k/f` (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/SupportsProtocol.hs:51-63`, `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:178-181`) — and the loop exits with `TraceNoLedgerView` (`NodeKernel.hs:613-631`). Two sibling refusals live in the same loop: `TraceSlotIsImmutable` when the volatile fragment is empty and its anchor is not older than `currentSlot` (`NodeKernel.hs:846-850`), and `TraceNoLedgerState` when the forker cannot be opened (`:602-605`). **A node recovering from a long outage does not forge until it has caught up**, by design — the source comment says it could produce a block from the ticked state but "we probably don't /want/ to".
- **Naive-implementation trap**: Treating a missing ledger view as an error to work around — extrapolating the last known view, or forging from the ticked state as the comment says is technically possible. Upstream deliberately declines. A port that forges here produces blocks on a chain it knows is stale, and its operator loses the signal that the node is behind.
- **Evidence**: `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:613-631`, tracer documentation at `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/Tracers.hs:349-356`
```haskell
              Left err -> do
                -- There are so many empty slots between the tip of our chain and the
                -- current slot that we cannot get an ledger view anymore ...
                -- However, we probably don't /want/ to produce a block in this case
                trace blockForging $ TraceNoLedgerView currentSlot err
                exitEarly
```
- **Consequence if wrong**: Liveness and operations, not validity. The three traces are the node's way of saying *why* it is not forging; a port that collapses them into one, or into silence, is much harder to operate.
- **Test vector**: Stop a forging node for longer than `3k/f = 129600` slots of chain time and restart it with its old database. Expected: `TraceNoLedgerView` on every leadership slot until the node has caught up, and no block produced. Ground truth: a devnet with a small `k` so the horizon is reachable in minutes.
- **Existing golden data**: NONE.

### MEM-38: Conway and Dijkstra have mempool-only ledger checks that never apply to blocks
- **Severity**: VALIDITY (a transaction upstream refuses is accepted, or the reverse)
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: CLIENT-CONTRACT — the `MEMPOOL` rule's own checks decide what a submitter is told rather than what any block contains, and the unelected-committee half is gated on `pvMajor < 11`, so the gate must be implemented with it.
- **Compatibility class**: CLIENT-CONTRACT
- **Applies to**: Conway and Dijkstra, at protocol major versions below 11
- **Behaviour**: The `"MEMPOOL"` rule Conway and Dijkstra route `applyTx` and `reapplyTx` through (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway.hs:57,59`) is not merely a wrapper around `"LEDGER"`. It carries checks of its own that **no block is ever subject to**. Two exist today: the fully-spent-inputs check (MEM-23), and a rejection of votes cast by unelected committee members, gated on `hardforkConwayDisallowUnelectedCommitteeFromVoting protVer` and therefore live only while `pvMajor < 11` (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:127-140`). The in-source comment says the check "can completely be removed once mainnet switches to protocol version 11, since the same check has been implemented in the GOV rule".
- **Naive-implementation trap**: Wiring `applyTx` straight to the `LEDGER` rule, which is what Shelley through Babbage do and what the ledger specification describes. A port that does this accepts transactions upstream refuses — and the divergence is protocol-version-gated, so it appears and then disappears as mainnet crosses major 11.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:126-143`
```haskell
  whenFailureFreeDefault ledgerState $ do
    let protVer = ledgerEnv ^. Shelley.ledgerPpL . ppProtocolVersionL
    unless (hardforkConwayDisallowUnelectedCommitteeFromVoting protVer) $
      -- This check can completely be removed once mainnet switches to protocol
      -- version 11, since the same check has been implemented in the GOV rule.
      let addPrefix = ("Unelected committee members are not allowed to cast votes: " <>)
       in failOnNonEmpty (unelectedCommitteeVoters …) (ConwayMempoolFailure . addPrefix . …)
```
- **Consequence if wrong**: A wallet submitting such a vote gets `SubmitSuccess` from the port and `SubmitFail` from cardano-node — and the transaction then sits in the port's mempool being offered to peers that will not take it.
- **Test vector**: Conway at `pvMajor = 10`, a transaction carrying a `VotingProcedure` from a credential that is not an elected committee member. Expected: `SubmitFail (ConwayApplyTxError [ConwayMempoolFailure "Unelected committee members are not allowed to cast votes: …"])`. The *same transaction inside a block* at the same protocol version must be **accepted** — that pair is what discriminates a mempool-only rule from a ledger rule. At `pvMajor >= 11` the mempool check is off and the GOV rule takes over.
- **Existing golden data**: NONE in `ouroboros-consensus`; the rule itself is the reference.

### MEM-39: Three rejections are built by *consensus*, not the ledger, and arrive as one-element failure lists
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: CLIENT-CONTRACT — these three failures are the one place MEM-26's rule does not hold: consensus builds them itself as one-element lists, and a client matching on the list shape sees a different message otherwise.
- **Compatibility class**: CLIENT-CONTRACT
- **Applies to**: all Shelley-based eras (per check, as noted)
- **Behaviour**: MEM-26 says `SubmitFail` carries the ledger's own `ApplyTxErr` verbatim. For three checks that is not true, because the ledger never runs: `txMeasurePhase1`/`txMeasurePhase2` reject an over-limit transaction *before* validation and construct the failure themselves, per era —
  - `MaxTxSizeUTxO` for the byte dimension (`ouroboros-consensus-cardano/.../Mempool.hs:407-503`),
  - `ExUnitsTooBigUTxO` for the execution-unit dimensions, Alonzo onward (`:601-664`),
  - `ConwayTxRefScriptsSizeTooBig` / `DijkstraTxRefScriptsSizeTooBig` for reference-script bytes (`:714-749`).

  Had the ledger run, it would have returned an **accumulated list** of every predicate the transaction failed. Consensus returns exactly one element. A client therefore sees a structurally different error for these three than for anything else.
- **Naive-implementation trap**: Letting the ledger produce these failures — the natural design, since the ledger has the same rules. The decision is right, the error shape is wrong: a wallet receiving `[MaxTxSizeUTxO, ValueNotConservedUTxO, …]` where upstream sends `[MaxTxSizeUTxO]` is looking at a different message.
- **Evidence**: `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:407-503` (size), `:601-664` (ex-units), `:714-749` (ref scripts). Compare MEM-26's claim and MEM-08, which explains why the pre-check exists at all: to avoid paying for validation.
- **Consequence if wrong**: Client breakage of exactly the kind MEM-26 warns about, in the one place MEM-26's own rule does not hold.
- **Test vector**: One transaction that violates **two** rules at once — over `maxTxSize` *and* with unbalanced value. Expected from upstream: a one-element `[MaxTxSizeUTxO …]`, because consensus short-circuits before the ledger sees it. A port that runs the ledger first returns both failures. Repeat for ex-units and for Conway reference scripts.
- **Existing golden data**: NONE; no golden `ApplyTxErr` bytes exist anywhere in `ouroboros-consensus`.

### MEM-40: The forging thread places no bound on the cumulative validation time it puts in a block, despite a doc comment implying one
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — the forging thread genuinely has no time bound and the Haddock describes an intent the code does not implement; bounding it only under-fills Bean's own blocks and changes no verdict.
- **Compatibility class**: POLICY
- **Applies to**: all eras
- **Behaviour**: `implSnapshotTake` passes `InfiniteDiffTimeMeasure` as the time limit (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:648-653`), so a forged block may carry the whole mempool's accumulated validation-time budget. The Haddock for `mempoolTimeoutCapacity` speaks of *"the forging thread's limit for how much of this component it will put into a block"* (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/API.hs:296-298`) — **there is no such limit.** The comment describes an intent, not the code.
- **Naive-implementation trap**: Implementing the limit the comment describes. A port that bounds block validation time picks a *different, smaller* set of transactions than upstream for the same mempool, for a reason nothing in the code justifies. Read `Common.hs:648-653`, not `API.hs:296-298`.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:648-653`
```haskell
  implSnapshotTake limit =
    (map (prj . TxSeq.txTicketTx) (TxSeq.toList x), TxSeq.toSize x)
   where
    (x, _y) = TxSeq.splitAfterTxSize txs $ MkTxMeasureWithDiffTime limit InfiniteDiffTimeMeasure
```
- **Consequence if wrong**: A systematically under-filled block relative to upstream whenever the mempool holds slow-to-validate transactions. Not invalid; just different, and hard to trace back to a doc comment.
- **Test vector**: Fill the mempool with transactions whose cumulative validation time far exceeds `mempoolTimeoutCapacity`, then forge. Expected: `snapshotTake` is bounded by the `TxMeasure` dimensions **only**; the block contains every transaction that fits by bytes and ex-units, regardless of accumulated validation time.
- **Existing golden data**: NONE.

### MEM-41: Per-block reference-script accounting changes at protocol major 11 — block-start UTxO below, threaded UTxO at and above
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY on 2026-09-07. The earlier grade rested on this being a forging concern — an invalid block of Bean's own, costing a slot. It is not: `validateBodyRefScriptsSizeTooBig` is a `Rule (EraRule "BBODY") 'Transition`, called at `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:323`, so it validates *every* block Bean receives. An implementation that keeps the block-start-UTxO branch at `pvMajor >= 11` under-counts and accepts a block the network rejects. Same behaviour as SCR-56, which was re-graded for the same reason; the two are one finding seen from the forging and validating sides.)
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — `totalRefScriptSizeInBlock` is the BBODY rule applied to *every* block, not only the one Bean forges, so keeping the block-start-UTxO branch at `pvMajor >= 11` under-counts and accepts a block the network rejects.
- **Compatibility class**: CONSENSUS (block assembly: this is a BBODY rule, and getting it wrong forges an invalid block)
- **Applies to**: Conway and Dijkstra, split at `pvMajor` 10 versus 11
- **Behaviour**: `totalRefScriptSizeInBlock` has two branches. For `pvMajor <= 10` it sums each transaction's `txNonDistinctRefScriptsSize` against the **block-start UTxO** for every transaction. For `pvMajor >= 11` it **threads the UTxO through the block**, folding each transaction's outputs (or its collateral outputs, when phase 2 failed) into the map before measuring the next transaction (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:366-379`). The mempool measures each transaction against the *running mempool state* (`Update.hs:340-344` → `ouroboros-consensus-cardano/.../Mempool.hs:717-718`), which matches the `>= 11` semantics and over-counts — safely — under 10.
- **Naive-implementation trap**: Implementing one branch. A port that measures against the block-start UTxO under `pvMajor >= 11` **under-counts**, because it misses reference scripts created earlier in the same block and referenced later, and can therefore assemble a block the BBODY rule rejects with `BodyRefScriptsSizeTooBig`. The opposite mistake — threading under `pvMajor <= 10` — is merely conservative.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:366-379`
```haskell
totalRefScriptSizeInBlock protVer txs (UTxO utxo)
  | pvMajor protVer <= natVersion @10 =
      getSum $ foldMap' (Monoid.Sum . txNonDistinctRefScriptsSize (UTxO utxo)) txs
  | otherwise =
      snd $ F.foldl' accum (utxo, 0) txs
```
- **Consequence if wrong**: An invalid block of your own under `pvMajor >= 11` — a lost slot — whenever a block contains a transaction that publishes a reference script and a later transaction that uses it.
- **Test vector**: Two transactions in one block: T1 creates an output carrying a reference script of `s` bytes; T2 spends nothing of T1's but names that output as a reference input. Under `pvMajor = 11` the block total is `2s` if both are measured with the threaded UTxO (T1 contributes `s` from its own inputs' scripts only if it has any — construct so that T1 contributes 0 and T2 contributes `s`); under `pvMajor = 10` T2 contributes 0, because T1's output does not exist in the block-start UTxO. Size `s` so that the two answers straddle the per-block limit. Ground truth: the rule itself, plus a Conway devnet at each protocol version.
- **Existing golden data**: NONE located in `ouroboros-consensus`; `cardano-ledger`'s own BBODY tests are the place to look.

### MEM-42: `removeTxsEvenIfValid` reapplies the survivors against the *post-mempool* non-UTxO state, at the cached slot
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — the base state a forced removal reapplies onto is node-local and self-corrects at the next sync; nothing reaches the chain.
- **Compatibility class**: POLICY
- **Applies to**: all eras
- **Behaviour**: The base state the survivors are reapplied onto is `isLedgerState is` with `withLedgerTables` applied to `emptyLedgerTables` (`Update.hs:489-490`; see the snippet below) — that is, the ledger **after** every mempool transaction has been applied (deposits, certificate state, governance state all included), with only the UTxO tables emptied and re-read from the forker — and the slot is the cached `isSlotNo`, not a fresh one. So a survivor whose validity depends on non-UTxO state that a *removed* transaction had touched can be kept where a from-tip reapplication would drop it. The next tip-change sync corrects it. This shape predates the double-buffering commit (the parent commit has it at `Update.hs:466-488`).
- **Naive-implementation trap**: Rebuilding the mempool from the tip on a forced removal, which is the obvious and arguably more correct thing to do. It gives a different — smaller — surviving set than upstream in exactly the cases where a removed transaction had non-UTxO effects. Since forced removal is triggered by the invalid-block purge (MEM-31), the divergence lands precisely when the node is already in a strange state.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:484-493`
```haskell
      RevalidateTxsResult is' removed <-
        revalidateTxsFor frkr capacityOverride cfg
          (isSlotNo is)
          (isLedgerState is `withLedgerTables` emptyLedgerTables)
          (isLastTicketNo is) newGen toKeep
```
- **Consequence if wrong**: A transiently different mempool after a forced removal, self-correcting at the next block. Nothing reaches the chain.
- **Test vector**: Register a stake credential in T1 and use it in T2; force-remove T1 with `removeTxsEvenIfValid`. Expected: T2 **survives** the removal (the certificate state it depends on is still in the base state) and is dropped only at the next tip-change sync.
- **Existing golden data**: NONE.

### MEM-43: `isCapacity` is computed from the post-reapply state, contradicting the invariant its own Haddock states
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — the two states are indistinguishable on any Cardano network, since protocol parameters cannot change within a block; record which one Bean reads rather than silently "fixing" the mismatch.
- **Compatibility class**: POLICY
- **Applies to**: all eras
- **Behaviour**: The Haddock on `isCapacity` says it is the result of `computeMempoolCapacity` on "the current chain's `TickedLedgerState`", and adds explicitly: *"NOTE: this does not correspond to `isLedgerState`, which is the `TickedLedgerState` /after/ applying the transactions in the Mempool… We don't want the Mempool's capacity to depend on its contents."* (`Common.hs:158-171`). The code does the opposite: `isCapacity = computeMempoolCapacity cfg st' capacityOverride` where `st'` is the state **after** the delta (`Common.hs:510`). This predates the double-buffering commit (parent commit, `Common.hs:439`).
  It is harmless for Cardano, because protocol parameters cannot change within a block, so the two states always yield the same capacity. It is recorded here so that nobody "fixes" the mismatch by changing whichever of the two they read first.
- **Naive-implementation trap**: Reading the Haddock and implementing what it says — or reading the code and rewriting the Haddock. Both are defensible; doing either **silently** is not. If your port computes capacity from the pre-transaction state, note that you have chosen the documented behaviour over the implemented one, and that for Cardano they coincide.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:510` against the Haddock at `:158-171`
```haskell
        , isCapacity = computeMempoolCapacity cfg st' capacityOverride
```
- **Consequence if wrong**: None on any Cardano network. On a hypothetical ledger where a transaction can change `maxBlockBodySize` within a block, the mempool's capacity would depend on its own contents — which is the thing the Haddock says must not happen.
- **Test vector**: N/A for Cardano; the two states are indistinguishable here. Record the discrepancy, do not test it.
- **Existing golden data**: N/A.

### MEM-44: What a peer actually receives is the hard-fork envelope on top of the era's `txWireSize` — plus 2 bytes, or 3 above era index 23
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the hard-fork envelope is part of the size a peer checks, so the era-index test (2 bytes at index ≤ 23, 3 above) is fixed, not the constant 2.
- **Compatibility class**: INTEROP (the receiver checks the advertised size, fuzzily — see NET-30 in `13-network-mini-protocols.md`)
- **Applies to**: `CardanoBlock` / any `HardForkBlock`, i.e. every real deployment
- **Behaviour**: MEM-09 describes the Shelley-era `txWireSize`. That is not the number on the wire. For a `HardForkBlock` the advertised size is the era's own `txWireSize` **plus the era-tag envelope**: 2 bytes when the era index is at most 23, 3 above that (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Mempool.hs:312-324`). The source notes the envelope is an upper bound when the HFC is disabled. Cardano has nine eras today, so the constant is 2 — but a port that hard-codes 2 rather than the index test will be wrong at era 25.
- **Naive-implementation trap**: Advertising the era's bare `txWireSize`, which is what MEM-09 alone would lead you to do. Every advertised size is then 2 bytes short of upstream's.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Mempool.hs:312-324`
```haskell
          -- HFC overhead
          -- note that HFC might be disabled, then this gives an upperbound.
          overhead
            | nsToIndex tx' <= 23 = 2
            | otherwise = 3
       in (+ overhead) . hcollapse . hcmap proxySingle (K . txWireSize) $ tx'
```
- **Consequence if wrong**: A systematic 2-byte under-report of every transaction's size to every peer. The receiver's check tolerates ±32 (NET-30), so nothing breaks immediately — which is what makes this worth pinning: the error is invisible until it is combined with something else.
- **Test vector**: The MEM-09 table, plus one `CardanoBlock` row: a Conway transaction with `sizeTxF = 23` has `wireSizeTxF = 24`, era `txWireSize = 28`, and an **advertised** size of `30`. Ground truth: a TxSubmission wire trace from a real node.
- **Existing golden data**: NONE.

---

## Summary of what's genuinely CONSENSUS (must match to stay chain-compatible) vs CLIENT-CONTRACT vs POLICY

Rebuilt 2026-09-03 from the reviewed classes. The previous version of this table listed MEM-31 under
CONSENSUS while MEM-31's own bullet said POLICY; the review caught the contradiction. Where a finding
splits, it appears under the class of the part that binds.

- **CONSENSUS (must match or your own/others' blocks are rejected)**: MEM-03 (the requirement, not the mechanism), MEM-07 (the per-block BBODY limits), MEM-08 (both limits are ledger rules), MEM-21 (the dependency-order requirement, not the FIFO policy), MEM-22 (the requirement), MEM-28, MEM-29 (the strictly-increasing-slot invariant), MEM-41.
- **CLIENT-CONTRACT (must match for wallets/cardano-cli to work correctly)**: MEM-13 (the Conway error shape only), MEM-14, MEM-23, MEM-26, MEM-32, MEM-35, MEM-38, MEM-39.
- **POLICY (free choice; upstream's is one reasonable design, not a requirement)**: MEM-01, MEM-02, MEM-04, MEM-05, MEM-06, MEM-09 (the in-block figure), MEM-10, MEM-11, MEM-12 (the mechanism), MEM-15, MEM-16, MEM-17, MEM-18, MEM-19, MEM-20, MEM-24, MEM-25, MEM-27, MEM-30, MEM-31, MEM-33, MEM-34, MEM-36, MEM-37, MEM-40, MEM-42, MEM-43.
- **INTEROP (a wire figure a peer checks)**: MEM-09 (the wire figure), MEM-44.

Two entries are POLICY only in the sense that you may choose your own design — not that you may skip
the problem. MEM-12's timeout mechanism is a free choice whose *absence* reopens a mainnet DoS vector
that was exploited in June 2024 and November 2025. MEM-35 is classed CLIENT-CONTRACT for its
local/remote asymmetry, but omitting the rectify-and-admit half changes which transactions your node
propagates and forges.
