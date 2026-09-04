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
| Shelley (`eras/shelley/impl/test/Test/Cardano/Ledger/Shelley/Binary/CddlSpec.hs`) | yes | only `Addr`, `BootstrapWitness` | yes, but **5 blocks `xdescribe`d** | no (`noTwiddle`) |
| Allegra (`eras/allegra/impl/test/.../CddlSpec.hs:17-24`) | yes | **none** | **none** | no |
| Mary (`eras/mary/impl/test/.../CddlSpec.hs:17-28`) | yes | **none** | **none** | no |
| Alonzo (`eras/alonzo/impl/test/.../CddlSpec.hs:27-53`) | yes | **none** | **none** | no |
| Babbage (`eras/babbage/impl/test/.../CddlSpec.hs:43-79`) | yes | only `block` | **none** | no |
| Conway (`eras/conway/impl/test/.../CddlSpec.hs:57-155`) | yes | yes | yes, but **6 blocks `xdescribe`d** | no |
| Dijkstra (`eras/dijkstra/impl/test/.../CddlSpec.hs:72-114`) | yes | yes | yes | **yes** |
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
  `"fix protocol_param_update"` and `"fix txbody"` (Conway).
- `noTwiddle` is applied in every era except Dijkstra, so generated terms use canonical framing only.
- Byron's `byron.cddl` is hand-written, has no generator, no validator wiring, and **does not even parse**:
  `encoded-cbor` (referenced at `byron.cddl:60,70,129`) and `bigint` (`:128,132-136`) are never defined.

---

### CDL-01: The block header's protocol version is bounded by `Version` (0..13), not by the era's `major_protocol_version`
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
    with `MultiSigMOf !Int` (`Scripts.hs:257-263` via the `RequireMOf` pattern, `:247-251`)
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
  - `/Users/angerman/Projects/iohk/cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:694-716`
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
- **Direction**: CODE-STRICTER before PV 9; CDDL-SILENT/WRONG from PV 9
- **Applies to**: Alonzo..Dijkstra, `protocol_param_update` key 18
- **Behaviour**: three separate disagreements sit on this one rule.
  1. **Before PV 9** (`decodeCostModelLegacy`) the list length must equal `costModelInitParamCount`
     **exactly** — 166 for V1, 175 for V2 — and a shorter *or longer* list is a hard
     `DeserialiseFailure`. `alonzo.cddl`'s `[166*166 int64]` and `babbage.cddl`'s
     `{? 0 : [166*166 int64], ? 1 : [175*175 int64]}` describe this correctly, and both directions of
     the check are exercised at
     `/Users/angerman/Projects/iohk/cardano-ledger/eras/alonzo/impl/testlib/Test/Cardano/Ledger/Alonzo/Binary/CostModelsSpec.hs:76-80`.
  2. **From PV 9** (`decodeCostModelsLenient`) there is **no length check at all**. Not "extra
     entries ignored" — a list of length **zero** for a known language decodes and lands in
     `costModelsValid`. The in-tree spec asserts exactly this (`count <- choose (0, validCount - 1)`
     then `cmRes \`shouldSatisfy\` not . null . costModelsValid`).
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
- **Direction**: CODE-LAXER (semantic, not shape)
- **Applies to**: Conway (PV 9..11)
- **Behaviour**: `conway.cddl` declares `language = 0 .. 2` and writes the cost-model map as
  `{? 0 : …, ? 1 : …, ? 2 : …, * 3 .. 255 => [* int64]}`, i.e. key 3 is an *unknown* language whose
  payload is carried opaquely. The `Language` enum in the code already contains `PlutusV4`, so
  `mkLanguageEnum 3 = Just PlutusV4`, and `mkCostModelsLenient` therefore routes key 3 into
  `costModelsValid` — building a real Plutus evaluation context for it (via `PV3.mkEvaluationContext`)
  — instead of into `costModelsUnknown`. Both readings accept the same bytes, but they build different
  `CostModels` values, and the difference is observable: `updateCostModels` deletes an unknown entry
  once a valid model for the same language arrives, and `queryCurrentPParams` reports the two buckets
  separately. The first genuinely unknown key is 4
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
- **Direction**: CDDL-SILENT (the grammar is shape-correct and semantics-wrong)
- **Applies to**: Alonzo (PV 5..6) versus Babbage+ (PV 7..)
- **Behaviour**: key 17 is `coin` in both `alonzo.cddl` and `babbage.cddl`, with the identical trailing
  comment `; ada per utxo byte`. In Alonzo the parameter is `coinsPerUTxOWord`, applied per **8-byte
  word** of the serialised output; from Babbage it is `coinsPerUTxOByte`, applied per byte. The two
  differ by a factor of 8 in the min-UTxO computation. The confusion is not confined to the CDDL: the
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
- **Verified**: NEW 2026-09-04, from the CDDL-versus-code pass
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
