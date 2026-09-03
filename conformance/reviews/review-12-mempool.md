# Review of catalogue 12 — Mempool and block forging

Reviewed: `conformance/catalogue/12-mempool-forging.md` (MEM-01 … MEM-34) and
`conformance/vectors/mempool/MEM-28.json`.
Method: every cited `file:line` was opened at the stated revisions and the snippet
compared; every claim was followed into the code it depends on (including the
cardano-ledger rules the mempool delegates to); the double-buffered mempool commit
`0ce94ef21` was diffed against its parent where a finding might describe the previous
design; the ouroboros-network tx-submission logic was read from the nix store for
MEM-24.

```
OC = /Users/angerman/Projects/iohk/ouroboros-consensus   (git 0ce94ef21, "High-throughput, double buffered mempool (#2148)")
CL = /Users/angerman/Projects/iohk/cardano-ledger        (git a8202cd7f3)
CN = /Users/angerman/Projects/iohk/cardano-node          (git a38eac60b)
ON = /nix/store/ckmwnn7y82snjy89z7a1xsrd11lrs84q-ouroboros-network-4b3ab76
```

Short paths used below: `Common.hs` = `OC/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs`;
`Update.hs`, `Query.hs`, `Init.hs`, `Capacity.hs`, `API.hs`, `TxSeq.hs` are siblings under `…/Mempool/`;
`NodeKernel.hs` = `OC/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs`;
`ShMempool.hs` = `OC/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs`;
`Eras.hs` = `OC/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Eras.hs`;
`HotKey.hs` = `OC/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Ledger/HotKey.hs`;
`Praos.hs` = `OC/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs`;
`LMempool.hs` = `CL/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs`.

## Verdict summary

| Verdict | Count | IDs |
|---|---|---|
| CONFIRMED | 27 | MEM-01, 02, 03, 04, 05, 06, 07, 10, 11, 14, 15, 16, 17, 18, 19, 20, 21, 22, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33 |
| CORRECTED | 6 | MEM-08 (Conway ref-script limits are constants, not pparams), MEM-09 (wrong size lens; vector arithmetic wrong), MEM-12 (no CLI flags; soft timeout is era-gated; local hard timeout is graceful in Conway), MEM-13 (Dijkstra ledger *can* encode the error; >soft <hard is admitted, not escalated), MEM-34 (`+2` is on the wire size, not the in-block size; not a validation rule) |
| REFUTED | 1 | MEM-23 (on Conway and Dijkstra a duplicate is rejected by a dedicated `ConwayMempoolFailure "All inputs are spent…"` / `AllInputsAreSpent`, not by `BadInputsUTxO`) |
| UNVERIFIABLE | 0 whole findings | the benchmark figures quoted in MEM-16 were not re-run; the exact header-level rejection point for an oversized body (MEM-11) was not opened |
| DUPLICATE | 0 removed, 6 overlap groups | see *Duplicates* |

(MEM-03 is counted CONFIRMED: its mechanism is right, but two framing errors are corrected below and the vector needs the boundary.)

Compatibility classes wrong: **14** (MEM-01, 02, 04, 06, 09, 10, 11, 17, 18, 27, 30, 31, 32, 34), plus refinements to MEM-07, 08, 12/13, 22, 24, 29. The catalogue's own summary table (lines 739-744) contradicts its findings for MEM-31 (listed CONSENSUS; finding says POLICY).

Three most important corrections, in order:

1. **MEM-23 is false on current mainnet.** Conway and Dijkstra `applyTx` run the ledger's
   `MEMPOOL` rule (`CL/eras/conway/impl/src/Cardano/Ledger/Conway.hs:57`,
   `CL/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:86`), whose first check is "is
   any input still unspent" (`CL/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Mempool.hs:116-123`).
   A byte-identical resubmission fails with the single failure
   `ConwayMempoolFailure "All inputs are spent. Transaction has probably already been included"`
   (Dijkstra: constructor `AllInputsAreSpent`, CBOR sum tag 3,
   `CL/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Mempool.hs:82,93,122`), and
   `whenFailureFreeDefault` (line 126) suppresses every other check. The "no dedicated
   duplicate error" claim holds only for Shelley–Babbage.
2. **MEM-13/MEM-12: outside Conway the soft timeout is not enforced at all.** The
   rejection guard at `Update.hs:291-295` requires `Just txerr <- mbTimeoutSoftTxErr`; when
   the era returns `Nothing` (every era but Conway, `Eras.hs:187-233`) a tx that takes
   longer than `mempoolTimeoutSoft` but less than `mempoolTimeoutHard` is **admitted**, not
   escalated to the hard path as the MEM-13 vector states. And the Dijkstra ledger *does*
   have a `MempoolFailure Text` constructor in its `ApplyTxError`
   (`…/Dijkstra/Rules/Mempool.hs:79-82`, `…/Dijkstra.hs:80`); consensus simply has not
   wired it (`Eras.hs:230-233` TODO). This is a live upstream TODO, not a conformance fact.
3. **MEM-09's vector is arithmetically wrong.** `txWireSize` is built on `wireSizeTxF`
   (`ShMempool.hs:525,769,783`; `CL/libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:670-676`),
   `txInBlockSize` on `sizeTxF` (`ShMempool.hs:412`). For Alonzo→Dijkstra `sizeTxF` omits
   the `isValid` flag (`toCBORForSizeComputation`, `encodeListLen 3`,
   `CL/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:432-443`), which the wire encoding
   carries (`toCBORForMempoolSubmission`, `Tx.hs:496-503`). A tx with `sizeTxF = 23` has
   `wireSizeTxF = 24` and `txWireSize = 2 + 2 + 24 = 28`, not 26.

## Compatibility-class audit

The README (`conformance/README.md:48-60`) grades severity by consequence; the same
discipline applies to class: CONSENSUS only if a different choice makes the node
*interpret chain data differently* or *produce a block others reject*; CLIENT-CONTRACT only
if something a wallet, `cardano-cli`, or a peer can observe over a mini-protocol changes;
everything else is POLICY. Mempool contents are node-local; a valid block is valid
regardless of which valid tx subset it carries.

| ID | Catalogue | Correct | Why |
|---|---|---|---|
| MEM-01 | CLIENT-CONTRACT | **POLICY** | Nothing on the wire commits to `tip+1`; upstream marks it `TODO: We should use time here instead` (`Common.hs:350-351`, ouroboros-network#1298). A wallet that relied on it would be relying on a bug: a tx admitted at `tip+1` when the wall clock is at `tip+50` can never land in a block (every future block has slot ≥ wall clock). Matching it buys nothing for clients; a stricter implementation is *more* useful. |
| MEM-02 | CONSENSUS | **POLICY** | Only affects which slot a fresh, block-less chain validates mempool txs against. For every Cardano block type it is 0: HFC delegates to the first era (`OC/…/HardFork/Combinator/Block.hs:241-243`), Byron says 0 (`OC/…/Byron/Ledger/HeaderValidation.hs:40`), the class default is 0 (`OC/…/HeaderValidation.hs:330-331`). No chain data is interpreted differently. |
| MEM-03 | CONSENSUS | CONSENSUS (requirement) / POLICY (mechanism) | The *requirement* — every tx in a forged block must be valid at the block's own slot — is a block-validity rule. `getSnapshotFor` and the throwaway `computeSnapshot` are one way to meet it. |
| MEM-04 | CLIENT-CONTRACT | **POLICY** | Peers can observe the advertised set via TxSubmission, but the protocol tolerates any set; nothing depends on an expired tx still being offered. Same argument as MEM-01. |
| MEM-06 | CLIENT-CONTRACT | **POLICY** | `getCapacity` is not exposed over any mini-protocol and `cardano-node` never calls it (no hit for `getCapacity` under `CN/cardano-node/src`). Purely an internal API shape. |
| MEM-07 | CONSENSUS | CONSENSUS (block assembly) / POLICY (mempool capacity) | The per-block limits are BBODY rules (`WrongBlockBodySizeBBODY`, `TooManyExUnits`, `BodyRefScriptsSizeTooBig`, `CL/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:103-108`); a forged block must respect them. Making the *mempool* multi-dimensional (2× a block, `Capacity.hs:68-69`) is a free choice. |
| MEM-08 | CONSENSUS | CONSENSUS (both limits are ledger rules) | Per-tx: `CL/…/Conway/Rules/Ledger.hs:479-485`; per-block: `…/Conway/Rules/Bbody.hs:351-364`. The consensus-side pre-check merely front-runs the ledger. Correct as CONSENSUS, but for a different reason than stated (see *Corrections*). |
| MEM-09 | CONSENSUS (in-block) / INTEROP (wire) | **POLICY (in-block) / INTEROP (wire)** | `txsz + perTxOverhead` is an *estimate* of block-space consumption, never compared by any other node. The wire figure is a contract because the receiver checks it (fuzzily, ±32 — see review-13 NET-30). |
| MEM-10 | CONSENSUS | **POLICY** | 1024/4 are a safety margin. Any implementation whose real body fits `maxBBSize` produces a valid block. "Same mempool → same block hash" is not a consensus property; two upstream nodes never have the same mempool either. |
| MEM-11 | CONSENSUS | **POLICY** | The finding is the *absence* of a check. Adding a post-assembly assertion is harmless and cannot make a block invalid. |
| MEM-12 | POLICY | POLICY (mechanism) / CLIENT-CONTRACT (Conway error text, MEM-13) | Agrees, with the corrections below. |
| MEM-13 | CLIENT-CONTRACT | CLIENT-CONTRACT for the Conway error shape only | The Conway `ConwayMempoolFailure` text (`"MempoolTxTooSlow (" <> show dur <> ") " <> show txid`, `Update.hs:281`) is what a wallet sees. The Dijkstra behaviour is an upstream TODO (see *Corrections*) and must not be pinned. |
| MEM-17 | CONSENSUS | **POLICY** | A concurrency-correctness property of upstream's own double-buffered design. A non-double-buffered implementation has nothing to match. The catalogue's own text says "within-node consistency property, not a cross-node one". |
| MEM-18 | CONSENSUS | **POLICY** | "Byte-identical to a full under-lock revalidation" is an invariant between two *upstream* code paths (`Common.hs:437-441`). The reimplementation-facing requirement (in-order reapplication, dependency order) is already MEM-21. |
| MEM-22 | CONSENSUS | CONSENSUS (requirement) / POLICY (mechanism) | As MEM-03. |
| MEM-24 | CLIENT-CONTRACT / POLICY | **POLICY** | A peer cannot observe whether the receiver re-validated a tx it already held. Verified where the dedup lives: `ON/ouroboros-network/lib/Ouroboros/Network/TxSubmission/Inbound/V2/State.hs:1409` (skip request when `mempoolHasTx`), `:1095` (drop received tx), and V1 `…/Inbound/V1.hs:365-368`. |
| MEM-27 | CONSENSUS | **POLICY** | On-chain output is identical whether the key is evolved every slot or only before signing, provided the signing evolution equals `period − c0` (MEM-28). Evolving eagerly is a *security* choice (forward secrecy — `poisonState`/`forgetSignKeyKES`, `HotKey.hs:359-370`). |
| MEM-29 | CONSENSUS | CONSENSUS (invariant) / POLICY (choice) | Never extending a same-slot non-EBB block is forced by header validation (slot strictly increasing). Forging a sibling *rather than skipping the slot* is a choice; skipping forfeits a block that could win the Praos VRF tie-break, but is never invalid. |
| MEM-30 | CONSENSUS | **POLICY** | Refusing to forge is the conservative option; the source itself says forging anyway was considered (`NodeKernel.hs:868-879`). A block built on the tip's predecessor with a smaller slot is valid. |
| MEM-31 | POLICY (finding) but CONSENSUS (summary table, line 741) | **POLICY** | A recovery heuristic. The summary table is wrong. |
| MEM-32 | CONSENSUS | **CLIENT-CONTRACT** | The tx can never enter a block in any implementation (the block-body decoder is era-specific). What can differ is only the error a client receives (`HardForkApplyTxErrWrongEra` vs a decode error or an era ledger failure). |
| MEM-34 | CONSENSUS (historical replay) | **POLICY** (dead code) | `blockCapacityTxMeasure` is consumed only by `computeMempoolCapacity` (`Capacity.hs:65`) and the forging loop (`NodeKernel.hs:707`). Validation of historical Byron blocks never touches it; Byron block production is dead on mainnet. |

Classes that are right and worth keeping as stated: MEM-05, 14, 15, 16, 19, 20, 21, 25, 26, 28, 33.

## The ticking slot

There are exactly two slot sources. The mempool never reads the wall clock; the forging loop never reads the mempool's cached slot.

**1. Mempool admission — validates at `succ(tip slot)` of the LedgerDB tip the mempool last synced to.**
`tickLedgerState cfg (ForgeInUnknownSlot st)` picks `succ s` for `NotOrigin s`, `minimumPossibleSlotNo` (0 on Cardano) at `Origin`, and ticks the ledger there (`Common.hs:344-356`). It is evaluated at mempool construction (`Common.hs:313`) and on every sync (`Update.hs:601`), stored as `isSlotNo` (`Common.hs:146-153,220`), and consumed by `validateNewTransaction` as `applyTx cfg wti isSlotNo tx st` (`Common.hs:382`). It reaches the ledger as `ledgerSlotNo` through `SL.mkMempoolEnv innerSt slot` (`ShMempool.hs:311`), where Allegra→Dijkstra check `start <= slot && slot < end` (`CL/eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:504-509`).

**2. Mempool revalidation after a new block — validates at `succ(new tip slot)`.**
The watcher fires on a change of `ledgerTipPoint` only (`Init.hs:64-82`). `checkTodo` recomputes `(slot, ls') = tickLedgerState cfg (ForgeInUnknownSlot ls0)` and proceeds if either the tip hash or that slot differs from the cache (`Update.hs:596-605`); the off-lock seed and every delta round reapply at that `slot` (`Update.hs:579-588,643,668` → `Common.hs:491-493`). Reapplication uses the ledger's `ValidateSuchThat (notElem lblStatic)` policy (`LMempool.hs:472-473`, `:313-323`), and the validity-interval check is *non-static* (`runTest`, `CL/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:374`; Dijkstra `…/Dijkstra/Rules/Utxo.hs:375`; Allegra `…/Allegra/Rules/Utxo.hs:183`), so a tx whose interval has closed is dropped at the first tip change and traced in `TraceMempoolRemoveTxs` (`Update.hs:669-673`). Between tip changes nothing moves (MEM-04).

**2b. `removeTxsEvenIfValid` — revalidates survivors at the *cached* `isSlotNo`**, not a fresh one (`Update.hs:484-493`).

**3. Block forging — validates at the wall-clock slot the node is leading.**
`currentSlot` comes from `knownSlotWatcher btime` (`NodeKernel.hs:561-562`; `OC/…/BlockchainTime/API.hs:64-76`). The ledger is ticked to it (`NodeKernel.hs:675-681`) and passed to `getSnapshotFor mempool currentSlot tickedLedgerState` (`:697-703`). `implGetSnapshotFor` returns the cached state **only if** the cached tip hash equals the forging tip *and* `isSlotNo is == currentSlot` (`Query.hs:30-36`) — i.e. only when the node leads the slot immediately after its tip. Otherwise it reapplies every mempool tx at `currentSlot` with `computeSnapshot cfg slot ticked` (`Query.hs:37-50` → `Common.hs:541-551`, `reapplyTxs @Discard`), reusing cached UTxO values when only the slot differs (`Query.hs:43-46`) and re-reading them from the forker when the tip differs too (`:47-49`). `istate` is never written, so the mempool keeps the tx (MEM-03).

Two consequences the catalogue under-states:

- On mainnet (`activeSlotsCoeff 0.05`, `CN/configuration/cardano/mainnet-shelley-genesis.json:2`) the expected gap to the previous block is 20 slots, so the "fast path" is hit in roughly 1 in 20 leader slots. **The reapply path is the normal forging path, not a fallback.** A reimplementation must budget for an O(mempool) reapplication on every leadership.
- The forge-time snapshot honours *everything* non-static, not only the validity interval: `BadInputsUTxO`, value conservation, the Conway `MEMPOOL` "all inputs spent" check (unlabelled `?!`, `…/Conway/Rules/Mempool.hs:121-123`), etc. The only checks skipped are those tagged `lblStatic` via `runTestOnSignal`/`?!#` (`CL/libs/cardano-ledger-core/src/Cardano/Ledger/Rules/ValidationMode.hs:71-104`) — signatures, network id, tx size, output boot-attr size — which cannot change with the slot.

## Corrections

### MEM-03 — reapply, and the common case
- **Claim**: "if they differ (e.g. several slots have passed with no new block …) it recomputes a fresh, throwaway snapshot … revalidating every mempool tx at the true `currentSlot`".
- **Truth**: (a) the recompute is the *usual* path (see *The ticking slot*); (b) it is a *reapplication* (`reapplyTxs @Discard`, `Common.hs:547`), so only non-static checks run — which is enough for the validity interval, but a reader should not expect script re-execution; (c) the condition is a conjunction of tip hash and slot (`Query.hs:31-32`), and the tables are re-read from the forker when the forging tip differs from the mempool's (`Query.hs:47-49`).
- **Replacement (Behaviour, last two sentences)**: "`implGetSnapshotFor` returns the cached snapshot only when the mempool's `isTip` equals the forging tip **and** `isSlotNo == currentSlot` (`Query.hs:30-36`); on mainnet that is the exception (≈1 leader slot in 20). Otherwise it *reapplies* every mempool tx at `currentSlot` (`Query.hs:50` → `Common.hs:541-551`, `reapplyTxs @Discard`, i.e. the ledger's non-static checks only — `LMempool.hs:472-473`), reusing the cached UTxO values when only the slot differs and re-reading them from the forker when the tip differs (`Query.hs:42-49`). A tx whose interval has closed (`slot < invalidHereafter` fails, `Allegra/Scripts.hs:506-509`) is dropped from *this snapshot only*; `istate` is never written."
- **Severity**: CONSENSUS-CRITICAL → VALIDITY (the only consequence is an invalid *own* block, rejected uniformly — no fork, no valid block rejected).

### MEM-08 — the two limits are constants in Conway, parameters only from Dijkstra
- **Claim**: "`ppMaxRefScriptSizePerTxG` (per-tx param) … `ppMaxRefScriptSizePerBlockG` (per-block param) — a different protocol parameter entirely … numerically different params in Conway's `PParams`".
- **Truth**: In Conway both are `SimpleGetter`s returning **constants** — 200 KiB and 1 MiB — not fields of `PParams` and not updatable (`CL/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:195-196,982-983`). Only Dijkstra turns them into real, governance-updatable parameters `maxRefScriptSizePerTx` / `maxRefScriptSizePerBlock` (`CL/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:363-364,664-678,940-941`). Additionally, the consensus per-tx check duplicates the ledger's own LEDGER-rule check (`…/Conway/Rules/Ledger.hs:479-485`, `…/Dijkstra/Rules/Ledger.hs:352-357`): it exists to avoid paying for validation, not to add a rule. The per-block limit is enforced by BBODY `validateBodyRefScriptsSizeTooBig` (`…/Conway/Rules/Bbody.hs:351-364`).
- **"Non-distinct" precision**: duplicates are counted per *input*; an input listed in both `inputs` and `referenceInputs` is counted once because the two sets are unioned (`CL/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:160-170`). The vector must use two *distinct* `TxIn`s carrying the same script bytes.
- **Replacement (Behaviour, first sentence)**: "`txMeasureRefScripts` sums `SL.txNonDistinctRefScriptsSize` for one tx against `ppMaxRefScriptSizePerTxG` and `blockCapacityConwayMeasure` sizes the mempool/block dimension from `ppMaxRefScriptSizePerBlockG` (`ShMempool.hs:695-727`). In Conway both getters are hard-coded constants (200·1024 and 1024·1024 bytes, `Conway/PParams.hs:982-983`); in Dijkstra they are genuine protocol parameters (`Dijkstra/PParams.hs:940-941`). Both limits are ledger rules (LEDGER `ConwayTxRefScriptsSizeTooBig`, BBODY `BodyRefScriptsSizeTooBig`); the consensus check is a pre-check."
- **Severity**: CONSENSUS-CRITICAL → VALIDITY.

### MEM-09 — `sizeTxF` vs `wireSizeTxF`, and the vector
- **Claim**: "`txWireSize` … `wrapCBORinCBOROverhead (tx ^. wireSizeTxF)` … `txMeasurePhase1`'s byte component is `tx ^. sizeTxF + 4`" (correct so far) and then the vector "A tx whose `sizeTxF == 0x17` (23 bytes). `txWireSize = 2+1+23 = 26`".
- **Truth**: the vector feeds `sizeTxF` into the wire formula. For Alonzo→Dijkstra `sizeTxF` serialises `[body, wits, auxData]` (`encodeListLen 3`, no `isValid` byte: `CL/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:432-443`; Dijkstra `…/Dijkstra/Tx.hs:286-297`), while `wireSizeTxF` serialises the full `encCBOR` (`[body, wits, isValid, auxData]`, `Tx.hs:496-503`; `Core.hs:670-676`). So `wireSizeTxF = sizeTxF + 1` whenever the memoised component bytes re-serialise to the original (the normal case). For Shelley–Mary there is no `isValid` flag and `sizeShelleyTxF` is likewise `toCBORForSizeComputation` over the same three components (`CL/eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:165-173`), so the two figures are expected to coincide for canonically encoded txs; confirm on a real Mary tx before pinning.
- **Replacement (Test vector)**: see *Vector quality*. With `sizeTxF = 23`: `wireSizeTxF = 24`, `txWireSize = 2 + 2 + 24 = 28` (24 > 0x17 forces the 2-byte bytestring header), in-block = 27.
- **Class**: in-block figure POLICY; wire figure INTEROP.

### MEM-12 — flags, the local-client hard timeout, and the era gate
- **Claim (three parts)**: "`mempoolTimeoutHard` (… **disconnects the peer** by throwing `ExnMempoolTimeout`)"; "cardano-node's own `--mempool-timeout-{soft,hard,capacity}` flags (`Parsers.hs`)"; "`mempoolTimeoutSoft` (validating longer than this discards the tx instead of adding it)".
- **Truth**: (1) A local client in an era with `mkMempoolApplyTxError = Just` (Conway only) that exceeds the *hard* timeout gets a graceful `MempoolTxRejected` with `MempoolRejectedByTimeoutSoft` in the trace — not a disconnect (`Update.hs:284-286`). The exception is thrown only for `(DoNotIntervene, _)` or `(_, Nothing)` (`:287-290`). (2) There are no CLI flags: `Parsers.hs:123-125` sets all three to `mempty`; they are config-file keys `MempoolTimeoutSoft`/`MempoolTimeoutHard`/`MempoolTimeoutCapacity` (`CN/cardano-node/src/Cardano/Node/Configuration/POM.hs:400-402`), all-or-nothing (`:893-897`), default `(1, 1.5, 5)` (`:896`). (3) The soft discard happens only when the era can build the error (`Update.hs:291-295` guard `Just txerr <- mbTimeoutSoftTxErr`); in every other era the slow tx falls through to `Just (Processed …)` and is **added** (`:301-314`).
- **Replacement (Behaviour, first sentence)**: "Three durations, set together in the node config (`MempoolTimeoutSoft/Hard/Capacity`, defaults 1 s / 1.5 s / 5 s), gate `addTx`: exceeding `mempoolTimeoutSoft` rejects the tx *only in eras whose `ApplyTxErr` can carry the reason* (Conway today) and admits it otherwise; exceeding `mempoolTimeoutHard` throws `ExnMempoolTimeout` (killing the connection) for remote peers in every era and for local clients in eras without the soft error, but downgrades to the soft rejection for a local client in Conway; `mempoolTimeoutCapacity` is a cumulative admission gate (MEM-15)."
- **Severity**: "CONSENSUS-CRITICAL (hard timeout disconnects peers)" → INTEROP by the README rule (a disconnect is INTEROP).

### MEM-13 — Dijkstra *can* encode it; and what actually happens between soft and hard
- **Claim**: "every other era (including `DijkstraEra`) has no way to encode it" and, in the vector, "On a hypothetical Dijkstra testnet … expected escalation to `mempoolTimeoutHard` behaviour (MEM-14) since the soft path cannot construct an error value."
- **Truth**: `ApplyTxError DijkstraEra = DijkstraApplyTxError (NonEmpty (DijkstraMempoolPredFailure DijkstraEra))` (`CL/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:80`) and `DijkstraMempoolPredFailure` has `MempoolFailure Text` (`…/Dijkstra/Rules/Mempool.hs:79-82`, CBOR sum tag 2 at `:121`). The ledger can encode it; only consensus returns `Nothing` (`Eras.hs:230-233`, explicit TODO). And a Dijkstra tx between soft and hard is **admitted** (see MEM-12 truth (3)); the hard path is reached only when validation exceeds `mempoolTimeoutHard`.
- **Replacement (Behaviour, second sentence onward)**: "Conway constructs `ConwayApplyTxError (NE.singleton (ConwayMempoolFailure txt))`. Dijkstra's ledger type can carry the same information (`DijkstraMempoolPredFailure.MempoolFailure Text`, `Dijkstra/Rules/Mempool.hs:81`) but `ouroboros-consensus` at `0ce94ef21` still returns `Nothing` with a TODO (`Eras.hs:230-233`). Consequence at this revision: in Dijkstra a tx slower than `mempoolTimeoutSoft` but faster than `mempoolTimeoutHard` is admitted; one slower than the hard timeout kills the connection (MEM-14). Treat the Dijkstra behaviour as an upstream bug/TODO — expect it to become the Conway behaviour with the one-line change `Just $ \txt -> DijkstraApplyTxError (NE.singleton (MempoolFailure txt))`; do not build a vector that asserts the current `Nothing`."
- **Replacement (Test vector, Dijkstra half)**: "On Dijkstra with `>soft, <hard`: `SubmitSuccess` and the tx is in the next `getSnapshot`. With `>hard`: connection killed, no `SubmitFail` (MEM-14)."

### MEM-34 — where the `+2` lives; and what the constant is for
- **Claim**: "`txMeasurePhase1` for an individual Byron tx uses its raw recovered-bytes length plus a fixed `+2` for the `AMempoolPayload ByteString` `EncCBOR` instance overhead" and "a from-scratch implementation validating historical chain data must still get this right".
- **Truth**: the `+2` is in `txWireSize` (`OC/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Mempool.hs:149-156`). `txMeasurePhase1` returns the raw `mempoolPayloadRecoverBytes` length with **no** addend (`:168-185`); Byron thus has *no* per-tx in-block overhead at all, which is a sharper contrast with Shelley than the catalogue draws. `byronBlockEncodingOverhead = 650 + 12 + 1024 = 1686` bytes (`…/Byron/Ledger/Serialisation.hs:136-156`: header 650, body framing 1+2+1+1+1+2+1+1+2 = 12, safety 1024). Neither value participates in validating any block; they feed only `computeMempoolCapacity` (`Capacity.hs:65`) and the forging loop (`NodeKernel.hs:707`).
- **Replacement (Behaviour)**: "Byron's `blockCapacityTxMeasure` is `getMaxBlockSize − byronBlockEncodingOverhead` with `byronBlockEncodingOverhead = 1686` (650 header + 12 body framing + 1024 safety, `Serialisation.hs:136-156`); `txMeasurePhase1` is the raw recovered payload length with no per-tx addend (`Mempool.hs:168-185`); the `+2` `EncCBOR` envelope overhead is applied only to `txWireSize` (`:149-156`). These are mempool/forging estimates, unused by block validation."
- **Class/Severity**: CONSENSUS → POLICY; VALIDITY → COSMETIC.

### Precision notes on otherwise-CONFIRMED findings

- **MEM-01**: the tick also runs `applyChainTick` to `tip+1` (`Common.hs:345`), so an epoch boundary at `tip+1` is processed for mempool validation before any block crosses it. The `TODO` at `Common.hs:350-352` should be quoted in the finding.
- **MEM-02**: the "EBB-adjusted first slot" example is hypothetical; the only source hint is `HardFork/History/Summary.hs:395-397` ("some ledgers might set it to 1"). No Cardano block type does.
- **MEM-04**: `getSnapshot` (what TxSubmission reads, `NodeKernel.hs:908`) is a bare `readTMVar` (`Init.hs:116`) — no slot check of any kind.
- **MEM-05**: `--mempool-capacity-override` is a **deprecated** CLI flag (`CN/cardano-node/src/Cardano/Node/Parsers.hs:268-270`); the supported key is `MempoolCapacityBytesOverride` in the config file (`POM.hs:475-487`, accepting a byte count or the string `"NoOverride"`). Test anchors: `prop_Mempool_getCapacity` at `OC/ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:234`, `MempoolCapTestSetup` at `:862`.
- **MEM-06 / MEM-15**: in production `addTx` never returns a rejection for capacity; `NotEnoughSpaceLeft` makes the caller **block** and retry when `MempoolSize` changes (`Update.hs:196-202,296-297,316`). Only `testTryAddTx` returns `Nothing` (`:317`). Both vectors say "rejects"/"refused" — they must say "blocks".
- **MEM-07**: the source comment "We anachronistically use 'ConwayMeasure' in Babbage" (`ShMempool.hs:751`) is stale; Babbage's Phase 2 is `TrivialTxMeasurePhase2` (`:757`). The catalogue's table is right; note the trap.
- **MEM-10**: also in the fast path (`txMeasurePhase1` is evaluated against the *mempool's post-tx* ledger state's pparams, `Update.hs:206`), not the tip's — same thing for Cardano since pparams cannot change intra-block.
- **MEM-11**: the actual rejection of an oversized body happens at the protocol-header level (`ccMaxBBSize` from `plvMaxBodySize`, `OC/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/Praos.hs:70-75`, run by `validateEnvelope`'s chain checks, `…/Shelley/Ledger/Ledger.hs:596`); the BBODY `WrongBlockBodySizeBBODY` is an *equality* check between header-declared and actual body size (`CL/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:265`, `RelEQ`). Cite both rather than "the ledger rejects the self-produced block".
- **MEM-14**: also fires for *remote* peers in Conway (`DoNotIntervene` never downgrades). Add the `uninterruptibleMask_`-free path: the exception propagates out of `withTMVarAnd` and the fifo `withMVar`s (bracketed), so the mempool state is left untouched.
- **MEM-17**: the counter is bumped only when at least one listed id was actually present (`length toKeep < length (isTxs is)`, `Update.hs:477-482`). The regression test is `prop_removeDuringSyncSM`, `OC/ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool/StateMachine.hs:864-905` (diagram at `:876-884`).
- **MEM-21**: ticket assignment lines are `Common.hs:392` (append) and `:412` (`succ isLastTicketNo`). Test anchors: `prop_Mempool_idx_consistency` at `Mempool.hs:1048`, `TicketAssignment` at `:1129`.
- **MEM-24**: the enforcing sites are now verified — see the class-audit row.
- **MEM-27**: HFC only updates the *current era's* forging state (`OC/…/HardFork/Combinator/Forging.hs:121-141`); `HotKey.evolve hotKey (slotToPeriod curSlot)` is the Praos body (`…/Shelley/Node/Praos.hs:83-85`).
- **MEM-28**: independently confirmed, both sides. Validation: `Praos.hs:634-671` as the coordinator read it. Forging: `kesEndPeriod = start + maxKESEvolutions` (`HotKey.hs:259-266`); `kesStatus` uses `cur >= hi → AfterKESEnd` (`:116-118`); `evolveKey` poisons on `AfterKESEnd` and returns `UpdateFailed (KESCouldNotEvolve …)` (`:407-410`), returns `Updated` without evolving on `BeforeKESStart` (`:403-404`); `praosCheckCanForge` rejects `startPeriod > wallclockPeriod` with `PraosCannotForgeKeyNotUsableYet` (`Praos.hs:702-717`); TPraos identical plus a VRF-hash check (`OC/…/Protocol/TPraos.hs:492-512`). The signing evolution is `kesEvolution = cur − lo` (`HotKey.hs:118,336-343`), equal to validation's `t = kp − c0` (`Praos.hs:639`). Both sides agree on the half-open `[c0, c0+62)`. **What the forging side does not do**: check the OCert counter (`m ≤ n ≤ m+1`) or the stake-distribution fallback — see *Gaps* G2. `MEM-28.json`'s note "Governs both header validation and the forging side" is true for the period arithmetic only.
- **MEM-30**: the source comment's doc path is stale; the file is `OC/docs/website/contents/references/miscellaneous/handling_blocks_from_the_future.md` (see *Missing golden data*).
- **MEM-32**: `txMeasurePhase1`/`txMeasurePhase2` return `Measure.zero` on an era mismatch (`OC/…/HardFork/Combinator/Mempool.hs:359-360,399-400`, "safe b/c the tx will be found invalid"), so a wrong-era tx passes the capacity gate and is rejected in `applyTx` at `:464-465` — the catalogue's rejection point is right; add why.
- **MEM-33**: `rg TxSizeInBytes` is *not* empty: five hits in `OC/ouroboros-consensus/CHANGELOG.md:389-393` (the rename notes). Zero hits in source. Rephrase.

## Refutations

### MEM-23 — Conway and Dijkstra reject a duplicate with a dedicated error
The consensus-layer half is right: nothing in `doAddTx`/`pureTryAddTx`/`validateNewTransaction` consults `isTxIds` (`Update.hs:182-318,335-450`; `Common.hs:364-412`). The ledger-layer half is wrong for every era since Conway:

- `instance ApplyTx ConwayEra` routes `internalApplyTxWithValidation` and `internalReapplyValidatedTx` through the `"MEMPOOL"` rule (`CL/eras/conway/impl/src/Cardano/Ledger/Conway.hs:57,59`); Dijkstra likewise (`CL/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:86,88`). Shelley–Babbage use `"LEDGER"` (`…/Allegra.hs:45`, `…/Mary.hs:51`, `…/Babbage.hs:67`, `LMempool.hs:342`, `…/Alonzo.hs:95`).
- `mempoolTransition` first computes `notAllSpent = any (`Map.member` utxo) inputs` and fails with `ConwayMempoolFailure "All inputs are spent. Transaction has probably already been included"` when it is `False` (`…/Conway/Rules/Mempool.hs:116-123`); `whenFailureFreeDefault ledgerState` then skips the LEDGER rule entirely (`:125-143`), so the `ApplyTxError` is exactly `ConwayApplyTxError (ConwayMempoolFailure "…" :| [])` (CBOR sum tag 7, `…/Conway/Rules/Ledger.hs:254`).
- Dijkstra maps that same text to its own constructor `AllInputsAreSpent` (`…/Dijkstra/Rules/Mempool.hs:82,93`, sum tag 3 at `:122`), with `MempoolFailure Text` (tag 2) and `LedgerFailure …` (tag 1) as the other cases.
- A byte-identical resubmission has *all* its inputs consumed by the copy already in the mempool (the mempool's ledger state is post-application, `Common.hs:137-143`), so it always hits this branch.
- The check is an unlabelled `?!`, hence non-static, hence also run on **reapply**: after a block includes tx T, the resync removes T with this same reason in `TraceMempoolRemoveTxs`.

For Shelley–Babbage the catalogue's description stands, with one precision: the LEDGER/UTXO rule accumulates failures, so the error is a *list* headed by `BadInputsUTxO` and also containing `ValueNotConservedUTxO` (consumed value is 0 once the inputs are gone; e.g. Babbage `…/Babbage/Rules/Utxo.hs:390,393`), not a lone `BadInputsUTxO`.

A partial duplicate (some inputs still unspent — e.g. a re-signed tx sharing one input with a mempool tx) does go through LEDGER in Conway and yields the `BadInputsUTxO`-headed list.

**Replacement heading**: "MEM-23: Consensus never dedups by `TxId`; since Conway the *ledger's* `MEMPOOL` rule rejects a fully-spent resubmission with a dedicated `ConwayMempoolFailure "All inputs are spent…"` (Dijkstra: `AllInputsAreSpent`), while Shelley–Babbage report a `BadInputsUTxO`-headed failure list." Severity stays INTEROP; class stays CLIENT-CONTRACT; the naive-implementation trap inverts: a Java node that *does* add a `TxId` fast path must emit exactly the Conway/Dijkstra constructor, and must not do so for partial duplicates.

## Severity re-grades

Applying `conformance/README.md:48-60` (CONSENSUS-CRITICAL = chain fork or a valid block rejected; VALIDITY = a tx/block wrongly accepted or rejected; INTEROP = peers/clients/tooling break, chain holds; COSMETIC = harmless). Forging an *invalid own block* is a lost slot: the network rejects it uniformly, so it is VALIDITY, not CONSENSUS-CRITICAL.

| ID | Current | Correct | Why |
|---|---|---|---|
| MEM-02 | VALIDITY | COSMETIC | Only a block-less devnet; value is 0 everywhere. |
| MEM-03 | CONSENSUS-CRITICAL | VALIDITY | Own block invalid → lost slot; no fork. |
| MEM-07 | CONSENSUS-CRITICAL | VALIDITY | Same. |
| MEM-08 | CONSENSUS-CRITICAL | VALIDITY | Same. |
| MEM-10 | CONSENSUS-CRITICAL | VALIDITY | Same; the "block hash differs" argument is not a consensus consequence. |
| MEM-11 | CONSENSUS-CRITICAL | VALIDITY | Same. |
| MEM-12 | CONSENSUS-CRITICAL / VALIDITY | INTEROP | A disconnect is INTEROP by the README's own rule. |
| MEM-17 | VALIDITY | COSMETIC | Internal race in one implementation strategy. |
| MEM-18 | CONSENSUS-CRITICAL | COSMETIC | Invariant between two upstream code paths. |
| MEM-20 | VALIDITY | INTEROP | Wallet latency under load; no tx is wrongly accepted or rejected. |
| MEM-21 | CONSENSUS-CRITICAL / POLICY | VALIDITY | Dependency-order violation → own block invalid → lost slot. |
| MEM-22 | CONSENSUS-CRITICAL | VALIDITY | Same. |
| MEM-25 | VALIDITY | COSMETIC | Performance only; the catalogue says so itself. |
| MEM-27 | CONSENSUS-CRITICAL | COSMETIC | On-chain output identical; a lost slot only if an implementation forgets to evolve before signing, which MEM-28 already covers. |
| MEM-28 | CONSENSUS-CRITICAL | CONSENSUS-CRITICAL | Keep: the *validation* side of the half-open range decides whether a block others reject is accepted (fork). |
| MEM-29 | CONSENSUS-CRITICAL | VALIDITY | Extending a same-slot block → own block rejected. |
| MEM-30 | CONSENSUS-CRITICAL | COSMETIC | A refusal to forge; nothing is produced. |
| MEM-31 | CONSENSUS-CRITICAL | INTEROP | Repeated lost slots for the operator; chain unaffected. |
| MEM-32 | CONSENSUS-CRITICAL | INTEROP | Only the client-visible error differs. |
| MEM-34 | VALIDITY | COSMETIC | Dead code on mainnet. |

Unchanged: MEM-01, 04, 05 (VALIDITY), 06, 15, 16, 19, 33 (COSMETIC), 09, 13, 14, 23, 24, 26 (INTEROP).

## Duplicates

None should be removed. Overlap groups, and which to keep as the anchor:

| Group | Overlap | Keep as anchor |
|---|---|---|
| MEM-01 / MEM-04 | The same fact — `isSlotNo` is `succ tip` and moves only with the tip — from the admission and the staleness angle. | MEM-01; fold MEM-04's "no periodic expiry" into a second bullet. |
| MEM-03 / MEM-22 | Both quote `NodeKernel.hs:697-710`; MEM-22 is the capacity half of the same call. | MEM-03; keep MEM-22 as a one-line sub-point ("capacity from `tickedLedgerState`, not the snapshot"). |
| MEM-10 / MEM-11 | The margin and the absence of a check are one design decision. | MEM-10; MEM-11 becomes its "consequence" paragraph. |
| MEM-13 / MEM-14 | Era gate and its consequence share `Update.hs:276-296`. | MEM-13 (after the correction); MEM-14 as the remote-peer/absent-era case. |
| MEM-17 / MEM-18 | Both are internal invariants of the double-buffered sync. | Merge under MEM-16 as "implementation notes"; neither is a conformance requirement. |
| MEM-07 / MEM-08 | MEM-08 is the Conway Phase-2 dimension of MEM-07. | Keep both; cross-reference. |

## Vector quality

Vectors that are not discriminating or not checkable as written, each with a replacement. `expect.error` names follow the Haskell constructors as `VECTORS.md` requires.

### MEM-01 — boundary at the ticking slot
Current vector has one case. Replace with (chain tip slot 100, wall clock at slot 150, all txs otherwise valid; `ValidityInterval (start, end)` semantics `start <= slot && slot < end`, `Allegra/Scripts.hs:504-509`):

| case | start | invalidHereafter | upstream (validates at 101) | wall-clock impl (validates at 150) |
|---|---|---|---|---|
| exact-slot | 101 | 102 | accept | reject `OutsideValidityIntervalUTxO` |
| end-inclusive-trap | 100 | 101 | reject (`101 < 101` is false) | reject |
| start-future | 102 | 103 | reject | accept |
| open-start-boundary | – | 101 | reject | reject |
| open-start-ok | – | 102 | accept | reject |

`kind: predicate`; the pair `end-inclusive-trap`/`exact-slot` also pins the exclusive upper bound. Ground truth: `Test.Consensus.Mempool` harness with a `TestBlock` at tip 100 (`OC/ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs`), or a devnet with forging paused.

### MEM-03 — forge slot vs cached slot, with the boundary and the non-mutation assertion
Node leads slot 100; tip at slot 90; mempool synced at `isSlotNo = 91`. Admit four txs at 91, then forge:

| case | start | invalidHereafter | in forged block? | still in `getSnapshot` after forging? |
|---|---|---|---|---|
| expired-before-forge | – | 100 | no (`100 < 100` false) | yes |
| alive-by-one | – | 101 | yes | yes |
| start-hits-forge-slot | 100 | – | yes | yes |
| start-after-forge-slot | 101 | – | no | yes |

Assert the last column *before* the forged block is adopted (once it is, the resync at `succ 100 = 101` drops `expired-before-forge`). Also assert `TraceForgingMempoolSnapshot` reports `mempoolSlotNo = 91` (`NodeKernel.hs:693-695,715`) while the block is at 100 — that single trace line discriminates "reused the cached snapshot" from "reapplied at the forge slot". Ground truth: ThreadNet with a leader schedule that skips 91–99, or `db-synthesizer`.

### MEM-05 — ceiling boundaries
`kind: arithmetic`, `oneBlockBytes = B`. The *genesis* value is `maxBlockBodySize 65536` (`CN/configuration/cardano/mainnet-shelley-genesis.json:14`); the *live* mainnet value has been raised by parameter update to 90112 — read it from `cardano-cli query protocol-parameters`, never from genesis. With 90112: `B = 90112 − 1024 = 89088`.

| override bytes `x` | `blockCount` |
|---|---|
| 0 | 1 (`max 1`) |
| 1 | 1 |
| B | 1 |
| B + 1 | 2 |
| 3B | 3 |
| 3B + 1 | 4 |
| `NoOverride` | 2 |

Expect every dimension (bytes, ex-unit mem, ex-unit steps, Conway ref-script bytes) multiplied by `blockCount` (`Capacity.hs:78-79`). Also assert that the value is recomputed on the next sync when `maxBlockBodySize` changes (`Common.hs:510`).

### MEM-06 / MEM-15 — say "blocks", not "rejects"
Replace "a subsequent `addTx` blocks/rejects with `NotEnoughSpaceLeft`" by: "`addTx` does not return (blocks) until the mempool's `MempoolSize` changes (`Update.hs:196-202,316`); `testTryAddTx` returns `Nothing`". For MEM-15: fill cumulative time to exactly `C`; the next tx (validation time `T > 0`) is **admitted**, cumulative becomes `C + T`; the one after that blocks.

### MEM-08 — distinct vs shared inputs
Script bytes `s` with `2s > 200·1024 ≥ s` (Conway constants, `Conway/PParams.hs:982`):

| case | inputs | expect |
|---|---|---|
| two-distinct-utxos-same-script | refInputs = {A, B}, both carrying `s` | reject `ConwayTxRefScriptsSizeTooBig {supplied = 2s, expected = 204800}` |
| same-utxo-in-both-sets | inputs = {A}, refInputs = {A} | accept (counted once, `Conway/UTxO.hs:169`) |
| dedup-trap | as case 1 but implementation dedups by script hash | would accept — wrong |

Add a Dijkstra case where `maxRefScriptSizePerTx` is a genuine pparam and the expected constructor is `DijkstraTxRefScriptsSizeTooBig` wrapped in `LedgerFailure` (`ShMempool.hs:741-749`).

### MEM-09 — corrected arithmetic across CBOR size classes
For Alonzo→Dijkstra (`wireSizeTxF = sizeTxF + 1`), `txWireSize = 2 + hdr(wire) + wire`, in-block = `sizeTxF + 4`:

| `sizeTxF` | `wireSizeTxF` | bytestring header | `txWireSize` | in-block |
|---|---|---|---|---|
| 22 | 23 | 1 | 26 | 26 |
| 23 | 24 | 2 | 28 | 27 |
| 254 | 255 | 2 | 259 | 258 |
| 255 | 256 | 3 | 261 | 259 |
| 65534 | 65535 | 3 | 65540 | 65538 |
| 65535 | 65536 | 5 | 65543 | 65539 |

(Real txs are never this small; the vector is about the formulas, `ShMempool.hs:511-520,407-412`.) For Shelley–Mary use `wireSizeTxF = sizeTxF`.

### MEM-10 — an exact fit
`kind: arithmetic`. With the live mainnet `maxBBSize = 90112` (genesis says 65536 — see MEM-05): capacity `89088`. `N` txs of raw size `s` fit iff `N·(s + 4) ≤ 89088`. Cases: `s = 1000`: `N = 88` fits (88 352), `N = 89` does not (89 356 > 89 088) although raw bytes `89 000 ≤ 90 112` — a byte-exact implementation would take 89 (and even 90). That is the discriminating case; the catalogue's prose vector has no numbers.

### MEM-12 / MEM-13 / MEM-14 — one era × caller × duration matrix
`kind: transition`, `soft = 1, hard = 1.5`:

| era | caller | validation time | expect |
|---|---|---|---|
| Conway | local | 1.2 s | `SubmitFail (ConwayApplyTxError [ConwayMempoolFailure "MempoolTxTooSlow (1.2s) <txid>"])`, trace `MempoolRejectedByTimeoutSoft` |
| Conway | local | 2.0 s | same shape (graceful; **not** a disconnect), `Update.hs:284-286` |
| Conway | remote | 1.2 s | `MempoolTxRejected` (soft), connection kept |
| Conway | remote | 2.0 s | `ExnMempoolTimeout` thrown → connection killed |
| Babbage / Dijkstra | local | 1.2 s | **admitted**, `SubmitSuccess` |
| Babbage / Dijkstra | local | 2.0 s | `ExnMempoolTimeout` → connection killed |
| Babbage / Dijkstra | remote | 1.2 s | admitted |
| any | any | 0.5 s | admitted; `DiffTimeMeasure` accumulates 0.5 s |

The exact `show dur` rendering (`Update.hs:281`) is part of the Conway contract; capture it from a live node.

### MEM-23 — era matrix for the duplicate error
| era | resubmission | expect |
|---|---|---|
| Conway | byte-identical | `ConwayApplyTxError [ConwayMempoolFailure "All inputs are spent. Transaction has probably already been included"]` (one element) |
| Dijkstra | byte-identical | `DijkstraApplyTxError [AllInputsAreSpent]` |
| Conway | shares 1 of 2 inputs with a mempool tx | list headed by `ConwayUtxowFailure (UtxoFailure (BadInputsUTxO {…}))`, also `ValueNotConservedUTxO` |
| Babbage | byte-identical | list headed by `BadInputsUTxO`, also `ValueNotConservedUTxO` |

### MEM-28.json — add the forging side, keep the validation side
The six cases are correct and discriminating (`Praos.hs:636-671` re-read; `129600`/`62` re-read from `mainnet-shelley-genesis.json:64,66`). Add, `given: {certificateStartPeriod: 0, maxKESEvolutions: 62}`:

| case | `evolve` to period | expect |
|---|---|---|
| forge-last-valid-period | 61 | `Updated`, `kesEvolution = 61`, header signed with `t = 61` |
| forge-first-invalid-period | 62 | `UpdateFailed (KESCouldNotEvolve …)`, key poisoned (`HotKey.hs:407-410`), `TraceForgeStateUpdateError`, no leadership check (`NodeKernel.hs:660-662`) |
| forge-before-start | start 10, period 9 | `Updated` without evolving (`HotKey.hs:403-404`), then `CannotForge (PraosCannotForgeKeyNotUsableYet 9 10)` (`Praos.hs:706-708`) |
| forge-counter-not-checked | ledger counter 5, OCert counter 7 | forging proceeds (no check at `Praos.hs:702-717`); block rejected by validators with `CounterOverIncrementedOCERT 5 7` |

Also correct `appliesTo.note` to "period arithmetic and the half-open range govern both sides; the counter predicates are validation-only".

### MEM-29 — make the sibling checkable
Expect `BlockContext { bcBlockNo = blockNo tip, bcPrevPoint = headPoint (fragment without tip) }` (`NodeKernel.hs:891`) and `TraceBlockContext currentSlot (blockNo tip) prevPoint`. Add the EBB case: tip is an EBB at `currentSlot` → `bcBlockNo = succ (blockNo tip)`, `bcPrevPoint = headerPoint tip` (`:885-888`, `:815-821`). Add the empty-fragment case: anchor slot `== currentSlot` → `TraceSlotIsImmutable`, no block (`:846-850`).

## Missing golden data

| Claimed path | Status |
|---|---|
| `docs/website/contents/for-developers/HandlingBlocksFromTheFuture.md` (MEM-30, quoted from the source comment `NodeKernel.hs:860`) | **Does not exist.** The document is `OC/docs/website/contents/references/miscellaneous/handling_blocks_from_the_future.md`. The source comment is stale. |
| `ouroboros-consensus/test/consensus-test/Test/Consensus/Mempool.hs:229-254` (MEM-05) | exists; anchors are `:234` (`prop_Mempool_getCapacity`) and `:862` (`MempoolCapTestSetup`). |
| `…/Test/Consensus/Mempool.hs:1292-1339` (MEM-06/12/15) | exists; `prop_Mempool_timeout` is at `:1293`. |
| `…/Test/Consensus/Mempool.hs:947-1027` (MEM-10) | exists; the `splitAfterTxSize` properties are `:947-973`. |
| `…/Test/Consensus/Mempool.hs:1028-1142` (MEM-21) | exists; `:1048` and `:1129`. |
| `…/Test/Consensus/Mempool/Fairness.hs` (MEM-20) | exists; `tests :49`, `testTxSizeFairness :93`. |
| `…/Test/Consensus/Mempool/StateMachine.hs` (MEM-16/17/18) | exists; the resurrection regression is `prop_removeDuringSyncSM :903`. |
| `ouroboros-consensus/bench/mempool-state-bench` (MEM-16) | exists (`Main.hs`). |
| `ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/HardFork/Combinator/{A,B}.hs` (MEM-32) | exist. |
| `ouroboros-consensus-cardano/test/cardano-test/Test/Consensus/Cardano/MiniProtocol/LocalTxSubmission/Server.hs` (MEM-26) | exists, but it is a per-era regression runner (`tests :62-76`), not an error-shape fixture. No golden `ApplyTxErr` bytes anywhere in `OC`. |
| `ouroboros-consensus-diffusion/src/unstable-diffusion-testlib/Test/ThreadNet/Network.hs` (MEM-29) | exists; no test in `OC` names the same-slot sibling case (searched `ouroboros-consensus-cardano/test`, `ouroboros-consensus-diffusion/test`). |
| `ouroboros-consensus-protocol/test` (MEM-27/28) | exists (`protocol-test`) but contains no `HotKey`/`kesStatus`/`evolve` test. `MEM-28.json` is the only vector. |
| `cardano-node/src/Cardano/Node/Configuration/POM.hs:475-484` (MEM-05) | correct (`:475-487`). |
| `…/POM.hs:889-895` (MEM-12) | correct (`:889-897`). |
| `Parsers.hs` mempool-timeout flags (MEM-12) | **do not exist** (`Parsers.hs:123-125` are `mempty`). |

## Gaps

Behaviours a conformant implementation must know about that the catalogue does not cover.

**G1 — Remote-peer txs have their `isValid` flag overwritten and phase-2-failing txs are admitted as collateral-consuming txs.** `applyAlonzoBasedTx` (`Eras.hs:253-286`) sets `isValid = True` for `DoNotIntervene` (remote peers, `Update.hs:126-129`, `NodeKernel.hs:940-945`) before validation; if the ledger answers with the era's `ValidationTagMismatch` (`isIncorrectClaimedFlag`, `:290-300`), the tx is re-applied with `isValid = False` and **admitted** — it will be forged into a block and its collateral taken, "to punish the script author". Local clients (`Intervene`) keep their flag and get a rejection. This is the single most consequential mempool behaviour missing from the catalogue: CONSENSUS-adjacent (block content), CLIENT-CONTRACT (wallets are protected, peers are not), VALIDITY. It is also why `WhetherToIntervene` exists at all; MEM-14 presents it as a timeout detail.

**G2 — The forging side never checks the OCert counter.** `praosCheckCanForge` (`Praos.hs:702-717`) and `tpraosCheckCanForge` (`TPraos.hs:492-505`) check only the KES start period; `cardano-node`'s startup check verifies only that the OCert's hot-key hash matches the KES key (`CN/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:214-225`). A stale or over-incremented counter is discovered only when validators reject the block (`Praos.hs:648-653`). POLICY; but a Java node that adds a pre-forge counter check will *refuse* slots upstream would forge-and-lose, which operators will notice.

**G3 — Forging is refused when the wall-clock slot is beyond the ledger-view forecast horizon.** `forecastFor (ledgerViewForecastAt …) currentSlot` fails with `OutsideForecastRange` once `currentSlot ≥ maxFor` (Shelley: `OC/…/Shelley/Ledger/SupportsProtocol.hs:51-63`, horizon derived from the stability window `3k/f`, `…/Shelley/Ledger/Ledger.hs:178-181`) and the loop exits with `TraceNoLedgerView` (`NodeKernel.hs:613-631`; tracer doc `…/Node/Tracers.hs:349-356`). Likewise `TraceSlotIsImmutable` when the volatile fragment is empty and the anchor is not older than `currentSlot` (`NodeKernel.hs:846-850`) and `TraceNoLedgerState` when the forker cannot be opened (`:602-605`). A node recovering from a long outage does not forge until it has caught up. POLICY, liveness-relevant.

**G4 — Conway/Dijkstra mempool-only ledger checks.** Besides the duplicate check (MEM-23 refutation), the Conway `MEMPOOL` rule rejects votes by unelected committee members while `pvMajor < 11` (`…/Conway/Rules/Mempool.hs:127-140`). These rejections apply to `applyTx` *and* `reapplyTx` (`Conway.hs:57,59`) and never to blocks. A Java node that admits through `LEDGER` accepts txs upstream refuses. CLIENT-CONTRACT.

**G5 — Consensus-built error shapes for the three pre-checks.** `txMeasurePhase1/2` reject over-limit txs *before* the ledger runs, with singleton failures constructed by consensus per era: `MaxTxSizeUTxO` (`ShMempool.hs:407-503`), `ExUnitsTooBigUTxO` (`:601-664`), `ConwayTxRefScriptsSizeTooBig`/`DijkstraTxRefScriptsSizeTooBig` (`:714-749`). The ledger, had it run, would have returned an accumulated list. MEM-26 says the error is the ledger's verbatim; for these three it is consensus's, and a wallet sees a one-element list. CLIENT-CONTRACT.

**G6 — The forging thread does not bound cumulative validation time.** `snapshotTake` passes `InfiniteDiffTimeMeasure` as the time limit (`Common.hs:650-653`), so a block may carry the whole mempool's validation-time budget. `API.hs:296-298` speaks of "the forging thread's limit for how much of this component it will put into a block" — there is none. POLICY; do not implement one from the doc comment.

**G7 — Ref-script per-block counting is protocol-version dependent.** BBODY sums each tx's ref-script bytes against the *block-start* UTxO for `pvMajor ≤ 10` and threads the UTxO through the block for `≥ 11` (`…/Conway/Rules/Bbody.hs:366-379`). The mempool measures each tx against the running mempool state (`Update.hs:340-344` → `ShMempool.hs:717-718`), which matches the `≥ 11` semantics and over-counts (safely) under 10. A Java node counting against block-start UTxO under PV ≥ 11 under-counts and can forge an invalid block. CONSENSUS (block assembly), VALIDITY.

**G8 — `removeTxsEvenIfValid` reapplies survivors against the post-mempool non-UTxO state.** The base state is `isLedgerState is \`withLedgerTables\` emptyLedgerTables` (`Update.hs:489-490`) — the ledger *after* all mempool txs (deposits, cert/gov state), with only the UTxO re-read from the forker — at the cached `isSlotNo`. Pre-existing (parent commit `Update.hs:466-488` has the same shape). A survivor whose validity depends on non-UTxO state touched by a removed tx can be kept where a from-tip reapplication would drop it; the next sync corrects it. POLICY, COSMETIC.

**G9 — `isCapacity` is computed from the post-reapply state.** `Common.hs:510` uses `st'` (after the delta), contradicting the documented invariant at `:158-171` ("does not correspond to `isLedgerState`"). Pre-existing (parent commit `Common.hs:439`). Harmless for Cardano because pparams cannot change within a block; note it so nobody "fixes" the doc by changing the code, or vice versa.

**G10 — The HFC envelope on top of `txWireSize`.** For the `HardForkBlock` the advertised size is the era's `txWireSize` plus 2 bytes when the era index is ≤ 23, else 3 (`OC/…/HardFork/Combinator/Mempool.hs:312-324`, "note that HFC might be disabled, then this gives an upperbound"). MEM-09 describes the Shelley-era figure only; the number a peer actually sees (and checks, fuzzily — review-13 NET-30) is the HFC one. INTEROP.
