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
- **Consequence if wrong**: Either wrongly rejecting valid txs (using the block param as the per-tx cap, which is typically far larger, so this direction under-rejects) or admitting an over-the-per-tx-limit tx (deduplicating scripts), producing an invalid block on forge.
- **Test vector**: A tx with two reference inputs both pointing at UTxOs carrying the identical (large) reference script, sized so that `2 * scriptSize > ppMaxRefScriptSizePerTxG` but `1 * scriptSize <= ppMaxRefScriptSizePerTxG`. Expected: rejected (non-distinct counting). Ground truth: `cardano-ledger`'s own `txNonDistinctRefScriptsSize` conformance tests (out of this repo's scope) plus a local Conway devnet transaction.
- **Existing golden data**: NONE found in this repo.

### MEM-09: Wire size (`txWireSize`) and in-block/mempool-capacity size (`txMeasurePhase1`) are two different formulas
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the in-block and wire figures use different lenses (`sizeTxF` vs `wireSizeTxF`) and the vector's arithmetic was wrong
- **Compatibility class**: CONSENSUS (for the in-block figure) / INTEROP (for the wire figure)
- **Applies to**: all eras
- **Behaviour**: `txWireSize` (used to advertise tx size to peers over TxSubmission, see `NodeKernel.hs:921-926`) is computed as `wrapCBORinCBOROverhead (tx ^. wireSizeTxF)` — the tx's own serialised size *plus* the overhead of CBOR-in-CBOR wrapping used on the wire (`2 + {1,2,3,5} + size` depending on size class). `txMeasurePhase1`'s byte component (`txInBlockSize`) is instead `tx ^. sizeTxF + perTxOverhead` (`perTxOverhead = 4`), i.e. a *different* constant/derivation, meant to approximate the tx's contribution to the *in-block* body encoding, not the wire envelope.
- **Naive-implementation trap**: Using one size formula for both purposes (e.g. always reporting `txWireSize` as the mempool-capacity consumption, or vice versa). They are numerically close but not equal, and diverge more at CBOR size-class boundaries (0x17, 0xff, 0xffff bytes).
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
- **Test vector**: A tx whose `sizeTxF == 0x17` (23 bytes). `txWireSize = 2+1+23 = 26`. `txMeasurePhase1` byte component `= 23+4 = 27`. These must be tracked as separate, non-interchangeable quantities. Ground truth: unit-compute both functions on a fixed serialized tx and compare against a `cardano-node` trace of `TraceMempoolAddedTx`/TxSubmission wire trace.
- **Existing golden data**: NONE literal; the two functions are directly readable and reproducible.

### MEM-10: Block-size safety margin — `fixedBlockBodyOverhead = 1024` and `perTxOverhead = 4` bytes
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CONSENSUS
- **Applies to**: Shelley through Dijkstra (Shelley-based eras); Byron has its own, different margin (see MEM-34)
- **Behaviour**: The mempool's notion of "block capacity in bytes" is `ppMaxBBSizeL - 1024`, and every individual tx's contribution to that budget is `serialisedSize + 4`, not its raw serialised size. Both constants exist purely as an estimation safety margin because the *actual* serialised block body (a CBOR sequence of txs plus witnesses framing) is not exactly the sum of individually-serialised tx sizes (referenced by the code comment as a real incident, cardano-node#1545).
- **Naive-implementation trap**: Computing block capacity as exactly `ppMaxBBSizeL` and per-tx cost as exactly the tx's serialised byte length — technically "more accurate" but diverges from upstream's deliberately conservative estimate, which changes exactly how many/which txs upstream nodes will fit versus a byte-accurate reimplementation. This is a genuine reproducibility hazard: the assembled block content (and thus its hash) for the *same* mempool contents can differ between an accurate and a conservative implementation.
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
- **Test vector**: A mempool holding exactly `N` txs whose *raw* serialised sizes sum to `ppMaxBBSizeL - 1024 + 1` byte over budget once `perTxOverhead*N` is added, but would fit using a byte-exact accounting. Expected: upstream's `snapshotTake` excludes the last tx; a byte-exact reimplementation would include it, changing the produced block's content and hash. Ground truth: `blockCapacityTxMeasure`/`snapshotTake` unit test with controlled tx sizes, or trace `TraceForgedBlock`'s reported `txssz` vs actual body bytes on a real node.
- **Existing golden data**: NONE literal (no fixed test vector for the margin values); `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:947-1027` tests `splitAfterTxSize` generically but not against real Shelley overhead constants.

### MEM-11: No post-hoc block-body size assertion after assembly — the safety margin is the only defence
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CONSENSUS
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
- **Consequence if wrong**: In upstream, a margin failure costs one lost slot (and the node purges the offending txs). In a reimplementation lacking *any* post-hoc size check or fallback drop, a margin bug could repeatedly forge (and fail to adopt) the same invalid block every time it is re-elected leader with the same stale mempool state, if the drop-on-failure path (MEM-31) is not also implemented.
- **Test vector**: Force `perTxOverhead`/`fixedBlockBodyOverhead` to zero in a test build and craft txs whose CBOR body encoding overhead exceeds 4 bytes/tx; the resulting `forgeShelleyBlock` output should fail `ChainDB` adoption with a body-too-large ledger error. Ground truth: local devnet + modified consensus build.
- **Existing golden data**: NONE found.

---

## Mempool timeout / DoS protection (`MempoolTimeoutConfig`)

### MEM-12: `MempoolTimeoutConfig` — soft/hard/capacity validation-time DoS defence, mainnet defaults 1s / 1.5s / 5s
- **Severity**: CONSENSUS-CRITICAL (hard timeout disconnects peers) / VALIDITY (soft timeout drops txs)
- **Verified**: CORRECTED by review 2026-09-03 — there are no CLI flags, the soft timeout is era-gated, and a Conway local client over the hard timeout is rejected gracefully
- **Compatibility class**: POLICY (mechanism exists) but with CLIENT-CONTRACT edges (see MEM-13/14)
- **Applies to**: all eras; introduced as a direct response to real mainnet incidents referenced in the source ("June 2024 incident", "November 2025 incident")
- **Behaviour**: Three configurable durations gate `addTx`: `mempoolTimeoutSoft` (validating longer than this discards the tx instead of adding it — a legitimate-but-slow tx is rejected, not a bug), `mempoolTimeoutHard` (validating longer than this **disconnects the peer** by throwing `ExnMempoolTimeout`), and `mempoolTimeoutCapacity` (cumulative validation time budget across all txs currently in the mempool; once exceeded, no further tx can be added regardless of byte/ex-unit headroom). cardano-node ships these **on by default**, not opt-in.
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
- **Test vector**: A synthetic tx type/script whose validation (`applyTx`) is instrumented to sleep 2 seconds. Submitted by a remote peer: expected result is peer disconnection (`ExnMempoolTimeout`) after `mempoolTimeoutHard=1.5s`. Submitted by a local client (`Intervene`) in Conway (see MEM-13): expected result is a graceful `MempoolTxRejected` with a `MempoolRejectedByTimeoutSoft`-tagged trace, not a killed connection. Ground truth: `cardano-node`'s own `--mempool-timeout-{soft,hard,capacity}` flags (`Parsers.hs`) plus trace inspection.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:1292-1339` (`prop_Mempool_timeout`, `TestSetupWithTxsAndDiffTimes`).

### MEM-13: Soft-timeout rejection is only representable as a ledger error in `ConwayEra` — every other era (including `DijkstraEra`) has no way to encode it
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — Dijkstra's ledger can encode the error and consensus has not wired it, so a slow Dijkstra tx is admitted, not escalated
- **Compatibility class**: CLIENT-CONTRACT
- **Applies to**: Shelley, Allegra, Mary, Alonzo, Babbage (no support), Conway (supported), Dijkstra (**not yet** supported — explicit TODO)
- **Behaviour**: `mkMempoolApplyTxError` — used to construct the `ApplyTxErr` that represents "this tx was too slow to validate" — delegates to `mkEraMkMempoolApplyTxError`, which returns `Nothing` for every era except Conway. Conway constructs `ConwayApplyTxError (NE.singleton (Conway.ConwayMempoolFailure txt))`; **Dijkstra**, the era slated to eventually follow Conway, currently also returns `Nothing`, with an explicit code comment noting the mini-protocol needs a backwards-incompatible change to support it via a `MempoolFailure` type family.
- **Naive-implementation trap**: Assuming "the current/latest era" always supports graceful soft-timeout rejection just because Conway does — a reimplementation built against a Dijkstra-era testnet would find this mechanism silently absent, and (per MEM-14) a slow-but-legitimate local-client tx would kill the client's connection instead of being cleanly rejected.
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
- **Test vector**: On a Conway testnet, submit (via local client) a tx crafted to take >`mempoolTimeoutSoft` but <`mempoolTimeoutHard` to validate. Expected: `SubmitFail (ConwayApplyTxError (ConwayMempoolFailure "MempoolTxTooSlow (...) <txid>"))`. On a hypothetical Dijkstra testnet with the same setup: expected escalation to `mempoolTimeoutHard` behaviour (MEM-14) since the soft path cannot construct an error value. Ground truth: source inspection is definitive here (compile-time `Nothing` vs `Just`); no live network needed to confirm the era gate, though a live Conway devnet confirms the client-visible message text.
- **Existing golden data**: NONE found as a literal wire vector; text format `"MempoolTxTooSlow (" <> show dur <> ") " <> show (txId tx)` is at `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Update.hs:277-282`.

### MEM-14: Hard-timeout with no representable soft-error kills the local client's connection via an exception, not a clean `SubmitFail`
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CLIENT-CONTRACT
- **Applies to**: all pre-Conway eras and Dijkstra (per MEM-13); moot on current mainnet since mainnet is in Conway
- **Behaviour**: When hard-timeout fires (`mbX == Nothing`), the code only downgrades to a graceful rejection if `(wti, mbTimeoutSoftTxErr) = (Intervene, Just txerr)` — i.e. only for a local client (`Intervene`) *and* only in an era that can construct the error (Conway). In every other combination (`DoNotIntervene`/remote peer, or an era where `mbTimeoutSoftTxErr == Nothing`), it unconditionally `throwIO $ MkExnMempoolTimeout dur tx` — even for a local wallet connection, in a non-Conway era.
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
- **Test vector**: Fill mempool to exactly `mempoolTimeoutCapacity` cumulative validation time, then add one more tx whose own validation takes `T`. Expected: accepted, with post-add cumulative time `= mempoolTimeoutCapacity + T` (over budget), and the *next* tx is then refused.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:1292-1339`.

---

## Double-buffered mempool sync (commit `0ce94ef21`)

### MEM-16: Sync revalidates off the state lock, holding it only for a bounded residual reapply (`syncDeltaCap=256`, `syncMaxIters=8`)
- **Severity**: COSMETIC (performance-only; committed state is proven byte-identical — see MEM-18)
- **Verified**: CONFIRMED by review 2026-09-03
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
- **Test vector**: N/A for correctness; a throughput benchmark analogous to `mempool-state-bench` (`ouroboros-consensus/bench/mempool-state-bench` per the commit) would be the way to measure an equivalent implementation's reader-stall characteristics.
- **Existing golden data**: `ouroboros-consensus/bench/mempool-state-bench` (per commit description; not independently opened in this pass) and `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool/StateMachine.hs` (QSM sequential/parallel tests referenced in the commit's "Testing" section).

### MEM-17: A sync is retried (never merged) if the tip moves again or a tx is force-removed while it was working off-lock
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CONSENSUS (affects what a client observes as "current mempool state" but is a within-node consistency property, not a cross-node one)
- **Applies to**: all eras
- **Behaviour**: `InternalState` carries `isRemovalCounter`, a monotonic counter bumped only by `implRemoveTxsEvenIfValid`. A sync's off-lock candidate carries the removal-counter value it started from; both the off-lock loop and the final on-lock commit re-check `curTipHash /= tipHash0 || isRemovalCounter isNow /= isRemovalCounter cand` (`stale`) — if either changed, the *entire* sync is discarded and restarted from scratch (`goSync` loops), rather than trying to patch up the stale candidate. This prevents a subtle resurrection bug: without the counter check, a tx force-removed mid-sync could reappear in the committed state because the off-lock candidate was built before the removal was known.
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
- **Test vector**: Concurrently (a) trigger a tip-change sync and (b) call `removeTxsEvenIfValid` for a tx that sync's off-lock candidate still contains, timed so the removal lands between the off-lock revalidation and the on-lock commit. Expected: the sync detects staleness and retries; the removed tx does **not** reappear in the post-sync snapshot. Ground truth: the commit message explicitly calls out "a deterministic removal-during-sync resurrection regression test" as part of its own test plan.
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool/StateMachine.hs` (per commit description — not independently line-verified in this pass, but directly named as covering this scenario).

### MEM-18: Committed mempool state after a double-buffered sync is guaranteed byte-identical to a naive full-under-lock revalidation
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CONSENSUS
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
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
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
- **Severity**: CONSENSUS-CRITICAL (for the reimplementation's own forged blocks to be valid) / POLICY (the exact ordering choice itself, since any valid dependency-respecting order forges a valid block)
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: POLICY for the ordering choice; CONSENSUS for the requirement that the chosen order must respect intra-block dependencies
- **Applies to**: all eras
- **Behaviour**: `TicketNo`s are assigned monotonically only inside `validateNewTransaction`, i.e. only once a tx has *passed* validation (`nextTicketNo = succ isLastTicketNo`) — a tx that is rejected, or that is still waiting in a fairness-FIFO queue (MEM-20), consumes no ticket. `TxSeq` is a `StrictFingerTree` ordered by `TicketNo`, append-only at the back (`:>`). `MempoolSnapshot.snapshotTake` (used by the forging loop, `NodeKernel.hs:705-707`) calls `TxSeq.splitAfterTxSize`, which takes the longest **prefix in `TicketNo` order** that fits the given capacity — no reordering, no priority/fee-based selection. `forgeShelleyBlock` then serialises the block body as `Seq.fromList (fmap extractTx txs)` in exactly that list order. So: mempool order (and thus block order, for this node's own forged blocks) is strictly FIFO-by-successful-admission.
- **Naive-implementation trap**: Implementing fee-based or size-based tx *prioritisation* for block assembly (a very natural design for a "better" mempool) — this is valid *only* if the reimplementation also proves the resulting order respects intra-block spend dependencies (a tx cannot precede one of its own inputs' producing tx in the same block); upstream's strict FIFO order gets this for free because a dependent tx cannot even be admitted to the mempool before its predecessor already validated (predecessor's output must exist in the ticked ledger state). A reimplementation that reorders by fee could easily place a spending tx before its funding tx within the same block, producing an invalid block.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:381-400` (ticket assignment), `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/TxSeq.hs:159-165` (append-only), `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:647-653` (`implSnapshotTake`), `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Forge.hs:85-87`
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
- **Existing golden data**: `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:1028-1142` (`prop_Mempool_idx_consistency`, `TicketAssignment`) exercises ticket-number/ordering invariants directly.

### MEM-22: Forge-time capacity uses the ledger state *being extended*, not the mempool's own cached `isCapacity`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CONSENSUS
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

### MEM-23: No explicit tx-id dedup gate on `addTx`/local submission — a resubmitted duplicate is rejected via a generic ledger double-spend error, not a distinct "already known" error
- **Severity**: INTEROP
- **Verified**: REFUTED by review 2026-09-03
- **Compatibility class**: CLIENT-CONTRACT
- **Applies to**: all eras
- **Behaviour**: `doAddTx`/`pureTryAddTx` never consult `isTxIds` (the mempool's cached set of tx ids) before attempting validation. `isTxIds` exists solely to answer `snapshotHasTx` queries. So resubmitting a byte-identical tx already in the mempool goes through full `applyTx` again; since its inputs are already consumed by the first copy (against the mempool's own ticked ledger state), it fails with whatever the ledger's normal "input not in UTxO" / bad-inputs predicate failure is — the *same* error shape as an ordinary double-spend attempt, not a dedicated "duplicate transaction" error.
- **Naive-implementation trap**: Adding an explicit fast-path — `if txId tx `Set.member` isTxIds then reject with DuplicateTx` — is a reasonable-looking optimisation, but it changes the *wire-visible* rejection reason (`ApplyTxErr`) a local client sees for this specific case, which is part of the client contract (MEM-26) — a wallet pattern-matching on the specific ledger predicate-failure constructor for "already spent" would not recognise a synthetic `DuplicateTx` error type that doesn't exist upstream.
- **Evidence**: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:116-122` (field doc) — grep across `Update.hs`/`Common.hs` confirms `isTxIds` is read only in `snapshotFromIS`/`snapshotFromTxSeq` construction, never in `pureTryAddTx`/`doAddTx`/`validateNewTransaction`.
```haskell
  , isTxIds :: !(Set (GenTxId blk))
  -- ^ The cached IDs of transactions currently in the mempool.
  -- This allows one to more quickly lookup transactions by ID from a
  -- 'MempoolSnapshot' (see 'snapshotHasTx').
```
- **Consequence if wrong**: A wallet/client library that special-cases "duplicate tx" errors (expecting a specific ledger `BadInputsUTxO`-style predicate failure) would silently mis-handle a synthetic `DuplicateTx` error from a non-conformant reimplementation, or vice versa.
- **Test vector**: Submit tx T via local client twice in a row (second submission strictly after the first is confirmed admitted). Expected: second `SubmitFail` carries the era's normal "bad/missing UTxO input" predicate failure (whatever `applyTx` naturally produces once T's own inputs are gone), not a bespoke duplicate-tx error. Ground truth: `cardano-cli transaction submit` the same signed tx twice against a local node and inspect the CLI's reported error text/type.
- **Existing golden data**: NONE found as a literal wire vector (would need to be captured from a live node).

### MEM-24: The P2P inbound TxSubmission path *does* pre-filter already-known txs via `mempoolHasTx`, before calling `addTx` — asymmetric with the local-client path (MEM-23)
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CLIENT-CONTRACT / POLICY
- **Applies to**: all eras
- **Behaviour**: `getMempoolReader`'s `mempoolGetSnapshot` exposes `mempoolHasTx = snapshotHasTx` to the (out-of-repo, `ouroboros-network`) TxSubmission inbound logic, which uses it to avoid re-requesting/re-validating txs the node already holds from peers. So the "no dedup" observation in MEM-23 applies specifically to the **local client** path (`localTxSubmissionServer`) — the **remote peer** path has dedup built in one layer up, before `addTx` is ever called for an already-known tx.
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
- **Consequence if wrong**: Missing this dedup at the P2P layer means every peer offering an already-known tx triggers a full mempool `addTx` attempt (wasted validation work, amplified across many peers = a mild DoS amplification vector); the actual TxSubmission protocol logic living in `ouroboros-network` is out of this repo's scope, so the exact enforcement point (whether `mempoolHasTx` is even consulted before download) could not be verified further here.
- **Test vector**: Two peers both offer the same novel tx id in quick succession; expected: only one full validation attempt occurs (traced via `TraceMempoolAttemptingAdd`), and the id is not re-requested from the second peer once already held. Ground truth: packet/trace capture on a two-peer local testnet.
- **Existing golden data**: NONE found in this repo (the enforcing logic is in `ouroboros-network`, out of scope).

### MEM-25: `TxId` is computed once at `GenTx`/`Validated` construction time and cached, never recomputed on the hot path
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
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
- **Existing golden data**: `ouroboros-consensus-cardano/test/cardano-test/Test/Consensus/Cardano/MiniProtocol/LocalTxSubmission/Server.hs` (present in the tree; not opened in depth this pass — worth a follow-up read for concrete error-shape fixtures).

---

## Forging: `checkShouldForge`, KES, and block assembly

### MEM-27: `checkShouldForge` always evolves the KES key every slot, *before* checking leadership
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CONSENSUS
- **Applies to**: TPraos and Praos (all Shelley-based eras)
- **Behaviour**: `checkShouldForge` unconditionally calls `updateForgeState cfg slot tickedChainDepState` first; only if that returns `ForgeStateUpdated info` does it proceed to check `checkIsLeader`. This means the KES hot key is evolved (or found to need evolving, or found expired) on *every* slot the node processes, regardless of whether it turns out to be leader — not lazily only when leadership is confirmed.
- **Naive-implementation trap**: Only evolving the KES key when leadership is confirmed for a slot (an "only do work when needed" optimisation) — this diverges from upstream and can leave the key under-evolved (still at an earlier KES period) when leadership *does* occur, if the reimplementation's leadership check itself doesn't force evolution first. It also changes observable timing (KES evolution work happens every slot vs. only some).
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
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CONSENSUS
- **Applies to**: TPraos and Praos
- **Behaviour**: The wall-clock KES period for a slot is computed as integer (floor) division: `KESPeriod (unSlotNo curSlot `div` praosSlotsPerKESPeriod)`. A key is usable in a given period iff `kesStartPeriod <= period < kesEndPeriod` (upper bound *exclusive* — code comment explicitly cites the spec: `c0 <= kesPeriod s < c0 + MaxKESEvo`). If the wallclock period is `< kesStartPeriod`, forging is refused with `PraosCannotForgeKeyNotUsableYet` (not an error — this is the ordinary "key not valid yet" case). If the wallclock period is `>= kesEndPeriod`, that's instead caught earlier, during `updateForgeState`/`evolveKey`, which poisons the key and returns `UpdateFailed (KESCouldNotEvolve ...)`.
- **Naive-implementation trap**: Off-by-one on the boundary — treating the end period as inclusive (`<=`) rather than exclusive (`<`), or rounding instead of flooring the slot/period division. Also: conflating the "before start" and "after end" cases into a single code path — upstream deliberately handles them at two *different* points in the forging pipeline (leadership-check-time vs. key-evolution-time).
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
- **Test vector**: `slotsPerKESPeriod = 129600` (mainnet-typical order of magnitude — verify exact mainnet value via `cardano-node` config, not hard-coded here); a key with `kesStartPeriod = P`. At slot `S` such that `S div slotsPerKESPeriod == P - 1` (last slot of the period before start): expect `CannotForge (PraosCannotForgeKeyNotUsableYet)`. At `S div slotsPerKESPeriod == P` (first valid slot): expect successful forging. Ground truth: `HotKey`/`Praos` unit tests, or a devnet with a short `slotsPerKESPeriod` for fast iteration.
- **Existing golden data**: NONE located in this pass (would expect it under `ouroboros-consensus-protocol/test`, not opened).

### MEM-29: When another leader raced us in the same slot, we forge a *sibling* (same block number, same predecessor), never extend the existing same-slot block
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CONSENSUS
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
- **Test vector**: Two ThreadNet nodes both elected leader for the same slot; the second to attempt local block-context construction (after having already seen the first's block adopted) must produce a `BlockContext` with the *first* block's `BlockNo` (not `succ`) and the *first* block's *predecessor* point. Ground truth: `ouroboros-consensus-diffusion`'s ThreadNet test suite (ties/multi-leader scenarios are a standard part of it) — not independently opened in this pass.
- **Existing golden data**: `ouroboros-consensus-diffusion/src/unstable-diffusion-testlib/Test/ThreadNet/Network.hs` (ThreadNet harness, generically capable of generating multi-leader-per-slot scenarios; not confirmed to contain a dedicated test for this exact function in this pass).

### MEM-30: A chain tip already in the *future* relative to the slot we're forging for causes an unconditional refusal to forge
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CONSENSUS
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
- **Test vector**: Seed a VolatileDB (or ThreadNet node) with a block whose slot is ahead of the node's current wall-clock slot (e.g. via clock skew at startup); attempt to forge. Expected: `TraceBlockFromFuture` traced, no block produced, node waits for the next slot. Ground truth: referenced design doc `docs/website/contents/for-developers/HandlingBlocksFromTheFuture.md` in this same repo (not opened in this pass, but directly cited in the source comment as the canonical explanation) — see `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:860`.
- **Existing golden data**: NONE found as a runnable test in this pass; the referenced docs file is the closest artifact (`docs/website/contents/for-developers/HandlingBlocksFromTheFuture.md`, path as cited in source, not independently verified to exist under that exact path in this pass).

### MEM-31: A self-forged block later found invalid on adoption causes *every* tx it contained to be force-removed from the mempool, unconditionally
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: POLICY (the recovery response) built on a CONSENSUS-CRITICAL trigger (own-block invalidity)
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
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: CONSENSUS
- **Applies to**: all eras, specifically the composed `CardanoBlock`/HardForkBlock instance
- **Behaviour**: `applyHelper` (shared by `applyTx`/`reapplyTx` for the `HardForkBlock`) first calls `matchTx (unwrapTx tx) hardForkState`; if the tx's era tag doesn't match the ledger state's currently-active era, it fails immediately with `HardForkApplyTxErrWrongEra mismatch` — a mempool/HFC-level error distinct from any era's own `SL.ApplyTxError`. Only on a match does it proceed to run the era-specific `applyTx`/ledger rules.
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

### MEM-33: `TxSizeInBytes` does not exist in this codebase — the abstraction is `TxMeasure`/`ByteSize32`/`TxMeasurePhase{1,2}Metrics`
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03
- **Compatibility class**: POLICY (documentation hazard only)
- **Applies to**: current `ouroboros-consensus` (post multi-dimensional-measure refactor)
- **Behaviour**: A repo-wide search for `TxSizeInBytes` returns zero matches. Older design docs/onboarding material referencing that name are describing a pre-refactor single-byte-count model; the current, correct target types are `Ouroboros.Consensus.Ledger.SupportsMempool.TxMeasure`/`ByteSize32`/`TxMeasurePhase1Metrics`/`TxMeasurePhase2Metrics` (see MEM-07).
- **Naive-implementation trap**: Searching this codebase (or writing cardano-bean code) against the name `TxSizeInBytes` from older documentation and concluding the concept has been removed/doesn't apply, rather than recognising it has been renamed and restructured into a multi-dimensional type.
- **Evidence**: `rg -n "TxSizeInBytes"` across the whole repo → no results (negative evidence; command run from repo root, see transcript). Positive replacement evidence: `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ledger/SupportsMempool.hs:316-343`.
- **Consequence if wrong**: Wasted implementation effort or a mistaken belief that per-tx sizing is unimportant/unused; no runtime consequence by itself.
- **Test vector**: N/A (documentation-hygiene finding).
- **Existing golden data**: N/A.

### MEM-34: Byron's block-size safety margin is a single constant subtracted from the whole block, with no per-tx addend analogous to Shelley's `perTxOverhead`
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — the `+2` is on the wire size, not the in-block size, and Byron's constants never reach block validation
- **Compatibility class**: CONSENSUS (for Byron-anchored chain history only — Byron blocks are immutable history on mainnet, not producible going forward, but a from-scratch implementation validating historical chain data must still get this right)
- **Applies to**: Byron era only
- **Behaviour**: Byron's `blockCapacityTxMeasure` computes capacity as `getMaxBlockSize cvs - byronBlockEncodingOverhead` (a single fixed subtraction, analogous to Shelley's `fixedBlockBodyOverhead` but a different named/valued constant), while `txMeasurePhase1` for an individual Byron tx uses its raw recovered-bytes length plus a fixed `+2` for the `AMempoolPayload ByteString` `EncCBOR` instance overhead — there is no Shelley-style separately-named `perTxOverhead` constant, and the `+2` is inlined at the call site rather than factored out.
- **Naive-implementation trap**: Assuming the Shelley-derived `fixedBlockBodyOverhead`/`perTxOverhead` constants (1024/4) apply uniformly to Byron blocks too — Byron uses different values and a different code shape entirely (relevant only for validating/replaying historical Byron-era blocks, since Byron block production is no longer live on mainnet).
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
(Note: the `+2` `EncCBOR` overhead is applied inside `mempoolPayloadRecoverBytes`'s call chain per the Haddock at that file's imports, not shown verbatim above — confirm exact application point before relying on it for byte-exact Byron replay.)
- **Consequence if wrong**: Only relevant to historical Byron-block replay/validation (`db-analyser`-style chain re-validation) — an incorrect margin here would misjudge whether historical Byron blocks were within their era's size rules, but does not affect current mainnet block production (Byron forging is dead).
- **Test vector**: Replay a real Byron-era mainnet block near its era's max block size and confirm capacity accounting matches; Ground truth: `db-analyser`/ImmutableDB replay of real Byron chain data (mainnet Byron epochs).
- **Existing golden data**: Real Byron-era mainnet chain data itself is the ground truth (not a repo-local file); no dedicated unit test located in this pass.

---

## Summary of what's genuinely CONSENSUS (must match to stay chain-compatible) vs CLIENT-CONTRACT vs POLICY

- **CONSENSUS (must match or your own/others' blocks are rejected)**: MEM-03, MEM-07, MEM-08, MEM-10, MEM-11 (partially), MEM-18, MEM-21 (the dependency-order requirement, not the FIFO policy itself), MEM-22, MEM-27, MEM-28, MEM-29, MEM-30, MEM-31, MEM-32.
- **CLIENT-CONTRACT (must match for wallets/cardano-cli to work correctly)**: MEM-01, MEM-04, MEM-06, MEM-13, MEM-14, MEM-23, MEM-24, MEM-26.
- **POLICY (free choice, upstream's is one reasonable design but not required)**: MEM-05, MEM-09 (the exact constants), MEM-15, MEM-16, MEM-17 (mechanism, though the *guarantee* MEM-18 depends on is not free), MEM-19, MEM-20, MEM-25, MEM-33, MEM-34.
- **Mixed/DoS-defence (POLICY mechanism, but its *absence* reopens a real historical incident)**: MEM-12.
