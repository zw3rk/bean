# Era translation / hard-fork transitions / genesis / protocol parameters

Scope: `cardano-ledger` (era `Translation.hs`, `Genesis.hs`, `PParams.hs`, `HardForks`-equivalent predicates) and
`ouroboros-consensus` (`CanHardFork.hs`, `Node.hs`, `EraParams`/`SafeZone`, genesis hashing) plus `cardano-node`
config-reading code where the genesis-hash / initial-nonce wiring actually lives. All repos read-only; nothing was
modified. All line numbers were opened and read directly; nothing here is guessed unless marked **UNVERIFIED**.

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
- **Test vector**: Take any Byron `CompactTxOut` from a Byron epoch's UTxO snapshot (e.g. via `db-analyser`);
  the expected Shelley `TxOut` address bytes must equal the *exact* Byron address CBOR bytes, unmodified.
- **Existing golden data**: `cardano-ledger/eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/ByronTranslation.hs`
  (property test `prop_translateTxOut_correctness`, `:39-47`); no fixed golden file.

### HFK-02: TxId hashes are byte-reinterpreted across the Byron/Shelley hash-algorithm boundary
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Byron → Shelley
- **Behaviour**: `translateTxIdByronToShelley` takes the raw hash bytes of a Byron `TxId` (`Cardano.Crypto.Hashing`,
  a *double*-SHA3-256-then-Blake2b construction historically) and reinterprets them directly as a Shelley `Hash
  Blake2b_256` via `hashFromBytesShort`, with a comment explicitly stating the code does not care what was hashed —
  only that the *byte length* matches.
- **Naive-implementation trap**: Assuming that translating a Byron `TxId` into a Shelley `TxId` means recomputing
  a hash (e.g. Blake2b-256 of the original Byron tx bytes). It does not — the *same 32 bytes* are kept, just
  re-tagged with a different phantom hash-algorithm type. If a reimplementer actually re-hashes, every Byron-origin
  `TxIn` in the translated UTxO gets the wrong key.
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
- **Test vector**: For any Byron `TxId` in the final Byron epoch's UTxO, the translated Shelley `TxId`'s raw bytes
  must be byte-identical to the Byron `TxId`'s raw hash bytes.
- **Existing golden data**: NONE (no golden CBOR file; only the QuickCheck property above).

### HFK-03: Zero-value Byron outputs are silently dropped, not carried into the Shelley UTxO
- **Severity**: VALIDITY
- **Applies to**: Byron → Shelley
- **Behaviour**: `translateUTxOByronToShelley` filters the translated map with `txOutShelley ^. coinTxOutL /= zero`
  — any Byron TxOut worth exactly 0 ADA (these exist on some testnets from AVVM initialization quirks) is dropped
  during translation, because Shelley's ledger rules disallow zero-value TxOuts.
- **Naive-implementation trap**: Implementing a straight 1:1 map over the Byron UTxO without this filter produces
  extra UTxO entries that don't exist in the real post-hardfork Shelley ledger state, causing a UTxO-set hash/root
  mismatch.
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
- **Test vector**: First Shelley epoch's reward calculation must show `blocksMade` maps as empty for the epoch
  immediately following the boundary.
- **Existing golden data**: NONE specific; inferable from `cardano-ledger/eras/shelley/test-suite/src/Test/Cardano/Ledger/Shelley/ByronTranslation.hs`.

### HFK-07: The Shelley reserves pot at the boundary is `maxLovelaceSupply − sum(translated UTxO)`, and the treasury starts at exactly 0
- **Severity**: VALIDITY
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

### HFK-08: AVVM/bootstrap-redeemer addresses are stashed at the Byron→Shelley boundary, then deleted and refunded to reserves *two hard forks later* at Shelley→Allegra
- **Severity**: CONSENSUS-CRITICAL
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
- **Applies to**: Byron → Shelley (mainnet specifically); relevant to any from-scratch Shelley-only testnet
- **Behaviour**: `Cardano.Ledger.Shelley.Genesis` defines `genesisUTxO`/`initialFundsPseudoTxIn`, which builds a
  pseudo-UTxO by hashing `sgInitialFunds` addresses into `TxIn`s (see HFK-32). This machinery exists purely for
  bootstrapping a *pure* Shelley genesis network (devnets/testnets with no preceding Byron era). Verified against
  the real file: `mainnet-shelley-genesis.json`'s `initialFunds` list has **0 entries**. Mainnet's actual Shelley
  UTxO at the boundary comes entirely from `translateUTxOByronToShelley` (HFK-01–03), not from `sgInitialFunds`.
- **Naive-implementation trap**: Implementing only the `genesisUTxO`/`initialFundsPseudoTxIn` path and believing it
  is "the" way Cardano mainnet's Shelley UTxO was seeded. It is not used at all for mainnet; the mainnet path is
  the Byron-UTxO translation in Group A above. Both paths must be implemented and *the config decides which one
  runs* (byron-genesis present → translate; byron-genesis absent → use `sgInitialFunds`), which is a consensus/
  cardano-node-level branch, not a ledger one.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:637-671`; verified count via
  `python3 -c "import json; print(len(json.load(open('mainnet-shelley-genesis.json'))['initialFunds']))"` → `0`.
- **Consequence if wrong**: A reimplementation that only supports the `initialFunds`-hashing path cannot process
  mainnet at all (there is nothing there to hash); one that only supports Byron-UTxO translation cannot bootstrap
  a pure Shelley testnet genesis correctly.
- **Test vector**: `mainnet-shelley-genesis.json` → `initialFunds == []`; a pure-Shelley testnet genesis (e.g.
  `testnet-template-shelley.json`) is the place to exercise the hashing path instead.
- **Existing golden data**: `mainnet-shelley-genesis.json` (2486 bytes, blake2b-256 =
  `1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d8`).

### HFK-10: `sgSystemStart` on mainnet is the *Byron* genesis launch time (2017-09-23), not the Shelley hard-fork date — slot 0 is continuous across the boundary
- **Severity**: CONSENSUS-CRITICAL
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
- **Applies to**: Shelley through Babbage (PPUP/`Update` mechanism; removed in Conway, see HFK-16)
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
  next epoch" branch, requiring `targetEpochNo == succ curEpochNo` instead of `== curEpochNo`).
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
  and the strict comparison at `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:180-183`.
- **Consequence if wrong**: A reimplementation that accepts/rejects a `Update` proposal based on the wrong slot
  boundary will produce a different `sgsCurProposals`/`sgsFuturePParams` state than the real network, silently
  diverging from the next epoch boundary onward (the wrong PParams get enacted, or the right ones fail to enact).
- **Test vector**: With mainnet `k=2160, f=0.05`, epoch 211's `firstSlotNextEpoch − 259200` is the exact slot; any
  `Update` transaction at or after that slot targeting the *current* epoch must be rejected with
  `PPUpdateWrongEpoch ... VoteForThisEpoch`.
- **Existing golden data**: NONE found as a dedicated golden file; covered by property tests in
  `cardano-ledger/eras/shelley/impl/testlib` (not enumerated here in detail — grep `Ppup` under `eras/shelley/*/test*`).

### HFK-12: The *randomness*-stabilisation window uses a different multiple (`⌈4k/f⌉`) — do not confuse it with the PPUP stability window
- **Severity**: VALIDITY
- **Applies to**: All TPraos/Praos eras (nonce evolution cutoff within an epoch)
- **Behaviour**: `computeRandomnessStabilisationWindow k asc = ceiling $ (4 * fromIntegral k) /. f` — a *different*
  constant (4, not 3) from `computeStabilityWindow`'s 3. On mainnet this evaluates to `172800` slots, distinct from
  the `129600`-slot PPUP stability window in HFK-11.
  Both are computed once at `mkShelleyGlobals` and stored as separate `Globals` fields (`stabilityWindow` and
  `randomnessStabilisationWindow`).
- **Naive-implementation trap**: Reusing the same "3k/f" constant for both the PPUP epoch-boundary cutoff and the
  epoch-nonce-freeze cutoff. They are numerically different (129600 vs 172800 slots on mainnet) and govern
  unrelated protocol behaviours (protocol-parameter update timing vs. when the epoch nonce stops accumulating new
  block-VRF entropy).
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/StabilityWindow.hs:28-35`;
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:768-789` (`mkShelleyGlobals`, both fields
  computed side by side).
- **Consequence if wrong**: Wrong epoch-nonce freeze point → wrong `eta0`/epoch nonce computed for leader-election,
  causing block validation to diverge starting from the epoch where the nonce first differs.
- **Test vector**: mainnet `randomnessStabilisationWindow = ceiling(4*2160/0.05) = 172800`.
- **Existing golden data**: NONE dedicated; consensus-level nonce-evolution tests would exercise this indirectly.

### HFK-13: `pvCanFollow` — the only two legal protocol-version bumps
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Shelley through Babbage `Update`/PPUP proposals; reused by Conway's `HardForkInitiation` action
  (HFK-17)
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
- **Test vector**: Any Conway-era block containing genesis-delegate PPUP-style update certificates should be
  structurally impossible to construct (the transaction body shape has no field for it); any Conway `PParams`
  change must instead show up via an enacted `ParameterChange` governance action.
- **Existing golden data**: NONE dedicated; Conway's Imp-spec test suite exercises `GOV`/`ENACT` exhaustively
  instead (`eras/conway/impl/testlib`).

### HFK-15: Conway's `HardForkInitiation` governance action reuses the exact same `pvCanFollow` bump rule as the old PPUP mechanism
- **Severity**: CONSENSUS-CRITICAL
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
- **Test vector**: A `HardForkInitiation` proposal targeting `ProtVer 11 0` when the chain is at `ProtVer 9 0` (skips
  major version 10) must be rejected with `ProposalCantFollow`.
- **Existing golden data**: NONE dedicated; covered by Conway Imp-spec `GovSpec.hs` (not individually enumerated).

### HFK-16: Conway's "bootstrap phase" is `pvMajor == 9` *exactly*, not `pvMajor >= 9`
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Conway protocol version 9 only (not 10 or 11)
- **Behaviour**: `hardforkConwayBootstrapPhase pv = pvMajor pv == natVersion @9`. During bootstrap phase, proposals
  are restricted (HFK-18) and refund-account-existence checks are skipped
  (`unless (hardforkConwayBootstrapPhase ...) $ do ... isAccountRegistered ...`,
  `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:501-505`). Once the chain moves to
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
- **Applies to**: Conway protocol version 9 only
- **Behaviour**: `isBootstrapAction` whitelists exactly three `GovAction` constructors; every other proposal
  (`TreasuryWithdrawals`, `NoConfidence`, `NewCommittee`/`UpdateCommittee`, `NewConstitution`, `TreasuryDonation`)
  is rejected with `DisallowedProposalDuringBootstrap` while `hardforkConwayBootstrapPhase` holds (HFK-16).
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
  and the call site at `:440-443`.
- **Consequence if wrong**: A reimplementation would accept e.g. a `NewCommittee` proposal at PV9 that the real
  mainnet rejects, producing a different set of valid proposal-transactions and diverging `Proposals` state.
- **Test vector**: At `ProtVer 9 0`, a transaction containing a `TreasuryWithdrawals` proposal must fail with
  `DisallowedProposalDuringBootstrap`; the identical proposal at `ProtVer 10 0` must succeed (assuming other
  well-formedness checks pass).
- **Existing golden data**: NONE dedicated.

### HFK-18: `nOpt = 0` is only legal as a `ParameterChange` value *before* protocol version 11
- **Severity**: VALIDITY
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
- **Applies to**: Shelley → Allegra → Mary (protocol versions 2 → 3 → 4)
- **Behaviour**: `instance TranslateEra AllegraEra PParams` (and identically for `MaryEra`) has *no method body* —
  it uses the class's `default translateEra`, which requires
  `(Coercible (f (PreviousEra era)) (f era), TranslationContext era ~ NoGenesis era)` and simply does
  `translateEra NoGenesis = return . coerce`. Both `TranslationContext AllegraEra` and `TranslationContext MaryEra`
  are `NoGenesis era` (confirmed via their `Translation.hs` imports). This is only well-typed if `PParams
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
- **Test vector**: `PParams AllegraEra` and `PParams ShelleyEra` (recovered via `unPParams`) must have identical
  field sets/values for any given `PParams`; likewise Mary vs. Allegra.
- **Existing golden data**: `cardano-ledger/eras/allegra/impl/golden/translations.cbor`,
  regenerate via `cabal run cardano-ledger-allegra:gen-golden` per
  `cardano-ledger/eras/conway/impl/test/Test/Cardano/Ledger/Conway/GoldenTranslation.hs:1-27`'s documented pattern
  (same pattern applies per-era).

### HFK-22: Alonzo's genesis `costModels` JSON must contain *exactly* the `PlutusV1` language — zero or multiple languages is a hard parse failure
- **Severity**: INTEROP
- **Applies to**: Mary → Alonzo (protocol version 5)
- **Behaviour**: `FromJSON AlonzoGenesis` parses `costModels` restricted to `[PlutusV1]`
  (`parseCostModels False [PlutusV1] =<< o .: "costModels"`), then explicitly requires the result to contain
  *precisely one* language: `case Map.toList (costModelsValid cms) of [] -> fail "Expected \"PlutusV1\" cost model
  to be supplied"; [(PlutusV1, pv1CostModel)] -> pure pv1CostModel; _ -> fail "Only PlutusV1 CostModel is allowed in
  the AlonzoGenesis, ..."`. Verified against the real file: `mainnet-alonzo-genesis.json`'s `costModels` object has
  exactly one key, `"PlutusV1"`.
- **Naive-implementation trap**: Assuming the Alonzo genesis file can/should carry cost models for multiple Plutus
  language versions from the start (since later eras add PlutusV2/V3). At Alonzo's actual genesis, only PlutusV1
  exists and is legal; anything else fails to parse (barring the `extraConfig` escape hatch, explicitly documented
  as testing-only).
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
- **Consequence if wrong**: A reimplementation that's lenient about extra languages in `alonzo-genesis.json` would
  accept a malformed genesis file the real node would reject at startup — a config-validation divergence, not a
  ledger-state one, but still an interop hazard for genesis-file tooling.
- **Test vector**: `mainnet-alonzo-genesis.json`'s `costModels` object; parsing must fail if a second key (e.g.
  `"PlutusV2"`) is added directly (not via `extraConfig`).
- **Existing golden data**: `mainnet-alonzo-genesis.json`.

### HFK-23: A `ProposedPPUpdates` proposal that is "in flight" across the Mary→Alonzo boundary loses all new Alonzo-only field values — they become `SNothing`, not genesis-sourced
- **Severity**: VALIDITY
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
  (`upgradePParamsHKD () = upgradeBabbagePParams True`), `:388-390`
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
- **Applies to**: Babbage → Conway (protocol version 8 → 9); specifically the *real mainnet hard fork*, as opposed
  to spinning up a pure-Conway devnet from scratch
- **Behaviour**: `ConwayGenesis` has `cgDelegs :: ListMap (Credential Staking) Delegatee` and
  `cgInitialDReps :: ListMap (Credential DRepRole) DRepState` fields, populated from the genesis JSON's `delegs`/
  `initialDReps` keys. A repo-wide grep shows these two fields are referenced from exactly one place outside
  `Genesis.hs` itself: `Cardano.Ledger.Conway.Transition` (`tcConwayGenesisL . lens cgDelegs ...`,
  `resolveInjectionSource "delegs" ...`) — a module explicitly for the "fast forward" genesis-network bootstrap
  path used in testing/benchmarking (same family as `Cardano.Ledger.Shelley.Transition`, HFK-see design note
  below). The actual `TranslateEra ConwayEra DState`/`CertState`/`NewEpochState` instances in
  `Cardano.Ledger.Conway.Translation` **never reference `cgDelegs`/`cgInitialDReps` at all** — they only carry
  forward whatever delegation/DRep state already exists (there being no DReps pre-Conway, that's empty) and use
  `cgCommittee`/`cgConstitution`/`cgUpgradePParams` from the same `ConwayGenesis` value (see HFK-30).
- **Naive-implementation trap**: Assuming `conway-genesis.json`'s `delegs`/`initialDReps` sections apply universally,
  including to the real mainnet hard fork (i.e. seeding "genesis DReps" or "genesis delegations" into the live
  ledger state at the Chang hard-fork boundary). They do not — mainnet's `mainnet-conway-genesis.json` in fact has
  no `delegs`/`initialDReps` keys at all (they're optional, defaulting to empty), and even if present, this code
  path is dead for the real hard-fork translation; it only matters for constructing a *brand-new* Conway-only
  network's genesis `NewEpochState` from nothing.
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

### HFK-34: **UNVERIFIED / historical-changelog discrepancy** — a documented "clear zero-value TxOuts upon translation into Conway" behaviour is not present in the current `TranslateEra ConwayEra UTxO` source
- **Severity**: VALIDITY — **UNVERIFIED**
- **Applies to**: Babbage → Conway
- **Behaviour**: `cardano-ledger/CHANGELOG.md:272` (under a heading for an early Conway development release, ~8.1-era)
  states: "Clear out TxOuts with zero value from the UTxO upon translation into Conway". The *current*
  `instance TranslateEra ConwayEra API.UTxO` (`Cardano/Ledger/Conway/Translation.hs:192-194`) is a plain
  `upgradeTxOut \`Map.map\`` over the whole map with **no** zero-value filter (contrast HFK-03's Byron→Shelley
  filter, which is still present). This could mean: (a) the changelog entry describes a since-reverted defensive
  measure that turned out to be unnecessary once Alonzo/Babbage's `Utxo` rule started rejecting zero-value TxOuts
  outright (making such entries structurally impossible to have accumulated by the time Conway starts), or (b) the
  filter lives somewhere else not found by this pass, or (c) it was simply removed and the changelog is stale.
- **Naive-implementation trap**: Trusting the CHANGELOG.md as a description of *current* behaviour rather than
  historical development notes — a reimplementer should always verify against the actual `TranslateEra` instance
  in the currently-checked-out source, not against changelog prose, which this case demonstrates can drift.
- **Evidence**: `cardano-ledger/CHANGELOG.md:269-272`
  ```
  - Implement query for getting `Constitution` hash from the ledger state.
  - Change structure of Governance Procedures in the TxBody
  - Fix `TICKF` rule, avoiding VRF verification and syncing issues
  - Clear out TxOuts with zero value from the UTxO upon translation into Conway
  ```
  vs. current `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:192-194`
  ```haskell
  instance TranslateEra ConwayEra API.UTxO where
    translateEra _ctxt utxo =
      pure $ API.UTxO $ upgradeTxOut `Map.map` API.unUTxO utxo
  ```
  (repo-wide grep for `Val.isZero`/`== zero`/`/= zero` near Conway UTxO translation code found nothing).
- **Consequence if wrong**: If real mainnet Babbage-era state actually contains zero-value TxOuts at the Conway
  boundary and the real node does filter them via some code path not found here, a reimplementation without the
  filter would carry extra UTxO entries and diverge on the UTxO root hash. This is plausible enough to be worth a
  reimplementer explicitly testing against the real mainnet Babbage-end / Conway-start UTxO snapshot rather than
  trusting either this repo snapshot or the changelog alone.
- **Test vector**: Diff the real mainnet UTxO set at the last Babbage block against the first Conway block; any
  entry present in the former with `coin == 0` and absent from the latter would confirm the filter exists
  somewhere in the real deployed code (possibly Babbage-era `UTXO` rule rejecting zero-value outputs from
  ever being created, rather than a translation-time filter).
- **Existing golden data**: `cardano-ledger/eras/conway/impl/golden/translations.cbor` (does not by itself resolve
  the discrepancy since it's a small hand-picked test fixture, not a full mainnet snapshot).

### HFK-35: Conway→Dijkstra: any in-progress DRep-pulsing computation is forcibly completed at the boundary, not translated incrementally
- **Severity**: VALIDITY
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
- **Existing golden data**: `cardano-ledger/eras/dijkstra/impl/golden/translations.cbor`.

---

## Group E — genesis file hashing, initial nonce, and node-config wiring (`cardano-node`)

### HFK-36: Byron's genesis hash is computed over **re-rendered canonical JSON**, not the raw file bytes — the opposite of every later era
- **Severity**: CONSENSUS-CRITICAL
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
- **Test vector**: `mainnet-byron-genesis.json`, re-serialised with different (but semantically identical) JSON
  formatting, must still hash to the *same* value via this canonical-JSON path, whereas hashing raw bytes of the
  two differently-formatted files would give two different hashes — this is the discriminating test.
- **Existing golden data**: `mainnet-byron-genesis.json` + its well-known mainnet genesis hash (not independently
  recomputed in this pass; the exact value is embedded in `mainnet-config.json`'s `ByronGenesisHash` field).

### HFK-37: Shelley/Alonzo/Conway genesis hashes are computed as `blake2b-256` of the **raw file bytes**, exactly as read from disk (whitespace-sensitive)
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Shelley, Alonzo, Conway (Dijkstra genesis reading not directly inspected but reuses the same
  `readGenesisAny`/`checkExpectedGenesisHash` machinery via the same `Cardano.Node.Protocol.Shelley` module)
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
  and `cardano-node/cardano-node/src/Cardano/Node/Protocol/Alonzo.hs:22-26`, `Conway.hs:105-109` (both
  `readGenesis = readGenesisAny`).
- **Consequence if wrong**: Node refuses to start (`GenesisHashMismatch`) if a config specifies an expected hash;
  if hash-checking is bypassed, downstream tooling that relies on the hash (e.g. embedding it in another config
  file, or peer-to-peer genesis-hash gossip) will produce a value no other implementation agrees with.
- **Test vector**: `mainnet-shelley-genesis.json` (2486 bytes) → blake2b-256 = 
  `1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d8`;
  `mainnet-alonzo-genesis.json` (9459 bytes) → `7e94a15f55d1e82d10f09203fa1d40f8eede58fd8066542cf6566008068ed87`;
  `mainnet-conway-genesis.json` (4168 bytes) → `15a199f895e461ec0ffc6dd4e4028af28a492ab4e806d39cb674c88f7643ef6`
  (all computed directly from the mainnet config files in this pass via `hashlib.blake2b(data, digest_size=32)`;
  cross-check against `mainnet-config.json`'s `ShelleyGenesisHash`/`AlonzoGenesisHash`/`ConwayGenesisHash` fields
  for independent confirmation).
- **Existing golden data**: the mainnet genesis files themselves plus `mainnet-config.json`'s embedded hash fields.

### HFK-38: The TPraos initial epoch nonce is *literally* `Nonce(blake2b-256(shelley-genesis-file-bytes))` — computed in `cardano-node`'s config layer, not in consensus or the ledger
- **Severity**: CONSENSUS-CRITICAL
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
  castHash(1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d8)` (same hash value as HFK-37's
  Shelley entry, reinterpreted as a `Nonce`).
- **Existing golden data**: `mainnet-shelley-genesis.json`; the resulting nonce is also independently verifiable
  against any synced node's reported epoch-0 nonce.
- **Addendum — the genesis-hash nonce does NOT seed every nonce-shaped field of the initial `ChainDepState`**: at
  the real mainnet Byron→Shelley boundary, consensus builds the initial TPraos `ChainDepState` via
  `translateChainDepStateByronToShelley` (`ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/CanHardFork.hs:342-370`):
  ```haskell
  TPraosState (PBftState.lastSignedSlot pbftState) $
    SL.ChainDepState
      { SL.csProtocol = SL.PrtclState Map.empty nonce nonce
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
  Three fields (`csProtocol`'s two nonce slots, `PrtclState _ candidateNonce evolvingNonce`, and
  `ticknStateEpochNonce`) get the genesis-hash-derived `nonce`; but `ticknStatePrevHashNonce` and `csLabNonce` are
  explicitly `NeutralNonce` (the all-zero/identity nonce), not the genesis hash. A reimplementer who seeds *all*
  nonce-shaped fields of the initial `ChainDepState` uniformly from the genesis hash gets two of the five wrong.

### HFK-39: The node's default maximum supported protocol version is hardcoded to 11 (Conway) unless an experimental-hardforks configuration flag is set, in which case 12 (Dijkstra) is announced
- **Severity**: INTEROP
- **Applies to**: Conway → Dijkstra (protocol version 11 → 12)
- **Behaviour**: `cardanoProtocolVersion = if npcExperimentalHardForksEnabled then ProtVer (natVersion @12) 0 else
  ProtVer (natVersion @11) 0` — this value becomes `maxMajorProtVer` for the whole node (used to construct
  `TPraosParams`/`PraosParams` and to bound what protocol version the node will itself support/signal readiness
  for). Without the experimental flag set, the node behaves as if Dijkstra (PV12) does not exist, regardless of
  what `dijkstra-genesis.json` says.
- **Naive-implementation trap**: Assuming any node that has a `DijkstraGenesis`/`dijkstra-genesis-file` configured
  will automatically support/announce PV12. It won't, unless the separate experimental-hardforks switch is also on
  — the presence of genesis config and the presence of max-supported-protocol-version are two independent gates.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:186-188` (context read at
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
- **Test vector**: Node started without `--experimental-hardforks`(-equivalent) config → `maxMajorProtVer = 11`
  even if a valid `dijkstra-genesis.json` is also supplied.
- **Existing golden data**: NONE dedicated (config-flag-gated node behaviour, not ledger-state behaviour).

### HFK-40: When no `conway-genesis-file` is configured, the node fabricates a dummy `ConwayGenesis`, hashes it via **CBOR serialisation** (not raw file bytes), and pins the max protocol version to 8 (Babbage) to prevent an accidental hard fork
- **Severity**: INTEROP
- **Applies to**: Babbage → Conway, fallback/no-genesis-file configurations only
- **Behaviour**: `readGenesisMaybe Nothing _` constructs `conwayGenesis = emptyConwayGenesis cm` (with a hardcoded
  example PlutusV3 cost model) and computes its hash as `GenesisHash (Crypto.hashWith id $ LB.toStrict $
  L.serialize protocolVerson conwayGenesis)` where `protocolVerson = L.natVersion @8` — i.e. this fallback path
  hashes the **CBOR-serialised** dummy value (using protocol version 8's encoding), a completely different
  hashing scheme from HFK-37's "raw JSON file bytes" rule, used only when there is no real file to hash. The
  accompanying comment states the explicit intent: avoid an unintentional hard fork into Conway when no genesis
  data is ready.
- **Naive-implementation trap**: Treating "no genesis file configured" as an error case needing no special handling,
  or (conversely) assuming the same raw-bytes hashing rule (HFK-37) applies uniformly regardless of whether a real
  file was read. This fallback is a *third* distinct genesis-hashing scheme (alongside HFK-36's canonical-JSON and
  HFK-37's raw-bytes), specific to the "no Conway genesis file supplied" degenerate case, and it also has the
  side effect of capping the node's protocol version at 8, which is easy to miss if a reimplementer only models
  "the happy path" of always having a genesis file.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Protocol/Conway.hs:36-56`
  ```haskell
  -- The Conway genesis values are not going to be ready in time for
  -- cardano-node 9.0. Therefore when the conway genesis file is not set
  -- we will restrict the max protocol version to 8 and use a dummy conway
  -- genesis value. This will prevent an unintentional hardfork.
  readGenesisMaybe :: Maybe GenesisFile
                   -> Maybe GenesisHash
                   -> ExceptT GenesisReadError IO
                              (Conway.ConwayGenesis, GenesisHash)
  readGenesisMaybe (Just genFp) mHash = readGenesis genFp mHash
  readGenesisMaybe Nothing _ = do
    case L.mkCostModelsLenient plutusV3CostModel >>= Map.lookup L.PlutusV3 . L.costModelsValid of
      Nothing -> error "readGenesisMaybe: missing PlutusV3 cost model in default cost models."
      Just cm -> do
        let protocolVerson = L.natVersion @8 -- For empty conway genesis we stay in Babbage (protocol version 8)
            conwayGenesis = emptyConwayGenesis cm
            genesisHash = GenesisHash (Crypto.hashWith id $ LB.toStrict $ L.serialize protocolVerson conwayGenesis)
        return (conwayGenesis, genesisHash)
  ```
- **Consequence if wrong**: Not a mainnet-relevant divergence (mainnet always supplies a real Conway genesis file),
  but a reimplementation supporting "genesis file optional" configurations that doesn't special-case this would
  either crash, use the wrong hashing scheme, or fail to cap the protocol version, potentially triggering an
  unintended hard-fork attempt.
- **Test vector**: Node configured with a Shelley/Alonzo genesis but no Conway genesis file → resulting max
  protocol version must be capped at 8 (Babbage) even if `cardanoProtocolVersion`/experimental flags would
  otherwise suggest higher.
- **Existing golden data**: NONE (this is fallback/degenerate-config behaviour with no fixed genesis file).

### HFK-41: `EraParams`/`SafeZone` — the consensus-side horizon that bounds when wall-clock↔slot translation is safe, and why it must be a *double* safe zone
- **Severity**: CONSENSUS-CRITICAL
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
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:477-487`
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
- **Test vector**: At the real Alonzo boundary (mainnet trigger version 5), once the winning `Update` reaches quorum
  within some epoch E, consensus will not report `EpochNo (E+1)` as the transition point until `k=2160` further
  blocks have been applied at or after that epoch's PPUP voting deadline.
- **Existing golden data**: NONE dedicated; exercised indirectly by
  `ouroboros-consensus-cardano/src/unstable-cardano-testlib/Test/ThreadNet/Infra/ShelleyBasedHardFork.hs` (not
  individually catalogued here).

### HFK-43: Byron's consensus-side hard-fork-trigger stability check is `k` *blocks* deep (documented as "2k, not 4k") — a third, distinct threshold from the Byron *ledger*'s own `4k`-slot/4-of-7-key confirmation rule (HFK-19/20)
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Byron → Shelley specifically
- **Behaviour**: The Byron *ledger* (`cardano-ledger`) only adopts a new protocol version once a candidate is
  confirmed `4k` slots deep (HFK-19) by a genesis-key endorsement threshold (HFK-20) — but that adoption itself is
  still subject to rollback until it is buried further. Consensus's `byronTransition`/`isReallyStable` therefore
  applies an **additional, separate, block-number-based** check before it will report the transition `EpochNo` to
  the HFC as certain: `isReallyStable (BlockNo bno) = distance >= k` where `distance` is measured from the chain
  tip's block number back to the block number at which the candidate first became a candidate
  (`ByronTransitionInfo`, populated per-block, since the Byron ledger itself — per the module's own comment —
  "does not record any information about past updates to the protocol parameters" once adopted, so consensus must
  track this separately). The module's design comment explicitly reconciles this with the general Ouroboros
  common-prefix property: "we will report the EpochNo of the transition as soon as it's `2k` (not `4k`!) deep: in
  other words, as soon as it is stable" — the `2k`-slots figure is the conservative, general-purpose "worst case"
  slot-based settlement bound, while the code's actual implementation is the tighter, exact `k`-*blocks* bound
  (block count, not slot count) once the tip's block number is known — these two framings describe the same
  physical settlement guarantee in different units, not two different rules.
- **Naive-implementation trap**: Conflating this consensus-level `k`-blocks-deep / "`2k` slots" *stability* check
  (governs when consensus commits to reporting a transition epoch) with the ledger-level `4k`-slots *confirmation*
  check (HFK-19, governs when the Byron ledger itself flips `adoptedProtocolVersion`) — a reimplementer who
  implements only one of these two checks, or conflates their thresholds (`k` vs `2k` vs `4k`), will report the
  Byron→Shelley transition epoch either too early (before it's truly settled, risking a wrong/rolled-back
  announcement) or too late relative to the real network.
- **Evidence**: `ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/ByronHFC.hs:145-152`
  ```
  Now, if this is changing the major version of the protocol, then this actually
  indicates the transition to Shelley, and the Byron 'applyChainTick' won't
  actually happen. Instead, in 'singleEraTransition' we will report the
  'EpochNo' of the transition as soon as it's @2k@ (not @4k@!) deep: in other
  words, as soon as it is stable; at this point, the HFC will do the rest.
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
- **Test vector**: mainnet Byron→Shelley — the candidate protocol-version-2 update must be buried `k=2160` blocks
  deep (by block number, from the current tip back to the block in which it became a candidate) before
  `singleEraTransition` yields `Just epoch` instead of `Nothing`.
- **Existing golden data**: NONE dedicated; this is exactly the mainnet epoch-208 transition, extensively covered
  by real chain history but not by a small in-repo golden fixture.

### HFK-44: `NonZero`'s non-zero invariant is enforced only at decode time, not at construction time, and the wrapper is wire-transparent (no CBOR/JSON envelope)
- **Severity**: VALIDITY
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
- **Applies to**: Babbage → Conway boundary (the "Chang #1" hard fork)
- **Behaviour**: `translateGovState` builds the new `ConwayGovState` starting from `emptyGovState`, copying over
  only `curPParams`/`prevPParams`/`futurePParams` (already-decided parameter state, HFK-25-style translation) —
  it never reads the old era's `sgsCurProposals`/`sgsFutureProposals` (the genesis-key `ProposedPPUpdates` maps
  used by the pre-Conway `PPUP` mechanism, HFK-13/14). Committee and constitution are instead set unconditionally
  from the `ConwayGenesis` file's `cgCommittee`/`cgConstitution` (HFK-30) — there being no prior-era state to
  inherit them from.
- **Naive-implementation trap**: Carrying forward any pending genesis-key PPUP votes into Conway's `Proposals`
  (governance-action) structure, or treating them as some kind of automatically-converted `ParameterChange`
  proposal. Neither happens — they simply vanish at this boundary. On real mainnet this was a non-issue in
  practice (the genesis-key PPUP mechanism was not actively used with pending votes at the moment of Chang #1),
  but a general-purpose reimplementation supporting arbitrary (non-mainnet) testnets must replicate the drop
  exactly, including when genesis-key PPUP votes genuinely were outstanding at the boundary.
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
- **Test vector**: Construct a pre-boundary `ShelleyGovState BabbageEra` with a non-empty `sgsCurProposals`;
  translate to Conway; the resulting `ConwayGovState`'s `cgsProposals` must be empty, and `cgsCommittee`/
  `cgsConstitution` must equal exactly the genesis file's values.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/golden/translations.cbor`
  (`Test.Cardano.Ledger.Conway.GoldenTranslation`); coverage of the "non-empty pending PPUP at boundary" case not
  confirmed — check `eras/conway/impl/testlib/Test/Cardano/Ledger/Conway/Translation/TranslatableGen.hs`.

### HFK-46: Legacy pointer-address (`Ptr`) instant-stake balances have no representation in Conway and are silently dropped at the Babbage/Conway boundary
- **Severity**: VALIDITY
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
- **Consequence if wrong**: If a reimplementation includes ptr-stake in the credential map (or errors instead of
  dropping), Conway-era DRep/committee voting-power computations that read from instant stake diverge from the
  real network whenever any legacy pointer-address UTxO still holds funds at the hard-fork boundary.
- **Test vector**: Construct a pre-Conway `UTxOState` whose `utxosInstantStake` has a non-empty `sisPtrStake`
  (e.g. one entry mapping a `Ptr` to `CompactCoin 1000000`) and an empty `sisCredentialStake`; translate to
  Conway; the resulting `ConwayInstantStake`'s single map must be empty — the ptr-stake entry has no
  representation, not an error, not a merge.
- **Existing golden data**: `cardano-ledger/eras/conway/impl/golden/translations.cbor` — coverage of a non-empty
  `sisPtrStake` case not confirmed; likely an undertested boundary if absent.

---

## Appendix: era / protocol-version table

Source of truth for the `ProtVerLow`/`ProtVerHigh` bounds:
`cardano-ledger/libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:82-141`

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
| Dijkstra | 12 | *(none catalogued in this pass — no `hardforkDijkstra*` predicates found in `Dijkstra/Era.hs`)* | — | `cardano-ledger/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Era.hs` (read; no such predicates present) |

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
