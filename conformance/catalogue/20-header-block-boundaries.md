# 20 — Header and block acceptance boundaries

A systematic map of the accept/reject decision for a header and for a block, as a **pipeline**:
from the bytes that arrive on the wire to the block that is added to the chain. Sibling files
approach the same code behaviour-by-behaviour; this one walks the stages in order and pins the
**two values that straddle** each boundary.

Path prefixes used in evidence, matching files 09/10/12:

- `ol/` = `/Users/angerman/Projects/iohk/ouroboros-consensus/`
- `cl/` = `/Users/angerman/Projects/iohk/cardano-ledger/`
- `cn/` = `/Users/angerman/Projects/iohk/cardano-node/`

Findings already recorded elsewhere are cited, not repeated. In particular this file **assumes**
and builds on: PRA-23 (half-open KES window), PRA-21/PRA-22 (the two counter bounds, the default
counter), PRA-24 (KES period is floor division), PRA-31/SEL-26 (which protocol version the obsolete
check reads), PRA-32 (envelope check order and size predicates), PRA-33/PRA-34 (body size and body
hash), PRA-35 (TPraos vs Praos intra-protocol order), PRA-39/SEL-39 (forecast range),
SEL-17/SEL-20/SEL-21/SEL-23/SEL-24/SEL-64, CBOR-13/14/19/20, HFK-51, MEM-28.

---

## Stage 0 — the bytes

### HDR-01: A malformed block or header is a *deserialisation* failure, not a validation failure — different layer, different observable
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07 — the decoder half (arities, sizes, record names) is
  confirmed in `cl/`; the *consequence* (that the mini-protocol codec turns this into a
  `DeserialiseFailure` and drops the connection) is **UNVERIFIED**, because `ouroboros-network` is
  not checked out in either read-only tree
- **Deviation**: MUST-INHERIT — what decodes is what can be accepted, so the decoder's structural boundaries are part of the acceptance set; only which layer reports the refusal is free.
- **Applies to**: all eras, TPraos and Praos; both the ChainSync and BlockFetch mini-protocols
- **Behaviour**: Nothing in `validateEnvelope`, `updateChainDepState` or `BBODY` can ever see a
  header or block that did not decode. CBOR failures (`decodeRecordNamed "Block"` arity mismatch,
  `decodeRecordNamed "BHBody"` arity mismatch, a `fail` inside the block-body decoder) are raised
  by the codec inside the mini-protocol codec and terminate the connection with a
  `DeserialiseFailure`. They never become a `HeaderError`, never enter the ChainDB's invalid-block
  map, and therefore never cause the block hash to be remembered as invalid. Position in the
  order: **strictly before every check in this file**.
  One arity is not a constant: `decodeRecordNamed "BHBody"` is given a size *function*
  (`TPraos/BlockHeader.hs:194`, the function at `:221`), so the expected length is computed from the
  already-decoded value (`9 + listLen OCert + listLen ProtVer = 15`) and the arity check therefore
  happens **after** the fields are read, not before. A streaming decoder that checks the arity first
  cannot reproduce it. The record *names* that appear in the failure message are `BHeaderRaw`
  (`cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:240`) and `HeaderRaw`
  (`cl/libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:225`), not `BHeader`/`Header`
  — which matters for the expected error string.
- **Naive-implementation trap**: A Java node that decodes leniently (accepts a 6-element block
  array, ignores trailing fields, tolerates an indefinite-length array where a definite one is
  specified) will *validate* a block the Haskell node never even parsed, and will report a
  validation verdict where the Haskell node reported a protocol violation. The reverse is worse:
  decoding strictly where Haskell is lenient rejects blocks the network accepts.
- **Evidence**: `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Block.hs:42`
  `decodeRecordNamed "Block" (const 4)`; `cl/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Block.hs:42`
  `(const 5)`; `cl/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block.hs:39` `(const 2)`;
  `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:221`
  ```haskell
  bhBodySize body = 9 + listLenInt (Just $ bheaderOCert body) + listLenInt (Just $ bprotver body)
  ```
  (= 15 for TPraos, cf. PRA-28); `cl/libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:206`
  `decodeRecordNamed "HeaderBody" (const 10)`.
- **Consequence if wrong**: rejects a block the network accepts, or accepts one it rejects; and in
  either case reports the wrong class of failure to the peer.
- **Test vector**: a Babbage block whose outer array is `85 …` (5 elements) must decode and proceed
  to validation; the identical block re-encoded as `84 …` (4 elements, header + 3 body segments,
  `isValid` dropped) must fail **decoding** with `"Block: expected 5, got 4"` and must not appear as
  a validation error.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Block_*`
  and `Header_*`.

---

### HDR-02: The block-body decoder enforces three structural equalities before any rule runs, and the empty-body case makes the aux-data range empty
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the decode order and the two count/range checks are
  confirmed, but bullet 3's "duplicates collapse and surface as `WrongBlockBodySizeBBODY`" is
  **refuted**: `alignedValidFlags` is partial, and HDR-03 establishes that the segment is never
  re-encoded
- **Deviation**: MUST-INHERIT — the three structural equalities reject blocks before any rule runs, so they are acceptance boundaries in the decoder.
- **Applies to**: Shelley–Mary (two checks), Alonzo–Conway (three checks); Dijkstra has none of
  them because it abandoned segwit (CBOR-20)
- **Behaviour**: In decode order:
  1. **Aux-data index range** — inside the third segment's slice: every key `k` of the auxiliary-data
     map must satisfy `0 <= k && k <= bodiesLength - 1`. This runs *before* the bodies/wits count
     check. For a body with **zero** transactions, `bodiesLength - 1 == -1`, so the range is empty
     and *any* aux-data entry fails.
  2. **Counts** — `bodiesLength == witsLength`, else `fail "different number of transaction bodies
     (n) and witness sets (m)"`.
  3. **isValid index range** (Alonzo+) — every index in the phase-2-invalid list must satisfy
     `0 <= x && x <= bodiesLength - 1`. This check does **not** enforce strict monotonicity, and
     duplicates and out-of-order indices are not rejected here — but `alignedValidFlags`
     (`cl/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:282-289`) is only total on
     a strictly increasing in-range list:
     ```haskell
     alignedValidFlags' prev n (x : xs) =
       Seq.replicate (x - prev - 1) Phase2Valid Seq.>< Phase2Invalid Seq.<| alignedValidFlags' x (n - (x - prev)) xs
     ```
     On a duplicate (`[0,0]` at `bodiesLength = 1`, whose recursive call has `x - prev - 1 = -1`) or a
     descent (`[1,0]` at `bodiesLength = 2`, `-2`) it calls `Data.Sequence.replicate` with a negative
     count, which is `error`, not a decoder `fail`. The exact observable — whether that bottom is
     forced inside the `Decoder` or later when the `Annotator` runs, and whether it surfaces as an
     `ErrorCall` or as a `DeserialiseFailure` — is **not settleable by reading** and needs a
     round-trip test. It is **not** a `WrongBlockBodySizeBBODY`: HDR-03 establishes that the `isValid`
     segment is a received byte slice that is never re-encoded, so its measured length is unaffected
     by index duplication.
- **Naive-implementation trap**: doing these as ledger rules (so they report `LedgersFailure`
  instead of a decode failure), or doing the count check before the aux-data range check, or using
  `k < bodiesLength` written as unsigned arithmetic — which for `bodiesLength = 0` wraps and admits
  every index.
- **Evidence**: `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:230-238`
  ```haskell
  auxDataSeqDecoder bodiesLength auxDataMap = do
    unless (getAll (IntMap.foldMapWithKey (\k _ -> All (inRange k)) auxDataMap))
      (fail ("Some Auxiliarydata index is not in the range: 0 .. " ++ show (bodiesLength - 1)))
    where inRange x = (0 <= x) && (x <= (bodiesLength - 1))
  ```
  count check at `:265-273`; Alonzo's three at
  `cl/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:222-246` (the aux-data call is
  inside the `withSlice` at `:228-230`, sequenced *before* the count `unless` at `:234-240`, and the
  isValid range check with its failure message is at `:241-246`).
- **Consequence if wrong**: accepts a block the network rejects (a body with 2 bodies and 3 witness
  sets), or reports it as a ledger failure rather than a protocol violation.
- **Test vector**: an Alonzo body with `bodies = []`, `wits = []`, `auxData = {0: <metadata>}`,
  `isValid = []` must **fail decoding** (`"Some Auxiliarydata index is not in the range: 0 .. -1"`);
  the same body with `auxData = {}` must decode and be a legal empty block. Separately, a round-trip
  test is needed to settle bullet 3's observable: `isValIdxs = [0,0]` with one transaction body, and
  `isValIdxs = [1,0]` with two, must both fail — the assertion is *which* exception the caller sees
  and at what point it is forced, not whether the block is accepted.
- **Existing golden data**: NONE dedicated.

---

### HDR-03: The "actual body size" is the concatenated length of the *received* segment slices — no outer array header, no re-encoding — except in Dijkstra
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07; sharpens PRA-33
- **Deviation**: MUST-INHERIT — the declared size is compared against the concatenated length of the *received* slices, so any other measure rejects every block and forges blocks nobody accepts.
- **Applies to**: Shelley–Conway (segment concatenation); Dijkstra (whole-body encoding)
- **Behaviour**: `blockBodySize protVer body = BS.length (serialize' v (encCBORGroup body))`, and
  `encCBORGroup` for a Shelley/Alonzo body is `encodePreEncoded (bodyBytes <> witsBytes <>
  auxDataBytes [<> isValidBytes])`. Those four `ByteString`s come from `withSlice` at decode time,
  so they are the **original received bytes** of block-array elements 2..5. `serialize'` of
  `encodePreEncoded bs` is `bs`, so the measured quantity is exactly
  `len(elem2) + len(elem3) + len(elem4) [+ len(elem5)]` — **not** the whole block minus the header
  (that would additionally count the outer `84`/`85` array header byte), and **not** a
  re-serialisation at the current protocol version. Dijkstra breaks the pattern: its body is one
  CBOR value and `blockBodySize` uses `encCBOR`, so the body's own 3-element array header **is**
  counted.
- **Naive-implementation trap**: `blockBytes.length - headerBytes.length` (off by the outer array
  header, and by nothing else — so it is off by exactly 1 byte for every Shelley–Conway block, which
  makes *every* block fail `WrongBlockBodySizeBBODY` by one); or re-encoding the parsed
  transactions (CBOR-15: segments are serialised at `eraProtVerLow`, not the current version).
- **Evidence**: `cl/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:180-185`
  ```haskell
  instance Era era => EncCBORGroup (AlonzoBlockBody era) where
    encCBORGroup (AlonzoBlockBodyInternal _ _ bodyBytes witsBytes metadataBytes invalidBytes) =
      encodePreEncoded $ BSL.toStrict $ bodyBytes <> witsBytes <> metadataBytes <> invalidBytes
    listLen _ = 4
  ```
  slices bound at `:222-233` (the four `withSlice` calls are at `:223`, `:224`, `:228`, `:232`);
  `cl/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:119`
  `blockBodySize (ProtVer v _) = BS.length . serialize' v . encCBOR`.
- **Consequence if wrong**: every block is rejected with `WrongBlockBodySizeBBODY`, and every block
  forged is rejected by the network.
- **Test vector**: the empty Shelley body is `80 80 a0` — declared `block_body_size` must be **3**;
  `4` (the whole `84 <hdr> 80 80 a0` minus the header, i.e. including the `84`) must be rejected
  with `WrongBlockBodySizeBBODY (Mismatch {supplied = 3, expected = 4})`. The empty Alonzo+ body is
  `80 80 a0 80` — declared size **4**, and `5` must be rejected.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Block_*`
  (negative vectors for the size field only — see PRA-33's measurements 2985 / 1520).

---

## Stage 1 — ChainSync header admission (before any validation)

### HDR-04: The ChainSync `rollForward` order is fixed — six steps, four of which can terminate the connection and three of which are validity verdicts
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the order is confirmed, but step 2 scrutinises the
  header's **parent** hash on a real node (pipelining is hard-wired on), step 4 can also *reject*
  with `CandidateTooSparse` (HDR-06, HDR-29), the ticking sub-step of step 5 was missing (HDR-30),
  and the title's arithmetic was wrong (six steps, not five)
- **Deviation**: MUST-INHERIT — which of the six steps may reject decides whether a header is refused or merely waited for, and turning a wait into a disconnect drops the chain the network is on.
- **Applies to**: all eras; this is the *only* path by which a header from a peer reaches
  `validateHeader`
- **Behaviour**: For every `MsgRollForward`, in this exact order:
  1. `recordHeaderArrival hdr` — timestamps the arrival. No verdict.
  2. `checkKnownInvalid` — looks up **one** hash in the ChainDB's invalid map and, on a hit,
     **disconnects** with `InvalidBlock point hash reason`. *Which* hash depends on
     `getDiffusionPipeliningSupport`: with pipelining **off** it is the header's own hash; with
     pipelining **on** — which is what a real node does, the value is the literal
     `DiffusionPipeliningOn` at `Node.hs:598` and is not configurable — it is `headerPrevHash hdr`.
     So on mainnet the tip of a candidate is *forgiven* for being a known invalid block and only its
     descendants are refused here. Either way this runs before any of the header's own fields are
     looked at.
  3. `Jumping.jgOnRollForward` / `setLatestSlot`. No verdict.
  4. `checkTime` — two sub-steps (HDR-05, HDR-06). Can **disconnect** (clock skew), **block** (past
     horizon / beyond forecast) *or* **disconnect** with `CandidateTooSparse` once the blocked
     candidate is no longer preferable to our own selection (HDR-29). It never rejects for "the slot
     is in the future" on its own.
  5. `checkValid` → `HeaderStateHistory.validateHeader`, which first **ticks** the header state to
     the header's slot (`tickHeaderState`, HDR-30 — this is where the epoch nonce rotates on the
     header-only path) and then runs envelope, then protocol. **Disconnect** with `HeaderError` on
     any failure.
  6. `checkLoP` — leaky-bucket accounting; can **disconnect** with `EmptyBucket`, which is a
     liveness verdict, not a validity one.
  A header therefore reaches the envelope check only after its arrival time has been accepted and
  the ledger view for its slot is available.
- **Naive-implementation trap**: validating the header first and checking time afterwards. That
  inverts which exception a misbehaving peer sees, and — worse — it validates a far-future header
  against a ledger view the Haskell node would have refused to compute. It also loses the
  *blocking* semantics of step 4: a Java node that rejects instead of waits will disconnect from
  honest peers that are merely ahead of its own selection.
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1489-1516`
  ```haskell
  rollForward mkPipelineDecision n hdr theirTip = Stateful $ \kis -> traceException $ do
    arrival <- recordHeaderArrival hdr
    …
    checkKnownInvalid cfgEnv dynEnv intEnv hdr
    …
    checkTime cfgEnv dynEnv intEnv kis arrival slotNo >>= \case
      …
      StillIntersects (ledgerView, hdrSlotTime) kis' -> do
        kis'' <- checkValid cfgEnv intEnv hdr hdrSlotTime theirTip kis' ledgerView
        kis''' <- checkLoP cfgEnv dynEnv hdr kis''
  ```
  `checkKnownInvalid` at `:1658-1663` with its scrutinee at `:1684-1687`
  ```haskell
    scrutinee = case getDiffusionPipeliningSupport of
      DiffusionPipeliningOff -> BlockHash (headerHash hdr)
      -- Disconnect if the parent block of `hdr` is known to be invalid.
      DiffusionPipeliningOn -> headerPrevHash hdr
  ```
  and the literal that fixes it for a shipping node at
  `ol/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node.hs:598`;
  `checkValid` at `:1919-1926`.
- **Consequence if wrong**: rejects a header the network accepts (turning a wait into a
  disconnection), or reports the wrong exception, changing peer-punishment behaviour.
- **Test vector**: with pipelining on (the only mode a node ships in), a header whose **parent** hash
  is in the invalid set must produce `InvalidBlock`, whatever else is wrong with the header — so a
  header with a bad parent *and* a wrong block number reports `InvalidBlock`, **not** `HeaderError
  (HeaderEnvelopeError (UnexpectedBlockNo …))`. A header whose *own* hash is in the invalid set but
  whose parent is not must **not** be caught here; it proceeds to `checkValid` and reports its own
  `HeaderError`. With pipelining off the two swap.
- **Existing golden data**: NONE.

---

### HDR-05: The clock-skew boundary is strict on the rejecting side — a header arriving exactly `skew` early is accepted
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the predicate and its straddle are confirmed, but
  `arrival` is a **wall clock** (`RelativeTime` = UTC − `SystemStart`), not the monotonic clock, and
  the slot onset comes from **our own** ledger state at the intersection, not the peer's chain
- **Deviation**: MUST-INHERIT — the strict-on-the-rejecting-side boundary decides whether a header arriving exactly `skew` early is accepted.
- **Applies to**: all eras; a node-wide configuration constant, not a chain parameter
- **Behaviour**: With `onset` = the wall-clock start of the header's slot, obtained by running
  `slotToWallclock` against the hard-fork summary of **our own** ledger state at the most recent
  intersection (`Client.hs:1805-1813` fetches it via `getPastLedger mostRecentIntersection`; the
  intersection is a point on both chains, so the summary is common to both), and `arrival` = the
  local **wall-clock** time of receipt expressed as a `RelativeTime` — UTC minus `SystemStart`,
  *not* a monotonic clock (`InFutureCheck.hs:145-146`; `WallClock/Types.hs:56-62`). The monotonic
  timestamp taken at `Client.hs:1492` is a separate value and feeds only the header-metrics tracer
  at `:1520`. A Java implementation reading `arrival` as `System.nanoTime()` would compute a
  meaningless difference.
  ```
  ageUponArrival = arrival - onset            -- negative if the header is early
  tooEarly       = skew < negate ageUponArrival
  ```
  So the header is rejected iff `onset - arrival > skew`, i.e. the boundary is **inclusive on the
  accepting side**: exactly `skew` seconds early is fine. If not too early, the client **sleeps**
  until the onset (`threadDelay (negate ageNow)`) and then proceeds — this is the whole of
  "Ouroboros Chronos" in the client. `defaultClockSkew = 2 s`; cardano-node passes
  `llrnMaxClockSkew` through unchanged.
  A header for a slot arbitrarily far in the future is *not* rejected by this check, because
  `arrival` is compared against that slot's onset, not against the current slot: it is rejected
  only if it arrives more than `skew` before its own onset — which for a far-future slot it
  certainly does. The check is therefore equivalent to "the header must not be minted more than
  `skew` before its slot", measured in wall-clock seconds, not slots.
- **Naive-implementation trap**: implementing this as a *slot* comparison (`hdrSlot <= currentSlot +
  1`). That is a different predicate with a different granularity (1 slot = 1 s on mainnet, so it
  looks similar and is not), and it loses the sleep — a Java node would reject the header the
  Haskell node buffers for 0.9 s and then accepts.
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client/InFutureCheck.hs:154-175`
  ```haskell
  handleHeaderArrival = \(p, arrivalTime_, onset) -> do
    let ageUponArrival_ = arrivalTime_ `diffRelTime` onset
        tooEarly = unClockSkew skew < negate ageUponArrival_
    unless tooEarly $ do … threadDelay $ nominalDelay syntheticDelay
    pure $ do when tooEarly $ throwError FarFutureHeaderException {…}
  ```
  default at `:206-207` (`defaultClockSkew = clockSkewInSeconds 2`); disconnect at
  `.../ChainSync/Client.hs:1775`. The arrival timestamp itself is taken by `recordHeaderArrival`
  from `systemTimeCurrent systemTime` at
  `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client/InFutureCheck.hs:145-146`,
  whose `RelativeTime` is defined as UTC minus `SystemStart` at
  `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/BlockchainTime/WallClock/Types.hs:56-62`;
  the onset is computed at `:147-153` against the summary read at
  `.../ChainSync/Client.hs:1805-1813`, and the unrelated monotonic timestamp is at `:1492`.
- **Consequence if wrong**: disconnects from honest peers (rejects a header the network accepts) or
  accepts headers minted arbitrarily far ahead of their slot, which is a censorship/grinding lever.
- **Test vector**: slot onset `t`, `skew = 2 s`. A header arriving at `t - 2.000000000000 s` is
  **accepted** (and the client sleeps 2 s). The same header arriving at `t - 2.000000000001 s` is
  **rejected** with `FarFutureHeaderException { ageUponArrival = -2.000000000001, tolerableClockSkew
  = 2 }` and the connection is torn down with `InFutureHeaderExceedsClockSkew`.
- **Existing golden data**: NONE; `ol/ouroboros-consensus/src/unstable-consensus-testlib/Test/Util/Orphans/Arbitrary.hs:180-193`
  generates skews in `[0,5]` and names `skew0`/`skew1`.

---

### HDR-06: A header beyond the forecast horizon **blocks** while the candidate is still preferable, and is **rejected** with `CandidateTooSparse` once it is not
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the bound is confirmed and agrees with SEL-39
  exactly, but "blocks, never rejects" is **refuted**: `readLedgerStateHelper` runs
  `checkPreferTheirsOverOurs` *before* `retry` and throws `CandidateTooSparse` (HDR-29); sharpens
  PRA-39 / SEL-39 with the *disposition* rather than the bound
- **Deviation**: MUST-INHERIT — the horizon decides which ledger view validates a header; over-reaching accepts headers on a view no block has determined, and under-reaching cannot sync. The disposition matters as much as the bound: past the horizon the node *waits*, and disconnects only once the candidate stops being preferable (`CandidateTooSparse`, HDR-29). Treating the wait as a rejection eclipses Bean from every peer it is behind.
- **Applies to**: all Shelley-based eras
- **Behaviour**: `projectLedgerView slot lst` runs `forecastFor (ledgerViewForecastAt cfg lst) slot`.
  `OutsideForecastRange{}` is turned into `Nothing`, which sends `readLedgerStateHelper` down the
  `Nothing` branch. That branch is **not** an unconditional `retry`: it first runs
  `checkPreferTheirsOverOurs`, which throws
  `CandidateTooSparse mostRecentIntersection ourTip theirTip` — a `ChainSyncClientException`, i.e. a
  disconnection — when the peer's fragment is no longer preferable to our own selection (HDR-29).
  Only if it *is* still preferable does the STM transaction `retry` and wait for our chain to
  advance; in that case the peer is not disconnected, no error is recorded, and the header is
  neither accepted nor rejected. The same guard covers the `PastHorizon{}` case one step earlier
  (HDR-04 step 4a), because both go through `readLedgerState`. So the disposition is: **block while
  the candidate is still worth waiting for; disconnect with `CandidateTooSparse` once it is not.**
  In particular a chain containing a slot gap larger than one forecast window is *rejected*, not
  merely stalled. The other way out of the wait is the intersection with the local chain
  disappearing (`NoLongerIntersects`, which restarts intersection finding rather than failing).
  The bound itself: for a ledger tip at slot `s`, `maxFor = s + 1 + stabilityWindow` and the
  predicate is `for < maxFor`, plus a special case `NotOrigin for == at` for the tip slot itself.
  So the answerable set is `{s} ∪ [s+1, s+stabilityWindow]`, and `stabilityWindow = 3k/f`
  (129 600 slots on mainnet) — the *randomness* stabilisation window (4k/f from Conway) is **not**
  used here.
- **Naive-implementation trap**: throwing "header too far ahead" as a validation error. Every
  syncing node routinely receives headers past its own horizon; a Java node that rejects them
  disconnects from every peer it is behind and cannot sync at all. The second trap is using the
  Conway `randomnessStabilisationWindow` (4k/f = 172 800) here, which extends the horizon by
  43 200 slots and lets the node validate headers against a ledger view the Haskell node refuses to
  compute (PRA-48). The mirror trap — the one this finding itself made before the 2026-09-07 review
  — is treating the wait as *unconditional*: a peer offering a chain with a slot gap wider than one
  forecast window must be disconnected, not waited on forever (HDR-29).
- **Evidence**: `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/SupportsProtocol.hs:51-77`
  (the **TPraos** instance; the **Praos** instance, which covers Babbage onward, is a separate copy
  of the same logic at `:100-127` — cite both, as SEL-39 does)
  ```haskell
  ledgerViewForecastAt cfg ledgerState = Forecast at $ \for ->
    if | NotOrigin for == at -> return $ … currentForecast …
       | for < maxFor -> return $ futureLedgerView for
       | otherwise -> throwError $ OutsideForecastRange {…}
    where … maxFor = addSlots swindow $ succWithOrigin at   -- "Exclusive upper bound"
  ```
  and `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1866-1880`
  ```haskell
        case runExcept $ forecastFor forecast slot of
          Right ledgerView -> Just ledgerView
          Left OutsideForecastRange{} -> Nothing   -- wait for our chain to advance
  ```
  the `Nothing` branch that consumes it — `checkPreferTheirsOverOurs` *then* `retry` — at `:1814-1817`.
- **Consequence if wrong**: rejects a header the network accepts (and cannot sync), or selects a
  different chain by validating against an unauthorised ledger view.
- **Test vector**: ledger tip at slot `s`, mainnet `k = 2160`, `f = 1/20`, `stabilityWindow = 129600`.
  A header at slot `s + 129600` **is** forecastable and proceeds to `validateHeader`. A header at
  slot `s + 129601` returns `OutsideForecastRange { outsideForecastAt = At s, outsideForecastMaxFor
  = s + 129601, outsideForecastFor = s + 129601 }`, and what happens next depends on the candidate:
  while the peer's fragment is still preferable to our selection the client **waits** — no exception
  is raised and the connection stays up; once it is not, the same header **disconnects** the peer
  with `CandidateTooSparse` (HDR-29). Both dispositions must be exercised; a harness that asserts
  only the first will pass a Java node that can never disconnect a sparse-chain peer.
- **Existing golden data**: NONE.

---

## Stage 2 — `validateEnvelope`

### HDR-07: Block number is **strict successor equality**, not monotonicity — and it is the *first* check of all
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07; sharpens SEL-20
- **Deviation**: MUST-INHERIT — successor equality on `blockNo` is the first acceptance predicate of all, and `blockNo` is also the primary key of the chain order.
- **Applies to**: all eras. Shelley-based blocks take the default (`succ`); Byron overrides it for
  EBBs (HDR-15); the HFC falls back to `succ` across an era boundary (SEL-24)
- **Behaviour**: `unless (actualBlockNo == expectedBlockNo)` where
  `expectedBlockNo = expectedNextBlockNo p (annTipInfo tip) (getTipInfo hdr) (annTipBlockNo tip)`
  and the Shelley default is `succ`. `==`, not `>=`, not `>`. At `Origin`,
  `expectedBlockNo = expectedFirstBlockNo p`, which for Cardano resolves through the HFC to Byron's
  `BlockNo 0`. This is the **first** predicate in `validateEnvelope`, ahead of the slot check and
  the previous-hash check.
- **Naive-implementation trap**: "monotonically increasing" — a natural reading of a chain
  invariant, and it is wrong in both directions: `tipBlockNo + 2` must be rejected, and (for Byron)
  `tipBlockNo` itself must sometimes be accepted. The second trap is doing this check *after* the
  previous-hash check, which is the intuitive order (identify the parent, then check continuity) and
  reports the wrong error for a header that is wrong in both ways.
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:377-380`
  ```haskell
  validateEnvelope cfg ledgerView oldTip hdr = do
    unless (actualBlockNo == expectedBlockNo) $
      throwError $ UnexpectedBlockNo expectedBlockNo actualBlockNo
  ```
  defaults at `:312-324`; `Origin` case at `:418-427`.
- **Consequence if wrong**: rejects a header the network accepts, or accepts a chain with a gap in
  its block numbering, which then diverges in chain selection because `blockNo` is the primary key
  of the chain order (SEL-01).
- **Test vector**: tip at `BlockNo 100`, `SlotNo 500`, hash `H`. A header with `blockNo = 101`,
  `slot = 501`, `prevHash = BlockHash H` is **accepted**. The same header with `blockNo = 102` is
  **rejected** with `UnexpectedBlockNo (BlockNo 101) (BlockNo 102)`; with `blockNo = 100` it is
  rejected with `UnexpectedBlockNo (BlockNo 101) (BlockNo 100)`.
- **Existing golden data**: NONE dedicated; `ol/ouroboros-consensus/test/consensus-test/Test/Consensus/HeaderValidation.hs`
  exercises the module.

---

### HDR-08: Slot monotonicity is `>=` against `succ(tipSlot)` — strict for every Shelley-based era, non-strict only for a Byron EBB
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07; sharpens SEL-21 with the per-era
  resolution
- **Deviation**: MUST-INHERIT — the per-era strictness decides whether a second header in the tip's own slot is accepted on the same chain.
- **Applies to**: Shelley through Dijkstra: strict (`hdrSlot > tipSlot`). Byron: non-strict exactly
  when the tip is an EBB and the new header is not
- **Behaviour**: `unless (actualSlotNo >= expectedSlotNo)` with
  `expectedSlotNo = minimumNextSlotNo p …`, whose default is `succ`. Composing: for Shelley-based
  blocks the predicate is `hdrSlot >= tipSlot + 1`, i.e. **strictly increasing**. The `>=` (rather
  than `==`) is what permits gaps: empty slots are normal and a header may skip any number of them.
  At `Origin` the bound is `minimumPossibleSlotNo p = SlotNo 0`, so a first header at slot 0 is
  legal. This is the **second** predicate, after the block number and before the previous hash.
- **Naive-implementation trap**: implementing the *ledger's* `prtlSeqChecks` instead (HDR-13), which
  checks the slot first and uses `sL < slot` — the same predicate but in the wrong position, so a
  header that is wrong in both slot and block number reports the wrong error. The other trap is
  `==` (rejecting legal gaps).
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:381-383`
  ```haskell
    unless (actualSlotNo >= expectedSlotNo) $
      throwError $ UnexpectedSlotNo expectedSlotNo actualSlotNo
  ```
  defaults `:330-342`; Shelley takes them wholesale —
  `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:742-744`
  ```haskell
  instance ShelleyCompatible proto era => BasicEnvelopeValidation (ShelleyBlock proto era)
  -- defaults all OK
  ```
- **Consequence if wrong**: accepts a second header in the tip's own slot on the same chain (a chain
  the network rejects), or rejects a legal gap.
- **Test vector**: Shelley tip at `SlotNo 500`, `BlockNo 100`. A header at `slot = 501, blockNo = 101`
  is **accepted**; at `slot = 900, blockNo = 101` **accepted** (gaps are legal); at `slot = 500,
  blockNo = 101` **rejected** with `UnexpectedSlotNo (SlotNo 501) (SlotNo 500)`.
- **Existing golden data**: NONE dedicated.

---

### HDR-09: At genesis the previous-hash check compares *constructors only* — there is no genesis hash to match
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the constructor-only comparison decides whether the chain's first block is accepted, and whether a mid-chain header may claim genesis parentage.
- **Applies to**: all eras
- **Behaviour**: `checkPrevHash'` is a three-case function on the pair
  `(WithOrigin (HeaderHash blk), ChainHash blk)`:
  ```
  (Origin,      GenesisHash)  -> True     -- no bytes compared
  (NotOrigin h, BlockHash h') -> h == h'
  _                           -> False    -- mixed constructors always fail
  ```
  So at `Origin` the *only* requirement is that the header's `prev_hash` field is CBOR `null`
  (`PrevHash = GenesisHash`); the value of any hash in it is irrelevant because such a header is
  rejected outright. Symmetrically, a header carrying `null` when the tip is not `Origin` is
  rejected. Position: **third**, after the block number and slot.
- **Naive-implementation trap**: inventing a "genesis hash" constant (32 zero bytes, or the hash of
  the genesis file) and comparing against it. Every Shelley-era `prev_hash` is a real hash and the
  Byron genesis EBB carries `null`; a constant would either reject the real first block or accept a
  forged one.
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:384-397`
  ```haskell
    unless (checkPrevHash' (annTipHash <$> oldTip) actualPrevHash) $
      throwError $ UnexpectedPrevHash (annTipHash <$> oldTip) actualPrevHash
   where
    checkPrevHash' Origin GenesisHash = True
    checkPrevHash' (NotOrigin h) (BlockHash h') = h == h'
    checkPrevHash' _ _ = False
  ```
- **Consequence if wrong**: rejects the first block of the chain, or accepts a header that claims
  genesis parentage mid-chain.
- **Test vector**: tip `Origin`. A header with `prev_hash = null` (`f6`) is **accepted** by this
  predicate; a header with `prev_hash = <32 bytes of 0x00>` is **rejected** with
  `UnexpectedPrevHash Origin (BlockHash 0000…)`. Conversely, tip `NotOrigin H`: a header with
  `prev_hash = H` is accepted, `prev_hash = null` is rejected with `UnexpectedPrevHash (NotOrigin H)
  GenesisHash`.
- **Existing golden data**: NONE dedicated; PRA-18 records the related `prevHashToNonce GenesisHash
  = NeutralNonce`.

---

### HDR-10: `validateEnvelope`'s five stages, and which failures mask which
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07; sharpens SEL-20 by naming the
  masking behaviour
- **Deviation**: MECHANISM-FREE — every stage rejects the same headers; which failure masks which changes the reported error and the peer-punishment decision, not acceptance.
- **Applies to**: all eras
- **Behaviour**: `validateEnvelope` is a plain `Except`, so it **short-circuits at the first
  failure**. The five stages, in order:
  1. `UnexpectedBlockNo` (HDR-07)
  2. `UnexpectedSlotNo` (HDR-08)
  3. `UnexpectedPrevHash` (HDR-09)
  4. `CheckpointMismatch` (SEL-64) — fires only when `blockNo hdr` is a key of the configured
     checkpoint map; keyed on block number, compared on header hash
  5. `OtherHeaderEnvelopeError` = `additionalEnvelopeChecks`, which for Cardano is the HFC's era
     match (`HardForkEnvelopeErrWrongEra`, SEL-23) followed by the matched era's own
     `envelopeChecks` (HDR-11, HDR-12).
  A header that is simultaneously (a) from the wrong era, (b) at the wrong block number and (c)
  over the header-size limit reports **only** `UnexpectedBlockNo`. A header from the wrong era with
  a correct block number, slot and prev hash reports `HardForkEnvelopeErrWrongEra` and never the
  size failure.
- **Naive-implementation trap**: computing all five and reporting the "most serious", or reporting
  the era mismatch first because it seems like a precondition for the others. It is not: block
  number, slot and previous hash are checked era-independently against the annotated tip, before
  anything looks at which era the header claims to be from.
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:377-389`
  ```haskell
    unless (actualBlockNo == expectedBlockNo) $ …
    unless (actualSlotNo >= expectedSlotNo)  $ …
    unless (checkPrevHash' …)                $ …
    validateIfCheckpoint (topLevelConfigCheckpoints cfg) hdr
    withExcept OtherHeaderEnvelopeError $ additionalEnvelopeChecks cfg ledgerView hdr
  ```
  HFC era match at `.../HardFork/Combinator/Ledger.hs:375-390`; Shelley delegation at
  `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:751-752`.
- **Consequence if wrong**: reports a different failure to the peer for the same header — observably
  different, and it changes the ChainSync client's punishment decision.
- **Test vector**: tip is Babbage at `BlockNo 100`. Submit a **Conway** header with `blockNo = 102`,
  correct slot and prev hash: must report `UnexpectedBlockNo (BlockNo 101) (BlockNo 102)`. Fix the
  block number to `101` and resubmit: must now report
  `OtherHeaderEnvelopeError (HardForkEnvelopeErrWrongEra …)`.
- **Existing golden data**: NONE dedicated.

---

### HDR-11: Both size checks in the envelope are inclusive (`<=`), and the body-size check compares the header's **declared** size against the ledger view's maximum
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07; gives PRA-32 its straddles and its
  interaction with PRA-33
- **Deviation**: MUST-INHERIT — both comparisons are inclusive and real blocks sit exactly on the limit, so `<` rejects blocks the network accepts.
- **Applies to**: TPraos and Praos alike (`envelopeCheck` is shared)
- **Behaviour**: Two of the three envelope-check predicates are sizes:
  - `ehvHeaderSize <= fromIntegral (ccMaxBHSize ccd)` — `ehvHeaderSize` is `originalBytesSize hdr`,
    the length of the **received header CBOR**, an `Int`; `ccMaxBHSize` is a `Word16` from the
    ledger view (`plvMaxHeaderSize` in Praos, `tplvChainChecks` in TPraos).
  - `ehvBodySize <= ccMaxBBSize ccd` — `ehvBodySize` is the header's **declared** `block_body_size`
    field (`Word32`), *not* the actual body, which the header check has no access to. Both `Word32`.
  Because the two body-size checks live in different stages against different quantities, the
  accept/reject matrix has four cells (with `M = ccMaxBBSize`):

  | declared | actual | envelope (header time) | BBODY (block time) |
  |---|---|---|---|
  | `M`     | `M`     | pass | pass |
  | `M`     | `M+1`   | pass | `WrongBlockBodySizeBBODY (Mismatch M+1 M)` |
  | `M+1`   | `M+1`   | `BlockSizeTooLarge (M+1) M` | not reached |
  | `M+1`   | `M`     | `BlockSizeTooLarge (M+1) M` | not reached |

  A body that is over the limit but *declares* itself at the limit therefore passes header
  validation and is only caught when the block itself is fetched and applied. That is the intended
  design (the header cannot see the body), and it is the reason the ChainSync and BlockFetch
  verdicts for such a block differ.
- **Naive-implementation trap**: `<` instead of `<=` on either (rejects the exactly-maximal block
  the network accepts); comparing the *actual* body size at header time (a Java node with the whole
  block in hand will be tempted to, and will then reject a header the network accepts); measuring
  the header by re-encoding rather than by the received byte length (PRA-27: the KES signature is
  over an encoding at the header's own declared protocol version, so a re-encoding at a different
  version has a different length).
- **Evidence**: `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/EnvelopeChecks.hs:86-91`
  ```haskell
    unless (ehvHeaderSize <= fromIntegral @Word16 @Int (ccMaxBHSize ccd)) $
      throwError $ HeaderSizeTooLarge ehvHeaderSize (ccMaxBHSize ccd)
    unless (ehvBodySize <= ccMaxBBSize ccd) $
      throwError $ BlockSizeTooLarge ehvBodySize (ccMaxBBSize ccd)
  ```
  quantities bound at `.../Shelley/Protocol/TPraos.hs:66-77` (`ehvBodySize = SL.bsize bhb`) and
  `.../Shelley/Protocol/Praos.hs:59-75` (`ehvBodySize = hbBodySize body`).
- **Consequence if wrong**: rejects a header the network accepts (`<` instead of `<=`, at exactly
  the limit — which real blocks hit), or accepts an over-sized block.
- **Test vector**: `maxBBSize = 90112`. A header declaring `block_body_size = 90112` is **accepted**
  by the envelope; declaring `90113` is **rejected** with `BlockSizeTooLarge 90113 90112`. Separately,
  `maxBHSize = 1100`: the golden `Header_Shelley` (996 bytes) passes, and with `maxBHSize = 996` it
  still passes, with `maxBHSize = 995` it fails `HeaderSizeTooLarge 996 995`.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Header_*`.

---

### HDR-12: The obsolete-node check is inclusive, is the **first** of the three era envelope checks, and its right-hand side is a node-configuration constant (11, or 12 with experimental hard forks)
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07; sharpens PRA-31 / SEL-26 with the
  boundary and the concrete value
- **Deviation**: MUST-INHERIT — the inclusive obsolete-node bound decides when the node stops accepting headers at all, and its right-hand side is a configuration constant Bean must match.
- **Applies to**: TPraos (reads the **header's** `bprotver` major) and Praos (reads the **ledger
  view's** `plvProtocolVersion` major)
- **Behaviour**: `unless (ehvProtVer <= maxpv) $ throwError $ ObsoleteNode ehvProtVer maxpv`. `<=`,
  inclusive. `maxpv = MaxMajorProtVer (pvMajor cardanoProtocolVersion)`, which cardano-node sets to
  `natVersion @11` normally and `natVersion @12` when `npcExperimentalHardForksEnabled`. It runs
  *before* both size checks, so a header that is both from a too-new protocol version and oversized
  reports `ObsoleteNode`.
  Note that in TPraos the ledger view's own protocol version is fetched into
  `ccProtocolVersion (tplvChainChecks lv)` and then **never read** — `envelopeCheck` takes
  `ehvProtVer` as a separate argument, which TPraos fills from the header. In Praos the same field
  is read, because `ehvProtVer` is taken from `plvProtocolVersion lv`.
- **Naive-implementation trap**: hard-wiring the node's supported version to the era's
  `eraProtVerHigh`, or reading the header's version in Praos (where the header field is present but
  is *not* what the check consults — it is instead consulted by Conway's `HeaderProtVerTooHigh`,
  HFK-51, in a different stage entirely).
- **Evidence**: `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Protocol/EnvelopeChecks.hs:83-85`
  ```haskell
    unless (ehvProtVer <= maxpv) $ throwError $ ObsoleteNode ehvProtVer maxpv
  ```
  `cn/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:192-194`
  ```haskell
  , Consensus.cardanoProtocolVersion = if npcExperimentalHardForksEnabled
                                       then ProtVer (natVersion @12) 0
                                       else ProtVer (natVersion @11) 0
  ```
  and `ol/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:673-674`.
- **Consequence if wrong**: the node keeps validating after the network has moved past the version
  it understands (accepts blocks it cannot interpret), or refuses the current chain.
- **Test vector**: default configuration, `maxpv = 11`. Praos era, ledger view at `ProtVer 11 0`:
  every header is accepted by this predicate. Advance the ledger view to `ProtVer 12 0`: **every**
  header, including a perfectly-formed one, is rejected with `ObsoleteNode 12 11`. Restart with
  `--experimental-hard-forks-enabled` and the same header is accepted.
- **Existing golden data**: NONE dedicated.

---

### HDR-13: The ledger's own sequence check (`prtlSeqChecks`) is **not** run by the node — and its order is different from the one that is
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MECHANISM-FREE — `prtlSeqChecks` is not run by the node, so it changes no verdict; only which failure a doubly-wrong header reports.
- **Applies to**: all Shelley-based eras
- **Behaviour**: `cardano-ledger` defines `prtlSeqChecks`, which checks, in this order:
  `sL < slot` (`WrongSlotIntervalPrtclSeq`), then `bL + 1 == bn` (`WrongBlockNoPrtclSeq`), then
  `ph == bheaderPrev bhb` (`WrongBlockSequencePrtclSeq`). This is the function the Shelley
  specification's `CHAIN` rule uses. **The node never calls it.** Its only call site in either
  repository is the ledger's own test-suite `CHAIN` rule. The node's equivalent is consensus's
  `validateEnvelope`, whose order is block number → slot → previous hash — the *first two swapped*
  relative to the specification. `prtlSeqChecks` is also written in `MonadError` and `throwError`s
  (`Prtcl.hs:222-233`), so it reports **one** failure, unlike the accumulating STS rules around it
  (HDR-14) — the other half of why a specification-derived implementation diverges here.
- **Naive-implementation trap**: implementing from the Shelley specification / the ledger's `CHAIN`
  rule. The three predicates are individually identical (up to `sL < slot` vs `slot >= sL + 1`,
  which agree for `SlotNo`), but a header wrong in both slot and block number reports
  `WrongSlotIntervalPrtclSeq` in the specification and `UnexpectedBlockNo` in the node. There is
  also no `PrtlSeqFailure` constructor anywhere in the node's error type.
- **Evidence**: `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Prtcl.hs:227-233`
  ```haskell
  prtlSeqChecks lab bh = case lab of
    Origin -> pure ()
    At (LastAppliedBlock bL sL _) -> do
      unless (sL < slot) . throwError $ WrongSlotIntervalPrtclSeq sL slot
      unless (bL + 1 == bn) . throwError $ WrongBlockNoPrtclSeq lab bn
      unless (ph == bheaderPrev bhb) . throwError $ WrongBlockSequencePrtclSeq ph (bheaderPrev bhb)
  ```
  its only call site: `cl/eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/Rules/Chain.hs:324`.
  The node's path is `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:377-386`.
- **Consequence if wrong**: reports a different failure for the same header — no chain divergence by
  itself, but every conformance vector on a doubly-wrong header disagrees.
- **Test vector**: tip `(bL = 100, sL = 500, hash H)`. Header with `blockNo = 100`, `slot = 500`,
  `prevHash = H`: the node reports `UnexpectedBlockNo (BlockNo 101) (BlockNo 100)`; the
  specification's `prtlSeqChecks` would report `WrongSlotIntervalPrtclSeq 500 500`. A Java node must
  produce the former.
- **Existing golden data**: NONE.

---

## Stage 3 — the protocol check (`updateChainDepState`)

### HDR-14: Praos reports **one** protocol failure; TPraos reports **all** of them, and the list order is set by an accumulate-then-reverse-per-nesting-level rule
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the accumulate-and-re-reverse algebra and the
  worked example are confirmed, but the era boundary was wrong: **Alonzo runs TPraos**, and Praos
  begins at **Babbage** (`ol/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Block.hs:248-256`);
  sharpens PRA-35 and generalises PRA-49
- **Deviation**: MECHANISM-FREE — both families reject the same headers; the number of failures and their order differ.
- **Applies to**: TPraos (Shelley, Allegra, Mary, **Alonzo**) vs Praos (**Babbage** onward). The
  block-type list at `Cardano/Block.hs:248-256` is the authority: `ShelleyBlock (TPraos c) AlonzoEra`,
  `ShelleyBlock (Praos c) BabbageEra`. Agrees with PRA-21, PRA-35, PRA-49
- **Behaviour**: The two protocols do not merely order their checks differently (PRA-35) — they have
  different *failure algebras*:
  - **Praos** (Babbage+): `ValidationErr (Praos c) = PraosValidationErr c`, a single constructor.
    `updateChainDepState` is a plain `Except` do-block, so the first failing predicate throws and
    everything after it is skipped. A header with a bad opcert counter *and* a bad leader value
    yields exactly `CounterTooSmallOCERT`.
  - **TPraos** (Shelley–Alonzo): `ValidationErr (TPraos c) = ChainTransitionError c`, which wraps a
    `NonEmpty (PredicateFailure (PRTCL c))`. The STS interpreter's `Predicate` clause **accumulates**
    and carries on; `SubTrans` runs the sub-rule even when the parent is already failing. So the
    same doubly-bad header yields a **two-element** list.

  The list order follows from two mechanics in `applyRuleInternal`, and it is not simply
  "chronological" or "reverse chronological":
  - a failing `Predicate` **prepends** its errors → within one rule's own predicates the order is
    reverse chronological;
  - a `SubTrans` prepends the sub-rule's already-accumulated list **one element at a time in that
    list's order** → each nesting level **re-reverses** the sub-rule's list.

  Worked out for the TPraos nesting `PRTCL → OVERLAY → OCERT`, for a header that fails both the
  leader-value check (in `OVERLAY`) and the counter check (in `OCERT`):
  ```
  OCERT   acc = [CounterTooSmallOCERT]
  OVERLAY acc = [OcertFailure (CounterTooSmallOCERT), VRFLeaderValueTooBig]   -- SubTrans prepended
  PRTCL   acc = [OverlayFailure (VRFLeaderValueTooBig),
                 OverlayFailure (OcertFailure (CounterTooSmallOCERT))]        -- re-reversed
  ```
  So the *observable* `ChainTransitionError` lists the **VRF** failure first. Note that this order
  is *chronological* — the VRF check ran first and is listed first.

  The same algebra gives the **opposite** order when the failures share a nesting level. Three
  failures all inside `OCERT` (`c0 = 10`, `kp = 5`, a bad KES signature, `m = 5`, `n = 4`):
  ```
  OCERT   [KESBeforeStartOCERT] → [InvalidKesSignatureOCERT, KESBeforeStartOCERT]
          → [CounterTooSmallOCERT, InvalidKesSignatureOCERT, KESBeforeStartOCERT]
  OVERLAY → [OcertFailure KESBeforeStart, OcertFailure InvalidKes, OcertFailure CounterTooSmall]
  PRTCL   → [OverlayFailure (OcertFailure CounterTooSmall),
             OverlayFailure (OcertFailure InvalidKes),
             OverlayFailure (OcertFailure KESBeforeStart)]
  ```
  — reverse chronological at the top. So the observable order depends on how the failures are
  distributed across nesting levels, and no blanket rule ("chronological", "newest first")
  reproduces it. Contrast `BBODY` (HDR-23), whose own predicates come out reverse-chronological but
  whose `LEDGERS` contribution is **chronological by transaction**, because `LEDGERS` sub-transitions
  once per transaction and BBODY's own `SubTrans` re-reverses that list.
- **Naive-implementation trap**: a single unified "first failure wins" model. It is right for
  Babbage-onward and wrong for Shelley/Allegra/Mary/**Alonzo**, where a Java node returning one
  error where Haskell returns two is observably different on every replayed negative vector in those
  four eras — Alonzo included, which is the trap this file itself fell into before the 2026-09-07
  review. The
  ordering is the second trap: neither "append in the order the checks ran" nor a blanket "reverse
  it" reproduces the list, and the error's CBOR encoding is order-sensitive.
- **Evidence**: `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:479-494`
  (an `Except` do-block; `type ValidationErr (Praos c) = PraosValidationErr c` at `:403`) vs
  `.../Protocol/TPraos.hs:313` (`type ValidationErr (TPraos c) = SL.ChainTransitionError c`) and
  `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/API.hs:503-504`
  ```haskell
  newtype ChainTransitionError c
    = ChainTransitionError (NonEmpty (PredicateFailure (STS.Prtcl.PRTCL c)))
  ```
  accumulation at `cl/libs/small-steps/src/Control/State/Transition/Extended.hs:703-723`
  ```haskell
    runClause (Predicate cond orElse val) =
      case vp of
        ValidateNone -> pure val
        _ -> case cond of
          Success x -> pure x
          Failure errs -> modify (first (map orElse (reverse (NE.toList errs)) <>)) >> pure val
    …
    runClause (SubTrans (subCtx …) next) = do
      …
      traverse_ (\a -> modify (first (a :))) $ wrapFailed @sub @s <$> sfails
  ```
  no further reversal happens at the top — `applySTSOptsEither` (`:598-608`) just splits the
  accumulator into a `NonEmpty` in place. The two `wrapFailed`s that build the nesting:
  `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:291`
  (`wrapFailed = OcertFailure`) and `.../Rules/Prtcl.hs:189` (`wrapFailed = OverlayFailure`).
  The single line that makes the Praos side short-circuit is easy to miss: the `?!` in
  `Praos.hs` is **not** the `small-steps` operator but a locally defined
  `(?!) :: Bool -> e -> Except e ()` at
  `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:792`
  (and `(?!:)` at `:797`). A reader who recognises `?!` from `small-steps` will draw the wrong
  conclusion about accumulation on the Praos path.
  The era assignment: `ol/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Block.hs:248-256`
  ```haskell
    '[ ShelleyBlock (TPraos c) ShelleyEra
     , ShelleyBlock (TPraos c) AllegraEra
     , ShelleyBlock (TPraos c) MaryEra
     , ShelleyBlock (TPraos c) AlonzoEra
     , ShelleyBlock (Praos c) BabbageEra
     , ShelleyBlock (Praos c) ConwayEra
     , ShelleyBlock (Praos c) DijkstraEra
  ```
- **Consequence if wrong**: reports a different error (or a different number of errors, or the same
  errors in a different order) than the network for the same header. No chain divergence by itself.
- **Test vector**: a **Mary** header with both a stale opcert counter (`m > n`) and a leader value
  above threshold must yield
  `ChainTransitionError (OverlayFailure (VRFLeaderValueTooBig …) :| [OverlayFailure (OcertFailure
  (CounterTooSmallOCERT m n))])` — two elements, VRF first. An **Alonzo** header must behave the
  same way (Alonzo is TPraos). The equivalent **Babbage** header must yield the single
  `CounterTooSmallOCERT` (Praos runs KES/opcert before VRF, PRA-35) — this is exactly PRA-35's
  vector, and the two files must not disagree about which era is which.
- **Existing golden data**: `ol/ouroboros-consensus-protocol/src/unstable-protocol-testlib/Test/Ouroboros/Consensus/Protocol/Praos/Header.hs:240-260`
  (`expectedError` per mutation, Praos side only).

---

### HDR-15: The TPraos overlay branch is chosen **before** any VRF or opcert work, and a non-active overlay slot fails unconditionally
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07 — with the era list widened to include Alonzo, per
  the file-wide TPraos/Praos correction (HDR-14); sharpens PRA-36/PRA-37 with the
  pipeline position
- **Deviation**: MUST-INHERIT — the overlay branch decides whether a slot may be used at all, before any VRF or opcert work is done.
- **Applies to**: TPraos only (Shelley, Allegra, Mary, **Alonzo** — HDR-14), and only while `d > 0`
- **Behaviour**: `overlayTransition` computes `firstSlotNo` for the header's slot and then branches
  on `lookupInOverlaySchedule firstSlotNo gkeys d asc slot`:
  - `Nothing` (not an overlay slot) → `praosVrfChecks`: pool lookup, VRF-key match, the two VRF
    proofs, leader value.
  - `Just NonActiveSlot` → `failBecause (NotActiveSlotOVERLAY slot)`. **No VRF check runs at all.**
    Any header in such a slot fails, whatever its contents.
  - `Just (ActiveSlot gkey)` → the genesis-delegate path: `UnknownGenesisKeyOVERLAY` if the key is
    not in `GenDelegs`, then `vkh == coerceKeyRole genDelegsKey ?! WrongGenesisColdKeyOVERLAY`, then
    `pbftVrfChecks` — which checks the VRF key against the *genesis delegate's* registered VRF hash
    and verifies both VRF proofs, but does **not** apply the leader-value threshold. In an overlay
    active slot the leader value is unconstrained.
  Only after the branch completes does `trans @(OCERT c)` run.
- **Naive-implementation trap**: applying the stake-based leader check in overlay slots. In an
  overlay active slot a genesis delegate leads with certainty and the `bheaderL` value is *not*
  compared against anything; a Java node that compares it will reject roughly `d` of all
  Shelley-era blocks. The mirror trap is omitting the `NonActiveSlot` rejection, which accepts a
  block in a slot the network reserves for nobody.
- **Evidence**: `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:263-282`
  ```haskell
        case lookupInOverlaySchedule firstSlotNo gkeys dval asc slot :: Maybe OBftSlot of
          Nothing -> praosVrfChecks eta0 pd asc bhb ?!: id
          Just NonActiveSlot -> failBecause $ NotActiveSlotOVERLAY (bheaderSlotNo bhb)
          Just (ActiveSlot gkey) -> case Map.lookup gkey genDelegs of …
        …
        trans @(OCERT c) $ TRC (oce, cs, bh)
  ```
  `pbftVrfChecks` at `:228-236` (no leader-value comparison); `praosVrfChecks` at `:203-214` (has one).
- **Consequence if wrong**: rejects a header the network accepts (every overlay block), or accepts
  one in a slot nobody may use.
- **Test vector**: `d = 1/2`, `f = 1/20` so `ascInv = 20`, epoch first slot `S`, 7 genesis keys.
  A header at a slot classified `NonActiveSlot` must be **rejected** with `NotActiveSlotOVERLAY`
  even with a perfectly valid VRF proof and leader value 0. A header at a slot classified
  `ActiveSlot g`, signed by `g`'s delegate, with a leader value of `certNatMax - 1` (i.e. the worst
  possible) must be **accepted**.
- **Existing golden data**: NONE dedicated.

---

### HDR-16: Praos's opcert checks run in a fixed six-step order, and two of them straddle the counter
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the six steps, their order and both straddles are
  confirmed, but the era label was wrong: Praos begins at **Babbage**, not Alonzo
  (`ol/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Block.hs:248-256`,
  HDR-14); gives PRA-21/PRA-22/PRA-23 their straddles and their order
- **Deviation**: MUST-INHERIT — the six-step opcert order and its two straddles are header acceptance predicates, and an over-incremented counter is a key-compromise signal that must reject.
- **Applies to**: Praos (**Babbage** onward). TPraos (Shelley–**Alonzo**) runs the same list minus
  step 6 (PRA-21)
- **Behaviour**: With `kp = floor(slot / slotsPerKESPeriod)` (PRA-24, MEM-28), `c0` the certificate's
  start period, `n` its counter and `m` the chain's recorded counter for this issuer:
  1. `c0 <= kp` else `KESBeforeStartOCERT c0 kp` — inclusive: `kp == c0` is legal.
  2. `kp < c0 + maxKESEvo` else `KESAfterEndOCERT kp c0 maxKESEvo` — **strict**: `kp == c0 +
     maxKESEvo` is the first rejected period. Half-open `[c0, c0 + maxKESEvo)`.
  3. `verifySignedDSIGN vkcold (ocertToSignable oc) tau` else `InvalidSignatureOCERT n c0`.
  4. `verifySignedKES () vk_hot t hvSigned hvSignature` with `t = kp - c0` else
     `InvalidKesSignatureOCERT`.
  5. `currentIssueNo` — `Nothing` → `NoCounterForKeyHashOCERT hk`; the lookup falls back to `Just 0`
     when the issuer is a *key of the pool distribution* (PRA-22).
  6. `m <= n` else `CounterTooSmallOCERT m n`, then `n <= m + 1` else `CounterOverIncrementedOCERT
     m n`. The admissible set is exactly `{m, m+1}` — a **two-sided** bound.
  The counter state `praosStateOCertCounters` is updated with `Map.insert hk n` on *every* accepted
  header, so the bound is relative to the immediately preceding block by the same issuer **on this
  chain**, not to any global counter.
- **Naive-implementation trap**: treating the counter as monotone (`m <= n` only) — correct for
  TPraos, wrong for Praos. And treating the KES window as closed at both ends: `kp == c0 +
  maxKESEvo` must be rejected, which is exactly the period at which a pool's certificate expires and
  the operator is expected to have rotated.
- **Evidence**: `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:634-671`
  ```haskell
    c0 <= kp ?! KESBeforeStartOCERT c0 kp
    kp_ < c0_ + fromIntegral praosMaxKESEvo ?! KESAfterEndOCERT kp c0 praosMaxKESEvo
    …
    case currentIssueNo of
      Nothing -> throwError $ NoCounterForKeyHashOCERT hk
      Just m -> do
        m <= n ?! CounterTooSmallOCERT m n
        n <= m + 1 ?! CounterOverIncrementedOCERT m n
  ```
  counter state update at `:522-523` (`praosStateOCertCounters = Map.insert hk n $ …`);
  TPraos's shorter list at `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/OCert.hs:101-107`.
- **Consequence if wrong**: accepts a header the network rejects (an over-incremented counter is a
  key-compromise signal), or rejects a legal rotation.
- **Test vector**: mainnet `maxKESEvo = 62`, `slotsPerKESPeriod = 129600`. Certificate with `c0 = 10`,
  chain counter `m = 5`.
  - KES window: a header at slot `72 * 129600 - 1 = 9331199` gives `kp = 71 = c0 + 61` → **accepted**;
    at slot `72 * 129600 = 9331200` gives `kp = 72 = c0 + 62` → **rejected**,
    `KESAfterEndOCERT (KESPeriod 72) (KESPeriod 10) 62`.
  - Counter: `n = 6` → **accepted** (`5 <= 6 <= 6`); `n = 7` → **rejected**,
    `CounterOverIncrementedOCERT 5 7`; `n = 4` → **rejected**, `CounterTooSmallOCERT 5 4`.
  - Same two counter vectors on a **Mary** *or* an **Alonzo** header — both are TPraos: `n = 7` must
    be **accepted** (TPraos has no upper bound), `n = 4` still rejected. Babbage is the first era in
    which `n = 7` is rejected.
- **Existing golden data**: `ol/ouroboros-consensus-protocol/src/unstable-protocol-testlib/Test/Ouroboros/Consensus/Protocol/Praos/Header.hs`.

---

### HDR-17: An issuer absent from the pool distribution fails at the *lookup*, before any VRF arithmetic — including when `f = 1`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07; sharpens PRA-05 / PRA-51
- **Deviation**: MUST-INHERIT — the pool-distribution lookup rejects an unknown issuer before any leader arithmetic, and on an `f = 1` network it is the only test left.
- **Applies to**: Praos and TPraos alike (`praosVrfChecks` mirrors `doValidateVRFSignature`)
- **Behaviour**: `doValidateVRFSignature` opens with `case Map.lookup hk pd of Nothing -> throwError
  $ VRFKeyUnknown hk`. Only in the `Just` branch does it compare the VRF key hash, verify the proof
  and evaluate the leader threshold. Consequences at the edges:
  - **Pool not in the distribution** → `VRFKeyUnknown`, regardless of the VRF proof's validity, the
    leader value, or `f`.
  - **Empty distribution** (`pd = Map.empty`) → *every* header fails `VRFKeyUnknown`, so no chain
    can be extended. This is a total-stall state, not a permissive one.
  - **`f = 1`** → `checkLeaderNatValue` short-circuits to `True` (PRA-05), but only for issuers that
    survived the lookup. `f = 1` does **not** make an unknown pool a leader.
  - **`sigma = 0`** (registered pool with zero stake) → the lookup succeeds, the VRF proof is
    verified, and `checkLeaderNatValue` returns `False` because `recip_q >= 1 == acc'` gives `ABOVE`
    (PRA-06). The failure is `VRFLeaderValueTooBig 〈certNat〉 0 f`, **not** `VRFKeyUnknown`.
  These four are distinguishable, and the error a peer sees differs in each case.
- **Naive-implementation trap**: `sigma = poolDistr.getOrDefault(hk, 0)` followed by the threshold
  test. That collapses "unknown pool" into "zero stake": both are rejected, but with different
  errors, and — critically — it inverts under `f = 1`, where the default-to-zero version *accepts*
  an unknown pool while Haskell rejects it.
- **Evidence**: `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:584-600`
  ```haskell
  doValidateVRFSignature eta0 pd f b = do
    case Map.lookup hk pd of
      Nothing -> throwError $ VRFKeyUnknown hk
      Just (SL.IndividualPoolStake sigma _totalPoolStake vrfHK) -> do
        … vrfHKStake == vrfHKBlock ?! VRFKeyWrongVRFKey …
        VRF.verifyCertified () vrfK (mkInputVRF slot eta0) vrfCert ?! VRFKeyBadProof …
        checkLeaderNatValue vrfLeaderVal sigma f ?! VRFLeaderValueTooBig (bvValue vrfLeaderVal) sigma f
  ```
  TPraos mirror at `cl/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:203-214`;
  the `f = 1` short-circuit at `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:380-388`.
- **Consequence if wrong**: on an `f = 1` network, accepts blocks from pools with no stake at all —
  a chain the network rejects. On any network, reports the wrong error.
- **Test vector**: `f = 1` (`activeSlotVal f == maxBound`). Pool `P` **not** in `pd`, with a valid
  VRF proof: must be **rejected** with `VRFKeyUnknown P`. Insert `P` into `pd` with
  `IndividualPoolStake 0 …` and the identical header must be **accepted** (the `f = 1`
  short-circuit). Now set `f = 1/20`: the same header is **rejected** with
  `VRFLeaderValueTooBig 〈certNat〉 0 (1/20)`.
- **Existing golden data**: NONE dedicated.

---

### HDR-18: `checkLeaderNatValue` has three outcomes, not two — `MaxReached` is a rejection
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07; boundary detail on PRA-01/PRA-04
- **Deviation**: MUST-INHERIT — `MaxReached` is a rejection, so a two-valued leader check accepts headers the network rejects.
- **Applies to**: all eras
- **Behaviour**: The leader predicate is
  ```haskell
  checkLeaderNatValue bn σ f =
    if activeSlotVal f == maxBound then True
    else case taylorExpCmp 3 recip_q x of
      ABOVE _ _ -> False
      BELOW _ _ -> True
      MaxReached _ -> False
  ```
  with `recip_q = certNatMax / (certNatMax - certNat)` as a `FixedPoint` (or `certNatMax` itself in
  the degenerate `certNat == certNatMax` branch, PRA-52) and `x = -σ * activeSlotLog f`.
  Boundaries, all with the sign conventions of PRA-03 (round toward negative infinity):
  - `σ = 0` → `x = 0`, `exp(0) = 1`, `recip_q >= 1`, comparison is `>=` → `ABOVE` → **not** a leader.
  - `σ = 1` → the test reduces to `certNat / certNatMax < f`, but computed through the three-term
    Taylor comparison, so values within the error band return `MaxReached` and are **rejected**.
  - `f = 1` → the whole computation is skipped and the answer is unconditionally `True`.
  - `certNat = certNatMax` → `certNatMax - certNat = 0`, the `nonZero` guard fails, and `recip_q`
    becomes `fromIntegral certNatMax` rather than a division (PRA-52).
- **Naive-implementation trap**: implementing `p < 1 - (1-f)^σ` with `double`. It agrees with the
  Haskell almost everywhere and disagrees on exactly the headers that sit in the Taylor error band —
  which is where an adversary would aim.
- **Evidence**: `cl/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:380-402`
  (quoted above; `recip_q`/`x` at `:395-401`).
- **Consequence if wrong**: accepts a header the network rejects, or vice versa — a direct fork.
- **Test vector**: `σ = 0`, any `f < 1`, any `certNat`: **rejected** (`VRFLeaderValueTooBig` with
  `sigma = 0`). Same header with `σ` the smallest positive value for which `taylorExpCmp 3` returns
  `BELOW`: **accepted**. And the pair `(f = 1, σ = 0)` → **accepted**, `(f = 1 - ε, σ = 0)` →
  **rejected**: the `f = 1` branch is an exact equality on `activeSlotVal f == maxBound`.
- **Existing golden data**: NONE dedicated.

---

## Stage 4 — the body arrives

### HDR-19: `blockMatchesHeader` is a BlockFetch and storage check, not a ledger rule — the body hash is enforced twice, in two layers, with two different verdicts
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — recording a body mismatch as an invalid block rather than tearing down the connection makes Bean refuse a block the network holds, so which layer's verdict applies is part of the acceptance set.
- **Applies to**: all Shelley-based eras
- **Behaviour**: `blockMatchesHeader hdr blk = hashBlockBody blockBody == pHeaderBodyHash shelleyHdr`
  — the *same* comparison that `BBODY`'s `validateBlockBodyHash` performs, at a different layer:
  - The **BlockFetch client** calls it on every fetched block via
    `BlockFetchConsensusInterface.blockMatchesHeader`. A mismatch is a mini-protocol violation: the
    peer is disconnected and the block never reaches the ChainDB, so its hash is never recorded as
    invalid.
  - **`nodeCheckIntegrity`** (`verifyBlockIntegrity` = `verifyHeaderIntegrity` **&&**
    `blockMatchesHeader`) is wired only into `immCheckIntegrity` / `volCheckIntegrity`, i.e. it
    guards blocks read back *off disk*. It is not part of admission.
  - **`InvalidBodyHashBBODY`** is the ledger verdict, reached only for a block that already passed
    BlockFetch (i.e. one this node forged itself, or one read from disk with the integrity check
    disabled).
  Consequently a body-hash mismatch from a peer is *observed* as a disconnection, and the hash is
  **not** added to the ChainDB's invalid set — so the same peer may re-offer the same header.
- **Naive-implementation trap**: enforcing the body hash only in the ledger rule. A Java node that
  does so accepts the bad block into its block store, records it as invalid, and then rejects the
  *header* on every subsequent ChainSync offer (HDR-04 step 2) — an observably different
  interaction. Conversely, treating `verifyHeaderIntegrity` as validation is wrong in the other
  direction: PRA-41 records that it is strictly weaker than header validation.
- **Evidence**: `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:220-226`
  ```haskell
    blockMatchesHeader hdr blk =
      SL.hashBlockBody blockBody == pHeaderBodyHash shelleyHdr
  ```
  `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Integrity.hs:20-22`;
  wiring at `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Args.hs:203,211`
  and `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/BlockFetch/ClientInterface.hs:161-162`.
- **Consequence if wrong**: a different peer-facing interaction for a corrupt body, and a different
  invalid-block set — which changes which headers are refused later.
- **Test vector**: fetch a block whose body is one byte different from the one the header commits
  to. Expected: the BlockFetch connection is torn down and
  `ChainDB.getIsInvalidBlock (blockHash blk)` remains `Nothing`. Forge the same block locally and
  apply it: expected `InvalidBodyHashBBODY (Mismatch {supplied = <actual>, expected = <header>})`
  and the hash *is* recorded as invalid.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Block_*`
  (positive vectors for the hash itself, per PRA-34).

---

### HDR-20: The ChainDB drops a block before validating it in three cases, and the block-number test is against the **immutable tip's anchor**, weakly
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07; pipeline position for SEL-17
- **Deviation**: MUST-INHERIT — which blocks are dropped before validation decides whether a re-offered block can ever be adopted, and the test is against the immutable tip's anchor, weakly.
- **Applies to**: all eras
- **Behaviour**: `chainSelSync` decides in this order, before anything is written or validated:
  1. `olderThanImmTip hdr immBlockNo` → `IgnoreBlockOlderThanImmTip`. `immBlockNo` is
     `AF.anchorBlockNo curChain`, the block number of the *anchor* of the current `k`-block
     fragment — i.e. the immutable tip. The comparison is weak (SEL-17), with the documented EBB
     exception at equality.
  2. `isMember (blockHash b)` → `IgnoreBlockAlreadyInVolatileDB`, and the promise resolves as
     "written to disk = True".
  3. hash in `cdbInvalid` → `IgnoreInvalidBlock` **and** the peer is punished with
     `InvalidBlockPunishment.BlockItself`.
  4. otherwise: `VolatileDB.putBlock` then `chainSelectionForBlock`.
  None of these is a validity verdict about the block: an *ignored* block is neither accepted nor
  rejected, and case 1 in particular silently discards blocks on forks deeper than `k`.
- **Naive-implementation trap**: reporting "invalid" for case 1. A block older than the immutable
  tip is perfectly valid; it is merely unreachable. A node that records it as invalid will refuse
  its header forever afterwards (HDR-04 step 2) and will diverge from Haskell on any peer that
  legitimately serves an old fork.
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:414-452`
  ```haskell
    | olderThanImmTip hdr immBlockNo -> … IgnoreBlockOlderThanImmTip …
    | isMember (blockHash b) -> … IgnoreBlockAlreadyInVolatileDB …
    | Just (InvalidBlockInfo reason _) <- Map.lookup (blockHash b) invalid -> … IgnoreInvalidBlock …
    | otherwise -> … VolatileDB.putBlock cdbVolatileDB b … chainSelectionForBlock …
  ```
  `immBlockNo = AF.anchorBlockNo curChain` at `:423`; `olderThanImmTip` itself at `:574-581`,
  where the weak comparison and the EBB exception are explicit:
  ```haskell
  olderThanImmTip hdr immBlockNo
    | NotOrigin bNo == immBlockNo, headerToIsEBB hdr == IsEBB = False
    | otherwise = NotOrigin bNo <= immBlockNo
  ```
- **Consequence if wrong**: rejects a header the network accepts on a later re-offer; or wastes
  validation effort on unreachable forks.
- **Test vector**: current chain anchored at `BlockNo 1000` (immutable tip), selection at
  `BlockNo 1002160`. A block with `blockNo = 1000` is **ignored** with `IgnoreBlockOlderThanImmTip`
  and must **not** enter the invalid set. A block with `blockNo = 1001` on a fork is **not** ignored
  and proceeds to validation.
- **Existing golden data**: NONE dedicated.

---

## Stage 5 — applying the block

### HDR-21: When a whole block is applied, the **body is validated before the header** — the opposite of the ChainSync order and of the doc comment
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the code order, the contradicting Haddock and the
  path by which the reason reaches the invalid map are all confirmed, but the claim that the two
  error classes "drive different peer punishment" is **refuted**: punishment never reads the reason
- **Deviation**: MECHANISM-FREE — the block is rejected either way; body-before-header decides only which error class is recorded in the invalid-block map. It does *not* drive peer punishment, which reads only `BlockItself`/`BlockPrefix` — that half of this clause was refuted by review on 2026-09-07.
- **Applies to**: all eras, all blocks; this is the ChainDB's validation path
- **Behaviour**: `ExtLedgerState`'s `applyHelper` is an `Except` do-block that binds the *ledger*
  result first:
  ```haskell
  applyHelper f opts cfg blk TickedExtLedgerState{..} = do
    ledgerResult <- withExcept ExtValidationErrorLedger $ f opts (configLedger …) blk tickedLedgerState
    hdr          <- withExcept ExtValidationErrorHeader $ validateHeader @blk … (getHeader blk) tickedHeaderState
    pure $ …
  ```
  So a block whose header fails validation **and** whose body fails `BBODY` reports
  `ExtValidationErrorLedger`, never `ExtValidationErrorHeader`. This directly contradicts the
  Haddock in the Shelley ledger module, which documents the order as `applyChainTickLedgerResult`,
  then `validateHeader` (envelope + PRTCL), then `applyBlockLedgerResult` (BBODY). The comment is
  the *conceptual* order; the code is the opposite for the last two.
  This means the **same block** is reported two different ways depending on how it arrived:
  - Header over ChainSync, body over BlockFetch: `HeaderError` at stage 2/3, and the body is never
    fetched.
  - Whole block (self-forged, or replayed from disk, or delivered by BlockFetch for a header this
    node already accepted): `ExtValidationErrorLedger` from `BBODY`.
- **Naive-implementation trap**: following the doc comment, or following intuition ("validate the
  header, it's cheap, before you run the transactions"). Either produces `ExtValidationErrorHeader`
  where Haskell produces `ExtValidationErrorLedger`, for every block that is wrong in both ways.
  Since the two are recorded in the ChainDB's invalid-block map under different reasons
  (`ChainSel.hs:1316`, `:1360-1366`) and that reason is exactly what `getIsInvalidBlock` returns and
  what the ChainSync client re-throws as `InvalidBlock point hash reason` (`Client.hs:1663`), the
  class of error is observable to the peer and in the traces. It does **not** change the punishment
  decision: `InvalidBlockPunishment.enact` reads only `BlockItself` vs `BlockPrefix`
  (`ChainSel.hs:1325-1334`) and, for `BlockItself`, the diffusion-pipelining tiebreaker
  (`BlockFetch/ClientInterface.hs:216-224`) — never the reason.
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Ledger/Extended.hs:189-204`
  (quoted above) versus the doc comment at
  `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:590-599`
  ```haskell
  -- + 'applyChainTickLedgerResult': executes the @TICK@ transition
  -- + 'validateHeader':
  --    - 'validateEnvelope': executes the @chainChecks@
  --    - 'updateChainDepState': executes the @PRTCL@ transition
  -- + 'applyBlockLedgerResult': executes the @BBODY@ transition
  ```
  the reason's path into the invalid map at
  `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:1313-1316`
  and `:1360-1366` (`addInvalidBlock e (RealPoint slot hash)` inserts `InvalidBlockInfo e slot`), its
  type at `.../Storage/ChainDB/API.hs:397` and its re-throw at `.../ChainSync/Client.hs:1663`;
  the punishment decision, which does **not** read it, at `ChainSel.hs:1325-1334` and
  `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/BlockFetch/ClientInterface.hs:216-224`.
- **Consequence if wrong**: reports the wrong error class for a doubly-invalid block, changing what
  is recorded in the invalid set and what the peer is told. Peer *punishment* is unaffected — it is
  keyed on `BlockItself`/`BlockPrefix`, not on the reason. Not a fork by itself, but it is a
  divergence in observable behaviour.
- **Test vector**: construct a block with (a) a body whose declared size is wrong **and** (b) an
  opcert counter below the chain's recorded counter. Applying it with
  `applyBlockLedgerResult @ExtLedgerState` must yield
  `ExtValidationErrorLedger (BlockTransitionError [WrongBlockBodySizeBBODY …])`. Fix only (a) and it
  must yield `ExtValidationErrorHeader (HeaderProtocolError (CounterTooSmallOCERT …))`.
- **Existing golden data**: NONE dedicated.

---

### HDR-22: `revalidateHeader` performs **no** protocol validation and its envelope check is compiled out of release builds
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MAY-HARDEN — `revalidateHeader` skips protocol validation on blocks the database already validated, so full revalidation costs start-up time and changes no verdict on a healthy database.
- **Applies to**: all eras; used by `reapplyBlockLedgerResult`, i.e. every ledger-database replay
  and every re-application of an already-validated block
- **Behaviour**: `revalidateHeader` calls `reupdateChainDepState` (which for Praos is the pure state
  update — nonce evolution, counter insertion — with no KES, no VRF, no opcert check at all) and
  wraps the whole thing in `assertWithMsg envelopeCheck`. `assertWithMsg` is:
  ```haskell
  assertWithMsg :: HasCallStack => Either String () -> a -> a
  #if ENABLE_ASSERTIONS
  assertWithMsg (Left msg) _ = error msg
  #endif
  assertWithMsg _ a = a
  ```
  With assertions off — the default for a release build — the envelope check's result is **discarded**
  and the header state is updated unconditionally. The same is true on the ledger side:
  `reapplySTS` uses `asoValidation = ValidateNone`, so every `Predicate` clause in `BBODY` returns
  its value without evaluating the condition.
- **Naive-implementation trap**: making the "reapply" path re-run validation. Functionally safe, but
  it changes *timing* profoundly (a full ledger replay becomes hours of KES verification) and it
  changes behaviour on a corrupted database: Haskell will happily replay a block that no longer
  validates, whereas a Java node that revalidates will refuse to start. The precondition is
  documented and must be honoured, not checked.
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:552-575`
  ```haskell
  revalidateHeader cfg ledgerView hdr st =
    assertWithMsg envelopeCheck $ HeaderState (NotOrigin (getAnnTip hdr)) chainDepState'
   where
    chainDepState' = reupdateChainDepState (configConsensus cfg) (validateView (configBlock cfg) hdr) (blockSlot hdr) (tickedHeaderStateChainDep st)
  ```
  `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/Assert.hs:9-13`;
  `cl/libs/small-steps/src/Control/State/Transition/Extended.hs:637-649` (`reapplySTS`,
  `asoValidation = ValidateNone`) and `:704-705` (`ValidateNone -> pure val`).
- **Consequence if wrong**: no acceptance difference on a healthy database; a large timing
  difference, and a startup-behaviour difference on a damaged one.
- **Test vector**: take a valid chain, corrupt one block's KES signature in the volatile store with
  the integrity check disabled, and replay. Haskell (release build) completes the replay; a
  revalidating implementation stops with `InvalidKesSignatureOCERT`. Both must agree that
  `applyBlockLedgerResult` (not `reapply`) on the same block **fails**.
- **Existing golden data**: NONE.

---

### HDR-23: `BBODY` accumulates — a block can fail four ways at once and all four are reported
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — accumulation and the three-element vector are
  confirmed, but "reverse chronological at the top" holds only while `LEDGERS` contributes at most
  one failure, and **Dijkstra is not Conway's rule**: it has its own `dijkstraBbodyTransition` with a
  different order, no `HeaderProtVerTooHigh`, and an extra `PerasCertValidationFailed`
- **Deviation**: MUST-INHERIT — re-graded from MECHANISM-FREE on 2026-09-07. The ordering half is free, but Dijkstra's BBODY carries `PerasCertValidationFailed`, a predicate no other era has, so an implementation that ports Conway's rule list forward *accepts* blocks Dijkstra rejects. The Conway-and-earlier half remains mechanism-free.
- **Applies to**: all Shelley-based eras
- **Behaviour**: `BBODY` is an STS transition rule, so `?!` — here the real `small-steps`
  operator, *not* the short-circuiting look-alike Praos defines locally (HDR-14) — records a
  failure and **continues**;
  `trans @LEDGERS` runs even when the body-size and body-hash predicates have already failed. The
  result is collected by `applyBlockEither`:
  ```haskell
  applyBlockEither … = case failure of
    [] -> Right (newEpochStateResult, events)
    f : fs -> Left $ BlockTransitionError $ f :| fs
  ```
  So a Conway block that (a) declares the wrong body size, (b) has a wrong body hash and (c)
  contains an invalid transaction produces a **three-element** `BlockTransitionError`. Ordering:
  by the mechanics in HDR-14, `BBODY`'s **own** predicates come out **reverse chronological** — the
  last of them to fail is the head. The `LEDGERS` contribution sits above them as a block, and
  *within* that block the order is **chronological by transaction**, because `LEDGERS` accumulates
  one `SubTrans` per transaction (`cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledgers.hs:212-222`)
  and BBODY's own `SubTrans` re-reverses that list. A Conway block with a bad size, a bad hash and
  **two** bad transactions therefore reports
  `[LedgersFailure tx1, LedgersFailure tx2, InvalidBodyHashBBODY, WrongBlockBodySizeBBODY]` — so the
  blanket "the last check to fail is the head" is true only when `LEDGERS` contributes a single
  failure.
  The per-era rule composition is:
  - **Shelley–Mary** (`bbodyTransition`): size → hash → `LEDGERS`.
  - **Alonzo–Babbage** (`alonzoBbodyTransition`): size → hash → `LEDGERS` → `TooManyExUnits`.
  - **Conway** (`conwayBbodyTransition >> alonzoBbodyTransition`): `HeaderProtVerTooHigh` (gated on
    `netId == Mainnet || curProtVerMajor >= 12`, HFK-51) → `BodyRefScriptsSizeTooBig` → size → hash
    → `LEDGERS` → `TooManyExUnits`. Conway's two checks run **first**, ahead of the size and hash
    checks every other era does first.
  - **Dijkstra** (`dijkstraBbodyTransition`, a rule of its **own**): size → hash → `LEDGERS` →
    `TooManyExUnits` → `BodyRefScriptsSizeTooBig` → `PerasCertValidationFailed`. Dijkstra moves
    `BodyRefScriptsSizeTooBig` to the **end**, drops `HeaderProtVerTooHigh` entirely
    (`cl/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:391` marks it unreachable with
    `error "Impossible: HeaderProtVerTooHigh cannot be triggered in Dijkstra era"`), and adds a
    Peras-certificate check keyed on the header's `prevNonce` (`:374-378`).
- **Naive-implementation trap**: short-circuiting at the first failure. That is right for the
  *protocol* side in Praos (HDR-14) and wrong for the ledger side in every era. It is also the
  natural thing to write, because running the transactions after the body hash has already failed
  looks like wasted work — and it is, deliberately, so that the operator sees every reason at once.
- **Evidence**: `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:229-249`;
  `cl/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Bbody.hs:195-223` (Babbage reuses it via
  `cl/eras/babbage/impl/src/Cardano/Ledger/Babbage/Era.hs:84`);
  `cl/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:276`
  ```haskell
    transitionRules = [conwayBbodyTransition @era >> Alonzo.alonzoBbodyTransition @era]
  ```
  and `:293-324` (`HeaderProtVerTooHigh` then `validateBodyRefScriptsSizeTooBig`), with the gate at
  `:318`; Dijkstra's separate rule at
  `cl/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:321`
  (`transitionRules = [dijkstraBbodyTransition @era]`) and `:344-380`;
  the per-transaction sub-transition at
  `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledgers.hs:208-222`;
  collection at `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:155-158`.
- **Consequence if wrong**: reports one failure where the network reports several — every negative
  conformance vector on a multiply-invalid block disagrees.
- **Test vector**: a Conway block with a wrong `block_body_size`, a wrong `block_body_hash`, and one
  transaction spending a non-existent input. Expected:
  `BlockTransitionError [LedgersFailure …, InvalidBodyHashBBODY …, WrongBlockBodySizeBBODY …]` —
  three elements, in that order (LEDGERS ran last, so it is the head). Fix the body hash and the
  list must have two elements. Add a **second** bad transaction and the list must be
  `[LedgersFailure tx1, LedgersFailure tx2, InvalidBodyHashBBODY, WrongBlockBodySizeBBODY]` — the two
  transaction failures in *chronological* order at the head, which is the case that discriminates a
  blanket reversal from the real algebra. Separately, the **Dijkstra** analogue of the same block
  must order its own predicates `size → hash → LEDGERS → TooManyExUnits → BodyRefScriptsSizeTooBig →
  PerasCertValidationFailed`, and no Dijkstra block may ever report `HeaderProtVerTooHigh`.
- **Existing golden data**: NONE dedicated.

---

### HDR-24: The body-size and body-hash checks are `==` and both are reachable with an empty body
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — both `==` checks and the empty-body constants are
  confirmed, but "in Dijkstra `encCBOR` really re-serialises" is **refuted**: Dijkstra's body is a
  `MemoBytes` whose `EncCBOR` is also `encodePreEncoded`, so the `ProtVer` argument is inert in every
  era; boundaries for PRA-33 / PRA-34 / CBOR-13 / CBOR-14
- **Deviation**: MUST-INHERIT — both `==` checks are reachable with an empty body, and empty blocks occur on mainnet, so an off-by-one on either rejects them.
- **Applies to**: Shelley–Conway (segmented body); Dijkstra changes both quantities (CBOR-20, HDR-03)
- **Behaviour**: Both `validateBlockBodySize` and `validateBlockBodyHash` are exact equalities
  against the header's declared field. Neither has a special case for an empty body: a block with
  **zero** transactions is perfectly legal and carries a fully-determined, non-trivial body hash —
  `blake2b256(H(80) ‖ H(80) ‖ H(a0))` for Shelley–Mary and
  `blake2b256(H(80) ‖ H(80) ‖ H(a0) ‖ H(80))` for Alonzo–Conway — with a declared size of 3 and 4
  bytes respectively (HDR-03). There is no lower bound on the number of transactions and no upper
  bound other than the size and ex-units limits.
  The size measured by `blockBodySize protVer` takes the `ProtVer` from the **ledger's current
  parameters** (`pp ^. ppProtocolVersionL`, `Bbody.hs:233`), not from the header — but the argument
  is **inert in every era**. For Shelley–Conway the body encodes as `encodePreEncoded` of the four
  received segment slices; for Dijkstra the body is a `MemoBytes` whose `EncCBOR` is *also*
  `encodePreEncoded`, of the memoised original bytes
  (`cl/libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:167-168`). What changes in
  Dijkstra is the *span* of bytes measured, not the encoder: the memoised value is the whole body
  CBOR, so its own array header is counted, whereas the Shelley–Conway slices are the four elements
  only (HDR-03).
  Dijkstra also changes the *hash*: `hashBlockBody` is `getMemoBytesHash`
  (`cl/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:118`), a hash of the
  body's own bytes rather than a hash of segment hashes, and the body carries a
  `StrictMaybe LeiosCert` and a `StrictMaybe PerasCert` (`:161-174`). The Dijkstra empty-body size
  and hash constants are therefore structurally different from the Shelley–Conway ones and are
  **not yet recorded** here — see boundary rows 32 and 33.
- **Naive-implementation trap**: special-casing the empty body to a zero hash or a zero size; or
  computing the hash over the *concatenated* segments rather than over the concatenated segment
  *hashes* (PRA-34's discriminating check).
- **Evidence**: `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:261-273, 284-296`
  ```haskell
  validateBlockBodySize block protVer =
    actualSize == sizeInBlockHeader ?! injectFailure (WrongBlockBodySizeBBODY …)
  validateBlockBodyHash block =
    actualHash == hashInBlockHeader ?! injectFailure (InvalidBodyHashBBODY …)
  ```
- **Consequence if wrong**: every empty block is rejected — and empty blocks occur on mainnet.
- **Test vector**: a Babbage block with zero transactions, `block_body_size = 4`,
  `block_body_hash = blake2b256(H(80) ‖ H(80) ‖ H(a0) ‖ H(80))` must be **accepted**. The same
  block with `block_body_size = 0` must be **rejected** with
  `WrongBlockBodySizeBBODY (Mismatch {supplied = 4, expected = 0})`; with the hash replaced by
  `blake2b256(80 80 a0 80)` (the concatenation, not the hash-of-hashes) it must be **rejected** with
  `InvalidBodyHashBBODY`.
- **Existing golden data**: `ol/ouroboros-consensus-cardano/golden/cardano/CardanoNodeToNodeVersion2/Block_*`.

---

## Stage 6 — degenerate but legal

### HDR-25: Two headers in the same slot: rejected on the same chain, accepted on different chains — the difference between validity and selection
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07; ties SEL-04/SEL-05 to the acceptance
  boundary
- **Deviation**: MUST-INHERIT — on one chain the second header is *invalid* (acceptance); across two forks both are valid and the tiebreaker picks (selection) — the two must not be implemented as one rule.
- **Applies to**: all Shelley-based eras
- **Behaviour**: Nothing in header validation, protocol validation or `BBODY` rejects a slot for
  being "already taken". Two distinct headers for slot `s`:
  - **Extending the same tip** — both are valid; each becomes the head of its own one-block
    extension. Neither can extend the other, because `validateEnvelope`'s slot check requires
    `hdrSlot >= tipSlot + 1` (HDR-08), so a second header at slot `s` on top of a block at slot `s`
    is rejected with `UnexpectedSlotNo (s+1) s`.
  - **Different issuers** — both fully valid. Chain selection breaks the tie on the VRF value,
    preferring the **lower** one (SEL-05), with the era-dependent choice of which VRF value
    (SEL-09) and the `RestrictedVRFTiebreaker 5` slot-distance bound (SEL-06).
  - **The same issuer** — also both fully valid; the opcert issue-number tiebreaker arms only when
    *both* the slot and the issuer match (SEL-04). Note that the opcert counter rule (HDR-16) is
    per-chain state, so the same counter `n` is legal on both forks.
  This is the single sharpest place where "accepted" and "selected" come apart: a Java node that
  rejects a same-slot sibling is not merely reporting differently — it will fail to fetch and store
  a block the network keeps, and will therefore be unable to switch to the winning fork.
- **Naive-implementation trap**: a "one block per slot" invariant, enforced globally rather than
  per-chain. It is true per chain and false across the block store.
- **Evidence**: the absence of any slot-occupancy check in
  `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:377-389`,
  in `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:479-494`,
  and in `cl/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:229-249`; the per-chain slot
  check at `.../HeaderValidation.hs:381`; the counter state as chain-local at
  `.../Protocol/Praos.hs:522-523`.
- **Consequence if wrong**: selects a different chain — the node cannot follow the fork the network
  chooses.
- **Test vector**: tip `T` at `BlockNo 100, SlotNo 500`. Headers `A` and `B`, both at
  `BlockNo 101, SlotNo 501`, both with `prevHash = hash T`, from two different pools with valid
  proofs: **both accepted**, and the selection must prefer the one with the lower VRF tiebreaker
  value. Now a header `C` at `BlockNo 102, SlotNo 501` with `prevHash = hash A`: **rejected** with
  `UnexpectedSlotNo (SlotNo 502) (SlotNo 501)`.
- **Existing golden data**: NONE dedicated.

---

### HDR-26: A repeated block number is rejected on the same chain and is normal across forks; the *only* era where it is legal on one chain is Byron
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07; the boundary behind SEL-13/SEL-14/SEL-22
- **Deviation**: MUST-INHERIT — a repeated block number is invalid on one chain in every era but Byron, so this decides whether the EBBs of a from-genesis sync are accepted.
- **Applies to**: Byron (EBBs) versus every Shelley-based era (never)
- **Behaviour**: Byron overrides both `BasicEnvelopeValidation` defaults, and only for the EBB
  transitions:
  ```haskell
  expectedNextBlockNo _ (TipInfoIsEBB _ prevIsEBB) (TipInfoIsEBB _ curIsEBB) b =
    case (prevIsEBB, curIsEBB) of (IsNotEBB, IsEBB) -> b; _otherwise -> succ b
  minimumNextSlotNo _ (TipInfoIsEBB _ prevIsEBB) (TipInfoIsEBB _ curIsEBB) s =
    case (prevIsEBB, curIsEBB) of (IsEBB, IsNotEBB) -> s; _otherwise -> succ s
  ```
  So an EBB **repeats its predecessor's block number**, and the block after an EBB **may reuse the
  EBB's slot**. Byron additionally rejects an EBB outside an epoch-boundary slot:
  `fromIsEBB newIsEBB && not (slot `mod` epochSlots == 0)` → `UnexpectedEBBInSlot`. Shelley-based
  headers have `headerIsEBB = const Nothing` and take the unmodified `succ` defaults, so neither
  relaxation is ever available from Shelley onward.
  The HFC composes these by matching the two tip infos; on an **era mismatch** it falls back to
  `succ` for both (SEL-24), which is correct at every Cardano hard-fork boundary because no
  Shelley-based era has EBBs.
- **Naive-implementation trap**: a Java node targeting Shelley onward may skip EBBs entirely — that
  is correct for the eras it validates, but it must still get `expectedFirstBlockNo` right, which
  for the *Cardano* block resolves through the HFC to **Byron's** `BlockNo 0`, not to Shelley's
  first block number.
- **Evidence**: `ol/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/HeaderValidation.hs:38-76`
  (quoted above; `canBeEBB` at `:68-69`);
  `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Block.hs:236-251`
  ```haskell
    expectedFirstBlockNo _ = case isNonEmpty (Proxy @xs) of ProofNonEmpty p _ -> expectedFirstBlockNo p
    …
    expectedNextBlockNo _ (OneEraTipInfo oldTip) (OneEraTipInfo newBlock) b =
      case Match.matchNS oldTip newBlock of
        Right matched -> hcollapse $ hcmap proxySingle aux matched
        Left _mismatch -> succ b
  ```
  Shelley's `headerIsEBB = const Nothing` at
  `ol/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Block.hs:228`.
- **Consequence if wrong**: rejects every Byron EBB (so the node cannot sync mainnet from genesis),
  or accepts a repeated block number in a Shelley-based era.
- **Test vector**: Byron, `epochSlots = 21600`. Tip is a non-EBB at `BlockNo 100, SlotNo 21599`. An
  EBB at `BlockNo 100, SlotNo 21600` is **accepted**. The same EBB at `SlotNo 21601` is **rejected**
  with `OtherHeaderEnvelopeError (UnexpectedEBBInSlot (SlotNo 21601))`, and at
  `BlockNo 101, SlotNo 21600` with `UnexpectedBlockNo (BlockNo 100) (BlockNo 101)`. The
  Shelley-era analogue of the first vector must be **rejected** with
  `UnexpectedBlockNo (BlockNo 101) (BlockNo 100)`.
- **Existing golden data**: NONE dedicated.

---

### HDR-27: At an epoch boundary nothing in header validation changes; the boundary lives entirely in `tickChainDepState`, and it fires **once** however many epochs are skipped
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07; the acceptance-side framing of
  SEL-51 / SEL-52 / PRA-45
- **Deviation**: MUST-INHERIT — the epoch nonce rotates once in `tickChainDepState`, and every header of the new epoch is validated against the result.
- **Applies to**: all Shelley-based eras
- **Behaviour**: A header in the first slot of a new epoch is not treated specially by
  `validateEnvelope` or by any predicate in `updateChainDepState`. The epoch boundary is a
  *state* transition applied by `tickChainDepState` **before** validation, gated on
  `isNewEpoch ei (praosStateLastSlot st) slot`. Two boundary facts that matter for acceptance:
  - `isNewEpoch` uses `EpochNo 0` as the reference at `Origin` (PRA-45), and deliberately computes
    the target epoch by division from the *old* epoch's first slot rather than by calling
    `epochInfoEpoch` on the new slot — because the new slot may be past the horizon (SEL-52).
  - The rotation is applied **once** no matter how many epochs the tick spans (SEL-51). A header
    three epochs past the tip therefore validates against an epoch nonce that has been rotated once,
    not three times. Since `validateEnvelope`'s slot check only demands `hdrSlot >= tipSlot + 1`,
    such a header is entirely legal to offer.
  Consequently the "header in a past epoch" case cannot arise on a chain: `hdrSlot > tipSlot` forces
  the header's epoch to be `>=` the tip's. The only way to see a stale epoch nonce is to validate
  against a `HeaderState` that was not ticked.
- **Naive-implementation trap**: rotating the nonce once per skipped epoch (the natural loop), or
  deriving the new epoch with a direct slot→epoch conversion that throws past the horizon.
- **Evidence**: `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Ledger/Util.hs:29-42`
  ```haskell
  isNewEpoch ei reference newSlot = runIdentity $ do
    oldEpoch <- case reference of Origin -> return $ EpochNo 0; NotOrigin s -> epochInfoEpoch ei s
    epochSize <- epochInfoSize ei oldEpoch
    firstSlot <- epochInfoFirst ei oldEpoch
    let epochsAfter = (countSlots newSlot firstSlot) `div` unEpochSize epochSize
        newEpoch = addEpochs epochsAfter oldEpoch
    pure $ newEpoch > oldEpoch
  ```
  the single rotation at `.../Protocol/Praos.hs:442-469` (`if newEpoch then st{…} else st`; the
  `else st` is at `:469`).
- **Consequence if wrong**: validates every header of the new epoch against the wrong epoch nonce —
  every VRF proof fails, a total fork.
- **Test vector**: mainnet epoch length 432 000. Chain-dep state last slot `431999` (last slot of
  epoch `e`), a header at slot `432000`: `isNewEpoch` is **True**, the nonce rotates once, and the
  header must verify against `candidateNonce ⭒ lastEpochBlockNonce`. A header at slot `431999 + 1 +
  432000 = 864000` (two epochs later): `isNewEpoch` is still **True** and the nonce still rotates
  **exactly once** — the header must verify against the same nonce as the first vector, not a
  twice-rotated one.
- **Existing golden data**: NONE dedicated.

---

### HDR-28: At a hard-fork boundary the era check compares the header against the **ledger view's** era, which is the forecast era for the header's own slot
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07; the straddle for SEL-23 / SEL-50
- **Deviation**: MUST-INHERIT — the era check compares the header against the *forecast* ledger view's era, which decides whether the first block of the new era is accepted.
- **Applies to**: Cardano (the HFC); every era transition
- **Behaviour**: `additionalEnvelopeChecks` for `HardForkBlock` matches the header's era index
  against `State.tip hardForkView` — the tip of the **ledger view**, which the ChainSync client
  obtained by forecasting to the header's slot (HDR-06). Ticking to a slot at or past the next era's
  first slot performs the era transition (SEL-50), so the ledger view's era is the era of the
  *header's* slot, not of the ledger's tip. Therefore:
  - Last slot of the old era → the view is in the old era → an old-era header is accepted, a new-era
    header gives `HardForkEnvelopeErrWrongEra`.
  - First slot of the new era → the view is in the new era → a new-era header is accepted, an
    old-era header gives `HardForkEnvelopeErrWrongEra`.
  The wrong-era failure is raised **twice** in two layers with two types (SEL-61), and it is the
  *fifth* stage of `validateEnvelope` (HDR-10), so it is masked by any block-number, slot,
  previous-hash or checkpoint failure.
- **Naive-implementation trap**: comparing the header's era against the era of the ledger *state*
  (i.e. of the tip block) rather than of the forecast view. Those differ for exactly the headers at
  the boundary — which is where the fork would occur.
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:375-390`
  ```haskell
    additionalEnvelopeChecks tlc (HardForkLedgerView transition hardForkView) =
      \(HardForkHeader (OneEraHeader hdr)) ->
        case Match.matchNS hdr (State.tip hardForkView) of
          Left mismatch -> throwError $ HardForkEnvelopeErrWrongEra . MismatchEraInfo $ …
          Right matched -> hcollapse $ hcizipWith proxySingle aux cfgs matched
  ```
- **Consequence if wrong**: rejects the first block of the new era, or accepts an old-era block
  after the fork — either way, a fork at exactly the hard-fork boundary.
- **Test vector**: Babbage→Conway at first-Conway-slot `S`. Ledger tip at slot `S - 1` (Babbage).
  A **Babbage** header at slot `S - 1 + 1 = S`: the forecast view is already Conway, so this must be
  **rejected** with `HardForkEnvelopeErrWrongEra`. A **Conway** header at the same slot `S`: must be
  **accepted**. Move the header to slot `S - 1`… which is impossible (the tip is there), so use tip
  at `S - 2`: a Babbage header at `S - 1` must be **accepted** and a Conway header at `S - 1`
  **rejected**.
- **Existing golden data**: NONE dedicated.

---

## Stage 7 — rejecting exits the pipeline walk missed

Both findings in this section were added by the 2026-09-07 adversarial review, which re-derived the
whole pipeline from source and found two steps that the stage-by-stage walk above passes over: one
rejecting exit and one state transition. Neither appears anywhere else in the catalogue.

### HDR-29: `CandidateTooSparse` — a peer whose chain has a slot gap wider than one forecast window is **disconnected**, not merely waited on
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT (selection) — this is the only exit from the forecast-horizon wait that
  ends the peer relationship; a node that can never take it stalls forever on a chain the Haskell
  node abandons, so it changes which chain the node ends up on rather than which headers are valid.
- **Applies to**: all Shelley-based eras; the ChainSync client only (there is no equivalent on the
  block-application path)
- **Behaviour**: Both waits in `checkTime` (HDR-04 step 4a `PastHorizon`, step 4c
  `OutsideForecastRange`) funnel into `readLedgerStateHelper`, whose `Nothing` branch is:
  ```haskell
  -- Client.hs:1814-1817
        case prj lst of
          Nothing -> do
            checkPreferTheirsOverOurs kis'
            retry
  ```
  `checkPreferTheirsOverOurs` runs **before** the `retry`, so the wait is re-justified on every
  attempt. It throws `CandidateTooSparse mostRecentIntersection ourTip theirTip` — a
  `ChainSyncClientException`, i.e. a disconnection — as soon as the peer's candidate fragment stops
  being preferable to our own selection under the ordinary chain-order comparison. The in-source
  `Note [Candidate comparing beyond the forecast horizon]` states the purpose exactly: *"this means
  that we will disconnect from peers who offer us a chain containing a slot gap larger than a
  forecast window."*
  So the disposition of a header past the horizon is two-valued, and which value applies is decided
  by chain selection, not by the header:
  - the candidate is still preferable → **block** (STM `retry`), no error, connection up (HDR-06);
  - the candidate is no longer preferable → **disconnect** with `CandidateTooSparse`.
  A peer that offers a chain whose next header is more than one forecast window past our tip can
  never make progress: our selection cannot advance from that peer, so as soon as any other peer
  moves us forward the sparse candidate loses the comparison and the sparse peer is dropped.
- **Naive-implementation trap**: implementing HDR-06 as an unconditional wait — which is what this
  file said before the review. A Java node that only ever blocks keeps a sparse-chain peer forever,
  burns a ChainSync slot on it, and (with Genesis-mode density rules on top) can be held back by a
  peer the Haskell node would have disconnected. The mirror trap is throwing it eagerly: it must be
  thrown *only* from the `Nothing` branch, after the preference comparison, never on the first sight
  of an out-of-range slot.
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1814-1817`
  (the `retry` site), `:1834-1856` (`checkPreferTheirsOverOurs`, throwing `CandidateTooSparse` at
  `:1846-1850`), and `:1821-1833` (`Note [Candidate comparing beyond the forecast horizon]`).
- **Consequence if wrong**: the node keeps a peer the network drops (a liveness and resource
  divergence, and under Genesis a selection divergence), or drops honest peers that are merely ahead.
- **Test vector**: our selection at slot `s`, `stabilityWindow = 129600`. Peer A offers a header at
  slot `s + 129601` on a fragment that is still preferable to our selection: the client **waits**, no
  exception, connection up. Now let peer B advance our selection so that A's fragment is no longer
  preferable, without A sending anything: A's next wait must raise
  `CandidateTooSparse mostRecentIntersection ourTip theirTip` and the connection to A must be torn
  down. The pair of vectors is the point — a harness that exercises only the first accepts a node
  that can never disconnect.
- **Existing golden data**: NONE.

---

### HDR-30: `checkValid` **ticks** the header state before validating it — the epoch nonce rotates on the header-only path
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT — validation runs against the *ticked* header state, so a node that
  omits the tick validates every header of a new epoch against the previous epoch's nonce and rejects
  all of them.
- **Applies to**: all Shelley-based eras; the ChainSync path specifically (the block-application path
  ticks through `applyChainTickLedgerResult` instead)
- **Behaviour**: HDR-04 step 5 is not `validateEnvelope` directly.
  `HeaderStateHistory.validateHeader` first runs `tickHeaderState` for the header's slot, which
  applies `tickChainDepState` — hence the epoch-nonce rotation of HDR-27 — and only then runs
  `validateEnvelope` (stage 2) and `updateChainDepState` (stage 3) against the *ticked* state. The
  ledger view the tick consumes is the one `checkTime` just forecast (HDR-06), which is why the
  forecast has to succeed before validation can start at all.
  Two consequences for an implementer:
  - the nonce a header is validated against is a function of the header's **own** slot, not of the
    tip's, so a header that skips an epoch boundary is validated against the rotated nonce even
    though no block of the new epoch exists yet;
  - the rotation is applied exactly **once** however many epochs the header skips (HDR-27, SEL-51),
    because `tickChainDepState` is a single tick to the header's slot rather than a loop over epochs.
- **Naive-implementation trap**: treating the pipeline as "envelope, then protocol" and validating
  against the untouched `HeaderState` carried from the tip. Every header in the first slots of a new
  epoch then verifies against the previous epoch's `epochNonce`, so every VRF proof fails — the node
  stalls at every epoch boundary while reporting `VRFKeyBadProof`, which looks like a peer fault and
  is not. The mirror trap is ticking twice (once here and once in the protocol rule).
- **Evidence**: `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderStateHistory.hs:237-247`
  (`tickHeaderState` ahead of validation), called from
  `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1919-1926`;
  the rotation itself at
  `ol/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:442-469`
  (HDR-27) and the envelope/protocol pair it precedes at
  `ol/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HeaderValidation.hs:521-535`.
- **Consequence if wrong**: rejects every header of a new epoch — the node cannot cross an epoch
  boundary over ChainSync, a total stall and, once other peers cross it, a fork.
- **Test vector**: mainnet epoch length 432 000. Chain-dep state last slot `431999`, `epochNonce`
  `η_e`. Offer a header at slot `432000` over ChainSync: `checkValid` must tick first, so the header
  is validated against the rotated nonce `candidateNonce ⭒ lastEpochBlockNonce`, **not** against
  `η_e`. The same header validated against an un-ticked state must fail with `VRFKeyBadProof` — that
  failure is the negative control, and a node that produces it on the positive vector has omitted the
  tick.
- **Existing golden data**: NONE.

---

## Summary

#### The check order, as a pipeline

Each stage lists the failures it can produce and whether that failure **rejects** the block, merely
**refuses to select** it, or **blocks** (neither accept nor reject).

1. **Wire decode** (`decodeRecordNamed`, block-body decoder) — *rejects, as a protocol violation*.
   - Block array arity (4 / 5 / 2 by era), `BHBody` arity (15 TPraos / 10 Praos — a size *function*,
     so it is checked after the fields are read), `BHeaderRaw`/`HeaderRaw` arity 2 (those are the
     record names that appear in the failure message, HDR-01).
   - Aux-data index range `0 .. bodiesLength-1`; `bodiesLength == witsLength`; `isValid` index range.
   - **Not** a `HeaderError`; kills the connection; the hash is never recorded as invalid.
2. **ChainSync arrival** — *disconnect or block*.
   - `checkKnownInvalid` → `InvalidBlock` (disconnect). With diffusion pipelining **on** — the only
     mode a node ships in — the hash looked up is `headerPrevHash hdr`, not the header's own (HDR-04).
   - `judgeHeaderArrival` `PastHorizon` → **block**, *or* `CandidateTooSparse` (disconnect, HDR-29).
   - `handleHeaderArrival` `tooEarly` → `FarFutureHeaderException` /
     `InFutureHeaderExceedsClockSkew` (disconnect); otherwise **sleep** to the slot onset. The
     arrival timestamp is a wall clock, not a monotonic one (HDR-05).
   - `projectLedgerView` `OutsideForecastRange` → **block**, *or* `CandidateTooSparse` (disconnect,
     HDR-29).
   - `checkLoP` → `EmptyBucket` (disconnect) — a liveness verdict, not a validity one (HDR-04 step 6).
   - `checkValid` **ticks** the header state before stage 3 runs, which is where the epoch nonce
     rotates on this path (HDR-30).
3. **`validateEnvelope`** — *rejects*; short-circuits, first failure only.
   1. `UnexpectedBlockNo` — `==` `succ(tipBlockNo)`; `BlockNo 0` at `Origin`.
   2. `UnexpectedSlotNo` — `>=` `succ(tipSlotNo)`; `SlotNo 0` at `Origin`.
   3. `UnexpectedPrevHash` — constructor match, then hash equality.
   4. `CheckpointMismatch` — only for block numbers in the checkpoint map.
   5. `OtherHeaderEnvelopeError`:
      a. `HardForkEnvelopeErrWrongEra` (era of the *ledger view*),
      b. `ObsoleteNode` (`<=`; header's protver in TPraos, ledger view's in Praos),
      c. `HeaderSizeTooLarge` (`<=`; received header bytes vs `maxBHSize`),
      d. `BlockSizeTooLarge` (`<=`; **declared** body size vs `maxBBSize`).
4. **`updateChainDepState`** — *rejects*.
   - **Praos** (**Babbage+**), `Except` over a *locally defined* `?!` (`Praos.hs:792`, not the
     `small-steps` operator), **one** failure:
     KES start → KES end → opcert DSIGN → header KES → counter present → `m <= n` → `n <= m+1`;
     then VRF: pool lookup → VRF key match → VRF proof → leader value.
   - **TPraos** (**Shelley–Alonzo**), STS, **all** failures as a `NonEmpty` whose order is set by
     prepend-per-predicate and re-reverse-per-nesting-level (HDR-14) — *not* a blanket reversal:
     `UPDN` (cannot fail, `Rules/Updn.hs:32`) → `OVERLAY` (schedule branch: `NotActiveSlotOVERLAY` /
     `UnknownGenesisKeyOVERLAY` / `WrongGenesisColdKeyOVERLAY` / `praosVrfChecks` /
     `pbftVrfChecks`) → **nested** `OCERT` (same list as Praos minus the over-increment bound).
     `OCERT` is a sub-transition *of* `OVERLAY`, not a third sibling, and that nesting is what
     produces the order.
5. **BlockFetch delivery** — *disconnect*. `blockMatchesHeader` (body hash). Not recorded as invalid.
6. **ChainDB admission** — *ignore, not reject*. Older than the immutable tip / already in the
   volatile DB / hash already known invalid.
7. **Block application** (`ExtLedgerState.applyHelper`) — *rejects*.
   1. `TICK` (`applyChainTickLedgerResult`), which also produces the `LedgerView` and the ticked
      `HeaderState`.
   2. **`BBODY`** → `ExtValidationErrorLedger`. Accumulates. Conway order:
      `HeaderProtVerTooHigh` → `BodyRefScriptsSizeTooBig` → `WrongBlockBodySizeBBODY` →
      `InvalidBodyHashBBODY` → `LEDGERS` → `TooManyExUnits`. **Dijkstra is a different rule** with a
      different order — `WrongBlockBodySizeBBODY` → `InvalidBodyHashBBODY` → `LEDGERS` →
      `TooManyExUnits` → `BodyRefScriptsSizeTooBig` → `PerasCertValidationFailed` — and no
      `HeaderProtVerTooHigh` at all (HDR-23).
   3. **`validateHeader`** (stages 3 and 4 above) → `ExtValidationErrorHeader`.
   The header is validated **after** the body — the reverse of stages 3/4 in the ChainSync path.
8. **Chain selection** — *refuses to select*, never rejects. `blockNo`, then the protocol
   tiebreaker (SEL-01…SEL-13), the LoE/GDD caps (SEL-54, SEL-55), Peras weights (SEL-65).

**Can a block fail two ways at once with only one reported?** Yes, in three places, and the answer
differs per place: `validateEnvelope` short-circuits (one of five); Praos's `updateChainDepState`
short-circuits (one of eleven); `ExtLedgerState.applyHelper` short-circuits *between* the ledger and
the header, always in the ledger's favour. Against that, TPraos's `PRTCL` and every era's `BBODY`
**accumulate** and report all of them, in an order that is reverse-chronological *within* a rule and
re-reversed at each nesting boundary. Four concrete cases fix it, and no single adjective covers all
four: two failures inside one `OCERT` come out **newest first**; a failure raised in `OVERLAY`
**precedes** one raised in its `OCERT` sub-rule (so that pair reads chronologically); `BBODY`'s own
size and hash predicates come out **newest first**; and two failing transactions inside `LEDGERS`
come out in **chronological** transaction order at the head of the `BBODY` list.

#### Boundary table

| # | Boundary | Predicate | Inclusive side | Status |
|---|---|---|---|---|
| 1 | Block array arity | `== 4 / 5 / 2` by era | exact | established (HDR-01, CBOR-19) |
| 2 | Aux-data index | `0 <= k <= bodiesLength - 1` | both | established (HDR-02) |
| 3 | Bodies vs witnesses | `bodiesLength == witsLength` | exact | established (HDR-02) |
| 4 | Actual body size | `Σ len(segment slices)`; Dijkstra `len(memoised body bytes)` — `MemoBytes`, also `encodePreEncoded`, so nothing is re-serialised in any era | n/a | established (HDR-03, HDR-24) |
| 5 | Clock skew | `skew < onset - arrival` rejects | accepting side (`==` accepted) | established (HDR-05) |
| 6 | Forecast horizon | `for < tipSlot + 1 + 3k/f`, plus `for == tipSlot` | last answerable `tipSlot + 3k/f` | established (HDR-06) — **blocks while the candidate is preferable; `CandidateTooSparse` once it is not** (HDR-29) |
| 7 | Block number | `== succ(tipBlockNo)`; `BlockNo 0` at Origin | exact | established (HDR-07) |
| 8 | Slot number | `>= succ(tipSlotNo)`; `SlotNo 0` at Origin | `tipSlot + 1` accepted | established (HDR-08) |
| 9 | Prev hash at genesis | constructor match only | n/a | established (HDR-09) |
| 10 | Checkpoint | fires only for block numbers in the map | n/a | established (SEL-64, position HDR-10) |
| 11 | Header size | `headerBytes <= maxBHSize` | `==` accepted | established (HDR-11) |
| 12 | Declared body size | `declared <= maxBBSize` | `==` accepted | established (HDR-11) |
| 13 | Actual vs declared body size | `actual == declared` | exact | established (HDR-24, PRA-33) |
| 14 | Obsolete node | `protVer <= maxpv`; `maxpv = 11` (12 experimental) | `==` accepted | established (HDR-12) |
| 15 | Conway header protver | `hdrMajor <= succ(ledgerMajor)`, gated on `netId == Mainnet \|\| curProtVerMajor >= 12` | `==` accepted | established (HFK-51; position HDR-23). **Conway only** — Dijkstra cannot raise it |
| 16 | KES window start | `c0 <= kp` | `kp == c0` accepted | established (HDR-16, PRA-23) |
| 17 | KES window end | `kp < c0 + maxKESEvo` | `kp == c0 + maxKESEvo - 1` accepted | established (HDR-16, PRA-23) |
| 18 | Opcert counter lower | `m <= n` | `n == m` accepted | established (HDR-16) |
| 19 | Opcert counter upper | `n <= m + 1` (**Praos only, i.e. Babbage+**) | `n == m+1` accepted | established (HDR-16, PRA-21) |
| 20 | Unknown issuer counter | `Just 0` if in the pool distribution, else `Nothing` | n/a | established (HDR-16, PRA-22) |
| 21 | Pool in distribution | `Map.lookup hk pd` before all VRF work | n/a | established (HDR-17) |
| 22 | `sigma = 0` | `recip_q >= 1` → `ABOVE` → not a leader | rejecting | established (HDR-18, PRA-06) |
| 23 | `f = 1` | `activeSlotVal f == maxBound` → always a leader | exact equality on `maxBound` | established (HDR-18, PRA-05) |
| 24 | `sigma = 1` exact threshold on `certNat` | `taylorExpCmp 3 recip_q x` | — | **UNVERIFIED** — settled by evaluating `taylorExpCmp 3` at `FixedPoint` precision for a fixed `f` and bisecting `certNat`; requires running the Haskell, not reading it |
| 25 | Overlay non-active slot | unconditional `NotActiveSlotOVERLAY` | n/a | established (HDR-15) |
| 26 | Overlay active slot leader value | **not** checked | n/a | established (HDR-15) |
| 27 | Epoch boundary | `isNewEpoch`, one rotation regardless of span | n/a | established (HDR-27, SEL-51); on the ChainSync path the rotation happens inside `checkValid`'s `tickHeaderState` (HDR-30) |
| 28 | Hard-fork boundary | header era vs **ledger view** era | n/a | established (HDR-28) |
| 29 | Byron EBB block number | repeats predecessor's | n/a | established (HDR-26) |
| 30 | Byron EBB slot | `slot mod epochSlots == 0` | exact | established (HDR-26) |
| 31 | Immutable-tip drop | weak `<=` against the fragment anchor | ignore, not reject | established (HDR-20, SEL-17) |
| 32 | Empty body hash | `blake2b256` of 3 or 4 segment hashes (Shelley–Conway); Dijkstra hashes the body's **own** bytes (`getMemoBytesHash`), not a hash-of-hashes | n/a | established (HDR-24, PRA-34) for Shelley–Conway; the Dijkstra constant is **not yet computed** |
| 33 | Empty body size | 3 bytes (Shelley–Mary, `80 80 a0`) / 4 (Alonzo–Conway, `80 80 a0 80`); Dijkstra is `len(the received body bytes)` **including its own array header**, over a body carrying a `StrictMaybe LeiosCert` and a `StrictMaybe PerasCert` | n/a | established (HDR-24) for Shelley–Conway; the Dijkstra constant is **not yet computed** |
| 34 | Max transactions per block | none; bounded only by size and ex-units | n/a | established (HDR-24) |
| 35 | Same slot, same chain | rejected by boundary 8 | n/a | established (HDR-25) |
| 36 | Same slot, different chains | accepted; selection tiebreaks | n/a | established (HDR-25) |
| 37 | Duplicate / unsorted `isValid` indices | not rejected at decode; `alignedValidFlags` is **partial** and calls `Seq.replicate` with a negative count on a duplicate *or* a descent | n/a | established (HDR-02) that the function is `⊥` — it is total **only** on a strictly increasing in-range list, so "total on a sorted list with duplicates" was wrong; **UNVERIFIED** which exception the caller observes and when it is forced — settled by a round-trip test with `isValIdxs = [1,0]` and `[0,0]` |
| 38 | Trailing bytes after a block | — | — | **UNVERIFIED** — depends on the mini-protocol codec's use of `deserialiseFromBytes` vs `deserialiseFullDecoder`, which lives in `ouroboros-network`, outside both read-only trees |
