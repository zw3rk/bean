# Era translation / hard-fork transitions / genesis / protocol parameters

Scope: `cardano-ledger` (era `Translation.hs`, `Genesis.hs`, `PParams.hs`, `HardForks`-equivalent predicates) and
`ouroboros-consensus` (`CanHardFork.hs`, `Node.hs`, `EraParams`/`SafeZone`, genesis hashing) plus `cardano-node`
config-reading code where the genesis-hash / initial-nonce wiring actually lives. All repos read-only; nothing was
modified. All line numbers were opened and read directly. Every finding below was read back against the same
three checkouts by a second agent on 2026-09-03 (`conformance/reviews/review-08-hardfork.md`); the `Verified`
bullet on each finding records that verdict. Nothing is marked UNVERIFIED any more: the one entry that was
(HFK-34) is now resolved and folded into HFK-03.

Repo roots used below:
- `cardano-ledger` = `/Users/angerman/Projects/iohk/cardano-ledger`
- `ouroboros-consensus` = `/Users/angerman/Projects/iohk/ouroboros-consensus`
- `cardano-node` = `/Users/angerman/Projects/iohk/cardano-node`

Real mainnet genesis files used for concrete test vectors live at
`cardano-node/configuration/cardano/mainnet-{byron,shelley,alonzo,conway}-genesis.json`.

---

## Group A — Byron → Shelley boundary

### HFK-01: Byron address bytes are wrapped verbatim into a Shelley bootstrap address, never re-derived
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the Byron address bytes are the UTxO key, so any re-serialisation changes it
- **Applies to**: Byron → Shelley (protocol version 1 → 2)
- **Behaviour**: `translateCompactTxOutByronToShelley` builds a Shelley `TxOutCompact` whose address field is
  `fromBoostrapCompactAddress compactAddr = UnsafeCompactAddr . Byron.unsafeGetCompactAddress`. This is a raw
  byte-reinterpretation of the already-serialised Byron `CompactAddress` — no CBOR re-decoding, no re-hashing of
  the Byron address's spending-data/attributes, nothing. The Shelley `Addr` type's `AddrBootstrap` constructor is
  defined to literally carry the original Byron address around forever.
- **Naive-implementation trap**: A reimplementer decodes the Byron address (root hash, attributes, address type),
  then thinks it needs to re-encode it into *some* Shelley-native representation. Any re-serialisation that isn't
  byte-identical to the original Byron CBOR encoding produces a different address hash / different UTxO key and
  diverges from every other node.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:60-64`
  ```haskell
  translateCompactTxOutByronToShelley :: Byron.CompactTxOut -> ShelleyTxOut ShelleyEra
  translateCompactTxOutByronToShelley (Byron.CompactTxOut compactAddr amount) =
    TxOutCompact
      (fromBoostrapCompactAddress compactAddr)
      (CompactCoin (Byron.unsafeGetLovelace amount))
  ```
  and `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:976-977`.
- **Consequence if wrong**: Every Byron-origin UTxO entry gets a different key after translation → UTxO set
  diverges at the very first Shelley block.
- **Test vector**: A concrete fixture, rather than "any TxOut": take one entry of the 14505-entry `avvmDistr`
  map in `cardano-node/configuration/cardano/mainnet-byron-genesis.json` and build the Byron redeem address it
  denotes. The translated Shelley `CompactAddr` bytes must equal `Byron.unsafeGetCompactAddress` of that address
  byte-for-byte; `isBootstrapCompactAddr` must hold
  (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:972-973`); and `isBootstrapRedeemer` must
  hold, which is exactly what lands the entry in `stashedAVVMAddresses` (HFK-08).
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/ByronTranslation.hs`
  (property test `prop_translateTxOut_correctness` at `:30-33`; its reference implementation at `:39-47`); no fixed
  golden file.

### HFK-02: TxId hashes are byte-reinterpreted across the Byron/Shelley hash-algorithm boundary
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the Byron `TxId` hash is plain Blake2b-256, not a SHA3-then-Blake2b composition
- **Deviation**: MUST-INHERIT — the same 32 bytes are reused as the Shelley `TxId`, so re-hashing breaks every Byron-origin input
- **Applies to**: Byron → Shelley
- **Behaviour**: `translateTxIdByronToShelley` takes the raw 32 hash bytes of a Byron `TxId` and reinterprets
  them directly as a Shelley `Hash Blake2b_256` via `hashFromBytesShort`, with a comment explicitly stating the
  code does not care what was hashed — only that the *byte length* matches. Byron's `TxId` is a **plain
  Blake2b-256** hash: `type Hash = AbstractHash Blake2b_256`
  (`cardano-ledger/eras/byron/crypto/src/Cardano/Crypto/Hashing.hs:259-261`), applied by `serializeCborHash` to the
  `EncCBOR` encoding of the `Tx`. Do **not** confuse this with Byron's *address-root* hash, which is the
  SHA3-256-then-Blake2b-224 composition
  (`cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/AddressHash.hs:16-22`:
  `unsafeAddressHash = abstractHashFromDigest . secondHash . firstHash`, with
  `firstHash :: EncCBOR a => a -> Digest SHA3_256` and `secondHash :: Digest SHA3_256 -> Digest Blake2b_224`,
  yielding a 28-byte `AddressHash`). Two different hashes over two different things; only the 32-byte `TxId`
  crosses the boundary, and it crosses unchanged.
- **Naive-implementation trap**: Assuming that translating a Byron `TxId` into a Shelley `TxId` means recomputing
  a hash over some Shelley-shaped re-encoding of the transaction. It does not — the *same 32 bytes* are kept, just
  re-tagged with a different phantom hash-algorithm type. (Because both eras use Blake2b-256, re-hashing the
  *identical* Byron CBOR bytes would coincidentally agree; re-hashing anything else — a re-encoded body, a
  different CBOR framing, or the 28-byte address-root construction — does not.) If a reimplementer re-hashes, every
  Byron-origin `TxIn` in the translated UTxO gets the wrong key.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:40-58`
  ```haskell
  -- | We use the same hashing algorithm so we can unwrap and rewrap the bytes.
  -- We don't care about the type that is hashed, which will differ going from
  -- Byron to Shelley, we just use the hashes as IDs.
  translateTxIdByronToShelley :: Byron.TxId -> TxId
  translateTxIdByronToShelley =
    TxId . unsafeMakeSafeHash . hashFromShortBytesE . Hashing.abstractHashToShort
  ```
- **Consequence if wrong**: Wrong `TxIn` keys for every carried-over Byron UTxO entry → chain divergence at the
  first Shelley block that spends a Byron-origin output.
- **Test vector**: Take a fixed 32-byte value as a Byron `TxId` (e.g. `0x00..1f`); `hashToBytes` of the translated
  Shelley `TxId` must equal those 32 bytes exactly. Discriminating negative: a reimplementation that hashes the
  Byron transaction with Byron's *address* hash (SHA3-256 → Blake2b-224) produces 28 bytes and cannot even be
  cast into a `Hash Blake2b_256`.
- **Existing golden data**: NONE (no golden CBOR file; only the QuickCheck property above).

### HFK-03: Zero-value Byron outputs are silently dropped, not carried into the Shelley UTxO
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: REPORT-UPSTREAM — the zero-value filter moved boundaries in an ungated 2023 commit, so a from-genesis replay today drops entries the Shelley-through-Babbage chain actually held on any network with a zero-value Byron output (mainnet has none)
- **Applies to**: Byron → Shelley
- **Behaviour**: `translateUTxOByronToShelley` filters the translated map with `txOutShelley ^. coinTxOutL /= zero`
  — any Byron TxOut worth exactly 0 ADA (these exist on some testnets from AVVM initialization quirks) is dropped
  during translation, because Shelley's ledger rules disallow zero-value TxOuts.

  **Provenance (folded in from HFK-34).** This filter used to sit at the *Babbage→Conway* boundary. It was moved
  here by commit `71d1ee18c8` (2023-08-02, "Filter out zero TxOuts on Byron/Shelley boundary instead of
  Babbage/Conway": −7/+4 in `Conway/Translation.hs`, +7 in `Shelley/API/ByronTranslation.hs`).
  `cardano-ledger/CHANGELOG.md:272`, under the `## 8.2` heading at `:262`, still reads "Clear out TxOuts with zero
  value from the UTxO upon translation into Conway" — that line is stale. The current
  `instance TranslateEra ConwayEra API.UTxO`
  (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:192-194`) has no filter. There is
  exactly one zero-value filter in the tree, and it is the one quoted below.
- **Naive-implementation trap**: Implementing a straight 1:1 map over the Byron UTxO without this filter produces
  extra UTxO entries that don't exist in the real post-hardfork Shelley ledger state, causing a UTxO-set hash/root
  mismatch. The mirror-image trap is to read `CHANGELOG.md` as a description of *current* behaviour and add a
  second filter at Babbage→Conway: the changelog line is historical, the filter moved (see the provenance note),
  and a second filter would be dead code at best.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:74-88`
  ```haskell
  translateUTxOByronToShelley (Byron.UTxO utxoByron) =
    UTxO $
      Map.fromList
        [ (txInShelley, txOutShelley)
        | (txInByron, txOutByron) <- Map.toList utxoByron
        , let txInShelley = translateCompactTxInByronToShelley txInByron
              txOutShelley = translateCompactTxOutByronToShelley txOutByron
        , -- In some testnets there are a few TxOuts with zero values injected at
        -- initialization of Byron. We do not allow zero values in TxOuts in Shelley
        -- onwards.
        txOutShelley ^. coinTxOutL /= zero
        ]
  ```
- **Consequence if wrong**: Extra/spurious UTxO entries in the reimplementation's post-boundary ledger state; UTxO
  root hash diverges immediately.
- **Test vector**: Any testnet genesis/AVVM balance file containing a 0-lovelace entry; expected post-translation
  UTxO must NOT contain that entry.
- **Existing golden data**: NONE found specific to this filter (mainnet is not known to be affected — Byron mainnet
  AVVM balances are all non-zero, so this is testnet-only in practice).

### HFK-04: Byron genesis/delegation verification keys are never translated — GenDelegs comes 100% from the Shelley genesis file
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `GenDelegs` comes verbatim from the Shelley genesis file; deriving it from Byron state gives a wrong or empty map
- **Applies to**: Byron → Shelley
- **Behaviour**: The translated `NewEpochState`'s `dsGenDelegs` is *not* derived from Byron's on-chain delegation
  map at all. It is `GenDelegs $ fbtcGenDelegs transCtxt`, i.e. taken wholesale from `FromByronTranslationContext`,
  which itself is populated from `ShelleyGenesis`'s `sgGenDelegs` field
  (`toFromByronTranslationContext`, `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Translation.hs:99-107`).
  The in-source comment explains why: Byron hashes genesis/delegate keys with a *different hashing scheme* than
  Shelley, so there is no way to mechanically convert Byron's delegation certs into Shelley `KeyHash`es. The code
  relies on the invariant that **no Byron genesis delegation changes ever actually happened on mainnet before the
  hard fork** — if they had, this translation would be silently wrong (dropped).
- **Naive-implementation trap**: Assuming the post-hardfork genesis-delegate set can be computed by hashing Byron's
  on-chain delegation certificates with Shelley's hash algorithm. It cannot — the Shelley genesis file's
  `genDelegs` section must be hand-authored/independently verified to match what Byron's genesis keys "would have
  hashed to" under Shelley's scheme, and this is exactly what shipped in `mainnet-shelley-genesis.json`.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:124-135`
  ```haskell
  -- NOTE: we ignore the Byron delegation map because the genesis and
  -- delegation verification keys are hashed using a different hashing
  -- scheme. This means we can't simply convert them, as Byron nowhere stores
  -- the original verification keys.
  --
  -- Fortunately, no Byron genesis delegations have happened yet, and if
  -- they did, we would be aware of them before the hard fork, as we
  -- instigate the hard fork. We just have to make sure that the hard-coded
  -- Shelley genesis contains the same genesis and delegation verification
  -- keys, but hashed with the right algorithm.
  genDelegs :: GenDelegs
  genDelegs = GenDelegs $ fbtcGenDelegs transCtxt
  ```
- **Consequence if wrong**: Wrong genesis-delegate key hashes → the reimplementation cannot validate the overlay
  schedule / BFT-delegate-signed blocks correctly right after the hard fork, and (if it tried to derive this from
  Byron chain state instead of the Shelley genesis file) would compute an empty or wrong `GenDelegs` map.
- **Test vector**: `mainnet-shelley-genesis.json`'s `genDelegs` map (7 entries on mainnet) must be used verbatim as
  the post-boundary `GenDelegs`; it is *not* computable from `mainnet-byron-genesis.json` alone.
- **Existing golden data**: `mainnet-shelley-genesis.json` itself is the ground truth; NONE beyond that.

### HFK-05: Shelley PParams right after the hard fork come 100% from the Shelley genesis file — there is no Byron→Shelley protocol-parameter mapping function anywhere in the codebase
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the post-boundary `PParams` are the genesis file's values, and every fee and size check reads them
- **Applies to**: Byron → Shelley
- **Behaviour**: `translateToShelleyLedgerStateFromUtxo` sets both `curPParamsEpochStateL` and
  `prevPParamsEpochStateL` to `fbtcProtocolParams transCtxt`, which is `sgProtocolParams` from the Shelley genesis
  JSON, unconditionally. A repo-wide search for any function converting Byron's `ProtocolParameters` (fee policy,
  max block/tx size, script version, etc.) into a Shelley `PParams` turned up **nothing** in `cardano-ledger` — the
  mapping is done by humans authoring `shelley-genesis.json`, not by code.
- **Naive-implementation trap**: Assuming there's a deterministic formula (e.g. Byron's `txFeePolicy` →
  `minFeeA`/`minFeeB`) that a reimplementer needs to reverse-engineer and re-derive. There isn't one to derive —
  the values are simply whatever is hardcoded in the Shelley genesis file, and must be copied from there, not
  computed from Byron chain state.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:120-122`
  ```haskell
  pparams :: PParams ShelleyEra
  pparams = fbtcProtocolParams transCtxt
  ```
  and `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Translation.hs:99-107` (`toFromByronTranslationContext`
  pulls `sgProtocolParams` straight from `ShelleyGenesis`). No `byronPParamsToShelley`-style function exists
  anywhere under `cardano-ledger/` (verified by repo-wide grep).
- **Consequence if wrong**: Wrong minFeeA/minFeeB/maxBlockBodySize/etc. immediately after the boundary → every fee
  and size-limit check the reimplementation performs on the first Shelley block onward is wrong.
- **Test vector**: `mainnet-shelley-genesis.json`'s `protocolParams` object (`minFeeA=44, minFeeB=155381,
  maxTxSize=16384, maxBlockBodySize=65536, ...`) is the literal, exact expected `PParams` value at Shelley epoch 208
  (mainnet's Byron→Shelley boundary).
- **Existing golden data**: `mainnet-shelley-genesis.json`.

### HFK-06: `nesBprev`/`nesBcur` (blocks-made history) reset to empty at the Byron→Shelley boundary
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the whole constructed record is post-boundary ledger state
- **Applies to**: Byron → Shelley
- **Behaviour**: The translated `NewEpochState` sets both `nesBprev = BlocksMade Map.empty` and
  `nesBcur = BlocksMade Map.empty`. No Byron-era block-production data (which pools/BFT issuers produced which
  blocks) feeds into the first Shelley reward calculation at all — the pool-reward machinery starts from a
  completely blank slate.
- **Naive-implementation trap**: Trying to backfill `nesBprev` from Byron's last epoch of block issuers (there are
  no "pools" in Byron in the Shelley sense, so this would be a category error anyway, but a reimplementer might
  still try to carry over *something*).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:103-109`
  ```haskell
  translateToShelleyLedgerStateFromUtxo transCtxt epochNo utxoByron =
    NewEpochState
      { nesEL = epochNo
      , nesBprev = BlocksMade Map.empty
      , nesBcur = BlocksMade Map.empty
      , nesEs = epochState
  ```
- **Consequence if wrong**: If a reimplementer instead populates `nesBprev`/`nesBcur` with anything non-empty, the
  very first Shelley `POOLREAP`/reward computation will attribute rewards to the wrong (or nonexistent) pools.
- **Test vector**: "`blocksMade` is empty" does not discriminate — a naive implementation starts empty too. Assert
  the *whole* record that `translateToShelleyLedgerStateFromUtxo` constructs
  (`ByronTranslation.hs:103-181`), which pins every field that is *not* derived from the Byron UTxO:
  `nesBprev = nesBcur = BlocksMade Map.empty`, `nesRu = SNothing`, `nesPd = def`, `esSnapshots = emptySnapShots`,
  `esNonMyopic = def`, `utxosDeposited = utxosFees = Coin 0`, `utxosGovState = emptyGovState`,
  `utxosInstantStake = mempty`, `utxosDonation = mempty`, `dsAccounts = def`, `dsFutureGenDelegs = Map.empty`,
  `dsIRewards = def`, and `prevPParams == curPParams == sgProtocolParams` (HFK-05). Only `utxosUtxo`,
  `casReserves`, `dsGenDelegs` and `stashedAVVMAddresses` carry information in from elsewhere.
- **Existing golden data**: NONE specific; inferable from `cardano-ledger/eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/ByronTranslation.hs`.

### HFK-07: The Shelley reserves pot at the boundary is `maxLovelaceSupply − sum(translated UTxO)`, and the treasury starts at exactly 0
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the reserves pot drives monetary expansion from the first Shelley epoch
- **Applies to**: Byron → Shelley
- **Behaviour**: `reserves = word64ToCoin (fbtcMaxLovelaceSupply transCtxt) <-> sumCoinUTxO utxoShelley`; treasury
  is hardcoded `Coin 0`. `fbtcMaxLovelaceSupply` is `sgMaxLovelaceSupply` from the Shelley genesis
  (45,000,000,000,000,000 lovelace on mainnet), not derived from Byron's actual issued-supply bookkeeping.
- **Naive-implementation trap**: Computing reserves from Byron's own notion of "circulating supply" instead of
  `genesisMaxSupply − translatedUTxOSum`. The two are equal only if the genesis `maxLovelaceSupply` constant
  exactly matches Byron's total issuance, which it does by construction, but that equality is not enforced by any
  check visible in this function — it's simply assumed.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:137-139,144-148`
  ```haskell
  reserves :: Coin
  reserves =
    word64ToCoin (fbtcMaxLovelaceSupply transCtxt) <-> sumCoinUTxO utxoShelley
  ...
  esChainAccountState =
      ChainAccountState
        { casTreasury = Coin 0
        , casReserves = reserves
        }
  ```
- **Consequence if wrong**: Wrong reserves pot → every subsequent epoch's monetary-expansion (`rho`) calculation is
  wrong from the very first Shelley epoch onward.
- **Test vector**: `reserves` at the boundary = `45_000_000_000_000_000 − sum(all coin values in the translated
  Shelley UTxO at epoch 208)`; `treasury = 0`.
- **Existing golden data**: NONE (would require the full mainnet Byron UTxO snapshot at the boundary to compute).

### HFK-08: AVVM/bootstrap-redeemer addresses are stashed at the Byron→Shelley boundary, then deleted and refunded to reserves at the *next* hard fork, Shelley→Allegra
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the stash-then-refund dance decides the Allegra UTxO set and the reserves pot
- **Applies to**: Byron → Shelley (stash) and Shelley → Allegra (delete + refund)
- **Behaviour**: At the Byron→Shelley boundary, every already-translated UTxO entry whose address is a Byron
  bootstrap *redeemer* address (`isBootstrapRedeemer`, i.e. AVVM addresses) is additionally copied into a
  side-channel field `stashedAVVMAddresses :: UTxO ShelleyEra`, computed by re-scanning the just-translated UTxO.
  This value sits unused in `NewEpochState` for the entire Shelley era. At the *next* hard fork (Shelley→Allegra),
  consensus is expected to feed this stashed set back in as the "current UTxO" argument
  (`shelleyToAllegraAVVMsToDelete = stashedAVVMAddresses`), and `TranslateEra AllegraEra NewEpochState` calls
  `returnRedeemAddrsToReserves` on it, which deletes those entries from the live UTxO and adds their total value to
  the **reserves** pot (not treasury). Only after that does `stashedAVVMAddresses` get reset to `()` — it doesn't
  exist as a field type after Allegra.
- **Naive-implementation trap**: A reimplementer who tries to remove AVVM addresses immediately at the Byron→Shelley
  boundary (since that seems like the natural place) will diverge, because mainnet's real AVVM addresses remain
  spendable *throughout the entire Shelley era* and are only swept away at the Shelley→Allegra boundary. Conversely,
  forgetting the second step (Shelley→Allegra) leaves stale AVVM UTxO entries in the Allegra-era ledger state
  forever.
- **Evidence**:
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:110-119`
  ```haskell
  , -- At this point, we compute the stashed AVVM addresses, while we are able
    -- to do a linear scan of the UTxO, and stash them away for use at the
    -- Shelley/Allegra boundary.
    stashedAVVMAddresses =
      let UTxO utxo = utxosUtxo . lsUTxOState . esLState $ epochState
          redeemers =
            Map.filter (maybe False isBootstrapRedeemer . view bootAddrTxOutF) utxo
       in UTxO redeemers
  }
  ```
  `cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Translation.hs:50-72`
  ```haskell
  shelleyToAllegraAVVMsToDelete :: NewEpochState ShelleyEra -> UTxO ShelleyEra
  shelleyToAllegraAVVMsToDelete = stashedAVVMAddresses

  instance TranslateEra AllegraEra NewEpochState where
    translateEra ctxt nes =
      return $
        NewEpochState
          { ...
          , nesEs = translateEra' ctxt $ returnRedeemAddrsToReserves $ nesEs nes
          , ...
          , stashedAVVMAddresses = ()
          }
  ```
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/NewEpochState.hs:126-145`
  ```haskell
  returnRedeemAddrsToReserves es = es {esChainAccountState = acnt', esLState = ls'}
    where
      ...
      (redeemers, nonredeemers) =
        Map.partition (maybe False isBootstrapRedeemer . view bootAddrTxOutF) utxo
      acnt' =
        acnt
          { casReserves = casReserves acnt <+> sumCoinUTxO utxoR
          }
  ```
- **Consequence if wrong**: Wrong UTxO set and wrong reserves pot at the Allegra boundary if this two-step dance is
  collapsed into one step, done at the wrong boundary, or credited to treasury instead of reserves.
- **Test vector**: Mainnet epoch 236 (Shelley→Allegra boundary) — the total value of all AVVM UTxO entries still
  unspent at that point must vanish from the UTxO set and be added to `casReserves`.
- **Existing golden data**: NONE found in-repo (would require the real Shelley-era-end UTxO snapshot).

### HFK-09: On mainnet, `ShelleyGenesis`'s `initialFunds` is empty — the `genesisUTxO`/`initialFundsPseudoTxIn` machinery is never exercised by the real Byron→Shelley hard fork
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the genesis hash was truncated to 63 hex digits and the cross-reference named the wrong finding
- **Deviation**: MUST-INHERIT — which of the two seeding paths runs decides the initial UTxO set
- **Applies to**: Byron → Shelley (mainnet specifically); relevant to any from-scratch Shelley-only testnet
- **Behaviour**: `Cardano.Ledger.Shelley.Genesis` defines `genesisUTxO`/`initialFundsPseudoTxIn`, which builds a
  pseudo-UTxO by hashing `sgInitialFunds` addresses into `TxIn`s — one pseudo-transaction per address, output index
  `minBound`: `initialFundsPseudoTxIn addr = TxIn (TxId (unsafeMakeSafeHash (castHash (hashWith serialiseAddr
  addr)))) minBound` (`Genesis.hs:660-670`). No other finding in this catalogue covers that construction. This
  machinery exists purely for
  bootstrapping a *pure* Shelley genesis network (devnets/testnets with no preceding Byron era). Verified against
  the real file: `mainnet-shelley-genesis.json`'s `initialFunds` list has **0 entries**. Mainnet's actual Shelley
  UTxO at the boundary comes entirely from `translateUTxOByronToShelley` (HFK-01–03), not from `sgInitialFunds`.
- **Naive-implementation trap**: Implementing only the `genesisUTxO`/`initialFundsPseudoTxIn` path and believing it
  is "the" way Cardano mainnet's Shelley UTxO was seeded. It is not used at all for mainnet; the mainnet path is
  the Byron-UTxO translation in Group A above. Both paths must be implemented and *the config decides which one
  runs* (byron-genesis present → translate; byron-genesis absent → use `sgInitialFunds`), which is a consensus/
  cardano-node-level branch, not a ledger one.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:637-648` (`genesisUTxO`)
  and `:660-670` (`initialFundsPseudoTxIn`); verified count via
  `python3 -c "import json; print(len(json.load(open('mainnet-shelley-genesis.json'))['initialFunds']))"` → `0`.
- **Consequence if wrong**: A reimplementation that only supports the `initialFunds`-hashing path cannot process
  mainnet at all (there is nothing there to hash); one that only supports Byron-UTxO translation cannot bootstrap
  a pure Shelley testnet genesis correctly.
- **Test vector**: `mainnet-shelley-genesis.json` → `initialFunds == []`; a pure-Shelley testnet genesis (e.g.
  `testnet-template-shelley.json`) is the place to exercise the hashing path instead.
- **Existing golden data**: `mainnet-shelley-genesis.json` (2486 bytes, blake2b-256 =
  `1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d81` — 64 hex digits; see HFK-37).

### HFK-10: `sgSystemStart` on mainnet is the *Byron* genesis launch time (2017-09-23), not the Shelley hard-fork date — slot 0 is continuous across the boundary
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `systemStart` is Byron's launch time, so changing it offsets every slot/time conversion after the boundary
- **Applies to**: Byron → Shelley; every subsequent era's `EraParams`/wall-clock translation
- **Behaviour**: `mainnet-shelley-genesis.json`'s `systemStart` field is `2017-09-23T21:44:51Z`, which is exactly
  `mainnet-byron-genesis.json`'s `startTime` (Unix `1506203091`) converted to ISO-8601 — i.e. Byron's original
  mainnet launch time, roughly 2 years and 9 months *before* the actual Shelley hard fork (July 2020). Byron's
  epoch is `21600` slots at `20000`ms slot duration = 432000s = 5 days; Shelley's `epochLength=432000` slots at
  `slotLength=1`s = 432000s = 5 days — the wall-clock epoch length stays constant across the boundary by design,
  which is exactly what lets slot numbering stay a single continuous counter from Byron slot 0 through to today.
- **Naive-implementation trap**: Setting the Shelley-era `systemStart`/slot-0 epoch to "whenever Shelley starts" —
  this breaks slot-number continuity: slot numbers, once Shelley begins, must continue counting from where Byron
  left off (mainnet Byron ran for exactly 208 epochs × 21600 slots = 4,492,800 slots before the switch), not restart
  at 0.
- **Evidence**: `cardano-node/configuration/cardano/mainnet-shelley-genesis.json` (`"systemStart":
  "2017-09-23T21:44:51Z"`), `cardano-node/configuration/cardano/mainnet-byron-genesis.json` (`"startTime":
  1506203091`), `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:308` (`sgSystemStart ::
  !UTCTime` field declaration).
- **Consequence if wrong**: Every slot-to-wall-clock and wall-clock-to-slot conversion after the boundary is offset
  by ~2.75 years, and the reimplementation cannot correctly compute epoch/slot numbers for any Shelley-or-later
  block.
- **Test vector**: `mainnet-byron-genesis.json:startTime == 1506203091`; `mainnet-shelley-genesis.json:systemStart
  == "2017-09-23T21:44:51Z"`; these must be equal when both converted to the same time representation.
- **Existing golden data**: the two mainnet genesis files themselves.

---

## Group B — the `PPUP`/`Update` protocol-parameter-update mechanism and its exact epoch-boundary rule

### HFK-11: The "submit before end of epoch" boundary is `firstSlotNextEpoch − 2 × stabilityWindow`, and `stabilityWindow = ⌈3k/f⌉` — i.e. effectively `⌈6k/f⌉` slots before the epoch end, not "2k"
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the vector named `VoteForThisEpoch`, which is the *before*-deadline failure
- **Deviation**: MUST-INHERIT — the deadline decides which `Update` proposals are accepted and therefore which `PParams` enact
- **Applies to**: Shelley through Babbage (PPUP/`Update` mechanism; removed in Conway, see HFK-14)
- **Behaviour**: `getTheSlotOfNoReturn` computes `pointOfNoReturn = firstSlotNextEpoch - Duration (2 *
  stabilityWindow)`, where `stabilityWindow` is a `Globals` field computed once from genesis as
  `computeStabilityWindow k asc = ceiling $ (3 * fromIntegral k) /. f` (`f` = active-slot coefficient). On mainnet
  (`k=2160, f=0.05`), `stabilityWindow = ceiling(3*2160/0.05) = 129600`, so the real point-of-no-return is
  `2 * 129600 = 259200` slots before the end of the epoch — i.e. **exactly half the epoch** on mainnet (epoch =
  432000 slots), not "2k = 4320 slots" as a naive reading of "2*k" shorthand common in community explanations might
  suggest.
- **Naive-implementation trap**: Implementing the boundary as `firstSlotNextEpoch - 2*k` (4320 slots on mainnet)
  instead of `firstSlotNextEpoch - 2*stabilityWindow` (259200 slots on mainnet) — off by a factor of 60 on mainnet
  parameters. Also: the comparison in `ppupTransitionNonEmpty` is `slot < tooLate` (strict), so a proposal
  submitted in a block whose slot equals exactly `pointOfNoReturn` is *already* too late (falls into the "vote for
  next epoch" branch, requiring `targetEpochNo == succ curEpochNo` instead of `== curEpochNo`). A third trap: the
  subtraction saturates rather than underflowing — `(SlotNo s) *- (Duration d) = SlotNo (if s > d then s - d else 0)`
  (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:63-64`). On a small test chain where
  `2 * stabilityWindow >= firstSlotNextEpoch`, the deadline is slot 0 and the *entire* epoch is "too late"; an
  implementation that computes the deadline with wrapping arithmetic gets a huge slot number and accepts
  everything.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:106-114`
  ```haskell
  getTheSlotOfNoReturn :: HasCallStack => SlotNo -> ShelleyBase (EpochNo, SlotNo, EpochNo)
  getTheSlotOfNoReturn slot = do
    globals@Globals {stabilityWindow} <- ask
    let epochInfo = epochInfoPure globals
        epochNo = epochInfoEpoch epochInfo slot
        nextEpochNo = succ epochNo
        firstSlotNextEpoch = epochInfoFirst epochInfo nextEpochNo
        pointOfNoReturn = firstSlotNextEpoch *- Duration (2 * stabilityWindow)
    pure (epochNo, pointOfNoReturn, nextEpochNo)
  ```
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/StabilityWindow.hs:14-21`
  ```haskell
  computeStabilityWindow k asc =
    ceiling $ (3 * fromIntegral k) /. f
    where
      f = positiveUnitIntervalNonZeroRational . activeSlotVal $ asc
  ```
  and the branch that consumes it at `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:180-192`
  ```haskell
  if slot < tooLate
    then do
      (curEpochNo == targetEpochNo)
        ?! PPUpdateWrongEpoch curEpochNo targetEpochNo VoteForThisEpoch
      ...
    else do
      (succ curEpochNo == targetEpochNo)
        ?! PPUpdateWrongEpoch curEpochNo targetEpochNo VoteForNextEpoch
  ```
  with `data VotingPeriod = VoteForThisEpoch | VoteForNextEpoch` at `Ppup.hs:67`. Note which name goes with which
  branch: `VoteForThisEpoch` is the failure *before* the deadline (the proposal targeted the wrong epoch while
  there was still time), `VoteForNextEpoch` is the failure *at or after* it.
- **Consequence if wrong**: A reimplementation that accepts/rejects a `Update` proposal based on the wrong slot
  boundary will produce a different `sgsCurProposals`/`sgsFuturePParams` state than the real network, silently
  diverging from the next epoch boundary onward (the wrong PParams get enacted, or the right ones fail to enact).
- **Test vector**: Mainnet, `k=2160, f=0.05`, epoch 211 (first slot `4492800 + 3·432000 = 5788800`; epoch 212
  first slot `6220800`; deadline `6220800 − 259200 = 5961600`). Four cases, all four constructors exercised:
  `Update` targeting epoch 211 at slot `5961599` → accepted into `sgsCurProposals`; the same at slot `5961600` →
  rejected with `PPUpdateWrongEpoch 211 211 VoteForNextEpoch`; `Update` targeting epoch 212 at slot `5961600` →
  accepted into `sgsFutureProposals`; targeting 212 at slot `5961599` → rejected with
  `PPUpdateWrongEpoch 211 212 VoteForThisEpoch`. Saturation case: on a chain with `2 * stabilityWindow >=
  firstSlotNextEpoch`, the deadline is slot `0` and even a slot-0 proposal targeting the current epoch is rejected
  with `VoteForNextEpoch`.
- **Existing golden data**: NONE found as a dedicated golden file; covered by property tests in
  `cardano-ledger/eras/shelley/impl/testlib` (not enumerated here in detail — grep `Ppup` under `eras/shelley/*/test*`).

### HFK-12: The candidate-nonce freeze point is `3k/f` through Babbage and `4k/f` only from Conway — the ledger's 4k/f `randomnessStabilisationWindow` drives `RUPD`, not the nonce
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the nonce-freeze window is 3k/f through Babbage and 4k/f only from Conway; re-graded CONSENSUS-CRITICAL
- **Deviation**: MUST-INHERIT — the freeze point decides the next epoch's `eta0` and with it the whole leader schedule
- **Applies to**: The **candidate-nonce freeze**, era-gated: Shelley, Allegra, Mary, Alonzo (TPraos `UPDN`) *and
  Babbage* (Praos, explicitly overridden) freeze at `3k/f`; Conway and Dijkstra freeze at `4k/f`. The freeze point
  therefore **moved at the Chang hard fork**. Separately, the ledger's `Globals.randomnessStabilisationWindow`
  (4k/f) is the reward-update start offset in *every* Shelley-based era, Babbage included.
- **Behaviour**: Two windows are computed side by side in `mkShelleyGlobals`
  (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:768-789`) — `stabilityWindow =
  computeStabilityWindow k f = ceiling (3k/f)` (mainnet `129600`) and `randomnessStabilisationWindow =
  computeRandomnessStabilisationWindow k f = ceiling (4k/f)` (mainnet `172800`) — and a *third*, consensus-side
  value, `PraosParams.praosRandomnessStabilisationWindow`, carries a per-era override. Which one freezes the
  candidate nonce depends on the era:
  1. **Shelley–Alonzo (TPraos).** `UPDN` reads `stabilityWindow` = 3k/f and freezes with a strict `<`:
     `sp <- liftSTS $ asks stabilityWindow; ... if s +* Duration sp < firstSlotNextEpoch then eta_v ⭒ eta else eta_c`
     (`cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Updn.hs:61-75`, the window read
     at `:64`).
  2. **Babbage (Praos).** The shared `praosParams` sets `praosRandomnessStabilisationWindow` to 4k/f "for all Praos
     eras /except/ Babbage"
     (`ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:720-725`),
     and `partialConsensusConfigBabbage` overrides it back to `SL.computeStabilityWindow` = 3k/f: "For Praos in
     Babbage (just as in all TPraos eras) we use the smaller (3k/f vs 4k/f slots) stability window here for
     backwards-compatibility. See erratum 17.3 in the Shelley ledger specs" (`Node.hs:817-827`).
  3. **Conway and Dijkstra.** They take `praosParams` unchanged, i.e. 4k/f. The freeze test itself is
     `if slot +* Duration praosRandomnessStabilisationWindow < firstSlotNextEpoch`
     (`ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:519`).
  4. **Inside the ledger**, `Globals.randomnessStabilisationWindow` never reaches nonce evolution at all: its one
     reader is `RUPD`, which starts the reward update at `epochInfoFirst ei e +* Duration sr` and forces it at
     `+ 2·sr` (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Rupd.hs:110-116`).

  So on mainnet the nonce-freeze point is `firstSlotNextEpoch − 129600` for Shelley through **Babbage** and
  `firstSlotNextEpoch − 172800` from **Conway** on, while the reward-update start is `firstSlotOfEpoch + 172800` in
  every one of those eras. This entry, `PRA-14` in `09-praos-vrf-nonces-opcert.md` (the full per-era table and
  consumer map) and `RWD-28` in `03-rewards-epoch-boundary.md` (the `RUPD` half) now agree on all three points;
  read any one of them and the other two should say the same thing.
- **Naive-implementation trap**: Two mistakes, both easy. (a) Wiring `Globals.randomnessStabilisationWindow` — the
  field whose name contains "randomness" — into the nonce freeze. It is a reward-update offset; the nonce freeze
  reads `Globals.stabilityWindow` (TPraos) or `PraosParams.praosRandomnessStabilisationWindow` (Praos), and the
  latter is *not* the former's ledger namesake. (b) Deriving one window from `k` and `f` for all eras and using it
  everywhere. The freeze point genuinely changes value at the Babbage→Conway boundary (129600 → 172800 on mainnet)
  while `RUPD`'s offset does not change at all.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/StabilityWindow.hs:14-21,28-35` (the
  two `ceiling` formulas); `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:768-789`
  (both `Globals` fields);
  `cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Updn.hs:61-75`
  ```haskell
  sp <- liftSTS $ asks stabilityWindow
  ...
      ( if s +* Duration sp < firstSlotNextEpoch
          then eta_v ⭒ eta
          else eta_c
      )
  ```
  `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:817-827`
  ```haskell
  partialConsensusConfigBabbage =
    praosParams
      { -- For Praos in Babbage (just as in all TPraos eras) we use the
        -- smaller (3k/f vs 4k/f slots) stability window here for
        -- backwards-compatibility. See erratum 17.3 in the Shelley ledger
        -- specs for context.
        praosRandomnessStabilisationWindow =
          SL.computeStabilityWindow
            (SL.unNonZero $ SL.sgSecurityParam genesisShelley)
            (SL.mkActiveSlotCoeff $ SL.sgActiveSlotsCoeff genesisShelley)
      }
  ```
  `Node.hs:720-725` (the 4k/f default, with the "/except/ Babbage" comment);
  `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:519`;
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Rupd.hs:110-116`.
- **Consequence if wrong**: The candidate nonce, and hence the next epoch's `eta0`, differs. Every leader-election
  check in that epoch and every epoch after it is computed against the wrong nonce, so the reimplementation
  disagrees with the network about who may forge which slot — a hard fork of the chain, not a validity nuance. A
  reimplementation that uses 4k/f uniformly diverges on the *last* Babbage epoch; one that uses 3k/f uniformly
  diverges on the *first* Conway epoch.
- **Test vector**: For a mainnet epoch whose first-slot-of-next-epoch is `F`, with `k=2160, f=0.05`:
  - Babbage: a block at slot `F − 129600` must **not** update the candidate nonce (the test is strict `<`); a block
    at `F − 129601` must.
  - Conway: a block at slot `F − 172800` must **not** update it; a block at `F − 172801` must.
  - In both eras, `RUPD` must start pulsing at `firstSlotOfEpoch + 172800` and force at `+ 345600`.
  A single-window implementation fails exactly one of the first two cases.
- **Existing golden data**: NONE dedicated; consensus-level nonce-evolution tests exercise this indirectly. See
  `PRA-14` (`09-praos-vrf-nonces-opcert.md`) and `RWD-28` (`03-rewards-epoch-boundary.md`) for the same
  three-field distinction stated from the Praos and rewards sides.

### HFK-13: `pvCanFollow` — the only two legal protocol-version bumps
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the legality rule decides which protocol-version bumps are accepted
- **Applies to**: Shelley through Babbage `Update`/PPUP proposals; reused by Conway's `HardForkInitiation` action
  (HFK-15)
- **Behaviour**: A new `ProtVer (major', minor')` may legally follow `ProtVer (major, minor)` iff EITHER
  `(succVersion major, 0) == (Just major', minor')` (major bumped by exactly 1, minor reset to 0) OR
  `(major, minor+1) == (major', minor')` (same major, minor bumped by exactly 1). Any other combination —
  including skipping a major version, decreasing either component, or bumping major by 1 while keeping a nonzero
  minor — is illegal.
- **Naive-implementation trap**: Allowing "major version increases by any positive amount" or forgetting that a
  major bump must reset minor to exactly 0.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:301-309`
  ```haskell
  pvCanFollow (ProtVer curMajor curMinor) (ProtVer newMajor newMinor) =
    (succVersion curMajor, 0) == (Just newMajor, newMinor)
      || (curMajor, curMinor + 1) == (newMajor, newMinor)
  ```
- **Consequence if wrong**: Reimplementation accepts a protocol-version bump the real network would reject (or vice
  versa), producing a different `sgsFuturePParams`/enacted `PParams` and diverging ledger state at the next epoch
  boundary.
- **Test vector**: From `ProtVer 8 0` (end of Babbage): `ProtVer 9 0` legal (major bump), `ProtVer 8 1` legal (minor
  bump), `ProtVer 9 1` illegal, `ProtVer 10 0` illegal (skips a major version).
- **Existing golden data**: NONE dedicated; implicit in Imp-spec tests under `eras/conway/impl/testlib`.

### HFK-14: The `PPUP`/`Update` mechanism is *completely removed* from Conway onward — it is a `VoidEraRule`, enforced at the type level
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a Conway body carrying the old `update` field must not decode, and parameter changes must come through `GOV`
- **Applies to**: Conway (protocol version 9+) onward
- **Behaviour**: `EraRule "PPUP" ConwayEra = VoidEraRule "PPUP" ConwayEra` (likewise for `EraRuleFailure` and
  `EraRuleEvent`) — there is no genesis-delegate voting for protocol parameters in Conway at all. It is replaced by
  the `GOV`/`ENACT`/`RATIFY` governance-action machinery. Confirming this is not just "unused but present": the
  `STS (PPUP era)` instance itself is type-constrained to `AtMostEra "Babbage" era`
  (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:120`), so it will not even *compile* for `ConwayEra`.
- **Naive-implementation trap**: Implementing Conway's protocol-parameter changes as "the same PPUP mechanism but
  now voted on by DReps/committee instead of genesis keys". The mechanism itself is gone; it's an entirely
  different STS rule (`GOV`) with entirely different data types (`GovAction`, `ProposalProcedure`,
  `GovActionState`), a deposit-and-expiry model instead of a per-epoch-vote model, and epoch-based (not
  slot-based) deadlines (`ppGovActionLifetimeL`, an `EpochInterval`) — see HFK-11 for contrast (the old mechanism
  was slot-based).
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:84-88`
  ```haskell
  type instance EraRule "PPUP" ConwayEra = VoidEraRule "PPUP" ConwayEra
  ...
  type instance EraRuleFailure "PPUP" ConwayEra = VoidEraRule "PPUP" ConwayEra
  ...
  type instance EraRuleEvent "PPUP" ConwayEra = VoidEraRule "PPUP" ConwayEra
  ```
  contrast `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Era.hs:106`
  (`type instance EraRule "PPUP" BabbageEra = Shelley.PPUP BabbageEra`), and the type bound at
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:120`
  (`instance (EraPParams era, AtMostEra "Babbage" era) => STS (PPUP era)`).
- **Consequence if wrong**: A reimplementation trying to keep genesis-delegate PPUP voting active in Conway would
  never converge with the real network's governance-driven parameter changes.
- **Test vector**: "Structurally impossible" is not checkable, so check the bytes. Babbage encodes the `update`
  field at transaction-body **map key 6**
  (`cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxBody.hs:523`,
  `encodeKeyedStrictMaybe 6 btbrUpdate`), and the Conway `TxBody` field list
  (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:26-48`) has no update field at all — key 6
  is unused there. Vector: take a Babbage transaction body containing key 6, feed those bytes to the Conway
  `TxBody` decoder, and assert it is **rejected**; then assert that no Conway `TxBody` value can be constructed
  that re-encodes to include key 6. Separately, any Conway `PParams` change must show up via an enacted
  `ParameterChange` governance action.
- **Existing golden data**: NONE dedicated; Conway's Imp-spec test suite exercises `GOV`/`ENACT` exhaustively
  instead (`eras/conway/impl/testlib`).

### HFK-15: Conway's `HardForkInitiation` governance action reuses the exact same `pvCanFollow` bump rule as the old PPUP mechanism
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the same bump rule decides which `HardForkInitiation` proposals are accepted
- **Applies to**: Conway (protocol version 9+)
- **Behaviour**: `conwayGovTransition` checks, for any proposal that is (transitively) a `HardForkInitiation`
  following a previous one, `guard (not (pvCanFollow prevProtVer newProtVer))` — reusing HFK-13's exact function,
  imported directly from `Cardano.Ledger.Shelley.PParams`.
- **Naive-implementation trap**: Assuming Conway invented a new/different protocol-version-bump legality rule
  because it invented a new governance-action type to carry it. It didn't — same rule, new envelope.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:112` (import),
  `:487-495`
  ```haskell
  let badHardFork = do
        (prevGaid, newProtVer, prevProtVer) <-
          preceedingHardFork @era pp prevGovActionIds proposals pProcGovAction
        guard (not (pvCanFollow prevProtVer newProtVer))
        Just $
          ProposalCantFollow @era prevGaid $ ...
  ```
- **Consequence if wrong**: Same as HFK-13, applied to Conway's `HardForkInitiation` action instead of the
  Shelley-era `Update`.
- **Test vector**: A `HardForkInitiation` proposal targeting `ProtVer 11 0` when the chain is at `ProtVer 9 0`
  (skips major version 10) must be rejected with `ProposalCantFollow`. Note *which* branch that vector exercises:
  `preceedingHardFork` compares the proposal against the **current** `PParams` protocol version, not against a
  previous action, whenever the proposed major exceeds `succ current` —
  `|| Just (pvMajor newProtVer) > succVersion (pvMajor (pp ^. ppProtocolVersionL)) -> Just (mPrev, newProtVer, pp ^.
  ppProtocolVersionL)` (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:680-689`). A second
  vector is needed to reach the previous-action branch: propose `ProtVer 10 0` while a `HardForkInitiation` to
  `ProtVer 10 0` is already pending and named as `mPrev`, then propose `ProtVer 12 0` chained to it → rejected.
- **Existing golden data**: NONE dedicated; covered by Conway Imp-spec `GovSpec.hs` (not individually enumerated).

### HFK-16: Conway's "bootstrap phase" is `pvMajor == 9` *exactly*, not `pvMajor >= 9`
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — equality rather than `>=` decides which proposals are accepted once the chain passes pv 9
- **Applies to**: Conway protocol version 9 only (not 10 or 11)
- **Behaviour**: `hardforkConwayBootstrapPhase pv = pvMajor pv == natVersion @9`. During bootstrap phase, proposals
  are restricted (HFK-17) and refund-account-existence checks are skipped
  (`unless (hardforkConwayBootstrapPhase ...) $ do ... isAccountRegistered ...`,
  `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:504-508`). Once the chain moves to
  `ProtVer 10` or `11` (post "Chang #2" / Plomin hard fork), bootstrap-phase restrictions no longer apply — this is
  an equality check, not a lower bound.
- **Naive-implementation trap**: Implementing this as `pvMajor >= 9`, which would incorrectly keep bootstrap-phase
  restrictions active forever once Conway starts, rejecting all non-`ParameterChange`/`HardForkInitiation`/
  `InfoAction` governance actions even after the real network has exited bootstrap phase at PV10/11.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:257-258`
  ```haskell
  -- | Bootstrap phase
  hardforkConwayBootstrapPhase :: ProtVer -> Bool
  hardforkConwayBootstrapPhase pv = pvMajor pv == natVersion @9
  ```
- **Consequence if wrong**: After the real chain moves past PV9, a reimplementation still enforcing bootstrap-phase
  restrictions will reject valid `TreasuryWithdrawals`/`NewConstitution`/`NoConfidence`/`UpdateCommittee`
  proposals that the real network accepts.
- **Test vector**: A `NewConstitution` proposal is rejected at `ProtVer 9 0` (`DisallowedProposalDuringBootstrap`)
  but accepted at `ProtVer 10 0`.
- **Existing golden data**: NONE dedicated.

### HFK-17: During bootstrap phase (Conway PV9 only), only `ParameterChange`, `HardForkInitiation`, and `InfoAction` proposals are allowed
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — `NewCommittee` and `TreasuryDonation` are not `GovAction` constructors
- **Deviation**: MUST-INHERIT — the three-constructor whitelist decides which proposals are accepted at pv 9
- **Applies to**: Conway protocol version 9 only
- **Behaviour**: `isBootstrapAction` whitelists exactly three `GovAction` constructors; every other proposal is
  rejected with `DisallowedProposalDuringBootstrap` while `hardforkConwayBootstrapPhase` holds (HFK-16). `GovAction`
  has exactly seven constructors —
  `ParameterChange`, `HardForkInitiation`, `TreasuryWithdrawals`, `NoConfidence`, `UpdateCommittee`,
  `NewConstitution`, `InfoAction`
  (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:865-903`) — so the rejected
  set is exactly four: `TreasuryWithdrawals`, `NoConfidence`, `UpdateCommittee`, `NewConstitution`. There is **no**
  `NewCommittee` constructor (committee changes are `UpdateCommittee`, which carries removals, additions and a new
  threshold in one action), and `TreasuryDonation` is not a governance action at all — it is a transaction-body
  field, `ctbTreasuryDonation` (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxBody.hs:47`), and is
  therefore unaffected by bootstrap phase.
- **Naive-implementation trap**: Assuming all governance-action types are usable from the moment Conway starts.
  Community-facing constitution/committee-election activity on mainnet was deliberately deferred until PV10 by this
  exact check.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:633-638`
  ```haskell
  isBootstrapAction :: GovAction era -> Bool
  isBootstrapAction =
    \case
      ParameterChange {} -> True
      HardForkInitiation {} -> True
      InfoAction -> True
      _ -> False
  ```
  and the call site, `checkBootstrapProposal`, at `:435-443`
  ```haskell
  checkBootstrapProposal pp proposal@ProposalProcedure {pProcGovAction}
    | hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL) =
        failureUnless (isBootstrapAction pProcGovAction) $ DisallowedProposalDuringBootstrap proposal
    | otherwise = pure ()
  ```
- **Consequence if wrong**: A reimplementation would accept e.g. an `UpdateCommittee` proposal at PV9 that the real
  mainnet rejects, producing a different set of valid proposal-transactions and diverging `Proposals` state.
- **Test vector**: At `ProtVer 9 0`, a transaction containing a `TreasuryWithdrawals` proposal must fail with
  `DisallowedProposalDuringBootstrap`; the identical proposal at `ProtVer 10 0` must succeed (assuming other
  well-formedness checks pass).
- **Existing golden data**: NONE dedicated.

### HFK-18: `nOpt = 0` is only legal as a `ParameterChange` value *before* protocol version 11
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `nOpt = 0` is well-formed before pv 11 and malformed from pv 11
- **Applies to**: Conway protocol versions 9–10 vs. 11+
- **Behaviour**: `ppuWellFormed` includes `pvMajor pv < natVersion @11 || isValid (/= 0) ppuNOptL` — i.e. a proposed
  `nOpt` (desired pool count) of 0 is well-formed at PV9/10 but becomes malformed (rejected) starting at PV11.
- **Naive-implementation trap**: Applying a single fixed "nOpt must be nonzero" rule across all of Conway instead of
  gating it on the exact protocol version.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:950-955`
  ```haskell
  , hardforkConwayBootstrapPhase pv
      || isValid ((/= CompactCoin 0) . unCoinPerByte) ppuCoinsPerUTxOByteL
  , ppu /= emptyPParamsUpdate
  , pvMajor pv < natVersion @11
      || isValid (/= 0) ppuNOptL
  ]
  ```
  Note this same snippet also shows a *second* bootstrap-phase-gated rule for `coinsPerUTxOByte` — during
  bootstrap phase, a `ParameterChange` proposing `coinsPerUTxOByte = 0` is well-formed (exempted), but is rejected
  as malformed after bootstrap phase ends.
- **Consequence if wrong**: A reimplementation would incorrectly reject a `ParameterChange` proposal with `nOpt=0`
  submitted while the chain is still at PV9/10, or incorrectly accept one at PV11+.
- **Test vector**: `ParameterChange` proposing `nOpt=0` at `ProtVer 10 0` → well-formed; identical proposal at
  `ProtVer 11 0` → `MalformedProposal`.
- **Existing golden data**: NONE dedicated.

---

## Group C — Byron's own on-chain hard-fork-trigger mechanism (protocol-version endorsement)

### HFK-19: Byron's protocol-version bump requires a candidate confirmed at least `4k` slots before the new epoch — and takes effect only at the epoch boundary, not immediately
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `4k` confirmation delay decides when Byron adopts a protocol version, hence when the fork becomes possible
- **Applies to**: Byron (protocol version 0/1) update mechanism — this is what actually triggers "readiness" for the
  Byron→Shelley hard fork on mainnet
- **Behaviour**: `tryBumpVersion` (the `PVBUMP` rule) filters `candidateProtocolVersions` down to those whose
  confirmation slot satisfies `addSlotCount (kUpdateStabilityParam k) cpuSlot <= epochFirstSlot`, where
  `kUpdateStabilityParam k = 4*k` (a hardcoded multiplier of 4, independent of the active-slot coefficient — Byron
  is OBFT so there is no `f`). This filtered check is only invoked from `registerEpoch`
  (the `UPIEC` rule), i.e. version adoption is *epoch-boundary-triggered*, not slot-by-slot.
- **Naive-implementation trap**: Assuming Byron's hard-fork trigger works like Shelley's `stabilityWindow` (3k/f) or
  like a Bitcoin-style "N of the last M blocks signal" scheme. It's neither: it's a flat `4k`-slot confirmation
  delay (mainnet: `4 * 2160 = 8640` slots = 8640 * 20s = 48 hours) applied to a *federated genesis-key endorsement*
  count (HFK-20), checked only when an epoch boundary is crossed.
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Update/Validation/Interface/ProtocolVersionBump.hs:33-63`
  ```haskell
  -- | Change the protocol version when an epoch change is detected, and there is
  -- a candidate protocol update that was confirmed at least @4 * k@ slots before
  -- the start of the new epoch, where @k@ is the chain security parameter.
  ...
  tryBumpVersion env st =
    case stableCandidates of
      (newestStable : _) -> ...
    where
      stableCandidates =
        filter
          ((\x -> addSlotCount (kUpdateStabilityParam k) x <= epochFirstSlot) . cpuSlot)
          candidateProtocolVersions
  ```
  `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/ProtocolConstants.hs:33-34`
  ```haskell
  kUpdateStabilityParam :: BlockCount -> SlotCount
  kUpdateStabilityParam = SlotCount . (*) 4 . unBlockCount
  ```
  (the multiplier is `4`; the function's own haddock two lines above says "double the security param" and is wrong
  — see HFK-58)
  called from `registerEpoch` (`UPIEC`) at
  `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Update/Validation/Interface.hs:488-500`.
- **Consequence if wrong**: A reimplementation computing Byron's protocol-version adoption on a different schedule
  (e.g. immediately upon reaching threshold, or using `2k`/`3k`) will disagree with the real chain about *when*
  Byron's `adoptedProtocolVersion` flips, and therefore about when it should present itself as ready to hard-fork
  — this directly gates the Byron→Shelley transition trigger (see also HFK-21 vs. consensus's `TriggerHardFork`
  handling of this).
- **Test vector**: A candidate confirmed at slot `S` is eligible for adoption only at the first epoch whose first
  slot is `>= S + 8640` (mainnet `k=2160`).
- **Existing golden data**: NONE dedicated found; Byron ledger has its own executable-spec conformance tests under
  `eras/byron/ledger/executable-spec` not individually catalogued here.

### HFK-20: Byron's endorsement threshold is `floor(stakeRatio × numGenesisKeys)` — mainnet's exact worked value is 4-of-7, not a simple majority
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the `floor(ratio × n)` threshold decides when a candidate is confirmed
- **Applies to**: Byron update mechanism
- **Behaviour**: `upAdptThd numGenKeys pps = floor $ stakeRatio * toRational numGenKeys`, where `stakeRatio` comes
  from the genesis-configured softfork rule's minimum threshold (`srMinThd . ppSoftforkRule`). The in-source
  comment gives the exact mainnet worked example: with `stakeRatio = 0.6` and 7 genesis keys, `upAdptThd = floor(0.6
  * 7) = floor(4.2) = 4`. This is **not** "a majority" in the naive sense — it's a `floor`, not a `ceiling`, of a
  genesis-configured ratio, and Byron has no notion of "protocol version" as a standalone parameter — it reuses
  the *softfork rule*'s threshold parameter for this purpose (per the module's own comment: "In Byron we do not
  have a `upAdptThd` protocol parameter, so we have to use the existing ones").
- **Naive-implementation trap**: Hardcoding "4 of 7" as a constant instead of implementing the general
  `floor(ratio * n)` formula (which matters for any non-mainnet Byron network with a different genesis key count or
  softfork ratio), or implementing it as `ceiling` instead of `floor`.
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Update/ProtocolParameters.hs:210-221`
  ```haskell
  -- | In Byron we do not have a @upAdptThd@ protocol parameter, so we have to
  --   use the existing ones.
  --
  --   @lovelacePortionToRational . srMinThd . ppSoftforkRule@ will give us the
  --   ratio (in the interval @[0, 1]@) of the total stake that has to endorse a
  --   protocol version to become adopted. In genesis configuration, this ratio
  --   will evaluate to @0.6@, so if we have 7 genesis keys, @upAdptThd = 4@.
  upAdptThd :: Word8 -> ProtocolParameters -> Int
  upAdptThd numGenKeys pps =
    floor $ stakeRatio * toRational numGenKeys
    where
      stakeRatio = lovelacePortionToRational . srMinThd . ppSoftforkRule $ pps
  ```
  Both inputs are supplied by the caller, not by the proposal: `upAdptThd numGenKeys adoptedProtocolParameters` is
  built from the **adopted** protocol parameters — so the ratio in force is the one already on-chain, which starts
  at the genesis value — at
  `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Update/Validation/Interface.hs:395` (voting) and `:452`
  (endorsement); and `numGenKeys = toNumGenKeys $ Set.size allowedDelegators` at
  `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Block/Validation.hs:440` and `:503`, i.e. the size of the
  *allowed-delegators* set, not the number of heavyweight delegation certificates.
- **Consequence if wrong**: A reimplementation using the wrong threshold formula would decide "the candidate is
  confirmed" at a different point (potentially never, or too early) than the real chain, diverging on exactly when
  Byron's ledger state reports itself ready for the hard fork.
- **Test vector**: 7 genesis keys, softfork minimum threshold ratio 0.6 (mainnet) → `upAdptThd = 4`; i.e. 4 (not 5,
  not "a strict majority of 4") distinct genesis-key endorsements are required.
- **Existing golden data**: `mainnet-byron-genesis.json`'s `heavyDelegation`/genesis-key list (7 entries) and
  `blockVersionData.softforkRule` fields are the ground truth inputs.

---

## Group D — Shelley → Allegra → Mary → Alonzo → Babbage → Conway → Dijkstra: `TxOut`/`PParams`/ledger-state deltas

### HFK-21: Shelley→Allegra and Allegra→Mary make *zero* changes to `PParams` — proven by the generic `coerce` default translation instance, which only type-checks when the underlying HKD record layout is identical
- **Severity**: COSMETIC (informative — confirms absence of change)
- **Verified**: CORRECTED by review 2026-09-03 — the cited Allegra golden file and its `gen-golden` target do not exist
- **Deviation**: MUST-INHERIT — the identity translation *is* the behaviour; inventing a field change at these boundaries diverges
- **Applies to**: Shelley → Allegra → Mary (protocol versions 2 → 3 → 4)
- **Behaviour**: `instance TranslateEra AllegraEra PParams` (and identically for `MaryEra`) has *no method body* —
  it uses the class's `default translateEra`, which requires
  `(Coercible (f (PreviousEra era)) (f era), TranslationContext era ~ NoGenesis era)` and simply does
  `translateEra NoGenesis = return . coerce`. Both `TranslationContext AllegraEra` and `TranslationContext MaryEra`
  are `NoGenesis era` — declared at
  `cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Era.hs:39` and
  `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Era.hs:29`, not in their `Translation.hs`. This is only
  well-typed if `PParams
  AllegraEra`/`PParams MaryEra` are representationally identical to their predecessor — i.e. these two hard forks
  introduce no new protocol parameters at all (they only add new `TxBody`/script capabilities: validity intervals
  and multi-asset values, respectively).
- **Naive-implementation trap**: Assuming every era boundary needs a bespoke field-by-field `PParams` translation
  function with defaults to fill in. For Allegra and Mary specifically, the correct translation is a pure identity
  reinterpretation — introducing *any* new/changed `PParams` field at these boundaries in a reimplementation would
  make it diverge from the real network's simpler behaviour.
- **Evidence**: `cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Translation.hs:82`
  (`instance TranslateEra AllegraEra PParams`, no body), `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Translation.hs:71`
  (`instance TranslateEra MaryEra PParams`, no body); default method at
  `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Core/Translation.hs:86-93`.
- **Consequence if wrong**: N/A directly (this *confirms* an absence of behaviour) — but a reimplementer who
  invents PParams changes at these boundaries that don't exist will diverge.
- **Test vector**: "identical field sets" is trivially true in a language with one PParams class, so use bytes:
  decode `cardano-ledger/eras/shelley/impl/golden/pparams.json` (530 bytes) as a Shelley, an Allegra and a Mary
  `PParams`, and re-encode each; all three encodings must be byte-identical to each other and to the input's
  canonical encoding.
- **Existing golden data**: **NONE** for Allegra or Mary. There is no `translations.cbor` under
  `cardano-ledger/eras/allegra/impl/golden/` or `cardano-ledger/eras/mary/impl/golden/` (each holds only
  `tx.cbor`), and no `gen-golden` executable exists for those packages — only
  `cardano-ledger-alonzo`, `cardano-ledger-babbage` and `cardano-ledger-conway` define one, and only those three
  eras have a `GoldenTranslation.hs`. The generic wording in
  `cardano-ledger/eras/conway/impl/test/Test/Cardano/Ledger/Conway/GoldenTranslation.hs:12-16`
  (`cardano-ledger-<era>:gen-golden`) does not extend to Allegra or Mary. `eras/shelley/impl/golden/pparams.json`
  is the usable substitute named in the test vector above.

### HFK-22: Alonzo's genesis `costModels` JSON must contain `PlutusV1`; any other language key is silently ignored, not rejected
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — an unknown cost-model language key is ignored, not a parse failure
- **Deviation**: MUST-INHERIT — the parsed cost models become the era's protocol parameters, so both extra strictness and extra leniency are wrong here
- **Applies to**: Mary → Alonzo (protocol version 5)
- **Behaviour**: `FromJSON AlonzoGenesis` parses `costModels` with the language list restricted to `[PlutusV1]`:
  `parseCostModels False [PlutusV1] =<< o .: "costModels"` (`Genesis.hs:225`). The restricted parser is a
  *projection*, not a validation: `parseCostModels` maps `parseCostModel` over **only the listed languages**
  (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:151-157`) and each
  `parseCostModel` looks its own key up with `o .:? fromString (show lang)` (`:173-175`). A `"PlutusV2"` key in the
  JSON object is therefore never read at all — no error, no warning, no effect on the parsed value. Consequently
  `costModelsValid cms` can only ever contain `PlutusV1`, which makes the `_ -> fail "Only PlutusV1 CostModel is
  allowed in the AlonzoGenesis, ..."` branch (`Genesis.hs:237-241`) **unreachable from JSON**. The one live failure
  is the empty case, `[] -> fail "Expected \"PlutusV1\" cost model to be supplied"` (`Genesis.hs:235`). Verified
  against the real file: `mainnet-alonzo-genesis.json`'s `costModels` object has exactly one key, `"PlutusV1"`.
- **Naive-implementation trap**: Writing a strict parser that rejects unknown keys under `costModels`. The real
  parser ignores them, so a strict reimplementation refuses genesis files the node accepts. The equal and opposite
  trap is treating a *missing* `PlutusV1` as "no cost models, carry on": that is the one hard failure here. (Extra
  languages can be injected deliberately through the `extraConfig` escape hatch, which is documented as
  testing-only and is a separate key.)
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Genesis.hs:232-253`
  ```haskell
  agPlutusV1CostModel <-
    case Map.toList (costModelsValid cms) of
      [] -> fail "Expected \"PlutusV1\" cost model to be supplied"
      [(PlutusV1, pv1CostModel)] -> pure pv1CostModel
      _ ->
        fail $
          "Only PlutusV1 CostModel is allowed in the AlonzoGenesis, but "
            <> List.intercalate ", " (map show . Map.keys $ flattenCostModels cms)
            <> " were supplied. Use \"extraConfig\" if you need to inject other cost models for testing."
  ```
  verified: `python3 -c "import json; print(list(json.load(open('mainnet-alonzo-genesis.json'))['costModels'].keys()))"`
  → `['PlutusV1']`.
- **Consequence if wrong**: A reimplementation stricter than the node refuses to start on a genesis file every
  Haskell node accepts; one that is laxer about the missing-`PlutusV1` case starts with no PlutusV1 cost model and
  cannot price a single Plutus V1 script. Either way this is a config-validation divergence, not a ledger-state
  one — hence INTEROP.
- **Test vector**: Two cases against `mainnet-alonzo-genesis.json`. (1) Remove the `"PlutusV1"` key → parsing must
  fail with `Expected "PlutusV1" cost model to be supplied`. (2) Add a `"PlutusV2"` key with any well-formed cost
  model directly (not via `extraConfig`) → parsing must **succeed**, and the resulting `AlonzoGenesis` must compare
  equal to the one parsed without that key.
- **Existing golden data**: `mainnet-alonzo-genesis.json`.

### HFK-23: A `ProposedPPUpdates` proposal that is "in flight" across the Mary→Alonzo boundary loses all new Alonzo-only field values — they become `SNothing`, not genesis-sourced
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an in-flight proposal's Alonzo-only fields become `SNothing`, which decides what enacts at the next epoch
- **Applies to**: Mary → Alonzo (protocol version 4 → 5)
- **Behaviour**: `TranslateEra AlonzoEra PParams` uses `upgradePParams upgradeArgs` (sourced from the Alonzo genesis
  file, via `AlonzoGenesisWrapper upgradeArgs _`), giving the *current* `PParams` real values for the eight new
  Alonzo fields. But `TranslateEra AlonzoEra ProposedPPUpdates` uses `fmap (upgradePParamsUpdate def) ppup` — the
  `def :: UpgradeAlonzoPParams StrictMaybe` resolves to `emptyAlonzoUpgradePParamsUpdate`, which sets **all eight**
  new-in-Alonzo fields (`coinsPerUTxOWord`, cost model, prices, max tx/block ex-units, max value size, collateral
  percentage, max collateral inputs) to `SNothing` — i.e. a pending Mary-era genesis-delegate `Update` proposal
  that straddles the hard fork does *not* get the genesis's Alonzo values folded in; it becomes a no-op update for
  every Alonzo-only field, only carrying forward whatever pre-existing (Shelley-vintage) field changes it proposed.
- **Naive-implementation trap**: Assuming a genesis-delegate proposal "in flight" at the hard-fork boundary somehow
  inherits the new era's genesis-sourced defaults for fields it didn't know about. It doesn't — those fields
  translate to "no change proposed", full stop.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Translation.hs:64-65,167-169`
  ```haskell
  instance TranslateEra AlonzoEra PParams where
    translateEra (AlonzoGenesisWrapper upgradeArgs _) = pure . upgradePParams upgradeArgs
  ...
  instance TranslateEra AlonzoEra ProposedPPUpdates where
    translateEra _ctxt (ProposedPPUpdates ppup) =
      return $ ProposedPPUpdates $ fmap (upgradePParamsUpdate def) ppup
  ```
  `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:422-431`
  ```haskell
  emptyAlonzoUpgradePParamsUpdate :: UpgradeAlonzoPParams StrictMaybe
  emptyAlonzoUpgradePParamsUpdate =
    UpgradeAlonzoPParams
      SNothing
      SNothing
      SNothing
      SNothing
      SNothing
      SNothing
      SNothing
      SNothing
  ```
- **Consequence if wrong**: A reimplementation that instead fills these fields from genesis for in-flight proposals
  would compute a different `sgsCurProposals`/`sgsFuturePParams` post-boundary, diverging on the *next* epoch's
  enacted `PParams` if that stale proposal happens to reach quorum.
- **Test vector**: A Mary-era `Update` proposal pending at the Alonzo boundary; after translation, its
  `ProposedPPUpdates` entries must show `SNothing` for all 8 Alonzo-only fields, regardless of what
  `alonzo-genesis.json` specifies.
- **Existing golden data**: `cardano-ledger/eras/alonzo/impl/golden/translations.cbor`.

### HFK-24: The `d` (decentralization) and `extraEntropy` protocol parameters are dropped entirely at the **Alonzo→Babbage** boundary (PV7), not later
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `d` and `extraEntropy` do not exist in the Babbage `PParams` record or its CBOR shape
- **Applies to**: Alonzo → Babbage (protocol version 6 → 7)
- **Behaviour**: `AlonzoPParams` still has `appD`/`appExtraEntropy` fields with lenses (`hkdDL`, `hkdExtraEntropyL`).
  `BabbagePParams` has **no** such fields at all — they are gone from the record. Downgrading (Babbage→Alonzo, used
  in reverse-compatibility tooling/tests) requires an *externally supplied* `DowngradeBabbagePParams { dbppD,
  dbppExtraEntropy }` since Babbage has nothing to source them from.
- **Naive-implementation trap**: Assuming `d`/`extraEntropy` survive until Conway (a common mental model, since
  "decentralization" is popularly associated with the Voltaire/governance narrative). They are actually removed
  from the ledger-state `PParams` two eras earlier, at Babbage (Vasil), reflecting that `d` had already reached 0
  (full decentralization under Praos) by then and the field became vestigial.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:90-134` (field list — no
  `bppD`/`bppExtraEntropy`), `:166-169`
  ```haskell
  data DowngradeBabbagePParams f = DowngradeBabbagePParams
    { dbppD :: !(HKD f UnitInterval)
    , dbppExtraEntropy :: !(HKD f Nonce)
    }
  ```
  contrast Alonzo's fields at `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs` (`hkdDL =
  lens appD ...`, `hkdExtraEntropyL = lens appExtraEntropy ...`, both present).
- **Consequence if wrong**: A reimplementation that keeps `d`/`extraEntropy` as live, settable `PParams` fields
  through Babbage/Conway would accept/require protocol-parameter updates the real network's transaction/PParams
  CBOR shape has no room for from Babbage onward.
- **Test vector**: A Babbage-era `PParamsUpdate` CBOR structure has no field index corresponding to `d` or
  `extraEntropy` (their `ppuDL`/`ppuExtraEntropyL`-equivalent lenses don't exist for `BabbageEra`).
- **Existing golden data**: `cardano-ledger/eras/babbage/impl/golden/translations.cbor`.

### HFK-25: `coinsPerUTxOWord` → `coinsPerUTxOByte` is a genuine unit conversion (divide by 8, round down) for the real `PParams` translation — mainnet's exact value is `34482 → 4310`
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `34482 div 8 = 4310` is the min-UTxO constant every Babbage output is measured against
- **Applies to**: Alonzo → Babbage (protocol version 6 → 7)
- **Behaviour**: `upgradeBabbagePParams True AlonzoPParams{..}` converts `appCoinsPerUTxOWord` via
  `coinsPerUTxOWordToCoinsPerUTxOByte (CoinPerWord (Coin c)) = CoinPerByte . CompactCoin $ fromIntegral (c `div` 8)`
  — integer division, rounding **down**. Verified against real mainnet data:
  `mainnet-alonzo-genesis.json`'s `lovelacePerUTxOWord = 34482`; `34482 / 8 = 4310.25`, floor = `4310`, which is
  indeed the well-known mainnet Babbage `utxoCostPerByte` constant.
- **Naive-implementation trap**: Rounding instead of flooring, or assuming the field is a straight rename with the
  same numeric value (as would be the case for e.g. a "word == byte" misunderstanding). The doc comment is explicit:
  `-- | A word is 8 bytes, so convert from coinsPerUTxOWord to coinsPerUTxOByte, rounding down.`
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:181`
  (`upgradePParamsHKD () = upgradeBabbagePParams True`), `:390-392`
  ```haskell
  -- | A word is 8 bytes, so convert from coinsPerUTxOWord to coinsPerUTxOByte, rounding down.
  coinsPerUTxOWordToCoinsPerUTxOByte :: CoinPerWord -> CoinPerByte
  coinsPerUTxOWordToCoinsPerUTxOByte (CoinPerWord (Coin c)) = CoinPerByte . CompactCoin $ fromIntegral (c `div` 8)
  ```
  verified: `python3 -c "print(34482 // 8)"` → `4310`.
- **Consequence if wrong**: Wrong `coinsPerUTxOByte` at the Babbage boundary → every min-UTxO-value check from the
  first Babbage block onward is computed with the wrong constant, rejecting/accepting transactions incorrectly.
- **Test vector**: `mainnet-alonzo-genesis.json:lovelacePerUTxOWord = 34482` → translated `PParams`'s
  `coinsPerUTxOByte = 4310`.
- **Existing golden data**: `cardano-ledger/eras/babbage/impl/golden/translations.cbor`; `mainnet-alonzo-genesis.json`.

### HFK-26: A *second*, non-dividing `coinsPerUTxOWord`→`coinsPerUTxOByte` conversion function exists for upgrading an already-signed transaction body — using it instead of the dividing conversion (or vice versa) is wrong
- **Severity**: VALIDITY — call site confirmed (corrects an earlier "no call site found" pass over `cardano-ledger`/`ouroboros-consensus` alone; the real call site lives in `cardano-ledger-api`, a third package not originally searched)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — transaction-building tooling only; the node never runs this path, though the wrong conversion produces a transaction the network rejects
- **Applies to**: Alonzo → Babbage, specifically upgrading an Alonzo-built `TxBody`/`Update` (e.g. a tx-building-tool draft) into Babbage tx-body shape when that update proposes a `coinsPerUTxOWord` change
- **Behaviour**: `coinsPerUTxOWordToCoinsPerUTxOByteInTx (CoinPerWord (Coin c)) = CoinPerByte . toCompactPartial $
  Coin c` — this does **not** divide by 8; it reinterprets the same raw integer under the new unit tag. The doc
  comment explains the intent: "this functionality only exists to support the very unusual case of translating a
  transaction containing an update to the `coinsPerUTxOWord` field, in which case we must not do the [divide-by-8]
  translation ..., since this would render the transaction invalid." The confirmed caller is
  `cardano-ledger-api`'s `upgradeTxBody` (`Cardano.Ledger.Api.Era`), which reconstructs a Babbage-shaped `TxBody`
  from an Alonzo one for transaction-building tooling and explicitly calls `upgradeBabbagePParams False` — with
  its own comment: "we use `upgradeBabbagePParams False` in order to preserve `CoinsPerUTxOWord`, in spite of the
  value now being semantically incorrect. Anything else will result in an invalid transaction." The *same* function
  also unconditionally rejects (`Left BTBUEUpdatesD` / `Left BTBUEUpdatesExtraEntropy`) any embedded update that
  touches the `d`/`extraEntropy` fields Babbage dropped (HFK-24), rather than silently discarding them. By
  contrast, every `TranslateEra`/consensus-facing ledger-state path (`upgradePParamsHKD () = upgradeBabbagePParams
  True`) always uses the dividing conversion (HFK-25) — these two conversions serve two disjoint purposes
  (ledger-state PParams translation vs. draft-transaction era-upgrade) and must not be swapped.
- **Naive-implementation trap**: Unifying "translate/upgrade a `coinsPerUTxOWord` value across the Babbage
  boundary" into one function. Doing so either (a) corrupts the semantics of a signed transaction's embedded
  proposal by rescaling a number that must stay byte-identical to what was signed, or (b) computes the wrong
  ledger-state `coinsPerUTxOByte` by skipping the real unit conversion. Also: silently dropping a `d`/`extraEntropy`
  update during tx-body upgrade instead of erroring, as the real code does.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:317-345,397-404`
  ```haskell
  upgradeBabbagePParams updateCoinsPerUTxOWord AlonzoPParams {..} =
    BabbagePParams
      { ...
      , bppCoinsPerUTxOByte =
          hkdMap
            (Proxy @f)
            ( if updateCoinsPerUTxOWord
                then coinsPerUTxOWordToCoinsPerUTxOByte
                else coinsPerUTxOWordToCoinsPerUTxOByteInTx
            )
            appCoinsPerUTxOWord
      ...
      }
  ...
  -- | Naively convert coins per UTxO word to coins per byte. This function only
  -- exists to support the very unusual case of translating a transaction
  -- containing an update to the 'coinsPerUTxOWord' field, in which case we must
  -- not do the translation above, since this would render the transaction
  -- invalid.
  coinsPerUTxOWordToCoinsPerUTxOByteInTx :: CoinPerWord -> CoinPerByte
  coinsPerUTxOWordToCoinsPerUTxOByteInTx (CoinPerWord (Coin c)) = CoinPerByte . toCompactPartial $ Coin c
  ```
  `cardano-ledger/libs/cardano-ledger-api/src/Cardano/Ledger/Api/Era.hs:505-523` (the confirmed call site)
  ```haskell
          -- Note that here we use 'upgradeBabbagePParams False' in order to
          -- preserve 'CoinsPerUTxOWord', in spite of the value now being
          -- semantically incorrect. Anything else will result in an invalid
          -- transaction.
          upgradeProposedPPUpdates (ProposedPPUpdates m) =
            ProposedPPUpdates
              <$> traverse
                ( \(PParamsUpdate pphkd) -> do
                    when (isSJust $ appD pphkd) $ Left BTBUEUpdatesD
                    when (isSJust $ appExtraEntropy pphkd) $ Left BTBUEUpdatesExtraEntropy
                    pure . PParamsUpdate $ upgradeBabbagePParams False pphkd
                )
                m
  ```
- **Consequence if wrong**: Any cardano-bean tooling that reconstructs/re-signs cross-era transaction drafts
  (analogous to `cardano-cli`/`cardano-api`) produces a transaction whose embedded numeric value doesn't match a
  correctly-upgraded tx, or silently accepts a `d`/`extraEntropy` update it should reject outright.
- **Test vector**: Take an Alonzo-era unsigned `TxBody` proposing `coinsPerUTxOWord := X` via an embedded `Update`;
  era-upgrade it to Babbage shape; the resulting `PParamsUpdate`'s `coinsPerUTxOByte` field must equal `X` verbatim
  (not `X div 8`); the equivalent full-`PParams` ledger-state translation (HFK-25) of the same starting value must
  equal `X div 8`.
- **Existing golden data**: NONE found tied to this specific function.

### HFK-27: `upgradeAlonzoTxOut`/`upgradeTxOut` always set the new `referenceScript` field to `SNothing` when translating Alonzo→Babbage TxOuts — no data is invented
- **Severity**: COSMETIC (confirms straightforward behaviour, but easy to get subtly wrong via a wrong default)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the new field is `SNothing`, and any other default changes the translated `TxOut`
- **Applies to**: Alonzo → Babbage
- **Behaviour**: `upgradeAlonzoTxOut` maps each of the 4 Alonzo `TxOut` compact-representation constructors 1:1 to
  the corresponding Babbage constructor, and `mkBasicTxOut` for Babbage sets `NoDatum SNothing` for the new
  datum/reference-script fields when constructing fresh outputs — there is no code path in the Alonzo→Babbage
  translation that populates a reference script.
- **Naive-implementation trap**: None of real substance here beyond "don't invent a value" — included for
  completeness since `referenceScript`-shaped fields are exactly the kind of thing an implementer might reach for
  a placeholder/`Nothing`-equivalent for and get subtly wrong (e.g. using an empty script hash instead of "no
  script present").
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:220,232-237`
  ```haskell
  mkBasicTxOut addr vl = BabbageTxOut addr vl NoDatum SNothing
  ...
  upgradeAlonzoTxOut :: Alonzo.AlonzoTxOut AlonzoEra -> BabbageTxOut BabbageEra
  upgradeAlonzoTxOut = \case
    Alonzo.TxOutCompact' ca cv -> TxOutCompact' ca cv
    Alonzo.TxOutCompactDH' ca cv dh -> TxOutCompactDH' ca cv dh
    Alonzo.TxOut_AddrHash28_AdaOnly c a28e cc -> TxOut_AddrHash28_AdaOnly c a28e cc
    Alonzo.TxOut_AddrHash28_AdaOnly_DataHash32 c a28e cc dh32 -> TxOut_AddrHash28_AdaOnly_DataHash32 c a28e cc dh32
  ```
- **Consequence if wrong**: N/A (informative).
- **Test vector**: Any Alonzo-era TxOut, translated to Babbage, must show `referenceScript = SNothing`.
- **Existing golden data**: `cardano-ledger/eras/babbage/impl/golden/translations.cbor`.

### HFK-28: `ConwayGenesis`'s `delegs`/`initialDReps` fields are IGNORED by the real Babbage→Conway hard-fork translation — they are only consumed by a *separate* genesis-network bootstrap code path
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — seeding `delegs`/`initialDReps` on the hard-fork path invents DRep state the network does not have
- **Applies to**: Babbage → Conway (protocol version 8 → 9); specifically the *real mainnet hard fork*, as opposed
  to spinning up a pure-Conway devnet from scratch
- **Behaviour**: `ConwayGenesis` has `cgDelegs :: ListMap (Credential Staking) Delegatee` and
  `cgInitialDReps :: ListMap (Credential DRepRole) DRepState` fields, populated from the genesis JSON's `delegs`/
  `initialDReps` keys. A repo-wide grep shows these two fields are referenced from exactly one place outside
  `Genesis.hs` itself: `Cardano.Ledger.Conway.Transition` (`tcConwayGenesisL . lens cgDelegs ...`,
  `resolveInjectionSource "delegs" ...`) — a module explicitly for the "fast forward" genesis-network bootstrap
  path used in testing/benchmarking (same family as `Cardano.Ledger.Shelley.Transition`; see HFK-55 for the
  mainnet guard on that path). The actual `TranslateEra ConwayEra DState`/`CertState`/`NewEpochState` instances in
  `Cardano.Ledger.Conway.Translation` **never reference `cgDelegs`/`cgInitialDReps` at all** — they only carry
  forward whatever delegation/DRep state already exists (there being no DReps pre-Conway, that's empty) and use
  `cgCommittee`/`cgConstitution`/`cgUpgradePParams` from the same `ConwayGenesis` value (see HFK-30).
- **Naive-implementation trap**: Assuming `conway-genesis.json`'s `delegs`/`initialDReps` sections apply universally,
  including to the real mainnet hard fork (i.e. seeding "genesis DReps" or "genesis delegations" into the live
  ledger state at the Chang hard-fork boundary). They do not — mainnet's `mainnet-conway-genesis.json` in fact has
  no `delegs`/`initialDReps` keys at all (they're optional, defaulting to empty), and even if present, this code
  path is dead for the real hard-fork translation; it only matters for constructing a *brand-new* Conway-only
  network's genesis `NewEpochState` from nothing. Note the asymmetry: on the *hard-fork* path a non-empty value is
  merely ignored, but on the *bootstrap* path with `networkId == Mainnet` it is a hard `error`, not an ignore —
  both lenses are wrapped in `protectMainnetLens` (HFK-55).
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Genesis.hs:105-113` (field
  declarations), `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Transition.hs:15-23,147,153,167-168`
  ```haskell
  module Cardano.Ledger.Conway.Transition (
    ConwayEraTransition (..),
    TransitionConfig (..),
    registerDRepsThenDelegs,
    conwayRegisterInitialAccounts,
    conwayRegisterInitialFundsThenStaking,
    injectStakeCredentials,
    injectDRepsThenDelegs,
  ) where
  ...
    tcConwayGenesisL . lens cgDelegs (\g x -> g {cgDelegs = x})
  ...
    tcConwayGenesisL . lens cgInitialDReps (\g x -> g {cgInitialDReps = x})
  ...
      resolveInjectionSource "initialDReps" (cgExtraConfig cg) cecInitialDReps (cgInitialDReps cg)
    delegsSource <- resolveInjectionSource "delegs" (cgExtraConfig cg) cecDelegs (cgDelegs cg)
  ```
  and confirmed *absence* of use in `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs`
  (full file read; `translateCertState`/`translateGovState` use only `cgCommittee`/`cgConstitution`/`cgUpgradePParams`).
- **Consequence if wrong**: A reimplementation that tries to apply `conway-genesis.json`'s `delegs`/`initialDReps`
  at the real hard-fork boundary would seed phantom DRep registrations/delegations into the post-boundary ledger
  state that the real network does not have, causing an immediate DRep-stake-distribution divergence.
- **Test vector**: `mainnet-conway-genesis.json` has no `delegs`/`initialDReps` keys; the translated `CertState`
  post-boundary must show zero registered DReps and zero DRep delegations (every account's `casDRepDelegation =
  Nothing`, see HFK-29).
- **Existing golden data**: `mainnet-conway-genesis.json`; `cardano-ledger/eras/conway/impl/golden/translations.cbor`.

### HFK-29: Every account's DRep delegation is forced to `Nothing` at the Babbage→Conway boundary
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — every account's DRep delegation is a hard reset to `Nothing`, not a per-account derivation
- **Applies to**: Babbage → Conway
- **Behaviour**: `TranslateEra ConwayEra DState` maps each pre-existing `ShelleyAccountState` to a
  `ConwayAccountState` with `casDRepDelegation = Nothing` unconditionally (only `casStakePoolDelegation` is
  carried forward, via `strictMaybeToMaybe sasStakePoolDelegation`).
- **Naive-implementation trap**: This is expected/obviously-correct behaviour (DReps don't exist pre-Conway) but is
  worth stating explicitly because it's easy for a reimplementer to instead try to derive an "implicit" DRep
  delegation from something pre-existing (there is nothing to derive it from — it's a hard reset to `Nothing` for
  every account, full stop, not a per-account computation).
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:131-143`
  ```haskell
  instance TranslateEra ConwayEra DState where
    translateEra _ DState {dsAccounts = accounts, ..} =
      pure DState {dsAccounts = translateAccounts accounts, ..}
      where
        translateAccounts ShelleyAccounts {saStates} =
          ConwayAccounts {caStates = Map.map translateAccountState saStates}
        translateAccountState ShelleyAccountState {sasBalance, sasDeposit, sasStakePoolDelegation} =
          ConwayAccountState
            { casBalance = sasBalance
            , casDeposit = sasDeposit
            , casStakePoolDelegation = strictMaybeToMaybe sasStakePoolDelegation
            , casDRepDelegation = Nothing
            }
  ```
- **Consequence if wrong**: N/A directly (would only diverge if a reimplementer invents non-`Nothing` values here).
- **Test vector**: Post-boundary `CertState`, every account's DRep delegation must be `Nothing` regardless of its
  pre-boundary stake-pool delegation.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/golden/translations.cbor`.

### HFK-30: The interim constitutional committee and constitution at the Babbage→Conway hard fork come **wholly** from the Conway genesis file — mainnet's exact values are 7 members, 2/3 threshold, epoch-580 expiry each
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the committee and constitution come verbatim from genesis and seed every ratification threshold
- **Applies to**: Babbage → Conway (the "Chang #1" hard fork)
- **Behaviour**: `translateGovState` sets `cgsCommitteeL .~ SJust cgCommittee` and `cgsConstitutionL .~
  cgConstitution` directly from the `ConwayGenesis` translation-context value — there is no derivation from prior
  Babbage-era state (Babbage has no notion of a committee/constitution at all). Verified against
  `mainnet-conway-genesis.json`: `committee.members` has exactly 7 `scriptHash-*` entries, each with expiry
  epoch `580`; `committee.threshold = {numerator: 2, denominator: 3}`; `constitution.anchor` carries a specific
  `dataHash`/`url` and `constitution.script` a specific script hash.
- **Naive-implementation trap**: Trying to derive an "initial committee" from existing stake-pool or genesis-key
  data. There is no algorithmic derivation — the committee membership, individual member expiry epochs, and vote
  threshold are simply whatever a human wrote into `conway-genesis.json`, and must be read from there verbatim.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:165-178`
  ```haskell
  translateGovState ctxt@ConwayGenesis {..} sgov =
    let curPParams = translateEra' ctxt (sgov ^. curPParamsGovStateL)
        prevPParams = translateEra' ctxt (sgov ^. prevPParamsGovStateL)
        futurePParams = translateEra' ctxt (sgov ^. futurePParamsGovStateL)
     in emptyGovState
          & cgsCurPParamsL .~ curPParams
          & cgsPrevPParamsL .~ prevPParams
          & cgsFuturePParamsL .~ futurePParams
          & cgsCommitteeL .~ SJust cgCommittee
          & cgsConstitutionL .~ cgConstitution
  ```
  verified against `mainnet-conway-genesis.json` (`committee.members` = 7 entries, all expiry `580`;
  `committee.threshold` = `2/3`).
- **Consequence if wrong**: Wrong initial committee/constitution → the reimplementation's Conway governance state
  diverges from block 1 of the Conway era (wrong ratification thresholds computed for every subsequent governance
  action, since `RATIFY` reads the committee from `EnactState`, itself seeded from this).
- **Test vector**: Post-boundary `ConwayGovState`'s committee must equal `mainnet-conway-genesis.json`'s
  `committee` object exactly (7 members, all with `580` expiry, `2/3` threshold); constitution must equal its
  `constitution` object exactly.
- **Existing golden data**: `mainnet-conway-genesis.json`; `cardano-ledger/eras/conway/impl/golden/translations.cbor`.

### HFK-31: A landmine, documented in-source: the DRep-pulser's `EnactState` must be seeded from the *same* translated `EnactState` used for the current `GovState`, or the first `EPOCH` rule call resets the pulser
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a default `EnactState` in the pulser is reset on the first `EPOCH`, changing what ratifies
- **Applies to**: Babbage → Conway
- **Behaviour**: `TranslateEra ConwayEra NewEpochState` explicitly constructs a fresh `RatifyState` whose
  `EnactState` is derived via `mkEnactState (es ^. epochStateGovStateL)` — i.e. computed from the *already
  translated* `EpochState`'s `GovState`, not left as some default/empty value — specifically so that the DRep
  pulsing state's copy of `EnactState` and the "live" `GovState`'s notion of current `EnactState` agree. The
  in-source comment states plainly that failing to do this causes the pulser to reset itself on the very first
  `EPOCH` rule invocation after the hard fork.
- **Naive-implementation trap**: Constructing the post-boundary `RatifyState`/pulsing-state with a default/empty
  `EnactState` (e.g. because Babbage has no `EnactState` concept to translate from) instead of deriving it from the
  just-built `GovState`. This is exactly the kind of two-different-copies-of-the-same-logical-value bug that's easy
  to introduce independently in a from-scratch implementation.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:69-87`
  ```haskell
  instance TranslateEra ConwayEra NewEpochState where
    translateEra ctxt nes = do
      let es = translateEra' ctxt $ nesEs nes
          -- We need to ensure that we have the same initial EnactState in the pulser as
          -- well as in the current EnactState, otherwise in the very first EPOCH rule call
          -- the pulser will reset it.
          ratifyState =
            def
              & rsEnactStateL .~ mkEnactState (es ^. epochStateGovStateL)
      pure $
        NewEpochState
          { ...
          , nesEs = setCompleteDRepPulsingState def ratifyState es
          , ...
          }
  ```
- **Consequence if wrong**: The very first post-boundary epoch transition would silently discard/reset governance
  ratification progress, likely manifesting as a wrong `EnactState` (e.g. wrong `PParams`/committee/constitution
  reported as "current") starting from the second Conway epoch.
- **Test vector**: After translation, `nesEs.esLState.lsUTxOState.utxosGovState.cgsCurPParams` (live GovState) and
  the DRep pulser's internal `RatifyState.rsEnactState.ensCurPParams` must be reference-identical (same value),
  both immediately after translation and after running one `EPOCH` transition.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/golden/translations.cbor`.

### HFK-32: The Conway genesis's PlutusV3 cost model is *merged* into the carried-forward (Babbage) cost-models map, not used to replace it
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — replacing rather than merging the cost-model map drops PlutusV1/V2 pricing
- **Applies to**: Babbage → Conway
- **Behaviour**: `cppCostModels = THKD $ hkdLiftA2 (\old new -> updateCostModels old (CostModelsUpdate new))
  bppCostModels (hkdMap (Proxy @f) (mkCostModels . Map.singleton PlutusV3) ucppPlutusV3CostModel)` — the
  Babbage-era cost-models map (which already contains PlutusV1 and PlutusV2) is updated by adding the
  genesis-sourced PlutusV3 entry, not overwritten.
- **Naive-implementation trap**: Replacing the whole cost-models map with just `{PlutusV3: <genesis value>}`,
  which would silently drop the PlutusV1/PlutusV2 cost models that must remain valid for older still-unspent
  script witnesses/reference scripts.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:1121-1130`
  ```haskell
  , cppCostModels =
      THKD $
        -- We add the PlutusV3 CostModel from ConwayGenesis to the ConwayPParams here
        hkdLiftA2 @f
          (\old new -> updateCostModels old (CostModelsUpdate new))
          bppCostModels
          ( hkdMap
              (Proxy @f)
              (mkCostModels . Map.singleton PlutusV3)
              ucppPlutusV3CostModel
          )
  ```
- **Consequence if wrong**: If PlutusV1/PlutusV2 cost models are dropped, the reimplementation cannot correctly
  price/validate any Plutus V1 or V2 script execution from the first Conway block onward.
- **Test vector**: Post-boundary `PParams.costModels` must contain all three of PlutusV1 (carried from Alonzo
  genesis), PlutusV2 (carried from wherever it was introduced — Babbage era, not covered here), and PlutusV3 (from
  `mainnet-conway-genesis.json`'s `plutusV3CostModel`).
- **Existing golden data**: `cardano-ledger/eras/conway/impl/golden/translations.cbor`.

### HFK-33: `ProtVer` becomes non-updatable via `ParameterChange` starting in Conway (`toNoUpdate`)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `ProtVer` has no settable slot in a Conway `ParameterChange`
- **Applies to**: Conway onward
- **Behaviour**: `upgradeConwayPParams` sets `cppProtocolVersion = toNoUpdate @f @ProtVer bppProtocolVersion` — the
  `ProtVer` field is wrapped so that it can never appear as a settable field in a Conway `ParameterChange`
  proposal; the only way to change protocol version from Conway onward is the dedicated `HardForkInitiation`
  governance action (HFK-15).
- **Naive-implementation trap**: Allowing `ParameterChange` proposals to carry a `protocolVersion` field update in
  Conway (as was legal pre-Conway via the `Update` mechanism, HFK-13). The Conway `PParamsUpdate` type simply has
  no such settable slot.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:1118`
  ```haskell
  , cppProtocolVersion = toNoUpdate @f @ProtVer bppProtocolVersion
  ```
- **Consequence if wrong**: A reimplementation allowing `ParameterChange`-driven protocol-version bumps in Conway
  would accept proposal transactions the real network's CBOR schema cannot even represent, and would compute a
  different enacted `PParams`.
- **Test vector**: A Conway `ParameterChange` `PParamsUpdate` CBOR structure must have no encodable slot for
  `protocolVersion`.
- **Existing golden data**: NONE dedicated.

### HFK-34: Folded into HFK-03
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into HFK-03; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: n/a — see HFK-03 (Byron → Shelley).
- **Behaviour**: This recorded a discrepancy between `cardano-ledger/CHANGELOG.md:272` ("Clear out TxOuts with zero
  value from the UTxO upon translation into Conway", under the `## 8.2` heading at `:262`) and the current
  `TranslateEra ConwayEra API.UTxO`, which has no such filter. The discrepancy is resolved: commit `71d1ee18c8`
  (2023-08-02, "Filter out zero TxOuts on Byron/Shelley boundary instead of Babbage/Conway") **moved** the filter
  to the Byron→Shelley translation, where it still is. The claim was never wrong — the filter exists, at a
  different boundary — so this is a fold, not a refutation. The filter, the commit provenance and the "do not trust
  the changelog" lesson now live in HFK-03.
- **Naive-implementation trap**: see HFK-03.
- **Evidence**: see HFK-03.
- **Consequence if wrong**: see HFK-03.
- **Test vector**: see HFK-03. (The original vector here required a real mainnet Babbage/Conway UTxO snapshot; the
  git provenance settles the question without one.)
- **Existing golden data**: see HFK-03.

### HFK-35: Conway→Dijkstra: any in-progress DRep-pulsing computation is forcibly completed at the boundary, not translated incrementally
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the pulser is force-completed at the boundary, which fixes the DRep stake distribution carried into Dijkstra
- **Applies to**: Conway → Dijkstra (protocol version 11 → 12)
- **Behaviour**: `TranslateEra DijkstraEra DRepPulsingState` is `pure $ DRComplete (translateEra' ctxt x)
  (translateEra' ctxt y) where (x, y) = finishDRepPulser dps` — regardless of whether the source `dps` was already
  `DRComplete` or still `DRPulsing` (i.e. the epoch's DRep-stake-distribution computation was only partially done,
  spread across several block applications to avoid a single expensive computation), `finishDRepPulser` forces it
  to completion (`finishDRepPulser (DRPulsing (DRepPulser {..})) = ...` synchronously computes
  `finalDRepDistr`/`finalStakePoolDistr` from `dpAccounts`/`dpIndex` right there), and the result is wrapped as
  `DRComplete`.
- **Naive-implementation trap**: Trying to translate a `DRPulsing` state's internal iterator/index fields directly
  into a Dijkstra-shaped pulsing state (which would require `DijkstraEra`'s pulsing machinery to support resuming a
  Conway-era partial computation — it does not; the pulser is always force-completed first).
- **Evidence**: `cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Translation.hs:194-197`
  ```haskell
  instance TranslateEra DijkstraEra DRepPulsingState where
    translateEra ctxt dps = pure $ DRComplete (translateEra' ctxt x) (translateEra' ctxt y)
      where
        (x, y) = finishDRepPulser dps
  ```
  `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:381-396`
  ```haskell
  finishDRepPulser :: (EraStake era, ConwayEraAccounts era) => DRepPulsingState era -> (PulsingSnapshot era, RatifyState era)
  finishDRepPulser (DRComplete snap ratifyState) = (snap, ratifyState)
  finishDRepPulser (DRPulsing (DRepPulser {..})) =
    ( PulsingSnapshot dpProposals finalDRepDistr dpDRepState (Map.map individualTotalPoolStake $ unPoolDistr finalStakePoolDistr)
    , ratifyState'
    )
    where
      !leftOver = Map.drop dpIndex (dpAccounts ^. accountsMapL)
      ...
  ```
- **Consequence if wrong**: If a reimplementation instead tries to carry over the partial-pulser state and resume
  it in Dijkstra, it will compute a different (incomplete-then-differently-completed) DRep stake distribution than
  the real network, which force-completes at the exact translation boundary using the Conway-era accounts snapshot.
- **Test vector**: A hard-fork-boundary block landing mid-pulse (i.e. the last Conway epoch's `RUPD`-equivalent
  pulsing not yet finished) — the translated Dijkstra state's `DRepPulsingState` must be `DRComplete`, with the
  snapshot computed from the *full* remaining account set in one synchronous step, not a continuation.
- **Existing golden data**: **NONE usable.** `cardano-ledger/eras/dijkstra/impl/golden/translations.cbor` exists
  (5729755 bytes) but must not be cited for this finding: its header is `9f 85 82 07 11 02 b6 …`, i.e. an
  indefinite array of **5**-element records at `ProtVer [7,17]`, whereas the Alonzo/Babbage/Conway files hold
  6-element records at the era's `eraProtVerHigh`; and no test consumes it — `GoldenTranslation.hs` exists only
  under `eras/alonzo`, `eras/babbage` and `eras/conway`. Treat the Dijkstra file as stale until a Dijkstra
  `GoldenTranslation.hs` lands.

---

## Group E — genesis file hashing, initial nonce, and node-config wiring (`cardano-node`)

### HFK-36: Byron's genesis hash is computed over **re-rendered canonical JSON**, not the raw file bytes — the opposite of every later era
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the hash is over re-rendered canonical JSON, so any other input yields a value no other node computes
- **Applies to**: Byron genesis specifically; contrast with HFK-37 for every later era
- **Behaviour**: `readGenesisData` reads the file's raw bytes, but the hash is computed as `GenesisHash $ hashRaw
  (renderCanonicalJSON genesisDataJSON)` — i.e. the bytes are first **parsed** as canonical JSON
  (`parseCanonicalJSON`), then **re-rendered** deterministically (`renderCanonicalJSON`, which normalises key
  ordering/whitespace/number formatting per the "canonical JSON" spec Byron uses), and *that* re-rendered byte
  sequence is hashed — not the original file bytes as they sit on disk.
- **Naive-implementation trap**: Applying the same "hash the raw file bytes" logic used for Shelley/Alonzo/Conway
  genesis files (HFK-37) to the Byron genesis file. A byte-for-byte-correct `byron-genesis.json` with different
  whitespace/key-ordering than the canonical form will parse to the same `GenesisData` but hash to a
  **different** value than the real Byron genesis hash — causing the reimplementation to reject the genesis file
  (or, if hash-checking is skipped, to be unable to reproduce the correct hash for peer/config verification).
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Genesis/Data.hs:165-181`
  ```haskell
  readGenesisData fp = do
    bytes <-
      liftIO (try $ BSL.fromStrict <$> BS.readFile fp)
        >>= (`wrapError` GenesisDataIOError)

    genesisDataJSON <-
      parseCanonicalJSON bytes `wrapError` GenesisDataParseError . toS

    genesisData <- fromJSON genesisDataJSON `wrapError` GenesisDataSchemaError

    let genesisHash = GenesisHash $ hashRaw (renderCanonicalJSON genesisDataJSON)

    pure (genesisData, genesisHash)
  ```
- **Consequence if wrong**: Genesis-hash mismatch at node startup (config-validation level, not consensus-level),
  or — if the reimplementation computes hashes only for its own use (e.g. to construct/verify a `GenesisHash`
  reference embedded elsewhere) — a value that will never match what any other Cardano node computes for the same
  file content when formatted differently.
- **Test vector**: Recomputed and pinned. For `mainnet-byron-genesis.json` (1056360 bytes on disk), the canonical
  rendering — object keys sorted recursively, no whitespace between tokens, no `\uXXXX` escaping — is **910756
  bytes** and its blake2b-256 is
  `5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb`, which is exactly `mainnet-config.json`'s
  `ByronGenesisHash`. The discriminating negatives: hashing the **raw file bytes** (the correct rule for every
  later era, HFK-37) gives `dbbdaeab0ea4ea58225892d8b1294f178b417f4a9d1ed3bbf629c40d8f74e86b`, and rendering
  compactly *without* the recursive key sort gives `68959eed…` — so this one case catches both an implementation
  that applies one hashing convention uniformly and one that skips canonicalisation.
- **Existing golden data**: `mainnet-byron-genesis.json` and `mainnet-config.json`'s `ByronGenesisHash` field; the
  three values above are reproduced by `conformance/generators/genesis_hashes.py` and pinned in
  `conformance/vectors/hardfork/HFK-37.json`.

### HFK-37: Shelley/Alonzo/Conway genesis hashes are computed as `blake2b-256` of the **raw file bytes**, exactly as read from disk (whitespace-sensitive)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — all three genesis hashes were truncated to 63 hex digits; the Dijkstra path is confirmed, not unverified
- **Deviation**: MUST-INHERIT — the raw-bytes hash is checked against the config and, for Shelley, becomes the initial nonce
- **Applies to**: Shelley, Alonzo, Conway and Dijkstra — all four `readGenesis` functions are literally
  `readGenesis = readGenesisAny` (`Alonzo.hs:22-26`, `Conway.hs:105-109`, `Dijkstra.hs:49-53`), reusing
  `Cardano.Node.Protocol.Shelley`'s `readGenesisAny`/`checkExpectedGenesisHash`
- **Behaviour**: `checkExpectedGenesisHash genesisBytes mExpected = GenesisHash $ Crypto.hashWith id genesisBytes` —
  the literal `ByteString` as read from disk (via `mmapFileByteString` for files ≥10MB, or `BS.readFile`
  otherwise) is hashed with `id` (no transformation) using blake2b-256. `Cardano.Node.Protocol.Alonzo.readGenesis`
  and `Cardano.Node.Protocol.Conway.readGenesis` are both literally `= readGenesisAny`, reusing this exact function
  — unlike Byron (HFK-36), there is **no** parse-then-re-render step; the raw bytes on disk are the hash input.
  This makes the hash sensitive to whitespace, key ordering, and any other byte-level formatting choice in the
  JSON file, even though the *parsed* `ShelleyGenesis`/`AlonzoGenesis`/`ConwayGenesis` value would be identical.
- **Naive-implementation trap**: Parsing the genesis JSON, then re-serialising it (e.g. for canonicalisation, or
  simply because the implementation's JSON library doesn't expose "hash the original bytes" as a natural
  operation) before hashing. Any reformatting changes the hash and will fail to match the node config's expected
  `ShelleyGenesisHash`/`AlonzoGenesisHash`/`ConwayGenesisHash`, even though the semantic content is unchanged.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:126-152`
  ```haskell
  readGenesisAny (GenesisFile file) mExpectedGenesisHash = do
      content <- handleIOExceptT (GenesisReadFileError file) $ do
          size <- getFileSize file
          if size >= 10485760 -- 10 megabytes.
          then MMap.mmapFileByteString file Nothing
          else BS.readFile file
      genesisHash <- checkExpectedGenesisHash content mExpectedGenesisHash
      genesis <- firstExceptT (GenesisDecodeError file) $ hoistEither $
                   Aeson.eitherDecodeStrict' content
      return (genesis, genesisHash)

  checkExpectedGenesisHash genesisBytes mExpected = do
    let actual = GenesisHash $ Crypto.hashWith id genesisBytes
    forM_ mExpected $ \expected ->
      when (actual /= expected) $
        throwError (GenesisHashMismatch actual expected)
    pure actual
  ```
  and `cardano-node/cardano-node/src/Cardano/Node/Protocol/Alonzo.hs:22-26`, `Conway.hs:105-109`,
  `Dijkstra.hs:49-53` (all three `readGenesis = readGenesisAny`). `GenesisHash` is
  `Crypto.Hash Blake2b_256 ByteString` (`cardano-node/cardano-node/src/Cardano/Node/Types.hs:205`). Note what
  happens to the results: `Cardano.hs:127-143` binds the Alonzo, Conway and Dijkstra hashes to `_`-prefixed names
  and discards them once `checkExpectedGenesisHash` has run — only the *Shelley* hash is used downstream, as the
  initial nonce (HFK-38).
- **Consequence if wrong**: Node refuses to start (`GenesisHashMismatch`) if a config specifies an expected hash;
  if hash-checking is bypassed, downstream tooling that relies on the hash (e.g. embedding it in another config
  file, or peer-to-peer genesis-hash gossip) will produce a value no other implementation agrees with.
- **Test vector**: three 64-hex-digit values, each recomputed with `hashlib.blake2b(data, digest_size=32)` over
  the shipped file and each matching the corresponding field of `mainnet-config.json`:
  - `mainnet-shelley-genesis.json` (2486 bytes) → `1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d81`
  - `mainnet-alonzo-genesis.json` (9459 bytes) → `7e94a15f55d1e82d10f09203fa1d40f8eede58fd8066542cf6566008068ed874`
  - `mainnet-conway-genesis.json` (4168 bytes) → `15a199f895e461ec0ffc6dd4e4028af28a492ab4e806d39cb674c88f7643ef62`
  Pinned in `conformance/vectors/hardfork/HFK-37.json` alongside the Byron canonical-JSON case (HFK-36).
- **Existing golden data**: the mainnet genesis files themselves plus `mainnet-config.json`'s embedded hash fields.

### HFK-38: The TPraos initial epoch nonce is *literally* `Nonce(blake2b-256(shelley-genesis-file-bytes))` — computed in `cardano-node`'s config layer, not in consensus or the ledger
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — `PrtclState`'s field order is counters/evolving/candidate and the state has six leaf fields, not five
- **Deviation**: MUST-INHERIT — the initial nonce seeds epoch-0 leader election, and the six `ChainDepState` leaf fields are seeded three different ways
- **Applies to**: Byron → Shelley (and any pure-Shelley-genesis network)
- **Behaviour**: `genesisHashToPraosNonce (GenesisHash h) = Nonce (Crypto.castHash h)` — the initial TPraos epoch
  nonce is a direct reinterpretation of the Shelley genesis file's hash (HFK-37) as a `Nonce` value (a hash-sized
  bytestring cast to a different phantom type, same "reinterpret the bytes" pattern as HFK-02). This value is
  computed once, at node-config-loading time in `cardano-node`, and threaded into consensus as
  `shelleyBasedInitialNonce` — neither `ouroboros-consensus` nor `cardano-ledger` compute it; they only accept it
  as an opaque parameter (`ProtocolParamsShelleyBased { shelleyBasedInitialNonce, ... }`).
- **Naive-implementation trap**: Looking for "initial nonce" logic inside the ledger or consensus repos and not
  finding it (because it isn't there) — a reimplementer following only those two repos would need to separately
  discover that the initial nonce is a node-config-layer computation, not a ledger-state-construction one, and
  that it depends on the *exact* genesis-file-hash bytes (HFK-37's whitespace-sensitivity applies transitively
  here too).
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:92-104`
  ```haskell
  return $ SomeConsensusProtocol Api.ShelleyBlockType $ Api.ProtocolInfoArgsShelley
    shelleyGenesisFS
    genesis
    Consensus.ProtocolParamsShelleyBased {
      shelleyBasedInitialNonce = genesisHashToPraosNonce genesisHash,
      shelleyBasedLeaderCredentials =
          leaderCredentials
    }
    (ProtVer (natVersion @2) 0)

  genesisHashToPraosNonce :: GenesisHash -> Nonce
  genesisHashToPraosNonce (GenesisHash h) = Nonce (Crypto.castHash h)
  ```
  same pattern reused for the combined Cardano protocol at
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:186-189`
  (`shelleyBasedInitialNonce = Shelley.genesisHashToPraosNonce shelleyGenesisHash`), consumed by consensus at
  `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Node/TPraos.hs:197-200,273,305-308`
  (`tpraosParams = mkTPraosParams maxMajorProtVer initialNonce genesis`;
  `initChainDepState = TPraosState Origin $ SL.initialChainDepState initialNonce (SL.sgGenDelegs genesis)`).
- **Consequence if wrong**: A wrong initial nonce produces a wrong epoch-0 leader schedule (VRF-based leader
  election is seeded from the epoch nonce), causing the reimplementation to disagree with the real network about
  which pool/BFT-issuer is entitled to produce which slot from the very first Shelley epoch.
- **Test vector**: `Nonce = castHash(blake2b-256(mainnet-shelley-genesis.json raw bytes)) =
  castHash(1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d81)` (same hash value as HFK-37's
  Shelley entry, reinterpreted as a `Nonce`).
- **Existing golden data**: `mainnet-shelley-genesis.json`; the resulting nonce is also independently verifiable
  against any synced node's reported epoch-0 nonce.
- **Addendum — the genesis-hash nonce does NOT seed every leaf field of the initial `ChainDepState`**: at
  the real mainnet Byron→Shelley boundary, consensus builds the initial TPraos `ChainDepState` via
  `translateChainDepStateByronToShelley` (`ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/CanHardFork.hs:342-370`):
  ```haskell
  TPraosState (PBftState.lastSignedSlot pbftState) $
    SL.ChainDepState
      { SL.csProtocol = SL.PrtclState Map.empty nonce nonce -- ocert counters, evolving, candidate
      , SL.csTickn =
          SL.TicknState
            { SL.ticknStateEpochNonce = nonce
            , SL.ticknStatePrevHashNonce = SL.NeutralNonce
            }
      , SL.csLabNonce = SL.NeutralNonce
      }
   where
    nonce = tpraosInitialNonce tpraosParams
  ```
  `PrtclState`'s field order is **operational-certificate counters, evolving nonce, candidate nonce** —
  `PrtclState !(Map (KeyHash BlockIssuer) Word64) !Nonce !Nonce`
  (`cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Prtcl.hs:67-75`) — so
  `ChainDepState` has **six** leaf fields, not five, and they are seeded three different ways: three nonce slots
  (`PrtclState`'s evolving and candidate nonces, and `ticknStateEpochNonce`) get the genesis-hash-derived `nonce`;
  two (`ticknStatePrevHashNonce` and `csLabNonce`) are explicitly `NeutralNonce`; and the sixth, the counter map,
  is **not neutral either** — at the mainnet Byron→Shelley boundary it is `Map.empty`
  (`CanHardFork.hs:362`), whereas a network started from a pure Shelley genesis seeds one **zero** counter per
  genesis delegate: `ocertIssueNos = Map.fromList (fmap (\(GenDelegPair hk _) -> (coerceKeyRole hk, 0)) (Map.elems
  genDelegs))` (`cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/API.hs:455-475`). Empty
  and all-zeros behave the same for the first block from each issuer, but they are different values and serialise
  differently. A reimplementer who seeds all nonce-shaped fields uniformly from the genesis hash gets two of the
  six wrong; one who reuses the pure-Shelley `initialChainDepState` at the *mainnet* boundary gets the sixth
  wrong.

### HFK-39: The node's default maximum supported protocol version is hardcoded to 11 (Conway) unless an experimental-hardforks configuration flag is set, in which case 12 (Dijkstra) is announced
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `maxMajorProtVer` bounds which headers the node accepts, so announcing pv 12 unconditionally accepts blocks a reference node refuses
- **Applies to**: Conway → Dijkstra (protocol version 11 → 12)
- **Behaviour**: `cardanoProtocolVersion = if npcExperimentalHardForksEnabled then ProtVer (natVersion @12) 0 else
  ProtVer (natVersion @11) 0` — this value becomes `maxMajorProtVer` for the whole node (used to construct
  `TPraosParams`/`PraosParams` and to bound what protocol version the node will itself support/signal readiness
  for). Without the experimental flag set, the node behaves as if Dijkstra (PV12) does not exist, regardless of
  what `dijkstra-genesis.json` says.
- **Naive-implementation trap**: Assuming any node that has a `DijkstraGenesis`/`dijkstra-genesis-file` configured
  will automatically support/announce PV12. It won't, unless the separate experimental-hardforks switch is also on
  — the presence of genesis config and the presence of max-supported-protocol-version are two independent gates.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:192-194` (context read at
  `:159-195`)
  ```haskell
  , Consensus.cardanoProtocolVersion = if npcExperimentalHardForksEnabled
                                       then ProtVer (natVersion @12) 0
                                       else ProtVer (natVersion @11) 0
  ```
- **Consequence if wrong**: A reimplementation that always supports the highest compiled-in protocol version
  regardless of a config flag would announce/accept PV12 blocks/behaviour in situations where a real
  correctly-configured mainnet node would refuse to, causing an interop mismatch during the Dijkstra rollout
  window specifically.
- **Test vector**: The configuration key is `ExperimentalHardForksEnabled`
  (`cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:659-668`), a plain boolean defaulting to
  `False` via `fromMaybe False mValue`; the old spelling `TestEnableDevelopmentHardForkEras` is not accepted on its
  own — supplying it with a value that differs from `ExperimentalHardForksEnabled` (including when the latter is
  absent) fails the parse with "TestEnableDevelopmentHardForkEras has been renamed to
  ExperimentalHardForksEnabled in the configuration file" (`:665-666`). `mainnet-config.json` contains no such key,
  so mainnet runs with `False`. With it `False`: the Dijkstra protocol section is not even parsed
  (`POM.hs:359`, `if npcExperimentalHardForksEnabled hfp then Just <$> parseDijkstraProtocol v else pure Nothing`),
  `Dijkstra.emptyDijkstraGenesis` is used instead (`Protocol/Cardano.hs:137-139`), and
  `cardanoProtocolVersion = ProtVer 11 0` — even if a valid `dijkstra-genesis.json` is supplied.
- **Existing golden data**: NONE dedicated (config-flag-gated node behaviour, not ledger-state behaviour).

### HFK-40: REFUTED — `readGenesisMaybe` is dead code, and nothing pins the node's maximum protocol version to 8 when a Conway genesis file is absent
- **Severity**: REFUTED
- **Verified**: REFUTED by review 2026-09-03
- **Deviation**: n/a — refuted
- **Applies to**: Babbage → Conway node configuration — recorded here as a disproved claim so it is not
  reimplemented as a genesis-less Conway fallback
- **Behaviour**: **The disproved claim** was: "when no `conway-genesis-file` is configured, the node fabricates a
  dummy `ConwayGenesis`, hashes it via CBOR serialisation, and pins the max protocol version to 8 (Babbage) to
  prevent an accidental hard fork." The code quoted for it is real, but four facts falsify what it is said to do.

  1. `readGenesisMaybe` has **no caller**. Searching `cardano-node` for the name matches only its own definition
     and export in `Cardano/Node/Protocol/Conway.hs:10,44-56`, plus the identically uncalled Dijkstra analogue in
     `Cardano/Node/Protocol/Dijkstra.hs:8,28-36`.
  2. The Conway genesis file is **mandatory**. The field is unconditional —
     `npcConwayGenesisFile :: !GenesisFile` (`Cardano/Node/Types.hs:238`) — and it is read with a strict `.:`:
     `npcConwayGenesisFile <- v .: "ConwayGenesisFile"` (`Cardano/Node/Configuration/POM.hs:642`). A configuration
     lacking that key fails to parse, so the "no Conway genesis file" state this finding described does not exist.
  3. The live path is `Conway.readGenesis` — i.e. `readGenesisAny`, the raw-file-bytes rule of HFK-37 — at
     `Cardano/Node/Protocol/Cardano.hs:132-135`. `readGenesisMaybe` is not on it.
  4. Even inside the dead function, `protocolVerson = L.natVersion @8` is only the *serialisation* version passed
     to `L.serialize` in order to hash the dummy value; it selects a CBOR encoding and nothing else. The node's
     maximum protocol version is computed independently at `Cardano/Node/Protocol/Cardano.hs:192-194` from
     `npcExperimentalHardForksEnabled` (HFK-39), and no code path reads a cap out of this function.

  The "restrict the max protocol version to 8" sentence exists only in prose — the comment above the function
  (`Conway.hs:40-43`) and the field comment at `Types.hs:239-241`, both leftovers from the 9.0 rollout when Conway
  genesis values were not ready. Taking a number out of a comment and recording it as behaviour is precisely the
  hazard this catalogue exists to prevent, and this entry is kept as the worked example of it.
- **Naive-implementation trap**: The useful instruction is the inverse of the original one: do **not** implement a
  genesis-less Conway fallback, and do not implement a third genesis-hashing scheme for it (there are two, HFK-36
  and HFK-37). Conway genesis is required; if it is missing, fail at config-parse time. The Dijkstra section
  genuinely is optional, but its absence is handled by `Dijkstra.emptyDijkstraGenesis` used directly at
  `Cardano.hs:137-139` — again not by `readGenesisMaybe`.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Types.hs:238`
  ```haskell
  npcConwayGenesisFile     :: !GenesisFile
  ```
  `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:641-642`
  ```haskell
  parseConwayProtocol v = do
    npcConwayGenesisFile     <- v .:  "ConwayGenesisFile"
  ```
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:132-135`
  ```haskell
  (conwayGenesis, _conwayGenesisHash) <-
    firstExceptT CardanoProtocolInstantiationConwayGenesisReadError $
      Conway.readGenesis npcConwayGenesisFile
                              npcConwayGenesisFileHash
  ```
  and the dead function itself, with its misleading comment, at
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Conway.hs:40-56`.
- **Consequence if wrong**: None in the original direction — there is no such behaviour to conform to. The cost of
  believing it: a reimplementation grows a fallback branch the reference never takes and may cap its own maximum
  protocol version at 8, refusing to follow mainnet past Babbage.
- **Test vector**: A node configuration with no `ConwayGenesisFile` key must be **rejected at parse time**, not
  silently defaulted to a fabricated genesis. A configuration with a valid `ConwayGenesisFile` and no
  `ExperimentalHardForksEnabled` key must yield `cardanoProtocolVersion = ProtVer 11 0` (HFK-39) — never 8.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.json` (carries `ConwayGenesisFile`
  and `ConwayGenesisHash`, and no experimental-hard-forks key).

### HFK-41: `EraParams`/`SafeZone` — the consensus-side horizon that bounds when wall-clock↔slot translation is safe, and why it must be a *double* safe zone
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the safe zone decides how far past the tip slot/time translation is defined, which header validation and the Plutus time context both read
- **Applies to**: All eras; the mechanism that governs whether a future hard-fork boundary's exact epoch is "known"
  or must be predicted
- **Behaviour**: `EraParams { eraEpochSize, eraSlotLength, eraSafeZone, eraGenesisWin, eraPerasRoundLength }` is the
  per-era record consensus uses for its `HardFork.History` slot/time-conversion summary. `SafeZone` is either
  `StandardSafeZone !Word64` (a number of slots from the ledger tip within which the hard fork is *guaranteed* not
  to happen, so era params can be safely extrapolated past the tip) or `UnsafeIndefiniteSafeZone` (pretend the era
  never ends — used for a "-only" chain config, e.g. `byronEraParamsNeverHardForks`/`shelleyEraParamsNeverHardForks`,
  which must never be used for the real multi-era Cardano chain). The module's own design-rationale comment states
  explicitly *why* the safe zone must be a double margin: converting time↔slot must be based only on update
  proposals that are already *certain* (unrollbackable), and the safe zone must additionally be long enough to
  evaluate `k` (or `k+1`) headers of a competing fork — "we need a double safe zone after an update proposal has
  been confirmed" — giving "a safe zone of `2k` slots for Byron, and (probably) a safe zone of `3k/f` slots for
  Shelley," which is exactly `SL.computeStabilityWindow` (HFK-11's `stabilityWindow`, *not* HFK-11's doubled
  point-of-no-return). Concretely, per-era construction:
  - Byron: `eraSafeZone = StandardSafeZone (2 * k)` (mainnet: `2*2160 = 4320` slots)
  - Shelley (and every Shelley-based era, Allegra through Conway): `eraSafeZone = StandardSafeZone stabilityWindow`
    where `stabilityWindow = SL.computeStabilityWindow k asc` (mainnet: `129600` slots — the *undoubled* `3k/f`
    value, distinct from HFK-11's `2*stabilityWindow = 259200`-slot PPUP point-of-no-return)
  - `eraGenesisWin` (the separate Genesis-mode "genesis window") is set to the *same* value as `eraSafeZone`'s
    slot count in both cases (`GenesisWindow (2*k)` for Byron, `GenesisWindow stabilityWindow` for Shelley-based).
- **Naive-implementation trap**: (a) Conflating this consensus-level `SafeZone` (single `stabilityWindow`, used to
  bound *predictive* slot/time conversion) with the ledger-level PPUP point-of-no-return (HFK-11, *double*
  `stabilityWindow`, used to decide whether an `Update` proposal is still acceptable this epoch) — they are
  numerically different (129600 vs 259200 on mainnet) despite both being called "stability window"-adjacent
  concepts and computed from the same `computeStabilityWindow` function. (b) Using `UnsafeIndefiniteSafeZone` for
  a real multi-era chain config instead of only for a deliberately single-era-only test/dev chain — doing so would
  make the reimplementation always assume "no hard fork is coming," breaking its ability to correctly translate
  slots/times near a real upcoming boundary.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/History/EraParams.hs:139-149,179-210`
  (full `EraParams`/`SafeZone` definitions and the design-rationale comment at `:68-136`, worked constants quoted
  at `:132-134`: *"a safe zone of `2k` slots for Byron, and (probably) a safe zone of `3k/f` slots for Shelley"*),
  `ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Ledger.hs:325-343`
  ```haskell
  byronEraParams genesis =
    HardFork.EraParams
      { eraEpochSize = fromByronEpochSlots $ Gen.configEpochSlots genesis
      , eraSlotLength = fromByronSlotLength $ genesisSlotLength genesis
      , eraSafeZone = HardFork.StandardSafeZone (2 * k)
      , eraGenesisWin = GenesisWindow (2 * k)
      , eraPerasRoundLength = HardFork.NoPerasEnabled
      }
   where
    k = unNonZero $ maxRollbacks $ genesisSecurityParam genesis
  ```
  `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:164-181`
  ```haskell
  shelleyEraParams genesis proxyEra =
    HardFork.EraParams
      { eraEpochSize = SL.sgEpochLength genesis
      , eraSlotLength = mkSlotLength $ SL.fromNominalDiffTimeMicro $ SL.sgSlotLength genesis
      , eraSafeZone = HardFork.StandardSafeZone stabilityWindow
      , eraGenesisWin = GenesisWindow stabilityWindow
      , eraPerasRoundLength = getShelleyEraPerasRoundLength proxyEra
      }
   where
    stabilityWindow =
      SL.computeStabilityWindow
        (unNonZero $ SL.sgSecurityParam genesis)
        (SL.sgActiveSlotCoeff genesis)
  ```
- **Consequence if wrong**: A reimplementation that gets the safe-zone width wrong will either (a) refuse to
  predict slot/time conversions for blocks that are in fact safely within the real safe zone (overly conservative,
  functional but wasteful/incompatible with tooling expecting the standard horizon), or (b) confidently predict
  wall-clock times for slots that could still be invalidated by an as-yet-unconfirmed hard fork, producing wrong
  answers that later have to be silently revised — a correctness hazard for anything that caches slot↔time
  conversions across the boundary.
- **Test vector**: Byron mainnet safe zone = `2*2160 = 4320` slots from the tip; Shelley-based-era mainnet safe
  zone = `129600` slots from the tip (both derived purely from `k`/`f` in the respective genesis file, no
  extra config needed).
- **Existing golden data**: NONE dedicated found in this pass; behaviour is exercised indirectly by consensus's
  `HardFork.History` test suite (not enumerated here).

### HFK-42: `TriggerHardForkAtVersion` on mainnet always equals the next era's `eraProtVerLow` — and the Shelley-side HFC additionally waits for `k` *blocks* (not slots) past the PPUP voting deadline before it will report the transition epoch to the Hard Fork Combinator as certain
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the trigger version and the `k`-blocks wait decide the epoch at which Bean changes era, hence which rules it applies
- **Applies to**: Every Shelley-based era boundary (Shelley→Allegra→Mary→Alonzo→Babbage→Conway→Dijkstra)
- **Behaviour**: Two distinct facts, both consensus-side (not ledger-side):
  1. `toTriggerHardFork` maps `CardanoTriggerHardForkAtDefaultVersion` (the default, always used for real networks)
     to `TriggerHardForkAtVersion (SL.getVersion (L.eraProtVerLow @(ShelleyBlockLedgerEra blk)))` — i.e. on
     mainnet, the configured trigger version for each era transition is *always* that era's `ProtVerLow` from the
     Appendix table (e.g. Alonzo's trigger version is exactly `5`). `TriggerHardForkAtEpoch` (a hardcoded epoch,
     ignoring ledger state) is a test-only override.
  2. Reaching that on-chain major version is *necessary but not sufficient* for `singleEraTransition` to report a
     concrete `EpochNo` to the HFC. `shelleyTransition`'s `isTransition` additionally requires
     `guard $ shelleyAfterVoting >= fromIntegral k` — `shelleyAfterVoting` is a `Word32` counter, persisted in
     `ShelleyTransitionInfo`, that increments by exactly 1 for every *block* applied once
     `blockSlot blk >= votingDeadline` (the PPUP point-of-no-return from HFK-11) within the epoch that decided the
     winning `PParams`. Only once `k` (not `2k`, not `stabilityWindow`) blocks have been built on top of that
     point does consensus treat the future transition epoch as settled and communicate it onward; before that, the
     ledger view is `Nothing` (unknown), and slot/time predictions for the future rely purely on the `SafeZone`
     mechanism (HFK-41).
- **Naive-implementation trap**: (a) Assuming the hard fork "happens" the instant the on-chain `PParams`'
  `protocolVersion` field shows the new major version — it doesn't; consensus additionally requires `k` blocks of
  burial past the voting deadline before it will even *commit* to an `EpochNo` for the transition. (b) Confusing
  this `k`-*blocks* threshold with HFK-11's `2*stabilityWindow`-*slots* PPUP deadline or HFK-41's
  `stabilityWindow`-*slots* consensus safe zone — all three are different quantities gating different decisions
  (can-still-propose vs. can-predict vs. can-commit).
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:476-486`
  ```haskell
  toTriggerHardFork = \case
    CardanoTriggerHardForkAtDefaultVersion ->
      TriggerHardForkAtVersion $
        SL.getVersion (L.eraProtVerLow @(ShelleyBlockLedgerEra blk))
    CardanoTriggerHardForkAtEpoch epochNo ->
      TriggerHardForkAtEpoch epochNo
  ```
  `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/ShelleyHFC.hs:218-224`
  ```haskell
  isTransition :: ShelleyLedgerUpdate era -> Maybe EpochNo
  isTransition (ShelleyUpdatedPParams maybePParams newPParamsEpochNo) = do
    SL.SJust pp <- Just maybePParams
    let protVer = pp ^. SL.ppProtocolVersionL
    transitionMajorVersion <- SL.mkVersion transitionMajorVersionRaw
    guard $ SL.pvMajor protVer == transitionMajorVersion
    guard $ shelleyAfterVoting >= fromIntegral k
    return newPParamsEpochNo
  ```
  `ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:695-699`
  ```haskell
  shelleyAfterVoting =
      -- We count the number of blocks that have been applied after the
      -- voting deadline has passed.
      (if blockSlot blk >= votingDeadline then succ else id) $
        shelleyAfterVoting tickedShelleyLedgerTransition
  ```
  and the field doc at `:299-302` (`-- | The number of blocks in this epoch past the voting deadline`).
- **Consequence if wrong**: A reimplementation that reports "the transition will happen at epoch E" as soon as it
  sees the winning `PParams` update (without the `k`-blocks-of-burial wait) risks announcing a transition epoch
  that is still subject to rollback — if a competing fork without that block wins, the "certain" transition epoch
  it already told downstream consumers about was wrong, violating the HFC's monotonicity assumption (HFK-41's
  design comment: "we insist that time conversions must be based on update proposals that are certain").
- **Test vector**: Synthetic and offline-checkable, rather than "the real Alonzo boundary". Take a Shelley-based
  ledger state whose `nextEpochUpdatedPParams` already carries the trigger major version. Apply `k − 1 = 2159`
  blocks with `blockSlot >= votingDeadline` (`Ledger.hs:720-721`, the `2 * stabilityWindow` deadline of HFK-11) →
  `singleEraTransition` must be `Nothing`; apply the 2160th → it must be `Just (E+1)`; then tick into epoch `E+1`
  and the counter must reset to `0` (`Ledger.hs:553-557`, "The voting resets each epoch"), so a state that had not
  reached `k` before the boundary starts counting again. A `PotentialPParamsUpdate` (undecided) must never report
  at all: `pparamsUpdate` reports `SL.nextEpochUpdatedPParams`
  (`ouroboros-consensus/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Inspect.hs:56-60`),
  which is `knownFuturePParams`, which answers `Just` only for `DefinitePParamsUpdate`
  (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/State/Governance.hs:111-114,131-133`).
- **Existing golden data**: NONE dedicated; exercised indirectly by
  `ouroboros-consensus-cardano/src/unstable-cardano-testlib/Test/ThreadNet/Infra/ShelleyBasedHardFork.hs` (not
  individually catalogued here).

### HFK-43: Byron's consensus-side hard-fork trigger accepts a candidate by *either* of two independent stability paths — 2k *slots* (the ledger's own verdict) or k *blocks* — a third and fourth threshold distinct from the ledger's `4k`-slot/4-of-7-key confirmation rule (HFK-19/20)
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — consensus also accepts a candidate the Byron ledger already calls stable at 2k slots
- **Deviation**: MUST-INHERIT — the two acceptance paths decide when the Byron→Shelley transition epoch is reported, hence when the era changes
- **Applies to**: Byron → Shelley specifically
- **Behaviour**: The Byron *ledger* (`cardano-ledger`) only adopts a new protocol version once a candidate is
  confirmed `4k` slots deep (HFK-19) by a genesis-key endorsement threshold (HFK-20) — but that adoption is itself
  still subject to rollback until buried further. `byronTransition` therefore does not simply re-check the ledger;
  it branches on how the Byron ledger *inspection* classifies the candidate, and **either** branch is sufficient:
  1. `UpdateStableCandidate adoptedIn` → the epoch is returned immediately, with the comment "If the Byron ledger
     thinks it's stable, it's _definitely_ stable" (`ByronHFC.hs:186-188`). The inspection assigns this
     classification when `depth >= stableAfter` with
     `stableAfter = CC.unSlotCount $ CC.kSlotSecurityParam k` (`Byron/Ledger/Inspect.hs:119`, used by `isStable` at
     `:124-133` and applied at `:205-207`), and `kSlotSecurityParam = SlotCount . (*) 2 . unBlockCount`
     (`Cardano/Chain/ProtocolConstants.hs:18-19`) — a genuine **2k-slot** rule, not a restatement of the block rule.
  2. `UpdateCandidate _becameCandidateSlotNo adoptedIn` → not yet stable by the ledger's slot measure, so consensus
     applies its own **k-blocks** test, `isReallyStable (BlockNo bno) = distance >= CC.unBlockCount k`
     (`ByronHFC.hs:222-227`), where `distance` runs from the chain tip's block number back to the block in which
     the candidate became a candidate (`ByronTransitionInfo`, populated per block, because the Byron ledger — per
     the module's own comment — "does not record any information about past updates to the protocol parameters").
  Anything else (`_otherwise`) is `mzero`. So consensus reports the transition as soon as the candidate is *either*
  2k slots old *or* k blocks deep, whichever happens first. The design comment's "we will report the EpochNo of the
  transition as soon as it's `2k` (not `4k`!) deep" names the first path; the block-number reasoning quoted below
  explains why the second exists (a slot-based verdict is not itself stable under a switch to a denser fork, so
  consensus needs a measure that cannot be revised). Note also that the `4k` in `Inspect.hs:120`
  (`takesEffectAfter = kUpdateStabilityParam k`) is neither of these two: it is the ledger's adoption delay of
  HFK-19.
- **Naive-implementation trap**: (a) Implementing only the `k`-blocks path and treating the "2k slots" comment as
  a loose restatement of it. They are two different acceptance conditions in an OR, over two different quantities
  (slots vs block count), decided in two different repositories; an implementation with only the block path reports
  the transition *later* than the reference whenever 2k slots elapse before k blocks are produced, which is the
  normal case on a chain with empty slots. (b) Conflating either of
  them with the ledger-level `4k`-slot *confirmation* check (HFK-19, which governs when the Byron ledger flips
  `adoptedProtocolVersion`). Three thresholds — `k` blocks, `2k` slots, `4k` slots — gate three different
  decisions.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/ByronHFC.hs:145-152`
  ```
  Now, if this is changing the major version of the protocol, then this actually
  indicates the transition to Shelley, and the Byron 'applyChainTick' won't
  actually happen. Instead, in 'singleEraTransition' we will report the
  'EpochNo' of the transition as soon as it's @2k@ (not @4k@!) deep: in other
  words, as soon as it is stable; at this point, the HFC will do the rest.
  ```
  the two-path branch itself at `:179-193`
  ```haskell
  isTransitionToShelley update = do
    guard $ CC.Update.pvMajor version == shelleyMajorVersion
    case Byron.Inspect.protocolUpdateState update of
      Byron.Inspect.UpdateCandidate _becameCandidateSlotNo adoptedIn -> do
        becameCandidateBlockNo <- Map.lookup version transitionInfo
        guard $ isReallyStable becameCandidateBlockNo
        return adoptedIn
      Byron.Inspect.UpdateStableCandidate adoptedIn ->
        -- If the Byron ledger thinks it's stable, it's _definitely_ stable
        return adoptedIn
      _otherwise ->
        -- The proposal isn't yet a candidate, never mind a stable one
        mzero
  ```
  the ledger-side classification at
  `ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Ledger/Inspect.hs:119,124-133,205-207`
  ```haskell
  stableAfter = CC.unSlotCount $ CC.kSlotSecurityParam k
  ...
  isStable slotNo = depth >= stableAfter
  ...
          if not (isStable slot)
            then UpdateCandidate slot (cpuEpoch slot)
            else UpdateStableCandidate (cpuEpoch slot)
  ```
  `:212-227`
  ```haskell
  -- Rather than trying to analyse this subtle problem, we instead base
  -- stability on block numbers; after the block is `k` deep, we know for sure
  -- that it is stable, and moreover, no matter which chain we switch to, that
  -- will remain to be the case.
  ...
  isReallyStable :: BlockNo -> Bool
  isReallyStable (BlockNo bno) = distance >= CC.unBlockCount k
   where
    distance :: Word64
    distance = case byronLedgerTipBlockNo state of
      Origin -> bno + 1
      NotOrigin (BlockNo tip) -> tip - bno
  ```
- **Consequence if wrong**: Reporting the Byron→Shelley transition epoch prematurely (before `k`-blocks settlement)
  risks the reimplementation committing to a wrong `EpochNo` that a real node would still treat as rollback-prone;
  reporting it too late diverges from when the real network's nodes start relying on the known transition point
  for slot/time predictions past the safe zone.
- **Test vector**: mainnet parameters (`k = 2160`, so `2k = 4320` slots). Take a protocol-version-2 candidate that
  became a candidate in the block at slot `S`. Three cases:
  - tip at slot `S + 4320` with fewer than 2160 blocks since → `Just epoch`, via the **slot** path
    (`UpdateStableCandidate`);
  - tip at slot `S + 4319` with at least 2160 blocks since → `Just epoch`, via the **block** path
    (`UpdateCandidate` + `isReallyStable`);
  - tip at slot `S + 4319` with 2159 blocks since → `Nothing`.
  An implementation with only the block path fails the first case; one with only the slot path fails the second.
- **Existing golden data**: NONE dedicated; this is exactly the mainnet epoch-208 transition, extensively covered
  by real chain history but not by a small in-repo golden fixture.

### HFK-44: `NonZero`'s non-zero invariant is enforced only at decode time, not at construction time, and the wrapper is wire-transparent (no CBOR/JSON envelope)
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `securityParam: 0` must be a genesis-parse failure, and the field must encode as a bare integer
- **Applies to**: Every genesis field typed `NonZero a` — notably `ShelleyGenesis.sgSecurityParam :: !(NonZero Word64)` (HFK-05's `k`) and `UpgradeDijkstraPParams.udppRefScriptCostStride :: HKD f (NonZero Word32)`
- **Behaviour**: `newtype NonZero a = NonZero {unNonZero :: a}` derives its `EncCBOR`/`ToCBOR`/`ToJSON` instances
  `newtype`-transparently, so a `NonZero Word64` is encoded on the wire as a bare integer — no tag, no wrapper
  array, nothing distinguishing it from a plain `Word64`. Its `DecCBOR`/`FromCBOR`/`FromJSON` instances all funnel
  through `nonZeroM`, which `fail`s the parse if the decoded value is zero ("Encountered zero while trying to
  construct a NonZero value"). The `NonZero` constructor itself, however, is exported (`unsafeNonZero`/direct
  pattern use), so in-process construction can trivially bypass the invariant — only the *decode* path enforces it.
  A `Ratio`-valued `NonZero` (used for e.g. `PositiveUnitInterval`-style genesis fields) judges zero-ness by
  numerator alone (`isZero = isZero . numerator`), ignoring the denominator. The `/.` operator
  (`x /. y = x / unNonZero y`) exists specifically so that division by a `NonZero` divisor is statically total —
  this is exactly what makes `computeStabilityWindow`'s `ceiling $ (3 * fromIntegral k) /. f` (HFK-11) total: the
  genesis-time `NonZero`/`PositiveUnitInterval` validation is load-bearing for all downstream stability-window
  arithmetic never encountering a division by zero.
- **Naive-implementation trap**: Two distinct mistakes. (1) Expecting the wrapper to show up in the genesis
  CBOR/JSON encoding (it must not — round-tripping must emit the bare number, no envelope, or the encoding won't
  match cardano-node's). (2) Treating `"securityParam": 0` in a genesis file as an acceptable-but-degenerate
  config value (defaulting or clamping it) instead of a hard genesis-parse failure — the real node refuses to even
  construct the `ShelleyGenesis` value.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes/NonZero.hs:76-78,99-100,102-109,126-129,158-161`
  ```haskell
  newtype NonZero a = NonZero {unNonZero :: a}
    deriving (Show)
    deriving newtype (Eq, Ord, EncCBOR, ToCBOR, ToJSON, NoThunks, NFData, Storable)

  instance HasZero a => HasZero (Ratio a) where
    isZero = isZero . numerator

  instance (Typeable a, DecCBOR a, HasZero a) => DecCBOR (NonZero a) where
    decCBOR = decCBOR >>= nonZeroM
  instance (HasZero a, FromCBOR a) => FromCBOR (NonZero a) where
    fromCBOR = nonZeroM =<< fromCBOR
  instance (FromJSON a, HasZero a) => FromJSON (NonZero a) where
    parseJSON v = parseJSON v >>= nonZeroM

  nonZeroM :: (HasZero a, MonadFail m) => a -> m (NonZero a)
  nonZeroM x
    | isZero x = fail "Encountered zero while trying to construct a NonZero value"
    | otherwise = pure $ NonZero x

  (/.) :: Fractional a => a -> NonZero a -> a
  x /. y = x / unNonZero y
  ```
- **Consequence if wrong**: A malformed genesis file (`securityParam: 0`) that cardano-node rejects outright at
  startup would instead be silently accepted (or fail differently, e.g. a runtime division-by-zero deep inside
  `computeStabilityWindow`) by a reimplementation that treats `NonZero` as a plain integer with deferred validation.
- **Test vector**: A Shelley genesis JSON with `"securityParam": 0` must fail to parse with exactly "Encountered
  zero while trying to construct a NonZero value", not produce a `ShelleyGenesis` value. Round-trip check: a
  genesis with `"securityParam": 2160` must re-encode the field as the bare integer `2160` in both JSON and CBOR.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/Serialisation/Golden/Genesis.hs` (Shelley genesis golden serialisation; not independently re-opened in this pass to confirm it pins the bare-integer encoding).

### HFK-45: Babbage→Conway ledger-state translation silently discards any still-pending genesis-key `ProposedPPUpdates` from the old PPUP mechanism
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the Chang #1 proposal *was* pending and *was* dropped; correctness rested on `sgsFuturePParams`
- **Deviation**: MUST-INHERIT — the dropped proposals and the carried `futurePParams` decide what the first Conway epoch enacts
- **Applies to**: Babbage → Conway boundary (the "Chang #1" hard fork)
- **Behaviour**: `translateGovState` builds the new `ConwayGovState` starting from `emptyGovState`, copying over
  only `curPParams`/`prevPParams`/`futurePParams` (already-decided parameter state, HFK-25-style translation) —
  it never reads the old era's `sgsCurProposals`/`sgsFutureProposals` (the genesis-key `ProposedPPUpdates` maps
  used by the pre-Conway `PPUP` mechanism, HFK-13/14). Committee and constitution are instead set unconditionally
  from the `ConwayGenesis` file's `cgCommittee`/`cgConstitution` (HFK-30) — there being no prior-era state to
  inherit them from.
- **Naive-implementation trap**: Carrying forward any pending genesis-key PPUP votes into Conway's `Proposals`
  (governance-action) structure, or treating them as some kind of automatically-converted `ParameterChange`
  proposal. Neither happens — they simply vanish at this boundary. On real mainnet this was **not** hypothetical:
  Chang #1 was itself triggered by a genesis-key `Update` bumping the protocol version 8 → 9, and the HFC
  translates the *un-ticked* last-Babbage state (`extendToSlot` runs before `tickOne` — HFK-49), so that very
  proposal was still in `sgsCurProposals`, with its votes, when the translation ran, and it *was* dropped. The drop
  was harmless only because the decided outcome had already been moved out of the proposal map: at the point of no
  return the `TICK` rule solidifies `sgsFuturePParams` from `PotentialPParamsUpdate` into `DefinitePParamsUpdate`
  (`solidifyNextEpochPParams`, `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Tick.hs:144-156`),
  `translateGovState` carries that value across into `cgsFuturePParams`
  (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:172,176`), and the first Conway
  `EPOCH` enacts it via `cgsCurPParamsL .~ nextEpochPParams govState0`
  (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:327`). Correctness at the real
  boundary rested entirely on that hand-off — not on the proposal map happening to be empty, which it was not.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:165-178`
  ```haskell
  translateGovState ctxt@ConwayGenesis {..} sgov =
    let curPParams = translateEra' ctxt (sgov ^. curPParamsGovStateL)
        prevPParams = translateEra' ctxt (sgov ^. prevPParamsGovStateL)
        futurePParams = translateEra' ctxt (sgov ^. futurePParamsGovStateL)
     in emptyGovState
          & cgsCurPParamsL .~ curPParams
          & cgsPrevPParamsL .~ prevPParams
          & cgsFuturePParamsL .~ futurePParams
          & cgsCommitteeL .~ SJust cgCommittee
          & cgsConstitutionL .~ cgConstitution
  ```
- **Consequence if wrong**: A reimplementation preserving stale PPUP proposals into Conway's `Proposals` store
  diverges the governance-action-ID space and ratification bookkeeping from every other node immediately after
  the hard fork.
- **Test vector**: Reconstruct the Chang #1 shape. Build a pre-boundary `ShelleyGovState BabbageEra` with (a) a
  non-empty `sgsCurProposals` holding the version-bump proposal and its votes, and (b)
  `sgsFuturePParams = DefinitePParamsUpdate pp` where `pp ^. ppProtocolVersionL == ProtVer 9 0`. After translation:
  `cgsProposals` must be empty; `cgsCommittee`/`cgsConstitution` must equal exactly the genesis file's values; and
  `cgsFuturePParams` must be the *translated* `DefinitePParamsUpdate` with `protocolVersion = 9.0`. Then run one
  Conway `NEWEPOCH`: `cgsCurPParams ^. ppProtocolVersionL` must be `ProtVer 9 0`. An implementation that drops the
  proposals but also loses `futurePParams` passes the first three assertions and fails the last — which is the
  whole point of the vector.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/golden/translations.cbor`
  (`Test.Cardano.Ledger.Conway.GoldenTranslation`); coverage of the "non-empty pending PPUP at boundary" case not
  confirmed — check `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Translation/TranslatableGen.hs`.

### HFK-46: Legacy pointer-address (`Ptr`) instant-stake balances have no representation in Conway and are silently dropped at the Babbage/Conway boundary
- **Severity**: CONSENSUS-CRITICAL (re-graded from VALIDITY by the 2026-09-03 review: instant stake feeds `computeDRepDistr`, hence ratification)
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — pointer stake feeds `computeDRepDistr` and therefore ratification
- **Applies to**: Babbage → Conway boundary, `UTxOState` translation
- **Behaviour**: `ShelleyInstantStake` (used through Babbage) carries two maps: `sisCredentialStake`
  (stake-credential-keyed) and `sisPtrStake` (legacy `Ptr`/pointer-address-keyed). `ConwayInstantStake` is a
  `newtype` around only `cisCredentialStake :: Map (Credential Staking) (CompactForm Coin)` — there is no field
  for pointer stake at all. The translation instance explicitly projects out only the credential map:
  `ConwayInstantStake . sisCredentialStake`.
- **Naive-implementation trap**: Tracking "instant stake" as a single generic map keyed however the previous era
  did, and either erroring on leftover `Ptr` entries or — worse — silently merging them into the credential map
  via some derived credential. Pointer addresses don't resolve to a `Credential Staking` in the same namespace, so
  any such merge would be semantically wrong; the correct behaviour is simply to drop them.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:180-190`,
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Stake.hs:57-60`,
  `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/State/Stake.hs:49-52`
  ```haskell
  instance TranslateEra ConwayEra UTxOState where
    translateEra ctxt us =
      pure UTxOState
        { ...
        , API.utxosInstantStake = ConwayInstantStake . sisCredentialStake $ API.utxosInstantStake us
        , ...
        }
  ```
  ```haskell
  data ShelleyInstantStake era = ShelleyInstantStake
    { sisCredentialStake :: !(Map.Map (Credential Staking) (CompactForm Coin))
    , sisPtrStake :: !(Map.Map Ptr (CompactForm Coin))
    }
  newtype ConwayInstantStake era = ConwayInstantStake
    { cisCredentialStake :: Map.Map (Credential Staking) (CompactForm Coin) }
  ```
- **Consequence if wrong**: `ConwayInstantStake` is the input to `computeDRepDistr`
  (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:301,397`), which produces the
  DRep stake distribution the `RATIFY` rule votes with. Merging ptr-stake into the credential map — or erroring
  instead of dropping — therefore changes voting power, changes which governance actions ratify, and changes the
  enacted `PParams`. That is a chain fork, not a local validity difference, whenever any legacy pointer-address
  UTxO still holds funds at the boundary.
- **Test vector**: Construct a pre-Conway `UTxOState` whose `utxosInstantStake` has a non-empty `sisPtrStake`
  (e.g. one entry mapping a `Ptr` to `CompactCoin 1000000`) and an empty `sisCredentialStake`; translate to
  Conway; the resulting `ConwayInstantStake`'s single map must be empty — the ptr-stake entry has no
  representation, not an error, not a merge.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/golden/translations.cbor` — coverage of a non-empty
  `sisPtrStake` case not confirmed; likely an undertested boundary if absent.

---

## Group F — protocol-version-gated behaviour inside an era (added by the 2026-09-03 review)

Every finding in this group was opened in the source during the adversarial review of this catalogue and was
absent from it. They share one shape, the one the appendix's methodology note describes: the switch is a runtime
`pvMajor` (or decoder-version) test inside code that is textually shared across era types, so none of them appears
in any `Translation.hs`, and none of them is a `hardfork*` predicate. A reimplementation organised strictly
"one code path per era" misses all of them.

### HFK-47: Conway has an intra-era `HARDFORK` rule that rewrites ledger state at protocol versions 10 and 11 — a hard fork inside an era, with no `TranslateEra` instance anywhere
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the `HARDFORK` rule rewrites ledger state once, at the exact pv 10 and pv 11 boundaries
- **Applies to**: Conway, at the epoch boundary on which the protocol version changes — on mainnet 9 → 10 (Plomin)
  and 10 → 11. Not an era boundary: Conway spans protocol versions 9–11, so no era translation runs at either.
- **Behaviour**: The Conway `EPOCH` rule compares the just-enacted `PParams`' protocol version against the previous
  one and, if they differ, runs a dedicated `HARDFORK` rule over the whole `EpochState`:
  `if curPv /= epochState1 ^. prevPParamsEpochStateL . ppProtocolVersionL then trans @(EraRule "HARDFORK" era) $
  TRC ((), epochState1, curPv) else pure epochState1`
  (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:371-375`). The rule dispatches on the
  **new** major version with `==`, not `>=`:
  - **PV 10 → `updateDRepDelegations`.** Every DRep's `drepDelegs` set is emptied and rebuilt from the accounts map,
    and any account whose `casDRepDelegation` names a DRep that is not registered has that delegation set to
    `Nothing`. This is the one-off repair of the reverse-delegation bookkeeping bug that PV9 deliberately preserved
    (HFK-52, ledger issue #4772).
  - **PV 11 → `populateVRFKeyHashes`.** `psVRFKeyHashes` is seeded by counting VRF key-hash occurrences across
    `psStakePools` *and* `psFutureStakePoolParams`, with a saturating `+1` per occurrence (`combine _ oldVal =
    fromMaybe oldVal $ mapNonZero (+ 1) oldVal`). Until this runs the map is empty.
  - Any other version → `id`.
- **Naive-implementation trap**: Believing that "what changes at a hard fork" is exactly "what the `TranslateEra`
  instances do". Two of the three protocol-version bumps inside Conway rewrite ledger state, and neither is
  reachable from any `Translation.hs`. A second trap follows from the `==`: the rule fires on the exact transition
  to 10 and the exact transition to 11, so an implementation that fast-forwards a chain, or that treats these as
  "PV ≥ 10" invariants to be maintained continuously, produces a different state than one that applies the rewrite
  once, at the boundary. (On a real chain `pvCanFollow`, HFK-13/15, makes skipping a major version impossible, so
  every boundary is hit exactly once.)
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/HardFork.hs:68-80`
  ```haskell
  hardforkTransition = do
    TRC (_, epochState, newPv) <- judgmentContext
    tellEvent $ ConwayHardForkEvent newPv
    let update
          | pvMajor newPv == natVersion @10 =
              esLStateL . lsCertStateL %~ updateDRepDelegations
          | pvMajor newPv == natVersion @11 =
              esLStateL . lsCertStateL . certPStateL %~ populateVRFKeyHashes
          | otherwise = id
    pure $ update epochState
  ```
  `:82-105` (`updateDRepDelegations`: `Map.map (\dRepState -> dRepState {drepDelegs = Set.empty})` first, then
  `Map.mapAccumWithKey adjustDelegations`, whose `(Nothing, _)` case sets
  `accountState & dRepDelegationAccountStateL .~ Nothing`), `:107-125` (`populateVRFKeyHashes`), and the trigger at
  `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:371-375`.
- **Consequence if wrong**: Two different divergences, both permanent. Skipping the PV10 rewrite leaves stale
  `drepDelegs` sets and dangling delegations to unregistered DReps, so DRep de-registration and delegation
  bookkeeping diverge from the first PV10 epoch onward. Skipping the PV11 rewrite leaves `psVRFKeyHashes` empty —
  and that map is exactly what the PV11 duplicate-VRF-key check reads
  (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:266,281`, the
  `hardforkConwayDisallowDuplicatedVRFKeys` predicate in the appendix), so a reimplementation would accept every
  pool registration the real network rejects for a duplicated VRF key.
- **Test vector**: Two, one per version. (1) Build a PV9 `EpochState` with an account whose `casDRepDelegation` is
  `Just (DRepCredential d)` for a `d` that is *not* in `vsDReps`, plus a registered DRep whose `drepDelegs` names a
  credential that no longer delegates to it. Cross a 9 → 10 boundary: the dangling account delegation must become
  `Nothing` and the stale `drepDelegs` entry must be gone, with `drepDelegs` now exactly the set of accounts that
  really delegate. (2) Build a PV10 state with two registered pools sharing one VRF key hash and one future pool
  param using a third. Cross a 10 → 11 boundary: `psVRFKeyHashes` must map the shared hash to `2` and the third to
  `1`; a subsequent registration reusing the shared hash must then fail.
- **Existing golden data**: NONE. `eras/conway/impl/golden/translations.cbor` covers the Babbage→Conway
  *translation* only and cannot exercise a rule that runs inside Conway.

### HFK-48: The input/reference-input disjointness check moves out of the `UTXO` rule at PV11 and becomes a PlutusV3-context-only check
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the check's scope changes at pv 11 in both directions, and so does the failure it raises
- **Applies to**: Conway. Enforced for every transaction at PV9–10; enforced only while building a PlutusV3 script
  context from PV11 on.
- **Behaviour**: `disjointRefInputs` fails a transaction whose `inputs` and `referenceInputs` intersect, but it is
  gated on both ends:
  `when (pvMajor (pp ^. ppProtocolVersionL) > eraProtVerHigh @BabbageEra && pvMajor (pp ^. ppProtocolVersionL) <
  natVersion @11) (failureOnNonEmpty common BabbageNonDisjointRefInputs)`
  (`cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:222-227`; `eraProtVerHigh
  @BabbageEra = 8`, so the window is exactly PV9 and PV10), invoked from the Babbage `UTXO` transition at `:371`.
  At PV11 that window closes and an equivalent check reappears somewhere else entirely: inside PlutusV3 script
  context translation, `when (pvMajor ltiProtVer >= natVersion @11) $ checkReferenceInputsNotDisjointFromInputs
  txBody` (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:521`), which yields a
  `ReferenceInputsNotDisjointFromInputs` **context error** (`:852-863`), not a UTxO predicate failure. The scope is
  therefore genuinely different from PV11 on: a transaction with overlapping inputs and reference inputs that
  carries no PlutusV3 script is *valid*, while one that does carry a PlutusV3 script fails during context
  translation.
- **Naive-implementation trap**: Implementing the check once, "in the UTxO rule, in Conway". That is right for two
  of Conway's three protocol versions and wrong for the third — in both directions. Keeping it in `UTXO` at PV11
  rejects transactions mainnet accepts; dropping it entirely at PV11 accepts PlutusV3 transactions mainnet rejects,
  and with the wrong error type at that.
- **Evidence**: `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:215-229`
  ```haskell
  disjointRefInputs pp inputs refInputs =
    when
      ( pvMajor (pp ^. ppProtocolVersionL) > eraProtVerHigh @BabbageEra
          && pvMajor (pp ^. ppProtocolVersionL) < natVersion @11
      )
      (failureOnNonEmpty common BabbageNonDisjointRefInputs)
  ```
  `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:521` and `:852-863`
  ```haskell
  checkReferenceInputsNotDisjointFromInputs txBody =
    case toList (txInputs `Set.intersection` refInputs) of
      (x : xs) -> Left . inject $ ReferenceInputsNotDisjointFromInputs @era $ x :| xs
      [] -> Right ()
  ```
- **Consequence if wrong**: Blocks are accepted or rejected differently from the network at exactly one of the two
  sides of the PV10→11 boundary, and the failure *type* differs even when the verdict agrees, which breaks any
  error-encoding interop on top of that.
- **Test vector**: One transaction, three protocol versions. Build a transaction whose `referenceInputs` and
  `inputs` share one `TxIn`, in a variant with no Plutus script and a variant spending a PlutusV3 script. At PV10
  both must fail with `BabbageNonDisjointRefInputs`. At PV11 the script-free variant must **succeed**, and the
  PlutusV3 variant must fail with a `ReferenceInputsNotDisjointFromInputs` context error naming that `TxIn`.
- **Existing golden data**: NONE dedicated.

### HFK-49: The hard-fork combinator translates the **un-ticked** old-era state and only then ticks it in the new era — every era-translation vector depends on this ordering
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — translating the un-ticked state fixes the input to every `TranslateEra` instance
- **Applies to**: Every era boundary; the precondition under which every finding in Group D is stated.
- **Behaviour**: `applyChainTickLedgerResult` for `HardForkBlock` does two things in a fixed order. First it
  *extends* the telescope — `extended = State.extendToSlot cfg slot st` — which is where translation happens; then
  it ticks each era's state with `hcizipWith proxySingle (tickOne ei slot evs) cfgs extended`. Translation is
  therefore applied to `currentState cur`, the last state of the old era *as the last old-era block left it*, with
  no new-epoch tick applied first: `extendToSlot`'s `howExtend` calls
  `translateLedgerStateWith f (History.boundEpoch currentEnd) . forgetLedgerTables . unFlip . currentState $ cur`.
  Whatever the old era's `TICK`/`EPOCH` would have done at that boundary is not visible to the translation; the
  first tick that runs after it is the *new* era's.
- **Naive-implementation trap**: Ticking the old era into the boundary epoch and translating the result — the
  intuitive order, since the fork happens "at an epoch boundary". It changes the input to every `TranslateEra`
  instance. The clearest casualty is HFK-45: the Chang #1 proposal is present in `sgsCurProposals` at translation
  time precisely because the old era never ticked; an implementation that ticks first would have already cleared
  the proposal map and would silently agree on the outcome for the wrong reason, then disagree on any boundary
  where the old era's epoch rule does something the new era's does not.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:164-207`
  ```haskell
  applyChainTickLedgerResult evs cfg@HardForkLedgerConfig{..} slot (HardForkLedgerState st) =
    sequenceHardForkState
      ( hcizipWith proxySingle (tickOne ei slot evs) cfgs extended )
    ...
   where
    extended :: HardForkState (Flip LedgerState DiffMK) xs
    extended = State.extendToSlot cfg slot st
  ```
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/State.hs:219-259`
  (`extendToSlot`, and `whenExtend`'s use of `singleEraTransition'` to decide whether the boundary is crossed) and
  `:296-305`
  ```haskell
  currentState =
      let cur' =
            translateLedgerStateWith f (History.boundEpoch currentEnd)
              . forgetLedgerTables
              . unFlip
              . currentState
              $ cur
  ```
- **Consequence if wrong**: Every translated field can differ, because the *input* to translation differs. The
  divergence appears in the first block of the new era and is not recoverable.
- **Test vector**: Build a last-Babbage `NewEpochState` in which the old era's epoch rule would visibly change
  something the translation copies — e.g. a non-empty `sgsCurProposals` plus a `DefinitePParamsUpdate` in
  `sgsFuturePParams` (HFK-45). Translate across the boundary: the Conway state must show the *pre-tick* values
  (proposals dropped rather than enacted-then-dropped; `cgsCurPParams` still the old era's, with the new values
  arriving only when the first Conway `EPOCH` runs).
- **Existing golden data**: NONE dedicated; implied by every `translations.cbor` fixture, which stores un-ticked
  source states.

### HFK-50: Block-level reference-script size is measured against the block-start UTxO up to PV10 and against a UTxO that grows with each transaction from PV11
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the block-start versus accumulating UTxO decides whether a block near the reference-script limit is accepted
- **Applies to**: Conway (`BBODY`), PV ≤ 10 vs PV ≥ 11
- **Behaviour**: `validateBodyRefScriptsSizeTooBig` rejects a block whose total reference-script size exceeds
  `ppMaxRefScriptSizePerBlockG`. How the total is computed switches on the live major version:
  ```haskell
  totalRefScriptSizeInBlock protVer txs (UTxO utxo)
    | pvMajor protVer <= natVersion @10 =
        getSum $ foldMap' (Monoid.Sum . txNonDistinctRefScriptsSize (UTxO utxo)) txs
    | otherwise =
        snd $ F.foldl' accum (utxo, 0) txs
  ```
  At PV ≤ 10 every transaction is measured against the **block-start** UTxO, so a reference input pointing at an
  output *created earlier in the same block* resolves to nothing and contributes zero. At PV ≥ 11 the fold threads
  an accumulating UTxO, adding each transaction's outputs (or its collateral outputs when the transaction is
  phase-2 invalid) before measuring the next transaction, so intra-block reference scripts are counted. Both
  branches use the same per-transaction `txNonDistinctRefScriptsSize`, which counts a script once per reference,
  not once per distinct script.
- **Naive-implementation trap**: Implementing the PV11 accumulating fold and using it everywhere, on the reasoning
  that it is "obviously the right measurement". It is the right measurement and the wrong answer for PV9–10, where
  the reference implementation genuinely under-counts. Getting this backwards accepts or rejects whole blocks.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:351-380`
  ```haskell
      accum (!accUtxo, !accSum) tx =
        let updatedUtxo = accUtxo `Map.union` unUTxO toAdd
            toAdd
              | Phase2Valid <- tx ^. isPhase2ValidTxL = txouts $ tx ^. bodyTxL
              | otherwise = collOuts $ tx ^. bodyTxL
         in (updatedUtxo, accSum + txNonDistinctRefScriptsSize (UTxO accUtxo) tx)
  ```
  and `txNonDistinctRefScriptsSize` at
  `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/UTxO.hs:166-167`.
- **Consequence if wrong**: A block near the `maxRefScriptSizePerBlock` limit is accepted by one side and rejected
  by the other — an immediate chain fork on the first such block.
- **Test vector**: A two-transaction block. Transaction 1 creates an output carrying a reference script of `N`
  bytes; transaction 2 names that output as a reference input. At PV10 the block total must be the size
  contributed by transaction 1's own reference inputs only (transaction 2 contributes `0` for that input). At PV11
  the same block's total must additionally include `N`. Size the block so that only the PV11 total exceeds
  `maxRefScriptSizePerBlock`: it must be accepted at PV10 and rejected with `BodyRefScriptsSizeTooBig` at PV11.
- **Existing golden data**: NONE dedicated.

### HFK-51: The `HeaderProtVerTooHigh` check is switched off on every non-mainnet network until protocol version 12
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the gate reads the network id, so enforcing it everywhere rejects testnet blocks every reference node accepts
- **Applies to**: Conway `BBODY`, all networks; the gate reads the *network id* as well as the protocol version.
- **Behaviour**: A block whose header announces a major protocol version more than one above the current one is
  rejected with `HeaderProtVerTooHigh` — but only if `netId == Mainnet || curProtVerMajor >= natVersion @12`:
  ```haskell
  -- Disable protocol version check for testnets until we are in Dijkstra
  when (netId == Mainnet || curProtVerMajor >= natVersion @12) $
    failOnJust checkHeaderProtVerTooHigh $
      injectFailure . HeaderProtVerTooHigh @era
  ```
  The check itself computes `nextProtVerMajor <- succVersion curProtVerMajor` and fires when
  `bhProtVerMajor > nextProtVerMajor`, i.e. announcing "current + 1" is always fine and anything beyond it is not.
- **Naive-implementation trap**: Treating protocol-version gates as network-independent. This one is not: on
  preview/preprod at PV9–11 the check does not run at all, so a reimplementation that always enforces it rejects
  testnet blocks every Haskell node accepts. It is also not an era gate — `netId` comes from `Globals`, not from
  the ledger state.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:302-321` (the
  `checkHeaderProtVerTooHigh` helper at `:303-313`, `netId <- liftSTS $ asks networkId` at `:314`, the gate at
  `:319-321`, with the linked issue `cardano-ledger#5763` in the comment above it).
- **Consequence if wrong**: Valid testnet blocks are rejected (or, in the other direction, a mainnet node accepts a
  header announcing an impossible version). Mainnet behaviour is unaffected, which is what keeps this at VALIDITY
  rather than CONSENSUS-CRITICAL — but any conformance run against preview/preprod fixtures will trip on it.
- **Test vector**: With current `ProtVer 10 0`: a header announcing major `11` must be accepted on both mainnet and
  a testnet; a header announcing major `12` must be **rejected** with `HeaderProtVerTooHigh` on mainnet and
  **accepted** on a testnet. Repeat at current `ProtVer 12 0`: the testnet must now reject it too.
- **Existing golden data**: NONE dedicated.

### HFK-52: Before PV10, Conway's delegation rule deliberately preserves a known reverse-delegation bug — the flag is `pvMajor pv < 10`, passed in from the rule, and it is `False` everywhere else
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the preserved reverse-delegation bug is what pv 9 mainnet state contains, and it is the input to the pv 10 repair
- **Applies to**: Conway `DELEG`, protocol version 9 versus 10+
- **Behaviour**: `ConwayDelegCert` and `ConwayRegDelegCert` both call
  `processDelegationInternal (pvMajor pv < natVersion @10) ...`
  (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:290-291` and `:301`). That first
  argument is named `preserveIncorrectDelegation` and is documented in the source as "Preserve the buggy behavior
  where DRep delegations are not updated correctly (See #4772)". When it is `True`, re-delegating an existing
  account to a new DRep **adds** the account to the new DRep's `drepDelegs` without **removing** it from the old
  DRep's — the reverse index accumulates stale entries. When it is `False` (PV10+), the old entry is removed
  properly. The standalone `processDelegation` helper passes `False` unconditionally (`:318`), so this is the only
  place the buggy path is selected.
- **Naive-implementation trap**: Implementing the *correct* reverse-delegation update everywhere, which is what a
  from-scratch implementation naturally does. It diverges from mainnet for the whole of PV9. This is also the state
  that HFK-47's PV10 `HARDFORK` rewrite exists to repair, so getting PV9 "right" produces a *different* input to
  that rewrite and can survive the boundary as a lasting difference.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:288-301`
  ```haskell
          pure $
            processDelegationInternal
              (pvMajor pv < natVersion @10)
              internedCred
              (Just accountState)
              delegatee
              certState
  ```
  and the flag's use inside `processDelegationInternal` at `:322-370`
  ```haskell
    -- | Preserve the buggy behavior where DRep delegations are not updated correctly (See #4772)
    Bool ->
  ...
                | isNothing mAccountState || preserveIncorrectDelegation ->
                    certVStateL . vsDRepsL
                      %~ Map.adjust (drepDelegsL %~ Set.insert stakeCred) dRepCred
  ```
- **Consequence if wrong**: `drepDelegs` differs for any account that re-delegated during PV9. That set drives DRep
  de-registration cleanup, and it is the input to the PV10 rebuild (HFK-47).
- **Test vector**: At `ProtVer 9 0`: register account `A`, delegate it to DRep `X`, then re-delegate to DRep `Y`.
  `drepDelegs X` must **still contain** `A` and `drepDelegs Y` must contain `A`. Replay the identical sequence at
  `ProtVer 10 0`: `drepDelegs X` must be empty. Then cross a 9→10 boundary carrying the PV9 state: `drepDelegs X`
  must become empty there too (HFK-47).
- **Existing golden data**: NONE dedicated.

### HFK-53: Plutus script semantics are keyed on the live **major protocol version**, not on the era — builtin availability changes at 9, 10 and 11 inside Conway
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — builtin availability follows the live major version, so phase-2 validity depends on reading that and not the era
- **Applies to**: Alonzo onward, every major protocol version bump, including the ones inside an era.
- **Behaviour**: The ledger threads `pvMajor` — not the era — into every Plutus decision it delegates to
  `plutus-ledger-api`:
  - `mkSupportedPlutusRunnable (pvMajor protVer) plutusScript` when building the evaluation context
    (`cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:379`);
  - `pwcProtocolVersion = pvMajor ltiProtVer` in the `PlutusWithContext` handed to the evaluator
    (`cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:128`);
  - `isValidPlutusScript (pvMajor pv) plutusScript` when deciding whether a script is even well-formed
    (`cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:511`).
  Which builtins exist, and therefore whether a script deserialises and evaluates at all, is a function of that
  number. The set changes at protocol versions 9, 10 and 11 — three points *inside* the Conway era — under the
  control of `plutus-ledger-api`, a package outside the three repositories this catalogue covers.
- **Naive-implementation trap**: Selecting the Plutus semantics from the era (or from the era's `ProtVerLow`, which
  is where the *codec* version comes from — see `CBOR-79` in `01-cbor-serialisation.md`). Ledger rules and Plutus
  availability read the live `ppProtocolVersionL`; codecs read `eraProtVerLow`. Wiring one where the other belongs
  produces a system that is correct today (Conway's codec has no within-era change) and wrong at the first
  protocol-version bump that adds a builtin.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:379`
  ```haskell
  (mkSupportedPlutusRunnable (pvMajor protVer) plutusScript)
  ```
  `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:128`
  ```haskell
  { pwcProtocolVersion = pvMajor ltiProtVer
  ```
  `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:511`
  ```haskell
  Nothing -> isValidPlutusScript (pvMajor pv) plutusScript
  ```
  In all three the value read is `pp ^. ppProtocolVersionL` from the live `PParams`, never a type-level era
  constant.
- **Consequence if wrong**: A script that the network cannot run (its builtin does not exist yet at the current
  major version) is executed successfully by the reimplementation, or vice versa — phase-2 validity diverges, and
  with it the block.
- **Test vector**: Not constructible from these three repositories alone; it requires `plutus-ledger-api`'s
  builtin-availability table. The conformance requirement stated here is structural and *is* checkable: assert that
  the protocol version reached by script evaluation equals `pp ^. ppProtocolVersionL` of the *current* ledger state
  for a transaction validated at PV9, PV10 and PV11 in the same era, and that the three differ.
- **Existing golden data**: NONE in these repositories; `plutus-ledger-api`'s own conformance suite owns it.

### HFK-54: Ten CBOR decoders change shape at "PV9" and twenty at "PV12" — and none of them is named by a `hardfork*` predicate
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — a decoder gate decides whether a transaction or block deserialises at all
- **Applies to**: Conway (the `@9` gates) and Dijkstra (the `@12` gates). Because the decoder version at every
  network entry point is `eraProtVerLow @era` (`CBOR-79` in `01-cbor-serialisation.md`), these fire from the first
  block of the respective era, not part-way through it — but they are written as version tests, so a search for
  `hardfork*` predicates finds none of them.
- **Behaviour**: `ifDecoderVersionAtLeast (natVersion @n) newDecoder oldDecoder` selects between two decoders. Two
  clusters exist in the tree:
  - **`natVersion @9`, 10 sites**: `Alonzo/TxWits.hs:163,340,555,632,659,669,692,739,781` and `Mary/Value.hs:334` —
    the witness-set and multi-asset decoders become strict about duplicates and related malformations.
  - **`natVersion @12`, 20 sites**: `Allegra/Scripts.hs:155`; `Alonzo/TxAuxData.hs:219,220,222`;
    `Alonzo/Scripts.hs:730`; `Alonzo/TxWits.hs:342,561,612,626,694`; `Babbage/TxOut.hs:617`;
    `Conway/TxCert.hs:419`; `Conway/Governance/Procedures.hs:183,489,561,630,929,1038`; `Mary/Value.hs:308,331`.
    Note the spread: the Dijkstra *era* directory contains none of them — the switches live in the Allegra, Alonzo,
    Babbage, Conway and Mary modules that Dijkstra reuses.
- **Naive-implementation trap**: Concluding from `Dijkstra/Era.hs` (which has no `hardfork*` predicate, no
  `pvMajor` and no `natVersion` at all) that Dijkstra changes nothing structural. Twenty decoders change. The same
  reasoning applied to Conway misses ten more.
- **Evidence**: every site has the form `ifDecoderVersionAtLeast (natVersion @n) <strict decoder> <legacy
  decoder>`. The `@9` cluster:
  `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:163` (and `:340,555,632,659,669,692,739,781`),
  `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:334`. The `@12` cluster:
  `cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:155`,
  `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxAuxData.hs:219-222`,
  `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:730`,
  `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:342` (and `:561,612,626,694`),
  `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:617`,
  `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:419`,
  `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:183`
  (and `:489,561,630,929,1038`),
  `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:308` (and `:331`).
  The mechanism that supplies the version is `toPlainDecoder`/`eraDecoder` at `eraProtVerLow @era` (`CBOR-79`).
- **Consequence if wrong**: A transaction or block that the network refuses to decode is accepted, or vice versa —
  the strictest possible divergence, since it happens before any rule runs.
- **Test vector**: Owned by `01-cbor-serialisation.md`, which pins the byte-level behaviour of these gates. What
  belongs *here* is the era mapping: the same bytes must decode differently when read as Babbage versus Conway
  (the `@9` cluster) and as Conway versus Dijkstra (the `@12` cluster), with no dependence on the ledger's live
  protocol version.
- **Existing golden data**: see `01-cbor-serialisation.md`.

### HFK-55: On the genesis-bootstrap path, a non-empty `delegs`/`initialDReps` with `networkId == Mainnet` is a hard `error`, not an ignore
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MECHANISM-FREE — Bean must refuse the same mainnet configurations; the reference's partial-function `error` on read is a route, and a clean configuration failure will do
- **Applies to**: The `TransitionConfig` bootstrap path (`Cardano.Ledger.Conway.Transition`), mainnet only.
  Complements HFK-28, which covers the hard-fork path.
- **Behaviour**: Both Conway-genesis injection lenses are wrapped in a guard:
  `tcDelegsL = protectMainnetLens "ConwayDelegs" null $ tcConwayGenesisL . lens cgDelegs ...` and
  `tcInitialDRepsL = protectMainnetLens "InitialDReps" null $ ...`
  (`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Transition.hs:143-155`). `protectMainnetLens name
  isMainnetSafe` calls `protectMainnet`, which is
  `if g ^. tcNetworkIDG == Mainnet && not (isMainnetSafe m) then error $ "Injection of " ++ name ++ " is not
  possible on Mainnet" else m` (`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Transition.hs:378-399`).
  With `isMainnetSafe = null`, a non-empty `delegs` or `initialDReps` on mainnet is a partial-function `error` — an
  exception on *read*, at the point the lens is used, not a validation failure with a diagnosable type.
- **Naive-implementation trap**: Reading HFK-28's "these fields are ignored" as universal. They are ignored by the
  hard-fork translation and *fatal* on the bootstrap path. A reimplementation that quietly ignores them everywhere
  will happily boot a "mainnet" network from a genesis file the reference refuses to touch.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Transition.hs:389-399`
  ```haskell
  protectMainnet name g isMainnetSafe m =
    if g ^. tcNetworkIDG == Mainnet && not (isMainnetSafe m)
      then error $ "Injection of " ++ name ++ " is not possible on Mainnet"
      else m
  ```
  and the two wrapped lenses at
  `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Transition.hs:143-155`, consumed at `:88` and `:92`.
- **Consequence if wrong**: Divergent tooling behaviour on malformed mainnet genesis files. No ledger-state
  divergence on a well-formed one — mainnet's `conway-genesis.json` has neither key — hence INTEROP.
- **Test vector**: A `TransitionConfig` with `networkId = Mainnet` and one entry in `cgDelegs` must fail with
  `Injection of ConwayDelegs is not possible on Mainnet`; the same config with `networkId = Testnet` must succeed
  and inject the delegation. Repeat with `cgInitialDReps` and `InitialDReps`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-conway-genesis.json` (neither key present).

### HFK-56: A transaction that was already validated is fully re-validated after a **major** protocol-version bump, and only then
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — mempool re-application only; re-validating more often than the major-version test requires is safe, while caching across a major bump is not
- **Applies to**: Mempool re-application, every Shelley-based era
- **Behaviour**: `reapplyValidatedTx` compares the protocol version recorded in the cached `ValidatedTx` against the
  live one and branches:
  ```haskell
  reapplyValidatedTx globals env ledgerState vtx
    | pvMajor (vtProtocolVersion vtx) == pvMajor currentPv =
        internalReapplyValidatedTx globals env ledgerState vtx
    | otherwise =
        fst <$> internalApplyTxWithValidation ValidateAll globals env ledgerState (vtStAnnTx vtx ^. txStAnnTxG)
  ```
  Only the **major** component is compared — a minor bump keeps the fast path. On the fast path the static checks
  (witnesses, scripts, well-formedness) are skipped and the state-derived annotations in `StAnnTx` are reused; on
  the slow path everything is re-checked from scratch.
- **Naive-implementation trap**: Caching validation results across a hard fork, or (the opposite) re-validating on
  every re-application and calling it "just slower". The first is a correctness bug: rules genuinely change at a
  major bump (HFK-47 through HFK-54 are a list of them), so a transaction validated under the old version may be
  invalid under the new one. The second is only a performance difference, but it also loses the reuse of
  `StAnnTx`, whose annotations are state-derived and must be reconstructed rather than assumed.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:415-439`, with the
  intent stated in the function's own haddock: "If major protocol version has changed from when `ValidatedTx` was
  constructed, then full validation is triggered again."
- **Consequence if wrong**: The mempool carries transactions that are no longer valid across a hard fork and offers
  them to peers, or forges a block containing one. The chain does not fork over it — the block would simply be
  rejected — hence INTEROP rather than CONSENSUS-CRITICAL.
- **Test vector**: Validate a transaction at `ProtVer 9 0` and cache the result. Re-apply it against a state at
  `ProtVer 9 1`: the fast path must be taken (no re-validation). Re-apply the same cached result against a state at
  `ProtVer 10 0`: full validation must run, and a transaction that PV10 rejects must be rejected here even though
  it was cached as valid.
- **Existing golden data**: NONE dedicated.

### HFK-57: `OutputTooBigUTxO` measures the serialised value at the **live** major protocol version, so the 4000-byte limit tracks the encoding, not the era
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the 4000-byte limit is measured against an encoding chosen by the live major protocol version
- **Applies to**: Allegra `UTXO` and every later era that reuses it (the rule module is shared)
- **Behaviour**: `validateOutputTooBigUTxO` rejects any output whose value serialises to more than `maxValSize =
  4000 :: Int64` bytes, and it serialises with `version = pvMajor (pp ^. ppProtocolVersionL)`:
  ```haskell
  version = pvMajor (pp ^. ppProtocolVersionL)
  maxValSize = 4000 :: Int64
  outputsTooBig =
    filter
      ( \out ->
          let v = out ^. valueTxOutL
           in BSL.length (serialize version v) > maxValSize
      )
      (Map.elems outputs)
  ```
  The limit is a constant; the *measurement* is not. Any protocol-version bump that changes how a `MaryValue`
  encodes (see the `@9` and `@12` decoder clusters in HFK-54, and `Mary/Value.hs:308,331,334` in particular) moves
  the boundary between an acceptable and an unacceptable output without any rule changing.
- **Naive-implementation trap**: Hard-coding one serialisation of the value for the size check — for example the
  era's canonical encoding, or the bytes as they arrived on the wire. The check must re-encode at the live major
  protocol version.
- **Evidence**: `cardano-ledger/eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:249-265`, invoked from
  the Allegra `UTXO` transition at `:218`.
- **Consequence if wrong**: An output sitting exactly at the boundary is accepted by one implementation and
  rejected by the other, at whichever protocol version the encodings differ.
- **Test vector**: Construct a multi-asset value whose encoding is 4000 bytes at one major version and 4001 at
  another (the duplicate/canonical-ordering switches of HFK-54 give the room). The transaction must be accepted at
  the first and rejected with `OutputTooBigUTxO` at the second, with no change to `PParams` other than
  `protocolVersion`.
- **Existing golden data**: NONE dedicated.

### HFK-58: Byron's `kUpdateStabilityParam` haddock says "double the security param"; the code multiplies by four
- **Severity**: COSMETIC (documentation hazard; the code is the one used in HFK-19)
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the multiplier is 4, not the 2 the haddock claims, and it gates when Byron may fork
- **Applies to**: Byron protocol constants; reading `Cardano/Chain/ProtocolConstants.hs`
- **Behaviour**: The module defines two constants a slot apart:
  `kSlotSecurityParam = SlotCount . (*) 2 . unBlockCount` (`:18-19`, genuinely `2k`, used by the Byron ledger
  inspection's stability test, HFK-43) and `kUpdateStabilityParam = SlotCount . (*) 4 . unBlockCount` (`:33-34`,
  genuinely `4k`, used by `PVBUMP`, HFK-19). The haddock immediately above the second one reads "This is the time
  between an protocol version update receiving its final endorsement and being accepted, and is set to **double the
  security param**" (`:21-23`). The prose is wrong, or at best is describing "double `kSlotSecurityParam`" without
  saying so; the multiplier in the code is `4`.
- **Naive-implementation trap**: Implementing `kUpdateStabilityParam` as `2 * k` from the comment. On mainnet that
  is 4320 slots instead of 8640 — a 24-hour error in when Byron adopts a protocol version, i.e. in when the
  Byron→Shelley hard fork becomes possible. Note that `2 * k` is also a real quantity in this same area
  (`kSlotSecurityParam`, HFK-43), which makes the wrong answer look right.
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/ProtocolConstants.hs:16-19,21-34`
  ```haskell
  kSlotSecurityParam :: BlockCount -> SlotCount
  kSlotSecurityParam = SlotCount . (*) 2 . unBlockCount

  -- | Update stability parameter expressed in number of slots. This is the time
  --   between an protocol version update receiving its final endorsement and
  --   being accepted, and is set to double the security param.
  ...
  kUpdateStabilityParam :: BlockCount -> SlotCount
  kUpdateStabilityParam = SlotCount . (*) 4 . unBlockCount
  ```
- **Consequence if wrong**: HFK-19's threshold is halved; the reimplementation believes Byron is ready to fork
  8640 slots too early.
- **Test vector**: `kUpdateStabilityParam 2160 == 8640` and `kSlotSecurityParam 2160 == 4320`. Both, together —
  asserting only the first leaves the confusion undetected.
- **Existing golden data**: NONE; this is a constant, and the discriminating artefact is the comment itself.

### HFK-59: The script-integrity-hash mismatch changes its failure constructor at PV11
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis; deviation re-graded to CLIENT-CONTRACT 2026-09-07 by the consistency sweep
- **Deviation**: CLIENT-CONTRACT — the entry states it itself: "the verdict is the same at every version — the transaction is invalid either way", and `checkScriptIntegrityHash` compares the same two hashes on both sides of the gate, so no block, no ledger state and no acceptance decision moves; the gate picks only the constructor, and that constructor exists only inside the `ApplyTxErr` a local tx-submission client decodes.
- **Applies to**: Alonzo `UTXOW` and every later era reusing it; PV ≤ 10 versus PV ≥ 11
- **Behaviour**: `checkScriptIntegrityHash` compares the supplied `scriptIntegrityHash` against the computed one
  and, on mismatch, emits a *different failure* depending on the live major version:
  ```haskell
  failureUnless
    (suppliedScriptIntegrityHash == computedScriptIntegrityHash)
    $ if pvMajor (pp ^. ppProtocolVersionL) < natVersion @11
      then PPViewHashesDontMatch mismatch
      else ScriptIntegrityHashMismatch mismatch expectedScriptIntegrity
  ```
  The verdict is the same at every version — the transaction is invalid either way — but the constructor, and
  therefore the CBOR encoding of the predicate failure delivered to clients, is not. The PV11 form additionally
  carries `expectedScriptIntegrity = originalBytes <$> scriptIntegrity`, the bytes that *should* have been hashed.
- **Naive-implementation trap**: Emitting one failure constructor for all versions. Nothing on-chain changes, but
  every client that decodes `ApplyTxErr` — wallets, `cardano-submit-api`, anything speaking the local tx-submission
  protocol — sees an encoding the reference would not have produced at that protocol version.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:285-299`.
- **Consequence if wrong**: Predicate-failure encodings diverge; a conformance run that compares serialised
  `ApplyTxErr` values fails even though the accept/reject decision matches.
- **Test vector**: One transaction whose `scriptIntegrityHash` does not match its witnesses, submitted at
  `ProtVer 10 0` and at `ProtVer 11 0`. Both must be rejected; the first must produce `PPViewHashesDontMatch` with
  the supplied/expected mismatch pair, the second `ScriptIntegrityHashMismatch` with that pair *and* the original
  script-integrity bytes.
- **Existing golden data**: NONE dedicated.

## Appendix: era / protocol-version table

Source of truth for the `ProtVerLow`/`ProtVerHigh` bounds:
`cardano-ledger/libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:82-141`

Every row of both tables below was re-derived from source by the 2026-09-03 review: all nine era rows, every
protocol-version range and every `hardfork*` predicate agree with the code. Two facts about the predicate table are
worth stating explicitly, because they bound what it can tell you. First, there is no `Cardano.Ledger.HardForks`
module — `find eras libs -name HardForks.hs` returns nothing; the ten predicates below (`grep -rn '^hardfork[A-Za-z]*
::'`) are the complete set in the tree. Second, and more important, **the predicate table is not the complete set of
version-gated behaviour**. The second table lists the branches that are keyed on `pvMajor` (or on the decoder
version) without going through a `hardfork*` predicate; they are the ones a predicate-driven reading of the source
misses entirely.

```haskell
instance Era ByronEra where
  type ProtVerLow ByronEra = 0
  type ProtVerHigh ByronEra = 1

instance Era ShelleyEra where
  type ProtVerLow ShelleyEra = 2
  -- ProtVerHigh defaults to ProtVerLow (=2)

instance Era AllegraEra where
  type ProtVerLow AllegraEra = 3
  -- ProtVerHigh = 3

instance Era MaryEra where
  type ProtVerLow MaryEra = 4
  -- ProtVerHigh = 4

instance Era AlonzoEra where
  type ProtVerLow AlonzoEra = 5
  type ProtVerHigh AlonzoEra = 6

instance Era BabbageEra where
  type ProtVerLow BabbageEra = 7
  type ProtVerHigh BabbageEra = 8

instance Era ConwayEra where
  type ProtVerLow ConwayEra = 9
  type ProtVerHigh ConwayEra = 11

instance Era DijkstraEra where
  type ProtVerLow DijkstraEra = 12
  type ProtVerHigh DijkstraEra = 12
```

`MaxVersion = 13` (`cardano-ledger/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:63`) is
deliberately one higher than Dijkstra's `ProtVerHigh` (12), enforced by the `Era` class superclass constraint
`CmpNat (ProtVerHigh era) MaxVersion ~ 'LT` (`.../Internal/Definition/Era.hs:44-45`) — "there is never a case that
MaxVersion equals the highest protocol version for the era, otherwise we can never upgrade to the next version."

| Era | Major PV(s) | `HardForks`-equivalent predicate | Semantics | file:line |
|---|---|---|---|---|
| Byron | 0–1 | *(Byron's own `UPIEC`/`PVBUMP` endorsement mechanism, not a `pvMajor` predicate — see HFK-19/20)* | — | `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Update/Validation/Interface/ProtocolVersionBump.hs:41-63` |
| Shelley | 2 | *(none — no version-gated behaviour switches on PV2 alone within Shelley itself)* | — | — |
| Allegra | 3 | `hardforkAllegraAggregatedRewards pv = pvMajor pv > natVersion @2` | Reward aggregation semantics change starting PV3 (checked in shared `Shelley.*` rule modules reused by Allegra+ era types, not a translation-time switch) | `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:231-232` |
| Mary | 4 | *(none new at PV4 itself; MIR/pool-account predicates below key on PV>4, i.e. take effect starting Alonzo)* | — | — |
| Alonzo | 5–6 | `hardforkAlonzoAllowMIRTransfer pv = pvMajor pv > natVersion @4` | MIR certs can transfer between reserves/treasury; redundant IR entries add instead of override, starting PV5 | `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:241-244` |
| Alonzo | 5–6 | `hardforkAlonzoValidatePoolAccountAddressNetID pv = pvMajor pv > natVersion @4` | Network-ID of a pool's reward account is validated starting PV5 | `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:248-251` |
| Babbage | 7–8 | `hardforkBabbageForgoRewardPrefilter pv = pvMajor pv > natVersion @6` | Reward calc stops pre-filtering unregistered stake addresses starting PV7 (Shelley Ledger Errata 17.2) | `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:253-257` |
| Conway | 9–11 | `hardforkConwayDisallowDuplicatedVRFKeys pv = pvMajor pv > natVersion @10` | Duplicate VRF keys across pool registrations disallowed starting PV11 | `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Era.hs:259-262` |
| Conway | 9 only | `hardforkConwayBootstrapPhase pv = pvMajor pv == natVersion @9` | Bootstrap-phase proposal restrictions (HFK-16/17) — **equality**, not `>=` | `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:257-258` |
| Conway | 9–11 | `hardforkConwayDisallowUnelectedCommitteeFromVoting pv = pvMajor pv > natVersion @10` | Unelected CC members barred from voting starting PV11 | `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:262-263` |
| Conway | 9–11 | `hardforkConwayDELEGIncorrectDepositsAndRefunds pv = pvMajor pv > natVersion @10` | Better deposit/refund error reporting starting PV11 | `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:266-267` |
| Conway | 9–11 | `hardforkConwayMoveWithdrawalsAndDRepChecksToLedgerRule pv = pvMajor pv > natVersion @10` | DRep-expiry/dormancy updates and withdrawal checks move from `CERTS` to `LEDGER` starting PV11 (also splits one predicate failure into two: `ConwayWithdrawalsMissingAccounts`/`ConwayIncompleteWithdrawals`) | `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:270-284` |
| Dijkstra | 12 | *(none — `Dijkstra/Era.hs` contains no `hardfork*`, no `pvMajor` and no `natVersion` at all)* | Do not read this as "Dijkstra changes nothing": twenty CBOR decoders switch at `natVersion @12`, from modules in *other* era directories — see the second table and HFK-54 | `cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Era.hs` (read; no such predicates present) |

Note on methodology (important for a reimplementer): most of these predicates live in `Cardano.Ledger.Shelley.Era`
or `Cardano.Ledger.Conway.Era`, and are checked *inside shared STS rule modules* that many era types reuse
directly via `type instance EraRule "X" SomeLaterEra = Shelley.X SomeLaterEra` (e.g.
`cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Era.hs:250-256` reuses `Shelley.POOLREAP`, `Shelley.RUPD`,
`Shelley.SNAP`, `Shelley.TICK`, `Shelley.POOL` verbatim for Conway). This means a large share of "what changes at a
hard fork" is **not** visible in any era's `Translation.hs` at all — it is a runtime `if pvMajor pv > N then ...`
branch inside a rule module that is textually shared across many era types and keyed purely on the live
`ppProtocolVersionL` value in `PParams`, re-evaluated on every block. A reimplementation organized strictly
"one code path per era" will miss these; they must be modeled as protocol-version-gated branches within otherwise
era-independent logic.

### Version-gated behaviour that is not a `hardfork*` predicate

Each row is a real runtime branch on the live major protocol version (or on the CBOR decoder version) in code that
several era types share. None of them is named by any predicate in the table above, and none is visible in any
`Translation.hs`.

| Scope | Gate | What changes | file:line |
|---|---|---|---|
| Conway, PV10 and PV11 | `curPv /= prevPv` at `EPOCH` → the `HARDFORK` rule, then `pvMajor newPv == natVersion @10` / `== 11` | **One-off ledger-state rewrites inside the era.** PV10: `updateDRepDelegations` empties and rebuilds every DRep's `drepDelegs` and clears account delegations to unregistered DReps. PV11: `populateVRFKeyHashes` seeds `psVRFKeyHashes` from current and future pool params, saturating. HFK-47 | `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:371-375`; `.../Conway/Rules/HardFork.hs:68-80, 82-105, 107-125` |
| Conway, PV9–10 only | `pvMajor > eraProtVerHigh @BabbageEra && pvMajor < natVersion @11` | `BabbageNonDisjointRefInputs` is a `UTXO` failure for *every* transaction at PV9–10; at PV11 the check moves into PlutusV3 context translation and applies only to transactions carrying a PlutusV3 script. HFK-48 | `cardano-ledger/eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:222-227` (call site `:371`); `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:521, 852-863` |
| Conway, below PV10 | `pvMajor pv < natVersion @10` | `processDelegationInternal`'s `preserveIncorrectDelegation` flag: the #4772 reverse-delegation bug is deliberately preserved through PV9. HFK-52 | `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:291, 301` (flag used at `:322-370`) |
| Conway, PV ≤ 10 vs PV ≥ 11 | `pvMajor protVer <= natVersion @10` | Block reference-script size measured against the block-start UTxO (≤10) or against a UTxO that grows with each transaction's outputs (≥11), against `maxRefScriptSizePerBlock`. HFK-50 | `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:351-380` |
| Conway, all versions, network-dependent | `netId == Mainnet \|\| curProtVerMajor >= natVersion @12` | `HeaderProtVerTooHigh` is not enforced on non-mainnet networks until Dijkstra. HFK-51 | `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:302-321` |
| Alonzo onward, below PV11 | `pvMajor (pp ^. ppProtocolVersionL) < natVersion @11` | Script-integrity mismatch reports `PPViewHashesDontMatch` (<11) or `ScriptIntegrityHashMismatch` (≥11), the latter also carrying the original bytes. Error-encoding interop. HFK-59 | `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:285-299` |
| Conway, below PV11 | `pvMajor pv < natVersion @11 \|\| isValid (/= 0) ppuNOptL` | `nOpt = 0` is a well-formed `ParameterChange` value before PV11 and malformed from PV11. Already HFK-18; listed here because it belongs to this class, not to the predicate table | `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:950-955` |
| Alonzo onward, every major bump | the live `pvMajor` is passed to the Plutus evaluator | Builtin availability and script well-formedness are decided by `plutus-ledger-api` from the *major protocol version*, so they change at 9, 10 and 11 inside Conway. HFK-53 | `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:379`; `.../Alonzo/Plutus/TxInfo.hs:128`; `.../Alonzo/TxAuxData.hs:511` |
| Conway (CBOR) | `ifDecoderVersionAtLeast (natVersion @9)`, 10 sites | Witness-set and multi-asset decoders become strict (duplicates and related malformations). HFK-54 | `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:163,340,555,632,659,669,692,739,781`; `cardano-ledger/eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:334` |
| Dijkstra (CBOR) | `ifDecoderVersionAtLeast (natVersion @12)`, 20 sites | Twenty decoder switches, none of them in the Dijkstra era directory. HFK-54 | `Allegra/Scripts.hs:155`; `Alonzo/TxAuxData.hs:219,220,222`; `Alonzo/Scripts.hs:730`; `Alonzo/TxWits.hs:342,561,612,626,694`; `Babbage/TxOut.hs:617`; `Conway/TxCert.hs:419`; `Conway/Governance/Procedures.hs:183,489,561,630,929,1038`; `Mary/Value.hs:308,331` |
| Consensus, not the ledger | per-era `PraosParams` override | The candidate-nonce freeze window is 3k/f through Babbage and 4k/f from Conway — the one protocol-level quantity in this list, and the only one that changes at an era boundary rather than inside an era. HFK-12 | `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:720-725, 817-827`; `cardano-ledger/libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Updn.hs:64`; `ouroboros-consensus/ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:519` |

Two entries in that table deserve a second look for a different reason. The `HARDFORK` row is the only place in
either table where a protocol-version bump *rewrites existing state* rather than changing how future blocks are
judged; and the last row is the only one that lives in `ouroboros-consensus` rather than `cardano-ledger`, which is
why a ledger-only reading of "what changes at a hard fork" cannot find it.
