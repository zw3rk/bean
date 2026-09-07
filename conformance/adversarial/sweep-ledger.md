# Adversarial sweep — ledger (`ADV-L`)

Reference implementation: `cardano-ledger` @ `a8202cd7f3` (read-only).
Question asked: **"what would a hostile peer send?"** — not "what would a reimplementer get wrong?".
Overlap with `conformance/catalogue/` is cited per finding.

**Review status.** Every finding below has been through the adversarial review in
`conformance/reviews/review-adv-ledger.md` (2026-09-07) and carries a `Verified` bullet
recording that verdict: across the original `ADV-L-01` … `ADV-L-31`, 15 CONFIRMED,
11 CORRECTED, 2 REFUTED (`ADV-L-11` as peer-reachable, `ADV-L-22`(a) as a sub-claim),
2 OVERSTATED (`ADV-L-06`, `ADV-L-12`) and 1 UNVERIFIABLE (`ADV-L-18`). `ADV-L-32` …
`ADV-L-39` are new, added from the review's gap analysis and **not yet swept**. Where the
review found that a finding duplicated an existing catalogue entry or a `THREAT-INDEX.md`
row, this file now points there rather than restating it.

## Framing: what the ledger does *not* bound before it decodes

Three facts set the scope for everything below, and a Java implementation that gets them wrong
gets the whole class wrong:

1. **Decoding happens before every size rule.** `MaxTxSizeUTxO` is a predicate inside the UTXO
   STS rule; `maxBlockBodySize` is checked in BBODY. Both run on an *already fully decoded*
   block. Nothing in `cardano-ledger` caps the bytes of a single transaction at decode time.
   Every "a small transaction forces large work" finding below is therefore measured against
   the *block body* budget, not `maxTxSize`.
2. **`Control.Exception.assert` is a no-op in the shipped node.** Every `impl` cabal file has
   `flag asserts / default: False`, and `-fno-ignore-asserts` is only added under that flag
   (e.g. `eras/mary/impl/cardano-ledger-mary.cabal:26-28,104-105`). `cabal.project:83-93`
   turns it on for `cardano-ledger-core`, `-shelley`, `-mary`, `-conway` in *this* repo only.
   A downstream node built from CHaP has asserts stripped. Any invariant expressed as `assert`
   is not enforced on mainnet.
3. **STS rules never short-circuit** (UTX-01). Work scheduled by a predicate is done even when
   an earlier predicate has already failed, so "the transaction is invalid anyway" is not a
   defence against a cost asymmetry.

---

### ADV-L-01: CBOR nesting depth is unbounded everywhere; the only limit is the byte budget
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the second inline-datum decode is lazy, not eager;
  two evidence ranges were off; and the finding duplicates `BND-25`
- **Deviation**: MUST-INHERIT — a deeply nested inline datum is a *valid* transaction that
  the Haskell accepts, so any depth cap rejects a block the network takes; only the
  decoder's shape is free (an explicit work stack instead of recursion).
- **Threat class**: CRASH
- **Reachable from**: three independent peer-controlled fields, all reached when the
  block or the mempool transaction is decoded:
  (a) an **inline datum** in a `TxOut` (`Datum`/`BinaryData`, Babbage+), which is validated by a
  full decode at transaction-decode time (`decodeBinaryData`, result discarded) and decoded a
  **second** time later, *lazily*, when `binaryDataToData` is forced during Plutus
  script-context construction
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:220-249`; its only non-test
  callers are `Babbage/TxOut.hs:714,716` and `Babbage/TxInfo.hs:158` /
  `Dijkstra/TxInfo.hs:725`). Only the first decode is eager;
  (b) **transaction metadata** (`Metadatum`, the auxiliary-data segment, Shelley onwards);
  (c) a **native script** (`Timelock`/`MultiSig`) in the witness set, the auxiliary data, or a
  reference script.
- **Behaviour**: no decoder in the ledger carries a depth counter. I grepped
  `libs/cardano-ledger-binary/src` for any depth limit and there is none.
  `decodeMetadatum` recurses through `decodeListN`/`decodeMapN`;
  `PlutusCore.Data.decodeData` recurses through `decodeList`/`decodeMap`/`decodeConstr`;
  `TimelockRaw`'s `decRaw 1/2/3` recurse through `decodeStrictSeq`. Haskell survives this
  because `cborg`'s `Decoder` is a CPS monad whose continuations live on the heap, and GHC's
  stack limit defaults to 80% of physical memory.
  Cheapest encodings per nesting level: **1 byte** for `Data` and `Metadatum`
  (`0x81` = definite array of 1), **3 bytes** for a native script
  (`82 01 81` = `[1, [child]]` = `RequireAllOf [child]`).
- **Naive-implementation trap**: a Java recursive-descent CBOR decoder blows the JVM stack at
  roughly 5 000–10 000 frames on a default 512 KiB–1 MiB thread stack. A 16 KiB inline datum
  nested `0x81 0x81 …` is ~16 000 levels; a 90 KiB block body is ~90 000. The JVM raises
  `StackOverflowError`, which is an `Error`, not an `Exception` — a `catch (Exception e)`
  around the decoder does **not** catch it, so it escapes as a thread death rather than a clean
  block rejection. Worse, `StackOverflowError` can leave partially-initialised state behind.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:223-229`
  ```haskell
  decodeListN :: Int -> [Metadatum] -> Decoder s [Metadatum]
  decodeListN !n acc =
    case n of
      0 -> return $! reverse acc
      _ -> do
        !t <- decodeMetadatum
        decodeListN (n - 1) (t : acc)
  ```
  and `eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:240-242`
  (`:239` is `decRaw 0`, the *non*-recursive leaf)
  ```haskell
      decRaw 1 = Ann (SumD TimelockAllOf) <*! D (sequence <$> decCBOR)
      decRaw 2 = Ann (SumD TimelockAnyOf) <*! D (sequence <$> decCBOR)
      decRaw 3 = Ann (SumD TimelockMOf) <*! Ann From <*! D (sequence <$> decCBOR)
  ```
- **Consequence if wrong**: the inline-datum variant is the dangerous one, because a
  transaction carrying a deeply-nested **inline datum** is *fully valid*: nothing bounds the
  size of a `TxOut` other than `maxTxSize` and min-UTxO
  (`Alonzo.validateOutputTooBigUTxO` measures only the **`Value`** against `maxValSize`, not
  the datum — `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:402-404`).
  A 16 KiB datum costs ~69 ADA of locked min-UTxO at 4 310 lovelace/byte and is otherwise an
  ordinary transaction. Haskell accepts the block; the Java node dies on it. That is a
  one-transaction chain split, and the attacker keeps the 69 ADA.
- **Test vector**: `a0` (empty metadata map) is the control. The attack input is a Babbage+
  transaction with one output `[addr, coin, [1, 24(h'<D>')]]` where `<D>` is 16 000 repetitions
  of `0x81` followed by `0x00`. Required behaviour: decode successfully to
  `List [List [ … List [I 0] … ]]`, then accept the transaction. An iterative decoder with an
  explicit work stack, or a hard depth cap applied *identically on both sides* (which would
  itself be a divergence), are the only two options.
- **Existing catalogue entry**: **duplicates BND-25**
  (`conformance/catalogue/18-decoder-boundaries.md:1075`) — "There is NO nesting-depth limit
  anywhere — not in `cborg`, not in the ledger; the practical ceiling is `maxTxSize`",
  CONSENSUS-CRITICAL, same `appliesTo`. Also `CDL-40` (Plutus `Data` depth,
  `conformance/catalogue/15-cddl-vs-code.md:1819`) and `SCR-49` (native-script depth in the
  *evaluator*), both already in `THREAT-INDEX.md` classes 2 and 3 with a vector. See those
  rather than restating. CBOR-93 covers Plutus `Data` *leaf* chunking, not depth.
- **Already bounded by**: NONE inside the ledger. The only bound is the number of bytes the
  network layer will hand the decoder.

### ADV-L-02: a nested native script is copied once per level — quadratic memory at decode time
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MAY-HARDEN — memory strategy is not consensus-observable: byte-array slices
  decode to the same value and the same `MemoBytes` hash preimage as the reference's
  per-node copies, at O(n) instead of O(n²).
- **Threat class**: EXHAUSTION
- **Reachable from**: a native script (`Timelock`, Allegra+; `MultiSig`, Shelley) anywhere it
  appears — witness set key 1, auxiliary-data key 1, or a Babbage+ reference script — through
  `DecCBOR (Annotator (MemoBytes t))`.
- **Behaviour**: `Timelock` and `MultiSig` are `MemoBytes` at **every node of the tree**, not
  just the root (`Allegra/Scripts.hs:253`: `newtype Timelock era = MkTimelock (MemoBytes (TimelockRaw era))`,
  and `TimelockRaw` holds `StrictSeq (Timelock era)` recursively). The `Annotator` instance
  runs `mkMemoBytesForce`, which is documented as making a **copy** so the enclosing lazy
  bytestring can be released. `mbRawType` is strict and the copy is forced with `$!`, and
  `StrictSeq` forces its elements to WHNF, so decoding materialises a private
  `ShortByteString` for every subtree. Total heap = Σ(subtree sizes) = **O(n·d)**.
  At 3 bytes per level, d ≈ n/3 and the sum is ≈ **n²/6**.
  n = 16 384 (`maxTxSize`) → **≈ 45 MB**. n = 90 112 (`maxBlockBodySize`) → **≈ 1.35 GB**.
  From Babbage on, `validateScriptsWellFormed` additionally `deepseq`s every native script, so
  even a lazier decoder would be forced.
- **Naive-implementation trap**: a Java implementation that stores each node's original bytes
  as a fresh `byte[]` (the obvious translation of `MemoBytes`) reproduces the same quadratic
  blow-up and OOMs. The *correct* Java shape — a `(byte[] backing, int offset, int length)`
  slice, or `ByteBuffer.slice()` — is O(n) and strictly better. The trap is that the
  Haskell source *looks* like it is just remembering bytes.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/MemoBytes/Internal.hs:232-238`
  ```haskell
  -- | Same as `mkMemoBytes`, but immediately makes a copy of the original bytes, in order to ensure
  -- that potentially much larger source `LazyByteString` is not retained in memory.
  mkMemoBytesForce :: t -> BSL.ByteString -> MemoBytes t
  mkMemoBytesForce t bsl =
    -- Note: we cannot simply use `toStrict` here, since it does not guarantee a copy, which is why we
    -- must convert it to a `ShortByteString` and ensure it is fully evaluated.
    mkMemoBytesShort t $! toShort $ BSL.toStrict bsl
  ```
  and `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:513-515`
  ```haskell
      Nothing ->
        case getNativeScript script of
          Just timelockScript -> deepseq timelockScript True
  ```
- **Consequence if wrong**: this is a cost the **Haskell node already pays** — it is not a
  divergence, it is a shared weakness. The attacker's cost is one block-sized transaction; the
  network's cost is ~1.35 GB of transient allocation per node that decodes it. A Java
  implementation using slices is *less* vulnerable than the reference, which is fine
  (memory usage is not consensus-observable). Say plainly: this does not split the chain, it
  just makes both nodes expensive to run.
- **Test vector**: a witness set containing one native script of 90 000 bytes shaped
  `82 01 81` × 29 999 then `82 04 00`. Required behaviour: decode to a 29 999-deep
  `RequireAllOf` chain, and `evalTimelock` it in linear time (it is linear —
  `Allegra/Scripts.hs:490-496` visits each node once with short-circuiting `all`/`any`).
- **Existing catalogue entry**: sharpens CBOR-21 (segment/`MemoBytes` hashes are over received
  byte spans) and ADR-24
- **Already bounded by**: `maxBlockBodySize` on the block-decode path only; nothing on the
  mempool path inside the ledger.

### ADV-L-03: every `UnitInterval`-family field accepts negative denominators and arbitrary bignums before PV 12, and stops accepting them at PV 12
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the field is `sppMargin`, the PV-12 swap is at
  `BaseTypes.hs:419-428`, and the finding duplicates `CDL-04` rather than being novel
- **Deviation**: MUST-INHERIT — `30([-1,-2])` is a valid `1/2` margin below PV 12 and a
  decode failure from PV 12; rejecting it early rejects ordinary pool-registration
  certificates and forks Bean off the chain on one cheap transaction.
- **Threat class**: DIVERGENCE
- **Reachable from**: any `UnitInterval` / `NonNegativeInterval` / `PositiveUnitInterval` /
  `PositiveInterval` on the wire. The cheapest hostile one needs no governance at all:
  **`sppMargin :: !UnitInterval` in `StakePoolParams`**
  (`libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:459`), cert tag 3, which any
  peer can put in any transaction. Also every `PParamsUpdate` rational
  (`ppuA0`, `ppuRho`, `ppuTau`, `ppuD`, `Prices`, `PoolVotingThresholds`,
  `DRepVotingThresholds`) inside a Conway `ParameterChange` proposal.
- **Behaviour**: two different decoders, selected by the **decoder** version
  (= `eraProtVerLow @era`, CBOR-79), with **different accepted sets**:
  - Conway and earlier (decoder version 9) go through `FromCBOR (BoundedRatio b a)` →
    `Plain.decodeRationalWithTag`, which reads both components with `decodeInteger`
    (so bignum tags 2/3 and negatives are fine) and rejects only `d == 0`. `n % d` then
    **reduces by gcd and normalises the sign**, and `fromRationalBoundedRatio` applies the
    `0 <= n,d <= maxBound::Word64` check to the *reduced* pair.
    So `30([-1, -2])` decodes to `1/2` and is a **valid** margin.
    So does `30([2, 4])`, and so does `30([2^65, 2^66])`.
  - Dijkstra (decoder version 12) switches to `decodeIntegralRational @Word64`, which decodes
    each component *as a `Word64`* before forming the ratio. Negatives, bignums and anything
    ≥ 2^64 are now hard decode failures. The accepted set **shrinks** at the era boundary.
- **Naive-implementation trap**: a Java implementation reads the tag-30 pair into two `long`s
  (or into `BigInteger` and then rejects `d < 0` as "obviously malformed"), and rejects
  `30([-1,-2])`. Haskell accepts it as 1/2. The pool registration is valid on the Haskell
  chain and invalid on the Java one. Equally: an implementation that checks
  `0 <= n <= 2^64-1 && 1 <= d <= 2^64-1` **before** reducing rejects `30([2^65, 2^66])`,
  which Haskell accepts as 1/2. The order is: decode as arbitrary precision → reject `d == 0`
  → reduce by gcd and move the sign to the numerator → *then* bound-check.
- **Evidence**: `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-167`
  ```haskell
  decodeRationalWithTag = do
    assertTag 30
    (numValues, values) <- decodeCollectionWithLen decodeListLenOrIndef decodeInteger
    case values of
      [n, d] -> do
        when (d == 0) (fail "Denominator cannot be zero")
        pure $! n % d
  ```
  and `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:349-361`
  ```haskell
  fromRationalBoundedRatio r
    | n < minVal || d < minVal || n > maxVal || d > maxVal = Nothing -- protect against overflow
    | otherwise = fromRatioBoundedRatio $ fromInteger n % fromInteger d
    where
      minVal = toInteger (minBound :: a)
      maxVal = toInteger (maxBound :: a)
      n = numerator r
      d = denominator r
  ```
  and the PV-12 swap at `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:419-428`
  (`:415-418` are the instance-head constraints, not the swap)
  ```haskell
    decCBOR =
      ifDecoderVersionAtLeast
        (natVersion @12)
        ( do
            r <- decodeIntegralRational @a
            case boundRational r of
              Nothing -> cborError $ DecoderErrorCustom "BoundedRatio" (Text.pack $ show r)
              Just u -> pure u
        )
        (fromPlainDecoder fromCBOR)
  ```
  with `decodeIntegralRational` at
  `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-271` reading
  `decodeList (decCBOR @a)` — i.e. `Word64` components, so negatives and bignums cannot decode
  at all.
- **Consequence if wrong**: a chain split from a single, cheap, otherwise-legitimate pool
  registration certificate. It needs no scripts, no governance and no unusual protocol
  parameters, and it is the one finding in this sweep that a hostile peer can use today with no
  special position — Java *rejects* what Haskell *accepts*, so an honest block producer mints
  the block that splits the Java node off. It is **not** novel, however: `CDL-04` found it
  independently on the same date, with a cheaper vector.
- **Test vector**: a `PoolRegistration` certificate whose `margin` field is
  `d8 1e 82 20 21` (`30([-1, -2])`). Required behaviour under a Conway decoder: accept, with
  `margin == 1/2`. Second vector: `d8 1e 82 c2 49 01 00…00 c2 49 02 00…00`
  (`30([2^65, 2^66])`) → accept, `margin == 1/2`. Third vector: the same two bytes under a
  Dijkstra decoder → **reject**.
- **Existing catalogue entry**: **duplicates CDL-04**
  (`conformance/catalogue/15-cddl-vs-code.md:189`), which found it independently on the same
  date, graded CONSENSUS-CRITICAL, with the same evidence and the same decode/reduce/bound
  ordering, and a cheaper vector — `ppuRho`, body key 10, five bytes: `a10ad81e822021` — than a
  pool registration, which additionally costs a 500 ADA deposit unless the pool already exists.
  See `CDL-04` rather than restating. Also sharpens CBOR-41 and FEE-31.
- **Already bounded by**: `d == 0` is rejected at both versions; the reduced pair is bounded by
  `Word64` at both versions.

### ADV-L-04: every supplied vkey and bootstrap witness is verified, needed or not — and there is no cap on how many
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — verifying only the *needed* witnesses accepts transactions
  the Haskell rejects with `InvalidWitnessesUTXOW`; the whole supplied set is part of the
  acceptance predicate, and the shortcut is the accepting direction.
- **Threat class**: DIVERGENCE (with an ASYMMETRY tail)
- **Reachable from**: witness-set key 0 (`vkeywitness`) and key 2 (`bootstrap_witness`), in
  every era from Shelley through Dijkstra, via `validateVerifiedWits` in the UTXOW rule.
- **Behaviour**: `validateVerifiedWits` filters the **entire** provided witness set through
  `verifyWitVKey` / `verifyBootstrapWit`. It has no relationship to
  `getWitsVKeyNeeded`, which is a separate, later predicate
  (`validateNeededWitnesses`). Extraneous *vkey* witnesses are not themselves a failure
  (UTX-34) — but an extraneous witness whose **signature does not verify** produces
  `InvalidWitnessesUTXOW` and kills the transaction. Every era routes here: Shelley
  (`Rules/Utxow.hs:320`), Alonzo (`Rules/Utxow.hs:360`), Babbage (`Rules/Utxow.hs:381`),
  Conway (its `transitionRules = [Babbage.babbageUtxowTransition @era]`,
  `Conway/Rules/Utxow.hs:209`), Dijkstra (`Rules/Utxow.hs:290`, `Rules/SubUtxow.hs:240`).
- **Naive-implementation trap**: the obvious optimisation — "compute the needed key-hash set,
  then verify only the witnesses whose key hashes are in it" — is *wrong in the accepting
  direction*. It accepts a transaction that Haskell rejects. This is the single most likely
  performance shortcut a reimplementer will reach for, and it is a consensus break.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:402-417`
  ```haskell
  validateVerifiedWits tx =
    failureOnNonEmpty (failed <> failedBootstrap) InvalidWitnessesUTXOW
    where
      txBody = tx ^. bodyTxL
      txBodyHash = extractHash (hashAnnotated txBody)
      wvkKey (WitVKey k _) = k
      failed =
        wvkKey
          <$> filter
            (not . verifyWitVKey txBodyHash)
            (Set.toList $ tx ^. witsTxL . addrTxWitsL)
  ```
- **Consequence if wrong**: chain split. A block containing a transaction that is otherwise
  perfectly valid but carries one junk extra witness is invalid on the Haskell chain and valid
  on the shortcut chain. The asymmetry tail is minor and worth saying so about: at ~102 wire
  bytes per `WitVKey` and ~45 µs per Ed25519 verification, a 90 KiB block body of nothing but
  witnesses is ~880 verifications ≈ 40 ms. That is not a DoS.
- **Test vector**: a valid 1-input 1-output transaction, correctly witnessed, plus one extra
  `WitVKey` whose 64-byte signature is all zeros. Required behaviour: `InvalidWitnessesUTXOW`,
  transaction rejected. Control: the same transaction with the extra witness *correctly*
  signed over the same body hash → accepted (extraneous but valid).
- **Existing catalogue entry**: sharpens UTX-34 and UTX-01
- **Already bounded by**: `maxTxSize` bounds the count; nothing bounds it at decode.

### ADV-L-05: every script witness and every reference script is fully deserialised, even in a transaction that is already doomed
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the flat decode is cached per provided script,
  `ppMaxRefScriptSizePerTxG` bounds UTxO-resolved reference scripts only, and the predicate
  carries the `static` label so it is skipped on re-application
- **Deviation**: MUST-INHERIT — the eager well-formedness pass over *all* witness and
  reference scripts is acceptance, not cost: a lazy decoder silently accepts a transaction
  carrying an unneeded malformed Plutus blob that the Haskell rejects.
- **Threat class**: ASYMMETRY
- **Reachable from**: witness-set key 3/6/7 (Plutus scripts) and the `script_ref` field of any
  output, Babbage onwards, via `validateScriptsWellFormed` in UTXOW.
- **Behaviour**: `validateScriptsWellFormedTxOuts` maps `isValidScript` over **all** witness
  scripts and **all** reference scripts in the transaction's outputs and collateral return —
  not the *needed* ones. `isValidScript` on a Plutus script runs
  `isValidPlutus v = isValidPlutusRunnable . decodePlutusRunnable v`, i.e. a full flat decode
  and well-formedness check — but only on a cache **miss**. `asatPlutusRunnableCache`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:562`, built by
  `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/UTxO.hs:442-465`) memoises at most one flat
  decode per distinct *provided* script
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:509-510` is the cache hit).
  Reference scripts in the transaction's own outputs are not in `ScriptsProvided`, are never
  cached, and always take the full-decode branch. On a native script it `deepseq`s the whole
  tree (see ADV-L-02).
  It is scheduled with `runTestOnSignal`, and because STS rules do not short-circuit (UTX-01),
  the work happens even when the transaction is already going to fail — including when the
  script is extraneous and will be rejected by `ExtraneousScriptWitnessesUTXOW` (SCR-40).
  `runTestOnSignal` carries the `static` label
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Rules/ValidationMode.hs:103-104`;
  `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:394`), so this predicate does
  **not** run on block re-application. A Java node must reproduce that asymmetry or it will do
  more work than the reference on replay.
- **Naive-implementation trap**: the natural Java shape is to deserialise a script lazily, the
  first time it is actually needed for evaluation or hashing. That is *cheaper* and does not
  change acceptance for a well-formed script — but it **does** change acceptance for a
  malformed one: Haskell rejects a transaction carrying an unneeded malformed Plutus blob with
  `MalformedScriptWitnesses`; a lazy implementation never looks at it and accepts.
- **Evidence**: `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:279-289`
  ```haskell
  validateScriptsWellFormedTxOuts plutusScriptsCache pp witScripts txOuts =
    sequenceA_
      [ failureOnNonEmptySet (filterInvalidScripts witScripts) MalformedScriptWitnesses
      , failureOnNonEmptySet (filterInvalidScripts refScripts) MalformedReferenceScripts
      ]
    where
      filterInvalidScripts =
        Map.keysSet
          . Map.filterWithKey
            (\scriptHash -> not . isValidScript plutusScriptsCache (pp ^. ppProtocolVersionL) scriptHash)
  ```
- **Consequence if wrong**: two separate consequences. (a) Acceptance divergence on a malformed
  unneeded script — a real chain split, cheap to trigger. (b) A mempool cost asymmetry: an
  *invalid* transaction pays no fee, so an attacker can submit 16 KiB of maximally expensive
  Plutus blobs, have them all flat-decoded, and have the transaction rejected for free. The
  per-transaction cost is on the order of hundreds of microseconds, so (b) alone is untidy
  rather than dangerous; (a) is the finding that matters.
- **Test vector**: a transaction spending one ordinary key-locked input, carrying in its
  witness set one `PlutusV3` script whose bytes are `0xFF 0xFF 0xFF 0xFF` (not valid flat).
  Required behaviour: `MalformedScriptWitnesses` (and, separately,
  `ExtraneousScriptWitnessesUTXOW`), transaction rejected — not "ignored because unused".
- **Existing catalogue entry**: sharpens SCR-40, SCR-61, UTX-34
- **Already bounded by**: `maxTxSize` only. `ppMaxRefScriptSizePerTxG`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:982`, the literal is `200 * 1024`)
  bounds reference scripts resolved *from the UTxO*
  (`eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:166-170`, via `validateRefScriptSize`),
  **not** the ones this transaction creates in its own outputs — which is exactly what
  `validateScriptsWellFormedTxOuts` iterates.

### ADV-L-06: length-prefixed collections never pre-allocate — and the source says why
- **Severity**: VALIDITY
- **Verified**: OVERSTATED by review 2026-09-07 — the reference has no such surface at all
  (`decodeVector` has no callers in the ledger) and the oversized header is rejected either
  way, so this costs nothing and is reimplementation guidance, not reachable attack surface
- **Deviation**: MECHANISM-FREE — the oversized header is rejected either way, so Bean may
  refuse to size any allocation from a peer-supplied count; the bound belongs on the
  allocation, never on the element count, which must stay unbounded.
- **Threat class**: EXHAUSTION
- **Reachable from**: any CBOR array or map header in any peer-supplied structure — a
  `Metadatum` list, a `TxDats` map, a witness list, a `MultiAsset` map — **in a naive
  reimplementation only**. There is no reference-side path at all: no ledger decoder allocates
  from a length header, and `decodeVector`, the one bulk allocator, has **no callers in the
  ledger**.
- **Behaviour**: every collection decoder in the ledger reads elements one at a time and lets
  the *input* run out. `decodeMetadatum` takes an `Int` length and loops; `decodeCollection`
  builds a list incrementally; the one decoder that genuinely does bulk allocation,
  `decodeVector`, explicitly chunks it against `peekAvailable`. So a header claiming
  `0x9B FFFFFFFFFFFFFFFF` elements costs nothing beyond the bytes actually present.
- **Naive-implementation trap**: `new ArrayList<>(len)`, `new byte[len]`, `new Object[len]`,
  or a `HashMap` sized from a map header. A single 9-byte token
  (`9b ff ff ff ff ff ff ff ff`) then asks the JVM for a 2^64-element array — either
  `OutOfMemoryError` / `NegativeArraySizeException` (an `Error`/`RuntimeException` that may
  escape the decoder's `catch`), or, on a smaller value like `0x9A 0x0F 0xFF 0xFF 0xFF`
  (268 M elements), a successful ~2 GB allocation from **5 bytes of input**. That is the
  cheapest amplification available against a naive decoder — and it exists only there.
  `decodeVector`'s own chunking is not a model to copy verbatim either: `chunkSize = max limit
  128` where `limit = peekAvailable` allocates `limit` *elements* per chunk against that many
  available *bytes* — for a boxed `Vector` that is ~8 bytes of pointer array per input byte,
  plus a free 128-element floor. Moot in this repository (no callers), but if this finding is
  to be the canonical statement of the rule, the rule is: **never derive an allocation from a
  length header *or* from a byte count**.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:187-192` — the
  comment is the ledger authors documenting exactly this reasoning (`:181-186` is the
  `TypeStringIndef` branch)
  ```haskell
      -- Why does it work to do the same thing here for 32 and 64bit list len
      -- tokens? On 32bit systems the decodeListLen will fail if the value
      -- really is bigger than maxBound :: Int, and on 64bit systems if a value
      -- that big is provided, then it'll fail when it runs out of input for
      -- such a big list. Hence we can do exactly the same for the 32bit and
      -- 64bit cases.
  ```
  and the deliberate mitigation at
  `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1107-1125`
  ```haskell
    sz <- decodeLen
    limit <- peekAvailable
    if sz <= limit
      then replicateFun sz
      else do
        let chunkSize = max limit 128
            (d, m) = sz `divMod` chunkSize
        containers <- sequence $ replicateFun m : replicate d (replicateFun chunkSize)
        return $! concatList containers
  ```
- **Consequence if wrong**: on the reference side, nothing at all, and that is the whole
  point. The oversized header is rejected either way and the reference never allocates from
  one, so this is **not reachable attack surface** and should not be counted as such — it is
  decoder-discipline guidance for the reimplementation, and belongs with the Java traps rather
  than in a count of reachable findings. Get it wrong in Java and a single malformed
  transaction offered over TxSubmission kills that node with an OOM before any validation runs;
  get it right and there is nothing to see.
- **Test vector**: metadata value `9b ff ff ff ff ff ff ff ff` with no following bytes.
  Required behaviour: a clean decoder failure ("end of input"), no allocation proportional to
  the header. Second vector: `9a 0f ff ff ff` followed by two `00` bytes → same.
- **Existing catalogue entry**: **duplicates CBOR-50**, which `THREAT-INDEX.md` already
  classifies as *not* attack surface — "`decodeVector` has no callers in the ledger", with
  `appliesTo` = "no ledger wire type — general implementation guidance only". See
  `THREAT-INDEX.md`, "Not reachable because the code path does not exist", rather than
  restating it here.
- **Already bounded by**: in Haskell, by the incremental decoder itself. Nothing enforces this
  on a reimplementation; it is a discipline, not a check.

### ADV-L-07: indefinite-length text chunks are each decoded as UTF-8 independently, and malformed UTF-8 is a hard failure
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the indefinite form is ungated inside `Metadatum` at
  every version, per-chunk UTF-8 is RFC 8949 §3.2.3 rather than a ledger quirk, and the
  finding duplicates `CBOR-30`/`CBOR-92`
- **Deviation**: MUST-INHERIT — per-chunk UTF-8 decoding and a hard failure on malformed
  input decide whether a certificate is accepted; U+FFFD substitution changes both the
  decoded content and the `textSizeN` length verdict.
- **Threat class**: DIVERGENCE
- **Reachable from**: `Url` and `DnsName` in a stake-pool registration certificate's relays and
  metadata, and the `Anchor` URL of a Conway governance proposal / DRep registration — all
  peer-controlled. The indefinite form is accepted from decoder version 12 (Dijkstra) for
  `Url`/`DnsName`/`Anchor`
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1555-1561`) — but
  inside `Metadatum` it is accepted at **every** version, because `decodeStringIndefLen` /
  `decodeByteArrayIndefLen` are called directly and ungated
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:172,182`). See CBOR-30.
- **Behaviour**: `decodeStringIndefLen` loops over the chunks calling `decodeStringDefinite`,
  which returns a `Text` **per chunk**, and concatenates the *decoded* values. Structurally,
  each chunk must therefore be independently well-formed UTF-8 — a multi-byte code point split
  across a chunk boundary cannot decode. This is **not** a ledger quirk: RFC 8949 §3.2.3
  requires exactly this of indefinite-length text strings
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1573-1581`). The
  trap is that a naive Java decoder concatenates first. The length bound is then applied to the
  decoded text's UTF-8 byte length (`textSizeN` uses `lengthWord8`), not to the wire bytes.
- **Naive-implementation trap**: two distinct Java mistakes. (a) Concatenating the raw chunk
  bytes and then doing one `new String(all, UTF_8)` accepts a split code point that Haskell
  rejects. (b) `new String(bytes, UTF_8)` **silently substitutes U+FFFD** for malformed
  sequences instead of throwing — so a URL with an invalid UTF-8 byte is accepted with
  different content, and because U+FFFD is 3 bytes in UTF-8, a 127-byte malformed URL can even
  cross the 128-byte `textSizeN` bound and flip the *length* decision too. Use
  `CharsetDecoder` with `CodingErrorAction.REPORT`.
- **Evidence**: `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1573-1590`
  ```haskell
  decodeStringIndefLen :: Decoder s Text.Text
  decodeStringIndefLen = do
    decodeStringIndef
    decodeSequenceLenIndef
      (\b t -> b <> B.fromText t)
      mempty
      (LT.toStrict . B.toLazyText)
      decodeStringDefinite
  ```
  and `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:645-649`
  ```haskell
  textSizeN :: MonadFail m => Int -> Text -> m Text
  textSizeN n t =
    let len = lengthWord8 t
     in if len <= n
          then pure t
  ```
- **Consequence if wrong**: a pool registration or governance anchor accepted by one side and
  rejected by the other. Low frequency in practice — nobody puts split code points in a pool
  URL by accident — but trivially weaponisable once known, and it costs an attacker one
  ordinary certificate.
- **Test vector**: under a Dijkstra decoder, a relay URL encoded as
  `7f 61 c3 61 a9 ff` (indefinite text, chunk 1 = `0xC3`, chunk 2 = `0xA9`, i.e. "é" split).
  Required behaviour: **reject**. Control: `7f 62 c3a9 ff` (one chunk holding both bytes) →
  accept as "é". Third vector: definite text `61 ff` (a lone `0xFF`) → reject, do not
  substitute.
- **Existing catalogue entry**: **duplicates CBOR-30** ("chunked bytestrings are accepted only
  from PV 12 in ordinary fields — but at *every* version inside `Metadatum`") and **CBOR-92**;
  both are already in `THREAT-INDEX.md` class 1a — see there rather than restating. The
  genuinely new part is the split-code-point case and the `new String(bytes, UTF_8)` U+FFFD
  substitution. Also sharpens CBOR-46.
- **Already bounded by**: `textSizeN 128` (PV ≥ 9) / `textSizeN 64` (PV < 9) on the *decoded*
  byte length.

### ADV-L-08: the only thing keeping a compact `MaryValue`'s `Word16` offsets from wrapping is a decode-time check, and the `assert` that looks like the guard is compiled out
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the boundary controls were wrong (`44n + 28p` is
  always even), name length does not enter the predicate, and this *contradicts* `FEE-09`
  rather than sharpening it
- **Deviation**: MUST-INHERIT — `44n + 28p <= 65535` on the pruned map is a *decode-time*
  accept/reject boundary rather than a UTXO rule, so its placement is fixed; only the
  internal representation behind it is Bean's to choose.
- **Threat class**: INTEGER
- **Reachable from**: the `Value` of any `TxOut` (all eras from Mary), through
  `DecCBOR (CompactForm (Value era))` → `decodeMaryValue` → `to`.
- **Behaviour**: `CompactValue`'s representation packs a multi-asset value into one
  `ShortByteString` with **`Word16`** offsets into it. `to` builds those offsets with
  `fromIntegral` at type `Word16` (silent wrap) and with `enumFromThen` at `Word16` (silent
  truncation of the offset list, which would then make `pidOffset`'s `fromJust` throw). The
  guard that appears to prevent this is `assert (isMultiAssetSmallEnough ma)` — and per the
  framing note, `assert` is a **no-op** in the shipped node. The real guard is in the
  *decoder*: `decodeMultiAsset` runs `isMultiAssetSmallEnough` unconditionally at every
  protocol version and fails the decode. The bound is `44n + 28p <= 65535`, a conservative
  over-approximation of the true representation size `12n + 28p + Σ|distinct names|` (it
  assumes every name is the maximum 32 bytes), so it is genuinely safe.
- **Naive-implementation trap**: a Java implementation that treats "value too big" as a UTXO
  *rule* (it looks like one — `maxValSize` / `OutputTooBigUTxO` is right there) and applies it
  after decoding will accept, at decode time, a value the Haskell decoder rejects — and if it
  copies the compact `Word16`-offset representation, it will also produce out-of-bounds
  offsets. The check belongs in the **decoder**, before any rule runs, and it is
  `44n + 28p <= 65535` on the *pruned* map (at PV < 9 zeros are pruned first, FEE-53) — not
  `maxValSize`, which is a separate, later, byte-length check.
- **Evidence**: `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:326-337`
  ```haskell
  decodeMultiAsset decodeAmount = do
    ma <-
      ifDecoderVersionAtLeast
        (natVersion @12)
        decodeDijkstra
        $ ifDecoderVersionAtLeast
          (natVersion @9)
          decodeConway
          decodeWithPrunning
    ma <$ unless (isMultiAssetSmallEnough ma) (fail "MultiAsset is too big to compact")
  ```
  versus the stripped guard at `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:598-599`
  ```haskell
  to v@(MaryValue _ ma) = do
    c <- assert (isMultiAssetSmallEnough ma) (toCompact ada)
  ```
- **Consequence if wrong**: the transaction is rejected either way *if* the reimplementation
  applies the bound at all — the cost of getting the placement wrong is a decode/reject
  divergence on an input near the boundary, plus memory unsafety in an implementation that
  mirrors the `Word16` packing. Do not overstate it: the Haskell node is safe here.
- **Test vector**: a `TxOut` whose value holds one policy with 1 490 distinct asset names
  (44·1490 + 28 = 65 588 > 65 535). Required behaviour: **decode failure**
  `"MultiAsset is too big to compact"` — not a UTXO predicate failure, and not acceptance. The
  predicate is `44 · (total asset count) + 28 · (policy count)`
  (`eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:721-723`); actual name lengths do not enter
  it, so the vector behaves identically with 1-byte names — 32 bytes is the worst case the
  *coefficient* encodes, not an input requirement. Boundary controls at `p = 1`: **1 488**
  names (`44·1488 + 28 = 65 500`) → **accept**; **1 489** names (`65 544`) → **reject**. Note
  that `44n + 28p` is always **even**, so no input can hit 65 535 exactly.
- **Existing catalogue entry**: **corrects FEE-09**
  (`conformance/catalogue/02-fees-value-arithmetic.md:191`), which reads
  `cardano-ledger-mary.cabal:104` without the `if flag(asserts)` guard on `:103` and therefore
  claims the `assert` is live in release builds. It is not, and `THREAT-INDEX.md`'s class-2
  `FEE-09` crash row rests on the same misreading — both need withdrawing. Sharpens FEE-10 and
  FEE-53.
- **Already bounded by**: `decodeMultiAsset`'s unconditional `isMultiAssetSmallEnough` check.

### ADV-L-09: `ppuWellFormed` does not forbid `nOpt = 0` below protocol version 11, and a zero `nOpt` makes the reward calculation `error` out
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the function runs to `:963`, and the finding
  sharpens `GOV-50` and the catalogue-08 PV-11 gate rather than being novel
- **Deviation**: MUST-INHERIT — the version gate *is* the acceptance predicate: adding the
  sensible unconditional `nOpt /= 0` guard rejects a PV 9/10 proposal the Haskell accepts,
  and splits the chain at submission, long before enactment.
- **Threat class**: CRASH
- **Reachable from**: a Conway `ParameterChange` governance action in a peer-submitted
  transaction, through GOV's `actionWellFormed` → `ppuWellFormed`, and then — only if the
  action is ratified and enacted — through the epoch-boundary reward calculation.
- **Behaviour**: `ppuWellFormed` guards a dozen fields against zero, but the `nOpt` guard is
  itself gated: `pvMajor pv < natVersion @11 || isValid (/= 0) ppuNOptL`. At Conway PV 9 and
  PV 10 a proposal setting `nOpt = 0` is well-formed and enactable. `mkPoolRewardInfo` then
  evaluates `pp_nOpt = (pp ^. ppNOptL) \`nonZeroOr\` error "nOpt is zero"`, which is a bare
  Haskell `error` inside RUPD — not a predicate failure, and there is nowhere in that rule to
  report one.
- **Naive-implementation trap**: none, in the sense that a Java node that divides by zero here
  dies too. The trap is the *check*: a reimplementation that adds the `nOpt /= 0` guard
  unconditionally (the sensible thing) will reject a `ParameterChange` proposal at PV 9/10 that
  Haskell accepts, splitting the chain at the moment the proposal is submitted — long before
  anyone would notice the underlying bug.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:936-963` (the function
  runs to `:963`; the `nOpt` clause is at `:953-954`)
  ```haskell
    ppuWellFormed pv ppu =
      and
        [ isValid (/= 0) ppuMaxBBSizeL
        …
        , ppu /= emptyPParamsUpdate
        , pvMajor pv < natVersion @11
            || isValid (/= 0) ppuNOptL
        ]
  ```
  and `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:384`
  ```haskell
        pp_nOpt = (pp ^. ppNOptL) `nonZeroOr` error "nOpt is zero"
  ```
  For corroboration that the `error` was a choice and not a necessity: the sibling caller has a
  safe fallback — `libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:157` uses
  `nonZeroOr (knownNonZeroBounded @1)`. Only the consensus reward path chose `error`.
- **Consequence if wrong**: the *enactment* path requires DRep and SPO ratification, so this is
  not a one-peer kill. The *acceptance* path is one-peer: getting `ppuWellFormed` wrong by
  even one clause splits the chain on proposal submission. Replicate the version gate exactly.
- **Test vector**: at PV 10, a `ParameterChange` proposal whose only field is `nOpt = 0`.
  Required behaviour: **accepted** by GOV (well-formed). The same proposal at PV 11:
  `MalformedProposal`.
- **Existing catalogue entry**: **sharpens GOV-50**
  (`conformance/catalogue/04-conway-governance.md:1799`) — `ppuWellFormed`'s "no zero" list and
  its two protocol-version-gated clauses — together with the PV-11 gate recorded at
  `conformance/catalogue/08-era-translation-hardfork.md:709`, which quotes the `nOpt` clause
  verbatim. `THREAT-INDEX.md` already grades `GOV-50` "reachable but the attacker pays more
  than we do". See those rather than restating; the new part is the `Rewards.hs:384` `error` on
  the other end.
- **Already bounded by**: from PV 11 onwards, `isValid (/= 0) ppuNOptL`.

### ADV-L-10: one `UnRegDRep` certificate walks that DRep's entire delegator set, and nothing bounds it
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — clearing every delegator's DRep field is ledger state, so no
  cap on `drepDelegs` is available; only the index used to find them (a reverse edge versus
  a scan of all accounts) is free.
- **Threat class**: ASYMMETRY
- **Reachable from**: a single `UnRegDRepTxCert` (Conway certificate) in an ordinary
  transaction, through the GOVCERT rule.
- **Behaviour**: unregistering a DRep clears the DRep-delegation field on **every account that
  delegated to it**, by folding `Map.adjust` over `drepDelegs dRepState` — an unbounded
  `Set (Credential Staking)` — against the global accounts map. Delegating to a DRep does not
  require the DRep's consent, and the DRep deposit is *refunded* by the same certificate. So a
  minimum-fee transaction forces O(D · log |accounts|) work where D is chosen by the attacker
  in advance, at the cost of D refundable stake-key deposits.
- **Naive-implementation trap**: an implementation that stores the delegation edge only in the
  forward direction (account → DRep) and iterates *all* accounts here turns O(D) into
  O(|accounts|) — millions of entries per certificate. Keep the reverse index; the Haskell
  does.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:246-254`
  ```haskell
          clearDRepDelegations delegs accountsMap =
            foldr (Map.adjust (dRepDelegationAccountStateL .~ Nothing)) accountsMap delegs
        pure $
          case mDRepState of
            Nothing -> certState'
            Just dRepState ->
              certState'
                & certDStateL . accountsL . accountsMapL
                  %~ clearDRepDelegations (drepDelegs dRepState)
  ```
  with `drepDelegs :: !(Set (Credential Staking))` at
  `libs/cardano-ledger-core/src/Cardano/Ledger/DRep.hs:170`.
- **Consequence if wrong**: this is a *shared* cost, not a divergence — the Haskell node pays
  it too. The honest framing is that the setup (D delegations) costs the attacker far more
  transactions than the single certificate that spends them, so the amplification is real but
  the total cost to the attacker is not small. Worth building the reverse index for; not worth
  panicking about.
- **Test vector**: register a DRep, delegate 10 000 stake credentials to it, then submit one
  transaction containing only `UnRegDRepTxCert`. Required behaviour: all 10 000 accounts have
  their DRep delegation cleared, and the deposit is refunded, in one transaction.
- **Existing catalogue entry**: the state effect is already catalogued at
  `conformance/catalogue/04-conway-governance.md:1364` — "Unregistering also clears
  `dRepDelegationAccountStateL` for every account in `drepDelegs`". See there for the
  mechanism; only the cost framing here is new.
- **Already bounded by**: NONE.

### ADV-L-11: `computeDRepExpiry` subtracts two `Word64` epoch numbers with no underflow guard — but the invariant that prevents the underflow holds by construction
- **Severity**: REFUTED
- **Verified**: REFUTED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the wrapped `Word64` expiry is ledger state deciding which
  DReps count as active; Java's `long` wraps negative and gets the opposite answer, so use
  unsigned 64-bit arithmetic and do not add the underflow guard.
- **Threat class**: INTEGER
- **Reachable from**: nothing. A `ConwayUpdateDRep` or `RegDRep` certificate does reach
  `computeDRepExpiry` through GOVCERT, but the subtraction cannot underflow — see Behaviour.
- **Behaviour**: `computeDRepExpiry` is
  `binOpEpochNo (-) (addEpochInterval currentEpoch ppDRepActivity) numDormantEpochs`, and
  `binOpEpochNo` is raw `Word64` arithmetic on the unwrapped `EpochNo`s. If
  `numDormantEpochs > currentEpoch + drepActivity` this *would* wrap to ≈ 2^64 and the DRep
  *would* become effectively immortal. (For contrast, `addEpochInterval` itself is **safe** —
  it widens the `Word32` `EpochInterval` to `Word64` before adding, so there is no Word32 wrap
  there; `cardano-slotting`, `Cardano/Slotting/Slot.hs:140-141`.)
  The premise fails. `numDormantEpochs <= currentEpoch` is not merely unasserted, it is
  **structural**: `numDormantEpochs` starts at `EpochNo 0`; it is `succ`-ed at most **once per
  epoch boundary**, in EPOCH
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:201-205`); and it is **reset to
  0** by any transaction carrying a proposal
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:327`,
  `vsNumDormantEpochsL .~ EpochNo 0`). So
  `numDormantEpochs ≤ (epochs since the Conway hard fork) ≤ currentEpoch`, and since
  `ppDRepActivity ≥ 0`, `(currentEpoch + ppDRepActivity) − numDormantEpochs ≥ 0` always.
- **Naive-implementation trap**: Java has no unsigned 64-bit subtraction that wraps *visibly*;
  `long` subtraction wraps to a negative number, and an implementation that stores `EpochNo` as
  a `long` and then compares `expiry >= currentEpoch` gets the **opposite** answer to Haskell
  (Haskell's wrapped `Word64` is huge, Java's `long` is negative). The representation
  requirement is all that survives this finding, and it is `GOV-58`'s, which already carries a
  vector for it.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/GovCert.hs:303-306`
  ```haskell
  computeDRepExpiry ppDRepActivity currentEpoch =
    binOpEpochNo
      (-)
      (addEpochInterval currentEpoch ppDRepActivity)
  ```
- **Consequence if wrong**: none, as an attack. **REFUTED as peer-reachable** — the review
  traced the two sites that maintain `numDormantEpochs <= currentEpoch` and found the invariant
  holds by construction, so the underflow is unreachable. This is a code-hygiene observation,
  not attack surface. It keeps its id, and stays recorded, only so the *representation* choice
  (`Word64`, wrapping) is not lost — and that requirement is already `GOV-58`'s.
- **Test vector**: not constructible from the wire, now or by any traced path. The unit-level
  vector belongs to `GOV-58`, which already has it:
  `computeDRepExpiry (EpochInterval 20) (EpochNo 5) (EpochNo 100)` → must equal
  `EpochNo 18446744073709551541`, **not** `-75`.
- **Existing catalogue entry**: **duplicates GOV-58**
  (`conformance/catalogue/04-conway-governance.md:2044`), which states the same `Word64`
  requirement, gives the same "must yield 18446744073709551612, not 0 and not an exception"
  test, **already has a vector**, and is carried by `THREAT-INDEX.md` class 4 with the note
  "reachable only through governance, so not cheap". See there rather than restating.
- **Already bounded by**: the **structural** `numDormantEpochs <= currentEpoch` invariant —
  `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:201-205` (`succ` at most once per
  epoch boundary) and `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:327` (reset to
  0 by any proposal).

### ADV-L-12: CERTS and RATIFY recurse once per element, and do work *after* the recursive call
- **Severity**: VALIDITY
- **Verified**: OVERSTATED by review 2026-09-07 — the cheapest Conway certificate is 33 bytes, not
  ~4, so the recursion reaches ~490 inside `maxTxSize` and ~2 700 inside a block body; at
  those depths there is no `StackOverflowError` to fear, only a recursion shape to fold flat
- **Deviation**: MECHANISM-FREE — the verdict and the accumulated failure list are fixed,
  the recursion shape is not: fold left-to-right in bounded stack, preserving the order each
  certificate sees, and do not cap the certificate count.
- **Threat class**: EXHAUSTION
- **Reachable from**: the `certificates` field of a Conway transaction (CERTS), and — at the
  epoch boundary — the set of live governance proposals (RATIFY).
- **Behaviour**: the CERTS rule peels the *last* certificate off, recurses on the prefix, then
  applies CERT to the last one; RATIFY does the same over the proposal sequence and then does
  its expiry bookkeeping after the recursive `trans` returns. Neither is tail-recursive, so
  the stack depth equals the element count, with a full `applySTS` frame per level. Nothing
  caps the number of certificates in a transaction: `bodyFields 4` only guards *non-empty*
  (`fieldGuarded (emptyFailure "Certificates" "non-empty") OSet.null`), and the `OSet` decoder
  rejects only exact duplicates. Predicate failures accumulate rather than short-circuit, so
  an all-invalid certificate list still runs every sub-rule.
- **Naive-implementation trap**: fold iteratively rather than mirroring the recursion — but
  for tidiness, not because a crash is waiting. Every Conway certificate is a definite array of
  at least two elements carrying at least one 28-byte hash, and `Credential` is itself
  `[tag, bytes28]` = 32 encoded bytes
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:327-339`), so the cheapest
  certificate is `RetirePool` at **33 bytes** and `UnRegTxCert` is **34**. That puts **~490**
  certificates inside `maxTxSize` (16 384) and **~2 700** inside `maxBlockBodySize` (90 112,
  decoding before the size rule) — not ~4 000 and not ~22 000. The *order* is what matters
  (left-to-right over the `OSet` sequence, each certificate seeing the state after all earlier
  ones, UTX-44), not the recursion shape.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:251-255`
  ```haskell
      gamma :|> txCert -> do
        certState' <-
          trans @(CERTS era) $ TRC (env, certState, gamma)
        trans @(EraRule "CERT" era) $
          TRC (CertEnv pp currentEpoch committee committeeProposals, certState', txCert)
  ```
- **Consequence if wrong**: a non-tail recursion whose depth a peer can drive to ~2 700 — no
  more. At ~2 700 `applySTS` frames the JVM stack claim is marginal at best, and at the ~490
  reachable inside `maxTxSize` it is not a hazard at all. Fold iteratively because it is free
  to do so, **not** because a `StackOverflowError` is waiting; the crash framing this finding
  first carried is not supported. What is worth recording is the recursion's *shape* as a
  conformance requirement — the left-to-right order over the `OSet` — which is what the trap
  paragraph above says.
- **Test vector**: a Conway transaction with 480 distinct `UnRegTxCert` certificates (all
  failing, since the credentials are unregistered) — which is what actually fits inside
  `maxTxSize`. Required behaviour: 480 accumulated predicate failures and a clean rejection, in
  bounded stack. The 20 000-certificate vector this finding first prescribed needs ~680 KB and
  cannot be built.
- **Existing catalogue entry**: sharpens UTX-44, UTX-01
- **Already bounded by**: `maxTxSize` — but only *after* decoding and only inside the rule.

### ADV-L-13: `compactCoinOrError` is a live `error`, and the only thing preventing it is that `Coin`'s CBOR decoder is `decodeWord64`
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — `DecCBOR Coin = decodeWord64` *is* the defence: accepting a
  negative or bignum `Coin` anywhere widens the acceptance set and reopens the
  epoch-boundary crash the Haskell has closed by construction.
- **Threat class**: CRASH
- **Reachable from**: the `withdrawals` map of a Conway `TreasuryWithdrawals` governance
  action, reaching `compactCoinOrError` at the epoch boundary in EPOCH.
- **Behaviour**: `compactCoinOrError` is `fromMaybe (error $ "Invalid ADA value: " <> show c) . toCompact`,
  and `toCompact (Coin c) = CompactCoin <$> integerToWord64 c` — it throws on a negative or
  ≥ 2^64 `Coin`. The `Coin` type is an unbounded `Integer`; nothing about the *type* prevents
  the throw. What prevents it is that `DecCBOR Coin` is `decodeWord64`, so no negative and no
  bignum `Coin` can ever come off the wire (FEE-34), plus the treasury bound in RATIFY.
- **Naive-implementation trap**: a Java implementation that decodes `Coin` as a `BigInteger`
  (matching the `Integer` in the type signature), or that accepts CBOR negative integers for a
  `Coin` because the CDDL says `coin = uint` but the decoder "might as well be lenient", opens
  a path that Haskell has closed by construction. A withdrawal map of
  `{a: 2^70, b: -(2^70)+1}` sums to 1, passes the non-empty and treasury-bound checks, and
  then dies in `compactCoinOrError` per entry.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:184-188`
  ```haskell
  compactCoinOrError c =
    case toCompact c of
      Nothing -> error $ "Invalid ADA value: " <> show c
  ```
- **Consequence if wrong**: it is not reachable in the reference implementation. The finding is
  the *reason* it is not reachable — decode `Coin` as an unsigned 64-bit value, everywhere,
  with no exceptions, and the whole class disappears. Get it wrong and you have an
  attacker-triggered crash in an epoch-boundary rule that has no failure channel.
- **Test vector**: a `TreasuryWithdrawals` action whose map value is CBOR `20` (−1). Required
  behaviour: **decoder failure** on the `Coin`, not a rule failure and not a crash.
  Second vector: `c2 49 01 00 00 00 00 00 00 00 00` (bignum 2^64) → decoder failure.
- **Existing catalogue entry**: sharpens FEE-26, FEE-34
- **Already bounded by**: `DecCBOR Coin = decodeWord64`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-109`), and
  `withdrawalCanWithdraw` bounding each withdrawal by the treasury
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:292-295`).
  One precise exception to "everywhere, with no exceptions", worth naming because the
  prescription above is the finding: `newtype DeltaCoin = DeltaCoin Integer` with
  `deriving newtype (…, DecCBOR, …)`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:115-119`) — its decoder *is*
  `DecCBOR Integer`, so it accepts negatives and bignums. It appears in ledger-state
  serialisation (`Shelley/RewardUpdate.hs:138,140`) and in MIR, and MIR certificates are
  rejected outright in Conway
  (`eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:724`), so there is no live transaction
  path — but it is the one type in the `Coin` family where the rule does not hold.

### ADV-L-14: certificates, votes and proposals per transaction are uncapped, and `indexedGovProps` uses `succ` on a `Word16`
- **Severity**: COSMETIC
- **Verified**: CORRECTED by review 2026-09-07 — a minimal proposal is 71 bytes (79 with a mainnet
  deposit), so the transaction is 4.7–5.2 MB and the `maxTxSize` margin ~317×; the finding
  also sharpens existing catalogue-04 and `BND` entries
- **Deviation**: MECHANISM-FREE — 65 536 proposals need a 4.7–5.2 MB transaction that is
  rejected anyway, so a checked index that fails cleanly agrees with the Haskell's `succ`
  error on the only verdict either can reach.
- **Threat class**: INTEGER
- **Reachable from**: the `proposal_procedures` field of a Conway transaction, through GOV.
- **Behaviour**: `indexedGovProps` numbers proposals with `succ` on a `Word16` `GovActionIx`
  with no bound check; `succ (maxBound :: Word16)` raises `Prelude.succ: bad argument`.
  Reaching it needs 65 536 proposals in one transaction. There is genuinely **no cap** on the
  count of certificates, votes or proposals per transaction — the transaction-body decoders
  only reject the *empty* case — so the only thing standing between a peer and this `error` is
  `maxTxSize`. A `ProposalProcedure` is a 4-element record whose `Anchor` is **not** nullable
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:535-571`):
  1 + 1 + 31 + 2 + 36 = **71 bytes** minimum, **79** with a real mainnet deposit. So
  65 536 × 71…79 = **4.7–5.2 MB** would be needed, not ~3.9 MB.
- **Naive-implementation trap**: a Java `short` index that wraps silently instead of throwing
  would assign duplicate indices, which matters because redeemer pointers index into these
  collections (SCR-32). But the input is unreachable.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:530-533`
  ```haskell
  indexedGovProps = enumerateProps 0
    where
      enumerateProps _ Seq.Empty = Seq.Empty
      enumerateProps !n (x Seq.:<| xs) = (GovActionIx n, x) Seq.:<| enumerateProps (succ n) xs
  ```
- **Consequence if wrong**: nothing, at any plausible protocol parameter. Listed for
  completeness and because it is the only *unguarded* index arithmetic I found on a
  peer-controlled collection. Say plainly: this costs the attacker a 4.7–5.2 MB transaction to
  reach an `error` in a rule that would reject the transaction anyway.
- **Test vector**: not economically constructible. Guard the index arithmetic; do not build a
  test for it.
- **Existing catalogue entry**: sharpens the `indexedGovProps` / `enumerateProps` write-up at
  `conformance/catalogue/04-conway-governance.md:660-676` (both are quoted verbatim there) and
  the `GovActionIx | Word16 | 0 .. 65535` row in `BND`'s width table
  (`conformance/catalogue/18-decoder-boundaries.md:2262`). See those rather than restating.
- **Already bounded by**: `maxTxSize` (16 384 bytes on mainnet), by a factor of ~317.

### ADV-L-15: a proposal-bearing or `UnRegDRep`-bearing transaction forces a full rewrite of every DRep or every live proposal
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the two evidence citations were swapped, a second
  LEDGER call site was missing, and the finding sharpens existing catalogue-04/06 write-ups
- **Deviation**: MUST-INHERIT — the `Set.null` guard and the `numDormantEpochs` reset decide
  the resulting DRep expiries and proposal vote maps; adding a guard the Haskell lacks, or
  dropping one it has, changes ledger state rather than only cost.
- **Threat class**: ASYMMETRY
- **Reachable from**: any transaction containing at least one proposal (`updateDormantDRepExpiries`,
  CERTS) or at least one `UnRegDRepTxCert` (`cleanupProposalVotes`, GOV).
- **Behaviour**: one non-empty `proposal_procedures` field triggers
  `vsDRepsL %~ Map.map updateExpiry` over **every registered DRep**; one `UnRegDRepTxCert`
  triggers `mapProposals cleanupVoters` — a `Map.map` over **every live proposal** — to strip
  the removed DRep's votes.
- **Naive-implementation trap**: the shape is fine to copy; the trap is the *guard*. GOV's
  cleanup is guarded by `Set.null unregisteredDReps`, and the DRep-expiry refresh resets
  `numDormantEpochs` to 0 so it is once-per-dormancy-period rather than once-per-transaction.
  An implementation that drops either guard turns a once-per-epoch cost into a per-transaction
  one; an implementation that adds a guard Haskell does not have changes the state.
- **Evidence**: for the proposal-triggered DRep rewrite, `updateDormantDRepExpiries` in
  **CERTS** — `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Certs.hs:272-276` (and
  `:317-337`); for the `UnRegDRep`-triggered proposal rewrite, `cleanupProposalVotes` in
  **GOV** — `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:619-625`
  ```haskell
      cleanupProposalVotes
        | Set.null unregisteredDReps = id
        | otherwise =
            let cleanupVoters gas =
                  gas & gasDRepVotesL %~ (`Map.withoutKeys` unregisteredDReps)
             in mapProposals cleanupVoters
  ```
  Second call site: under `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule`,
  `updateDormantDRepExpiries` / `updateVotingDRepExpiries` are invoked from **LEDGER** instead
  (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:405-406`).
- **Consequence if wrong**: both are self-limiting (the proposal deposit is refundable but real;
  the DRep-expiry refresh resets its own trigger). Proportionate assessment: a nuisance-level
  amplification, not a DoS. It matters mainly as a *state* conformance requirement — the
  resulting DRep expiries and proposal vote maps must match exactly.
- **Test vector**: with 3 DReps registered and `numDormantEpochs = 2`, submit a transaction
  containing one `InfoAction` proposal. Required behaviour: all 3 DRep expiries advance by 2
  and `numDormantEpochs` becomes 0, in the same transaction that registers the proposal.
- **Existing catalogue entry**: sharpens the GOV/CERTS expiry write-ups already in the
  catalogue — `conformance/catalogue/04-conway-governance.md:1483,1518,1577-1584` covers both
  functions, both guards and the `Set.null` short-circuit, and
  `conformance/catalogue/06-utxo-witness-rules.md:2329-2349` covers the expiry composition. See
  those rather than restating.
- **Already bounded by**: the `Set.null` guard and the `numDormantEpochs` reset.

### ADV-L-16: the `Proposals` forest carries five `assert False` recovery paths that silently corrupt in a release build
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — in a release build the `assert False` branches return `id` /
  `mempty` / `Set.empty` and that becomes governance state; throwing on the "impossible"
  branch, the natural Java move, diverges the moment the invariant breaks.
- **Threat class**: CRASH
- **Reachable from**: governance state maintenance in EPOCH and GOV — not directly from a
  single transaction's bytes.
- **Behaviour**: `Proposals.hs` expresses its parent/child forest invariants as `assert`, with
  a fallback value on the "impossible" branch: `SNothing -> assert False id` (the parent edge
  is *not* deleted), `Nothing -> assert False mempty`, `Nothing -> assert False Set.empty`,
  `fromMaybe (assert False fallBackMapWithPurpose)`. With asserts **on** (this repo's own
  `cabal.project`) these throw `AssertionFailed` out of a rule whose
  `PredicateFailure` is `Void` — the node dies. With asserts **off** (the shipped node) they
  return the identity/empty value and the forest is silently corrupted. Separately,
  `Data.OMap.Strict` is partial in **eight functions** — three `error` calls
  (`libs/cardano-data/src/Data/OMap/Strict.hs:216` `uncons`, `:225` `unsnoc`, `:330` `adjust`'s
  `error "Impossible: supplied key expected to be in the sequence"`) and seven partial `Map.!`
  lookups (`:256`, `:264`, and the five `Foldable` methods at `:408`, `:410`, `:412`, `:414`,
  `:416`), ten partial expressions in all — relying on a
  sequence/map consistency invariant that is enforced **at decode** (`decodeOMap` uses
  `decodeListLikeEnforceNoDuplicates`) and **never re-checked at use**.
- **Naive-implementation trap**: a Java implementation will naturally throw on the "impossible"
  branch (a `NoSuchElementException` from a map lookup). Haskell in a release build does not —
  it returns a default and carries on with a corrupted forest. So the two implementations
  diverge *after* the invariant breaks, not at the moment it breaks, which makes the
  divergence very hard to attribute. The defensible choice is to replicate the fallback values
  exactly, not to throw.
- **Evidence**: `eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Proposals.hs:456-460`
  ```haskell
                  & case parent of
                    SNothing -> assert False id
                    SJust parentGpi ->
                      govRelationL . pGraphNodesL %~ Map.adjust (peChildrenL %~ Set.delete gpi) parentGpi
  ```
  and `libs/cardano-data/src/Data/OMap/Strict.hs:210-216`
  ```haskell
  uncons (OMap sseq kv) = case sseq of
    SSeq.Empty -> Nothing
    k SSeq.:<| ks ->
      case Map.lookup k kv of
        Just v -> Just (v, OMap ks (Map.delete k kv))
        Nothing -> error "Invariant falsified! In OMap, key from sequence not found in corresponding map"
  ```
- **Consequence if wrong**: **UNVERIFIED** as peer-reachable — I could not construct a
  transaction that breaks the forest invariant; the add path appears to maintain it. What
  would settle it: a `ProposalProcedure` whose `prevGovActionId` names an action that GOV
  accepts but that is not present in `pProps`, or a removal ordering in which a parent is
  removed before its children. Listed because the *release-build* semantics (silent fallback,
  not a throw) is a conformance requirement whether or not it is reachable.
- **Test vector**: none constructible from the wire today.
- **Existing catalogue entry**: NONE
- **Already bounded by**: `decodeOMap`'s duplicate/consistency enforcement on the decode path
  (`libs/cardano-data/src/Data/OMap/Strict.hs:429-435`), and the add path's maintenance of the
  parent/root relation.

### ADV-L-17: the exact `invalid_transactions` predicate is "strictly increasing", the only check is a range check, and the failure is an `ErrorCall` — not a `DecoderError`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MECHANISM-FREE — "strictly increasing" is the fixed predicate and no such
  block is ever accepted, so Bean may reject `[1,1]` and `[1,0]` cleanly instead of raising
  an `ErrorCall`; only accepting them is a divergence.
- **Threat class**: CRASH
- **Reachable from**: the fifth segment of an Alonzo/Babbage/Conway block body
  (`invalid_transactions`), through `DecCBOR (Annotator (AlonzoBlockBodyInternal era))`.
- **Behaviour**: `alignedValidFlags` walks the index list carrying the previous index and
  computes `Seq.replicate (x - prev - 1)`. That count is negative unless the list is
  **strictly increasing**. The only validation applied to the list is
  `unless (all inRange isValIdxs)` — a per-element range check against `0 .. bodiesLength-1`.
  Duplicates and descending order both pass it. `[1,1]` gives `Seq.replicate (-1)`; `[1,0]`
  gives `Seq.replicate (-2)`; both raise `error "replicate takes a nonnegative integer argument"`.
  Crucially the raise happens when the `Annotator` result is *forced*, and
  `decodeFullAnnotator` is `(\`runAnnotator\` Full bytes) =<< decodeFullDecoder …` with no
  `try`/`evaluate` — so what escapes is an `ErrorCall`, **not** a `DecoderError`.
  Note the deliberate contrast with the sibling auxiliary-data segment
  (`Shelley/BlockBody/Internal.hs:230`), which decodes into an `IntMap` (duplicates impossible)
  *and* range-checks; that path is clean. The `[Int]` for `invalid_transactions` never got the
  same treatment. Dijkstra is unaffected — it moved `is_valid` into each transaction
  (CBOR-20) and never builds an aligned flag vector.
- **Naive-implementation trap**: two separate mistakes. (a) A Java implementation that builds
  the flag array by `flags[i] = false` for each index accepts `[1,1]` and `[1,0]` happily and
  produces a *valid* block where Haskell produces a crash — so a hostile block splits the
  chain. (b) An implementation that *does* reject them must reject them **during decoding**;
  and because the Haskell failure is an `ErrorCall` rather than a decoder failure, a Java
  `catch (CborDecodeException e) -> reject` shaped after the Haskell error type will not
  reproduce the observable behaviour of the reference node, which dies.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:282-289`
  ```haskell
  alignedValidFlags :: Int -> [Int] -> Seq.Seq IsPhase2Valid
  alignedValidFlags = alignedValidFlags' (-1)
    where
      alignedValidFlags' _ n [] = Seq.replicate n Phase2Valid
      alignedValidFlags' prev n (x : xs) =
        Seq.replicate (x - prev - 1) Phase2Valid
          Seq.>< Phase2Invalid
          Seq.<| alignedValidFlags' x (n - (x - prev)) xs
  ```
  and the only guard, `…/BlockBody/Internal.hs:239-244`
  ```haskell
      unless (all inRange isValIdxs) $
        fail $
          "Some IsValid index is not in the range: 0 .. "
            ++ show (bodiesLength - 1)
  ```
- **Consequence if wrong**: forging such a block requires a valid KES-signed header, so the
  attacker must be a stake pool — but a single elected slot leader can then stop every node
  that decodes the block. Producing the block is otherwise free.
- **Test vector**: a Conway block with two transactions and
  `invalid_transactions = [1, 1]`. Required behaviour: the block does not validate. Second
  vector: `[1, 0]` → same. Control: `[0, 1]` → decodes, both transactions marked
  phase-2-invalid. Control: `[2]` with two transactions → clean decoder failure
  ("index not in the range").
- **Existing catalogue entry**: sharpens CBOR-18 (adds the exact predicate, the range-check-only
  guard, the `ErrorCall`-not-`DecoderError` distinction, and the Dijkstra exemption)
- **Already bounded by**: `all inRange isValIdxs` — which does not constrain order or
  uniqueness.

### ADV-L-18: three block-validation rules call `epochInfoPure` on the attacker's header slot, and it `throw`s rather than failing
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: UNVERIFIABLE as at 2026-09-07 — the bound is `ouroboros-consensus`'s future-slot
  check, which is in neither ground-truth repository; settling it needs that third repository
- **Deviation**: MECHANISM-FREE — the header is not accepted either way, so a total
  slot→epoch conversion that rejects cleanly beats a throw; the conversion must stay total
  for every slot the header decoder admits, or the upstream gate must be reproduced.
- **Threat class**: CRASH
- **Reachable from**: the `slot` field of a block header, through BBODY
  (`slotToEpochBoundary`), UPDN, and OVERLAY.
- **Behaviour**: `epochInfoPure` is documented as "should only be used when we can guarantee
  the validity of the translation; in particular, the `EpochInfo` used here should never be
  applied to user-supplied input" — and is then applied to the header slot in
  `Shelley/Rules/Bbody.hs:237` (and the Alonzo/Conway/Dijkstra equivalents),
  `TPraos/Rules/Updn.hs:63`, and `TPraos/Rules/Overlay.hs:259`. `EpochErr` is an `Exception`
  thrown from pure code; it is not a predicate failure and the STS machinery cannot catch it.
- **Naive-implementation trap**: a Java implementation will place its slot→epoch conversion
  behind a checked failure and reject the block. Haskell throws out of the rule. Whether the
  two differ depends entirely on whether the concrete `EpochInfo` in `Globals` can return
  `Left` for a slot a peer can put in a header — and that bound lives in
  `ouroboros-consensus` (ChainSync future-slot rejection plus the hard-fork forecast range),
  **not in the ledger**. Relying on an out-of-module invariant is exactly the shape that gets
  lost in a rewrite.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:805`
  ```haskell
  -- | Pure epoch info via throw. Note that this should only be used when we can
  -- guarantee the validity of the translation; in particular, the `EpochInfo`
  -- used here should never be applied to user-supplied input.
  epochInfoPure :: Globals -> EpochInfo Identity
  epochInfoPure = hoistEpochInfo (either (throw . EpochErr) pure) . epochInfo
  ```
- **Consequence if wrong**: **UNVERIFIABLE here**, not merely unverified. What would settle
  it: a slot number a peer can get past consensus's future-slot check that is outside the
  current `EpochInfo`'s summary range. That bound lives in `ouroboros-consensus`, which is in
  **neither** ground-truth repository (`cardano-ledger`, `cardano-base`); both were searched to
  full depth for the gate and it is not there, so a third repository is required and this
  finding is graded on **mechanism only**. If reachable, it is an uncatchable crash on header
  validation. If not, the finding is still a hard requirement on the Java side: the slot→epoch
  conversion must be **total** for every slot the header decoder accepts, or the same gate must
  be reproduced upstream. Scoping caveat that *is* settleable: the UPDN and OVERLAY call sites
  live in the TPraos tree (`libs/cardano-protocol-tpraos` / `libs/cardano-protocol`), which is
  the **Shelley–Alonzo** protocol; Babbage+ mainnet runs Praos, whose rules are in
  `ouroboros-consensus`. Those two sites are therefore **historical-replay** surface. The BBODY
  site is live.
- **Test vector**: a header with `slot = 0xFFFFFFFFFFFFFFFF`. Required behaviour: whatever
  consensus does with it *before* BBODY — establish that first, then assert it here.
- **Existing catalogue entry**: relates to SCR-57 (two `EpochInfo` objects, only one extended)
  and UTX-24 / SCR-26, but the throwing wrapper is NONE
- **Already bounded by**: consensus's future-slot rejection, outside this repository.

### ADV-L-19: `zip [minBound ..]` silently drops everything past index 65535 — in the block's transaction list and in a transaction's outputs
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — truncation at 65 536 decides which outputs become UTxO
  entries while `produced` has already counted their value; wrapping and throwing are two
  further, different wrong answers.
- **Threat class**: INTEGER
- **Reachable from**: the transaction list of a block body (LEDGERS), and the `outputs` field
  of any transaction body (`txouts`).
- **Behaviour**: both places index a peer-supplied sequence by zipping it against
  `[minBound ..]` at a `Word16` newtype (`TxIx`). `[minBound ..]` on a bounded `Enum`
  terminates at `maxBound`, so the list has exactly 65 536 elements and `zip` **truncates to
  the shorter list**. Elements past index 65 535 are silently skipped: block transactions
  number 65 536 and beyond are never validated and never applied, while still being covered by
  the block-body hash; outputs past index 65 535 never become UTxO entries even though
  `produced` counted their value in the conservation check. Neither site raises, warns, or
  fails.
- **Naive-implementation trap**: a Java loop `for (int i = 0; i < txs.size(); i++)` with
  `TxIx = (short) i` wraps at 65 536 and produces *duplicate* indices — a different wrong
  answer from Haskell's *truncation*. An implementation that checks the bound and throws is a
  third, also-different answer.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ledgers.hs:208-221`
  ```haskell
    foldM
      ( \ !curLedgerState (ix, tx) -> ...
                TRC (LedgerEnv slot (Just epochNo) ix pp account, curLedgerState, stAnnTx) )
      initLedgerState
      $ zip [minBound ..]
      $ toList txs
  ```
  and `libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:151-156`
  ```haskell
  txouts txBody =
    UTxO $
      Map.fromList
        [ (TxIn transId idx, out)
        | (out, idx) <- zip (toList $ txBody ^. outputsTxBodyL) [minBound ..]
        ]
  ```
- **Consequence if wrong**: not reachable at mainnet parameters, and I should say so plainly.
  `maxBlockBodySize` is 90 112 bytes and a minimal transaction is far more than 1.4 bytes, so
  65 536 transactions cannot fit; `maxTxSize` is 16 384 and a minimal output is ~35 bytes, so
  65 536 outputs cannot fit either. It becomes reachable if either parameter is raised by
  governance — and there is **no explicit count check anywhere** in BBODY or the UTXO rule to
  catch it if that happens. The reason to record it is that the three plausible
  implementations (truncate / wrap / throw) all differ, and the reference does the least
  obvious one.
- **Test vector**: not constructible at mainnet parameters. The unit-level assertion is that
  `txouts` on a body with 70 000 outputs yields a `UTxO` of exactly 65 536 entries with indices
  0…65 535, and does **not** throw.
- **Existing catalogue entry**: sharpens ADR-07, SCR-43 (`TxIx` saturating at `maxBound` for the
  collateral return) — same `Word16` ceiling, different behaviour on hitting it
- **Already bounded by**: `ccMaxBBSize` via `chainChecks` + `validateBlockBodySize`, and
  `maxTxSize` — both *after* decoding, and both governance-adjustable.

### ADV-L-20: the operational-certificate KES-window check overflows a `Word`, and two independent predicates are load-bearing for one bound
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — reproduce the unsigned wrap and keep *both* predicates:
  `Math.addExact` or `BigInteger` computes a third verdict, and the predicate-failure list,
  not only accept/reject, is what must match.
- **Threat class**: INTEGER
- **Reachable from**: `c0` (the operational certificate's start KES period) in a block header,
  through the OCERT rule.
- **Behaviour**: `c0_ :: Word` is fully attacker-controlled — `KESPeriod <$> decCBOR` with no
  range check on decode. The window check is
  `kp_ < c0_ + fromIntegral maxKESiterations`, and that addition **wraps silently**: for
  `c0_ = 2^64 - 1` and `maxKESEvo = 62`, the right-hand side is `61`, so an arbitrary
  `kp_ < 61` passes the `KESAfterEndOCERT` predicate that should have rejected it. The only
  thing that then stops the header is the *separate* predicate `c0 <= kp` on the line above.
  Two independent checks are load-bearing for one overflow, and because STS predicates do not
  short-circuit (UTX-01, ADV-L-24) the wrapped comparison **is** actually evaluated on such a
  header. The underflow in the other direction is explicitly handled
  (`let t = if kp_ >= c0_ then kp_ - c0_ else 0`, with a source comment saying why).
- **Naive-implementation trap**: Java's `long` addition wraps to a *negative* number, so
  `kp < c0 + maxKESEvo` becomes true for a completely different set of inputs than Haskell's
  unsigned wrap. An implementation that "fixes" the overflow with `Math.addExact` and throws,
  or that promotes to `BigInteger` and gets the mathematically correct answer, produces a third
  verdict. Reproduce the unsigned 64-bit wrap, and keep **both** predicates.
- **Evidence**: `libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/OCert.hs:86-92`
  ```haskell
      c0 <= kp ?! KESBeforeStartOCERT c0 kp
      kp_
        < c0_
          + fromIntegral maxKESiterations
            ?! KESAfterEndOCERT kp c0 maxKESiterations

      let t = if kp_ >= c0_ then kp_ - c0_ else 0 -- this is required to prevent an
  ```
- **Consequence if wrong**: with both predicates present the header is rejected either way, so
  this costs nothing today. The exposure is a reimplementation that keeps only the "obviously
  correct" window check and drops the redundant-looking `c0 <= kp`, at which point a header
  claiming `c0 = 2^64 - 1` passes OCERT's period checks entirely and proceeds to the KES
  verify with `t = 0`.
- **Test vector**: a header whose operational certificate has `c0 = 18446744073709551615` in a
  slot with `kp = 5`. Required behaviour: **both** `KESBeforeStartOCERT` and — this is the
  point — *not* `KESAfterEndOCERT`, because the wrapped comparison `5 < 61` succeeds. The
  predicate-failure *list* must match, not just the accept/reject verdict.
- **Existing catalogue entry**: sharpens ADR-38 (which refuted the KES-period-assert theory);
  the arithmetic behind the surviving bound is the new part. The **window** is not new:
  **PRA-23** (`THREAT-INDEX.md` class 5) already states the same
  `c0 <= kp < c0 + maxKESEvo` window and warns about the upper comparison — see there rather
  than restating. Note also that OCERT is TPraos (Shelley–Alonzo), so on Babbage+ mainnet this
  is historical-replay surface.
- **Already bounded by**: the `c0 <= kp` predicate on the preceding line.

### ADV-L-21: the nonce-update rule wraps a `Word64` slot addition, and it has no predicate failures at all
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the finding duplicates `PRA-15`, which already has
  the predicate, the `(+*)` overflow and a vector; and UPDN is TPraos, so this is
  historical-replay surface, not the live Babbage+ path
- **Deviation**: MUST-INHERIT — the wrapped comparison decides whether the candidate nonce
  is frozen, and the epoch nonce is the input to leader election; compare with
  `Long.compareUnsigned` and do not repair the overflow.
- **Threat class**: INTEGER
- **Reachable from**: the `slot` field of a block header, through the UPDN rule.
- **Behaviour**: `UpdnState`'s candidate-nonce branch is
  `if s +* Duration sp < firstSlotNextEpoch`, and `(+*)` is bare `Word64` addition
  (`SlotNo (s + d)`). For `s` near `maxBound`, `s + stabilityWindow` wraps to a small number
  and the comparison flips: the candidate nonce is *updated* where it should be *frozen*.
  `data UpdnPredicateFailure c` has **no constructors** — UPDN cannot reject anything, so
  there is nothing in the rule that stops an absurd slot. The adjacent primitive `(-*)` is
  worse in kind: it computes `|s - t|`, not a saturating difference, so a "negative"
  difference silently comes back positive.
- **Naive-implementation trap**: Java `long` addition also wraps, but the *comparison* is
  signed — `s + sp` for large `s` is negative, and `negative < firstSlotNextEpoch` is true for
  a different range of inputs than the unsigned version. Compare with
  `Long.compareUnsigned`, and do not "fix" the wrap.
- **Evidence**: `libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Updn.hs:69-74`
  ```haskell
    pure $
      UpdnState
        (eta_v ⭒ eta)
        ( if s +* Duration sp < firstSlotNextEpoch
            then eta_v ⭒ eta
            else eta_c
        )
  ```
  with `libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:59`
  ```haskell
  (SlotNo s) +* (Duration d) = SlotNo (s + d)
  ```
- **Consequence if wrong**: the epoch nonce is the input to leader election. A divergence here
  is not a rejected block, it is two chains that disagree about who is allowed to mint for the
  next epoch — the worst failure mode in the sweep, if it is reachable. It is gated by the same
  external future-slot bound as ADV-L-18, so mark reachability **UNVERIFIED** for the same
  reason and settle both together. Two scoping facts temper it, both from review: that bound is
  in `ouroboros-consensus`, which is in neither ground-truth repository, so it cannot be
  settled here at all; and UPDN lives in the TPraos (Shelley–Alonzo) tree, so this is
  **historical-replay** surface rather than the live Babbage+ Praos path.
- **Test vector**: `updTransition` with `s = 18446744073709551600` and
  `stabilityWindow = 129600`. Required behaviour: the wrapped sum (129 583) compares
  **less than** `firstSlotNextEpoch`, so the candidate nonce is updated.
- **Existing catalogue entry**: **duplicates PRA-15**
  (`conformance/catalogue/09-praos-vrf-nonces-opcert.md:525`) — "Candidate-nonce freeze
  predicate is `slot + W < firstSlotNextEpoch` (strict `<`)" — which already states both the
  predicate and the `(+*)` `Word64` overflow, and **has a vector**; `THREAT-INDEX.md` class 2
  lists it. See there rather than restating. New parts: `UpdnPredicateFailure` has no
  constructors, and `(-*)` computes an absolute difference.
- **Already bounded by**: consensus's future-slot rejection, outside this repository.

### ADV-L-22: a header's VRF output is length-unchecked, and its own `pvMajor` selects the serialisation used for the KES-signed preimage (the `pvMinor` sub-claim is struck)
- **Severity**: INTEROP
- **Verified**: REFUTED by review 2026-09-07 — sub-claim (a) only; (b) and (c) stand, and (c) is
  understated because the same self-selected version governs the live Praos header and its hash
- **Deviation**: MUST-INHERIT — the KES-signed preimage is serialised at the header's *own*
  `pvMajor`, and the header hash is taken over exactly those memoised bytes, so the
  serialisation is an acceptance boundary and not untidiness. (The "bignum `pvMinor` must
  still decode" half this clause used to carry is **refuted** — a bignum `pvMinor` is a
  decode *failure*; see the struck sub-claim (a) in the body.)
- **Threat class**: INTEGER
- **Reachable from**: `bprotver` and `bheaderEta` / `bheaderL` in a TPraos block header (and
  `hbVrfRes` in the Praos and Leios headers).
- **Behaviour**: two live looseness's in one structure, plus one struck sub-claim.
  ~~(a) `pvMinor :: Natural` goes through `decodeNatural` → `decodeInteger`, which accepts CBOR
  bignums of arbitrary byte length.~~ **REFUTED.** `pvMinor` is a range-checked `Word32`:
  `data ProtVer = ProtVer {pvMajor :: !Version, pvMinor :: !Word32}`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:212`), and
  `instance DecCBOR Word32 where decCBOR = decodeWord32`
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:166-167`), so
  negatives, bignum tags and any value ≥ 2^32 are decode **failures**. The change is
  `cardano-ledger` commit `873cab0739 "Switch minor protocol version to Word32"`, which
  predates the pinned `a8202cd7f3`. What survives from (a): `bprotver` is still decoded with
  `DecCBORGroup ProtVer = ProtVer <$> decCBOR <*> decCBOR`, `pvMajor` is still range-checked to
  `[0,13]` (`type MaxVersion = 13`, `type MinVersion = 0` at
  `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:59,63`, enforced by
  `mkVersion32` at `:111-127`), and the header still does not use the era-aware `decodeProtVer`.
  (b) `OutputVRF` derives its decoder straight from `ByteArray` with no size enforcement —
  only the `CertVRF` proof half is length-checked (CBOR-51 records the PV-12 `OutputVRF`
  length check; the *header* field is not it).
  (c) `getSignableRepresentation` for `BHBody` is
  `serialize' (pvMajor (bprotver bh)) bh` — the byte string the KES signature is checked
  against is produced at a version **taken from the header being verified**. This is not
  confined to the legacy TPraos header. The **live** Praos header does the same thing, in two
  places: `libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:119`
  (`getSignableRepresentation hb = serialize' (pvMajor (hbProtVer hb)) hb`) and, the stronger
  one, `libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:160`
  (`Header body sig = mkMemoized (pvMajor (hbProtVer body)) $ HeaderRaw body sig`), where the
  header's own claimed `pvMajor` selects the serialisation used to memoise the header's bytes —
  and those bytes are what the header hash is taken over (PRA-29).
- **Naive-implementation trap**: (a) **struck**, and the correct guidance is the opposite of
  what this finding first gave: read `pvMinor` as an unsigned 32-bit integer and reject
  anything wider, exactly as the reference does. Haskell does *not* store an arbitrary
  `BigInteger`. (b) a fixed `byte[64]` for the VRF output
  throws where Haskell accepts any length (and then relies on the VRF verify to reject it —
  see ADV-L-23); (c) an implementation that hard-codes the era's serialisation version when
  building the KES preimage will disagree with Haskell on any header whose `pvMajor` differs
  from the era's — which a peer chooses freely.
- **Evidence**: `libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:170`
  ```haskell
  instance Crypto c => SignableRepresentation (BHBody c) where
    getSignableRepresentation bh = serialize' (pvMajor (bprotver bh)) bh
  ```
- **Consequence if wrong**: (c) is the one that matters, and it was **understated**. It is
  *latent* only in the sense that no `HeaderBody` field currently has a version-gated encoder —
  independently confirmed by review — so today every `pvMajor` in `[0,13]` yields the same
  preimage. But the exposure is on the **live** Praos path, not only the legacy TPraos one, and
  it takes in the header *hash* as well as the KES preimage. It becomes a live consensus break
  the first time any field inside `BHBody` / `HeaderBody` gains a version gate. (b) is a
  decode-acceptance difference that costs nothing on its own, because such a header fails the
  VRF/KES checks anyway. (a) is struck.
- **Test vector**: a header with `pvMinor` encoded as `c2 49 01 00 00 00 00 00 00 00 00`
  (bignum 2^64) and `pvMajor = 9`. Required behaviour: **decode failure** — this vector is
  *inverted* from the one this finding first prescribed, because `pvMinor` is a `Word32`.
  Boundary controls: `pvMinor = 4294967295` → accept; `pvMinor = 4294967296` → reject. Second
  vector: a header with `pvMajor = 9` → the KES preimage is `serialize' 9 bhbody`; the same
  header with `pvMajor = 2` → the preimage is `serialize' 2 bhbody`, and today those bytes are
  identical.
- **Existing catalogue entry**: sharpens CBOR-51 and CBOR-59
- **Already bounded by**: `mkVersion32`'s `[0,13]` range on `pvMajor`; `ccMaxBHSize` via
  `chainChecks`, which runs *after* the header is decoded and lives outside the STS.

### ADV-L-23: the ledger does no validation of the header's VRF *output* field at all — its safety rests entirely on the crypto layer deriving the output from the proof, an invariant that changed in `cardano-crypto-class` 2.2.0.0
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the invariant changed in `cardano-crypto-class`
  2.2.0.0 (commit `1a21d864`), not 2.2.1.0, and the property was re-verified at the version
  the cabal bound actually resolves to, `cardano-crypto-class-2.5.1.0`
- **Deviation**: MUST-INHERIT — deriving β from the proof and comparing it bytewise is the
  reference's effective acceptance rule (`cardano-crypto-class` ≥ 2.2.0.0, which this tree
  resolves at 2.5.1.0); a verifier that checks
  only the proof accepts attacker-chosen nonce contributions and leader values.
- **Threat class**: CRASH (with an integrity tail)
- **Reachable from**: `bheaderEta` and `bheaderL` (the nonce and leader VRF outputs) in a
  TPraos block header, and `hbVrfRes` in the Praos/Leios headers, through OVERLAY. Unlike the
  other header findings in this sweep, this one is **live** surface and not historical replay:
  `verifyCertified` and `checkLeaderNatValue` are shared, and
  `libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs` is in this repository, so
  it applies to Babbage+ Praos as well as to TPraos.
- **Behaviour**: the ledger never checks the length of the claimed VRF output, never checks it
  against the proof, and never rejects an inconsistent one; `OutputVRF`'s `FromCBOR` derives
  straight from `ByteArray` — at the resolved version it is
  `newtype OutputVRF v = OutputVRF { getOutputVRFByteArray :: ByteArray }` with
  `deriving (…, ToCBOR, FromCBOR)` (`cardano-base` @ `cardano-crypto-class-2.5.1.0`,
  `cardano-crypto-class/src/Cardano/Crypto/VRF/Class.hs:253-254`); the substance — no length
  check — is unchanged. Only the `CertVRF` proof half is length-checked. The ledger then:
  (a) feeds the claimed output into `checkLeaderValue`, whose `assertBoundedNatural` computes
  its ceiling from the **type-level** `sizeOutputVRF` but reads the value from the **actual**
  decoded bytes and raises a bare `error` if the value exceeds the ceiling; and
  (b) feeds the claimed eta output into `mkNonceFromOutputVRF` and thence into `eta_v ⭒ eta` in
  UPDN.
  What makes both safe is a *crypto-library* property: from `cardano-crypto-class` **2.2.0.0**
  onwards, `verifyCertified` derives the output from the proof and compares it bytewise. Before
  that version it bound the claimed output to `_` and validated only the proof. The
  derive-and-compare shape landed in `cardano-base` commit `1a21d864` ("Add VRF support for the
  SPO polling use case"); the cabal version at that commit was `2.2.0.0`, and the first tag
  containing it is `cardano-crypto-class-2.2.0.0`. (The 2.2.1.0 changelog entry at
  `cardano-crypto-class/CHANGELOG.md:12-14` is a `NoThunks` constraint on
  `UnsoundPureSignKeyKES` — a different change, and the reason this finding first cited the
  wrong version.) `cardano-protocol` and `cardano-protocol-tpraos` both require
  `cardano-crypto-class >= 2.5 && < 2.6`, so the version this tree actually **resolves** to is
  `cardano-crypto-class-2.5.1.0`, and that is where `verifyCertified` was verified for this
  sweep: the property holds there. A local `cardano-base` working tree at 2.2.2.0 is *not* in
  `[2.5, 2.6)` and must not be quoted as the evidence.
  Within the ledger, the second-order guard is ordering:
  `overlayTransition` runs `vrfChecks` before `checkLeaderValue` in the `Either` monad, so the
  latter never sees an output the former rejected.
- **Naive-implementation trap**: this is the highest-consequence trap for a Java VRF
  implementation and it is easy to walk into. IETF VRF draft-03 defines
  `ECVRF_verify` as returning a *validity bit* over `(pk, alpha, pi)` — the output `beta` is
  obtained separately via `proof_to_hash(pi)`. A Java verifier written faithfully to that
  reading checks the proof, returns `true`, and **never compares** the header's claimed
  `beta` — reproducing exactly the pre-2.2.0.0 bug. The consequences are not merely a crash:
  an attacker in the `PoolDistr` with a matching VRF key hash, who does **not** need to be the
  slot leader, can then (i) put an over-long output in the header and reach the `error`, and
  (ii) substitute an arbitrary `bheaderEta` output, which is nonce grinding, and an arbitrary
  `bheaderL` output, which is an unconstrained leader value. The rule is: **derive `beta` from
  the proof and compare it to the header's field, bytewise, and reject on mismatch** — the
  ledger will not do it for you. This is the VRF analogue of ADR-33's Ed25519 strict profile.
- **Evidence**: `libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:325-328`
  (`:319-324` is the type signature)
  ```haskell
  assertBoundedNatural :: Natural -> Natural -> BoundedNatural
  assertBoundedNatural maxVal val =
    if val <= maxVal
      then UnsafeBoundedNatural maxVal val
      else error $ show val <> " is greater than max value " <> show maxVal
  ```
  and the property the ledger relies on, re-verified at the **resolved** version
  `cardano-crypto-class-2.5.1.0`,
  `cardano-crypto-class/src/Cardano/Crypto/VRF/Class.hs:366-369`
  ```haskell
  verifyCertified ctxt vk a CertifiedVRF {certifiedOutput, certifiedProof} =
    case verifyVRF ctxt vk a certifiedProof of
      Nothing -> False
      Just output -> output == certifiedOutput
  ```
- **Consequence if wrong**: with the ≥ 2.2.0.0 semantics — and the resolved
  `cardano-crypto-class-2.5.1.0` has them — the header is rejected either way, so the reference
  is safe as built. The exposure is entirely on the reimplementation side, and
  it is total: a Java node that validates the proof but not the output accepts headers with
  attacker-chosen nonce contributions and attacker-chosen leader values. That is not a chain
  split, it is a broken consensus.
- **Test vector**: take a genuine mainnet header, replace `bheaderEta`'s **output** bytes with
  32 zero bytes while leaving the proof untouched. Required behaviour: header rejected.
  Second vector: replace `bheaderL`'s output with 96 bytes. Required behaviour: rejected by
  VRF verification — the leader-value computation must never run.
- **Existing catalogue entry**: sharpens ADR-35 and ADR-33; the "output is unauthenticated
  unless you compare it" property is NONE — and review confirms this is the sweep's one
  unambiguously novel high-value finding. It lands exactly where `THREAT-INDEX.md` records a
  hole: "There is no equivalent finding for the VRF verifier's acceptance set… A malleable-input
  analysis of the libsodium VRF fork — which *is* a fork, unlike Ed25519 — has not been done."
- **Already bounded by**: `verifyCertified`'s derive-and-compare in `cardano-crypto-class`
  ≥ 2.2.0.0 — resolved here at `cardano-crypto-class-2.5.1.0` — and the
  `vrfChecks`-before-`checkLeaderValue` ordering in
  `libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:211-214`
  (`:203-209` is the pool-distr lookup and the VRF-key-hash check, not the ordering).

### ADV-L-24: STS predicates do not short-circuit, so a one-byte corruption of the block-body hash buys a full block of validation work
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MECHANISM-FREE — the block is rejected either way, so short-circuiting is
  free work-saving; it does change the predicate-failure list, and the one place this
  ordering *is* acceptance is ADV-L-27's `whenFailureFree` gate.
- **Threat class**: ASYMMETRY
- **Reachable from**: the `bhash` field of a block header, through BBODY.
- **Behaviour**: `runClause (Predicate …)` records a failure and returns the supplied value,
  and `runClause (SubTrans …)` runs the sub-transition regardless of accumulated failures.
  `whenFailureFree` exists but is used only in UTXOS and MEMPOOL — **never** in BBODY, PRTCL,
  OVERLAY or OCERT. So `validateBlockBodyHash` failing does not stop the `LEDGERS`
  sub-transition from validating every transaction in the block: every witness set verified,
  every native script forced, every Plutus script run. The same applies inside OVERLAY, where
  a failed VRF check does not prevent the OCERT sub-transition's Ed25519 and KES verifications.
- **Naive-implementation trap**: the obvious Java structure — check the body hash, `return
  reject` — is *cheaper* and gets the same verdict, so it is tempting and mostly harmless. But
  the *predicate-failure list* is part of the observable output (UTX-02: the list, in reverse
  execution order), and any conformance test that compares failure lists will diverge.
  Short-circuiting also changes which errors are reported for a block with several defects
  (UTX-06).
- **Evidence**: `libs/small-steps/src/Control/State/Transition/Extended.hs:703-712`
  ```haskell
      runClause (Predicate cond orElse val) =
        case vp of
          ValidateNone -> pure val
          _ -> case cond of
            Success x -> pure x
            Failure errs -> modify (first (map orElse (reverse (NE.toList errs)) <>)) >> pure val
      ...
      runClause (SubTrans (subCtx :: RuleContext _rtype sub) next) = do
        isFailingNow <- isFailing
        s <- lift $ goSTS isFailingNow subCtx
  ```
- **Consequence if wrong**: bounded, and worth saying so plainly. The attacker must still
  produce a KES-signed header for an elected slot, and consensus verifies that header *before*
  handing the block to BBODY — so this is not a remote unauthenticated amplification. What it
  is: a stake pool can, at zero marginal cost, make every node do a full block's validation for
  a block that will be thrown away. One block per elected slot; not a flood.
- **Test vector**: a block whose body is valid but whose header `bhash` has one bit flipped.
  Required behaviour: `InvalidBodyHashBBODY` **plus** whatever failures the LEDGERS
  sub-transition produced — not `InvalidBodyHashBBODY` alone.
- **Existing catalogue entry**: sharpens UTX-01, UTX-02, UTX-04, UTX-05
- **Already bounded by**: consensus's header validation, which runs first.

### ADV-L-25: `maxBlockBodySize` and `maxBlockHeaderSize` are not enforced by any STS rule — they live in `chainChecks`, which the ledger only exports
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — `chainChecks` is the only place `maxBlockBodySize` and
  `maxBlockHeaderSize` are enforced, so a faithful port of "the ledger rules" alone accepts
  oversized blocks; a pre-decode byte bound at the same limit is free on top.
- **Threat class**: EXHAUSTION
- **Reachable from**: the size of any block or header a peer serves.
- **Behaviour**: two checks are needed and they are in two different places.
  `validateBlockBodySize` (inside BBODY) only ties the **actual** body size to the size
  **claimed in the header** — it never compares either against a protocol parameter. The
  comparison against `ccMaxBBSize` / `ccMaxBHSize` is in `chainChecks`, a plain function in
  `Cardano/Ledger/Chain.hs` that is *not* part of any STS rule; in this repository it is only
  re-exported and used by the test CHAIN rule. Production consensus is expected to call it, and
  the ledger separately hands the limits over as `sfMaxBlockBodySize` / `sfMaxBlockHeaderSize`.
  Note also that `chainChecks` takes a fully **decoded** block, so even it cannot bound the
  work done by the decoder.
- **Naive-implementation trap**: a reimplementation that ports "the ledger rules" faithfully
  gets `validateBlockBodySize` and believes the size limit is covered. It is not: with only
  that check, a peer can serve an arbitrarily large block whose header honestly declares its
  size, and it passes. Both checks are required, and the byte bound that actually protects the
  decoder has to be applied at the network layer, before decoding.
- **Evidence**: `eras/shelley/impl/src/Cardano/Ledger/Chain.hs:71-79`
  ```haskell
  chainChecks maxpv ccd blk = do
    unless (m <= maxpv) $ throwError (ObsoleteNodeCHAIN m maxpv)
    let bhHSize = blk ^. blockHeaderSizeBlockHeaderG
        bhBSize = blk ^. blockBodySizeBlockHeaderL
    unless (bhHSize <= (fromIntegral :: Word16 -> Int) (ccMaxBHSize ccd)) $
      throwError $ HeaderSizeTooLargeCHAIN bhHSize (ccMaxBHSize ccd)
    unless (bhBSize <= ccMaxBBSize ccd) $
      throwError $ BlockSizeTooLargeCHAIN bhBSize (ccMaxBBSize ccd)
  ```
  versus `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:261-265`
  ```haskell
  validateBlockBodySize block protVer =
    actualSize == sizeInBlockHeader ?! injectFailure (WrongBlockBodySizeBBODY $ Mismatch {...})
  ```
- **Consequence if wrong**: an oversized block is accepted where Haskell rejects it — a chain
  split — and, worse, the reimplementation has no bound at all on the decoder's input, which
  turns every EXHAUSTION finding above (ADV-L-01, ADV-L-02, ADV-L-06, ADV-L-12) from
  block-body-bounded into unbounded.
- **Test vector**: a block whose body is 100 000 bytes and whose header honestly declares
  `bodySize = 100000`, at `maxBlockBodySize = 90112`. Required behaviour: rejected with
  `BlockSizeTooLargeCHAIN`, **not** accepted because the declared size matched.
- **Existing catalogue entry**: relates to catalogue 10 (chain selection) and CBOR-13/14
  (body hash); the split between `chainChecks` and BBODY is NONE
- **Already bounded by**: `chainChecks`, if the node calls it. The ledger does not.

### ADV-L-26: the block body's size is obtained by re-serialising the whole body, before the hash check
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MECHANISM-FREE — the number fed to `WrongBlockBodySizeBBODY` is fixed, the
  way of obtaining it is not: measuring the received segment spans reaches it without the
  two copies, whereas re-encoding the *decoded* body would not.
- **Threat class**: ASYMMETRY
- **Reachable from**: any block, through BBODY's `validateBlockBodySize`.
- **Behaviour**: `blockBodySize (ProtVer v _) = BS.length . serialize' v . encCBORGroup`, and
  `encCBORGroup` for the Alonzo-family body is
  `encodePreEncoded $ BSL.toStrict $ bodyBytes <> witsBytes <> metadataBytes <> invalidBytes`.
  So every BBODY invocation concatenates the four raw segment slices and copies them again
  through `serialize'`, purely to produce an `Int`. And per ADV-L-24 this runs even when the
  body hash is already known to be wrong.
- **Naive-implementation trap**: none dangerous — but it is worth noting that the size the rule
  compares is *this re-serialisation*, not the received byte span. Since the segments are
  spliced verbatim (CBOR-19, CBOR-21) the two coincide today; an implementation that
  re-encodes the *decoded* body instead of splicing the received bytes would get a different
  number and fail `WrongBlockBodySizeBBODY` on perfectly good blocks.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:102,181`
  ```haskell
    blockBodySize (ProtVer v _) = BS.length . serialize' v . encCBORGroup
  ...
    encCBORGroup (AlonzoBlockBodyInternal _ _ bodyBytes witsBytes metadataBytes invalidBytes) =
      encodePreEncoded $ BSL.toStrict $ bodyBytes <> witsBytes <> metadataBytes <> invalidBytes
  ```
- **Consequence if wrong**: two extra copies of the block body per validation attempt. Linear,
  not quadratic; at 90 KiB it is noise. Listed only so the "size" concept is not confused with
  the wire span or with `wireSizeTxF`.
- **Test vector**: assert `blockBodySize pv body == length (bodySeg ++ witsSeg ++ auxSeg ++ invalidSeg)`
  for a block with all four segments non-empty.
- **Existing catalogue entry**: sharpens CBOR-19, CBOR-21, FEE-40
- **Already bounded by**: `maxBlockBodySize`, via `chainChecks`.

### ADV-L-27: `totExUnits` sums into an arbitrary-precision `Natural`, and `txscriptfee` multiplies that sum before the cap is checked
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — arbitrary-precision `ExUnits` and fee arithmetic, and the
  cap-before-`whenFailureFree` ordering, decide acceptance; a 64-bit accumulator wraps to a
  small value and accepts a transaction the reference rejects.
- **Threat class**: INTEGER
- **Reachable from**: the `ex_units` pair of every entry in the redeemers map (witness-set key
  5), through `alonzoMinFeeTx` and `validateExUnitsTooBigUTxO`.
- **Behaviour**: each `ExUnits` *field* is bounded at decode to `maxBound :: Int64` = 2^63−1
  (SCR-16). The *sum* is not bounded at all: `ExUnits` wraps `ExUnits' Natural` and
  `totExUnits = foldMap snd` over the redeemers map, so with ~2 000 redeemers each declaring
  2^63−1 the per-transaction total reaches ≈ 2^74. `alonzoMinFeeTx` then feeds that total to
  `txscriptfee`, which multiplies it by an exact `Rational` price and `ceiling`s into a
  `Coin` — an unbounded `Integer`. Both happen **before**
  `validateExUnitsTooBigUTxO` has any effect on the outcome, because STS predicates do not
  short-circuit. The block-level sum (`foldMap totExUnits txs` in BBODY) is larger still.
- **Naive-implementation trap**: a `long` accumulator for `totExUnits` wraps at 2^64 and can
  land on a **small** value that passes the `maxTxExUnits` pointwise comparison — accepting a
  transaction the reference rejects. Independently, a `long` lovelace `Coin` in `txscriptfee`
  overflows and computes a **smaller** required fee, so `feesOK` passes where the reference
  fails. Both errors point the same way: accept-what-Haskell-rejects. Use 128-bit or
  arbitrary-precision arithmetic for the ExUnits sum and for the fee, and only narrow after
  the comparison.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:456-460`
  ```haskell
      <+> txscriptfee (pp ^. ppPricesL) allExunits
    where
      allExunits = totExUnits tx

  totExUnits :: (EraTx era, AlonzoEraTxWits era) => Tx l era -> ExUnits
  totExUnits tx = foldMap snd $ tx ^. witsTxL . rdmrsTxWitsL . unRedeemersL
  ```
  with `newtype ExUnits = WrapExUnits {unWrapExUnits :: ExUnits' Natural}`
  (`libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:104`) and
  `.../ExUnits.hs:198-203`
  ```haskell
  txscriptfee Prices {prMem, prSteps} ExUnits {exUnitsMem = m, exUnitsSteps = s} =
    Coin $
      ceiling $
        (fromIntegral m * unboundRational prMem)
          + (fromIntegral s * unboundRational prSteps)
  ```
- **Consequence if wrong**: a transaction whose declared execution units are absurd is accepted
  and forwarded, and its fee is computed as a wrapped small number. That is a chain split *and*
  a free-execution-budget bug in the same input. The transaction is ~16 KiB of redeemer keys
  and costs the attacker one submission.
- **Test vector**: a transaction with 200 redeemers, each declaring
  `ex_units = [9223372036854775807, 9223372036854775807]`. Required behaviour:
  `totExUnits` = `[1844674407370955161400, 1844674407370955161400]` exactly,
  `ExUnitsTooBigUTxO` fires (pointwise, SCR-14 / UTX-23), and the min-fee is a number no
  64-bit integer can hold. The failure list must contain `ExUnitsTooBigUTxO`, not
  `FeeTooSmallUTxO` alone.
- **Existing catalogue entry**: sharpens SCR-15, SCR-16, SCR-17, FEE-41, UTX-23
- **Already bounded by**: an *ordering* invariant, and only that.
  `validateExUnitsTooBigUTxO` runs before `trans @(EraRule "UTXOS")`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:582-586`), script evaluation is
  gated by `whenFailureFree`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:180-182`), and the failure flag
  is threaded *into* the subrule by `runClause (SubTrans …)`
  (`libs/small-steps/src/Control/State/Transition/Extended.hs:713-715`). Check the cap after
  running scripts, or run scripts despite an earlier failure, and each script gets a 2^63-step
  budget.

### ADV-L-28: a redeemer pointer index above 2^31 is a clean `SNothing` in Haskell and an out-of-bounds access in Java
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — an out-of-range pointer must resolve to `SNothing` and
  become `ExtraRedeemers`; a signed 32-bit index either throws or binds the redeemer to the
  wrong script purpose, which changes the script's arguments and its verdict.
- **Threat class**: INTEGER
- **Reachable from**: the index component of a redeemer map key (witness-set key 5) — three
  bytes on the wire — through `fromIndex` / `alonzoRedeemerPointerInverse` /
  `conwayRedeemerPointerInverse`.
- **Behaviour**: `AsIx` carries a `Word32` decoded straight from the wire. `fromIndex` widens
  it with `fromIntegral @Word32 @Int` and range-checks against the container size. On a 64-bit
  `Int` the widening is lossless and the check is correct, so an out-of-range pointer yields
  `SNothing` and becomes an `ExtraRedeemers` phase-1 failure (SCR-33).
- **Naive-implementation trap**: **Java's `int` is 32-bit signed**, which is exactly the case
  the Haskell comment-free `fromIntegral` silently depends on not being. `(int) 0xFFFFFFFFL`
  is `-1`; `-1 < set.size()` is *true*; `set.get(-1)` throws
  `IndexOutOfBoundsException` — or, with a different container, silently returns the wrong
  element and points the redeemer at the wrong script purpose. Widen to `long` (or use
  `Integer.toUnsignedLong`) before the comparison. This is the single cheapest crash input in
  the sweep: three bytes.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxBody.hs:550-558`
  ```haskell
  instance Ord k => Indexable k (Set k) where
    indexOf (AsItem n) s = case Set.lookupIndex n s of
      Just x -> SJust (AsIx (fromIntegral @Int @Word32 x))
      Nothing -> SNothing
    fromIndex (AsIx w32) s =
      let i = fromIntegral @Word32 @Int w32
       in if i < Set.size s
            then SJust $ AsIxItem w32 (Set.elemAt i s)
            else SNothing
  ```
  (the `Map` instance at `:569-577` has the same shape).
- **Consequence if wrong**: an uncaught exception on an otherwise-ordinary transaction, or —
  worse — a redeemer silently bound to the wrong purpose, which changes the script arguments
  and therefore the validation verdict. Either way the Java node diverges from a transaction
  that Haskell rejects cleanly with `ExtraRedeemers`.
- **Test vector**: a transaction with one input and a redeemers map containing the single key
  `[0, 4294967295]` (tag 0 = Spend, index 2^32−1). Required behaviour: `ExtraRedeemers`
  phase-1 failure, no exception. Second vector: index `2147483648` (2^31) → same.
- **Existing catalogue entry**: sharpens SCR-32, SCR-33
- **Already bounded by**: the `i < Set.size s` check — correct only because Haskell's `Int` is
  64-bit on every platform the node runs on.

### ADV-L-29: attacker bytes drive Plutus `mkEvaluationContext` *inside the CBOR decoder*, before any authorisation, deposit or signature check
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the evaluation context is built eagerly *inside* the decoder
  and a Plutus rejection is a decoder failure; the cheaper lazy construction accepts a
  `CostModels` the Haskell refuses to decode at all.
- **Threat class**: ASYMMETRY
- **Reachable from**: the `cost_models` field of a `PParamsUpdate` inside a Conway
  `ParameterChange` governance action — i.e. ordinary transaction bytes — through
  `DecCBOR CostModels` → `decodeCostModelsLenient` → `mkCostModelsLenient`.
- **Behaviour**: the lenient decoder (live from PV 9, CBOR-47/SCR-47) calls `mkCostModel` for
  every *known* language key, which calls `PV{1,2,3}.mkEvaluationContext`. `CostModel`'s
  `cmEvalCtx` field is **strict**, so the evaluation context is built during decoding, not
  lazily on first use. Per SCR-10, a language entry with *fewer* parameters than expected is
  accepted from PV 9 (missing ones default to `maxBound`), so the wire cost of one entry can be
  a handful of bytes while the work is a full evaluation-context construction. A transaction
  may carry many proposals, each with a `CostModels` covering four languages, and none of the
  proposal's deposit, signatures or governance checks have run yet — decoding happens first.
- **Naive-implementation trap**: a Java implementation that stores the raw parameter list and
  builds the evaluation context lazily is *cheaper* — and diverges, because Haskell **fails
  the decode** when Plutus rejects a known language's model (SCR-60). The construction must
  happen eagerly, at decode time, with a decoder failure on rejection; the cost is part of the
  specified behaviour.
- **Evidence**: `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:426-440`
  ```haskell
  mkCostModelsLenient :: MonadFail m => Map Word8 [Int64] -> m CostModels
  mkCostModelsLenient = Map.foldrWithKey addRawCostModel (pure (CostModels mempty mempty))
    where
      addRawCostModel langW8 cmIds costModelsM = do
        CostModels validCostModels unknownCostModels <- costModelsM
        case mkLanguageEnum (fromIntegral langW8) of
          Just lang ->
            case mkCostModel lang cmIds of
              Right cm -> pure $ CostModels (Map.insert lang cm validCostModels) unknownCostModels
              Left err -> fail $ "CostModel construction failure: " ++ show err
          Nothing -> pure $ CostModels validCostModels (Map.insert langW8 cmIds unknownCostModels)
  ```
- **Consequence if wrong**: I could not measure `mkEvaluationContext`'s cost in this
  environment, so the amplification factor is **UNVERIFIED** — do not quote a number. The
  verified part is structural, and it is the part that matters for conformance: an expensive
  Plutus-API call, driven by attacker-chosen bytes, executed during CBOR decoding, whose
  failure is a *decoder* failure. Also note `_costModelsUnknown :: Map Word8 [Int64]` retains
  arbitrary unvalidated `Int64` lists for unknown language tags (SCR-12), with no length limit
  beyond the transaction size, and that cost-model parameters are **not** range-checked by the
  ledger — negative values reach Plutus.
- **Test vector**: a `ParameterChange` proposal whose `cost_models` is `{0: [1]}` (PlutusV1,
  one parameter). Required behaviour: **decodes successfully** (missing parameters default to
  `maxBound` from PV 9). Second vector: `{0: [-1, -1, ...]}` with values Plutus rejects →
  **decoder failure**, not a `MalformedProposal` rule failure.
- **Existing catalogue entry**: sharpens SCR-10, SCR-11, SCR-12, SCR-60, CBOR-47
- **Already bounded by**: `maxTxSize`, and the cost-model parameter counts per language
  (SCR-13).

### ADV-L-30: every failing Plutus script materialises and base64-encodes the whole script context — once per script
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MAY-HARDEN — diagnostics only: the verdict is `ValidationTagMismatch`
  either way, so a short message avoids the quadratic base64 blob; reproducing the failure
  *bytes* reproduces the cost, so decide that deliberately.
- **Threat class**: ASYMMETRY
- **Reachable from**: any transaction with `is_valid = True` whose scripts fail, through
  UTXOS's `alonzoEvalScriptsTxValid`.
- **Behaviour**: on failure, `explainPlutusEvaluationError` builds an error string containing
  the base64 of the whole script and `show (pretty pwcArgs)` — a pretty-print of the **entire**
  `ScriptContext` (every translated input, output, datum and redeemer). Then
  `scriptFailureToFailureDescription` re-serialises the whole `PlutusWithContext` — script,
  full context, and the 251-entry cost model — and base64-encodes it. Each script carries its
  own `PlutusWithContext` with the whole transaction's context, so N failing scripts cost
  Θ(N × |context|): **quadratic in transaction size**. A script that fails immediately consumes
  essentially no execution units, so the ExUnits cap does not bound N.
- **Naive-implementation trap**: a Java implementation will naturally produce a short error
  message. That is fine for *behaviour* but not for conformance if the predicate-failure
  encoding is compared — `PlutusFailure` carries both the message text and the base64 blob, and
  both are CBOR-encoded in `TagMismatchDescription`. Decide deliberately whether you are
  reproducing the failure *bytes* or only the accept/reject verdict, and note that reproducing
  the bytes reproduces the quadratic cost.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxos.hs:288-290`
  ```haskell
  scriptFailureToFailureDescription :: ScriptFailure -> FailureDescription
  scriptFailureToFailureDescription (ScriptFailure msg pwc) =
    PlutusFailure msg (B64.encode $ Plain.serialize' pwc)
  ```
- **Consequence if wrong**: the cost is real but self-limiting and **the attacker pays for it**
  — a transaction with `is_valid = True` whose scripts fail is phase-1-invalid, so it never
  reaches a block, but in the mempool it costs the node the full quadratic work for free. Say
  it plainly: this is a mempool nuisance, not a consensus break, and it is bounded by
  `maxTxSize`. Whether the expensive fields are actually forced depends on the node logging or
  serialising the predicate failure — `scriptFailureMessage` is a lazy field — so mark the
  realised cost **UNVERIFIED**.
- **Test vector**: a transaction with 50 trivially-failing PlutusV3 scripts, `is_valid = True`,
  and a large context (many reference inputs). Required behaviour: `ValidationTagMismatch`
  carrying 50 `PlutusFailure` entries.
- **Existing catalogue entry**: sharpens SCR-46, UTX-30
- **Already bounded by**: `maxTxSize`, and `maxTxExUnits` only to the extent that scripts
  consume units — which a fast-failing script does not.

### ADV-L-31: the certificate → Plutus-context translation has a fall-through `error`, inside the UTXOS rule, on attacker-supplied certificates
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the fall-through is settled as *not* reachable
  (closed by type in Alonzo, by enumeration in Conway/Dijkstra), the three message strings
  differ, and the V1/V2 sibling returns a clean `CertificateNotSupported` instead
- **Deviation**: MECHANISM-FREE — a certificate the translator cannot handle never appears
  in an accepted transaction, so a clean `TranslationError` agrees on the verdict where the
  reference raises; a `default:` returning a benign value does not.
- **Threat class**: CRASH
- **Reachable from**: any certificate in a transaction whose script context is built for a
  Plutus script, through `transTxCert` in the TxInfo translation.
- **Behaviour**: `transTxCert` matches the certificate constructors it knows and ends with
  `_ -> error "Impossible: All certificates should have been accounted for"`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:392`). The same shape
  appears in the Conway and Dijkstra translators, but with a **different message string**,
  which matters for anyone grepping:
  `eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:625` and
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:574` both say
  `"Impossible: All TxCerts should have been accounted for"`.
  This runs *inside* the UTXOS rule, on a
  peer-supplied certificate, and an `error` there is an uncaught exception, not a
  `TranslationError` predicate failure — even though the surrounding machinery has a perfectly
  good `BadTranslation` channel (UTX-30, SCR-19). That holds for the **V3** path only. The
  **V1/V2** sibling *does* use that channel:
  `transTxCertV1V2 … | otherwise -> Left $ inject $ CertificateNotSupported txCert`
  (`eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:406-413`; Dijkstra:
  `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:364-385`) — a clean `ContextError`.
  The two Plutus languages therefore behave *differently* on the same input, and both must be
  reproduced. Totality is guaranteed only by the
  certificate *decoder* rejecting every tag the translator does not handle. Related
  fall-throughs with the same property: `evalTimelock`'s and `evalMultiSig`'s
  `_ -> error "Impossible: All NativeScripts should have been accounted for"`, total only
  because `decRaw n = Invalid n` rejects native-script tags ≥ 6.
- **Naive-implementation trap**: the two halves must be kept in lockstep. A Java implementation
  that adds a certificate tag to its decoder without adding it to the context translator gets
  an exception where the reference would too — but a Java implementation whose translator has a
  `default:` returning a benign value where Haskell has an `error` diverges silently the moment
  the sets drift apart. The defensible shape is a `TranslationError` (a clean rule failure),
  which is what the error channel is for — but that is *not* what the reference does, so the
  behaviours differ if it is ever reached.
- **Evidence**: `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:384-392`
  ```haskell
  transTxCert txCert =
    case transTxCertCommon txCert of
      Just cert -> cert
      Nothing ->
        case txCert of
          GenesisDelegTxCert {} -> PV1.DCertGenesis
          MirTxCert {} -> PV1.DCertMir
          _ -> error "Impossible: All certificates should have been accounted for"
  ```
- **Consequence if wrong**: **not reachable** — settled by review, so the UNVERIFIED grading
  this finding first carried is withdrawn. There is no such tag. The Alonzo site is closed **by
  type**: `transTxCert :: (ShelleyEraTxCert era, AtMostEra "Babbage" era) => …`
  (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:384`), and `ShelleyTxCert` has
  exactly four constructors, all of them covered
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:393-398`), so its fall-through is
  dead code. The Conway V3 `transTxCert` enumerates all 13 `ConwayTxCert` pattern synonyms
  (`eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:590-625`). It remains a conformance
  requirement, because the decoder's accepted tag set and the translator's case set must stay
  in lockstep — and because V1/V2 and V3 disagree about what an unhandled certificate does.
- **Test vector**: enumerate the accepted certificate tag range from the decoder, and assert
  that every one of them translates to a `PV1`/`PV3` certificate without raising, for each
  Plutus language enabled in the era.
- **Existing catalogue entry**: sharpens SCR-21, SCR-22, UTX-51
- **Already bounded by**: the certificate decoder's tag rejection, and the native-script
  decoder's `decRaw n = Invalid n`.

### ADV-L-32: epoch-boundary work driven by attacker-created stake credentials and pools, not only DReps — UNVERIFIED, not yet swept
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT — the per-epoch folds are over ledger state a peer creates and
  the ledger does not cap, so no count bound is available to Bean; only the indices and the
  iteration strategy behind them are free.
- **Threat class**: ASYMMETRY
- **Reachable from**: `stake_registration` and `pool_registration` certificates in ordinary
  transactions. The cost falls at every epoch boundary, in SNAP, POOLREAP and RUPD.
- **Behaviour**: **not analysed here.** ADV-L-10 and ADV-L-15 look at DReps only, and nothing
  in this sweep looks at stake credentials or pools, where the same argument is much stronger:
  SNAP/POOLREAP/RUPD are O(registered accounts) *every epoch, forever*, whereas ADV-L-10's walk
  is once per certificate — and the 2 ADA stake-key deposit is fully **refundable**. With the
  corrected certificate sizing from ADV-L-12 (33–34 bytes minimum), certificates batch ~230–490
  per transaction, so the setup is roughly two orders of magnitude cheaper than ADV-L-10's prose
  suggests.
- **Naive-implementation trap**: unknown until the rules are read.
- **Evidence**: none yet — this entry records a hole, not a result. Grepping this sweep for the
  rules concerned: `SNAP` 0 hits, `POOLREAP` 0 hits.
- **Consequence if wrong**: **UNVERIFIED**, because unswept. What would settle it: a cost model
  for SNAP, POOLREAP and RUPD as a function of registered-account and registered-pool count,
  priced against the refundable deposits an attacker must post to create them.
- **Test vector**: none yet.
- **Existing catalogue entry**: unchecked. Catalogue 03 (`RWD`, rewards and the epoch boundary)
  must be read before this is swept, so that the sweep sharpens it rather than restating it.
- **Already bounded by**: the 2 ADA stake-key deposit and the 500 ADA pool deposit — both
  refundable, which is exactly the point.

### ADV-L-33: `VotingProcedures` is a nested map, uncapped in both dimensions, feeding GOV's vote processing — UNVERIFIED, not yet swept
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MECHANISM-FREE — pending the sweep. The accepted set and the resulting vote
  maps are fixed; the container the votes are held in is not.
- **Threat class**: EXHAUSTION
- **Reachable from**: the `voting_procedures` field of a Conway transaction — a
  `Map Voter (Map GovActionId VotingProcedure)` straight off the wire — through GOV.
- **Behaviour**: **not analysed here.** The structure is uncapped in *both* dimensions: number
  of voters, and number of governance actions voted on per voter. ADV-L-14 notes in passing that
  votes are uncapped and then drops the thread; nothing in this sweep follows the decoded map
  into GOV's vote processing. Grepping this sweep: `VotingProcedures` 0 hits.
- **Naive-implementation trap**: unknown until the rule is read. The duplicate-key question of
  ADV-L-37 applies to both levels of this map and should be answered with it.
- **Evidence**: none yet — this entry records a hole, not a result.
- **Consequence if wrong**: **UNVERIFIED**, because unswept. What would settle it: the decoder's
  acceptance rule for both map levels (duplicate keys, ordering, emptiness), and the per-vote
  work GOV does once they are decoded.
- **Test vector**: none yet.
- **Existing catalogue entry**: unchecked; catalogue 04 (Conway governance) covers GOV and must
  be read first.
- **Already bounded by**: `maxTxSize`, after decoding — the same weak bound as everything else
  in the framing note.

### ADV-L-34: collateral arithmetic and the phase-2 collateral-consumption path are entirely unswept — UNVERIFIED, not yet swept
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT — pending the sweep. `collateralReturn` and `totalCollateral`
  decide how much value a phase-2 failure consumes, which is ledger state, not cost.
- **Threat class**: INTEGER
- **Reachable from**: the `collateral_inputs`, `collateral_return` and `total_collateral` fields
  of an Alonzo+ transaction body, through the UTXO and UTXOS rules.
- **Behaviour**: **not analysed here.** `collateralReturn` / `totalCollateral` arithmetic,
  `maxCollateralInputs`, and the phase-2 collateral-consumption path are absent from this sweep
  — `collateral` appears twice in the whole file, both times in passing. `FEE-22`, `FEE-23` and
  `FEE-43` exist in the catalogue, but no adversarial pass has been made over them.
- **Naive-implementation trap**: unknown until the rules are read. ADV-L-27's lesson (use
  arbitrary-precision arithmetic and narrow only after the comparison) is the obvious hypothesis
  to test first, and ADV-L-19's `TxIx` saturation for the collateral return (SCR-43) is the
  obvious second.
- **Evidence**: none yet — this entry records a hole, not a result.
- **Consequence if wrong**: **UNVERIFIED**, because unswept. What would settle it: a reading of
  the collateral balance computation against `FEE-22`/`FEE-23`/`FEE-43`, with the overflow and
  ordering questions asked in the same shape as ADV-L-27.
- **Test vector**: none yet.
- **Existing catalogue entry**: `FEE-22`, `FEE-23`, `FEE-43` — see those; this entry exists only
  to record that no *adversarial* pass has been made over them.
- **Already bounded by**: `maxCollateralInputs`, unexamined.

### ADV-L-35: the `auxiliary_data_hash` ↔ segment correspondence, and the absent-versus-present-but-empty cases, are unswept — UNVERIFIED, not yet swept
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT — pending the sweep. Whether a transaction is accepted turns on
  the hash matching the segment, and on how absent and present-but-empty are distinguished.
- **Threat class**: DIVERGENCE
- **Reachable from**: the `auxiliary_data_hash` field of a transaction body and the fourth
  segment of the block body.
- **Behaviour**: **not analysed here.** ADV-L-01 decodes metadata for its depth; nothing in this
  sweep checks the correspondence between the declared `auxiliary_data_hash` and the
  auxiliary-data segment actually carried, nor the "absent" versus "present but empty" cases,
  which are exactly the shape that diverges between implementations. Grepping this sweep:
  `AuxDataHash` 0 hits.
- **Naive-implementation trap**: unknown until the rule is read. The hypothesis to test first is
  that `SNothing` and `SJust mempty` are distinguishable on the wire and must stay so.
- **Evidence**: none yet — this entry records a hole, not a result.
- **Consequence if wrong**: **UNVERIFIED**, because unswept. What would settle it: the exact
  predicate relating the body's hash field to the segment, in each era, and its behaviour on
  each of the four absent/present × empty/non-empty combinations.
- **Test vector**: none yet.
- **Existing catalogue entry**: unchecked; catalogue 01 (CBOR serialisation and hashing) covers
  segment hashing (CBOR-19, CBOR-21) and must be read first.
- **Already bounded by**: unexamined.

### ADV-L-36: Dijkstra's new peer-reachable structures have had no adversarial reading at all — UNVERIFIED, not yet swept
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT — pending the sweep. These are new wire types and new rules; their
  acceptance boundaries are acceptance, not cost.
- **Threat class**: DIVERGENCE
- **Reachable from**: Dijkstra transaction and block bytes: `SubUtxow`, the `subTransactions`
  `OMap`, `Guard` credentials, `DirectDeposits` and `AccountBalanceIntervals`.
- **Behaviour**: **not analysed here.** This sweep mentions Dijkstra eleven times, always as
  "the era where the rules get stricter", and never reads its new surface. One thing *was*
  checked by review and is worth recording, because it bounds two existing findings:
  `DijkstraSubTxBodyRaw` has **no `subTransactions` field of its own**
  (`eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:194-212`), so sub-transactions do
  **not** nest, and ADV-L-01's depth and ADV-L-12's recursion are therefore not compounded by
  them.
- **Naive-implementation trap**: unknown until the rules are read.
- **Evidence**: `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:194-212` for the
  non-nesting result only. Nothing else here is a result.
- **Consequence if wrong**: **UNVERIFIED**, because unswept — except the non-nesting fact above,
  which is verified. What would settle the rest: an adversarial pass over `SubUtxow` and the
  four new structures, in the same shape as the rest of this sweep.
- **Test vector**: none yet, beyond asserting that a Dijkstra sub-transaction body cannot itself
  carry sub-transactions.
- **Existing catalogue entry**: unchecked.
- **Already bounded by**: `maxTxSize`, after decoding; and, for nesting specifically, the
  absence of a `subTransactions` field on the sub-transaction body.

### ADV-L-37: container-level acceptance rules — duplicate keys in `Map`-shaped body fields — are still unanswered — UNVERIFIED, not yet swept
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT — pending the sweep. Reject / last-wins / first-wins are three
  different accepted sets, and the choice is not Bean's to make.
- **Threat class**: DIVERGENCE
- **Reachable from**: every `Map`-shaped transaction-body field — `withdrawals`, `mint`,
  `voting_procedures`, `required_signers`, the redeemers map, and others.
- **Behaviour**: **not analysed here.** `THREAT-INDEX.md` already names this as an open gap via
  `ADR-54`: whether a duplicate-key `withdrawals` map is **rejected**, **last-wins**, or
  **version-gated** is unanswered, and the same question is open for several other `Map`-shaped
  body fields. This sweep touches the question only for `OSet` (ADV-L-12, exact duplicates
  rejected) and `decodeOMap` (ADV-L-16), and never generalises it.
- **Naive-implementation trap**: a Java `HashMap.put` is silently last-wins. If the reference
  rejects, that is an accept-what-Haskell-rejects divergence on an ordinary transaction; if the
  reference is first-wins, last-wins gets a different *value*. Three plausible implementations,
  three different answers — the same shape as ADV-L-19.
- **Evidence**: none yet — this entry records a hole, not a result. See `THREAT-INDEX.md` and
  `ADR-54` for the statement of the gap.
- **Consequence if wrong**: **UNVERIFIED**, because unswept, but the *shape* is a chain split
  from one ordinary transaction, which is why this carries the severity it does. What would
  settle it: the decoder used for each `Map`-shaped body field, per era, and its duplicate-key
  behaviour.
- **Test vector**: none yet. The obvious first one is a `withdrawals` map with the same reward
  account twice and different amounts.
- **Existing catalogue entry**: `ADR-54` and `THREAT-INDEX.md` name the gap — see there rather
  than restating.
- **Already bounded by**: unexamined.

### ADV-L-38: KES verification's acceptance set, beyond the period bound, is unswept — UNVERIFIED, not yet swept
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT — pending the sweep. What a KES verifier accepts is the header
  acceptance predicate.
- **Threat class**: DIVERGENCE
- **Reachable from**: the KES signature and operational certificate in any block header.
- **Behaviour**: **not analysed here.** ADV-L-23 fills the **VRF** half of the hole
  `THREAT-INDEX.md` names; the **KES** half — "no equivalent finding … beyond the period bound"
  — is still open. ADV-L-20 (the `c0` window arithmetic) and ADV-L-22(c) (the preimage the
  signature is checked against) circle it without addressing it: neither asks what the KES
  verifier itself accepts, which is the malleability question ADV-L-23 asked of the VRF.
- **Naive-implementation trap**: unknown until the verifier is read. ADV-L-23's rule — derive
  and compare rather than trust a claimed value — is the hypothesis to test first.
- **Evidence**: none yet — this entry records a hole, not a result.
- **Consequence if wrong**: **UNVERIFIED**, because unswept, but by analogy with ADV-L-23 the
  ceiling is broken consensus rather than a chain split, which is why this carries the severity
  it does. What would settle it: a malleable-input analysis of the KES verifier's acceptance
  set at the resolved `cardano-crypto-class-2.5.1.0`, in the shape of ADV-L-23.
- **Test vector**: none yet.
- **Existing catalogue entry**: `THREAT-INDEX.md` names the gap; catalogue 09
  (Praos/TPraos, VRF, nonces, opcerts) is where the result belongs.
- **Already bounded by**: unexamined.

### ADV-L-39: the Plutus evaluator is out of scope for this sweep, and the sweep does not say so — UNVERIFIED, scope note
- **Severity**: COSMETIC
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MECHANISM-FREE — this entry states a scope boundary; it prescribes nothing.
- **Threat class**: SCOPE
- **Reachable from**: n/a.
- **Behaviour**: script *execution* — the Plutus evaluator itself — is out of scope for the
  catalogue and out of scope here. The sweep does not say so anywhere, and a reader could take
  ADV-L-27 (`ExUnits` arithmetic), ADV-L-29 (cost-model construction) and ADV-L-30 (failure
  diagnostics) for coverage of script execution. They are not: all three stop at the ledger's
  boundary with Plutus and none of them looks inside the evaluator.
- **Naive-implementation trap**: assuming this file's coverage of `ExUnits` and cost models
  amounts to coverage of script execution.
- **Evidence**: n/a — this entry records a scope boundary.
- **Consequence if wrong**: a reimplementation that treats the ledger sweep as complete coverage
  of the Plutus surface will have no adversarial reading of the evaluator at all.
- **Test vector**: none; there is nothing here to test.
- **Existing catalogue entry**: n/a. Catalogue 05 covers Plutus/ledger *integration*, which is
  the boundary, not the evaluator.
- **Already bounded by**: n/a.

---

## Summary

| Threat class | Count | IDs (primary class) |
|---|---|---|
| CRASH | 8 | ADV-L-01, 09, 13, 16, 17, 18, 23, 31 |
| INTEGER | 10 | ADV-L-08, 11 *(refuted)*, 14, 19, 20, 21, 22, 27, 28, 34 |
| ASYMMETRY | 8 | ADV-L-05, 10, 15, 24, 26, 29, 30, 32 |
| EXHAUSTION | 5 | ADV-L-02, 06 *(reimplementation only)*, 12, 25, 33 |
| DIVERGENCE | 7 | ADV-L-03, 04, 07, 35, 36, 37, 38 |
| SCOPE | 1 | ADV-L-39 |
| **Total** | **39** | |

ADV-L-32 … ADV-L-39 are gap entries added from the review's gap analysis: they are **not yet
swept**, carry no verified evidence, and are counted here only so the holes stay visible.

Several findings carry a second class — ADV-L-01 is CRASH with an EXHAUSTION half, ADV-L-04 and
ADV-L-05 are DIVERGENCE with an ASYMMETRY tail, ADV-L-23 is CRASH with an integrity tail. Each
is counted once, under the class that drives its severity.

**Reachable from peer bytes, re-audited by review: 22 of the 31 original findings.**
ADV-L-01, 02, 03, 04, 05, 07, 08, 09, 10, 12, 15, 17, 20, 22, 23, 24, 25, 26, 27, 28, 29 and 30
each have a traced construction from peer-supplied bytes to the code in question — though
several are then *rejected* by the reference on the same input (ADV-L-08, 20, 23), and
ADV-L-30 only ever reaches the mempool. Six are **not** reachable: ADV-L-06 (no reference-side
path exists at all — `decodeVector` has no callers in the ledger), ADV-L-11 (the
`numDormantEpochs <= currentEpoch` invariant holds by construction), ADV-L-13, ADV-L-14 and
ADV-L-19 (each bounded by a decoder or by `maxTxSize`), and ADV-L-31 (the translator's
fall-through is dead code — closed by type in Alonzo, by enumeration in Conway/Dijkstra).
Three remain unsettled: ADV-L-16 (the `Proposals` forest invariant, which neither the sweep nor
the review could break) and ADV-L-18 and ADV-L-21, which hinge on a future-slot bound that
lives in `ouroboros-consensus` — in **neither** ground-truth repository — and therefore cannot
be settled without a third one. That caveat is load-bearing: ADV-L-18 and ADV-L-21 are graded
on mechanism only. The findings that are bounded today are recorded because the *reason* they
are bounded is a constraint a reimplementation has to reproduce.

**Which of the header findings are live.** `OVERLAY`, `UPDN`, `OCERT` and the `BHBody` type all
live in the TPraos tree (`libs/cardano-protocol-tpraos` / `libs/cardano-protocol`), which is the
**Shelley–Alonzo** protocol; Babbage+ mainnet runs Praos, whose rules are in
`ouroboros-consensus`. So ADV-L-18's UPDN/OVERLAY sites, ADV-L-20, ADV-L-21 and ADV-L-22's
`BHBody` sub-claims are **historical-replay** surface, not live surface. ADV-L-23 is the
exception — `verifyCertified` and `checkLeaderNatValue` are shared and
`Cardano/Protocol/Praos/BlockHeader.hs` is in this repository — as is ADV-L-22(c), whose Praos
twin is live and takes in the header hash.

**Novelty.** Eight findings originally claimed "Existing catalogue entry: NONE" and had one:
ADV-L-01 (`BND-25`), 03 (`CDL-04`), 09 (`GOV-50`), 10, 11 (`GOV-58`), 14, 15 and 21
(`PRA-15`). Each now points at the catalogue entry or `THREAT-INDEX.md` row it duplicates or
sharpens instead of restating it. ADV-L-23 is the one unambiguously novel high-value finding in
the sweep.

**How much of this is genuinely exploitable.** Less than the finding count suggests, and the
*direction* of each divergence matters as much as its cost — which is what the first draft of
this paragraph got wrong. **ADV-L-03** (a pool-registration margin written as `30([-1,-2])`) is
a one-transaction chain split with **no special position**: Java *rejects* what Haskell
*accepts*, so honest block producers will happily mint the block that splits the Java node off.
**ADV-L-28** (a three-byte redeemer index) is a one-transaction **crash** with no special
position — its *mis-binding* half, though, diverges only in the accepting direction and carries
the caveat below. **ADV-L-04** (one junk extra witness) is a one-transaction *divergence* that
becomes a split only once a producer mints it: Java *accepts* what Haskell *rejects*, so it
needs either a hostile stake pool to forge the block, or the Java node to be the producer (in
which case it forges blocks the network throws away). Serious — it is the optimisation a
reimplementer reaches for first — but not "no special position". Nor are these novel:
ADV-L-03 duplicates `CDL-04` and ADV-L-01 duplicates `BND-25`. **ADV-L-01** and **ADV-L-27**
are nearly as cheap and are the two that would most likely take a Java node down rather than
merely disagree. **ADV-L-17** and **ADV-L-25** need a stake pool, which is a real but purchasable
barrier.

Against that, several findings are honestly untidy rather than dangerous. **ADV-L-02**'s
quadratic `MemoBytes` copying is a cost the Haskell node already pays, and a Java implementation
using byte-array slices is simply *better* — memory usage is not consensus-observable, so this
splits nothing. **ADV-L-10**'s DRep-delegation walk costs the attacker thousands of setup
transactions to buy one amplified certificate; the arithmetic does not favour them.
**ADV-L-24**'s "bad body hash still validates the whole block" is gated by consensus checking
the KES-signed header first, so it is one wasted block per elected slot, not a flood.
**ADV-L-14** needs a 4.7–5.2 MB transaction to reach an `error` in a rule that rejects it
anyway, and **ADV-L-19** is unreachable at any current protocol parameter.

Three more were overstated in the first draft and have been cut back to what the evidence
supports. **ADV-L-06** has no reference-side surface at all: no ledger decoder allocates from a
length header, `decodeVector` has no callers, and the oversized header is rejected either way —
it costs the network nothing, and it is decoder-discipline guidance for the reimplementation
rather than reachable attack surface. **ADV-L-12**'s recursion reaches ~490 certificates inside
`maxTxSize` and ~2 700 inside a block body, not ~4 000 and ~22 000; at those depths the
`StackOverflowError` framing is not supported, and the reason to fold iteratively is that it is
free, not that a crash is waiting. **ADV-L-11** is refuted outright: the
`numDormantEpochs <= currentEpoch` invariant is structural, so the underflow is unreachable and
what survives is `GOV-58`'s representation requirement. Each entry says so in place rather than
inflating the severity.

The recurring structural lesson, and the reason several of these are worth the space even where
the reference is safe: **the ledger's safety arguments are frequently orderings and
out-of-module invariants, not checks.** ADV-L-27 is safe because a cap is tested before a
subrule runs and a failure flag is threaded into it. ADV-L-23 is safe because a crypto library
compares a derived value against a claimed one. ADV-L-20 is safe because a redundant-looking
predicate sits above an overflowing one. ADV-L-13 is safe because one CBOR decoder is
`decodeWord64`. Every one of those is invisible in a rule-by-rule port, and every one of them
is the whole defence.
