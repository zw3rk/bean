# cardano-bean conformance catalogue — CDDL specification versus actual decoders

Source of truth: `/Users/angerman/Projects/iohk/cardano-ledger` @ `a8202cd7f36e7be1029a581c21c75ed85ecabc55`.
All paths are absolute; line numbers refer to that commit.

This file takes one axis only: **where the written grammar and the running decoder disagree.**
Set tags, map ordering, sparse-field encoding and definite-versus-indefinite framing are covered
in `01-cbor-serialisation.md` and are not repeated here; entries that sharpen an existing finding
cite its id.

## Orientation: what the CDDL is, and what the in-tree CDDL tests actually check

The eight `.cddl` files are **machine-generated** from a Haskell DSL
(`eras/*/impl/cddl/lib/Cardano/Ledger/*/HuddleSpec.hs`, rendered by `writeSpec` in
`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/testlib/Test/Cardano/Ledger/Binary/Cuddle.hs:392-402`).
They are a *hand-maintained description* compiled to CDDL — not a derivation from the decoders. Nothing
mechanically ties a `HuddleSpec.hs` rule to the `DecCBOR` instance it claims to describe.

Four properties exist to connect them
(`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/testlib/Test/Cardano/Ledger/Binary/Cuddle.hs`):

| Property | What it proves | What it cannot catch |
|---|---|---|
| `huddleRoundTripCborSpec` / `…AnnCborSpec` (`:133-186`) | a term the CDDL *generator* produced decodes, and decode→encode→decode is stable | anything the generator never produces; says nothing about inputs the CDDL forbids |
| `huddleAntiCborSpec` (`:200-255`) | a *zapped* term that the CDDL validator now calls invalid is also rejected by the decoder | `discard`s whenever the zap leaves the term CDDL-valid; only finds CODE-LAXER cases the zapper reaches |
| `huddleRoundTripGenValidate` (`:347-373`) | encoder output for an arbitrary Haskell value validates against the CDDL | nothing about the decoder |
| `huddleDecoderEquivalenceSpec` (`:107-131`) | plain and `Annotator` decoders agree | nothing about the CDDL |

**Per-era wiring, which is where the real coverage story is:**

| Era | roundTripCbor | genValidate (encoder ⊨ CDDL) | antiCbor (decoder ⊭ CDDL-invalid) | twiddled |
|---|---|---|---|---|
| Shelley (`eras/shelley/impl/test/.../CddlSpec.hs:32-84`) | yes | only `Addr`, `BootstrapWitness` | yes, but **7 blocks `xdescribe`d** (`:47,54,59,65,68,71,75`) | no (`noTwiddle`) |
| Allegra (`eras/allegra/impl/test/.../CddlSpec.hs:13-24`) | yes | **none** | **none** | no |
| Mary (`eras/mary/impl/test/.../CddlSpec.hs:13-28`) | yes | **none** | **none** | no |
| Alonzo (`eras/alonzo/impl/test/.../CddlSpec.hs:23-53`) | yes | **none** | **none** | no |
| Babbage (`eras/babbage/impl/test/.../CddlSpec.hs:39-78`) | yes | only `block` | **none** | no |
| Conway (`eras/conway/impl/test/.../CddlSpec.hs:53-155`) | yes | yes | yes, but **6 blocks `xdescribe`d** (`:66,97,106,119,129,134`) | no |
| Dijkstra (`eras/dijkstra/impl/test/.../CddlSpec.hs:68-114`) | yes | yes | yes | **yes** |
| Byron | — | — | — | — (no Huddle spec at all) |

Consequences an implementer must internalise:

- For **Allegra, Mary, Alonzo and Babbage there is no test anywhere that the decoder rejects what the
  CDDL forbids, and no test that the encoder's output satisfies the CDDL.** The only property that runs
  is "a CDDL-generated term decodes". Those four eras' `.cddl` files are, in the strict sense, unverified.
- The `xdescribe`s are the maintainers' own list of known disagreements. Verbatim, they are
  `"fix protver decoder"` (Shelley `transaction_body`, `update`, `proposed_protocol_parameter_updates`,
  `protocol_param_update`; Conway `proposal_procedure`, `gov_action`), `"fix certificate"` (Shelley
  `certificate`), `"fix transaction fields"` (Shelley `transaction`), `"fix problems with fields"`
  (Conway `transaction_body`, **both** directions), `"fix NoDatum"` (Conway `datum_option`),
  `"fix protocol_param_update"` and `"fix txbody"` (Conway), plus `"too many discards"` (Shelley
  `metadata`, a generator problem rather than a disagreement).
- `noTwiddle` is applied in every era except Dijkstra, so generated terms use canonical framing only.
- Byron's `byron.cddl` is hand-written, has no generator, no validator wiring, and **does not even parse**:
  `encoded-cbor` (referenced at `byron.cddl:60,70,129`) and `bigint` (`:128,132-136`) are never defined.

---

### CDL-01: The block header's protocol version is bounded by `Version` (0..13), not by the era's `major_protocol_version`
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the header must parse whatever major it claims; narrowing it at the codec drops a header the network accepts
- **Direction**: CODE-LAXER
- **Applies to**: every era; TPraos headers (Shelley..Alonzo, PV 2..6) and Praos headers
  (Babbage..Conway, PV 7..11). Dijkstra is the one era where the two coincide.
- **Behaviour**: each era's CDDL narrows the header's protocol version to that era's window —
  `major_protocol_version = 0 .. 3` (Shelley), `0 .. 4`, `0 .. 5`, `0 .. 7`, `0 .. 9`, `0 .. 12`
  (Conway), `0 .. 13` (Dijkstra); the bound is always `eraProtVerHigh + 1`. There *is* a decoder that
  enforces exactly this — `decodeProtVer @era`
  (`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:254-260`) —
  but it is wired into only **two** places in the whole tree: Shelley's `protocol_param_update` key 14
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:479`) and Conway's
  `hard_fork_initiation_action` (`eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:940,956`).
  The **header body does not use it**: both header decoders take the plain `DecCBOR ProtVer`, whose
  major component is a bare `Version`, bounded only by `MaxVersion = 13`
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:63, 111-127`). So a Shelley header
  claiming major 13 decodes without complaint.
- **Naive-implementation trap**: writing the era's `major_protocol_version` range into the header
  parser and failing deserialisation on anything above it. The Haskell node decodes the header
  successfully and rejects it (if at all) far later, in the protocol rules — a different error class,
  a different peer-punishment decision, and a different point in the pipeline.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl:55`
    — `major_protocol_version = 0 .. 3`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:105`
    — `major_protocol_version = 0 .. 12`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:205`
    — `bprotver <- decCBORGroup`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:206,217`
    — `decodeRecordNamed "HeaderBody" (const 10) $ … <*> decCBOR`
  - Corroboration that the maintainers know: the Conway CDDL header test has to constrain its
    *generator* to make the encoder's output validate —
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/test/Test/Cardano/Ledger/Conway/Binary/CddlSpec.hs:38-42`
    ```haskell
    genPraosHeader = do
      h <- arbitrary
      pv <- genEraProtVer @ConwayEra
      pure $ Praos.Header ((Praos.headerBody h) {Praos.hbProtVer = pv}) (Praos.headerSig h)
    ```
- **Consequence if wrong**: rejects what the network accepts — a header the Haskell node parses is
  dropped at the codec layer, which in a chain-sync client means disconnecting from a peer that is
  behaving legally.
- **Test vector**: in any Shelley (PV 2) `header_body`, replace the operational-cert-following
  protocol version pair with `0d 00` (major 13, minor 0). The Haskell decoder yields
  `ProtVer (Version 13) 0`; `shelley.cddl:55` rejects it. Raising the major to `0e` (14) makes both
  reject (`"Unsupported version value: 14. Expected value in bounds: [0, 13]"`).
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/test-suite/golden/block.cbor`
  (a full Alonzo `Block`, header included)

---

### CDL-02: Shelley's `script_n_of_k` threshold is `int32` in the CDDL and 64-bit `Int` in the decoder
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the `MultiSigMOf` constructor citation moved from `:257-263` to `:94-105`/`:103`
- **Deviation**: MUST-INHERIT — a 64-bit threshold is the acceptance boundary on every Shelley native script
- **Direction**: CODE-LAXER
- **Applies to**: Shelley only (PV 2). Allegra onwards the CDDL says `int64`, which matches.
- **Behaviour**: `shelley.cddl` deliberately introduces a bespoke `int32` rule for the `n`-of-`k`
  threshold, and a comment claims Shelley differs from Allegra here. It does not. Both eras store the
  threshold as a Haskell `Int` and decode it with `decCBOR :: Int = decodeInt`
  (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:174-176`), which on every
  supported platform is a 64-bit signed integer. The narrowing to `int32` exists only in the grammar.
  Neither era rejects a negative threshold, and neither rejects `n` greater than the number of
  sub-scripts — those make the script unsatisfiable at evaluation time, not undecodable.
- **Naive-implementation trap**: a Java `MultiSig` parser that reads the threshold into an `int` and
  range-checks it against `Integer.MIN_VALUE..MAX_VALUE`, exactly as the CDDL says. Any Shelley native
  script with a threshold outside that window then fails to parse, and with it the whole witness set,
  transaction and block.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl:284,286`
    ```cddl
    script_n_of_k = (3, n : int32, [* native_script])
    int32 = -2147483648 .. 2147483647
    ```
    and the (incorrect) note at `:275` — `; Note: Shelley uses VInt for the threshold in script_n_of_k.`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Scripts.hs:274-277`
    ```haskell
          3 -> do
            m <- decCBOR
            multiSigs <- sequence <$> decCBOR
            pure (3, MultiSigMOf m <$> multiSigs)
    ```
    with `MultiSigMOf !Int` (`Scripts.hs:94-105`, the constructor at `:103`) surfaced by the
    `RequireMOf` pattern (`:247-251`)
  - the Allegra/Dijkstra counterpart is genuinely `Int` too —
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:270,303-306`
    (`DijkstraRequireMOf !Int`), matching `dijkstra.cddl:417`.
- **Consequence if wrong**: rejects what the network accepts. The script hash is computed over the
  received bytes, so a Java node that cannot parse the script cannot hash it, cannot check the witness
  set, and must reject the block.
- **Test vector**: `83031a8000000080` — `[3, 2147483648, []]`. Haskell (PV 2): decodes to
  `MultiSigMOf 2147483648 []`. `shelley.cddl:286`: **invalid**. Required verdict: **accept**.
  Contrast `83032080` — `[3, -1, []]` — accepted by both readings.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor`

---

### CDL-03: Allegra's transaction body accepts key 9 (a CBOR `null`), which `allegra.cddl` does not list
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — an Allegra body carrying key 9 must decode, so the field table cannot come from the grammar
- **Direction**: CODE-LAXER
- **Applies to**: Allegra (PV 3)
- **Behaviour**: `allegra.cddl` gives the Allegra transaction body exactly nine keys, 0..8; key 9
  (`mint`) is introduced by `mary.cddl`. But Allegra and Mary share one decoder, parameterised over the
  mint type `ma`; Allegra instantiates `ma = ()`, and `DecCBOR ()` is `decodeNull`. The Allegra
  `bodyFields` table therefore has a live entry for key 9 that consumes a CBOR `null` (`0xf6`) and
  stores it. The encoder omits it (`Omit (== mempty)` over `()`, which is always `mempty`), so it never
  appears in output — it is decode-only. Sharpens **CBOR-11**, which documents the mechanism but not the
  CDDL disagreement.
- **Naive-implementation trap**: building the Allegra field table from `allegra.cddl` and treating key 9
  as an unknown key. `decodeSparseKeyed`/`SparseKeyed` fails hard on unknown keys, so the Java node
  rejects a transaction the Haskell node accepts.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/cddl/data/allegra.cddl:59-70` —
    the map ends at `, ? 8 : slot`; there is no `? 9`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/TxBody.hs:221`
    — `bodyFields 9 = field (\x tx -> tx {atbrMint = x}) From`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/TxBody.hs:255`
    — `type RawType (TxBody l AllegraEra) = AllegraTxBodyRaw () l AllegraEra`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:134-136`
    — `instance DecCBOR () where decCBOR = decodeNull`
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: `a400800180020009f6` — `{0: [], 1: [], 2: 0, 9: null}`. Haskell at PV 3: decodes.
  `allegra.cddl:59-70`: **invalid** (unknown key 9). Required verdict: **accept**. Note that `09 f4`
  (`false`) or `09 80` must still be rejected — only `null` is accepted for that key.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/allegra/impl/golden/tx.cbor`
  (does not exercise key 9)

---

### CDL-04: `unit_interval` / `nonnegative_interval` components are `uint` in the CDDL but arbitrary-precision *signed* integers in the decoder, until PV 12
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — negative and bignum interval components decode before PV 12 and fail from it
- **Direction**: CODE-LAXER
- **Applies to**: Shelley..Conway, PV 2..11, every `UnitInterval` / `NonNegativeInterval` /
  `PositiveInterval` / `PositiveUnitInterval` field — pool `margin`, `expansion rate`,
  `treasury growth rate`, `decentralization constant`, `pool pledge influence`, `ex_unit_prices`, all ten
  `drep_voting_thresholds`, all five `pool_voting_thresholds`, `update_committee`'s threshold,
  `minfee refScriptCoinsPerByte`. Fixed at PV 12.
- **Behaviour**: the CDDL types both components as `uint` — `unit_interval = #6.30([uint, uint])` and
  `nonnegative_interval = #6.30([uint, positive_int])`. The pre-PV-12 decoder path is
  `FromCBOR (BoundedRatio b a)` → `Plain.decodeRationalWithTag`, which reads **both** components with
  `decodeInteger`. `decodeInteger` is cborg's, so it accepts major type 1 (negative) *and* the bignum
  tags 2 and 3. The only check is `d /= 0`; the pair is then reduced by Haskell's `%`, which normalises
  sign. So `#6.30([-1, -2])` is a perfectly good `UnitInterval` of `1 % 2` at PV 2..11, as is
  `#6.30([tag2(0x01), tag2(0x02)])`. From PV 12 the decoder switches to `decodeIntegralRational @a`,
  which reads each component as the bounded type `a` (`Word64`), so negatives and bignums start failing.
  Sharpens **CBOR-41**, which covers the tag-30 requirement and the `d == 0` rule but treats the
  components as unsigned.
- **Naive-implementation trap**: reading `#6.30([uint, uint])` literally and parsing both components as
  unsigned 64-bit. Every negative-pair and bignum-pair interval on the historical chain then fails to
  decode. The reverse trap is equally live: an implementation that keeps the lenient reading at PV 12
  accepts what Dijkstra rejects.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl:176` —
    `unit_interval = #6.30([uint, uint])`; identically at `conway.cddl:472`, `dijkstra.cddl:492`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:397-403`
    ```haskell
      fromCBOR = do
        r <- Plain.decodeRationalWithTag
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168`
    ```haskell
    decodeRationalWithTag = do
      assertTag 30
      (numValues, values) <- decodeCollectionWithLen decodeListLenOrIndef decodeInteger
      case values of
        [n, d] -> do
          when (d == 0) (fail "Denominator cannot be zero")
          pure $! n % d
    ```
  - the PV-12 switch:
    `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:419-428`
    and `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-273`
    (`values <- decodeList (decCBOR @a)`)
- **Consequence if wrong**: rejects what the network accepts, inside a transaction body — so a Java node
  cannot even compute the transaction id of the block it is refusing. Chain split.
- **Test vector**: `a10ad81e822021` — a `protocol_param_update` `{10: 30([-1, -2])}` (key 10 is the
  expansion rate, a `unit_interval`, in every era from Shelley on). Haskell PV 2..11: decodes to
  `ppuRho = 1 % 2`. Haskell PV 12: **rejects**. CDDL at every era: **invalid**. Required verdict:
  **accept at PV 2..11, reject at PV 12**.
  Bignum form of the same value: `a10ad81e82c24101c24102`, same verdicts.
  Non-reduced form `a10ad81e820204` (`30([2, 4])`) is CDDL-**valid** and decodes at every version, but
  re-encodes as `d81e820102` — see CDL-05's note on normalisation.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor`
  (contains a pool registration with a `margin`)

---

### CDL-05: Mary/Alonzo/Babbage accept an empty inner asset map, which every `multiasset` rule forbids
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — an empty inner asset map must decode through Babbage, and the empty policy must then be dropped
- **Direction**: CODE-LAXER
- **Applies to**: Mary, Alonzo, Babbage (PV 4..8), both the output `value` and the `mint` field
- **Behaviour**: every era's `multiasset` generic writes the inner map as `{+ asset_name => a0}` — at
  least one asset per policy. The PV-4..8 decoder path is `decodeWithPrunning`, which is a plain
  `decodeMap decCBOR (decodeMap decCBOR decodeAmount)`: it happily accepts `{policy: {}}`, then prunes
  zero quantities and returns a value in which that policy has silently vanished. The non-empty
  constraint only appears in the decoder at PV 9 (`decodeConway`, inner map only) and PV 12
  (`decodeDijkstra`, both maps). The same three eras' CDDL also allow quantity `0`
  (`multiasset<uint>` and `multiasset<int64>`), which the decoder accepts and prunes; that half is
  **CBOR-35**. What is new here is the *empty inner map*, which no era's CDDL has ever permitted.
- **Naive-implementation trap**: writing the `{+ … }` occurrence indicator into the parser, as the
  grammar says, and rejecting `{policy: {}}` in a historical Mary/Alonzo/Babbage transaction. The
  second trap is subtler: even an implementation that accepts it must **drop** the empty policy, or its
  in-memory value differs from Haskell's and every downstream balance and min-ada computation diverges.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/cddl/data/mary.cddl:116` —
    `multiasset<a0> = {* policy_id => {+ asset_name => a0}}`; identically `alonzo.cddl:126`,
    `babbage.cddl:133`, `conway.cddl:178`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:328-342`
    ```haskell
    decodeMultiAsset decodeAmount = do
      ma <- ifDecoderVersionAtLeast (natVersion @12) decodeDijkstra
              $ ifDecoderVersionAtLeast (natVersion @9) decodeConway decodeWithPrunning
      …
        decodeConway = MultiAsset <$> decodeMap decCBOR (decodeNonEmptyMap decodeNonZeroAmount)
        decodeDijkstra = MultiAsset <$> decodeNonEmptyMap (decodeNonEmptyMap decodeNonZeroAmount)
        decodeWithPrunning =
          pruneZeroMultiAsset . MultiAsset <$> decodeMap decCBOR (decodeMap decCBOR decodeAmount)
    ```
  - the in-source doc comment at `Value.hs:320-326` even claims "In both cases MultiAsset … must not
    contain empty Maps", which is true only from PV 9
- **Consequence if wrong**: rejects what the network accepts, for the whole of Mary..Babbage history.
- **Test vector**: `8200a1581c00000000000000000000000000000000000000000000000000000000a0`
  — a `value` of `[0, {<28 zero bytes>: {}}]`. Haskell PV 4..8: decodes to `MaryValue (Coin 0) mempty`
  (note the policy is gone). Haskell PV 9+: **rejects** with `"Empty Assets are not allowed"`.
  `mary.cddl:116`: **invalid**. Required verdict: **accept at PV 4..8, reject at PV 9+**, and the
  accepted value must contain **no** policies.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/golden/tx.cbor`

---

### CDL-06: Dijkstra's transaction-body key 14 (`guards`) accepts an empty collection, which the CDDL forbids
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — an empty `guards` set must decode although the CDDL forbids it
- **Direction**: CODE-LAXER
- **Applies to**: Dijkstra (PV 12), both `TxBody TopTx` and `TxBody SubTx`
- **Behaviour**: `dijkstra.cddl:643` types key 14 as
  `guards = nonempty_set<addr_keyhash>/ nonempty_oset<credential>`, both of which expand to `[+ …]`.
  Every *other* collection field in the Dijkstra body carries an explicit `failOnNull` /
  `failOnMempty` guard — certificates, withdrawals, mint, collateral inputs, reference inputs, voting
  procedures, proposal procedures, required top-level guards, direct deposits, both account-balance
  interval maps. Key 14 alone does not: it goes straight to `decodeGuards`, which ends in `decodeOSet`,
  and `decodeSetLikeEnforceNoDuplicates` has no emptiness check (only the `…NonEmptySetLike…` variant
  does). An empty `guards` therefore decodes to an empty `OSet`. The encoder omits the field when empty
  (`Omit null (Key 14 …)`), so `{…, 14: []}` decodes and then re-encodes to something *without* key 14 —
  it is not byte-stable either. Contrast Conway, whose key 14 (`required_signers`) *is* guarded.
- **Naive-implementation trap**: implementing `nonempty_set` faithfully and rejecting `14: []`. Also
  the mirror trap: assuming, because every neighbouring field is guarded, that this one is.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:641,643`
    ```cddl
    nonempty_set<a0> = #6.258([+ a0])/ [+ a0]
    guards = nonempty_set<addr_keyhash>/ nonempty_oset<credential>
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:391-393`
    ```haskell
            14 ->
              -- plain field - initial accumulator already holds the omit-default
              Just $ decodeAccA acc (guardsDijkstraTxBodyRawL .~) (pure <$> decodeGuards)
    ```
    versus the guarded neighbours at `:359-365` (certificates), `:401-407` (reference inputs)
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:1422-1438`
    — `decodeGuards … = … decodeOSet decodeElement`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-data/src/Data/OSet/Strict.hs:109-110`
    — `decodeOSet = decodeSetLikeEnforceNoDuplicates (flip snoc) (\oset -> (size oset, oset))`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1073-1076`
    (no emptiness check) versus `:1088-1097` (`decodeNonEmptySetLikeEnforceNoDuplicates`, which has one)
  - Conway's guarded equivalent:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:227-232`
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: `a40080018002000e80` — `{0: [], 1: [], 2: 0, 14: []}`. Haskell at PV 12: decodes,
  `guards = []`. `dijkstra.cddl:643`: **invalid**. Required verdict: **accept**. Re-encoding the
  decoded body must produce `a3008001800200` — key 14 gone.
- **Existing golden data**: NONE

---

### CDL-07: `delta_coin` is `int` in the CDDL, `Integer` in the decoder — CBOR bignums are accepted
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — a bignum MIR delta must decode, and its value reaches the ledger state
- **Direction**: CODE-LAXER
- **Applies to**: Shelley..Babbage (PV 2..8), the `move_instantaneous_rewards_cert` payload. Conway and
  Dijkstra reject certificate tag 6 outright, so the field disappears.
- **Behaviour**: the CDDL types the MIR map's values as `delta_coin = int`, which in RFC 8610 means CBOR
  major type 0 or 1 — a tagged bignum is *not* an `int`. `DeltaCoin` is a `newtype` over `Integer` with
  `deriving newtype DecCBOR`, so its decoder is `decodeInteger`, cborg's arbitrary-precision reader,
  which accepts tag 2 and tag 3 bignums. There is no range check at all: a MIR entry may carry a value
  far outside `Int64`, and the value survives into the ledger state.
- **Naive-implementation trap**: parsing `int` as a 64-bit two's-complement integer and rejecting the
  tag. It also means a Java `DeltaCoin` must be arbitrary precision, not `long`.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl:221,224`
    ```cddl
    move_instantaneous_reward = [0/ 1, {* stake_credential => delta_coin}/ coin]
    delta_coin = int
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:115-119`
    — `newtype DeltaCoin = DeltaCoin Integer … deriving newtype (…, DecCBOR, …)`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:146-148`
    — `instance DecCBOR Integer where decCBOR = decodeInteger`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1459-1461`
    — `decodeInteger = fromPlainDecoder C.decodeInteger`
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: the certificate
  `820682 00 a1 8200581c00000000000000000000000000000000000000000000000000000000 c24101`
  — `[6, [0, {[0, <28 zero bytes>]: tag2(0x01)}]]`. Haskell PV 2..8: decodes with `DeltaCoin 1`.
  `shelley.cddl:224`: **invalid**. Required verdict: **accept**. Re-encoding yields `01`, not `c24101`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor`

---

### CDL-08: `unit_interval` permits denominator `0`, which the decoder rejects at every version
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — a zero denominator must be rejected at every version, on both codecs
- **Direction**: CODE-STRICTER
- **Applies to**: every era, every `UnitInterval` field
- **Behaviour**: `nonnegative_interval` uses `positive_int = 1 .. max_word64` for its denominator, so
  the grammar excludes zero there. `unit_interval` does not: it is `#6.30([uint, uint])`, and `uint`
  includes `0`. The decoder rejects `d == 0` with `"Denominator cannot be zero"` at every version and on
  both code paths. The CDDL file states the gap in a comment rather than the grammar, and points at the
  upstream tooling issue.
- **Naive-implementation trap**: none for accepting — the trap is *generating*. A fuzzer or test-vector
  producer driven by `unit_interval` will emit `30([n, 0])` and be surprised when the node rejects it;
  worse, an implementation that mirrors the grammar exactly will divide by zero.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl:168-176`
    ```cddl
    ; A unit interval is a number in the range between 0 and 1, which
    ; means there are two extra constraints:
    ;   1. numerator <= denominator
    ;   2. denominator > 0
    ; …we have a limitation currently
    ; (see: https://github.com/input-output-hk/cuddle/issues/30).
    unit_interval = #6.30([uint, uint])
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:165`
    — `when (d == 0) (fail "Denominator cannot be zero")`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:269`
    — the PV-12 path's identical check
  - the `numerator <= denominator` half is enforced separately, by `boundRational`
    (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:424-426`,
    `DecoderErrorCustom "BoundedRatio"`)
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: `d81e820100` — `30([1, 0])`. CDDL `unit_interval`: **valid**. Haskell, every version:
  **reject**. Required verdict: **reject**. Likewise `d81e820201` (`30([2, 1])` = `2 % 1`) is CDDL-valid
  and must be rejected as out of `UnitInterval` bounds.
- **Existing golden data**: NONE

---

### CDL-09: `multiasset` has no size bound in the CDDL; the decoder enforces a hard 65535-unit compact-representation limit
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the 65535-unit compact bound is an acceptance boundary the grammar cannot express
- **Direction**: CODE-STRICTER
- **Applies to**: Mary..Dijkstra, every protocol version, both `value` and `mint`
- **Behaviour**: `multiasset<a0>` is an unbounded map of unbounded maps in every era's CDDL. The decoder
  finishes every `MultiAsset` decode with `isMultiAssetSmallEnough`, a check derived from the `Word16`
  offset table of the compact in-memory representation: `44 * totalAssetEntries + 28 * uniquePolicies`
  must be `<= 65535`. This is independent of the `maxValSize` protocol parameter and cannot be
  expressed in CDDL at all. Note the interaction with CDL-05: at PV < 9 the size is measured *after*
  zero-pruning, at PV >= 9 the zero rejection fires first. Sharpens **CBOR-35** and the
  `02-fees-value-arithmetic.md` entry that documents the same constant.
- **Naive-implementation trap**: an implementation with a `HashMap<PolicyId, HashMap<AssetName, Long>>`
  and no size ceiling accepts a transaction the Haskell node refuses to deserialise.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:178` —
    `multiasset<a0> = {* policy_id => {+ asset_name => a0}}` (no `.size`, no cap)
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:337`
    — `ma <$ unless (isMultiAssetSmallEnough ma) (fail "MultiAsset is too big to compact")`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:721-723`
    ```haskell
    isMultiAssetSmallEnough :: MultiAsset -> Bool
    isMultiAssetSmallEnough (MultiAsset ma) =
      44 * getSum (foldMap' (Sum . length) ma) + 28 * length ma <= 65535
    ```
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: a `mint` with 1 policy and 1489 distinct asset names →
  `44*1489 + 28*1 = 65544 > 65535` → Haskell **rejects** with `"MultiAsset is too big to compact"`.
  With 1488 names (`44*1488 + 28 = 65500`) it **accepts**. The CDDL accepts both. Required verdict:
  reject at 1489, accept at 1488.
- **Existing golden data**: NONE

---

### CDL-10: `nonempty_oset`, `nonempty_set` and `nonempty_list` are byte-for-byte identical CDDL rules with three different decoder semantics
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — which of the three a field is decides certificate application order and the re-encoded bytes
- **Direction**: CDDL-SILENT
- **Applies to**: Conway (PV 9..11) and Dijkstra (PV 12)
- **Behaviour**: `conway.cddl` defines three separate rule names whose bodies are the *same text*:
  `nonempty_oset<a0> = #6.258([+ a0])/ [+ a0]` (`:431`), `nonempty_set<a0> = …` (`:621`),
  `nonempty_list<a0> = …` (`:771`). A CDDL validator cannot distinguish them. The decoders behave in
  three different ways:
  - **`nonempty_oset`** (`certificates`, `proposal_procedures`, Dijkstra's `sub_transactions` and the
    credential form of `guards`) is an `OSet`: the received **order is preserved and is semantic** —
    certificates are applied in wire order — and re-encoding emits the sequence in that order with
    **tag 258 unconditionally**, at every version.
  - **`nonempty_set`** (`required_signers`, `collateral`, `reference_inputs`, `plutus_v1/v2/v3_script`)
    is a `Set`: order is discarded, re-encoding emits **Haskell `Ord` order**, and tag 258 is emitted
    only at PV < 2 or PV >= 9.
  - **`nonempty_list`** (witness-set keys 0, 1, 2, 4 — vkey witnesses, native scripts, bootstrap
    witnesses, datums) is also a `Set` in memory, but the *duplicate* rule differs: duplicates in these
    four are only rejected from **PV 12**, whereas the `nonempty_set` script fields reject them from
    **PV 9**. The name distinction encodes exactly that pivot, and the CDDL body does not.
  See **CBOR-02**, **CBOR-04**, **CBOR-05** and **CBOR-84** for the framing and duplicate rules
  themselves; the point here is that the grammar gives an implementer no way to tell which of the three
  a given field is.
- **Naive-implementation trap**: parsing all three into the same `Set` and re-serialising in sorted
  order. Certificate order is then destroyed — deposits, delegations and de-registrations are applied
  in the wrong sequence, and the ledger state diverges. The mirror trap is parsing all three into an
  ordered list and re-emitting `required_signers` in received order, which changes the transaction id
  on the construction path.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:429,431` —
    `certificates = nonempty_oset<certificate>` / `nonempty_oset<a0> = #6.258([+ a0])/ [+ a0]`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:621,623` —
    `nonempty_set<a0> = #6.258([+ a0])/ [+ a0]` / `required_signers = nonempty_set<addr_keyhash>`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:761-771` —
    the witness set's `nonempty_list<vkeywitness>` and `nonempty_list<a0> = #6.258([+ a0])/ [+ a0]`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-data/src/Data/OSet/Strict.hs:112-116`
    ```haskell
    instance EncCBOR a => EncCBOR (OSet a) where
      encCBOR (OSet seq _set) = encodeTag setTag <> encodeStrictSeq encCBOR seq
    instance (Show a, Ord a, DecCBOR a) => DecCBOR (OSet a) where
      decCBOR = decodeOSet decCBOR
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:479-491`
    — `encodeSet`'s version-gated tag, over `Set.size`-ordered folds
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:616-627`
    (`nonempty_list` fields: duplicates only from PV 12) versus `:744-754` `scriptDecoderV9`
    (`nonempty_set` script fields: duplicates from PV 9)
- **Consequence if wrong**: both directions. Losing certificate order accepts a block but computes a
  different ledger state — the worst possible failure mode. Imposing order on a `Set` field changes the
  bytes an implementation produces and so its transaction ids.
- **Test vector**: a Conway transaction body with `4: [certA, certB]` where `certB < certA` in Haskell
  `Ord`. Decode, then re-encode the body: the certificates must come back out as `[certA, certB]`,
  tagged `d9 0102`. The same two elements at key 14 (`required_signers`, if they were key hashes) must
  come back out **sorted**. Required verdict: order preserved at key 4, sorted at key 14.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/tx.cbor`

---

### CDL-11: The block's cross-segment consistency constraints live in a CDDL *comment* and are enforced at DECODE time
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MECHANISM-FREE — the verdict matches either way; only the error class and the pipeline stage differ, so Bean may check the cross-segment invariants where it likes
- **Direction**: CDDL-SILENT
- **Applies to**: Shelley..Conway (PV 2..11). Dijkstra abandons segwit, so the constraint disappears.
- **Behaviour**: `alonzo.cddl` states, in a comment above the `block` rule, that the lengths of
  `transaction_bodies` and `transaction_witness_sets` must be equal and that every `transaction_index`
  must be less than the number of bodies. CDDL cannot express either. Both are enforced **inside the
  `DecCBOR` instance for the block body**, as `fail`, not by a ledger rule. A third, unmentioned check
  does the same for the Alonzo+ `invalid_transactions` list. Related: **CBOR-17** (aux-index range) and
  **CBOR-18** (`invalid_transactions` handling).
- **Naive-implementation trap**: decoding the four or five segments independently, then checking the
  invariants in the block-validation layer. That produces the right accept/reject answer but the wrong
  *classification*: in the Haskell node these are `DeserialiseFailure`s, which a chain-sync/block-fetch
  client treats as peer misbehaviour, not as an invalid-block ledger event. It also means a lazy or
  streaming implementation must materialise both segment lengths before emitting any transaction.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/cddl/data/alonzo.cddl:3-7`
    ```cddl
    ; Valid blocks must also satisfy the following two constraints:
    ;   1) the length of transaction_bodies and transaction_witness_sets must be
    ;      the same
    ;   2) every transaction_index must be strictly smaller than the length of
    ;      transaction_bodies
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:265-273`
    ```haskell
        unless
          (bodiesLength == witsLength)
          ( fail $ "different number of transaction bodies (" …
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:230-238`
    — `auxDataSeqDecoder`, `fail ("Some Auxiliarydata index is not in the range: 0 .. " …)`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:232-245`
    — the same two checks plus
    `unless (all inRange isValIdxs) $ fail $ "Some IsValid index is not in the range: 0 .. " …`
- **Consequence if wrong**: neither — the verdict matches — but the error class and the pipeline stage
  differ, which changes peer scoring and `ChainDB` behaviour.
- **Test vector**: a Shelley block body whose second segment holds one fewer witness set than the first
  holds bodies. Required verdict: **deserialisation failure**, not a ledger-rule failure.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/test-suite/golden/block.cbor`

---

### CDL-12: `Datum` has no wire form for "absent"; its `EncCBOR` instance emits zero bytes
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — `NoDatum` must contribute no bytes at all, or every no-datum output is malformed
- **Direction**: CDDL-SILENT
- **Applies to**: Babbage..Dijkstra (PV 7..12)
- **Behaviour**: `datum_option = [0, hash32// 1, data]` — exactly two shapes, and the decoder matches
  it exactly. But the Haskell `Datum` type has a third constructor, `NoDatum`, whose encoder is
  `OmitC NoDatum`: calling `encCBOR` on it produces the **empty encoding**, not `null`, not `[]`, not a
  tag. Absence is expressed solely by omitting key 2 of the Babbage `transaction_output` map. The
  ledger maintainers have this disabled in the test suite with the note "NoDatum is encoded as an empty
  bytestring".
- **Naive-implementation trap**: giving the Java `Datum` sum type a serialiser with three cases and
  emitting `f6` (or a zero-length array) for the absent case. That inserts a stray value into the
  enclosing map and corrupts every output that has no datum — the overwhelming majority. The correct
  model is: the field is `Optional<DatumOption>` and absence is *no map entry*.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/cddl/data/babbage.cddl:159` —
    `datum_option = [0, hash32// 1, data]`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:297-301`
    ```haskell
    instance Era era => EncCBOR (Datum era) where
      encCBOR d = encode $ case d of
        DatumHash dh -> Sum DatumHash 0 !> To dh
        Datum d' -> Sum Datum 1 !> To d'
        NoDatum -> OmitC NoDatum
    ```
    (the decoder at `:303-318` has branches for `0` and `1` only)
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/test/Test/Cardano/Ledger/Conway/Binary/CddlSpec.hs:96-97`
    ```haskell
          -- TODO NoDatum is encoded as an empty bytestring
          xdescribe "fix NoDatum" $ huddleRoundTripArbitraryValidate @(Datum ConwayEra) v "datum_option"
    ```
  - the omission side: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:598`
    — `!> Omit (== NoDatum) (Key 2 (To datum))`
- **Consequence if wrong**: accepts/produces what the network rejects — every no-datum output would be
  malformed.
- **Test vector**: encode a Babbage `transaction_output` with address, value and no datum. Required
  bytes: the legacy 2-element array `82 <addr> <value>` (see **CBOR-80**), *not* a map containing
  `02 f6`. Decoding `a3 00 <addr> 01 <value> 02 f6` must **fail**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/golden/tx.cbor`

---

### CDL-13: Dijkstra's optional `bls_key` slot accepts an explicit `nil` the encoder never writes, changing the `pool_params` arity
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the decoder citation widened to `:694-720`, which is where the quoted `nil` branch actually lives
- **Deviation**: MUST-INHERIT — an explicit `nil` occupies a slot on decode and must never be emitted, so it decides the certificate's arity
- **Direction**: CDDL-SILENT
- **Applies to**: Dijkstra (PV 12)
- **Behaviour**: `dijkstra.cddl` writes the new BLS slot as `? bls_key : bls_key/ nil`, i.e. the slot may
  be absent, hold a `bls_key`, or hold `nil` — three grammatical possibilities, two array arities (9 and
  10). The decoder implements all three by peeking: an array token means "present", `null` means
  "present but empty" and **consumes a slot** (arity 10), and anything else means "absent" (arity 9).
  The encoder only ever produces two of them: `SJust` gives arity 10 with the key, `SNothing` gives
  arity **9** with nothing at all. The `nil` form is decode-only, and a `pool_params` that used it does
  not re-encode to the same bytes. Sharpens **CBOR-83**, which describes the peek but not the
  encoder/decoder asymmetry.
- **Naive-implementation trap**: emitting `f6` for a pool with no BLS key, because the grammar lists
  `nil`. The bytes decode, but the stake pool's re-serialised form (and therefore any recomputation of
  a pool-registration certificate) differs. The reverse trap: assuming the field is always present at
  PV 12 and reading arity 10 unconditionally.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:466-477`
    ```cddl
    pool_params =
      (   operator       : pool_keyhash
      ,   vrf_keyhash    : vrf_keyhash
      , ? bls_key        : bls_key/ nil
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:694-720`
    (`decodeStakePoolParamsFlat`; the peek itself is at `:712-720`)
    ```haskell
        decodeBlsKeyBackwardsCompatible = do
          peekTokenType >>= \case
            TypeListLen -> (\lk -> (1, SJust lk)) <$> decCBOR
            …
            TypeNull -> do
              decodeNull
              pure (1, SNothing)
            _ -> pure (0, SNothing)
    ```
  - the encoder, which has no `nil` branch —
    `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:672-678`
    ```haskell
        let (extraLen, blsKeyEncoding)
              | v >= natVersion @12 =
                  case sppBlsKey poolParams of
                    SJust lk -> (1, encCBOR lk)
                    SNothing -> (0, mempty)
    ```
- **Consequence if wrong**: accepts what the network accepts but re-encodes differently; on the
  construction path that changes the transaction id.
- **Test vector**: a Dijkstra pool-registration certificate whose third element is `f6`. Required
  verdict: **accept**, `blsKey = absent`, and re-encoding must drop the `f6` and shorten the array from
  10 to 9 elements.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/golden/tx.cbor`

---

### CDL-14: Alonzo's `cost_models` accepts a PlutusV2 entry although `alonzo.cddl` allows only language 0
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — an Alonzo cost-model update carrying key 1 must decode
- **Direction**: CODE-LAXER
- **Applies to**: Alonzo (PV 5..6), `protocol_param_update` key 18
- **Behaviour**: `alonzo.cddl` types the cost-model map as `{* language => cost_model}` with
  `language = 0` — a one-element enumeration, and the accompanying comment says so in words
  ("This is an enumeration. for now there's only one value. Plutus V1"). The pre-Conway decoder is
  `decodeCostModelsFailing = CostModels <$> decodeMapByKey decCBOR decodeCostModelLegacy`, whose key
  decoder is `decCBOR :: Language` (`decodeEnumBounded` over the whole four-constructor `Language`
  enum) and whose value decoder rejects only `lang > PlutusV2`. Key **1 (PlutusV2) therefore decodes
  in Alonzo**, provided the list has exactly 175 entries. Keys 2 and 3 fail with
  `"Legacy CostModel decoding is not supported for …"`; keys 4..255 fail earlier, inside
  `decodeEnumBounded`. Babbage's CDDL (`{? 0 : …, ? 1 : …}`) describes the same decoder correctly.
- **Naive-implementation trap**: building the Alonzo cost-model parser as a single-key map. An Alonzo
  parameter update carrying a V2 cost model — a perfectly reasonable thing to submit in the run-up to
  the Vasil fork — is then rejected.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/cddl/data/alonzo.cddl:289,291-293`
    ```cddl
    cost_models = {* language => cost_model}
    ; NOTE: NEW
    ;   This is an enumeration. for now there's only one value. Plutus V1
    language = 0
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:320-321`
    ```haskell
    decodeCostModelLegacy lang = do
      when (lang > PlutusV2) $
        fail $ "Legacy CostModel decoding is not supported for " ++ show lang ++ " language version"
    ```
  - the key decoder: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:306-308`
    — `CostModels <$> decodeMapByKey decCBOR decodeCostModelLegacy <*> pure mempty`
  - the correct Babbage grammar for the same decoder:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/cddl/data/babbage.cddl:513`
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: `a112a101<175 int64 entries>` — a `protocol_param_update` of
  `{18: {1: [175 integers]}}` at PV 6. Haskell: **accepts**. `alonzo.cddl:293`: **invalid**.
  Required verdict: **accept**. `{18: {2: […]}}` must be **rejected** by both.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/test-suite/golden/mainnet-alonzo-genesis.json`
  (JSON cost models, not CBOR)

---

### CDL-15: `cost_model` list length is exact and mandatory before PV 9, and completely unconstrained from PV 9 — and the CDDL's stated V3 length is wrong
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the claim that both directions of the exact-length check are exercised in-tree is withdrawn
- **Deviation**: MUST-INHERIT — the exact-length rule before PV 9 and its complete absence after are accept/reject flips
- **Direction**: CODE-STRICTER + CDDL-SILENT
- **Applies to**: Alonzo..Dijkstra, `protocol_param_update` key 18
- **Behaviour**: three separate disagreements sit on this one rule.
  1. **Before PV 9** (`decodeCostModelLegacy`) the list length must equal `costModelInitParamCount`
     **exactly** — 166 for V1, 175 for V2 — and a shorter *or longer* list is a hard
     `DeserialiseFailure`. `alonzo.cddl`'s `[166*166 int64]` and `babbage.cddl`'s
     `{? 0 : [166*166 int64], ? 1 : [175*175 int64]}` describe this correctly. The `/=` check itself
     is two-sided
     (`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:327`),
     but only the **short** side is exercised in-tree: `underspecifiedCostModelProp` draws
     `count <- choose (0, validCount - 1)`
     (`/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/CostModelsSpec.hs:86-89`)
     and asserts the pre-Conway failure at `:76-80`. **No in-tree property submits a cost-model list
     longer than the expected count for a known language** — build that vector yourself.
  2. **From PV 9** (`decodeCostModelsLenient`) there is **no length check at all**. Not "extra
     entries ignored" — a list of length **zero** for a known language decodes and lands in
     `costModelsValid`. The in-tree spec asserts exactly this (`count <- choose (0, validCount - 1)`
     then `cmRes \`shouldSatisfy\` not . null . costModelsValid`).
     **UNVERIFIED**: that a zero-length list for a *known* language really builds a usable
     `CostModel` rests on `plutus`'s `mkEvaluationContext` accepting a short parameter list
     (reached from `CostModels.hs:270-292`), and `plutus-core` is a cabal dependency that is not
     vendored in the pinned tree — see the note under CDL-35. The in-tree property is strong
     indirect evidence, not proof. Settled by evaluating `mkEvaluationContext` against the
     `plutus-ledger-api` revision the build actually resolves.
  3. The Conway/Dijkstra CDDL comment states the V3 parameter count as **223**. The code says
     **251**, for both V3 and V4. Nothing in the grammar carries the real number.
- **Naive-implementation trap**: a single cost-model parser with one length rule. Before PV 9 a
  166-entry V1 model is mandatory and 165 or 167 must fail; from PV 9 *anything* is accepted,
  including `[]`, and padding a V3 model to the comment's 223 produces a `CostModels` value that will
  never match the node's.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/cddl/data/alonzo.cddl:300`
    — `cost_model = [166*166 int64]`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:703-709`
    ```cddl
    ; Plutus v1: only 166 integers are used, but more are accepted (and ignored)
    ; Plutus v2: only 175 integers are used, but more are accepted (and ignored)
    ; Plutus v3: only 223 integers are used, but more are accepted (and ignored)
    ; Any 8-bit unsigned number can be used as a key.
    cost_models =
      {? 0 : [* int64], ? 1 : [* int64], ? 2 : [* int64], * 3 .. 255 => [* int64]}
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:233-241`
    ```haskell
    costModelInitParamCount lang =
      case lang of
        PlutusV1 -> 166
        PlutusV2 -> 175
        PlutusV3 -> 251
        PlutusV4 -> 251
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:324-331`
    (the exact-length check) versus `:302-304` (`decodeCostModelsLenient = decCBOR >>= mkCostModelsLenient`,
    no check) and `:426-440` (`mkCostModelsLenient`)
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/CostModelsSpec.hs:64-89`
    ```haskell
    -- | Underspecified is a CostModel that has less than the normal number of parameters
    …
                if eraProtVerHigh @era < natVersion @9
                  then do
                    expectDeserialiseFailure cmDecoded (Just "CostModels")
                  else do
                    cmRes <- expectRight cmDecoded
                    cmRes `shouldSatisfy` not . null . costModelsValid
    ```
- **Consequence if wrong**: both directions — accepts what the network rejects at PV 5..8, rejects
  what it accepts at PV 9+.
- **Test vector**: `a112a10080` — `{18: {0: []}}`. Haskell PV 5..8: **reject**
  (`"Expected array with 166 entries, but encoded array has 0 entries."`). Haskell PV 9..12:
  **accept**, with `costModelsValid` containing a zero-length PlutusV1 model. The Conway CDDL calls it
  valid at every era. Required verdict: reject at PV 5..8, accept at PV 9+.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-api/golden/conway/cbor/`
  (`queryCurrentPParams` results carry cost models)

---

### CDL-16: Conway's CDDL puts cost-model key 3 in the unknown-language catch-all; the decoder treats it as PlutusV4
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: REPORT-UPSTREAM — adding PlutusV4 to the `Language` enum retroactively moved Conway cost-model key 3 from `costModelsUnknown` to `costModelsValid`, with no protocol-version gate
- **Direction**: CODE-LAXER
- **Applies to**: Conway (PV 9..11)
- **Behaviour**: `conway.cddl` declares `language = 0 .. 2` and writes the cost-model map as
  `{? 0 : …, ? 1 : …, ? 2 : …, * 3 .. 255 => [* int64]}`, i.e. key 3 is an *unknown* language whose
  payload is carried opaquely. The `Language` enum in the code already contains `PlutusV4`, so
  `mkLanguageEnum 3 = Just PlutusV4`, and `mkCostModelsLenient` therefore routes key 3 into
  `costModelsValid` — building a real Plutus evaluation context for it (via `PV3.mkEvaluationContext`)
  — instead of into `costModelsUnknown`. Both readings accept the same bytes, but they build different
  `CostModels` values, and the difference is observable: `updateCostModels` deletes an unknown entry
  once a valid model for the same language arrives (the two buckets `costModelsValid` /
  `costModelsUnknown` and `updateCostModels` itself are at `CostModels.hs:386-396`), and
  `queryCurrentPParams` reports the two buckets separately. **UNVERIFIED**: the
  `queryCurrentPParams` half — the ledger-side buckets are confirmed, but the query wiring that
  surfaces them lies outside this file's remit and was not re-derived. Settled by reading the
  `cardano-ledger-api` / consensus query path that serialises `CostModels` to a client.
  The first genuinely unknown key is 4
  (`firstUnknownLang = fromEnum (maxBound @Language) + 1`).
- **Naive-implementation trap**: bucketing by the CDDL's `0 .. 2` / `3 .. 255` split. A Conway node
  built that way holds a different protocol-parameter value than the network for identical bytes, and
  diverges on the next parameter update that touches cost models.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:24` —
    `language = 0 .. 2`; `:708-709` — `… * 3 .. 255 => [* int64]}`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:430-437`
    ```haskell
        addRawCostModel langW8 cmIds costModelsM = do
          CostModels validCostModels unknownCostModels <- costModelsM
          case mkLanguageEnum (fromIntegral langW8) of
            Just lang -> case mkCostModel lang cmIds of
              Right cm -> pure $ CostModels (Map.insert lang cm validCostModels) unknownCostModels
    ```
  - `PlutusV4` is in the enum already at
    `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:239-241` and used for the evaluation context at `:289`
  - the test's own definition of "unknown":
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/CostModelsSpec.hs:114`
    — `let firstUnknownLang = fromEnum (maxBound @Language) + 1`
  - Dijkstra promotes it in the grammar:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:748` — `, ? 3 : [* int64]`
- **Consequence if wrong**: accepts the same bytes, computes a different protocol-parameter state.
- **Test vector**: `a112a10380` — `{18: {3: []}}` at PV 9. Required verdict: **accept**, and the
  resulting `CostModels` must have PlutusV4 in the **valid** map and an **empty** unknown map.
  `{18: {4: []}}` must land in the unknown map instead.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-api/golden/conway/cbor/`

---

### CDL-17: Dijkstra's `positive_interval` has a decoder-only lower bound of 10⁻¹⁹
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the 10^-19 lower bound is an acceptance boundary the grammar does not carry
- **Direction**: CODE-STRICTER
- **Applies to**: Dijkstra (PV 12), `protocol_param_update` key 37 (refScript cost multiplier)
- **Behaviour**: `positive_interval = #6.30([positive_int, positive_int])` with
  `positive_int = 1 .. max_word64`, so the grammar's smallest value is `1 / (2^64 - 1)` ≈ 5.4 × 10⁻²⁰.
  The decoder's `Bounded (BoundedRatio PositiveInterval Word64)` instance sets `minBound` to
  `positiveIntervalEpsilon = 1 % 10^19`, commented in-source as "The smallest decimal value that can
  roundtrip JSON". Anything smaller fails `boundRational` with `DecoderErrorCustom "BoundedRatio"`.
  A JSON-representability concern is thus enforced on the CBOR path.
- **Naive-implementation trap**: implementing `positive_interval` as "any pair of positive 64-bit
  integers". The window between 5.4e-20 and 1e-19 is accepted by such an implementation and rejected
  by the node.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:782`
    — `positive_interval = #6.30([positive_int, positive_int])`; `:733` — `positive_int = 1 .. max_word64`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:504-510`
    ```haskell
    instance Bounded (BoundedRatio PositiveInterval Word64) where
      minBound = positiveIntervalEpsilon
      maxBound = BoundedRatio (maxBound % 1)

    -- | The smallest decimal value that can roundtrip JSON
    positiveIntervalEpsilon :: BoundedRatio b Word64
    positiveIntervalEpsilon = BoundedRatio (1 % 10 ^ (maxDecimalsWord64 :: Int))
    ```
  - `maxDecimalsWord64 = 19` at
    `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:209-210`
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: `a11825d81e82011bffffffffffffffff` — the update
  `{37: 30([1, 18446744073709551615])}` ≈ 5.4e-20. CDDL: **valid**. Haskell PV 12: **reject**
  (`DecoderErrorCustom "BoundedRatio"`). Required verdict: **reject**.
  `a11825d81e82011b8ac7230489e80000` — `{37: 30([1, 10000000000000000000])}` — is exactly 10⁻¹⁹ and
  must be **accepted**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-api/golden/dijkstra/cbor/`

---

### CDL-18: `alonzo.cddl` key 17 is labelled "ada per utxo byte" but Alonzo's key 17 is ada per 8-byte *word*
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the per-word versus per-byte reading changes every Alonzo min-UTxO verdict
- **Direction**: CDDL-SILENT
- **Applies to**: Alonzo (PV 5..6) versus Babbage+ (PV 7..)
- **Behaviour**: key 17 is `coin` in both `alonzo.cddl` and `babbage.cddl`, with the identical trailing
  comment `; ada per utxo byte`. In Alonzo the parameter is `coinsPerUTxOWord`, applied per **8-byte
  word** of the serialised output; from Babbage it is `coinsPerUTxOByte`, applied per byte. The two
  differ by a factor of 8 in the min-UTxO computation. **UNVERIFIED**: the factor-of-8 arithmetic
  itself was not re-derived here — the two decoders and the two `PParam` records are confirmed, but
  the consequence belongs to `02-fees-value-arithmetic.md`. Settled by checking Alonzo's
  `utxoEntrySize` word accounting against Babbage's `babbageMinUTxOValue` byte accounting in that
  file. The confusion is not confined to the CDDL: the
  `PParam` record's own JSON name for the Alonzo parameter is also `"utxoCostPerByte"`. Nothing on the
  wire distinguishes them — only the era does.
- **Naive-implementation trap**: sharing one protocol-parameter record and one min-UTxO formula across
  Alonzo and Babbage because the grammar and the JSON name are identical. Every Alonzo min-UTxO
  computation is then off by 8×, and outputs are wrongly accepted or wrongly rejected.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/cddl/data/alonzo.cddl:269`
    — `, ? 17 : coin                 ; ada per utxo byte`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:647-655`
    ```haskell
    ppCoinsPerUTxOWord =
      PParam
        { ppName = "utxoCostPerByte"
        , ppLens = ppCoinsPerUTxOWordL
        , ppEraDecoder = Nothing
        , ppUpdate = Just $ PParamUpdate 17 ppuCoinsPerUTxOWordL
        }
    ```
  - the Babbage counterpart, genuinely per byte:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:406-413`
- **Consequence if wrong**: accepts what the network rejects and vice versa, at the UTXO rule — a hard
  ledger divergence on Alonzo history. See `02-fees-value-arithmetic.md` for the formulas themselves.
- **Test vector**: not a codec vector. With key 17 set to `34482`, an Alonzo output of serialised size
  `n` requires `(160 + n) * 34482 / 8`-scaled ada under Alonzo's `utxoEntrySize` word accounting, and
  `(160 + n) * 34482` under Babbage's byte accounting. Required verdict: the two eras must use
  different formulas for identical bytes.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/test-suite/golden/mainnet-alonzo-genesis.json`

---

### CDL-19: An empty `protocol_param_update` map decodes in every era; only Conway+ rejects it, and only outside the codec
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — an empty parameter update is legal end to end in Shelley..Babbage
- **Direction**: CDDL-SILENT
- **Applies to**: every era from Shelley on
- **Behaviour**: every key of `protocol_param_update` is optional, so `{}` is well-formed CDDL, and the
  decoder agrees — the required-field list passed to `decodeSparseKeyed`/`SparseKeyed` is literally
  `[]`. From Conway the *ledger rule* additionally demands `ppu /= emptyPParamsUpdate` before a
  `ParameterChange` governance action is accepted; Shelley..Babbage's `PPUP` rule has no such check, so
  an empty update proposal is legal there end to end. The CDDL cannot express either fact.
- **Naive-implementation trap**: putting the non-emptiness check in the decoder because "an empty
  update is obviously meaningless". That turns a Conway `MalformedProposal` ledger failure into a
  deserialisation failure — the transaction is then never even seen by the rules, and in
  Shelley..Babbage a legal update proposal is rejected outright.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl:232-250`
    — every entry prefixed `?`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-267`
    ```haskell
      decCBOR =
        ifDecoderVersionAtLeast
          (natVersion @12)
          (decodeSparseKeyed TypeName [] emptyPParamsUpdate decoderByKey)
          (decode $ SparseKeyed name emptyPParamsUpdate updateField [])
    ```
  - the rule-level check, Conway only:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:952`
    — `, ppu /= emptyPParamsUpdate`; and
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:910`
  - no equivalent in `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs`
- **Consequence if wrong**: rejects what the network accepts (Shelley..Babbage), and misclassifies the
  failure (Conway+).
- **Test vector**: `a0` decoded as a `protocol_param_update`. Required verdict: **accept** at every
  version; the emptiness must be caught, if at all, in the governance/PPUP rule.
- **Existing golden data**: NONE

---

## Byron

`byron.cddl` is hand-written, is not generated from anything, and has no validator, generator or
round-trip harness pointed at it anywhere in the tree. Everything below is a first-pass comparison
against the Byron `FromCBOR`/`DecCBOR` instances.

### CDL-20: `byron.cddl` is not a machine-usable specification — two undefined rules, four dead rules, one missing wire format
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the Byron wire formats the grammar fails to describe are all on chain and must be taken from the decoders
- **Direction**: CDDL-SILENT
- **Applies to**: Byron (PV 0..1)
- **Behaviour**: four separate structural problems.
  1. **It does not parse.** `encoded-cbor` is referenced at `byron.cddl:60`, `:70` and `:129` and
     `bigint` at `:128` and `:132-136`; neither is ever defined. Any CDDL tool rejects the file, which
     is why no in-tree test consumes it.
  2. **Dead grammar.** `addrdistr` (`:50`), `certificateid` (`:28`) and `voteid` (`:29`) are defined,
     referenced by nothing, and have no Haskell counterpart. `lwdlg`/`lwdlgsig` (`:116-122`) are
     reachable only through the `blocksig` tag-1 branch, which the decoder rejects outright (CDL-27).
  3. **A whole wire format is missing.** `MempoolPayload` — the Byron transaction-submission envelope,
     a 2-element array `[tag, payload]` with tags 0 (tx) / 1 (delegation certificate) / 2 (update
     proposal) / 3 (update vote) — has a decoder and 4 golden files, and **no rule in `byron.cddl` at
     all**. `TxAux = [tx, twit]` is likewise only ever inlined at `:197` and never named.
  4. It carries the ledger's *canonical-CBOR* era without saying so anywhere: Byron decodes at
     `byronProtVer = 1`, where `decodeMapSkel` demands definite length, strictly increasing keys and
     no duplicates, and where lists are indefinite-only (see CDL-29 and **CBOR-01**).
- **Naive-implementation trap**: treating `byron.cddl` as the Byron specification at all. An
  implementer needs the goldens (100 CBOR files under
  `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/`) and the decoders.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:60,70,129`
    (uses of `encoded-cbor`), `:128,132-136` (uses of `bigint`) — `grep -n '^encoded-cbor\|^bigint' `
    returns nothing
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/MempoolPayload.hs:85-93`
    ```haskell
      decCBOR = do
        enforceSize "MempoolPayload" 2
        decodeWord8 >>= \case
          0 -> MempoolTx <$> decCBOR
          1 -> MempoolDlg <$> decCBOR
          2 -> MempoolUpdateProposal <$> decCBOR
          3 -> MempoolUpdateVote <$> decCBOR
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/UTxO/TxAux.hs:110-114`
    — `enforceSize "TxAux" 2`
- **Consequence if wrong**: an implementer working from the grammar has no Byron mempool codec at all.
- **Test vector**: `8200<tx-aux>` — a `MempoolPayload` carrying a `TxAux`. Required verdict: **accept**;
  no CDDL rule describes it.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/mempoolpayload/`
  (4 files)

---

### CDL-21: Byron `twit` lists four alternatives; the decoder implements two
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — implementing the two unimplemented `twit` branches accepts a Byron block the network rejects
- **Direction**: CODE-STRICTER
- **Applies to**: Byron (PV 0..1)
- **Behaviour**: `byron.cddl` gives the transaction witness four shapes — tag 0 (public-key witness),
  tag 1 (a **script** witness, `[[u16, bytes], [u16, bytes]]`), tag 2 (redeem witness) and a
  forward-compatibility catch-all `[u8 .gt 2, encoded-cbor]`. The `TxInWitness` decoder handles tags
  **0 and 2 only**; tag 1 and every tag above 2 raise `DecoderErrorUnknownTag "TxInWitness"`. Byron
  script witnesses were specified and never implemented, and the catch-all was removed from the type.
- **Naive-implementation trap**: implementing all four branches, or — worse — implementing the
  catch-all as "skip an unknown witness". A Java node built that way **accepts a Byron block the
  Haskell node rejects**, which is the dangerous direction: it follows a chain the network does not.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:67-70`
    ```cddl
    twit = [0, #6.24(bytes .cbor ([pubkey, signature]))]
         / [1, #6.24(bytes .cbor ([[u16, bytes], [u16, bytes]]))]
         / [2, #6.24(bytes .cbor ([pubkey, signature]))]
         / [u8 .gt 2, encoded-cbor]
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/UTxO/TxWitness.hs:118-128`
    ```haskell
      decCBOR = do
        len <- decodeListLen
        decCBOR @Word8 >>= \case
          0 -> do matchSize "TxInWitness.VKWitness" len 2; …
          2 -> do matchSize "TxInWitness.RedeemWitness" len 2; …
          tag -> cborError $ DecoderErrorUnknownTag "TxInWitness" $ fromIntegral @Word8 @Word tag
    ```
- **Consequence if wrong**: accepts what the network rejects — a chain split in the worst direction.
- **Test vector**: `8201d818...` — `[1, tag24(<script witness bytes>)]`. CDDL: **valid**.
  Haskell: **reject** (`DecoderErrorUnknownTag "TxInWitness" 1`). Required verdict: **reject**.
  Likewise `[3, …]` must be rejected.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/utxo/`
  (`TxInWitness_VKWitness`, `TxInWitness_RedeemWitness`; there is no script-witness golden because it
  cannot be constructed)

---

### CDL-22: Byron `addrtype` allows `1` (Script) and any value above `2`; the decoder accepts only `0` and `2`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-07 — the test vector is an `Address` body, not an `Address'`, and the `AddrType` citation gained its final line
- **Deviation**: MUST-INHERIT — only `0` and `2`, minimally encoded, may decode, and Byron addresses are still spendable today
- **Direction**: CODE-STRICTER
- **Applies to**: Byron (PV 0..1), and every later era that must parse a Byron bootstrap address
- **Behaviour**: the grammar admits three named address types plus an open range for future ones. The
  `AddrType` decoder accepts `0` (`ATVerKey`) and `2` (`ATRedeem`) and nothing else, and the parallel
  `AddrSpendingData` decoder does the same. Both use `decodeWord8Canonical`, so the tag must
  additionally be a **minimally encoded** `uint` no larger than 255 — a constraint `u64 .gt 2` does
  not carry.
- **Naive-implementation trap**: accepting `1` (script addresses) or treating tags above 2 as
  forward-compatible. Byron addresses are still spendable in every later era, so a Java node with the
  lenient reading accepts outputs and inputs the network rejects.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:52`
    — `addrtype = &("PubKey" : 0, "Script" : 1, "Redeem" : 2) / (u64 .gt 2)`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrSpendingData.hs:108-113`
    ```haskell
    instance DecCBOR AddrType where
      decCBOR =
        decodeWord8Canonical >>= \case
          0 -> pure ATVerKey
          2 -> pure ATRedeem
          tag -> cborError $ DecoderErrorUnknownTag "AddrType" $ fromIntegral @Word8 @Word tag
    ```
  - the spending-data side, with canonical list length too:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrSpendingData.hs:74-80`
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: the tag-24 body of an `Address` — `83 <addressid> a0 01` = `[addressid, {}, 1]`,
  i.e. `(addrRoot, attributes, addrType)`. CDDL: **valid**. Haskell: **reject**. Required verdict:
  **reject**. Also `83 <addressid> a0 1800` (`0` written non-minimally as `18 00`) must be
  **rejected** by `decodeWord8Canonical`. To exercise either end to end, wrap the body in `#6.24`
  and append the CRC32 of those payload bytes (CDL-30). Note this is **not** an `Address'`, whose
  triple is `(addrtype, spendingdata, attributes)`
  (`.../Chain/Common/Address.hs:119-120`) and which is only ever hashed, never transmitted.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/`
  (6 `Address` variants: `Address`, `Address0`..`Address4`)

---

### CDL-23: Byron `txin`'s output index is `u32` in the CDDL and `Word16` in the decoder, and the unknown-tag escape hatch is rejected
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the test vector's tag-24 length header declared 11 bytes for a 40-byte payload
- **Deviation**: MUST-INHERIT — the `Word16` bound and the rejected unknown-tag branch are acceptance boundaries on every Byron input
- **Direction**: CODE-STRICTER
- **Applies to**: Byron (PV 0..1)
- **Behaviour**: `txin` is `[0, #6.24(bytes .cbor ([txid, u32]))] / [u8 .ne 0, encoded-cbor]`. Two
  disagreements. First, the index is a `Word16` — and note that `u32` is itself defined as bare
  `uint` (`byron.cddl:18`), so the grammar imposes **no** bound at all where the decoder imposes
  65535. Second, the alternative branch — an arbitrary non-zero tag with an opaque payload, the
  grammar's forward-compatibility hatch — is not implemented, so it raises
  `DecoderErrorUnknownTag "TxIn"` and kills the whole transaction.
- **Naive-implementation trap**: emitting or accepting output indices above 65535, or writing the
  unknown-tag branch as "skip". Both make a Java node accept a Byron transaction the network rejects.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:60`
    — `txin = [0, #6.24(bytes .cbor ([txid, u32]))] / [u8 .ne 0, encoded-cbor]`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Tx.hs:143`
    — `TxInUtxo TxId Word16`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Tx.hs:172-177`
    ```haskell
      decCBOR = do
        enforceSize "TxIn" 2
        tag <- decCBOR @Word8
        case tag of
          0 -> uncurry TxInUtxo <$> decodeKnownCborDataItem
          _ -> cborError $ DecoderErrorUnknownTag "TxIn" $ fromIntegral @Word8 @Word tag
    ```
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: `8200d8185828825820<32 zero bytes>1a00010000` — a `txin` whose inner index is
  `65536`. (The tag-24 header must declare the full 40-byte nested payload — `82` + `5820` + 32
  bytes + `1a00010000` — or the vector fails at the byte-string length instead of at the `Word16`
  bound.) CDDL: **valid**. Haskell: **reject** (`Word16` overflow). Required verdict: **reject**.
  `8201 4100` — `[1, h'00']` — CDDL: **valid**; Haskell: **reject**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/utxo/`

---

### CDL-24: Byron `u64` money and threshold fields carry decoder-only upper bounds (45 × 10¹⁵ and 10¹⁵)
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — both `Lovelace` test-vector constants were ~467 trillion above the values their prose named
- **Deviation**: MUST-INHERIT — the 45x10^15 and 10^15 caps reject values the grammar admits
- **Direction**: CODE-STRICTER
- **Applies to**: Byron (PV 0..1)
- **Behaviour**: `txout = [address, u64]`, and `bvermod`'s `mpcThd`, `heavyDelThd`, `updateVoteThd`,
  `updateProposalThd` and all three `softForkRule` components are `u64` — and `u64` is defined as
  bare `uint` (`byron.cddl:19`), so the grammar bounds nothing whatsoever. The decoders bound both:
  `Lovelace` rejects anything above `maxLovelaceVal = 45e15` (the total supply), and
  `LovelacePortion` rejects anything above `lovelacePortionDenominator = 1e15`.
- **Naive-implementation trap**: parsing all of these as unsigned 64-bit. The window between 10¹⁵ and
  2⁶⁴ − 1 is accepted by such an implementation and rejected by every Byron node.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:61`
    — `txout = [address, u64]`; `:137-142` — `mpcThd : [? u64]` … `softForkRule : [? [u64, u64, u64]]`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/Lovelace.hs:107-112`
    ```haskell
    instance DecCBOR Lovelace where
      decCBOR = do
        l <- decCBOR
        toCborError . first (DecoderErrorCustom "Lovelace" . sformat build) $ mkLovelace l
    ```
    with `:179-184` — `maxLovelaceVal = 45e15` / `mkLovelace c | c <= maxLovelaceVal = …`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/LovelacePortion.hs:78-83`
    ```haskell
      decCBOR = do
        nominator <- decCBOR
        when (nominator > lovelacePortionDenominator)
          $ fail "LovelacePortion: value out of bounds [0..1e15]"
    ```
    with `:103-104` — `lovelacePortionDenominator = 1e15`
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: a `txout` of `82 <address> 1b 009fdf42f6e48001` (45 000 000 000 000 001). CDDL:
  **valid**. Haskell: **reject** (`DecoderErrorCustom "Lovelace"`). Required verdict: **reject**;
  `1b 009fdf42f6e48000` (exactly 45e15) must be **accepted**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/utxo/`

---

### CDL-25: Byron `blocksig` lists three alternatives; the decoder accepts only tag 2
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — accepting tag 0 or 1 accepts a Byron block the network rejects
- **Direction**: CODE-STRICTER
- **Applies to**: Byron main blocks (PV 0..1)
- **Behaviour**: `blocksig = [0, signature] / [1, lwdlgsig] / [2, dlgsig]`. The decoder handles tag 2
  only; tags 0 and 1 raise `DecoderErrorUnknownTag "BlockSignature"`. The in-source comment records
  that tag 0 was a plain signature and tag 1 a lightweight-delegation signature, both retired. As a
  consequence, the `lwdlg` and `lwdlgsig` rules at `byron.cddl:116-122` describe a format that no
  code path can reach.
- **Naive-implementation trap**: implementing all three branches. Every historical Byron block uses
  tag 2, so the extra branches are silent until a malicious peer serves a tag-0 block, which a
  CDDL-faithful node would accept and the network would not.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:172-174`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Block/Header.hs:691-700`
    ```haskell
    instance DecCBOR (ABlockSignature ByteSpan) where
      decCBOR = do
        enforceSize "BlockSignature" 2
        decCBOR @Word8 >>= \case
          2 -> ABlockSignature <$ enforceSize "BlockSignature" 2 <*> decCBOR <*> decCBOR
          t -> cborError $ DecoderErrorUnknownTag "BlockSignature" $ fromIntegral @Word8 @Word t
    ```
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: `8200 5840<64 bytes>` — `[0, signature]`. CDDL: **valid**. Haskell: **reject**.
  Required verdict: **reject**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/block/`

---

### CDL-26: `attributes = {* any => any}` is three different things depending on where it appears — and in three of them it must be empty
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — three of the six sites must be empty, and the address sites must keep unknown fields verbatim for hashing
- **Direction**: CODE-STRICTER + CODE-LAXER
- **Applies to**: Byron (PV 0..1)
- **Behaviour**: one CDDL rule, `{* any => any}`, is used in six places with three different decoders.
  - In the **block extra-body data** (`byron.cddl:8`), the **block header extra data** (`:180`) and
    the **update proposal** (`:153`) the field is read by `dropEmptyAttributes`, which decodes a map
    length and **fails unless it is exactly zero**. No key of any kind is permitted.
  - In **addresses** and **transactions** the field is `decCBOR @(Map Word8 LBS.ByteString)`, so keys
    must be `uint` ≤ 255 and values must be byte strings — not `any => any` — and unrecognised keys
    are **retained verbatim** in `UnparsedFields` and re-emitted, which the closed `addrattr` map at
    `:53-55` forbids.
  - Address attribute key `2` is not opaque `bytes`: its contents must themselves be a complete,
    minimally-encoded `uint32` (the network magic), decoded with `decodeWord32Canonical` and
    `decodeFullDecoder`, so trailing bytes fail.
  Additionally, at `byronProtVer` every map goes through `decodeMapSkel`, which demands definite
  length, strictly increasing keys and no duplicates — see **CBOR-04**.
- **Naive-implementation trap**: a single `Map<Object,Object>` attributes parser. It accepts a
  non-empty block-header attribute map that the node refuses, and it loses the unknown-field
  preservation that address round-tripping (and therefore address hashing) depends on.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:46`
    — `attributes = {* any => any}`; used at `:8`, `:153`, `:180`; `:53-55` — `addrattr`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/Attributes.hs:241-244`
    ```haskell
    dropEmptyAttributes :: Dropper s
    dropEmptyAttributes = do
      len <- decodeMapLen
      unless (len == 0) $ cborError $ DecoderErrorSizeMismatch "Attributes" 0 len
    ```
  - call sites: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Block/Block.hs:334`,
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Block/Header.hs:395`,
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Update/Proposal.hs:168`
  - the retaining decoder:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/Attributes.hs:218-220`
    — `raw <- decCBOR @(Map Word8 LBS.ByteString)` … `Attributes initval $ UnparsedFields raw`
  - the network-magic constraint:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/AddrAttributes.hs:139-144`
    ```haskell
            2 ->
              (\deriv -> Just $ acc {aaNetworkMagic = NetworkTestnet deriv})
                <$> toCborError
                  (decodeFullDecoder byronProtVer "NetworkMagic" decodeWord32Canonical v)
            _ -> pure Nothing
    ```
- **Consequence if wrong**: both directions.
- **Test vector**: a Byron block-header extra-data record whose attributes field is `a10141ff`
  (`{1: h'ff'}`). CDDL: **valid**. Haskell: **reject**
  (`DecoderErrorSizeMismatch "Attributes" 0 1`). Required verdict: **reject**. The same map inside an
  address must be **accepted** and preserved byte-for-byte.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/`
  (`Attributes`, `AddrAttributes`)

---

### CDL-27: Byron's `#6.258(…)` set tag is not enforced — any tag number is accepted, and duplicates and unsortedness are not checked
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the direction gains its CODE-STRICTER half, the definite-length requirement
- **Deviation**: MUST-INHERIT — any tag must be accepted and a definite list required, or Byron SSC blocks fail to sync
- **Direction**: CODE-LAXER + CODE-STRICTER
- **Applies to**: Byron SSC payloads (PV 0..1) — `ssccomms` and `ssccerts`
- **Behaviour**: the grammar pins the tag to 258. The decoders for those two fields are *droppers*,
  and `dropSet` does `void decodeTag` — it consumes **whatever tag is there** and discards the number.
  It then reads a **definite** list length and drops that many elements, with no duplicate or ordering
  check. This is a different code path from the real `decodeSetSkel`, which does verify 258. So a
  Byron block whose `ssccerts` field is tagged `#6.1234` parses, and one whose element list is
  indefinite does not. The definite-length requirement is the mirror half: CDDL `[* ssccert]` is
  framing-agnostic, `dropSet`'s `decodeListLen` is not. The tag half is CODE-LAXER; the framing half
  is CODE-STRICTER.
- **Naive-implementation trap**: enforcing tag 258 when reading. Accept any tag, require a definite
  list.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:87,94`
    — `ssccomms = #6.258([* ssccomm])`, `ssccerts = #6.258([* ssccert])`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Ssc.hs:194-195,240-241`
    — `dropCommitmentsMap = dropSet dropSignedCommitment`, `dropVssCertificatesMap = dropSet dropVssCertificate`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Drop.hs:45-49`
    ```haskell
    dropSet :: Dropper s -> Dropper s
    dropSet dropElem = do
      void decodeTag
      n <- decodeListLen
      replicateM_ n dropElem
    ```
- **Consequence if wrong**: rejects what the network accepts.
- **Test vector**: an `ssccerts` field encoded as `d90101 80` (tag 257, empty list) instead of
  `d90102 80`. Haskell: **accept**. `byron.cddl:94`: **invalid**. Required verdict: **accept**.
  `d901029fff` (indefinite inner list) must be **rejected**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/ssc/`
  (18 files)

---

### CDL-28: Byron `ssccert` field order and `sscshares` shape in the CDDL do not match the decoder
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the direction is a two-way mismatch, not CDDL-SILENT — CDDL can express both rules and the grammar is simply wrong
- **Deviation**: MUST-INHERIT — the real field order and the nested-map shape decide whether a Byron SSC payload parses
- **Direction**: CODE-STRICTER + CODE-LAXER
- **Applies to**: Byron SSC payloads (PV 0..1)
- **Behaviour**: two independent grammar errors. Nothing here is beyond CDDL's reach — field order
  and map-versus-array shape are both trivially expressible — so this is not a CDDL-SILENT case:
  the grammar states these rules and states them **wrongly**, in both directions at once. A
  CDDL-valid `ssccert` (`[bstr, bstr, uint, bstr]`) is **rejected** by the decoder, which wants a
  `uint` in position 2; a decoder-accepted `ssccert` (`[bstr, uint, bstr, bstr]`) is **CDDL-invalid**.
  Same for `sscshares`: the grammar demands an array header where the decoder demands a map header.
  1. `ssccert = [vsspubkey, pubkey, epochid, signature]` — four elements, with the epoch third. The
     decoder drops them in the order **bytes, word64, bytes, bytes**, i.e. the wire order is
     `[vsspubkey, epochid, signature, pubkey]`. An implementer following the grammar reads a byte
     string where a `uint` is required and fails on the second element.
  2. `sscshares = {* addressid => [addressid, [* vssdec]]}` claims the map's values are two-element
     arrays. The decoder reads a **nested map**: `dropMap dropBytes dropInnerSharesMap` where
     `dropInnerSharesMap = dropMap dropBytes (dropList dropBytes)`. The real shape is
     `{* addressid => {* addressid => [* vssdec]}}` — a CBOR map header where the grammar says an
     array header.
- **Naive-implementation trap**: implementing either rule as written. Both fail on the first byte of
  the mismatched element, so the failure is at least loud.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:91,93`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Ssc.hs:243-253`
    ```haskell
    dropVssCertificate = do
      enforceSize "VssCertificate" 4
      -- AsBinary VssVerificationKey
      dropBytes
      -- EpochNumber
      dropWord64
      -- Signature (AsBinary VssVerificationKey, EpochNumber)
      dropBytes
      -- VerificationKey
      dropBytes
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Ssc.hs:230-234`
    ```haskell
    dropSharesMap = dropMap dropBytes dropInnerSharesMap
    dropInnerSharesMap = dropMap dropBytes (dropList dropBytes)
    ```
- **Consequence if wrong**: rejects what the network accepts, for any Byron block carrying an SSC
  certificate or shares payload — which is a large fraction of them.
- **Test vector**: `84 <vsspubkey> 1903e8 <signature> <pubkey>` — a `ssccert` with epoch 1000 in
  position 2. Haskell: **accept**. `byron.cddl:93`: **invalid**. Required verdict: **accept**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/ssc/`

---

### CDL-29: Inside one Byron block, `[* x]` means indefinite-length in most positions and definite-length in one
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the framing differs per position inside one block and decides whether it parses
- **Direction**: CDDL-SILENT
- **Applies to**: Byron (PV 0..1)
- **Behaviour**: at `byronProtVer = 1`, `decodeList` takes the `< 2` branch, `decodeListWith`, which
  begins with `decodeListLenIndef` — **only** the indefinite form parses. That governs `[+ txin]`,
  `[+ txout]`, the block's `txPayload`, `dlgPayload` and `votes`. But the witness collection is
  `type TxWitness = Vector TxInWitness`, and `decodeVector` starts with `decodeListLen` — **only** the
  definite form parses, at every version. The grammar renders all of them as `[* …]` / `[+ …]`.
  Sharpens **CBOR-01**, which gives the PV-2 pivot but not this within-block split.
- **Naive-implementation trap**: choosing one framing and applying it uniformly. Either choice fails
  on roughly half of every Byron block body, and there is nothing in the grammar to warn you.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:63`
    — `tx = [[+ txin], [+ txout], attributes]`; `:197` — `"txPayload" : [* [tx, [* twit]]]`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:537-543,554-558`
    ```haskell
    decodeList decodeValue =
      ifDecoderVersionAtLeast (natVersion @2)
        (decodeCollection decodeListLenOrIndef decodeValue)
        (decodeListWith decodeValue)
    …
    decodeListWith decodeValue = do
      decodeListLenIndef
      decodeSequenceLenIndef (flip (:)) [] reverse decodeValue
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/UTxO/TxWitness.hs:60`
    — `type TxWitness = Vector TxInWitness`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1130-1136`
    ```haskell
    decodeVector decodeValue =
      decodeContainerSkelWithReplicate
        decodeListLen
        (`VG.replicateM` decodeValue)
        VG.concat
    ```
- **Consequence if wrong**: rejects what the network accepts, for every Byron block.
- **Test vector**: a Byron `tx` whose input list is `82 …` (definite, 2 elements). Haskell:
  **reject**. Required verdict: **reject** — it must be `9f … ff`. The same transaction's witness
  vector written as `9f … ff` must also be **rejected** — it must be `82 …`.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/utxo/`
  and `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/block/`

---

### CDL-30: Byron `address`'s trailing `u64` is a CRC32 of the tag-24 payload, and is a `Word32`
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the `decodeListLenCanonical` sub-claim is false; a wire `Address`'s list headers are permissive
- **Deviation**: MUST-INHERIT — the CRC is over the received payload bytes and a mismatch is a decode failure
- **Direction**: CDDL-SILENT
- **Applies to**: Byron (PV 0..1) and every later era that parses a bootstrap address
- **Behaviour**: `address = [ #6.24(bytes .cbor ([addressid, addrattr, addrtype])), u64 ]` says nothing
  about the second element beyond its type. It is a **CRC32 over the exact bytes of the tag-24
  payload**, and it is a `Word32`, not a `u64`; a mismatch is a decode failure. The inner payload
  must be *fully* consumed (`decodeFull' byronProtVer body`), but its list headers are **not**
  canonicity-checked: the body 3-tuple goes through `decodeTuple 3` → `decodeListLenOf 3`
  (`DecCBOR.hs:289-295,307-312`) and the outer 2-element array through `enforceSize` →
  `decodeListLen`, so a non-minimal `9803`/`9802` header is accepted. Canonicity inside a wire
  `Address` is confined to `AddrType` (`decodeWord8Canonical`) and the attribute values
  (`decodeWord32Canonical` / `decodeBytesCanonical`) — see **BND-02**. (`decodeListLenCanonical` at
  `Address.hs:136` governs `Address'`, the hash pre-image, which is never transmitted.)
- **Naive-implementation trap**: treating the trailing integer as an opaque checksum to skip, or
  computing the CRC over the re-encoded inner tuple rather than over the received payload bytes. Byron
  address bytes are not canonical — the CRC must be taken over what arrived.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:56`
    — `address = [ #6.24(bytes .cbor ([addressid, addrattr, addrtype])), u64 ]`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/CBOR.hs:126-140`
    ```haskell
    decodeCrcProtected = do
      enforceSize ("decodeCrcProtected: " <> show (typeOf (Proxy :: Proxy a))) 2
      body <- decodeUnknownCborDataItem
      expectedCrc <- decCBOR
      let actualCrc :: Word32
          actualCrc = crc32 body
      …
      when (actualCrc /= expectedCrc) $ cborError (sformat crcErrorFmt expectedCrc actualCrc)
      toCborError $ decodeFull' byronProtVer body
    ```
  - the permissive body headers:
    `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:289-295,307-312`
    ```haskell
    decodeTuple n body =
      ifDecoderVersionAtLeast
        (natVersion @12)
        (decodeRecordNamed "Tuple" (const n) body)
        (decodeListLenOf n *> body)          -- byronProtVer = 1 takes this branch
    ```
  - the canonical reading that does **not** apply on the wire:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:119-120,134-138`
    (`Address'`, the hash pre-image)
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: any golden Byron address with its final integer incremented by one. Required
  verdict: **reject**. CDDL: **valid**. Conversely, the same address with its body 3-tuple header
  written non-minimally as `9803` must be **accepted** — see **BND-02**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/common/`
  (6 `Address` variants: `Address`, `Address0`..`Address4`)

---

### CDL-31: Byron `pubkey` and `signature` are `bytes` in the CDDL and exactly-64-byte canonically-encoded values in the decoder — while several *hashes* are not length-checked at all
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the exact-64-byte canonical key rule and the unchecked hash fields are both acceptance boundaries
- **Direction**: CODE-STRICTER + CODE-LAXER
- **Applies to**: Byron (PV 0..1)
- **Behaviour**: `pubkey = bytes` and `signature = bytes` are unconstrained in the grammar. In the
  decoder, `decCBORXPub` requires a byte string that `CC.xpub` accepts — exactly 64 bytes — and it
  uses `decodeBytesCanonical`, so chunked/indefinite byte strings and non-minimal length headers are
  rejected; the in-source comment explains why ("we serialize them before hashing to get
  `KeyHash`es"). `decCBORXSignature` likewise requires exactly 64 bytes.
  In the *other* direction, several fields the grammar types as `hash` (= `bytes .size 32`) are read
  with `dropBytes`, which accepts a byte string of **any** length: the block header's `extraProof`
  (`byron.cddl:181`), the EBB header's `bodyProof` (`:209`) and the `sscproof` hashes. The EBB
  header's `protocolMagic`, typed `u32` at `:207`, is read with `dropInt32` — which accepts **negative**
  integers — and then discarded entirely, so EBBs carry no magic check.
- **Naive-implementation trap**: accepting any-length keys (which then hash differently), or
  rejecting a 31-byte `extraProof` that the Haskell node happily ignores.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:40-41`
    — `pubkey = bytes` / `signature = bytes`; `:181` — `"extraProof" : hash`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/crypto/src/Cardano/Crypto/Signing/VerificationKey.hs:94-97`
    ```haskell
    -- | We enforce canonical CBOR encodings for `VerificationKey`s, because we serialize
    --   them before hashing to get `KeyHash`es.
    decCBORXPub :: Decoder s CC.XPub
    decCBORXPub = toCborError . CC.xpub =<< decodeBytesCanonical
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/crypto/src/Cardano/Crypto/Signing/Signature.hs:129-130`
    — `decCBORXSignature = toCborError . CC.xsignature =<< decCBOR`
  - the lax side: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Block/Header.hs:395`
    — `(,) <$> decCBOR <*> decCBOR <* dropEmptyAttributes <* dropBytes`
    and `:617,621` — `dropInt32` / `dropBytes` in the EBB header
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Drop.hs:28-32`
    — `dropBytes = void decodeBytes` / `dropInt32 = void decodeInt32`
- **Consequence if wrong**: both directions.
- **Test vector**: a Byron `blockheadex` whose `extraProof` is `41 00` (a 1-byte string). Haskell:
  **accept** (dropped). `byron.cddl:181` with `hash = blake2b-256 = bytes .size 32`: **invalid**.
  Required verdict: **accept**. Conversely a 63-byte `pubkey` must be **rejected**, as must a 64-byte
  one written as an indefinite-length chunked byte string.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/block/`
  and `.../cbor/common/`

---

## Cross-cutting

### CDL-32: The Conway/Dijkstra non-emptiness rules are decoder-only — the encoders will happily produce transactions no node can decode
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — `voting_procedures` is at `conway.cddl:627`, not `:539`
- **Deviation**: MECHANISM-FREE — the decoders' non-emptiness rules are fixed, but Bean may enforce them at construction rather than copy an encoder that emits undecodable bytes
- **Direction**: CDDL-SILENT
- **Applies to**: Conway (PV 9..11) and Dijkstra (PV 12)
- **Behaviour**: `conway.cddl` marks a dozen fields non-empty — `{+ voter => {+ gov_action_id => …}}`
  for `voting_procedures`, `{+ …}` for `withdrawals` and `mint`, `nonempty_oset` for `certificates`
  and `proposal_procedures`, `nonempty_set` for `required_signers`/`collateral`/`reference_inputs`,
  `[+ redeemer]` / `{+ … }` for `redeemers`, `nonempty_list`/`nonempty_set` for every witness-set key.
  The decoders enforce all of these. The **encoders enforce none of them**: `EncCBOR
  (VotingProcedures era)` is `deriving newtype` over the raw nested `Map`, so a `Voter` with an empty
  inner map is emitted as-is; `Redeemers`' encoder emits an empty map; the transaction-body `Omit`
  combinators only suppress the *outer* container. The consequence is that a value constructed in
  memory, serialised, and handed to a peer can be undecodable by the very code that produced it. The
  ledger's own test suite has had to grow bespoke generators to work around this —
  `genNonEmptyVotingProcedures`, `genNonEmptyRedeemers`, `genNonEmptyAccountBalanceIntervals`,
  `genDatumPresent`, `genNonEmptyTxDats` — each of which exists solely to stop `arbitrary` from
  building a value whose encoding fails to round-trip.
- **Naive-implementation trap**: modelling these fields as ordinary collections in the transaction
  builder and relying on the serialiser. A Java node that builds a `VotingProcedures` with one voter
  and zero votes, or a `Redeemers` with zero entries, produces bytes that every Cardano node rejects
  with a deserialisation error — and, because the transaction body is memoized over those bytes, its
  own transaction id will refer to something unparseable. The invariants must be enforced at
  **construction**, not at encode time.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:627` —
    `voting_procedures = {+ voter => {+ gov_action_id => voting_procedure}}`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:431-435`
    ```haskell
    newtype VotingProcedures era = VotingProcedures
      { unVotingProcedures :: Map Voter (Map GovActionId (VotingProcedure era))
      }
      deriving stock (Generic, Eq, Ord, Show)
      deriving newtype (NoThunks, EncCBOR, ToJSON, FromJSON)
    ```
    versus the decoder's inner-map check at `:439-447`
  - the workaround generators:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Arbitrary.hs:902-905`
    ```haskell
    genNonEmptyVotingProcedures :: Era era => Gen (VotingProcedures era)
    genNonEmptyVotingProcedures =
      VotingProcedures . Map.fromList <$> do
        listOf1 $ (,) <$> arbitrary <*> (Map.fromList <$> listOf1 arbitrary)
    ```
    and `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Arbitrary.hs:130-132`
  - their use to keep the CDDL suite green:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/test/Test/Cardano/Ledger/Dijkstra/Binary/CddlSpec.hs:94,102`
- **Consequence if wrong**: produces what the network rejects.
- **Test vector**: a Conway transaction body `{…, 19: {<voter>: {}}}`. Haskell decoder: **reject**
  (`"VotingProcedures require votes, but Voter: … didn't have any"`). `conway.cddl:627`: **invalid**.
  Required verdict: **reject on decode, and refuse to construct**.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/golden/tx.cbor`

---

### CDL-33: `address = bytes` plus a comment table — and the table lists header patterns the decoder rejects, while the network id is one bit, not four
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the header mask and the one-bit network id decide which addresses decode in an output
- **Direction**: CODE-STRICTER
- **Applies to**: every era; the comment block is byte-identical in all seven `.cddl` files
- **Behaviour**: the grammar says `address = bytes` and defers everything to a comment. Three things
  in that comment are wrong.
  1. It lists `1110: account address: keyhash28` and `1111: account address: scripthash28` among the
     header nibbles, and `1001-1101: future formats`. The decoder masks the header with
     `headerNonShelleyBits = 0b10001110` and **fails if any of those bits is set**, so every header
     with bit 7 set — the whole `1000`..`1111` range — is rejected for an `address`. Reward/account
     addresses have their own decoder and their own mask; they are not `address`es.
  2. It says `bits 7-4: 1000` for Byron. The decoder tests `isByronAddress = (== headerByron)` with
     `headerByron = 0b10000010`, i.e. exactly **0x82** and nothing else — and that byte is not a
     header at all, it is the CBOR `TkListLen 2` that starts every Byron address. `0x80`, `0x81`,
     `0x83`..`0x8F` all fail. Sharpens **CBOR-60**.
  3. It says `bits 3-0: network id`. The network id is **bit 0 only** (`headerNetworkId header |
     header 'testBit' 0 = Mainnet | otherwise = Testnet`); bits 1..3 are forced to zero by the same
     mask. Network ids 2..15 are unrepresentable.
- **Naive-implementation trap**: implementing the comment table. Masking the top nibble to detect
  Byron accepts fifteen byte values the ledger rejects; reading the low nibble as a network id
  produces addresses that never decode; accepting `1110`/`1111` in a transaction output lets a reward
  address be used where a payment address is required.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl:78-108`
    (the whole comment block; `; 1001-1101: future formats` at `:107`, `address = bytes` at `:108`);
    identically at `conway.cddl:169-172`, `dijkstra.cddl:182-185`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:546-560`
    ```haskell
    -- | Every Byron address starts with @[TkListLen 2]@, which encodes as 130 (or 0x80)
    headerByron :: Header
    headerByron = 0b10000010 -- 0x80

    isByronAddress :: Header -> Bool
    isByronAddress = (== headerByron)

    headerNonShelleyBits :: Header
    headerNonShelleyBits = headerByron .|. 0b00001100

    headerNetworkId :: Header -> Network
    headerNetworkId header
      | header `testBit` 0 = Mainnet
      | otherwise = Testnet
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:663-666`
    — `unless (header .&. headerNonShelleyBits == 0) $ failDecoding "Shelley Address" $ "Invalid header. Unused bits are not suppose to be set: "`
- **Consequence if wrong**: accepts what the network rejects — a transaction output carrying a
  reward-address-shaped or reserved-header address.
- **Test vector**: a `transaction_output` whose address bytes start `f0` (`1111 0000`). CDDL comment
  table: a valid "account address: scripthash28". Haskell: **reject**
  (`"Invalid header. Unused bits are not suppose to be set"`). Required verdict: **reject**.
  Bytes starting `80` (rather than `82`) must also be **rejected**, not treated as Byron.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor`;
  the Shelley CDDL suite is the only era that tests `address` against arbitrary values
  (`eras/shelley/impl/test/Test/Cardano/Ledger/Shelley/Binary/CddlSpec.hs:37-38`)

---

### CDL-34: `reward_account = bytes` is stricter than `address` at every version, and its leniency never existed
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the test vector's byte-string header declared 29 bytes for the 30-byte value its prose named
- **Deviation**: MUST-INHERIT — a reward account must be exactly consumed at every version, with none of `Addr`'s leniency
- **Direction**: CODE-STRICTER
- **Applies to**: every era
- **Behaviour**: the two rules are the same text — `address = bytes`, `reward_account = bytes` — and
  the decoders are not symmetric.
  - `address` has **three** leniency tiers driven by the protocol version: below PV 7 trailing bytes
    after the address are accepted and dropped; at PV 7..8 trailing bytes are rejected but malformed
    pointers are normalised; from PV 9 malformed pointers are rejected too (**CBOR-38**, **CBOR-39**).
  - `reward_account` has none of that. `decodeAccountAddressT` checks
    `header .&. 0b11101110 == 0b11100000` and then calls `ensureBufIsConsumed "AccountAddress"`
    **unconditionally**, at every version. A 29-byte reward account with one trailing byte fails in
    Shelley, where the same trailing byte on an `Addr` would have been silently cropped.
- **Naive-implementation trap**: one `parseAddress` used for both, with the version-gated leniency
  applied uniformly. That accepts padded reward accounts the network has never accepted — in
  `withdrawals` keys, pool `reward_account`s and `treasury_withdrawals_action` keys.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl:178`
    — `reward_account = bytes`; `:108` — `address = bytes`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:930-931,946-953`
    ```haskell
    headerIsAccountAddress :: Header -> Bool
    headerIsAccountAddress header = header .&. 0b11101110 == 0b11100000
    …
      unless (headerIsAccountAddress header) $
        fail $ "Invalid header for the account address: " <> show header
      …
      ensureBufIsConsumed "AccountAddress" buf
    ```
  - the version-gated `address` path:
    `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:461-469`
    and `:672-673` — `unless isLenient $ ensureBufIsConsumed "Addr" buf`
- **Consequence if wrong**: accepts what the network rejects.
- **Test vector**: a `withdrawals` key of `581ee0<28 bytes>00` — a 30-byte reward account with one
  trailing zero. (`58 1e` declares 30 bytes; `58 1d` would declare 29, which is a *valid* account
  address with the `00` left outside the CBOR item entirely.) CDDL: **valid** (`bytes`). Haskell,
  every version: **reject** (`"Left over bytes"`, cf. **BND-20**). Required verdict: **reject**. The
  same trailing byte on a Shelley (PV 2) output address must be **accepted** and cropped.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor`

---

### CDL-35: `bytes .size (0 .. 64)` means "total" in `metadatum` and "per chunk" in `plutus_data` — in the same file
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — total versus per-chunk decides whether a metadatum or a datum decodes
- **Direction**: CODE-STRICTER + CODE-LAXER
- **Applies to**: Allegra..Dijkstra for the metadatum bound (PV 3+); every Plutus-capable era for the
  plutus bound
- **Behaviour**: `conway.cddl` contains the same constraint twice with opposite meanings.
  - For a **metadatum**, an indefinite-length bytestring is decoded, **concatenated**, and the
    *concatenated* length is compared to 64. A chunked bytestring of two 40-byte chunks is rejected.
  - For **plutus data**, `bounded_bytes` is checked **per chunk** with no running total; the CDDL file
    admits this in a comment but the rule as written still says `bytes .size (0 .. 64)`. A chunked
    bytestring of ten thousand 64-byte chunks is a perfectly legal plutus `B` value, and the encoder
    itself produces exactly that shape for any leaf longer than 64 bytes (**CBOR-93**).
  Additionally the metadatum bound is gated on the *decoder version* (`dv > natVersion @2`), not on
  the era type — there is a single `Metadatum` decoder for all eras.
- **Naive-implementation trap**: one `boundedBytes(64)` helper shared between the metadata codec and
  the Plutus-data codec. It is wrong in both directions: it rejects almost every real datum (which
  exceed 64 bytes and are therefore chunked), and it accepts oversized metadata.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:818`
    — `/ bytes .size (0 .. 64)` (inside `metadatum`); `:360` — `bounded_bytes = bytes .size (0 .. 64)`
    with the admission at `:350-359`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:154-175`
    ```haskell
    decodeMetadatum = do
      dv <- getDecoderVersion
      let checkSizes = dv > natVersion @2
      …
        TypeBytesIndef -> do
          !ba <- unBA <$> decodeByteArrayIndefLen
          when (checkSizes && Prim.sizeofByteArray ba > 64) $
            decodeError "bytes .size (0..64): bytestring exceeds 64 bytes"
    ```
  - the per-chunk Plutus rule lives in `PlutusCore.Data`, in the `plutus-core` package, which is a
    cabal dependency and is **not vendored** in the pinned ledger tree
    (`/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/cardano-ledger-core.cabal:142-143`
    — `plutus-core,` / `plutus-ledger-api >=1.67`). Cite it by symbol, never by line: the relevant
    decoders are `decodeBoundedBytes` and `decodeBoundedBytesIndefLen`, whose per-chunk check reads
    `unless (BS.length b <= 64) $ fail "ByteString exceeds 64 bytes"`. **UNVERIFIED**: that exact
    text at the version the build resolves. It is byte-identical across plutus-core 1.0.0.0 and
    1.19.0.0, but the line numbers drift by +11 between just those two, and neither is the `>=1.67`
    the build actually resolves — which is why no `plutus-core` line is cited here, only the symbol.
    Settled by reading `decodeBoundedBytes` / `decodeBoundedBytesIndefLen` in `PlutusCore.Data` in
    the resolved tarball. The ledger side is reached through
    `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs`.
    The behaviour itself is already pinned independently by **CBOR-92** and **CBOR-93**, so the
    finding does not rest on the unverified text
- **Consequence if wrong**: both directions.
- **Test vector**: `5f 5828<40 bytes> 5828<40 bytes> ff` — an indefinite bytestring totalling 80
  bytes in two 40-byte chunks. As a `metadatum` at PV 3+: **reject**. As plutus `bounded_bytes`:
  **accept**. Identical CDDL text governs both.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/golden/tx.cbor`

---

### CDL-36: `{* metadatum => metadatum}` is an association list; `{* metadatum_label => metadatum}` is a real map — identical CDDL, opposite duplicate semantics
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the inner association list keeps duplicates and order, which the auxiliary-data hash depends on
- **Direction**: CDDL-SILENT
- **Applies to**: every era from Shelley on
- **Behaviour**: the two map-shaped rules inside auxiliary data are spelled the same way and behave
  differently.
  - The **outer** `metadata = {* metadatum_label => metadatum}` decodes into `Map Word64 Metadatum`.
    Below PV 9 duplicates are silently collapsed, last-key-wins, and the entry count shrinks; from
    PV 9 duplicates are rejected (**CBOR-04**).
  - The **inner** `Map` constructor of `metadatum` is `Map ![(Metadatum, Metadatum)]` — an
    association *list*. Duplicates are kept, insertion order is kept, and nothing is sorted, at every
    version. This is what makes `Metadatum`'s `Eq`/`Ord` order-sensitive (**CBOR-33**).
- **Naive-implementation trap**: modelling `metadatum`'s map case as a hash map or tree map. That
  silently drops duplicate keys and reorders, which changes the value's equality, changes its
  re-encoding, and therefore changes any recomputed `auxiliary_data_hash`. Symmetrically, modelling
  the outer `metadata` as a list makes you accept duplicate labels that Conway rejects.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:810`
    — `metadata = {* metadatum_label => metadatum}`; `:815` — `{* metadatum => metadatum}`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:60-66`
    ```haskell
    -- | A generic metadatum type.
    data Metadatum
      = Map ![(Metadatum, Metadatum)]
      | List ![Metadatum]
      | I !Integer
      | B !ByteArray
      | S !T.Text
    ```
  - the outer map's type:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/TxAuxData.hs:52-54`
    (`Map Word64 Metadatum`), routed through
    `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:805-813`
- **Consequence if wrong**: rejects what the network accepts, or accepts and then computes a
  different auxiliary-data hash.
- **Test vector**: a metadatum `a2 01 01 01 02` — `{1: 1, 1: 2}` **nested inside** a metadatum value.
  Required verdict: **accept**, and the decoded value must retain **both** pairs in that order. The
  same bytes used as the top-level `metadata` map must be **accepted** (collapsing to `{1: 2}`) at
  PV 2..8 and **rejected** from PV 9.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor`

---

### CDL-37: Dijkstra's auxiliary-data key 5 (PlutusV4) decodes and is then invisible to the ledger
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — key 5 must decode and the scripts must then be invisible to the ledger
- **Direction**: CDDL-SILENT
- **Applies to**: Dijkstra (PV 12)
- **Behaviour**: `dijkstra.cddl:914` lists `? 5 : [* plutus_v4_script]` inside `auxiliary_data_map`,
  and the decoder agrees: `auxDataField 5` exists and `guardPlutus PlutusV4` passes because PlutusV4's
  threshold is exactly `natVersion @12`. The scripts land in `atadrPlutusScripts`. But every consumer
  enumerates `[PlutusV1 .. eraMaxLanguage @era]`, and `eraMaxLanguage @DijkstraEra` is **`PlutusV3`**.
  So `getAlonzoTxAuxDataScripts` never returns them, `validateAlonzoTxAuxData` never sees them, and
  the `AlonzoTxAuxData` bidirectional pattern's *builder* would `error` on the very value the decoder
  just produced — the in-source comment at `TxAuxData.hs:201-203` asserts an invariant ("does not
  contain scripts with languages that are not supported in this era") that the decoder violates.
  Note the `script` path disagrees with the aux-data path: `mkPlutusScript @DijkstraEra` **does**
  accept `SPlutusV4`.
- **Naive-implementation trap**: either extreme. Rejecting key 5 (because "Dijkstra's max language is
  V3") rejects a transaction the node decodes; accepting it and *using* the script makes the Java node
  evaluate a script the Haskell node ignores. The faithful behaviour is: accept, store, and then drop
  it from the script set.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:907-916`
    — `auxiliary_data_map = #6.259({ … , ? 5 : [* plutus_v4_script] })`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:299`
    — `auxDataField 5 = fieldA (addPlutusScripts PlutusV4) (D (guardPlutus PlutusV4 >> decCBOR))`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:643-651`
    — `PlutusV4 -> natVersion @12`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:469`
    — `eraMaxLanguage = PlutusV3`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:197-208`
    ```haskell
    getAlonzoTxAuxDataScripts AlonzoTxAuxData {atadNativeScripts = timelocks, atadPlutusScripts = plutus} =
      mconcat $
        (NativeScript <$> timelocks)
          : [ …
            | lang <- [PlutusV1 .. eraMaxLanguage @era]
            , Just plutusScripts <- [Map.lookup lang plutus]
            ]
    ```
  - the pattern-synonym builder that would reject it:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:459-468`
  - Dijkstra reuses the Alonzo type verbatim:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxAuxData.hs:24-30`
- **Consequence if wrong**: both directions, depending on which extreme you pick.
- **Test vector**: `d90103a10581 4100` — `#6.259({5: [h'00']})` at PV 12. Required verdict:
  **accept**; the resulting `TxAuxData`'s script set must be **empty**, and the auxiliary-data hash
  must be taken over the received bytes including key 5.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/golden/tx.cbor`

---

### CDL-38: The two `transaction_output` forms are not interchangeable — the CDDL comment saying so is wrong
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-07
- **Deviation**: MUST-INHERIT — the shape is lossy on re-encode, and the received span sets the min-UTxO cost
- **Direction**: CDDL-SILENT
- **Applies to**: Babbage..Dijkstra (PV 7..12)
- **Behaviour**: `babbage.cddl:91-92` states in as many words that "Both of the Alonzo and Babbage
  style TxOut formats are equally valid and can be used interchangeably". They are not, in two
  measurable ways.
  1. **Re-encoding is lossy in one direction.** `mkTxOut` throws away the wire shape: with no
     reference script and no inline datum, a Babbage-form map becomes `TxOutCompact` or
     `TxOutCompactDH`, whose encoders emit the **Alonzo list form** (`encodeListLen 2` / `3`). So
     `{0: addr, 1: val}` decodes and re-encodes as `[addr, val]`. Only an inline datum or a reference
     script keeps the map shape (**CBOR-80**).
  2. **They cost different amounts of ada.** The transaction body stores outputs as `Sized`, and
     `decodeSized` records `end - start` of the **received** byte span, which
     `babbageMinUTxOValue` multiplies by `coinsPerUTxOByte`. The map form is longer, so the identical
     logical output requires more ada in map form than in list form (**CBOR-27**).
- **Naive-implementation trap**: normalising outputs to one shape on parse and re-deriving everything
  from the normalised form. That changes the transaction id on any re-encode and under-charges
  min-UTxO for map-form outputs. `Sized.hs`'s own comment warns that
  `sizedSize (mkSized a) === sizedSize (unsafeDeserialize (serialize a))` does **not** hold.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/cddl/data/babbage.cddl:91-93`
    ```cddl
    ; Both of the Alonzo and Babbage style TxOut formats are equally valid
    ; and can be used interchangeably.
    transaction_output = alonzo_transaction_output/ babbage_transaction_output
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:455-460`
    ```haskell
       in case rs of
            SNothing -> case d of
              NoDatum -> TxOutCompact' cAddr cVal
              DatumHash dh -> TxOutCompactDH' cAddr cVal dh
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:505-510`
    — `TxOutCompactDH addr cv dh -> encodeListLen 3 <> …` / `TxOutCompact addr cv -> encodeListLen 2 <> …`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Sized.hs:52-68`
    ```haskell
    -- > sizedSize (mkSized a) === sizedSize (unsafeDeserialize (serialize a) :: a)
    …
    decodeSized decoder = do
      Annotated v (ByteSpan start end) <- annotatedDecoder decoder
      pure $! Sized v $! end - start
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:674-677`
    — `babbageMinUTxOValue pp sizedTxOut = Coin $ fromIntegral (constantOverhead + sizedSize sizedTxOut) * …`
- **Consequence if wrong**: both — a wrong transaction id on the construction path and a wrong
  min-UTxO verdict on the validation path.
- **Test vector**: `a2005839<addr>011a000f4240` (`{0: addr, 1: 1000000}`) as a Babbage output.
  Required verdict: **accept**; `sizedSize` must be the length of those bytes; re-encoding the decoded
  output must produce `82 5839<addr> 1a000f4240` — the two-element array — not the map.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/golden/tx.cbor`

---

### CDL-39: The `DecShareCBOR` path accepts a `MemPack` bytestring form that appears in no CDDL rule, and silently downgrades the address decoder
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-07 — the lenient-address downgrade is Babbage-only; Alonzo mirrors the MemPack peek alone
- **Deviation**: MAY-HARDEN — nothing on the block or transaction path decodes through it; the MemPack form appears only when reading a Haskell-written snapshot, and Bean's state layout is its own
- **Direction**: CODE-LAXER
- **Applies to**: Alonzo..Dijkstra for `TxOut`; every era for `TxIn`. Ledger-state and
  node-to-client paths only — not the transaction path.
- **Behaviour**: `transaction_input` and `transaction_output` have exactly one and two CDDL shapes
  respectively, all CBOR. Their `DecShareCBOR` instances — the ones used when reading a UTxO set back
  from a ledger-state snapshot or a node-to-client query — peek at the token type and, on a
  **bytestring**, switch to `decodeMemPack`, an entirely different, non-CBOR packed encoding that no
  `.cddl` file mentions. The **Babbage** `TxOut` variant additionally passes
  `fromCborBackwardsBothAddr` unconditionally, i.e. the *lenient* address decoder, so an address with
  trailing garbage that CDL-34/**CBOR-38** rejects inside a Babbage transaction is accepted when the
  same output is read back from state. The **Alonzo** variant mirrors only the MemPack peek: its
  non-bytestring branch is plain `decCBOR`, which uses the version-gated `fromCborBothAddr`
  (`.../Alonzo/TxOut.hs:390,404,408,415-422`), identical to the wire path. Conway and Dijkstra reuse
  `BabbageTxOut`, so the address downgrade applies from Babbage on, not from Alonzo.
- **Naive-implementation trap**: reusing one `TxOut` parser for the wire and for state. It widens the
  accepted address language on the state path and, in the other direction, an implementation that only
  handles the CBOR shapes cannot read a snapshot the node wrote.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:132` —
    `transaction_input = [transaction_id : transaction_id, index : uint .size 2]`;
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/cddl/data/babbage.cddl:93`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/TxIn.hs:133-138`
    ```haskell
    instance DecShareCBOR TxIn where
      decShareCBOR _ =
        peekTokenType >>= \case
          TypeBytes -> decodeMemPack
          TypeBytesIndef -> decodeMemPack
          _ -> decCBOR
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:525-530`
    ```haskell
      decShareCBOR credsInterns = do
        txOut <-
          peekTokenType >>= \case
            TypeBytes -> decodeMemPack
            TypeBytesIndef -> decodeMemPack
            _ -> decodeBabbageTxOut fromCborBackwardsBothAddr
    ```
  - the Alonzo variant, which mirrors the peek but **not** the leniency:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxOut.hs:390-422`
    — its fallback is plain `decCBOR`, whose `DecCBOR (AlonzoTxOut era)` instance uses
    `fromCborBothAddr` (`:390,404,408`)
- **Consequence if wrong**: cannot read what the node wrote, and accepts on the state path what it
  must reject on the wire path.
- **Test vector**: a `TxIn` encoded as a MemPack bytestring (32-byte txid ++ little-endian `Word16`
  index, wrapped as a CBOR bytestring). Required verdict: **accept via `DecShareCBOR`, reject via
  `DecCBOR`** — the transaction-body inputs field uses the latter.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-api/golden/conway/cbor/`
  (`queryUTxO`-shaped results)

---

### CDL-40: `plutus_data` has no total-size and no nesting-depth bound anywhere — a decoder written from the grammar is a stack-overflow surface
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-07 — the nesting arithmetic and the test vector were inconsistent with `maxTxSize`
- **Deviation**: MUST-INHERIT — every depth a legal transaction can encode must decode, so any guard Bean adds has to sit above the size-derived ceiling
- **Direction**: CDDL-SILENT
- **Applies to**: Alonzo..Dijkstra, every `plutus_data` occurrence — witness-set datums, inline
  datums, redeemer data, `required_top_level_guards` values
- **Behaviour**: `plutus_data` is defined recursively with no depth bound, and `bounded_bytes` bounds
  only a single chunk (CDL-35). The Plutus `Data` decoder recurses with no depth counter and no
  accumulated-size counter; the only limits in practice are the enclosing `data`/witness bytestring
  and the `maxTxSize` protocol parameter. The constructor tag ranges *do* match the CDDL exactly
  (`102`, `121..127`, `1280..1400`), and the `#6.102` index is a `Word64` matching CDDL `uint`, so
  there is nothing to fix in the tag list — the gap is purely that a resource bound an implementer
  must impose is invisible in the grammar.
- **Naive-implementation trap**: a recursive-descent `Data` parser with no explicit depth guard.
  A legal-per-CDDL, legal-per-Plutus input of 16 kB consisting of nested one-element arrays
  overflows the stack. The guard must be added without changing the accepted language — a depth cap
  that rejects real datums is a consensus bug in the other direction.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:208-213`
    ```cddl
    plutus_data =
      constr<plutus_data>
      / {* plutus_data => plutus_data}
      / [* plutus_data]
      / big_int
      / bounded_bytes
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/conway/impl/cddl/data/conway.cddl:350-360`
    — the file's own admission that `bounded_bytes` "does not have this limit"
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:220-223`
    — `bs <- decodeNestedCborBytes; either fail pure $! makeBinaryData (toShort bs)`. The ledger
    imposes no depth or total-size bound of its own anywhere on this path; the recursion itself is in
    `PlutusCore.Data` (`decodeList`, `decodeMap`, `decodeConstr`), which the pinned tree does not
    vendor. ⚠ **UNVERIFIED**: *whether `plutus-core` carries a depth counter of its own. The package
    is a cabal dependency (`plutus-ledger-api >=1.67`, `.../cardano-ledger-core.cabal:143`) and is
    not present in the pinned tree, so no line of it is cited here; the two checkouts on this machine
    are 1.0.0.0 and 1.19.0.0, both older than the resolved version, and neither has one. Settled by
    reading `PlutusCore.Data` in the tarball the build actually resolves. Note that **BND-25**
    establishes the absence for cborg and for the ledger, not for `plutus-core`'s `Data` decoder, so
    it does not close this gap. The finding's substance — the CDDL states no bound and the ledger
    adds none — does not depend on it.*
  - the only structural bound in the ledger is the enclosing `Data` memoization —
    `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:111`
    — `newtype Data era = MkData (MemoBytes (PlutusData era))`
- **Consequence if wrong**: a denial-of-service on a legal input, or — if the guard is set too low —
  rejecting what the network accepts.
- **Test vector**: two forms, both wrapped in a `#6.24` datum. **Indefinite**: `9f` × N ++ `00` ++
  `ff` × N costs 2 bytes per level, so `maxTxSize` = 16 384 admits N ≈ 8 190 (cf. **BND-25**).
  **Definite** one-element arrays: `81` × N ++ `00` costs 1 byte per level, so N ≈ 16 380. Required
  verdict for both: **accept**, without exhausting the stack. Use N = 1 000 and N at the size ceiling
  as a regression pair — an implementation that accepts the first and throws `StackOverflowError` on
  the second is non-conformant.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/golden/translations.cbor`

---

### CDL-41: Dijkstra's `guards` in key-hash form is normalised to credentials on decode and re-encodes as a different byte string
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT — the two wire shapes collapse to one in-memory type, and only the
  credential shape survives a re-encode
- **Direction**: CDDL-SILENT
- **Applies to**: Dijkstra (PV 12), transaction-body key 14, both `TxBody TopTx` and `TxBody SubTx`
- **Behaviour**: `dijkstra.cddl:643` offers key 14 two shapes — `nonempty_set<addr_keyhash>`, whose
  elements are bare 28-byte strings, and `nonempty_oset<credential>`, whose elements are 2-element
  arrays. The decoder collapses **both** into one in-memory type, `OSet (Credential Guard)`,
  wrapping the key-hash form in `KeyHashObj`. The encoder has only that one type to work from: it is
  `Omit null (Key 14 (To dtbrGuards))` over `EncCBOR (OSet a)`, which emits **tag 258 followed by a
  credential array per element**. So `14: [h'<28 bytes>']` decodes without complaint and re-encodes
  as `14: d9 0102 81 82 00 h'<28 bytes>'` — different bytes, a different `TxBody` hash, a different
  transaction id. A received transaction keeps its original bytes (the body is a `MemoBytes`), so
  the node itself never notices; the divergence appears the moment anything re-serialises the
  decoded value. This is the same class of trap as **CDL-13** (the `nil` `bls_key` slot) and
  **CDL-38** (the two `transaction_output` shapes). **CDL-06** covers the *emptiness* of key 14 and
  **CDL-10** notes "the credential form of `guards`", but neither states the normalisation;
  **BND-33** records that the first element fixes the element type without recording the re-encode
  asymmetry.
- **Naive-implementation trap**: keeping the received shape — a `Set<KeyHash>` for the key-hash form
  and a `Set<Credential>` for the credential form — and re-emitting whichever arrived. That
  round-trips, which is precisely why it looks right, and then produces a different transaction id
  from the Haskell node for any transaction built with key-hash guards. The faithful model is: one
  `OSet<Credential>`, key hashes lifted to `KeyHashObj` on decode, and **always** the credential
  shape with tag 258 on encode.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:641,643`
    ```cddl
    nonempty_set<a0> = #6.258([+ a0])/ [+ a0]
    guards = nonempty_set<addr_keyhash>/ nonempty_oset<credential>
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:1422-1438`
    ```haskell
    decodeGuards :: Decoder s (OSet (Credential Guard))
    …
            Just True -> decCBOR
            Just False -> KeyHashObj <$> decCBOR
      decodeOSet decodeElement
    ```
  - the encoder, which has only the credential shape:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:497`
    — `!> Omit null (Key 14 (To dtbrGuards))`
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-data/src/Data/OSet/Strict.hs:112-113`
    — `encCBOR (OSet seq _set) = encodeTag setTag <> encodeStrictSeq encCBOR seq` (`setTag` = 258;
    `encodeStrictSeq` → `variableListLenEncoding`, definite below 24 elements)
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:322-325`
    ```haskell
    instance EncCBOR (Credential kr) where
      encCBOR = \case
        KeyHashObj kh -> encodeListLen 2 <> encCBOR (0 :: Word8) <> encCBOR kh
    ```
  - the body is memoized over the received bytes, which is why the node does not observe this:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:979`
    — `newtype TxBody l DijkstraEra = MkDijkstraTxBody (MemoBytes (DijkstraTxBodyRaw l DijkstraEra))`
- **Consequence if wrong**: a different transaction id on the construction path — the transaction is
  signed over one byte string and submitted as another.
- **Test vector**: a Dijkstra transaction body with
  `14: 81 581c00000000000000000000000000000000000000000000000000000000` (a one-element list holding a
  bare 28-byte key hash). Required verdict: **accept**, `guards = [KeyHashObj <28 zero bytes>]`, and
  re-encoding the decoded body must produce
  `14: d90102 81 82 00 581c0000…0000` — tag 258, a one-element list, a 2-element credential array.
  The key-hash shape must **never** be emitted.
- **Existing golden data**: NONE

---

### CDL-42: `bootstrap_witness`'s `chain_code` is length-checked by protocol version, and only Dijkstra's grammar carries the bound
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT — the 32-byte rule fires at PV 12 and at no earlier version, so
  historical bootstrap witnesses with a differently sized chain code must still decode
- **Direction**: CDDL-SILENT
- **Applies to**: Shelley..Dijkstra (PV 2..12), every `bootstrap_witness` (witness-set key 2)
- **Behaviour**: there is **one** `DecCBOR ChainCode` instance for every era, and it is gated on the
  *decoder version*: below PV 12 the chain code is an unbounded byte string, and from PV 12 it must
  be exactly 32 bytes. The grammars are indexed by era instead. Six of the seven write
  `chain_code : bytes` with no `.size` — `shelley.cddl:291`, `allegra:312`, `mary:322`,
  `alonzo:423`, `babbage:606`, `conway:778` — and only `dijkstra.cddl:863` writes
  `chain_code : bytes .size 32`. Because no era spans the PV-12 pivot, the two indexings happen to
  give the same answer in every era, and the grammar looks right. That coincidence is load-bearing
  and undocumented: the rule the decoder actually applies is a version rule, and CDDL has no way to
  say so. Note this is *not* a CODE-STRICTER case — grammar and decoder agree era by era — which is
  exactly what makes it easy to mis-generalise. Covered from the decoder side by **BND-45**.
- **Naive-implementation trap**: writing one `BootstrapWitness` parser and picking one grammar to
  build it from. Take `dijkstra.cddl` and you enforce 32 bytes everywhere, rejecting historical
  Shelley..Conway bootstrap witnesses the network accepted; take `conway.cddl` and you enforce
  nothing anywhere, accepting a Dijkstra witness the node rejects. The rule must be keyed on the
  protocol version, not on the era's grammar file.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/cddl/data/shelley.cddl:288-293`
    ```cddl
    bootstrap_witness =
      [ public_key : vkey
      , signature  : signature
      , chain_code : bytes
      , attributes : bytes
      ]
    ```
    identically at `conway.cddl:775-780`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:863`
    — `, chain_code : bytes .size 32` — the only grammar that carries the bound
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:79-85`
    ```haskell
    instance DecCBOR ChainCode where
      decCBOR = do
        chainCode <- decCBOR
        whenDecoderVersionAtLeast (natVersion @12) $ do
          unless (BA.sizeofByteArray chainCode == 32) $
            fail "ChainCode is expected to be 32 bytes in size"
    ```
- **Consequence if wrong**: rejects what the network accepts (if the bound is applied before PV 12),
  or accepts what it rejects (if it is never applied).
- **Test vector**: a `bootstrap_witness` whose `chain_code` is `41 00` (a 1-byte string). Required
  verdict: **accept at PV 2..11, reject at PV 12** (`"ChainCode is expected to be 32 bytes in
  size"`). A 32-byte chain code must be accepted at every version. `conway.cddl:778`: **valid** in
  both cases; `dijkstra.cddl:863`: **invalid** for the 1-byte form.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/shelley/impl/golden/tx.cbor`

---

### CDL-43: Dijkstra's `guards` fixes its element type from the first element and forces every later element through it
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT — a mixed `guards` list must be rejected, and which element fails
  depends on the first element's token type
- **Direction**: CDDL-SILENT
- **Applies to**: Dijkstra (PV 12), transaction-body key 14
- **Behaviour**: `decodeGuards` does not decide per element. It peeks at the **first** element's
  token type, stores the verdict in an `STRef`, and every subsequent element is decoded through that
  one branch: a list token means "these are credentials", anything else means "these are bare key
  hashes". So a mixed list fails, but *where* it fails and *what* the error says depend entirely on
  which shape came first. `[h'<28>', [0, h'<28>']]` fails on element 2 trying to read an array as a
  key hash; `[[0, h'<28>'], h'<28>']` fails on element 2 trying to read a byte string as a
  credential. The CDDL's `nonempty_set<addr_keyhash> / nonempty_oset<credential>` alternation is
  between two *whole-list* types, so it also rejects mixed lists — the accept/reject verdict happens
  to agree. What does not agree is any implementation that treats the alternation as a per-element
  union. **BND-33** has this behaviour; **CDL-06** (emptiness) and **CDL-41** (normalisation) cover
  the same field on other axes.
- **Naive-implementation trap**: implementing the element decoder as "try credential, else try key
  hash" per element. That accepts mixed lists the node rejects — and it is the natural reading of
  `A / B` if you apply the alternation inside the list rather than to the list as a whole.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/cddl/data/dijkstra.cddl:643`
    — `guards = nonempty_set<addr_keyhash>/ nonempty_oset<credential>` (alternation between two
    complete list types, not between element types)
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:1418-1438`
    ```haskell
    -- | Decoder for decoding guards in a backwards-compatible manner. It peeks at
    -- the first element and if it's a credential, it decodes the rest of the
    -- elements as credentials. If the first element is a plain keyhash, it will
    -- decode rest of the elements as keyhashes.
    decodeGuards = do
      elementsAreCredentials <- liftST $ newSTRef Nothing
      let
        decodeElement =
          liftST (readSTRef elementsAreCredentials) >>= \case
            Nothing -> do
              tokenType <- peekTokenType
              liftST . writeSTRef elementsAreCredentials . Just $ case tokenType of
                TypeListLen -> True
                TypeListLen64 -> True
                TypeListLenIndef -> True
                _ -> False
              decodeElement
            Just True -> decCBOR
            Just False -> KeyHashObj <$> decCBOR
      decodeOSet decodeElement
    ```
- **Consequence if wrong**: accepts what the network rejects — a `guards` list mixing bare key hashes
  and credential arrays.
- **Test vector**: key 14 as
  `82 581c00…00 82 00 581c11…11` — a two-element list whose first element is a bare key hash and
  whose second is a credential array. Required verdict: **reject**. The mirror,
  `82 82 00 581c00…00 581c11…11`, must also be **rejected**. Both are CDDL-invalid too, so an
  implementation that gets this right for the wrong reason is still conformant; one that retries per
  element is not.
- **Existing golden data**: NONE

---

### CDL-44: Inside one Byron block, the `TxAux` pair is definite-length while the list holding it is indefinite-length
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-07, added from review gap analysis
- **Deviation**: MUST-INHERIT — the framing alternates by nesting level and the indefinite markers
  are inside the hashed bytes
- **Direction**: CDDL-SILENT
- **Applies to**: Byron (PV 0..1), the block body's `txPayload`
- **Behaviour**: `byron.cddl:197` renders the transaction payload as `[* [tx, [* twit]]]` — three
  nested `[…]` with nothing to distinguish them. All three are framed differently. The **outer**
  list is `[ATxAux ByteSpan]`, decoded by `decodeList`, which at `byronProtVer = 1` takes the
  `decodeListWith` branch and starts with `decodeListLenIndef` — **indefinite only**. The **pair**
  is a `TxAux`, decoded with `enforceSize "TxAux" 2` → `decodeListLen` — **definite only**, at every
  version. The **inner** witness list is `Vector TxInWitness` → `decodeVector` → `decodeListLen` —
  **definite only** as well (**CDL-29**). So one CDDL production nests indefinite inside definite
  inside indefinite, and none of that is expressible. The indefinite markers are not merely framing
  either: `recoverHashedBytes` hard-codes the `\159` and `\255` bytes into the witness hash
  pre-image, calling them "an implementation artifact". **CDL-29** gives the per-container map for
  `[+ txin]`, `[+ txout]`, `txPayload`, `dlgPayload`, `votes` and the witness vector; the `TxAux`
  pair sitting between two of them is the level it does not cover.
- **Naive-implementation trap**: choosing a framing per *rule* rather than per *container*. Reading
  `[* [tx, [* twit]]]` and applying one convention throughout fails on the first block, whichever
  convention you pick — and the failure is at a list header, so the error points at the wrong
  nesting level.
- **Evidence**:
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/cddl-spec/byron.cddl:197`
    — `blockbody = [ "txPayload" : [* [tx, [* twit]]]`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/UTxO/TxPayload.hs:70-71`
    — `instance DecCBOR (ATxPayload ByteSpan) where decCBOR = ATxPayload <$> decCBOR` over
    `[ATxAux ByteSpan]`, i.e. `decodeList` — indefinite-only at `byronProtVer`
  - `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/UTxO/TxAux.hs:108-115`
    ```haskell
    instance DecCBOR (ATxAux ByteSpan) where
      decCBOR = do
        Annotated (tx, witness) byteSpan <- annotatedDecoder $ do
          enforceSize "TxAux" 2
    ```
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:1353-1354`
    — `enforceSize lbl requestedSize = decodeListLen >>= matchSize lbl requestedSize` (definite only)
  - the indefinite markers are inside the hash pre-image:
    `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/UTxO/TxPayload.hs:82-90`
    ```haskell
    recoverHashedBytes (ATxPayload auxs) =
      let aWitnesses = aTaWitness <$> auxs
          prefix = "\159" :: ByteString
          suffix = "\255" :: ByteString
    ```
- **Consequence if wrong**: rejects what the network accepts, for every Byron block that carries a
  transaction — and, if the framing bytes are dropped from the pre-image, a wrong witness hash.
- **Test vector**: a `txPayload` written as `9f 82 <tx> <witnesses> ff` must be **accepted**. The
  same payload with the outer list definite (`81 82 <tx> <witnesses>`) must be **rejected**, and so
  must the same payload with the `TxAux` pair indefinite (`9f 9f <tx> <witnesses> ff ff`).
  `byron.cddl:197`: **valid** in all three cases.
- **Existing golden data**: `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/block/`
  and `/Users/angerman/Projects/iohk/cardano-ledger/eras/byron/ledger/impl/golden/cbor/utxo/`

---

## Summary

### By direction

| Direction | Count | Ids |
|---|---|---|
| **CODE-LAXER** — the decoder accepts what the CDDL forbids | 10 | CDL-01, CDL-02, CDL-03, CDL-04, CDL-05, CDL-06, CDL-07, CDL-14, CDL-16, CDL-39 |
| **CODE-STRICTER** — the decoder rejects what the CDDL allows | 10 | CDL-08, CDL-09, CDL-17, CDL-21, CDL-22, CDL-23, CDL-24, CDL-25, CDL-33, CDL-34 |
| **CDDL-SILENT** — a decoder rule the grammar cannot express | 18 | CDL-10, CDL-11, CDL-12, CDL-13, CDL-18, CDL-19, CDL-20, CDL-29, CDL-30, CDL-32, CDL-36, CDL-37, CDL-38, CDL-40, CDL-41, CDL-42, CDL-43, CDL-44 |
| **Both directions in one rule** | 6 | CDL-15, CDL-26, CDL-27, CDL-28, CDL-31, CDL-35 |
| **Total** | **44** | |

`CDL-27` and `CDL-28` moved into the two-directional row on review: `CDL-27`'s definite-length
requirement is a CODE-STRICTER mirror of its any-tag leniency, and `CDL-28`'s two grammar errors are
each wrong in both directions at once — CDDL can express those rules perfectly well, so
`CDDL-SILENT` never fitted.

### By era

| Era | PV | Ids |
|---|---|---|
| Byron | 0–1 | CDL-20, CDL-21, CDL-22, CDL-23, CDL-24, CDL-25, CDL-26, CDL-27, CDL-28, CDL-29, CDL-30, CDL-31, **CDL-44** |
| Shelley | 2 | CDL-01, CDL-02, CDL-04, CDL-07, CDL-08, CDL-11, CDL-19, CDL-33, CDL-34, CDL-36, **CDL-42** |
| Allegra | 3 | CDL-01, **CDL-03**, CDL-04, CDL-07, CDL-08, CDL-11, CDL-19, CDL-33, CDL-34, CDL-35, CDL-36, CDL-42 |
| Mary | 4 | CDL-01, CDL-04, **CDL-05**, CDL-07, CDL-08, CDL-09, CDL-11, CDL-19, CDL-33, CDL-34, CDL-35, CDL-36, CDL-42 |
| Alonzo | 5–6 | CDL-01, CDL-04, CDL-05, CDL-07, CDL-08, CDL-09, CDL-11, **CDL-14**, CDL-15, **CDL-18**, CDL-19, CDL-33, CDL-34, CDL-35, CDL-36, CDL-39, CDL-40, CDL-42 |
| Babbage | 7–8 | CDL-01, CDL-04, CDL-05, CDL-07, CDL-08, CDL-09, CDL-11, **CDL-12**, CDL-15, CDL-18, CDL-19, CDL-33, CDL-34, CDL-35, CDL-36, **CDL-38**, CDL-39, CDL-40, CDL-42 |
| Conway | 9–11 | CDL-01, CDL-04, CDL-08, CDL-09, **CDL-10**, CDL-11, CDL-12, CDL-15, **CDL-16**, CDL-19, **CDL-32**, CDL-33, CDL-34, CDL-35, CDL-36, CDL-38, CDL-39, CDL-40, CDL-42 |
| Dijkstra | 12 | **CDL-06**, CDL-08, CDL-09, CDL-10, CDL-12, **CDL-13**, CDL-15, **CDL-17**, CDL-19, CDL-32, CDL-33, CDL-34, CDL-35, CDL-36, **CDL-37**, CDL-38, CDL-39, CDL-40, **CDL-41**, CDL-42, **CDL-43** |

Bold marks a finding that first appears (or only exists) in that era.

### By severity

| Severity | Count | Ids |
|---|---|---|
| CONSENSUS-CRITICAL | 13 | CDL-02, CDL-04, CDL-05, CDL-10, CDL-18, CDL-21, CDL-22, CDL-25, CDL-29, CDL-33, CDL-38, CDL-41, CDL-44 |
| VALIDITY | 23 | CDL-01, CDL-03, CDL-06, CDL-07, CDL-09, CDL-11, CDL-14, CDL-15, CDL-16, CDL-23, CDL-24, CDL-26, CDL-27, CDL-30, CDL-31, CDL-32, CDL-34, CDL-35, CDL-36, CDL-37, CDL-40, CDL-42, CDL-43 |
| INTEROP | 8 | CDL-08, CDL-12, CDL-13, CDL-17, CDL-19, CDL-20, CDL-28, CDL-39 |

### How much of the CDDL can a reimplementer trust?

Structurally, a great deal; semantically, much less than it looks.

The **field numbering, the key sets, the array arities, the sum-constructor tags and the integer
widths are reliable.** Across seven eras and roughly two hundred rules, only three of those matched
badly: Shelley's `int32` threshold (CDL-02), Allegra's missing key 9 (CDL-03) and Alonzo's
single-valued `language` (CDL-14). Every `uint .size N` in `protocol_param_update` maps exactly onto
the Haskell width; every `redeemer_tag`, `voter`, `drep`, `certificate` and `gov_action` tag list is
exactly what the decoder branches on; the Babbage `transaction_output` map's required keys, unknown-key
rejection and duplicate-key rejection are all as written; the Praos and Leios header arities are right;
the Plutus constructor-tag ranges are right. If you build your field tables and your sum dispatch from
the CDDL, you will be right almost everywhere.

What you cannot get from the CDDL at all is **anything that varies with the protocol version inside a
single era's grammar, and anything about identity**. The grammar is indexed by era; the decoders are
indexed by version, and the two only coincide because no era currently spans a pivot. That coincidence
is load-bearing and undocumented — `Url`/`DnsName` at 64 versus 128 bytes, the rational components at
signed-arbitrary-precision versus `Word64`, `MultiAsset` pruning versus rejection, cost-model lengths,
duplicate handling in four different flavours. Every one of those is written into the CDDL as if it
were an era property. Change a single `ProtVerHigh` and half of the seven files become wrong.

The **numeric ranges are the weakest part.** `uint` and `int` are used as "an integer" throughout, and
in five places the decoder is narrower (Byron's `Lovelace`, `LovelacePortion` and `TxIn` index;
Dijkstra's `positive_interval` epsilon; `MultiAsset`'s compact bound) and in four places wider
(Shelley's `int32`, the rational components, `delta_coin`, the header's protocol version). None of
these is discoverable from the grammar. Two ranges that look like narrowings are **exact matches**
and were removed from this list on review: `asset_name = bytes .size (0 .. 32)` (`conway.cddl:52`,
and identically `mary:133`, `alonzo:143`, `babbage:150`, `dijkstra:208`) against
`instance DecCBOR AssetName` (`.../Mary/Value.hs:126-135`), which accepts 0..32 and rejects above;
and `ex_units = [mem : 0 .. max_int64, steps : 0 .. max_int64]` (`alonzo:311`, `babbage:518`,
`conway:714`, `dijkstra:755`) against `decNat` (`.../Plutus/ExUnits.hs:217-226`), which is
`decCBOR :: Word64` followed by `when (x > maxBound :: Int64)` — the same language, and **BND-28**'s
reading too. The narrowings that are *not* numeric are the full-consumption rules: `reward_account`
(CDL-34) and the `Datum` / `AccountAddress` paths reject trailing bytes the `bytes` rule admits.

**Ordering, duplicates, byte preservation and canonical form are entirely absent, by construction** —
and the ledger depends on all four. The single most dangerous instance is CDL-10: `nonempty_oset`,
`nonempty_set` and `nonempty_list` are three rule names with one identical body, standing for
order-preserving-and-semantic, order-discarding-and-re-sorted, and order-discarding-with-a-different-
duplicate-pivot. A validator sees no difference; a node that gets it wrong applies certificates in the
wrong order and computes a different ledger state while cheerfully accepting the block.

The **comments are not specification and several of them are false**: the address header table lists
patterns the decoder rejects (CDL-33), Alonzo's key 17 is labelled per-byte when it is per-word
(CDL-18), Conway states 223 Plutus-V3 cost-model parameters where the code uses 251 (CDL-15), and
Babbage asserts the two `transaction_output` forms are interchangeable when they are not (CDL-38).
Treat every `;` line as a hint to go and check, never as a rule.

**Byron is a special case: `byron.cddl` should not be used at all.** It does not parse, it has no test
wiring, four of its rules are dead, one whole wire format is missing, two rules have the wrong shape,
and three of its alternative branches describe formats no decoder implements — in the direction that
makes a node *accept* what the network rejects. Build the Byron codec from the 100 golden files and
the decoders.

Finally, the **test wiring tells you where to be careful.** For Allegra, Mary, Alonzo and Babbage there
is no property anywhere asserting that the decoder rejects CDDL-invalid input, and none asserting that
the encoder's output is CDDL-valid; only "a CDDL-generated term decodes" runs. Unsurprisingly, four of
the five most severe findings in this file (CDL-03, CDL-05, CDL-14, CDL-18) live in exactly those four
eras. Conway and Dijkstra have the full property set, but Conway ships with six `xdescribe`d blocks —
the maintainers' own list of known disagreements, in both directions, on `transaction_body`,
`transaction`, `protocol_param_update`, `proposal_procedure`, `gov_action` and `datum_option`.

A practical rule: **derive your structure from the CDDL, derive your predicates from the decoders, and
never derive a hash from anything you re-encoded.**
