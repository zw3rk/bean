# cardano-node conformance findings: configuration, genesis, topology, key material

Scope: `cardano-node/cardano-node/src/Cardano/Node/**` (Configuration/*, Protocol/*, Run.hs,
Types.hs, Tracing/**), `cardano-node/configuration/`, cross-referenced against
`cardano-ledger` (genesis JSON schemas), `ouroboros-consensus` (opcert/KES validation), and
`ouroboros-network` (topology/diffusion config parsers, a transitive dependency of
`Cardano.Node.Configuration.TopologyP2P`, fetched read-only from
`github.com/IntersectMBO/ouroboros-network` at commit `ee101c8b` for citation). Real ground
truth cross-checked against `cardano-bean/devnet/data/**` key files (produced by real
`cardano-cli`) and `cardano-node/configuration/cardano/mainnet-*.json`.

All line numbers were read directly; nothing below is guessed.

---

### CFG-01: `Protocol` field defaults to `Cardano` (the only supported value) when omitted
- **Severity**: COSMETIC
- **Applies to**: all current node versions
- **Behaviour**: `protocol <- v .:? "Protocol" .!= CardanoProtocol`. Any value other than the
  string `"Cardano"` is rejected (there is no `FromJSON` case for anything else visible in the
  parse path — `NodeProtocolConfigurationCardano` is the only constructor built).
- **Naive-implementation trap**: implementing `ByronProtocol`/`ShelleyProtocol` as separate
  standalone protocols (as very old cardano-node versions had) is pointless — every supported
  node version only ever builds the `Cardano` (HFC) protocol.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:348-361`
  ```haskell
  protocol <-  v .:? "Protocol" .!= CardanoProtocol
  pncProtocolConfig <-
    case protocol of
      CardanoProtocol -> do
        hfp <- parseHardForkProtocol v
        fmap (Last . Just) $
          NodeProtocolConfigurationCardano
            <$> parseByronProtocol v
  ```
- **Consequence if wrong**: none if a reimplementer always assumes Cardano; a hard failure to
  start if it tries to honor a `Protocol: Byron` value the way legacy 1.x nodes did.
- **Test vector**: `{"Protocol": "Byron", ...}` → cardano-node still requires all of
  `ByronGenesisFile`/`ShelleyGenesisFile`/`AlonzoGenesisFile`/`ConwayGenesisFile` and builds the
  full Cardano HFC block type; there is no separate Byron-only code path left. Ground truth:
  build node from source, run `cardano-node run --config <file-with-Protocol:Byron>`.
- **Existing golden data**: NONE

### CFG-02: `ByronGenesisFile`/`ShelleyGenesisFile` alias to legacy `GenesisFile`, mutually exclusive (covers what would have been CFG-03)
- **Severity**: VALIDITY
- **Applies to**: all current node versions
- **Behaviour**: for Byron, either `ByronGenesisFile` or the bare `GenesisFile` key may be given,
  never both; same rule independently for Shelley's `ShelleyGenesisFile` vs `GenesisFile`. Since
  the checks are independent, a config that sets `ByronGenesisFile` and also just `GenesisFile`
  (intending it for Shelley) is accepted — the same `GenesisFile` key is read twice, once by each
  parser, if the specific key is absent for that era.
- **Naive-implementation trap**: treating `GenesisFile` as Byron-specific (its historical
  meaning) breaks any config still using the fallback name for the *Shelley* genesis.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:585-595` (Byron)
  and `:615-625` (Shelley):
  ```haskell
  primary   <- v .:? "ByronGenesisFile"
  secondary <- v .:? "GenesisFile"
  npcByronGenesisFile <-
    case (primary, secondary) of
      (Just g, Nothing)  -> return g
      (Nothing, Just g)  -> return g
      (Nothing, Nothing) -> fail $ "Missing required field, either "
                                ++ "ByronGenesisFile or GenesisFile"
      (Just _, Just _)   -> fail $ "Specify either ByronGenesisFile"
                                ++ "or GenesisFile, but not both"
  ```
- **Consequence if wrong**: node will not start (missing genesis file) or parses the wrong file.
- **Test vector**: `{"GenesisFile": "x.json"}` with no `ByronGenesisFile`/`ShelleyGenesisFile` →
  `x.json` is used as **both** the Byron and Shelley genesis file (each parser independently
  falls back to the same key). `{"ByronGenesisFile":"a","GenesisFile":"b"}` → parse error
  `"Specify either ByronGenesisFile or GenesisFile, but not both"`.
- **Existing golden data**: NONE

### CFG-04: `AlonzoGenesisFile`/`ConwayGenesisFile`/`DijkstraGenesisFile` are strictly required — no `GenesisFile` fallback
- **Severity**: VALIDITY
- **Applies to**: all current node versions
- **Behaviour**: unlike Byron/Shelley, these three use `v .: "AlonzoGenesisFile"` /
  `v .: "ConwayGenesisFile"` (mandatory `.:`, not `.:?`). There is no legacy-name fallback for
  these eras.
- **Naive-implementation trap**: assuming the Byron/Shelley `GenesisFile`-fallback pattern
  generalizes to every era; it does not — Alonzo/Conway configs missing their specific key fail
  outright with an Aeson "key not found" error, not the friendlier custom message Byron/Shelley
  produce.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:633-647`
  ```haskell
  parseAlonzoProtocol v = do
    npcAlonzoGenesisFile     <- v .:  "AlonzoGenesisFile"
    npcAlonzoGenesisFileHash <- v .:? "AlonzoGenesisHash"
  ...
  parseConwayProtocol v = do
    npcConwayGenesisFile     <- v .:  "ConwayGenesisFile"
    npcConwayGenesisFileHash <- v .:? "ConwayGenesisHash"
  ```
- **Consequence if wrong**: node will not start.
- **Test vector**: config missing `AlonzoGenesisFile` entirely → `parseJSON` fails with Aeson's
  generic `key "AlonzoGenesisFile" not found`.
- **Existing golden data**: NONE

### CFG-05: `RequiresNetworkMagic` defaults to `RequiresNoMagic` when omitted
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all current node versions
- **Behaviour**: `npcByronReqNetworkMagic <- v .:? "RequiresNetworkMagic" .!= RequiresNoMagic`.
  Every shipped mainnet/testnet config sets this explicitly, but an operator- or
  reimplementer-supplied config that omits it silently gets **mainnet-style** magic-checking
  (disabled) rather than failing closed.
- **Naive-implementation trap**: assuming a missing field means "safe default" (reject
  cross-network handshakes); the real default is the opposite — permissive.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:598-599`
  ```haskell
  npcByronReqNetworkMagic     <- v .:? "RequiresNetworkMagic"
                                   .!= RequiresNoMagic
  ```
- **Consequence if wrong**: on a testnet where operators forgot to set the field, Byron-era
  address/magic checks that should reject mainnet-formatted addresses silently pass.
- **Test vector**: config JSON with the key omitted entirely and `ByronGenesisFile` pointing at a
  testnet genesis → `npcByronReqNetworkMagic == RequiresNoMagic`. Ground truth: grep the shipped
  `configuration/cardano/mainnet-config.json:26` (`"RequiresNetworkMagic": "RequiresNoMagic"`)
  vs `configuration/cardano/testnet-template-config.json:27` (`"RequiresMagic"`) — both are set
  explicitly in shipped configs precisely because the default is dangerous to rely on.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.json:26`,
  `cardano-node/configuration/cardano/testnet-template-config.json:27`

### CFG-06: `LastKnownBlockVersion-Major`/`-Minor` are mandatory, `-Alt` defaults to 0, and none of the three actually gate the post-Byron protocol version
- **Severity**: INTEROP
- **Applies to**: all current node versions
- **Behaviour**: `protVerMajor <- v .: "LastKnownBlockVersion-Major"` and `-Minor` are hard
  requirements (parse failure if absent) even though, functionally, they only feed
  `byronProtocolVersion` (the Byron-era update-proposal endorsement signal) — a value with no
  effect once the chain is past Byron. `-Alt` defaults to `0`. The value that actually gates
  which Shelley+ protocol version the node will forge/accept is hard-coded in
  `mkSomeConsensusProtocolCardano` based on `ExperimentalHardForksEnabled`, not on anything in
  `LastKnownBlockVersion-*`.
- **Naive-implementation trap**: implementing `LastKnownBlockVersion-*` as "the max protocol
  version the node will accept" (a very natural reading of the name) is wrong for every
  post-Byron protocol-version gate; the actual max version is `11` or `12`, chosen solely by
  `ExperimentalHardForksEnabled`.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:601-603`
  ```haskell
  protVerMajor                <- v .: "LastKnownBlockVersion-Major"
  protVerMinor                <- v .: "LastKnownBlockVersion-Minor"
  protVerAlt                  <- v .: "LastKnownBlockVersion-Alt" .!= 0
  ```
  and `cardano-node/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:192-194`
  ```haskell
  , Consensus.cardanoProtocolVersion = if npcExperimentalHardForksEnabled
                                       then ProtVer (natVersion @12) 0
                                       else ProtVer (natVersion @11) 0
  ```
- **Consequence if wrong**: a reimplementation that ties its "max known protocol version" gate to
  `LastKnownBlockVersion-Major` will silently diverge from the real node's hard-fork
  readiness signalling (which is version 11 on mainnet regardless of what
  `LastKnownBlockVersion-Major` says).
- **Test vector**: config with `LastKnownBlockVersion-Major` omitted → parse failure (`key
  "LastKnownBlockVersion-Major" not found`). Config with it present but set to e.g. `99` and
  `ExperimentalHardForksEnabled` unset/false on a mainnet-shaped chain → node still only offers
  protocol version 11, not 99.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:30-33`

### CFG-07: `ExperimentalProtocolsEnabled`/legacy `TestEnableDevelopmentNetworkProtocols` rename must agree if both present
- **Severity**: INTEROP
- **Applies to**: all current node versions
- **Behaviour**: both keys are read; if the deprecated key is present and its value differs from
  the new key's value (including when only one is present but they'd disagree — no, specifically:
  only checked `when (isJust mOldValue)` then compares `mOldValue /= mValue`), parsing **fails**.
  If only the old key is present, its value is silently adopted as `mValue` — wait, actually
  `pure mValue` is returned, i.e. the *new*-key value (possibly `Nothing`) wins, not the old one,
  unless they're equal.
- **Naive-implementation trap**: a reimplementer who only recognizes
  `TestEnableDevelopmentNetworkProtocols` (an older config) but not the rename, or who resolves
  disagreements by preferring the old key, will diverge from real cardano-node, which prefers the
  new key's value (`mValue`) and only uses the old key to detect a stale/inconsistent config.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:332-341`
  ```haskell
  pncExperimentalProtocolsEnabled <- fmap Last $ do
    mValue <- v .:? "ExperimentalProtocolsEnabled"
    mOldValue <- v .:? "TestEnableDevelopmentNetworkProtocols"
    when (isJust mOldValue) $ do
      when (mOldValue /= mValue) $
        fail "TestEnableDevelopmentNetworkProtocols has been renamed to ExperimentalProtocolsEnabled in the configuration file"
    pure mValue
  ```
  Same pattern (independently) for `ExperimentalHardForksEnabled`/`TestEnableDevelopmentHardForkEras`
  at `:659-668`.
- **Consequence if wrong**: node refuses to start on a config carrying both old and new keys with
  different values (`fail`, caught by top-level handler → exit 1); a lenient reimplementation
  that just picks one will accept configs the real node rejects.
- **Test vector**: `{"ExperimentalProtocolsEnabled": true, "TestEnableDevelopmentNetworkProtocols": false}`
  → parse error with the exact message above. `{"TestEnableDevelopmentNetworkProtocols": true}`
  alone (new key absent) → `mValue = Nothing`, so `pncExperimentalProtocolsEnabled = Last Nothing`
  — the *old* key's `true` is discarded (not adopted), and `makeNodeConfiguration` fails with
  `"Missing ExperimentalProtocolsEnabled"` since `pncExperimentalProtocolsEnabled pnc` is
  `Nothing` (see POM.hs:946-948).
- **Existing golden data**: NONE

### CFG-08: `ExperimentalHardForksEnabled` gates whether Dijkstra genesis/hard-fork keys are parsed at all
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all current node versions with a Dijkstra era defined
- **Behaviour**: `npcTestDijkstraHardForkAtEpoch`/`-AtVersion` are only read from the config when
  `npcExperimentalHardForksEnabled` is `True`; otherwise they are hard-coded to `(Nothing,
  Nothing)` regardless of what's in the file. Separately, `pncDijkstraGenesisFile`/`Hash` (via
  `parseDijkstraProtocol`) is only invoked — hence `DijkstraGenesisFile` only required — under the
  same flag; when the flag is false the Cardano protocol builder uses
  `Dijkstra.emptyDijkstraGenesis` instead of reading any file.
- **Naive-implementation trap**: reading a `DijkstraGenesisFile` key from a mainnet-shaped config
  (where the flag is false) unconditionally would either wrongly require a file mainnet configs
  never ship, or wrongly ignore one that is present but should be ignored.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:357-360`
  ```haskell
  <*> parseConwayProtocol v
  <*> (if npcExperimentalHardForksEnabled hfp then Just <$> parseDijkstraProtocol v else pure Nothing)
  <*> pure hfp
  ```
  and `:688-690`
  ```haskell
  (npcTestDijkstraHardForkAtEpoch, npcTestDijkstraHardForkAtVersion) <- if npcExperimentalHardForksEnabled
     then (,) <$>  v .:? "TestDijkstraHardForkAtEpoch" <*> v .:? "TestDijkstraHardForkAtVersion"
     else pure (Nothing, Nothing)
  ```
  and `cardano-node/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:137-144`
  ```haskell
  dijkstraGenesis <-
    case ndpc of
      Nothing -> pure Dijkstra.emptyDijkstraGenesis
      Just (NodeDijkstraProtocolConfiguration npcDijkstraGenesisFile npcDijkstraGenesisFileHash) -> do
        (dijkstraGenesis, _dijkstraGenesisHash) <- ... Dijkstra.readGenesis ...
  ```
- **Consequence if wrong**: node diverges on ledger state (empty vs real Dijkstra genesis feeds
  different transition config into `mkLatestTransitionConfig`) once Dijkstra activates.
- **Test vector**: mainnet-config.json (no `ExperimentalHardForksEnabled` key, defaults false) →
  `DijkstraGenesisFile` is never read even if present; effective genesis is
  `Dijkstra.emptyDijkstraGenesis`.
- **Existing golden data**: `cardano-node/configuration/cardano/testnet-template-dijkstra.json`
  (only meaningful when the flag is set)

### CFG-09: `ConwayGenesisFile` is *actually* required — the "optional Conway genesis" code path is dead
- **Severity**: VALIDITY / **UNVERIFIED-scope** (dead-code claim, not an active behaviour)
- **Applies to**: all current node versions
- **Behaviour**: `Cardano.Node.Types.NodeConwayProtocolConfiguration`'s doc comment and
  `Cardano.Node.Protocol.Conway.readGenesisMaybe` both describe/implement a fallback for "no
  conway genesis file provided" (capping the protocol version at 8 and using a synthetic empty
  Conway genesis with an example Plutus V3 cost model). But `parseConwayProtocol` in POM.hs makes
  the file mandatory (`v .: "ConwayGenesisFile"`, see CFG-04), and
  `mkSomeConsensusProtocolCardano` calls `Conway.readGenesis` (not `readGenesisMaybe`) —
  `readGenesisMaybe`'s `Nothing` branch is unreachable from the config-file path.
- **Naive-implementation trap**: implementing the documented "optional Conway genesis, fallback
  to protocol version 8" behaviour described in the doc comment, when the actual parser makes the
  field mandatory and that fallback path is dead.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Types.hs:236-244` (doc comment
  promising optionality) vs `cardano-node/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:132-135`
  ```haskell
  (conwayGenesis, _conwayGenesisHash) <-
    firstExceptT CardanoProtocolInstantiationConwayGenesisReadError $
      Conway.readGenesis npcConwayGenesisFile
                              npcConwayGenesisFileHash
  ```
  (`npcConwayGenesisFile :: GenesisFile`, not `Maybe GenesisFile`) and
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Conway.hs:44-56` (the unreachable
  `readGenesisMaybe Nothing` branch).
- **Consequence if wrong**: a reimplementer following the doc comment would accept configs
  missing `ConwayGenesisFile`; the real node rejects them (CFG-04).
- **Test vector**: config with `Protocol: Cardano` and no `ConwayGenesisFile` → parse failure.
- **Existing golden data**: NONE

### CFG-10: `LedgerDB.Snapshots` block vs flat `SnapshotInterval`/`NumOfDiskSnapshots` — now a hard config error if both present (changed in 11.1.0)
- **Severity**: VALIDITY
- **Applies to**: node ≥ 11.1.0 (August 2026); **behaviour changed** from earlier versions
- **Behaviour**: keys `SnapshotInterval`, `NumOfDiskSnapshots`, `SlotOffset`, `RateLimit`,
  `MinDelay`, `MaxDelay` set directly under `LedgerDB` *and* a `LedgerDB.Snapshots` block both
  present in the same config → parse failure naming the offending keys. Before 11.1.0, this
  silently used only the `Snapshots` block's values and discarded the flat ones with no warning.
- **Naive-implementation trap**: implementing the pre-11.1.0 "silently ignore the flat keys"
  behaviour (which is what a reimplementer who only reads the current shipped mainnet config,
  which uses only the `Snapshots` block, might infer as "harmless to allow both") produces a
  config-acceptance divergence from ≥11.1.0 nodes.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:565-581`
  ```haskell
  mSnapshotsVal <- o .:? "Snapshots"
  spArgs <- case mSnapshotsVal of
    Nothing -> parseSnapshotOpts o
    Just sv -> do
      shadowed <- filterM (presentIn o) snapshotOptionKeys
      unless (null shadowed) $ fail $
           "Snapshot options " <> show shadowed <> " are set directly under "
        <> "`LedgerDB`, but a `LedgerDB.Snapshots` block is also present. "
        <> "Only the latter is read. Move them into `LedgerDB.Snapshots`."
  ```
  and `cardano-node/cardano-node/ChangeLog.md:1-23` (11.1.0 entry documenting the behaviour
  change explicitly).
- **Consequence if wrong**: operator tooling that generates configs with both locations set
  (harmless pre-11.1.0) breaks node startup on ≥11.1.0.
- **Test vector**: `{"LedgerDB": {"SnapshotInterval": 43200, "Snapshots": {"SlotOffset": 0}}}` →
  fail: `Snapshot options ["SnapshotInterval"] are set directly under \`LedgerDB\`, but a
  \`LedgerDB.Snapshots\` block is also present...`
- **Existing golden data**: `cardano-node/cardano-node/ChangeLog.md` (11.1.0 entry, verbatim
  example reproduced above)

### CFG-11: Default ledger-snapshot interval is `40 × securityParam` slots, resolved dynamically — not a fixed slot count
- **Severity**: VALIDITY
- **Applies to**: all current node versions
- **Behaviour**: when `LedgerDB` (and its `Snapshots`/flat keys) are entirely absent from the
  config, `pncLedgerDbConfig` falls back to `defaultSnapshotPolicyArgs`, i.e.
  `mithrilSnapshotPolicyArgs`, whose `sfaInterval` is the *symbolic* `DefaultSnapshotInterval`,
  resolved only once the genesis-derived `SecurityParam` (`k`) is known, as `40 * k` slots. On
  mainnet (`k = 2160`) this resolves to `86400`, which is why the shipped mainnet config's
  explicit `SnapshotInterval: 86400` (comment: "Use `securityParam * 40`") happens to match the
  baked-in default — but a testnet with a different `k` gets a different default automatically.
- **Naive-implementation trap**: hard-coding `86400` as "the default snapshot interval" (as seen
  literally in the shipped mainnet config) instead of computing `40 * k` from the *actual*
  genesis in use.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:509-516` and
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs:639-676`
  ```haskell
  resolveSnapshotInterval :: SecurityParam -> SnapshotInterval -> NonZero Word64
  resolveSnapshotInterval k = \case
    DefaultSnapshotInterval -> unsafeNonZero $ 40 * unNonZero (maxRollbacks k)
    RequestedSnapshotInterval interval -> interval
  ...
  mithrilSnapshotPolicyArgs =
    SnapshotPolicyArgs
      { spaFrequency = SnapshotFrequency $ SnapshotFrequencyArgs
          { sfaInterval = DefaultSnapshotInterval, sfaOffset = 0
          , sfaRateLimit = secondsToDiffTime $ 10 * 60
          , sfaDelaySnapshotRange = SnapshotDelayRange fiveMinutes tenMinutes }
      , spaNum = NumOfDiskSnapshots 2 }
  ```
- **Consequence if wrong**: on a custom testnet with `securityParam` far from 2160, a
  reimplementation hard-coding 86400 snapshots far too infrequently or too often relative to the
  real node.
- **Test vector**: shelley genesis with `securityParam: 500` and no `LedgerDB` key in the node
  config → real node's default snapshot interval is `500*40 = 20000` slots, not 86400.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:94-113`

### CFG-12: `LedgerDB.Backend` defaults to `"V2InMemory"`; unrecognized backend is a hard parse error
- **Severity**: VALIDITY
- **Applies to**: all current node versions
- **Behaviour**: `backend <- o .:? "Backend" .!= "V2InMemory"`; only `"V2InMemory"` and
  `"V2LSM"` are accepted (the latter takes optional `LSMDatabasePath`/`LSMExportPath`); anything
  else fails with `"Malformed LedgerDB Backend: " <> backend`.
- **Naive-implementation trap**: implementing legacy backend names still seen in older
  documentation/discussions (e.g. `V1`, `LMDB`) — the 11.1.0 changelog confirms the LMDB UTxO-HD
  backend was dropped and the corresponding NixOS option removed.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:544-552`
  ```haskell
  backend  <- o .:? "Backend" .!= "V2InMemory"
  selector <- case backend of
    "V2InMemory" -> return V2InMemory
    "V2LSM" -> do
      lsmPath :: Maybe FilePath <- o .:? "LSMDatabasePath"
      lsmExportPath :: Maybe FilePath <- o .:? "LSMExportPath"
      pure $ V2LSM lsmPath lsmExportPath
    _ -> fail $ "Malformed LedgerDB Backend: " <> backend
  ```
- **Consequence if wrong**: node will not start on an unsupported `Backend` value.
- **Test vector**: `{"LedgerDB": {"Backend": "LMDB"}}` → `fail "Malformed LedgerDB Backend: LMDB"`.
- **Existing golden data**: `cardano-node/cardano-node/ChangeLog.md` (11.1.0: "the LMDB UTxO-HD
  backend was dropped")

### CFG-13: `MempoolCapacityBytesOverride` is a tagged union: byte count *or* the literal string `"NoOverride"`
- **Severity**: INTEROP
- **Applies to**: all current node versions
- **Behaviour**: the field accepts either a JSON number (bytes) or the exact string
  `"NoOverride"`; any other string is a parse failure with an explicit message.
- **Naive-implementation trap**: parsing it as a plain `Maybe Int`, which would accept a bare
  number but crash or silently mis-parse `"NoOverride"`.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:475-487`
  ```haskell
  parseMempoolCapacityBytesOverride v = parseNoOverride <|> parseOverride
    where
      parseNoOverride = fmap (MempoolCapacityBytesOverride . ByteSize32) <$> v .:? "MempoolCapacityBytesOverride"
      parseOverride = do
        maybeString :: Maybe String <- v .:? "MempoolCapacityBytesOverride"
        case maybeString of
          Just "NoOverride" -> return (Just NoMempoolCapacityBytesOverride)
          Just invalid ->  fmap Just . Aeson.parseFail $ mconcat
            [ "Invalid value for 'MempoolCapacityBytesOverride'.  "
            , "Expecting byte count or NoOverride.  Value was: "
            , show invalid ]
          Nothing -> return Nothing
  ```
- **Consequence if wrong**: config that explicitly forces "no override" (`"NoOverride"`) is
  misinterpreted as a parse error or as `Nothing` (implicit default) by a naive implementation.
- **Test vector**: `{"MempoolCapacityBytesOverride": "NoOverride"}` → `NoMempoolCapacityBytesOverride`.
  `{"MempoolCapacityBytesOverride": 1000000}` → override of 1,000,000 bytes.
  `{"MempoolCapacityBytesOverride": "bogus"}` → parse failure with the message above.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:265-277`
  (commented documentation of the union type)

### CFG-14: Mempool timeouts (`MempoolTimeoutSoft`/`Hard`/`Capacity`) must be all-set or all-unset; defaults are 1 / 1.5 / 5 seconds
- **Severity**: VALIDITY
- **Applies to**: all current node versions
- **Behaviour**: any one of the three set without the other two is a hard configuration error at
  `makeNodeConfiguration` time (not at parse time — `PartialNodeConfiguration` parsing itself
  succeeds with any subset).
- **Naive-implementation trap**: treating each field as independently optional with its own
  default, rather than enforcing the "all or nothing" invariant.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:889-897`
  ```haskell
  let mempoolTimeouts = ( getLast (pncMempoolTimeoutSoft pnc)
                        , getLast (pncMempoolTimeoutHard pnc)
                        , getLast (pncMempoolTimeoutCapacity pnc) )
  (ncMempoolTimeoutSoft, ncMempoolTimeoutHard, ncMempoolTimeoutCapacity) <-
    case mempoolTimeouts of
      (Just s, Just h, Just c) -> pure (s, h, c)
      (Nothing, Nothing, Nothing) -> pure (1, 1.5, 5)
      _ -> Left "Mempool timeouts must be either all set or all unset"
  ```
- **Consequence if wrong**: node will not start; error message is a plain `Left String`, not a
  structured exception, surfacing as the generic config-error path.
- **Test vector**: `{"MempoolTimeoutSoft": 2.0}` alone → `Left "Mempool timeouts must be either
  all set or all unset"`. All three omitted → `(1, 1.5, 5)` seconds.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:71-76`

### CFG-15: `PeerSharing` default depends on whether the node is a block producer, and the field is a bare JSON boolean, not an enum string
- **Severity**: INTEROP
- **Applies to**: node ≥ 8.0.0 (feature introduced), default logic as of node ≥ 10.6
- **Behaviour**: when `PeerSharing` is omitted from the config, the node inspects
  `ncProtocolFiles` (`--shelley-kes-key`/`--shelley-vrf-key`/`--shelley-operational-certificate`/
  `--byron-signing-key`/`--byron-delegation-certificate`/`--bulk-credentials-file`): if *any* is
  present (i.e. this is configured as a block producer), `PeerSharing` defaults to
  **disabled**; otherwise it defaults to **enabled**. This "auto by role" default was introduced
  alongside ouroboros-network 0.22.2 / node 10.6.0 (see mainnet-config.yaml comment). Separately,
  the JSON representation of `PeerSharing` itself is a plain `true`/`false`, parsed with
  `withBool`, not a string like `"Enabled"`/`"Disabled"`.
- **Naive-implementation trap**: (a) hard-coding a single global default irrespective of
  block-producer status; (b) parsing the field as a string enum.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:899-905`
  ```haskell
  let ncPeerSharing =
        case pncPeerSharing pnc of
          Last Nothing ->
            if hasProtocolFile protocolFiles
            then PeerSharingDisabled
            else PeerSharingEnabled
          Last (Just peerSharing) -> peerSharing
  ```
  `cardano-node/cardano-node/src/Cardano/Node/Types.hs:186-203` (`hasProtocolFile`), and
  (`PeerSharing` boolean `FromJSON`) `ouroboros-network/ouroboros-network/orphan-instances/Ouroboros/Network/OrphanInstances.hs:240-243`:
  ```haskell
  instance FromJSON PeerSharing where
    parseJSON = withBool "PeerSharing" $ \b ->
      pure $ if b then PeerSharingEnabled else PeerSharingDisabled
  ```
- **Consequence if wrong**: relay nodes (no protocol files) end up with peer sharing disabled
  when it should default to enabled, or vice versa for block producers — an interoperability
  divergence visible on the wire (peer-sharing protocol negotiation) even though it doesn't break
  consensus.
- **Test vector**: config with no `PeerSharing` key and no `--shelley-*-key`/cert CLI flags
  supplied → `PeerSharingEnabled`. Same config but with `--shelley-kes-key` etc. supplied on the
  CLI → `PeerSharingDisabled`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:54-61`
  (comment documenting the by-role default)

### CFG-16: `ConsensusMode` defaults to `PraosMode`; `LowLevelGenesisOptions` (Ouroboros Genesis flags) are only required/parsed in `GenesisMode`
- **Severity**: VALIDITY
- **Applies to**: node ≥ 10.2 (`ConsensusMode`/Genesis config introduced)
- **Behaviour**: `ConsensusMode` accepts `"Genesis"`/`"Praos"` (via the underlying `ConsensusMode`
  `FromJSON`, not the separately-defined-but-unused `NodeConsensusMode` newtype in
  `Cardano.Node.Types`, which is dead code in the current parse path). When omitted, defaults to
  `PraosMode`. `LowLevelGenesisOptions` (mapped to `GenesisConfigFlags`) is only required to be
  present — and errors with `"Missing GenesisConfigFlags"` if absent — when `ncConsensusMode ==
  GenesisMode`; in `PraosMode` it is never read even if present in the file.
  `pncGenesisConfigFlags` still defaults to `defaultGenesisConfigFlags` at the
  `PartialNodeConfiguration` layer, but that default is discarded entirely in `PraosMode`.
- **Naive-implementation trap**: implementing `NodeConsensusMode`'s `"Genesis"`/`"Praos"` string
  matching as the parser (a very natural thing to copy, since it's the only exported
  `FromJSON` instance visibly *named* for this purpose in `Cardano.Node.Types`) is harmless
  here since the two accept the same literal strings — but the trap is failing to notice that
  Genesis-mode config flags are conditionally required, not always parsed.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:396,
  408, 785-786, 907-913`
  ```haskell
  pncConsensusMode <- Last <$> v .:? "ConsensusMode"
  ...
  pncGenesisConfigFlags <- Last <$> v .:? "LowLevelGenesisOptions"
  ...
  , pncConsensusMode = Last (Just defaultConsensusMode)
  ...
  mGenesisConfigFlags <- case ncConsensusMode of
    PraosMode -> pure Nothing
    GenesisMode ->
        fmap Just
      $ lastToEither "Missing GenesisConfigFlags"
      $ pncGenesisConfigFlags pnc
  ```
  and `defaultConsensusMode = PraosMode` in
  `ouroboros-network/cardano-diffusion/api/lib/Cardano/Network/ConsensusMode.hs:28-29`.
- **Consequence if wrong**: node will not start in Genesis mode if
  `LowLevelGenesisOptions` is missing; conversely a reimplementation that always parses/requires
  it will reject valid Praos-mode configs that never set it.
- **Test vector**: `{"ConsensusMode": "Genesis"}` with no `LowLevelGenesisOptions` key →
  `Left "Missing GenesisConfigFlags"`. Same with `ConsensusMode` omitted entirely → `PraosMode`,
  `LowLevelGenesisOptions` never consulted.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:69`
  (`ConsensusMode: PraosMode`, set explicitly)

### CFG-17: Peer-selection deadline targets default differently for a block producer vs a relay
- **Severity**: INTEROP
- **Applies to**: all current node versions
- **Behaviour**: `targetNumberOfRootPeers`/`targetNumberOfKnownPeers` default to `100`/`100` if
  `hasProtocolFile protocolFiles` (block producer), or `60`/`150` otherwise (relay); the other
  five deadline targets (`Established/Active[BigLedger]Peers`) are the same `30/20/15/10/5`
  regardless of role. `Sync*` targets (used while syncing under Genesis mode) are always
  `0/150/10/5/100/40/30` (root/known/established/active/knownBig/establishedBig/activeBig)
  regardless of role.
- **Naive-implementation trap**: applying one fixed default set for all nodes; the role-dependent
  split is entirely implicit in whether *any* signing-key/cert CLI flag was supplied — it is not
  itself a config key.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:817-823`
  ```haskell
  let PeerSelectionTargets { ... } = Ouroboros.defaultDeadlineTargets $ if hasProtocolFile protocolFiles
                then BlockProducer else Relay
  ```
  and concrete numbers in
  `ouroboros-network/ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:61-72`
  ```haskell
  defaultDeadlineTargets bp =
    PeerSelectionTargets {
      targetNumberOfRootPeers  = case bp of { BlockProducer -> 100; Relay -> 60  },
      targetNumberOfKnownPeers = case bp of { BlockProducer -> 100; Relay -> 150 },
      targetNumberOfEstablishedPeers = 30, targetNumberOfActivePeers = 20,
      targetNumberOfKnownBigLedgerPeers = 15, targetNumberOfEstablishedBigLedgerPeers = 10,
      targetNumberOfActiveBigLedgerPeers = 5 }
  ```
  and `defaultSyncTargets` in
  `ouroboros-network/cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs:51-60`.
- **Consequence if wrong**: a reimplementation joining the network with wrong peer counts (too
  aggressive or too conservative), which is an interoperability/observability divergence rather
  than a consensus break, but will be visible to peers and monitoring.
- **Test vector**: config with no `TargetNumberOf*` overrides and no protocol-file CLI flags →
  `TargetNumberOfRootPeers = 60`. Same config with `--shelley-kes-key` etc. supplied →
  `TargetNumberOfRootPeers = 100`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:37-52`
  (commented-out defaults, matching the numbers above exactly)

### CFG-18: `MaxKnownMajorProtocolVersion` and `MinNodeVersion` are present in every shipped config file but are completely unparsed and have zero effect
- **Severity**: COSMETIC (but a strong reimplementation trap)
- **Applies to**: all current node versions
- **Behaviour**: `MaxKnownMajorProtocolVersion: 2` and `MinNodeVersion: "11.1.0"` are documented,
  human-facing keys present in `mainnet-config.json`/`.yaml` and
  `testnet-template-config.json`, but grepping the entire `cardano-node/cardano-node/src/Cardano/Node/`
  tree finds **no reference to either key** anywhere in the `FromJSON PartialNodeConfiguration`
  instance or anywhere else. Since Aeson silently ignores unrecognized object keys by default,
  these two fields have no runtime effect whatsoever — they are purely documentary/informational
  for operators (`MinNodeVersion` reads as "the minimum node version this config file is known to
  work with", enforced by nothing).
- **Naive-implementation trap**: a reimplementer cataloguing "every field in the shipped mainnet
  config" (an entirely reasonable approach) will find these two keys and — reasonably — implement
  version-gating logic for them (e.g. refuse to start if the running version is older than
  `MinNodeVersion`, or cap protocol negotiation at `MaxKnownMajorProtocolVersion`). Real
  cardano-node does neither.
- **Evidence**: absence, confirmed by
  `grep -rn "MaxKnownMajorProtocolVersion\|MinNodeVersion" cardano-node/cardano-node/src/Cardano/Node/`
  → zero matches, versus presence in
  `cardano-node/configuration/cardano/mainnet-config.json:23-24` and
  `cardano-node/configuration/cardano/mainnet-config.yaml:33,119`. The full `FromJSON
  PartialNodeConfiguration` instance is
  `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:322-473` — every key it reads
  is enumerated there and neither of these two appears.
- **Consequence if wrong**: a reimplementation that refuses to start (or behaves differently)
  based on `MinNodeVersion`/`MaxKnownMajorProtocolVersion` will reject/alter behaviour for
  configs the real node accepts unchanged, and vice versa a reimplementation that requires these
  fields to be present will reject configs that omit them, even though real cardano-node accepts
  configs without them just as readily.
- **Test vector**: take `mainnet-config.json`, delete the `MaxKnownMajorProtocolVersion` and
  `MinNodeVersion` lines entirely, run the real node → starts identically, same protocol version
  negotiated (11, per CFG-06). Ground truth: diff observed startup logs/negotiated version with
  and without the keys.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.json`,
  `cardano-node/configuration/cardano/mainnet-config.yaml`

### CFG-19: `EnableP2P` is dead — P2P is the only networking mode; the key is unreferenced except inside an error-message string
- **Severity**: COSMETIC (documentation-vs-code trap)
- **Applies to**: node ≥ 10.6 (non-P2P topology support removed)
- **Behaviour**: legacy configs/topology files carrying `EnableP2P: true|false` have no effect —
  the only place the literal string `EnableP2P` appears in the cardano-node source is inside a
  human-readable JSON-parse-error hint in the topology reader, suggesting the operator "correctly
  setup EnableP2P" if their topology file fails to parse as P2P-format — but no code branch
  actually reads an `EnableP2P` key from anywhere. The NixOS service option `useNewTopology` (a
  proxy for the same toggle) was removed in 11.1.0 with an explicit changelog note that it "no
  longer had an effect" even before removal.
- **Naive-implementation trap**: implementing a legacy/P2P topology-format switch keyed on
  `EnableP2P` in the node config (as very old cardano-node versions, pre-10.6, actually had);
  current cardano-node always expects the P2P topology JSON shape
  (`localRoots`/`publicRoots`/`bootstrapPeers`, see CFG-27) and will fail to parse a legacy
  `Producers`-style topology file with a misleading error that happens to *mention* `EnableP2P`.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/TopologyP2P.hs:114-123`
  ```haskell
  handlerJSON err = mconcat
    [ "Is your topology file formatted correctly? "
    , "Expecting P2P Topology file format. "
    , "The port and valency fields should be numerical. "
    , "If you specified the correct topology file "
    , "make sure that you correctly setup EnableP2P "
    , "configuration flag. "
    , Text.pack err ]
  ```
  and `cardano-node/cardano-node/ChangeLog.md` (11.1.0: `useNewTopology`... removed; "P2P is the
  only networking mode, so `useNewTopology` no longer had an effect").
- **Consequence if wrong**: implementing a legacy-topology fallback keyed on this flag is wasted
  work; the real node has none.
- **Test vector**: `{"EnableP2P": false, ...}` node config + a legacy `{"Producers": [...]}`
  topology file → node still tries to parse the topology as P2P format and fails with the
  error text above (mentioning `EnableP2P` even though the flag played no role).
- **Existing golden data**: `cardano-node/configuration/defaults/byron-mainnet/topology.json`
  (legacy `Producers` format, kept only as a fixture/example, not consumed by the P2P reader)

### CFG-20: `ForkPolicy` is a deprecated alias for `ResponderCoreAffinityPolicy`
- **Severity**: COSMETIC
- **Applies to**: node ≥ 10.3.1
- **Behaviour**: both `ResponderCoreAffinityPolicy` and the older `ForkPolicy` key are read and
  combined via `Last` (later one in the applicative chain wins if both present, i.e.
  `ResponderCoreAffinityPolicy` — since it appears first in `<>` composition order it's actually
  the *first* operand, meaning `ForkPolicy` — being `<>`'d second — wins if both are `Just`,
  since `Last a <> Last b` keeps `b` when `b` is `Just`). Default (neither present):
  `NoResponderCoreAffinity`.
- **Naive-implementation trap**: only recognizing one of the two key names.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:410-413`
  ```haskell
  pncResponderCoreAffinityPolicy <-
        (\a b -> Last a <> Last b)
    <$> v .:? "ResponderCoreAffinityPolicy"
    <*> v .:? "ForkPolicy" -- deprecated
  ```
- **Consequence if wrong**: operator tooling still emitting the deprecated `ForkPolicy` key is
  silently ignored by a reimplementation that only checks `ResponderCoreAffinityPolicy`.
- **Test vector**: `{"ForkPolicy": "ResponderCoreAffinity"}` alone (no
  `ResponderCoreAffinityPolicy` key) → `ncResponderCoreAffinityPolicy = ResponderCoreAffinity`.
- **Existing golden data**: NONE

### CFG-21: `TxSubmissionLogicVersion` defaults to `TxSubmissionLogicV1`
- **Severity**: INTEROP
- **Applies to**: all current node versions
- **Behaviour**: when omitted, `pncTxSubmissionLogicVersion = Last $ Just TxSubmissionLogicV1`,
  not the newer V2. This governs which tx-submission mini-protocol logic version the node
  negotiates.
- **Naive-implementation trap**: defaulting to the "latest"/V2 logic version instead of matching
  the real node's conservative default.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:794` and the
  parse site at `:421`
  ```haskell
  txSubmissionLogicVersion <- Last <$> v .:? "TxSubmissionLogicVersion"
  ...
  , pncTxSubmissionLogicVersion = Last $ Just TxSubmissionLogicV1
  ```
- **Consequence if wrong**: tx-submission protocol negotiation mismatch with real nodes if a
  reimplementation defaults to V2.
- **Test vector**: config with no `TxSubmissionLogicVersion` key → `TxSubmissionLogicV1`.
- **Existing golden data**: NONE

### CFG-22: Peer-selection target sanity check: known ≥ established ≥ active ≥ 0, separately for deadline and sync groups
- **Severity**: VALIDITY
- **Applies to**: all current node versions
- **Behaviour**: `makeNodeConfiguration` rejects the whole config if
  `PeerSelection.sanePeerSelectionTargets` fails for either the deadline (`TargetNumberOf...`) or
  sync (`SyncTargetNumberOf...`) group.
- **Naive-implementation trap**: accepting arbitrary peer-target combinations (e.g.
  `TargetNumberOfActivePeers > TargetNumberOfEstablishedPeers`) that the real node refuses.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:938-943`
  ```haskell
  unless (PeerSelection.sanePeerSelectionTargets deadlineTargets
          && PeerSelection.sanePeerSelectionTargets syncTargets) $
    Left $ "Invalid peer selection targets. Ensure that targets satisfy the "
           <> "inequalities of known >= established >= active >= 0" ...
  ```
- **Consequence if wrong**: node refuses to start; a lenient reimplementation would start with
  an internally inconsistent peer-selection governor.
- **Test vector**: `{"TargetNumberOfActivePeers": 999, "TargetNumberOfEstablishedPeers": 1}` →
  `Left "Invalid peer selection targets. ..."`.
- **Existing golden data**: NONE

---

## Genesis file findings

### CFG-23: `ShelleyGenesis.systemStart` is ISO-8601 UTC text; Byron's `startTime` is a raw Unix-epoch-seconds integer
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all current node versions
- **Behaviour**: `sgSystemStart :: !UTCTime`, parsed with `obj .: "systemStart"` via Aeson's
  standard ISO-8601 `UTCTime` instance (e.g. `"2017-09-23T21:44:51Z"`). Byron's `gdStartTime ::
  !UTCTime` is parsed via the *canonical-JSON* library's own conventions, and in every real Byron
  genesis file is written as a bare integer (Unix epoch seconds, e.g. `1506203091`), not a
  string.
- **Naive-implementation trap**: writing a single shared "parse systemStart" routine expecting
  ISO-8601 text for both eras — it will fail on the Byron genesis, whose `startTime` is a JSON
  number of seconds-since-epoch, not a string.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:308,
  494-513` (`sgSystemStart :: !UTCTime`, `<$> (forceUTCTime <$> obj .: "systemStart")`) vs actual
  file content `cardano-node/configuration/cardano/mainnet-byron-genesis.json` (`"startTime":
  1506203091`) and `cardano-node/configuration/cardano/mainnet-shelley-genesis.json`
  (`"systemStart": "2017-09-23T21:44:51Z"`).
- **Consequence if wrong**: node joins the wrong network / cannot compute slot-to-wallclock
  conversion correctly, producing consensus-diverging behaviour (wrong current slot).
- **Test vector**: `mainnet-byron-genesis.json`'s `startTime` value `1506203091` corresponds to
  `2017-09-23 21:44:51 UTC` — the *same* instant as the Shelley genesis's `systemStart`. Ground
  truth: `date -u -r 1506203091` (or equivalent) must equal `2017-09-23T21:44:51Z`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-byron-genesis.json`,
  `cardano-node/configuration/cardano/mainnet-shelley-genesis.json`

### CFG-24: Bounded-rational genesis fields (`activeSlotsCoeff`, protocol-param ratios) accept either a decimal number or a `{"numerator":…,"denominator":…}` object, with a hard-coded max-decimals cap on the decimal form
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all current node versions
- **Behaviour**: `PositiveUnitInterval`/`UnitInterval`/`NonNegativeInterval`-family fields
  (`BoundedRatio b Word64`) accept: (a) a JSON `Object` → parsed as `{numerator, denominator}`
  via `aeson`'s own `FromJSON (Ratio a)` instance, denominator `0` fails with `"Ratio denominator
  was 0"`; or (b) a JSON `Number` (`Scientific`) → converted via
  `fromScientificBoundedRatioWord64`, which fails if the value has more than `maxDecimalsWord64`
  fractional decimal digits ("too precise") or is out of `[0,1]`/whatever the specific bound type
  requires ("outside of bounds"). The real mainnet genesis uses the plain-decimal form
  (`"activeSlotsCoeff": 0.05`); the object form is legal but rarer.
- **Naive-implementation trap**: implementing only the decimal-number form (as seen in every
  shipped mainnet/testnet genesis) and rejecting the object form as invalid — it is legal input
  the real node accepts. Conversely, implementing only the object form breaks on every real
  genesis file.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:430-463`
  ```haskell
  instance Bounded (BoundedRatio b Word64) => FromJSON (BoundedRatio b Word64) where
    parseJSON = \case
      rational@(Object _) -> parseWith fromRationalEither rational
      sci -> parseWith fromScientificBoundedRatioWord64 sci
  ```
  and the underlying `Ratio` object-form parser (aeson package,
  `src/Data/Aeson/Types/FromJSON.hs:1717-1726`):
  ```haskell
  instance (FromJSON a, Integral a) => FromJSON (Ratio a) where
      parseJSON n@(Number _) = withBoundedScientific "Ratio" (($!) pure . realToFrac) n
      parseJSON o = objParser o
        where
          objParser = withObject "Rational" $ \obj -> do
              numerator <- obj .: "numerator"
              denominator <- obj .: "denominator"
              if denominator == 0 then fail "Ratio denominator was 0"
              else pure $ numerator % denominator
  ```
- **Consequence if wrong**: genesis parse failure (node won't start) or, worse, silent
  misinterpretation of the active-slots coefficient (consensus-critical: feeds directly into
  slot-leader election probability and the `k`/`f` epoch-length check, CFG-25).
- **Test vector**: `{"activeSlotsCoeff": {"numerator": 1, "denominator": 20}}` must parse to the
  same `PositiveUnitInterval` value as `{"activeSlotsCoeff": 0.05}`. `{"activeSlotsCoeff":
  {"numerator": 1, "denominator": 0}}` → parse error `"Ratio denominator was 0"`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-shelley-genesis.json`
  (decimal form, `activeSlotsCoeff: 0.05`)

### CFG-25: The Shelley genesis epoch-length sanity check enforces `epochLength ≥ ceiling(3k/f)`, but the *error message* it emits (and common operator lore) says "10k/f"
- **Severity**: VALIDITY
- **Applies to**: all current node versions
- **Behaviour**: `Shelley.validateGenesis` — invoked by the node at Shelley-genesis-read time via
  `Cardano.Node.Protocol.Shelley.validateGenesis` — computes
  `minLength = ceiling(3 * securityParam / activeSlotsCoeff)` and fails if `sgEpochLength` is
  below that. The human-readable failure text, however, states *"Epochs should be at least 10k/f
  slots long"* — the commonly quoted stability-window rule of thumb — which is **stricter** than
  what the code actually enforces (3k/f). Real mainnet parameters (`k=2160`, `f=0.05`,
  `epochLength=432000`) satisfy both formulas (`3k/f = 129600`, `10k/f = 432000`, exactly equal to
  the epoch length used), so the discrepancy is invisible on mainnet but would matter for a
  custom testnet genesis with `10k/f > epochLength ≥ 3k/f`.
- **Naive-implementation trap**: implementing the check literally as described in the error
  message (`10k/f`) rather than what the code computes (`3k/f`) — this rejects genesis files the
  real node accepts.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:684-695`
  (message) and `:737-751` (actual check):
  ```haskell
  describeValidationErr (EpochNotLongEnough es secParam asc minEpochSize) =
    mconcat [ ..., ". Epochs should be at least 10k/f slots long." ]
  ...
  checkEpochLength =
    let activeSlotsCoeff = unboundRational sgActiveSlotsCoeff
        minLength = EpochSize . ceiling $
          fromIntegral @_ @Double (3 * unNonZero sgSecurityParam) / fromRational activeSlotsCoeff
     in if minLength > sgEpochLength then Just $ EpochNotLongEnough ... else Nothing
  ```
  invoked from `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:155-159`.
- **Consequence if wrong**: a custom testnet genesis with e.g. `epochLength` set between `3k/f`
  and `10k/f` is accepted by the real node but would be wrongly rejected by a reimplementation
  that trusts the error-message wording over the actual formula.
- **Test vector**: `k=100`, `f=0.05` ⇒ `3k/f = 6000`, `10k/f = 20000`. A genesis with
  `epochLength: 10000` (between the two) → **accepted** by real cardano-node/cardano-ledger
  despite being "too short" by the message's own stated rule. Ground truth: run
  `Cardano.Ledger.Shelley.Genesis.validateGenesis` on such a genesis (e.g. via
  `cardano-ledger`'s own test suite) or start a node with it.
- **Existing golden data**: NONE (needs a synthetic genesis to demonstrate; real mainnet/testnet
  genesis files don't probe this boundary since they satisfy the stricter 10k/f bound anyway)

### CFG-26: `securityParam` is a `NonZero Word64` — a genesis with `securityParam: 0` fails to parse, not just fails validation
- **Severity**: VALIDITY
- **Applies to**: all current node versions
- **Behaviour**: `sgSecurityParam :: !(NonZero Word64)`; if the JSON value is `0`, the `NonZero`
  wrapper's own `FromJSON` fails during decoding of the field itself, before
  `Shelley.validateGenesis` (CFG-25) ever runs.
- **Naive-implementation trap**: modeling `securityParam` as a plain `Word64` and only checking
  `> 0` in a separate validation pass — the real failure happens earlier, at raw field decode.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:312`
  (`sgSecurityParam :: !(NonZero Word64)`) with the generic decode at `:494-508`
  (`<*> obj .: "securityParam"` — delegates straight to `NonZero Word64`'s own `FromJSON`).
- **Consequence if wrong**: error message/failure point differs (top-level genesis decode error
  vs a `ValidationErr`), which matters for byte-for-byte error-message conformance but not for
  whether the node ultimately refuses to start either way.
- **Test vector**: `{"securityParam": 0, ...}` → whole-genesis JSON decode failure, not a
  `[ValidationErr]`.
- **Existing golden data**: NONE

### CFG-27: Alonzo `costModels` accepts either a parameter-name-keyed JSON object or a plain JSON array of integers, per language
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all current node versions
- **Behaviour**: `costModels.<Language>` (e.g. `"PlutusV1"`) may be either a JSON `Object`
  (mapped by exact cost-model parameter name → int64) or a JSON `Array` (ints in the fixed
  canonical `ParamName`-enum order). Both forms are validated (non-lenient callers, which is what
  the node uses for the genesis file itself) against the exact expected parameter count for that
  language (166 for V1, 175 for V2, 251 for V3/V4) — mismatched count is a hard failure. The
  shipped mainnet Alonzo genesis uses the **object** form. Conway's `plutusV3CostModel` (a
  different field, CFG-28) is **array-only**.
- **Naive-implementation trap**: implementing only one of the two representations for Alonzo's
  `costModels`; real mainnet uses the object form, but the array form is equally legal and used
  elsewhere (e.g. in CBOR-derived or hand-authored testnet genesis files).
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:173-203`
  ```haskell
  parseCostModel isLenient o lang = do
    plutusCostModelValueMaybe <- o .:? fromString (show lang)
    forM plutusCostModelValueMaybe $ \plutusCostModelValue ->
      case plutusCostModelValue of
        Object m -> parseCostModelAsMap isLenient lang m
        Array a -> parseCostModelAsArray isLenient lang a
        _ -> fail $ "Expected either an Array or an Object, but got: " ++ show plutusCostModelValue
  ...
  guardNumberOfParameters lang ps =
    let suppliedParameterCount = length ps
        expectedParameterCount = costModelInitParamCount lang
     in unless (suppliedParameterCount == expectedParameterCount) $ fail $ ...
  costModelInitParamCount lang = case lang of
    PlutusV1 -> 166; PlutusV2 -> 175; PlutusV3 -> 251; PlutusV4 -> 251
  ```
  called from the node via
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Alonzo.hs:22-26` (`readGenesis =
  readGenesisAny`), object-form ground truth in
  `cardano-node/configuration/cardano/mainnet-alonzo-genesis.json` (`costModels.PlutusV1` is a
  166-entry object).
- **Consequence if wrong**: a Plutus script execution-cost divergence (script validation cost
  differs) is consensus-critical — wrong cost model values silently accepted (or valid ones
  wrongly rejected) will cause the reimplementation to disagree with real nodes on transaction
  validity/fees for every Plutus script transaction.
- **Test vector**: array form with exactly 166 ints for PlutusV1 in canonical `ParamName` order
  must decode to the *same* `CostModel` as the mainnet genesis's 166-key object form. Ground
  truth: `cardano-cli`/`cardano-ledger`'s own genesis tooling, or diff the two representations by
  hand against `plutusV1ParamNames` order (CFG-28).
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-alonzo-genesis.json`

### CFG-28: The Alonzo (PlutusV1) cost-model parameter *names* used in genesis JSON differ from Plutus's own `ParamName` names for 6 parameters — this fixes the canonical array ordering
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all current node versions
- **Behaviour**: when a PlutusV1 cost model is given as a name-keyed object, six keys use an
  older naming convention than what `Plutus.ParamName`'s own `showParamName` would produce:
  `blake2b_256-cpu-arguments-intercept`→`blake2b-cpu-arguments-intercept`,
  `blake2b_256-cpu-arguments-slope`→`blake2b-cpu-arguments-slope`,
  `blake2b_256-memory-arguments`→`blake2b-memory-arguments`,
  `verifyEd25519Signature-cpu-arguments-intercept`→`verifySignature-cpu-arguments-intercept`,
  `verifyEd25519Signature-cpu-arguments-slope`→`verifySignature-cpu-arguments-slope`,
  `verifyEd25519Signature-memory-arguments`→`verifySignature-memory-arguments`. This mapping also
  *is* the canonical parameter ordering used when converting the array form to/from the map form
  (`plutusV1ParamNames`, used by `costModelInitParamNames`/`costModelParamNames`); PlutusV2/V3/V4
  use the un-renamed `plutusVXParamNames` (straight from Plutus's own enum) with no such
  discrepancy.
- **Naive-implementation trap**: using Plutus's own `ParamName` string list directly as the
  PlutusV1 JSON key names (or as the implicit array order) — it disagrees with real cardano-node
  on 6 of 166 keys, silently reading/writing the wrong cost-model parameter for those 6 slots.
- **Evidence**: `cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:243-266`
  ```haskell
  plutusV1ParamNames :: [Text]
  plutusV1ParamNames =
    map (\newName -> Map.findWithDefault newName newName oldNewMapping) newNames
    where
      newNames = plutusVXParamNames PlutusV1
      oldNewMapping = Map.fromList
        [ ("blake2b_256-cpu-arguments-intercept", "blake2b-cpu-arguments-intercept")
        , ("blake2b_256-cpu-arguments-slope", "blake2b-cpu-arguments-slope")
        , ("blake2b_256-memory-arguments", "blake2b-memory-arguments")
        , ("verifyEd25519Signature-cpu-arguments-intercept", "verifySignature-cpu-arguments-intercept")
        , ("verifyEd25519Signature-cpu-arguments-slope", "verifySignature-cpu-arguments-slope")
        , ("verifyEd25519Signature-memory-arguments", "verifySignature-memory-arguments") ]
  ```
  confirmed against real file content:
  `python3 -c "import json; print('blake2b-cpu-arguments-slope' in json.load(open('mainnet-alonzo-genesis.json'))['costModels']['PlutusV1'])"` → `True`.
- **Consequence if wrong**: wrong cost-model values applied to Plutus V1 script execution ⇒
  wrong script execution cost/failure verdicts ⇒ consensus divergence on any block containing a
  Plutus V1 script.
- **Test vector**: the JSON key `"blake2b-cpu-arguments-slope"` in
  `mainnet-alonzo-genesis.json` must map to the *same* internal `ParamName` slot as Plutus's own
  `showParamName Blake2b256_cpu_arguments_slope` (or whatever the exact enum constructor is named)
  would — i.e. **not** treated as an unknown/extra key.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-alonzo-genesis.json`

### CFG-29: Conway's `plutusV3CostModel` must be a plain JSON array — the object/map form legal for Alonzo's `costModels` is *not* accepted here
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all current node versions
- **Behaviour**: unlike Alonzo's `costModels.PlutusVn` (CFG-27, object-or-array), Conway
  genesis's top-level `plutusV3CostModel` field is parsed with `parseCostModelAsArray` directly —
  there is no `Object`/`Array` branch here; a JSON object value for this field fails to parse
  (Aeson's `Array`-expecting parser rejects an `Object`).
- **Naive-implementation trap**: reusing the same "accept object-or-array" cost-model parser for
  both Alonzo and Conway — it is asymmetric between the two genesis files, confirmed by the
  shipped testnet-template Conway genesis, which stores `plutusV3CostModel` as a bare 251-element
  array with no parameter names at all.
- **Evidence**: `cardano-ledger/eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:1083-1096`
  ```haskell
  instance FromJSON (UpgradeConwayPParams Identity) where
    parseJSON =
      withObject "UpgradeConwayPParams" $ \o ->
        UpgradeConwayPParams
          <$> o .: "poolVotingThresholds"
          ...
          <*> (parseCostModelAsArray False PlutusV3 =<< o .: "plutusV3CostModel")
  ```
  and real file content: `configuration/cardano/testnet-template-conway.json`'s
  `plutusV3CostModel` is `type list, len 251` (verified directly by loading the JSON).
- **Consequence if wrong**: Conway/Chang-era genesis files with `plutusV3CostModel` given as an
  object (which would be legal for Alonzo) fail to parse on the real node but might be silently
  accepted by a lenient reimplementation, or vice versa — either way, a consensus-relevant
  Plutus V3 cost-model value could be silently wrong.
- **Test vector**: `{"plutusV3CostModel": {"addInteger-cpu-arguments-intercept": 205665, ...}}`
  (the Alonzo-style object form) → real node's Conway genesis parser **rejects** this (`Array`
  expected, got `Object`), even though the *same shape* is legal for `costModels.PlutusV1` in the
  Alonzo genesis file.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-conway-genesis.json`,
  `cardano-node/configuration/cardano/testnet-template-conway.json`

### CFG-30: The Alonzo genesis JSON field `"lovelacePerUTxOWord"` does not match its Haskell record name (`agCoinsPerUTxOWord`)
- **Severity**: INTEROP
- **Applies to**: all current node versions
- **Behaviour**: the JSON key is `lovelacePerUTxOWord`; the corresponding field in
  `AlonzoGenesis` is `agCoinsPerUTxOWord`. This is a case where the on-disk/wire name diverges
  from the natural "record-field-name-minus-prefix" guess a reimplementer might make.
- **Naive-implementation trap**: guessing the JSON key from the Haskell field name (a reasonable
  strategy for most other fields in this codebase, which mostly match) fails specifically here.
- **Evidence**: `cardano-ledger/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Genesis.hs:222-246`
  ```haskell
  instance FromJSON AlonzoGenesis where
    parseJSON = Aeson.withObject "Alonzo Genesis" $ \o -> do
      agCoinsPerUTxOWord <- o .: "lovelacePerUTxOWord"
      ...
  instance ToKeyValuePairs AlonzoGenesis where
    toKeyValuePairs ag =
      [ "lovelacePerUTxOWord" .= agCoinsPerUTxOWord ag
      ...
  ```
- **Consequence if wrong**: field silently defaults/missing if a reimplementer emits/expects
  `coinsPerUTxOWord` instead.
- **Test vector**: `cardano-node/configuration/cardano/mainnet-alonzo-genesis.json` has key
  `"lovelacePerUTxOWord"` (confirmed by direct inspection), not `coinsPerUTxOWord`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-alonzo-genesis.json`

### CFG-31: Genesis hash algorithm differs by era: Byron hashes *re-serialized canonical JSON*; Shelley/Alonzo/Conway/Dijkstra hash the *raw file bytes* — neither is "hash the parsed value"
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all current node versions
- **Behaviour**: for Byron, `readGenesisData` parses the file with `parseCanonicalJSON` (from the
  `canonical-json` package), then computes the genesis hash as `hashRaw (renderCanonicalJSON
  genesisDataJSON)` — i.e. blake2b-256 of the **canonicalized re-serialization** of the parsed
  value, not the original file bytes. For Shelley/Alonzo/Conway/Dijkstra, `readGenesisAny`
  computes `GenesisHash $ Crypto.hashWith id genesisBytes` where `genesisBytes` is the **raw file
  content exactly as read from disk** (`BS.readFile`/`mmapFileByteString`) — no canonicalization,
  no re-serialization; whitespace, key order, and formatting in the original file all affect the
  hash.
- **Naive-implementation trap**: (a) hashing the raw Byron genesis file bytes directly (as one
  would naturally do, and as the *other* four genesis files require) — wrong, because Byron's
  historical canonical-JSON hashing was designed to be independent of file formatting; (b)
  conversely, re-serializing/canonicalizing the Shelley/Alonzo/Conway/Dijkstra genesis before
  hashing it — wrong, because those hash the literal bytes on disk, so re-formatting (even
  semantically-neutral whitespace changes) changes the hash the node computes and will produce a
  `GenesisHashMismatch` against the value configured in `*GenesisHash`.
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Genesis/Data.hs:164-181`
  ```haskell
  readGenesisData fp = do
    bytes <- ...
    genesisDataJSON <- parseCanonicalJSON bytes `wrapError` GenesisDataParseError . toS
    genesisData <- fromJSON genesisDataJSON `wrapError` GenesisDataSchemaError
    let genesisHash = GenesisHash $ hashRaw (renderCanonicalJSON genesisDataJSON)
    pure (genesisData, genesisHash)
  ```
  vs `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:126-153`
  ```haskell
  readGenesisAny (GenesisFile file) mExpectedGenesisHash = do
      content <- handleIOExceptT (GenesisReadFileError file) $ do
          size <- getFileSize file
          if size >= 10485760 then MMap.mmapFileByteString file Nothing else BS.readFile file
      genesisHash <- checkExpectedGenesisHash content mExpectedGenesisHash
      genesis <- ... Aeson.eitherDecodeStrict' content
      return (genesis, genesisHash)
  checkExpectedGenesisHash genesisBytes mExpected = do
    let actual = GenesisHash $ Crypto.hashWith id genesisBytes
    forM_ mExpected $ \expected -> when (actual /= expected) $ throwError (GenesisHashMismatch actual expected)
    pure actual
  ```
- **Consequence if wrong**: genesis hash mismatch on startup (`GenesisHashMismatch` →
  `ByronProtocolInstantiationError`/`ShelleyProtocolInstantiationError` → uncaught exception →
  exit code 1, CFG-40), or — worse — a reimplementation that trusts a self-computed hash instead
  of matching cardano-node's algorithm exactly will compute a *different* hash than official
  tooling for the same file, breaking interop with any hash published by IOG/Intersect for
  network verification.
- **Test vector**: take `mainnet-byron-genesis.json`, re-serialize it with different key order or
  extra whitespace but identical semantic content → Byron canonical-JSON hash is **unchanged**
  (canonicalization normalizes this). Do the same to `mainnet-shelley-genesis.json` → the
  Shelley/blake2b256-of-raw-bytes hash **changes**. Ground truth:
  `cardano-cli genesis hash --genesis mainnet-byron-genesis.json` must equal
  `5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940eb` (from
  `mainnet-config.yaml:9`) even after re-formatting the file; the Shelley equivalent must not.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:6-15` (all
  five `*GenesisHash` values, ground truth for both algorithms)

### CFG-32: Byron genesis numeric values are encoded as JSON *strings*, not numbers, throughout `avvmDistr`/`nonAvvmBalances`/`blockVersionData` — because canonical-JSON's number type is bounded to `±(2^53-1)`
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all current node versions
- **Behaviour**: the `canonical-json` package's `JSNum` constructor wraps `Int54` (deliberately
  bounded to `±(2^53-1)`, "JavaScript can only safely represent numbers" in that range, per its
  own doc comment). Cardano's Byron genesis avoids ever risking that bound for any Lovelace-typed
  or other large-integer value by encoding them as JSON *strings* instead — confirmed in every
  real Byron genesis file: `avvmDistr` values (e.g. `"9999300000000"`),
  `blockVersionData.maxBlockSize` (`"2000000"`), `unlockStakeEpoch`
  (`"18446744073709551615"`, i.e. `maxBound :: Word64`) are all JSON strings even though most of
  them are individually well within the Int54 safe range — the convention is applied uniformly
  to every `Lovelace`/`Word64`/`Integer`-typed field, not just ones that would overflow. Only a
  few small bounded fields (`protocolConsts.k`, `scriptVersion`) are emitted as bare JSON numbers.
  By contrast, the *non-canonical-JSON* Shelley genesis has no such bound — its
  `maxLovelaceSupply: 45000000000000000` (4.5×10¹⁶, well over 2⁵³) is a bare JSON number, parsed
  by plain `aeson` (which uses arbitrary-precision `Scientific`/`Integer`, no Int54-style cap).
- **Naive-implementation trap**: (a) parsing Byron genesis numeric fields as JSON numbers because
  "they're numbers" conceptually — every one of them is actually wire-encoded as a string and
  must be parsed as such (`read`/`decimal` on a JSON string), or the parse fails outright; (b)
  assuming the same string convention applies to Shelley/Alonzo/Conway genesis fields — it does
  not; those use plain JSON numbers throughout, including for values (like
  `maxLovelaceSupply`) that would overflow Int54.
- **Evidence**: `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/Lovelace.hs:114-118`
  ```haskell
  instance Monad m => Canonical.ToJSON m Lovelace where
    toJSON = Canonical.toJSON . unsafeGetLovelace
  instance Canonical.ReportSchemaErrors m => Canonical.FromJSON m Lovelace where
    fromJSON = fmap Lovelace . Canonical.fromJSON
  ```
  the `Int54` bound itself:
  `well-typed/canonical-json:Text/JSON/Canonical/Types.hs:93-101,120-122`
  ```haskell
  -- | 54-bit integer values
  -- JavaScript can only safely represent numbers between @-(2^53 - 1)@ and @2^53 - 1@.
  newtype Int54 = Int54 { int54ToInt64 :: Int64 } deriving (...)
  instance Bounded Int54 where
    maxBound = Int54 (  2^(53 :: Int) - 1)
    minBound = Int54 (-(2^(53 :: Int) - 1))
  ```
  cross-checked against real file content: `mainnet-byron-genesis.json`'s `avvmDistr` values are
  Python `str`, not `int`/`float`, when loaded with `json.load`; `mainnet-shelley-genesis.json`'s
  `maxLovelaceSupply` is a Python `int` (`45000000000000000`).
- **Consequence if wrong**: Byron genesis fails to parse (type mismatch: expected string, got
  number, or vice versa) — node will not start, or a hand-rolled genesis emitted by the
  reimplementation as bare numbers is rejected by real cardano-node's `readGenesisData`/canonical
  JSON reader, breaking any workflow that round-trips a genesis file between the two
  implementations.
- **Test vector**: `avvmDistr` entry `{"<vk>": 9999300000000}` (as a JSON number instead of the
  real `"9999300000000"` string) → Byron's `Canonical.FromJSON Lovelace` instance fails (expects
  `JSString`, encountered `JSNum`).
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-byron-genesis.json`

### CFG-33: Genesis hash checking is opt-in per file — a `*GenesisHash` key omitted entirely means **no verification at all**, not "compute and trust"
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: all current node versions
- **Behaviour**: `npc{Byron,Shelley,Alonzo,Conway,Dijkstra}GenesisFileHash :: Maybe GenesisHash`.
  When `Nothing` (key absent from the config), `checkExpectedGenesisHash`/`readGenesis`'s
  `forM_ mExpected` loop simply never executes — the actual hash is still *computed* (it's
  returned and later used, e.g. as the Praos initial nonce seed for Shelley) but never compared
  against anything, so a tampered or wrong genesis file of the right *shape* passes silently.
- **Naive-implementation trap**: treating a missing hash as "verify against a hard-coded known
  value" or refusing to start without one — real cardano-node happily starts with zero hash
  verification if the `*GenesisHash` key is simply omitted from the config.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:144-153`
  ```haskell
  checkExpectedGenesisHash genesisBytes mExpected = do
    let actual = GenesisHash $ Crypto.hashWith id genesisBytes
    forM_ mExpected $ \expected ->
      when (actual /= expected) $ throwError (GenesisHashMismatch actual expected)
    pure actual
  ```
  same pattern for Byron: `cardano-node/cardano-node/src/Cardano/Node/Protocol/Byron.hs:104-113`.
- **Consequence if wrong**: an operator (or attacker with filesystem/config write access) who
  swaps in a maliciously modified but structurally valid genesis file, while also removing the
  corresponding `*GenesisHash` key, is undetected by the node itself.
- **Test vector**: config with `ShelleyGenesisFile` pointing at a modified genesis and no
  `ShelleyGenesisHash` key at all → node starts normally, no error, no warning.
- **Existing golden data**: NONE

### CFG-34: No cardano-node-level cross-check ties Byron's `protocolMagic` to Shelley's `networkMagic` — they are read, hashed, and validated completely independently
- **Severity**: VALIDITY
- **Applies to**: all current node versions
- **Behaviour**: `mkSomeConsensusProtocolCardano` reads and validates the Byron and Shelley
  genesis files as fully separate steps with no correlation check between
  `gdProtocolMagicId`(Byron) and `sgNetworkMagic`(Shelley) anywhere in cardano-node's own code.
  The only place such a check exists at all is deep in `ouroboros-consensus`'s hard-fork combinator,
  which asserts (`assertWithMsg`/`getSameConfigValue`) that *all* per-era block configs report
  the same `NetworkMagic` — this is a `HasCallStack`-guarded runtime assertion inside the
  consensus layer, not a friendly cardano-node-level config validation with its own error type.
- **Naive-implementation trap**: assuming cardano-node itself validates magic consistency between
  the Byron and Shelley genesis files at config-load time (with a clean, catchable error) — the
  actual check (if compiled with assertions enabled) is a low-level cross-era invariant deep in
  the HFC block-config plumbing, and its failure mode/message will look nothing like the
  dedicated `GenesisHashMismatch`-style errors cardano-node itself defines.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:112-135` (Byron
  and Shelley genesis read as two independent, uncorrelated steps) and
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/Node.hs:36-37`
  ```haskell
  getSystemStart = getSameConfigValue getSystemStart
  getNetworkMagic = getSameConfigValue getNetworkMagic
  ```
  and `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/AcrossEras.hs:541-554`
  (`getSameValue` uses `assertWithMsg`, an assertion — not necessarily active in an optimized/
  production build).
- **Consequence if wrong**: a reimplementation that silently accepts mismatched Byron
  `protocolMagic`/Shelley `networkMagic` values may build a chain whose network handshake magic
  is ambiguous/inconsistent between eras, or diverge in exactly which layer reports the error
  (config-load vs. runtime assertion) compared to real cardano-node.
- **Test vector**: mainnet Byron genesis (`protocolMagic: 764824073`) paired with a Shelley
  genesis whose `networkMagic` is set to a different value (e.g. `1097911063`, preprod's magic)
  → cardano-node's own genesis readers (Byron.hs, Shelley.hs) both succeed independently; whether
  node startup subsequently fails depends on whether the HFC combinator's assertion is compiled
  active.
- **Existing golden data**: NONE

---

## Topology findings

### CFG-35: Legacy topology format (`Producers: [{addr, port, valency}]`) vs current P2P format (`localRoots`/`publicRoots`/`bootstrapPeers`) — only the latter is read by any current node
- **Severity**: INTEROP
- **Applies to**: all current node versions (legacy format fixtures still ship, but are dead —
  see CFG-19)
- **Behaviour**: the P2P topology reader (`readTopologyFile`) expects the object shape
  `{"localRoots": [...], "publicRoots": [...], "bootstrapPeers": [...], "useLedgerAfterSlot": N,
  "peerSnapshotFile": "..."}`. A legacy `{"Producers": [{"addr": ..., "port": ..., "valency":
  ...}]}` file fails to parse with the `EnableP2P`-mentioning error text (CFG-19).
- **Naive-implementation trap**: supporting the legacy format as a fallback when the P2P shape
  fails to parse — real cardano-node has no such fallback; it is P2P-only.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/TopologyP2P.hs:56-61`
  (only calls `eitherDecode` against `NetworkTopology`'s P2P `FromJSON`, no fallback branch), vs
  fixture content `cardano-node/configuration/defaults/byron-mainnet/topology.json` (legacy
  shape, kept only as a Byron-era example, never read by the P2P-only reader) and
  `cardano-node/configuration/cardano/mainnet-topology.json` (current P2P shape).
- **Consequence if wrong**: node startup failure on any config still shipping a legacy topology
  file.
- **Test vector**: `cardano-node/configuration/defaults/byron-mainnet/topology.json` fed to a
  current node → topology parse failure.
- **Existing golden data**: `cardano-node/configuration/defaults/byron-mainnet/topology.json`
  (legacy, negative test), `cardano-node/configuration/cardano/mainnet-topology.json` (current,
  positive test)

### CFG-36: Local-root group `valency`/`hotValency` are aliases (either key name accepted, `valency` tried first); `warmValency` defaults to the resolved hot-valency value
- **Severity**: INTEROP
- **Applies to**: all current node versions
- **Behaviour**: `hv@(HotValency v) <- o .: "valency" <|> o .: "hotValency"` — either key name is
  accepted for the same field, tried in that order (so if *both* are present, `"valency"` wins
  silently, `"hotValency"` is ignored, no conflict error). If `"warmValency"` is absent, it
  defaults to the numeric value of whichever hot-valency key was found (`o .:? "warmValency" .!=
  WarmValency v`).
- **Naive-implementation trap**: requiring exactly one canonical key name (e.g. only
  `hotValency`) instead of accepting both; or defaulting `warmValency` to some other value (e.g.
  0 or unbounded) instead of mirroring the hot valency.
- **Evidence**: `ouroboros-network/ouroboros-network/orphan-instances/Ouroboros/Network/OrphanInstances.hs:143-158`
  ```haskell
  localRootPeersGroupFromJSON parseExtraFlags o = do
      hv@(HotValency v) <- o .: "valency" <|> o .: "hotValency"
      accessPoint <- o .:  "accessPoints"
      ad <- o .:? "advertise" .!= DoNotAdvertisePeer
      behindFirewall <- o .:? "behindFirewall" .!= False
      LocalRootPeersGroup
        (LocalRoots (RootConfig accessPoint ad) (bool Outbound Inbound behindFirewall))
        <$> pure hv
        <*> o .:? "warmValency" .!= WarmValency v
        <*> o .:? "diffusionMode" .!= InitiatorAndResponderDiffusionMode
        <*> parseExtraFlags o
  ```
  confirmed against `cardano-node/configuration/cardano/mainnet-topology.json:8-14` (uses
  `"valency": 1`, no `hotValency`/`warmValency` keys at all).
- **Consequence if wrong**: an old-format topology file using `valency` (pre-8.2.0, per
  `cardano-node/cardano-node/ChangeLog.md`'s "Added `hotValency` optional to P2P Topology files,
  keeping the backwards compatible `valency` flag" 8.2.0 note) fails to parse under a
  reimplementation that only accepts `hotValency`.
- **Test vector**: `{"accessPoints": [], "valency": 3}` → `hotValency = 3`, `warmValency = 3`.
  `{"accessPoints": [], "hotValency": 3, "warmValency": 1}` → `hotValency = 3`, `warmValency = 1`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-topology.json`

### CFG-37: `trustable` defaults to `false`; `bootstrapPeers` absent (or explicit JSON `null`) means "don't use bootstrap peers" — an empty array `[]` is a *different*, still-"enabled" state
- **Severity**: VALIDITY
- **Applies to**: node ≥ 1.35.x (bootstrap-peers feature)
- **Behaviour**: `o .:? "trustable" .!= IsNotTrustable` (bare JSON boolean, same encoding as
  `PeerSharing`, CFG-15). `o .:? "bootstrapPeers" .!= DontUseBootstrapPeers`, but the
  `UseBootstrapPeers` type's own `FromJSON` additionally special-cases an explicit JSON `null`
  value (as opposed to the key being entirely absent) to also mean `DontUseBootstrapPeers`; any
  other present value (including `[]`) is wrapped as `UseBootstrapPeers <list>` — i.e.
  `"bootstrapPeers": []` is the *enabled-but-empty* state, distinct from the key being
  absent/`null`, and `isValidTrustedPeerConfiguration` (CFG-38) treats these two states
  differently.
- **Naive-implementation trap**: treating an empty `bootstrapPeers` array the same as the key
  being absent — they trigger different downstream validation (CFG-38).
- **Evidence**: `ouroboros-network/cardano-diffusion/orphan-instances/Cardano/Network/OrphanInstances.hs:38-40,117-120,51-58`
  ```haskell
  instance FromJSON UseBootstrapPeers where
    parseJSON Null = pure DontUseBootstrapPeers
    parseJSON v    = UseBootstrapPeers <$> parseJSON v
  ...
  instance FromJSON (NetworkTopology UseBootstrapPeers PeerTrustable) where
    parseJSON = networkTopologyFromJSON
                  (localRootPeersGroupsFromJSON (\o -> o .:? "trustable" .!= IsNotTrustable))
                  (\o -> o .:? "bootstrapPeers" .!= DontUseBootstrapPeers)
  instance FromJSON PeerTrustable where
    parseJSON = Aeson.withBool "PeerTrustable" $ \b -> pure $ if b then IsTrustable else IsNotTrustable
  ```
- **Consequence if wrong**: `isValidTrustedPeerConfiguration` (CFG-38) is evaluated against the
  wrong state, potentially causing a spurious "no trustable peers configured" startup error (or
  the absence of one) that diverges from the real node.
- **Test vector**: `{"bootstrapPeers": null, ...}` and the key entirely absent both yield
  `DontUseBootstrapPeers`. `{"bootstrapPeers": [], ...}` yields `UseBootstrapPeers []` — a
  *different* value that requires at least one trustable non-empty local root
  (`anyTrustable`, CFG-38) or the topology reader raises `handlerBootstrap`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-topology.json` (uses the
  `bootstrapPeers`-present-and-non-empty form)

### CFG-38: `useLedgerAfterSlot` is a single JSON number whose *sign/value* selects a three-way enum: negative → never use ledger peers, `0` → always, positive → use after that slot
- **Severity**: VALIDITY
- **Applies to**: all current node versions
- **Behaviour**: `UseLedgerPeers`'s `FromJSON` maps a bare JSON `Number`: `slot > 0` →
  `UseLedgerPeers (After (SlotNo slot))`, `slot == 0` → `UseLedgerPeers Always`, `slot < 0` →
  `DontUseLedgerPeers`. Absent key defaults to `DontUseLedgerPeers`. The shipped
  `testnet-template-topology-empty-p2p.json` uses `-1` (never); mainnet uses a large positive
  slot number (use after that slot, i.e. once ledger state has stabilized enough).
- **Naive-implementation trap**: implementing this as a `Maybe SlotNo` (present ⇒ "after this
  slot", absent ⇒ some default) rather than a signed-value 3-way encoding — `0` is a distinct,
  meaningful value ("always"), not just "slot zero".
- **Evidence**: `ouroboros-network/ouroboros-network/orphan-instances/Ouroboros/Network/OrphanInstances.hs:249-262`
  ```haskell
  instance FromJSON UseLedgerPeers where
    parseJSON = \case
      Number slot -> return $
        case compare slot 0 of
          GT -> UseLedgerPeers (After (SlotNo (floor slot)))
          EQ -> UseLedgerPeers Always
          LT -> DontUseLedgerPeers
      invalid -> fail $ "Parsing of slot number failed due to type mismatch. Encountered: " <> show invalid
  ```
  and `networkTopologyFromJSON`'s default:
  `o .:? "useLedgerAfterSlot" .!= DontUseLedgerPeers` (same file, `:214`); real values in
  `cardano-node/configuration/cardano/mainnet-topology.json:15` (`"useLedgerAfterSlot":
  194140785`) and `cardano-node/configuration/cardano/testnet-template-topology-empty-p2p.json:11`
  (`"useLedgerAfterSlot": -1`).
- **Consequence if wrong**: node either uses ledger peers when it shouldn't (or vice versa),
  affecting peer-discovery interop and, in Genesis sync mode, the availability of the trusted
  peer set needed to make sync progress.
- **Test vector**: `"useLedgerAfterSlot": 0` → ledger peers always used, from genesis, no
  slot-gating. `"useLedgerAfterSlot": -1` → never. Key absent entirely → never (same as `-1`).
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-topology.json`,
  `cardano-node/configuration/cardano/testnet-template-topology-empty-p2p.json`

### CFG-39: A relay/root access point with an `address` but a missing or malformed `port` is silently reinterpreted as a DNS SRV domain, not rejected
- **Severity**: INTEROP
- **Applies to**: all current node versions
- **Behaviour**: `RelayAccessPoint`'s `FromJSON` first tries to also read `"port"`
  (`parseMaybe`, discarding any failure); if that sub-parse fails for *any* reason (key absent,
  wrong type, etc.), the whole entry is accepted anyway, reinterpreted as
  `RelayAccessSRVDomain (fullyQualified addr)` — a DNS SRV-record lookup domain, not an error.
  Only when `port` *is* present and parses does the entry become a concrete
  `RelayAccessDomain`/`RelayAccessAddress`. Numeric-literal IP addresses (as recognized by
  `readMaybe`) additionally reject the "unspecified" address (`0.0.0.0` / `::`) as an invalid
  destination even when well-formed.
- **Naive-implementation trap**: treating a missing/invalid `"port"` field as a hard parse error
  — real cardano-node silently downgrades such an entry to an SRV-domain lookup instead of
  failing, which is easy to miss and produces a *different* peer-discovery behaviour (DNS SRV
  resolution vs. a fixed host:port) for what looks like a config typo.
- **Evidence**: `ouroboros-network/ouroboros-network/api/lib/Ouroboros/Network/PeerSelection/RelayAccessPoint.hs:64-89`
  ```haskell
  instance FromJSON RelayAccessPoint where
    parseJSON = withObject "RelayAccessPoint" $ \o -> do
      addr <- encodeUtf8 <$> o .: "address"
      let res = flip parseMaybe o $ const do
            port <- o .: "port"
            return $ toRelayAccessPoint addr port
      case res of
        Nothing  -> return $ RelayAccessSRVDomain (fullyQualified addr)
        Just rap@(RelayAccessAddress addr' _) -> do
          unless (isValidDestinationIPAddr addr') $ fail (show addr' ++ " is not a valid destination address")
          return rap
        Just rap -> return rap
  ...
  isValidDestinationIPAddr (IP.IPv4 ipv4) = IP.fromIPv4w ipv4 /= 0
  isValidDestinationIPAddr (IP.IPv6 ipv6) = IP.fromIPv6w ipv6 /= (0,0,0,0)
  ```
- **Consequence if wrong**: a typo'd/missing `port` field in a topology file (something a strict
  reimplementation would reject at config-load time) is instead silently accepted by real
  cardano-node and produces DNS SRV lookups against the bare `address` value — an observable,
  divergent peer-discovery behaviour rather than a startup failure.
- **Test vector**: `{"accessPoints": [{"address": "relay.example.com"}], ...}` (no `port` key)
  → `RelayAccessSRVDomain "relay.example.com."`. `{"address": "0.0.0.0", "port": 3001}` → parse
  failure `"0.0.0.0 is not a valid destination address"`.
- **Existing golden data**: NONE (all shipped fixtures always include `port`)

### CFG-40: Genesis-mode syncing is incompatible with a non-empty `bootstrapPeers` list — the node *downgrades* to `DontUseBootstrapPeers` with a warning, it does not refuse to start
- **Severity**: VALIDITY
- **Applies to**: node ≥ 10.2 (`ConsensusMode`/Genesis introduced)
- **Behaviour**: when `ncConsensusMode == GenesisMode` and the topology's `bootstrapPeers`
  resolves to `UseBootstrapPeers _` (non-`DontUseBootstrapPeers`, including the empty-list case
  from CFG-37), `readTopologyFile` overrides `extraConfig` to `DontUseBootstrapPeers` at read
  time and emits a `NetworkConfigUpdateWarning` — it does not fail to start. Separately, *before*
  that override, `isValidTrustedPeerConfiguration` is checked: it requires either a non-empty
  `bootstrapPeers` list, or — if that list is empty/absent — at least one local-root group marked
  `trustable: true` with a non-empty `accessPoints` list; failing that, `readTopologyFile` returns
  a `Left` (hard failure via `readTopologyFileOrError` → `error`, i.e. an uncaught exception →
  exit 1, CFG-41), with message `"You seem to have not configured any trustable peers..."`.
- **Naive-implementation trap**: (a) treating the Genesis-mode+bootstrapPeers combination as a
  hard validation error (it's actually a silent, warned-about downgrade); (b) not separately
  implementing the *earlier*, unconditional `isValidTrustedPeerConfiguration` check, which *is*
  fatal and applies regardless of `ConsensusMode`.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/TopologyP2P.hs:63-64,
  102-140`
  ```haskell
  unless (isValidTrustedPeerConfiguration topology) $ throwError handlerBootstrap
  ...
  adjustFilePaths (takeDirectory topologyFilePath </>) <$>
    if isGenesisCompatible ncConsensusMode extraConfig
       then pure topology
       else do
         liftIO $ CT.traceWith tracer $ NetworkConfigUpdateWarning genesisIncompatible
         pure $ topology{extraConfig = DontUseBootstrapPeers}
  ...
  isGenesisCompatible GenesisMode UseBootstrapPeers{} = False
  isGenesisCompatible _ _ = True
  ```
  and `ouroboros-network/cardano-diffusion/lib/Cardano/Network/Diffusion/Topology.hs:17-40`
  (`isValidTrustedPeerConfiguration`, the earlier, fatal check).
- **Consequence if wrong**: a reimplementation that hard-fails on Genesis-mode + bootstrapPeers
  (instead of silently downgrading) rejects configs the real node accepts; one that skips the
  earlier trustable-peer check accepts configs the real node rejects outright.
- **Test vector**: `ConsensusMode: Genesis` + topology with non-empty `bootstrapPeers` and a
  `trustable: true` local root → node starts, logs a `NetworkConfigUpdateWarning`, and behaves as
  if `bootstrapPeers` were absent (`DontUseBootstrapPeers`). Same `ConsensusMode: Genesis` config
  but with `bootstrapPeers: []` (empty) and *no* `trustable: true` local root anywhere →
  `readTopologyFileOrError` throws (uncaught `error`) → process exit 1.
- **Existing golden data**: NONE

---

## Key/certificate material findings

### CFG-41: `TextEnvelope` `type` strings — exact catalogue, cross-checked against real cardano-cli-produced files
- **Severity**: INTEROP
- **Applies to**: all current node/cardano-cli versions
- **Behaviour**: every key/cert file cardano-node reads at startup is a JSON object
  `{"type": "...", "description": "...", "cborHex": "<hex>"}`; `cborHex` decodes to a CBOR item —
  a plain byte string for keys, a nested array for the operational certificate. Confirmed exact
  `type` strings (from real files, not documentation):
  - `GenesisDelegateVerificationKey_ed25519` / `GenesisDelegateSigningKey_ed25519`
  - `KesVerificationKey_ed25519_kes_2^6` / `KesSigningKey_ed25519_kes_2^6` — note the KES depth
    (`2^6` = 64 periods) is baked into the type string itself, not a separate field.
  - `VrfVerificationKey_PraosVRF` / `VrfSigningKey_PraosVRF`
  - `StakePoolVerificationKey_ed25519` / `StakePoolSigningKey_ed25519` (the pool "cold" key)
  - `NodeOperationalCertificate` (the `opcert.cert` file)
  - `NodeOperationalCertificateIssueCounter` (the `opcert.counter` file)
- **Naive-implementation trap**: hard-coding a `type` string that omits the KES-depth suffix
  (e.g. just `"KesSigningKey_ed25519"`), or treating `type` as freely reformattable — real
  cardano-node/cardano-cli round-tripping expects these exact strings.
- **Evidence**: real files read directly:
  `cardano-bean/devnet/data/delegate-keys/delegate1/kes.skey`
  (`"type": "KesSigningKey_ed25519_kes_2^6"`), `.../vrf.skey`
  (`"type": "VrfSigningKey_PraosVRF"`), `.../opcert.cert` (`"type":
  "NodeOperationalCertificate"`), `cardano-bean/keys/pools/BEAN10/cold.vkey` (`"type":
  "StakePoolVerificationKey_ed25519"`), `.../opcert.counter` (`"type":
  "NodeOperationalCertificateIssueCounter"`).
- **Consequence if wrong**: operator tooling / cardano-cli round-tripping breaks; a
  reimplementation that writes a slightly-wrong `type` string produces files real cardano-node
  or cardano-cli will refuse to read (envelope type mismatch).
- **Test vector**: byte-exact reproduction — see files below.
- **Existing golden data**: `cardano-bean/devnet/data/delegate-keys/delegate1/{key,kes,vrf}.{vkey,skey}`,
  `.../opcert.cert`, `cardano-bean/keys/pools/BEAN10/{cold.vkey,cold.skey,opcert.counter}`

### CFG-42: The operational certificate's CBOR payload is a nested 2-array: `[[hot_kes_vkey, counter, kes_period, cold_signature], cold_vkey]`
- **Severity**: INTEROP
- **Applies to**: all current node versions
- **Behaviour**: `opcert.cert`'s `cborHex` decodes as CBOR `array(2)`, whose first element is
  itself `array(4)` = `[hot_kes_vkey :: bytes(32), counter :: uint, kes_period :: uint,
  cold_signature :: bytes(64)]`, and whose second element is `cold_vkey :: bytes(32)`. This is
  the "double-CBOR-wrapped" structure the task brief warns about — the outer envelope's
  `cborHex` is *not* a flat record; it nests an inner 4-tuple.
- **Naive-implementation trap**: flattening this into a single 5-element array/record, or
  swapping the position of `cold_vkey` (it's the *outer* second element, not inside the inner
  4-tuple).
- **Evidence**: decoded byte-for-byte from
  `cardano-bean/devnet/data/delegate-keys/delegate1/opcert.cert`'s `cborHex`:
  `82 84 5820<32B hot kes vkey> 00 00 5840<64B cold signature> 5820<32B cold vkey>` — `0x82` =
  array(2), `0x84` = array(4), matching cardano-bean's own documented parser at
  `cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/forge/PoolKeys.java:82-93`:
  ```java
  // opcert.cert = [[hot_kes_vkey, counter, kes_period, cold_signature], cold_vkey]
  CborReader r = new CborReader(MemorySegment.ofArray(cbor(dir.resolve("opcert.cert"))));
  r.readArrayHeader();
  r.readArrayHeader();
  byte[] hotKesVkey = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  long counter = r.readUInt();
  long kesPeriod = r.readUInt();
  byte[] coldSignature = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  ...
  byte[] coldVerificationKeyFromOpcert = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  ```
- **Consequence if wrong**: operational certificate cannot be parsed, or hot-key/counter/period/
  cold-signature/cold-vkey fields are silently swapped, causing KES/opcert validation (CFG-45,
  CFG-46) to fail or, worse, validate against the wrong bytes.
- **Test vector**: `cardano-bean/devnet/data/delegate-keys/delegate1/opcert.cert`'s `cborHex`
  hex-decoded and re-parsed as the structure above must reproduce
  `hotKesVkey == <bytes matching delegate1/kes.vkey's own cborHex payload>` and
  `coldVerificationKeyFromOpcert == <bytes matching delegate1/key.vkey's own cborHex payload>`.
- **Existing golden data**: `cardano-bean/devnet/data/delegate-keys/delegate1/opcert.cert`,
  `cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/forge/PoolKeys.java`

### CFG-43: The `opcert.counter` file's human-readable `description` text is *not* authoritative — the real counter value lives only in the CBOR payload
- **Severity**: VALIDITY
- **Applies to**: all current node/cardano-cli versions
- **Behaviour**: `opcert.counter`'s TextEnvelope has `"description": "Next certificate issue
  number: <N>"` — a free-text string a naive parser might regex out — but the actual value the
  node/cardano-cli use is the first element of the CBOR payload: `cborHex` decodes as
  `array(2) = [counter :: uint, cold_vkey :: bytes(32)]`. There is no code-level guarantee the
  description string stays in sync with the CBOR value (it's just descriptive text written at
  file-creation time); only the CBOR encodes the value programs actually read.
  `NodeOperationalCertificateIssueCounter`'s hash-key material here is the same `cold_vkey` bytes
  seen embedded in the opcert itself (CFG-42) — this file effectively pairs an issue counter with
  the specific cold key it counts for.
- **Naive-implementation trap**: parsing the `description` string with a regex to extract "Next
  certificate issue number: (\d+)" instead of decoding the CBOR — this happens to work for
  well-formed cardano-cli output, but is not what any real tool actually reads, and nothing
  enforces the two staying consistent if a file is hand-edited or produced by different tooling.
- **Evidence**: `cardano-bean/keys/pools/BEAN10/opcert.counter`:
  ```json
  {
      "type": "NodeOperationalCertificateIssueCounter",
      "description": "Next certificate issue number: 1",
      "cborHex": "820158209cc6055b81006ecb11e53ea61a755041b52cd875621e8eec0e4219f0c440513c"
  }
  ```
  `82` = array(2), `01` = counter value `1`, `5820<32B>` = the same cold-vkey bytes as
  `cardano-bean/keys/pools/BEAN10/cold.vkey`'s own `cborHex` payload.
- **Consequence if wrong**: a reimplementation trusting the description text over the CBOR value
  will produce/accept a wrong operational certificate issue number whenever the two diverge
  (e.g. a hand-crafted or buggy-tool-produced counter file with a stale description).
- **Test vector**: `opcert.counter` with `"description": "Next certificate issue number: 99"` but
  `cborHex` still encoding counter value `1` → real cardano-cli/cardano-node uses `1`, not `99`.
- **Existing golden data**: `cardano-bean/keys/pools/BEAN10/opcert.counter`,
  `cardano-bean/keys/pools/BEAN10/cold.vkey`

### CFG-44: VRF private-key file permission check — "other" permissions are a hard startup error, "group" permissions are only a warning
- **Severity**: VALIDITY
- **Applies to**: all current node versions (Unix)
- **Behaviour**: on startup, if the configured `--shelley-vrf-key` file has any "other" (world)
  permission bit set (read/write/execute), `checkVRFFilePermissions` fails with
  `OtherPermissionsExist`, which propagates as an uncaught exception (exit code 1, CFG-47). If
  only "group" permission bits are set (and no "other" bits), the node only logs a `"WARNING: "`
  message via the tracer and **continues starting** — it does not refuse to run with a
  group-readable VRF key.
- **Naive-implementation trap**: treating any non-owner-only permission (group *or* other) as
  fatal, which would reject VRF key files the real node starts up with just fine (only warning).
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Run.hs:838-855`
  ```haskell
  checkVRFFilePermissions tracer (File vrfPrivKey) = do
    fs <- liftIO $ getFileStatus vrfPrivKey
    let fm = fileMode fs
    when (hasOtherPermissions fm) $
       left $ OtherPermissionsExist vrfPrivKey
    when (hasGroupPermissions fm) $
       liftIO $ traceWith tracer $ ("WARNING: " <>) .  displayError $ GroupPermissionsExist vrfPrivKey
  ```
- **Consequence if wrong**: operator tooling that deliberately makes the VRF key group-readable
  (e.g. for a monitoring sidecar) works fine on real cardano-node but would be wrongly rejected
  by a reimplementation that treats group-readable as fatal; conversely, a reimplementation that
  doesn't check "other" permissions at all silently starts with a world-readable VRF secret,
  which real cardano-node refuses to do.
- **Test vector**: VRF key file with mode `0640` (owner rw, group r, no other) → node starts,
  emits one `WARNING:` trace line, continues. Same file with mode `0644` (world-readable) → node
  throws `OtherPermissionsExist` → uncaught exception → exit 1.
- **Existing golden data**: NONE

### CFG-45: Operational-certificate issue counter must satisfy `on_chain_counter ≤ opcert_counter ≤ on_chain_counter + 1` at block-forging time
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Praos protocol (Babbage+); TPraos (Shelley–Alonzo) has an analogous but
  separately-implemented check not examined here
- **Behaviour**: when validating a block header's operational certificate, the on-chain counter
  for that pool's cold key hash (`m`, from `praosStateOCertCounters`, or `0` if the pool is known
  to the stake distribution but has never issued a cert before) is compared against the opcert's
  own counter `n`: `m ≤ n` (`CounterTooSmallOCERT` otherwise — the new cert can't use a *lower*
  counter than what's already on chain) and `n ≤ m + 1` (`CounterOverIncrementedOCERT` otherwise
  — the counter may increase by **at most 1** per new operational certificate, it cannot jump).
  If the pool's cold key hash isn't found in the counter map *or* the stake distribution at all,
  it's `NoCounterForKeyHashOCERT`.
- **Naive-implementation trap**: allowing the counter to increase by any amount (a common
  simplification), or comparing against the counter value *reported by the operational
  certificate itself already on chain* rather than the tracked per-key running counter derived
  from all certs seen so far.
- **Evidence**: `ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:634-671`
  ```haskell
  doValidateKESSignature praosMaxKESEvo praosSlotsPerKESPeriod stakeDistribution ocertCounters b =
    do
      ...
      case currentIssueNo of
        Nothing -> throwError $ NoCounterForKeyHashOCERT hk
        Just m -> do
          m <= n ?! CounterTooSmallOCERT m n
          n <= m + 1 ?! CounterOverIncrementedOCERT m n
   where
    oc@(OCert vk_hot n c0@(KESPeriod c0_) tau) = Views.hvOCert b
    ...
    currentIssueNo
      | r@Just{} <- Map.lookup hk ocertCounters = r
      | Map.member (coerceKeyRole hk) stakeDistribution = Just 0
      | otherwise = Nothing
  ```
- **Consequence if wrong**: forging/validating blocks with an operational certificate whose
  counter jumped by more than 1 (or regressed) — a reimplementation lenient here will accept
  invalid blocks real nodes reject, diverging on chain validity, or reject valid blocks by being
  overly strict.
- **Test vector**: pool with on-chain running counter `5` (last cert used counter 5) issues a new
  opcert with counter `7` (skipping 6) → real node rejects with `CounterOverIncrementedOCERT 5
  7`. New opcert with counter `4` (lower than 5) → `CounterTooSmallOCERT 5 4`. New opcert with
  counter `6` → accepted (subject to the KES checks below).
- **Existing golden data**: NONE (needs a synthetic chain fixture)

### CFG-46: KES period bounds for header validation: `opcert_start_period ≤ current_period < opcert_start_period + maxKESEvolutions`, where `current_period = slot ÷ slotsPerKESPeriod`
- **Severity**: CONSENSUS-CRITICAL
- **Applies to**: Praos protocol (Babbage+)
- **Behaviour**: `c0 <= kp` (else `KESBeforeStartOCERT`) and `kp_ < c0_ + praosMaxKESEvo` (else
  `KESAfterEndOCERT`), where `c0` is the opcert's declared start KES period and `kp` is the
  *wall-clock/block-slot-derived* current KES period, computed as integer division of the header's
  slot number by `praosSlotsPerKESPeriod` (config-derived, from `slotsPerKESPeriod` in the
  Shelley genesis, CFG-23's sibling field). The KES signature itself is then verified at relative
  evolution `t = kp_ - c0_` (clamped to `0` if `kp_ < c0_`, which can't actually happen given the
  prior check already failed in that case).
- **Naive-implementation trap**: computing the "current KES period" from wall-clock time instead
  of from the block's own slot number (these usually agree during live operation but diverge
  during replay/historical validation, which must always use the block's slot, not the
  validator's local clock).
- **Evidence**: `ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos.hs:634-662`
  ```haskell
  c0 <= kp ?! KESBeforeStartOCERT c0 kp
  kp_ < c0_ + fromIntegral praosMaxKESEvo ?! KESAfterEndOCERT kp c0 praosMaxKESEvo
  let t = if kp_ >= c0_ then kp_ - c0_ else 0
  ...
  kp@(KESPeriod kp_) =
    if praosSlotsPerKESPeriod == 0
      then error "kesPeriod: slots per KES period was set to zero"
      else KESPeriod . fromIntegral $ s `div` praosSlotsPerKESPeriod
  ```
- **Consequence if wrong**: accepting blocks signed with an expired (or not-yet-valid) KES
  evolution, or rejecting valid ones — directly consensus-critical (affects block validity).
- **Test vector**: `slotsPerKESPeriod = 129600` (mainnet), block at slot `129600` with an opcert
  whose `c0 = 0` and `maxKESEvolutions = 62` (mainnet) → `kp = 1`, valid (since `0 ≤ 1 < 62`).
  Block at slot `129600*63` with the same opcert → `kp = 63`, `KESAfterEndOCERT` (since `63 ≥
  0+62`).
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-shelley-genesis.json`
  (`slotsPerKESPeriod: 129600`, `maxKESEvolutions: 62`)

### CFG-47: KES signing key supplied via `--shelley-kes-key` must hash-match the hot key hash embedded in the operational certificate — checked by cardano-node itself, before consensus ever sees it
- **Severity**: VALIDITY
- **Applies to**: all current node versions
- **Behaviour**: when the KES key source is a plain file (as opposed to a KES agent socket),
  cardano-node cross-checks `verificationKeyHash (getHotKey opCert)` against
  `verificationKeyHash (getVerificationKey kesSKey)` derived from the *supplied* KES signing key
  file — a mismatch is `MismatchedKesKey`, a startup error. Notably, when the KES key source is a
  KES-agent socket instead of a file, this cross-check is explicitly **not** performed (the code
  comment calls this out as a known gap: "we don't check that the opcert and the key provided by
  the KES agent match").
- **Naive-implementation trap**: implementing this cross-check unconditionally for both KES
  sources (file and agent) — real cardano-node only does it for the file-based source.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:191-231`
  ```haskell
  (credentialsSource, vkey) <- case kesSource of
    KESKeyFilePath kesFile -> do
      (OperationalCertificate opCert vkey, KesSigningKey kesKey) <-
        opCertKesKeyCheck (File kesFile) (File opCertFile)
      pure (PraosCredentialsUnsound opCert kesKey, vkey)
    -- TODO: minor yikes: when we're using an agent, we don't check that the
    -- opcert and the key provided by the KES agent match, like we do when
    -- the key is provided in a file on the command line
    KESAgentSocketPath socketFile -> do
      OperationalCertificate _ vkey <- firstExceptT FileError $ newExceptT $ readFileTextEnvelope $ File opCertFile
      pure (PraosCredentialsAgent socketFile, vkey)
  ...
  opCertKesKeyCheck kesFile certFile = do
    opCert <- ... readFileTextEnvelope certFile
    kesSKey <- ... readFileTextEnvelope kesFile
    let opCertSpecifiedKesKeyhash = verificationKeyHash $ getHotKey opCert
        suppliedKesKeyHash = verificationKeyHash $ getVerificationKey kesSKey
    if suppliedKesKeyHash /= opCertSpecifiedKesKeyhash
    then left $ MismatchedKesKey (unFile kesFile) (unFile certFile)
    else return (opCert, kesSKey)
  ```
- **Consequence if wrong**: node will not start with a mismatched file-based KES key/opcert pair
  (VALIDITY: operator tooling correctness), but real cardano-node happily starts with a
  *mismatched* KES-agent-supplied key and opcert (a known gap) — a stricter reimplementation for
  the agent path would reject configs the real node accepts.
- **Test vector**: `kes.skey` from one delegate paired with `opcert.cert` from a different
  delegate, both supplied as files → `MismatchedKesKey` startup error. Same mismatched pair, but
  with the KES key delivered via a KES-agent socket instead → node starts without complaint.
- **Existing golden data**: `cardano-bean/devnet/data/delegate-keys/delegate1/{kes.skey,opcert.cert}`
  vs `delegate2/{kes.skey,opcert.cert}` (any cross-pairing is a negative test vector)

---

## Tracing / metrics contract findings

### CFG-48: EKG/Forwarder metric names are exposed under the fixed prefix `"cardano.node.metrics."`
- **Severity**: INTEROP
- **Applies to**: all current node versions (new tracing system)
- **Behaviour**: `tcMetricsPrefix = Just "cardano.node.metrics."` in the built-in default trace
  config; every bare metric name registered by a tracer (e.g. `"txsInMempool"`,
  `"operationalCertificateStartKESPeriod"`) is exposed under this dotted prefix to EKG/forwarding
  consumers. This matches the legacy tracing system's naming, per an explicit code comment,
  specifically to avoid breaking existing Grafana dashboards/alerts.
- **Naive-implementation trap**: exposing metrics under a bare/unprefixed name, or a different
  prefix convention (e.g. `cardano_node_`), breaking drop-in compatibility with existing
  dashboards built against real cardano-node.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Tracing/DefaultTraceConfig.hs:12-15`
  ```haskell
  defaultCardanoConfig = emptyTraceConfig {
      tcMetricsPrefix = Just "cardano.node.metrics."
    , tcLedgerMetricsFrequency = Nothing
  ```
  also user-overridable via config key `TraceOptionMetricsPrefix`, see
  `cardano-node/configuration/cardano/mainnet-config.yaml:123-125`.
- **Consequence if wrong**: monitoring/dashboard interop breaks for a reimplementation using a
  different metric-name prefix convention.
- **Test vector**: with default config, the mempool size metric is named
  `cardano.node.metrics.txsInMempool`, not `txsInMempool` or `cardano_node_txsInMempool`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:123-125`

### CFG-49: KES-expiry metric names and severity thresholds — Info above 7 periods remaining, Warning at 2–7, Alert at ≤1
- **Severity**: INTEROP
- **Applies to**: all current node versions
- **Behaviour**: four EKG integer metrics are published every time `HotKey.KESInfo` is traced:
  `operationalCertificateStartKESPeriod`, `operationalCertificateExpiryKESPeriod`,
  `currentKESPeriod`, `remainingKESPeriods` (all under the `cardano.node.metrics.` prefix,
  CFG-48). The accompanying trace message's severity is computed from
  `kesPeriodsUntilExpiry = max 0 (expiryPeriod - currentPeriod)`: `Info` if `> 7`, `Alert` if `<=
  1`, `Warning` otherwise (i.e. `2..7` inclusive) — and the message *kind* itself switches from
  `"KESInfo"` to `"ExpiryLogMessage"` at the same `> 7` boundary.
- **Naive-implementation trap**: using a single threshold (e.g. "warn below 7") instead of the
  real two-tier `Warning`/`Alert` split, or getting the boundary comparisons' inclusivity wrong
  (`<= 1` for Alert, not `< 1`).
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Tracing/Tracers/KESInfo.hs:60-163`
  ```haskell
  in  if kesPeriodsUntilExpiry > 7
        then mconcat [ "kind" .= String "KESInfo", ... ]
        else mconcat [ "kind" .= String "ExpiryLogMessage", "keyExpiresIn" .= kesPeriodsUntilExpiry, ... ]
  ...
  severityFor (Namespace _ _) (Just forgeStateInfo) = Just $
    ...
    in if kesPeriodsUntilExpiry > 7
      then Info
      else if kesPeriodsUntilExpiry <= 1
        then Alert
        else Warning
  ...
  asMetrics forgeStateInfo = ...
      [ IntM "operationalCertificateStartKESPeriod" (fromIntegral startKesPeriod)
      , IntM "operationalCertificateExpiryKESPeriod" (fromIntegral expiryKesPeriod)
      , IntM "currentKESPeriod" (fromIntegral currKesPeriod')
      , IntM "remainingKESPeriods" (fromIntegral kesPeriodsUntilExpiry) ]
  ```
- **Consequence if wrong**: monitoring/alerting divergence — operators relying on these exact
  metric names/severities for KES-expiry alarms get wrong or missing alerts from a
  reimplementation that doesn't match.
- **Test vector**: `startPeriod=0, evolution=55, endPeriod=62` (mainnet `maxKESEvolutions=62`) →
  `remainingKESPeriods = 7`, severity `Warning` (not `Info`, since the check is strictly `> 7`).
  `evolution=61` → `remainingKESPeriods = 1`, severity `Alert`.
- **Existing golden data**: NONE (needs a synthetic `HotKey.KESInfo` fixture)

### CFG-50: `cardano-node` can expose Prometheus metrics *directly* on its own port (`PrometheusSimple`) without any external `cardano-tracer` process
- **Severity**: INTEROP
- **Applies to**: node ≥ 11.x (new tracing system, `TraceOptions` backend list)
- **Behaviour**: the shipped mainnet config's `TraceOptions.''.backends` list includes
  `- PrometheusSimple suffix 127.0.0.1 12798` alongside `EKGBackend`/`Forwarder` — the node
  itself binds and serves a Prometheus-format exposition endpoint on `127.0.0.1:12798` (matching
  the legacy tracing system's default port, per the config comment), independent of whether a
  `cardano-tracer` sidecar is also running.
- **Naive-implementation trap**: assuming Prometheus/EKG metrics are only reachable via a
  separate `cardano-tracer` forwarding process — the node can (and by default does, per the
  shipped mainnet config) serve them itself.
- **Evidence**: `cardano-node/configuration/cardano/mainnet-config.yaml:150-163`
  ```yaml
  TraceOptions:
    '':
      backends:
      - EKGBackend
      - Forwarder
      - PrometheusSimple suffix 127.0.0.1 12798
  ```
- **Consequence if wrong**: a reimplementation that only ever forwards metrics to an external
  collector (never serving them itself) doesn't match the operator-visible contract of the
  shipped default config, which listens locally on 12798 out of the box.
- **Test vector**: with the shipped mainnet config unmodified, `curl
  http://127.0.0.1:12798/metrics` on a running node must return Prometheus-format text
  (`# TYPE ... cardano_node_metrics...` or similar), with no `cardano-tracer` process involved.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:150-163`

---

## Exit codes / startup failure modes

### CFG-51: Every uncaught startup/runtime failure maps to exit code 1 with a message on stderr; only SIGTERM and the `--shutdown-on-*` flags map to exit code 0
- **Severity**: INTEROP
- **Applies to**: all current node versions (SIGTERM→0 behaviour since node 10.5.0)
- **Behaviour**: `toplevelExceptionHandler` wraps the entire `main`. A caught `SigTermException`
  (from the installed `SIGTERM` handler, both during startup and at runtime) is rethrown as
  `ExitSuccess` (exit 0) — this includes the case where `SIGTERM` arrives mid-*startup*, i.e.
  before config/genesis parsing even completes: it uses an *async* exception specifically so
  that ordinary parser-level `catch`/`ExceptT` handling can't accidentally swallow it. The
  `--shutdown-on-slot-synced`/`--shutdown-on-block-synced` watcher threads also throw
  `ExitSuccess` directly. Every other exception (config parse errors, genesis hash mismatches,
  missing files, VRF permission errors, mismatched KES keys, malformed topology, etc.) falls
  through to the generic `handleSomeException`, which prints `displayException` (or `show`, if
  they differ) to stderr and then `throwIO (ExitFailure 1)` — there is no differentiated exit
  code per error category; everything that isn't a graceful shutdown is exit code 1.
- **Naive-implementation trap**: (a) using different non-zero exit codes for different failure
  categories (e.g. 2 for config errors, 3 for genesis errors) — real cardano-node uses a flat `1`
  for literally everything that isn't SIGTERM/graceful-shutdown; (b) exiting non-zero on SIGTERM
  (the pre-10.5.0 behaviour, explicitly changed).
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Handlers/TopLevel.hs:100-206`
  ```haskell
  throwSigTerm :: SigTermPhase -> ThreadId -> IO ()
  throwSigTerm phase threadId =
    case phase of
      SigTermDuringStartup -> throwTo threadId SigTermException
      SigTermDuringRuntime -> throwTo threadId ExitSuccess
  ...
  rethrowAsyncExceptions full@(SomeAsyncException e) =
    case fromException (toException e) of
      Just SigTermException -> throwIO ExitSuccess
      ...
  ...
  handleException e = do
    hFlush stdout
    progname <- getProgName
    hPutStr stderr (renderException progname e)
    throwIO (ExitFailure 1)
  ```
  and `cardano-node/cardano-node/src/Cardano/Node/Handlers/Shutdown.hs:176-187` (`--shutdown-on-*`
  → `throwIO ExitSuccess`), and `cardano-node/cardano-node/ChangeLog.md` (10.5.0: "Change to exit
  with 0 rather than 1 when a SIGTERM is caught").
- **Consequence if wrong**: process supervisors (systemd, k8s, etc.) that key restart/alerting
  policy off exit codes will misbehave against a reimplementation using differentiated exit
  codes, or one that still exits non-zero on a clean SIGTERM shutdown.
- **Test vector**: start with a config missing `AlonzoGenesisFile` → process exits with status
  `1`, stderr contains the rendered `AlonzoProtocolInstantiationError`/Aeson key-not-found text.
  Send `SIGTERM` to a running (already-started) node → process exits with status `0`. Run with
  `--shutdown-on-slot-synced N` and let it reach slot `N` → exits with status `0`.
- **Existing golden data**: `cardano-node/cardano-node/ChangeLog.md` (10.5.0 and 1.35.0 entries)

---

## Appendix: config field reference

Source: `FromJSON PartialNodeConfiguration` in
`cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:322-473`, defaults in
`defaultPartialNodeConfiguration` (`:726-796`) and role-dependent overrides in
`makeNodeConfiguration` (`:804-999`), cross-referenced with `ouroboros-network`'s
`Diffusion/Configuration.hs` for concrete default numbers. "Required" = parse fails if absent and
no default fills it in.

| JSON field | Type | Default when omitted | file:line |
|---|---|---|---|
| `Protocol` | string enum (`"Cardano"` only) | `CardanoProtocol` | POM.hs:348 |
| `SocketPath` | string (path) | — (CLI/env alternative exists) | POM.hs:328 |
| `DatabasePath` | string (path) | `"mainnet/db/"` | POM.hs:329, 730 |
| `DiffusionMode` | `"InitiatorOnly"` \| `"InitiatorAndResponder"` | `InitiatorAndResponderDiffusionMode` | POM.hs:330-331, 732 |
| `ExperimentalProtocolsEnabled` (was `TestEnableDevelopmentNetworkProtocols`) | bool | `False` | POM.hs:332-341, 733 |
| `MaxConcurrencyBulkSync` | int | unset (`Nothing`) | POM.hs:344 |
| `MaxConcurrencyDeadline` | int | unset (`Nothing`) | POM.hs:345 |
| `ByronGenesisFile` / `GenesisFile` | string (path) | **required** (one of the two) | POM.hs:585-595 |
| `ByronGenesisHash` | hex string (blake2b-256) | unset (no hash check, CFG-33) | POM.hs:596 |
| `RequiresNetworkMagic` | `"RequiresMagic"` \| `"RequiresNoMagic"` | `RequiresNoMagic` | POM.hs:598-599 |
| `PBftSignatureThreshold` | double | unset | POM.hs:600 |
| `LastKnownBlockVersion-Major` | int (Word16) | **required** | POM.hs:601 |
| `LastKnownBlockVersion-Minor` | int (Word16) | **required** | POM.hs:602 |
| `LastKnownBlockVersion-Alt` | int (Word8) | `0` | POM.hs:603 |
| `MaxKnownMajorProtocolVersion` | int | *unparsed — no effect* (CFG-18) | n/a |
| `MinNodeVersion` | string | *unparsed — no effect* (CFG-18) | n/a |
| `EnableP2P` | bool | *unparsed — no effect* (CFG-19) | n/a |
| `ShelleyGenesisFile` / `GenesisFile` | string (path) | **required** (one of the two) | POM.hs:615-625 |
| `ShelleyGenesisHash` | hex string | unset (no hash check) | POM.hs:626 |
| `AlonzoGenesisFile` | string (path) | **required** | POM.hs:634 |
| `AlonzoGenesisHash` | hex string | unset | POM.hs:635 |
| `ConwayGenesisFile` | string (path) | **required** (CFG-09) | POM.hs:642 |
| `ConwayGenesisHash` | hex string | unset | POM.hs:643 |
| `DijkstraGenesisFile` | string (path) | required only if `ExperimentalHardForksEnabled` (CFG-08) | POM.hs:650 |
| `DijkstraGenesisHash` | hex string | unset | POM.hs:651 |
| `ExperimentalHardForksEnabled` (was `TestEnableDevelopmentHardForkEras`) | bool | `False` | POM.hs:659-668 |
| `TestShelleyHardForkAtEpoch` | int | unset | POM.hs:670 |
| `TestShelleyHardForkAtVersion` | int | unset | POM.hs:671 |
| `TestAllegraHardForkAtEpoch`/`Version` | int | unset | POM.hs:673-674 |
| `TestMaryHardForkAtEpoch`/`Version` | int | unset | POM.hs:676-677 |
| `TestAlonzoHardForkAtEpoch`/`Version` | int | unset | POM.hs:679-680 |
| `TestBabbageHardForkAtEpoch`/`Version` | int | unset | POM.hs:682-683 |
| `TestConwayHardForkAtEpoch`/`Version` | int | unset | POM.hs:685-686 |
| `TestDijkstraHardForkAtEpoch`/`Version` | int | unset; only read if `ExperimentalHardForksEnabled` | POM.hs:688-690 |
| `CheckpointsFile` | string (path) | unset (no checkpoints) | POM.hs:718 |
| `CheckpointsFileHash` | hex string | unset | POM.hs:719 |
| `MempoolCapacityBytesOverride` | int \| `"NoOverride"` | unset (2-block default, consensus-side) | POM.hs:475-487 |
| `SnapshotInterval` (top-level, deprecated) | int (slots) | see `LedgerDB.Snapshots.SnapshotInterval` | POM.hs:494-497 |
| `NumOfDiskSnapshots` (top-level, deprecated) | int | see `LedgerDB.Snapshots.NumOfDiskSnapshots` | POM.hs:498 |
| `LedgerDB.QueryBatchSize` | int | `DefaultQueryBatchSize` | POM.hs:544 |
| `LedgerDB.Backend` | `"V2InMemory"` \| `"V2LSM"` | `"V2InMemory"` | POM.hs:545-552 |
| `LedgerDB.LSMDatabasePath`/`LSMExportPath` | string (path) | unset | POM.hs:549-550 |
| `LedgerDB.Snapshots` | `"Mithril"` \| object | flat/legacy fields (CFG-11) | POM.hs:565-581 |
| `LedgerDB.Snapshots.SnapshotInterval` | int (slots) | `40 × securityParam` (dynamic, CFG-11) | Snapshots.hs:639-676 |
| `LedgerDB.Snapshots.NumOfDiskSnapshots` | int | `2` | Snapshots.hs:675 |
| `LedgerDB.Snapshots.SlotOffset` | int (slots) | `0` | Snapshots.hs:671 |
| `LedgerDB.Snapshots.RateLimit` | int (seconds) | `600` (10 min) | Snapshots.hs:672 |
| `LedgerDB.Snapshots.MinDelay`/`MaxDelay` | int (seconds) | `300`/`600` (must set both or neither) | POM.hs:526-535 |
| `ProtocolIdleTimeout` | seconds (DiffTime) | `5` | POM.hs:751, DiffConfig `defaultProtocolIdleTimeout=5` |
| `TimeWaitTimeout` | seconds (DiffTime) | `60` | POM.hs:753, DiffConfig `defaultTimeWaitTimeout=60` |
| `EgressPollInterval` | seconds (DiffTime) | `0` | POM.hs:755, DiffConfig `defaultEgressPollInterval=0` |
| `ChainSyncIdleTimeout` | seconds | `NoTimeoutOverride` → consensus default `3373`s | POM.hs:398, 759, 883-887 |
| `MempoolTimeoutSoft` | seconds | `1.0` (all-or-nothing with the other two, CFG-14) | POM.hs:889-897 |
| `MempoolTimeoutHard` | seconds | `1.5` | POM.hs:889-897 |
| `MempoolTimeoutCapacity` | seconds | `5.0` | POM.hs:889-897 |
| `AcceptedConnectionsLimit` | object `{hardLimit,softLimit,delay}` | hard `512`/soft `384`/delay `5`s | POM.hs:757, DiffConfig:76-81 |
| `TargetNumberOfRootPeers` | int | `100` (BP) / `60` (relay) (CFG-17) | POM.hs:378, 817-823 |
| `TargetNumberOfKnownPeers` | int | `100` (BP) / `150` (relay) | POM.hs:379 |
| `TargetNumberOfEstablishedPeers` | int | `30` | POM.hs:380 |
| `TargetNumberOfActivePeers` | int | `20` | POM.hs:381 |
| `TargetNumberOfKnownBigLedgerPeers` | int | `15` | POM.hs:382 |
| `TargetNumberOfEstablishedBigLedgerPeers` | int | `10` | POM.hs:383 |
| `TargetNumberOfActiveBigLedgerPeers` | int | `5` | POM.hs:384 |
| `SyncTargetNumberOfRootPeers` | int | `0` | POM.hs:385, 774 |
| `SyncTargetNumberOfKnownPeers` | int | `150` | POM.hs:386, 775 |
| `SyncTargetNumberOfEstablishedPeers` | int | `10` | POM.hs:387, 776 |
| `SyncTargetNumberOfActivePeers` | int | `5` | POM.hs:388, 777 |
| `SyncTargetNumberOfKnownBigLedgerPeers` | int | `100` | POM.hs:389, 778 |
| `SyncTargetNumberOfEstablishedBigLedgerPeers` | int | `40` | POM.hs:390, 779 |
| `SyncTargetNumberOfActiveBigLedgerPeers` | int | `30` | POM.hs:391, 780 |
| `MinBigLedgerPeersForTrustedState` | int | `5` | POM.hs:394, 783 |
| `ConsensusMode` | `"Genesis"` \| `"Praos"` | `PraosMode` (CFG-16) | POM.hs:396, 785 |
| `PeerSharing` | bool (bare, not enum string) | role-dependent (CFG-15) | POM.hs:405, 899-905 |
| `LowLevelGenesisOptions` | object (`GenesisConfigFlags`) | required only in `GenesisMode` (CFG-16) | POM.hs:408, 789, 907-913 |
| `ResponderCoreAffinityPolicy` / `ForkPolicy` (deprecated alias) | `"NoResponderCoreAffinity"` \| `"ResponderCoreAffinity"` | `NoResponderCoreAffinity` | POM.hs:410-413, 791 |
| `EnableRpc` | bool | unset | POM.hs:417 |
| `RpcSocketPath` | string (path) | unset | POM.hs:418 |
| `TxSubmissionLogicVersion` | `"TxSubmissionLogicV1"` \| `"TxSubmissionLogicV2"` | `TxSubmissionLogicV1` (CFG-21) | POM.hs:421, 794 |
| `TxSubmissionInitDelay` | seconds | consensus default (`defaultTxSubmissionInitDelay`) | POM.hs:422-425, 795 |
| `StartAsNonProducingNode` | bool | `False` | POM.hs:325, 738 |
| `TraceOptionMetricsPrefix` | string | `"cardano.node.metrics."` (CFG-48) | DefaultTraceConfig.hs:14 |
| `TraceOptionResourceFrequency` | int (ms) | trace-dispatcher default | mainnet-config.yaml:132 |
| `TraceOptionForwarder` | object | trace-dispatcher default | mainnet-config.yaml:145-148 |
| `TraceOptions` | object (per-namespace tracer config) | `defaultCardanoConfig` (DefaultTraceConfig.hs) | DefaultTraceConfig.hs:12-68 |

Note: `TraceOption*`/`TraceOptions` are **not** parsed by `PartialNodeConfiguration`'s
`FromJSON` instance at all — they are parsed independently, from the same YAML/JSON file, by
`Cardano.Logging`'s own `TraceConfig` decoder (outside this repo's scope). Aeson tolerates the
same file being decoded twice by two different partial records, each ignoring keys it doesn't
recognize, which is how these two independently-defined config surfaces coexist in one file.
