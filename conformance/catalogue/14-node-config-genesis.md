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

**Review status.** CFG-01 .. CFG-51 (50 findings — CFG-03 was folded into CFG-02 by the original
author) and the config-field appendix were adversarially re-checked on 2026-09-03 against
`cardano-node` `a38eac60b` (`11.1.0-34-ga38eac60b`), `ouroboros-consensus` `0ce94ef2`,
`cardano-ledger` `a8202cd7`, and `ouroboros-network`/`cardano-diffusion` at `ee101c8b`
(`conformance/reviews/review-14-config.md`). Every finding now carries a `**Verified**` bullet:

| Stamp | Count | IDs |
|---|---|---|
| CONFIRMED | 36 | CFG-04, 05, 08, 09, 10, 11, 12, 13, 14, 15, 17, 18, 21, 23, 24, 26, 27, 28, 29, 30, 33, 34, 35, 36, 37, 39, 40, 41, 42, 43, 44, 47, 48, 49, 50, 51 |
| CORRECTED | 9 | CFG-01, 02, 06, 07, 20, 22, 31, 32, 38 |
| REFUTED | 2 | CFG-16 (the accepted `ConsensusMode` strings), CFG-25 (the `3k/f` check does not run in a release build) |
| FOLDED | 3 | CFG-19 (into CFG-35), CFG-45 (catalogue 09), CFG-46 (catalogue 07) |
| NEW | 6 | CFG-52 .. CFG-57, from the review's gap analysis |

The review also named `sanePeerSelectionTargets`' unstated root and upper-bound inequalities as a
gap; that fact is the CFG-22 correction itself, so it is recorded there rather than duplicated as
a new finding.

Severities were re-graded for six findings: CFG-01 and CFG-06 up to VALIDITY; CFG-11 down to
COSMETIC; CFG-33 down to VALIDITY; CFG-38 down to INTEROP; CFG-16 and CFG-25 now carry REFUTED.
IDs are stable — nothing was renumbered or reordered.

Line numbers into `ouroboros-network`/`cardano-diffusion` are content-verified at `ee101c8b` but
the line numbers themselves are unverified (no local checkout; the review re-derived the values
against `ouroboros-network-1.1.0.0` and `cardano-diffusion-1.0.0.0` as a second witness).

---

### CFG-01: `Protocol` defaults to `Cardano` when omitted, and any other value is a hard parse failure before any genesis key is read
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — the old test vector claimed `Protocol: Byron` still built the Cardano block type; it is in fact a parse failure, and the severity rises from COSMETIC to VALIDITY
- **Deviation**: MUST-INHERIT — config acceptance in both directions: `"Cardano"` is the only accepted value and everything else fails before any genesis key is read, so a lenient parser starts on a file the real node refuses.
- **Applies to**: all current node versions
- **Behaviour**: `protocol <- v .:? "Protocol" .!= CardanoProtocol`. `FromJSON Protocol` has exactly
  one accepting case: the string `"Cardano"` → `CardanoProtocol`. Every other value — including
  `"Byron"`, `"Shelley"`, and any non-string — fails with
  `Parsing of Protocol failed. "X" is not a valid protocol`. The failure happens while the
  top-level config object is being parsed, **before** `parseByronProtocol`/`parseShelleyProtocol`
  and friends run, so a config that is also missing (say) `AlonzoGenesisFile` reports the protocol
  error, not the missing-key error.
- **Naive-implementation trap**: implementing `ByronProtocol`/`ShelleyProtocol` as separate
  standalone protocols (as very old cardano-node versions had) is pointless — every supported
  node version only ever builds the `Cardano` (HFC) protocol. The second half of the trap is
  leniency: a reimplementation that *tolerates* `Protocol: Byron` (mapping it onto the Cardano
  path, or ignoring the key) accepts configs the real node rejects outright.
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
  and the instance that rejects everything else,
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Types.hs:36-40`
  ```haskell
  instance FromJSON Protocol where
    parseJSON =
      withText "Protocol" $ \str -> case str of
        "Cardano" -> pure CardanoProtocol
        _ -> fail $ "Parsing of Protocol failed. " <> show str <> " is not a valid protocol"
  ```
- **Consequence if wrong**: a config-acceptance divergence in both directions — a lenient
  reimplementation starts on a config the real node refuses, and one that implements a legacy
  Byron-only protocol path builds a block type no current node builds.
- **Test vector**: `{"Protocol": "Byron", ...}` → parse failure, surfaced through `Data.Yaml` as
  `Error in $: Parsing of Protocol failed. "Byron" is not a valid protocol`.
  `{"Protocol": "Cardano"}` and the key omitted entirely behave identically.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:19`
  (`Protocol: Cardano`, set explicitly)

### CFG-02: `ByronGenesisFile`/`ShelleyGenesisFile` alias to legacy `GenesisFile`, mutually exclusive — and the "both present" error text is missing a space
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — the quoted "both present" error text was wrong; the real string has no space between the key name and `or` (`ByronGenesisFileor`), a `++` concatenation bug in the source
- **Deviation**: MUST-INHERIT — which key name aliases to which era's genesis decides which file Bean reads, and reading the wrong one puts it on the wrong network.
- **Applies to**: all current node versions. This entry also covers what would have been
  CFG-03 (the Shelley half of the same rule); there is no separate CFG-03 finding, and the id
  is deliberately unused.
- **Behaviour**: for Byron, either `ByronGenesisFile` or the bare `GenesisFile` key may be given,
  never both; same rule independently for Shelley's `ShelleyGenesisFile` vs `GenesisFile`. Since
  the checks are independent, a config that sets `ByronGenesisFile` and also just `GenesisFile`
  (intending it for Shelley) is accepted — the same `GenesisFile` key is read twice, once by each
  parser, if the specific key is absent for that era. The two error strings are **not** symmetric
  in their spacing. The missing-both message concatenates with a trailing space and reads
  `Missing required field, either ByronGenesisFile or GenesisFile` (`POM.hs:592-593`); the
  both-present message concatenates without one and reads
  `Specify either ByronGenesisFileor GenesisFile, but not both` (`POM.hs:594-595`) — and
  correspondingly `Specify either ShelleyGenesisFileor GenesisFile, but not both`
  (`POM.hs:624-625`). Byte-for-byte error conformance must reproduce the missing space.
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
  falls back to the same key). `{"ByronGenesisFile":"a","GenesisFile":"b", ...}` → parse error
  `Error in $: Specify either ByronGenesisFileor GenesisFile, but not both` (note the missing
  space). Neither key present → `Error in $: Missing required field, either ByronGenesisFile or
  GenesisFile` (this one *does* have the space).
- **Existing golden data**: NONE

### CFG-04: `AlonzoGenesisFile`/`ConwayGenesisFile`/`DijkstraGenesisFile` are strictly required — no `GenesisFile` fallback
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — these three keys are mandatory with no legacy fallback, so config acceptance depends on not generalising the Byron/Shelley pattern to them.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the permissive default decides whether Byron magic checks run at all, so Bean must default to `RequiresNoMagic` even though failing closed looks safer.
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

### CFG-06: `LastKnownBlockVersion-Major`, `-Minor` **and `-Alt`** must all be present (`-Alt` does not default), and none of the three gates the post-Byron protocol version
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — `-Alt` does not default to `0` when omitted; `.:` fails on an absent key, so the key is required and only an explicit `null` yields `0`. Severity rises from INTEROP to VALIDITY because config acceptance differs
- **Deviation**: MUST-INHERIT — `-Alt` is required despite looking optional, so defaulting it accepts configs the real node rejects; and no `LastKnownBlockVersion` key gates the post-Byron protocol version.
- **Applies to**: all current node versions
- **Behaviour**: all three `LastKnownBlockVersion-*` keys are hard requirements. `-Major` and
  `-Minor` use a bare `v .: …`, which fails on an absent key. `-Alt` reads
  `v .: "LastKnownBlockVersion-Alt" .!= 0`, which looks like "optional, defaulting to 0" but is
  not: `.:` is `explicitParseField`, which fails with `key "…" not found` when the key is absent
  (`aeson-2.2.3.0 src/Data/Aeson/Types/FromJSON.hs:916-919`), and `.!=` only replaces a value that
  parsed as `null`. So the key must be **present**; writing `"LastKnownBlockVersion-Alt": null`
  is the only way to get the `0`. Both shipped configs set it explicitly
  (`mainnet-config.json:11`, `testnet-template-config.json:11`).

  Functionally all three only feed `byronProtocolVersion` (the Byron-era update-proposal
  endorsement signal) — a value with no effect once the chain is past Byron. The value that
  actually gates which Shelley+ protocol version the node will forge/accept is hard-coded in
  `mkSomeConsensusProtocolCardano` based on `ExperimentalHardForksEnabled`, not on anything in
  `LastKnownBlockVersion-*`.
- **Naive-implementation trap**: two, and the first is the acceptance-changing one. (a) Reading
  `.: … .!= 0` as "optional with default 0" and treating an absent `-Alt` as `0` — that accepts
  configs the real node rejects. (b) Implementing `LastKnownBlockVersion-*` as "the max protocol
  version the node will accept" (a very natural reading of the name) is wrong for every
  post-Byron protocol-version gate; the actual max version is `11` or `12`, chosen solely by
  `ExperimentalHardForksEnabled`.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:601-603`
  ```haskell
  protVerMajor                <- v .: "LastKnownBlockVersion-Major"
  protVerMinor                <- v .: "LastKnownBlockVersion-Minor"
  protVerAlt                  <- v .: "LastKnownBlockVersion-Alt" .!= 0
  ```
  the `.:` that makes the key mandatory, `aeson-2.2.3.0 src/Data/Aeson/Types/FromJSON.hs:916-919`
  ```haskell
  explicitParseField p obj key = case KM.lookup key obj of
      Nothing -> fail $ "key " ++ show key ++ " not found"
      Just v  -> p v <?> Key key
  ```
  and `cardano-node/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:192-194`
  ```haskell
  , Consensus.cardanoProtocolVersion = if npcExperimentalHardForksEnabled
                                       then ProtVer (natVersion @12) 0
                                       else ProtVer (natVersion @11) 0
  ```
- **Consequence if wrong**: (a) a reimplementation that defaults a missing `-Alt` starts on
  configs the real node refuses to parse — a straight config-acceptance divergence; (b) one that
  ties its "max known protocol version" gate to `LastKnownBlockVersion-Major` silently diverges
  from the real node's hard-fork readiness signalling (version 11 on mainnet regardless of what
  `LastKnownBlockVersion-Major` says).
- **Test vector**: config with `LastKnownBlockVersion-Alt` omitted →
  `Error in $: key "LastKnownBlockVersion-Alt" not found`. Config with
  `"LastKnownBlockVersion-Alt": null` → `npcByronSupportedProtocolVersionAlt = 0`. Config with
  `LastKnownBlockVersion-Major` omitted → `Error in $: key "LastKnownBlockVersion-Major" not
  found`. Config with `-Major` present but set to e.g. `99` and `ExperimentalHardForksEnabled`
  unset/false on a mainnet-shaped chain → node still only offers protocol version 11, not 99.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:30-32`,
  `cardano-node/configuration/cardano/mainnet-config.json:11-13`,
  `cardano-node/configuration/cardano/testnet-template-config.json:11-13`

### CFG-07: the legacy `TestEnableDevelopmentNetworkProtocols` key, present without the new `ExperimentalProtocolsEnabled`, is a parse failure — it never supplies a value
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — the old key alone is a parse failure (`Just True /= Nothing`), not a silently-discarded value followed by a `"Missing ExperimentalProtocolsEnabled"` error; that error is unreachable from the config file
- **Deviation**: MUST-INHERIT — the old key alone is a parse failure and its value is never adopted, so a parser that tolerates it, or that picks a winner on disagreement, accepts configs the real node refuses.
- **Applies to**: all current node versions
- **Behaviour**: both keys are read into `mValue` (new) and `mOldValue` (old). If the old key is
  present at all, the parser requires `mOldValue == mValue`; otherwise it `fail`s. Because
  `mValue` is a `Maybe Bool`, "old key present, new key absent" gives `Just True /= Nothing`,
  which **fails** — the old key's value is never adopted. The full case table:

  | old key | new key | result |
  |---|---|---|
  | absent | absent | `Last Nothing`, filled by the default `False` |
  | absent | present | the new key's value |
  | present | absent | **parse failure** (rename error) |
  | present | present, equal | the shared value |
  | present | present, different | **parse failure** (rename error) |

  The old key never supplies the value; it exists only to detect a stale config. And the
  `Last Nothing` outcome never reaches `makeNodeConfiguration`'s
  `"Missing ExperimentalProtocolsEnabled"` branch (`POM.hs:946-948`), because
  `defaultPartialNodeConfiguration` supplies `Last (Just False)` (`POM.hs:733`) and is merged
  first (`Run.hs:217`) — that branch is dead from the file path.
- **Naive-implementation trap**: a reimplementer who only recognizes
  `TestEnableDevelopmentNetworkProtocols` (an older config) but not the rename, or who resolves
  disagreements by preferring the old key, will diverge from real cardano-node, which never takes
  a value from the old key and hard-fails whenever the old key is present without an identical
  new key.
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
- **Consequence if wrong**: node refuses to start on a config carrying the old key without an
  identical new key (`fail`, caught by top-level handler → exit 1); a lenient reimplementation
  that adopts the old key's value, or just picks one on disagreement, accepts configs the real
  node rejects.
- **Test vector**: `{"TestEnableDevelopmentNetworkProtocols": true}` alone (new key absent) →
  `Error in $: TestEnableDevelopmentNetworkProtocols has been renamed to
  ExperimentalProtocolsEnabled in the configuration file`.
  `{"ExperimentalProtocolsEnabled": true, "TestEnableDevelopmentNetworkProtocols": false}` → the
  same error. `{"ExperimentalProtocolsEnabled": true, "TestEnableDevelopmentNetworkProtocols":
  true}` → `True`. Neither key present → `False`. The identical four cases hold for
  `ExperimentalHardForksEnabled`/`TestEnableDevelopmentHardForkEras` (`POM.hs:659-668`), whose
  rename error names those two key names instead.
- **Existing golden data**: NONE

### CFG-08: `ExperimentalHardForksEnabled` gates whether Dijkstra genesis/hard-fork keys are parsed at all
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the flag decides whether Dijkstra genesis is read at all, and an empty versus a real Dijkstra genesis feeds a different transition config into the ledger.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the file is mandatory and the documented optional-genesis fallback is dead code, so implementing the doc comment accepts configs the real node rejects.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — since 11.1.0 both locations present is a hard error, so the older silent-ignore behaviour is a config-acceptance divergence against any current node.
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
- **Severity**: COSMETIC
- **Verified**: CONFIRMED by review 2026-09-03 — severity re-graded down from VALIDITY: snapshot cadence affects neither config acceptance nor chain validity, it is operational tuning
- **Deviation**: MUST-INHERIT — the default resolves to `40·k` from the genesis in use, and that grid is what Mithril compares across nodes (STO-27), so hard-coding 86400 desynchronises snapshots on any network whose `k` differs.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — exactly two backend strings parse and anything else is a hard error, so the accepted set is config acceptance.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the field is a tagged union, and a plain `Maybe Int` parser mishandles the explicit `"NoOverride"` a real config uses.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the all-or-nothing rule is enforced at `makeNodeConfiguration`, so per-field defaults accept configs the real node refuses to start on.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the default is derived from whether any protocol-file flag was supplied, and getting it wrong negotiates peer sharing the operator never asked for.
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

### CFG-16: REFUTED — `ConsensusMode` does NOT accept `"Genesis"`/`"Praos"`, and `LowLevelGenesisOptions` is NOT required in `GenesisMode`
- **Severity**: REFUTED
- **Verified**: REFUTED by review 2026-09-03
- **Deviation**: n/a — refuted
- **Applies to**: node ≥ 10.2 (`ConsensusMode`/Genesis config introduced) — recorded here as a
  disproved claim, so the wrong string set is not reimplemented as an accepted alias
- **Behaviour**: **The disproved claims** were: (1) that `ConsensusMode` accepts the strings
  `"Genesis"`/`"Praos"`, and (2) that `LowLevelGenesisOptions` is required — erroring with
  `"Missing GenesisConfigFlags"` — whenever `ncConsensusMode == GenesisMode`. Both are false.

  **(1) The accepted strings are `"GenesisMode"` and `"PraosMode"`.** `POM.hs:396` parses the
  field with `Cardano.Network.ConsensusMode.ConsensusMode`'s own instance, and that instance is
  *generically derived* — `data ConsensusMode = GenesisMode | PraosMode deriving (Eq, Show,
  Generic, FromJSON)`. A generic `FromJSON` for a nullary sum accepts the **constructor names**,
  so the only two valid values are `"GenesisMode"` and `"PraosMode"`. Every shipped config writes
  `"ConsensusMode": "PraosMode"` (`mainnet-config.json:8`, `mainnet-config.yaml:69`,
  `testnet-template-config.json:6`). The catalogue's claim that this instance and the unused
  `NodeConsensusMode` newtype in `Cardano.Node.Types` "accept the same literal strings" is exactly
  backwards: `NodeConsensusMode` (`Types.hs:134-142`) is the one that would accept
  `"Genesis"`/`"Praos"`, and it is never used on the parse path. `{"ConsensusMode": "Genesis"}` is
  a parse failure.

  **(2) `LowLevelGenesisOptions` is never required.** `defaultPartialNodeConfiguration` sets
  `pncGenesisConfigFlags = Last (Just defaultGenesisConfigFlags)` (`POM.hs:789`), and that default
  is the **first** operand of the merge `defaultPartialNodeConfiguration <> configYamlPc <>
  partialConf` (`Run.hs:217`). A `Last` seeded with a `Just` can never become `Nothing`, so
  `lastToEither "Missing GenesisConfigFlags"` (`POM.hs:907-913`) always takes the `Right` branch
  and the error string is unreachable from the config-file path. A `GenesisMode` node with no
  `LowLevelGenesisOptions` key starts, with
  `gcfEnableCSJ = gcfEnableLoEAndGDD = gcfEnableLoP = True` and every other flag `Nothing`
  (`ouroboros-consensus-diffusion/…/Ouroboros/Consensus/Node/Genesis.hs:88-99`).

  **What survives**: the default *is* `PraosMode` when the key is omitted (`POM.hs:785`,
  `defaultConsensusMode = PraosMode`), and the flags *are* discarded in `PraosMode` — `POM.hs:908`
  returns `Nothing` without ever consulting `pncGenesisConfigFlags`. The sub-keys of
  `LowLevelGenesisOptions` are `EnableCSJ`, `EnableLoEAndGDD`, `EnableLoP` (each defaulting to
  `true`), `BlockFetchGracePeriod`, `BucketCapacity`, `BucketRate`, `CSJJumpSize` and
  `GDDRateLimit` (each unset) — `Orphans.hs:48-58`.
- **Naive-implementation trap**: None as originally stated. The two real traps are: accepting
  `"Genesis"`/`"Praos"` as aliases (they are parse failures on the real node, so a lenient
  reimplementation starts on a config the node refuses), and *requiring* `LowLevelGenesisOptions`
  in `GenesisMode` (which rejects configs the real node accepts with the built-in defaults).
- **Evidence**: `cardano-diffusion/api/lib/Cardano/Network/ConsensusMode.hs:15-25` (content
  verified at `ee101c8b`, re-checked against `cardano-diffusion-1.0.0.0`)
  ```haskell
  data ConsensusMode =
      GenesisMode
    | PraosMode
    deriving (Eq, Show, Generic, FromJSON)
  ```
  the default at the same file `:28-29` (`defaultConsensusMode = PraosMode`), the parse sites
  `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:396, 408`
  ```haskell
  pncConsensusMode <- Last <$> v .:? "ConsensusMode"
  ...
  pncGenesisConfigFlags <- Last <$> v .:? "LowLevelGenesisOptions"
  ```
  the default that makes the "Missing" branch dead, `POM.hs:785, 789`
  ```haskell
  , pncConsensusMode = Last (Just defaultConsensusMode)
  ...
  , pncGenesisConfigFlags = Last (Just defaultGenesisConfigFlags)
  ```
  the merge order `cardano-node/cardano-node/src/Cardano/Node/Run.hs:217`
  ```haskell
  $ makeNodeConfiguration (defaultPartialNodeConfiguration <> configYamlPc <> partialConf)
  ```
  the unreachable branch `POM.hs:907-913`, and the flag defaults
  `ouroboros-consensus/ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/Genesis.hs:88-99`.
- **Consequence if wrong**: a reimplementation that accepts `"Genesis"` starts on a config real
  cardano-node rejects at parse time; one that demands `LowLevelGenesisOptions` in Genesis mode
  rejects a config real cardano-node starts on. Both are config-acceptance divergences, in
  opposite directions from what the original finding predicted.
- **Test vector**: `{"ConsensusMode": "Genesis"}` → parse failure (`Error in $.ConsensusMode: …`).
  `{"ConsensusMode": "GenesisMode"}` with **no** `LowLevelGenesisOptions` key → node starts with
  `gcfEnableCSJ = gcfEnableLoEAndGDD = gcfEnableLoP = True` and the remaining flags `Nothing`.
  `{"ConsensusMode": "PraosMode", "LowLevelGenesisOptions": {…}}` → the block is parsed and then
  discarded. Key omitted entirely → `PraosMode`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:69`,
  `cardano-node/configuration/cardano/mainnet-config.json:8`,
  `cardano-node/configuration/cardano/testnet-template-config.json:6` (all three write
  `PraosMode`, the constructor name — no shipped config writes `Praos`)


### CFG-17: Peer-selection deadline targets default differently for a block producer vs a relay
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — peer-count targets are Bean's own connection budget rather than a rule, so the role-dependent defaults are a starting point; whatever Bean chooses must still satisfy CFG-22's bounds.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — inverted: both keys are entirely unparsed, so the behaviour to reproduce is *ignoring* them, and any version gating built on them rejects configs the real node accepts unchanged.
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

### CFG-19: Folded into CFG-35
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into CFG-35; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: n/a — see CFG-35
- **Behaviour**: this finding duplicated CFG-35 — both say "P2P is the only topology format, a
  legacy `Producers` file fails to parse, and `EnableP2P` is dead". CFG-35 is kept because it is
  the behavioural statement and has both a positive and a negative fixture; CFG-19's
  `EnableP2P`-mentioning error string (`TopologyP2P.hs:114-123`) and its 11.1.0 `useNewTopology`
  ChangeLog note now live there.
- **Naive-implementation trap**: n/a — see CFG-35.
- **Evidence**: see CFG-35.
- **Consequence if wrong**: n/a — see CFG-35.
- **Test vector**: n/a — see CFG-35.
- **Existing golden data**: n/a — see CFG-35.


### CFG-20: `ForkPolicy` is a deprecated alias for `ResponderCoreAffinityPolicy`, and the deprecated key wins when both are present
- **Severity**: COSMETIC
- **Verified**: CORRECTED by review 2026-09-03 — the "which key wins" prose contradicted itself; the resolved answer is that `ForkPolicy`, the deprecated key, wins
- **Deviation**: MAY-HARDEN — responder core affinity is local scheduling with no external effect; all that is at stake is honouring the operator's intent, and `Last` makes the deprecated `ForkPolicy` win.
- **Applies to**: node ≥ 10.3.1
- **Behaviour**: both `ResponderCoreAffinityPolicy` and the older `ForkPolicy` key are read and
  combined as `Last a <> Last b`, with `a` = `ResponderCoreAffinityPolicy` and `b` = `ForkPolicy`.
  `Last` keeps the **right** operand whenever it is `Just`, so when both keys are present the
  **deprecated `ForkPolicy` wins** — the newer key is discarded. Either key alone supplies the
  value. Default (neither present): `NoResponderCoreAffinity`. The accepted strings are the
  constructor names, via a generic `FromJSON` (`POM.hs:216`): `"NoResponderCoreAffinity"` and
  `"ResponderCoreAffinity"`.
- **Naive-implementation trap**: only recognizing one of the two key names; or, having noticed
  both, resolving a conflict in favour of the *newer* key, which is the intuitive precedence and
  the opposite of what `Last` does here.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:410-413`
  ```haskell
  pncResponderCoreAffinityPolicy <-
        (\a b -> Last a <> Last b)
    <$> v .:? "ResponderCoreAffinityPolicy"
    <*> v .:? "ForkPolicy" -- deprecated
  ```
- **Consequence if wrong**: operator tooling still emitting the deprecated `ForkPolicy` key is
  silently ignored by a reimplementation that only checks `ResponderCoreAffinityPolicy`; and a
  config setting both keys to different values runs with a different affinity policy than a
  newer-key-wins reimplementation would choose.
- **Test vector**: `{"ForkPolicy": "ResponderCoreAffinity"}` alone (no
  `ResponderCoreAffinityPolicy` key) → `ncResponderCoreAffinityPolicy = ResponderCoreAffinity`.
  `{"ResponderCoreAffinityPolicy": "NoResponderCoreAffinity", "ForkPolicy":
  "ResponderCoreAffinity"}` → `ResponderCoreAffinity` — the deprecated key wins. Neither key →
  `NoResponderCoreAffinity`.
- **Existing golden data**: NONE

### CFG-21: `TxSubmissionLogicVersion` defaults to `TxSubmissionLogicV1`
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the default decides which tx-submission logic version Bean negotiates, which is visible to every peer.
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

### CFG-22: Peer-selection target sanity check — the node's own error message names only three of the inequalities it actually enforces
- **Severity**: VALIDITY
- **Verified**: CORRECTED by review 2026-09-03 — `sanePeerSelectionTargets` also enforces `0 ≤ root ≤ known` and hard upper bounds (active ≤ 100, established ≤ 1000, known ≤ 10000) for both peer groups; the catalogue repeated only the three inequalities the error message names
- **Deviation**: MUST-INHERIT — the predicate enforces more than its own error message names, so checking only the three named inequalities starts on targets the real node refuses.
- **Applies to**: all current node versions
- **Behaviour**: `makeNodeConfiguration` rejects the whole config if
  `PeerSelection.sanePeerSelectionTargets` fails for either the deadline (`TargetNumberOf...`) or
  sync (`SyncTargetNumberOf...`) group. The predicate enforces, for each of the two groups and
  independently for the ordinary and big-ledger-peer sub-groups:

  - `0 ≤ active ≤ established ≤ known` (the three the error message quotes), **and**
  - `0 ≤ root ≤ known` — the root target is bounded by the known target, and the error message
    does not mention `root` at all, **and**
  - hard upper bounds: `active ≤ 100`, `established ≤ 1000`, `known ≤ 10000`.

  The upper bounds are absolute constants in `ouroboros-network`, not derived from anything in the
  config, and they apply to the big-ledger-peer group with the same three numbers. The node's
  error string (`POM.hs:940-943`) mentions neither the root inequality nor any upper bound, so a
  rejected config often looks, to the operator, as though it satisfies the stated rule.
- **Naive-implementation trap**: implementing exactly what the error message says. A
  reimplementation that checks only `known ≥ established ≥ active ≥ 0` accepts
  `TargetNumberOfRootPeers: 200` against the relay default `TargetNumberOfKnownPeers: 150`, and
  accepts `TargetNumberOfKnownPeers: 20000` — both of which the real node refuses to start on.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:938-943`
  ```haskell
  unless (PeerSelection.sanePeerSelectionTargets deadlineTargets
          && PeerSelection.sanePeerSelectionTargets syncTargets) $
    Left $ "Invalid peer selection targets. Ensure that targets satisfy the "
           <> "inequalities of known >= established >= active >= 0"
           <> "for both deadline and sync target groups. The deadline group target names start with "
           <> "TargetNumber... while the sync group starts with SyncTarget... "
  ```
  and the predicate itself,
  `ouroboros-network/ouroboros-network/lib/Ouroboros/Network/PeerSelection/Governor/Types.hs:244-262`
  (content verified at `ee101c8b`; the same code at those exact lines in
  `ouroboros-network-1.1.0.0`)
  ```haskell
  sanePeerSelectionTargets :: PeerSelectionTargets -> Bool
  sanePeerSelectionTargets PeerSelectionTargets{..} =
                                   0 <= targetNumberOfActivePeers
   && targetNumberOfActivePeers      <= targetNumberOfEstablishedPeers
   && targetNumberOfEstablishedPeers <= targetNumberOfKnownPeers
   &&      targetNumberOfRootPeers   <= targetNumberOfKnownPeers
   &&                              0 <= targetNumberOfRootPeers
   &&                                       0 <= targetNumberOfActiveBigLedgerPeers
   && targetNumberOfActiveBigLedgerPeers      <= targetNumberOfEstablishedBigLedgerPeers
   && targetNumberOfEstablishedBigLedgerPeers <= targetNumberOfKnownBigLedgerPeers
   && targetNumberOfActivePeers      <= 100
   && targetNumberOfEstablishedPeers <= 1000
   && targetNumberOfKnownPeers       <= 10000
   && targetNumberOfActiveBigLedgerPeers      <= 100
   && targetNumberOfEstablishedBigLedgerPeers <= 1000
   && targetNumberOfKnownBigLedgerPeers       <= 10000
  ```
- **Consequence if wrong**: node refuses to start; a reimplementation that checks only the three
  inequalities the error text names starts with a peer-selection governor whose targets the real
  node would have rejected, and the operator gets no warning that the two disagree.
- **Test vector**: `{"TargetNumberOfActivePeers": 999, "TargetNumberOfEstablishedPeers": 1}` →
  `Left "Invalid peer selection targets. ..."` (active > established). `{"TargetNumberOfRootPeers":
  200}` on a relay (known stays at its default `150`) → rejected, though the message never
  mentions root. `{"TargetNumberOfKnownPeers": 20000}` → rejected on the upper bound.
  `{"TargetNumberOfActivePeers": 101, "TargetNumberOfEstablishedPeers": 101,
  "TargetNumberOfKnownPeers": 101}` → rejected because `active > 100`, even though the three
  quoted inequalities all hold.
- **Existing golden data**: NONE


---

## Genesis file findings

### CFG-23: `ShelleyGenesis.systemStart` is ISO-8601 UTC text; Byron's `startTime` is a raw Unix-epoch-seconds integer
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a mis-parsed system start puts Bean on a different slot-to-wallclock mapping, which is chain divergence rather than a startup inconvenience.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — both the object and the capped-decimal forms are legal input, and `activeSlotsCoeff` feeds slot-leader election directly.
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
  misinterpretation of the active-slots coefficient (consensus-critical: it feeds directly into
  slot-leader election probability; note that the `k`/`f` epoch-length check that also consumes
  it never runs in a release build, CFG-25).
- **Test vector**: `{"activeSlotsCoeff": {"numerator": 1, "denominator": 20}}` must parse to the
  same `PositiveUnitInterval` value as `{"activeSlotsCoeff": 0.05}`. `{"activeSlotsCoeff":
  {"numerator": 1, "denominator": 0}}` → parse error `"Ratio denominator was 0"`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-shelley-genesis.json`
  (decimal form, `activeSlotsCoeff: 0.05`)

### CFG-25: REFUTED — the Shelley genesis `epochLength ≥ 3k/f` check is NOT executed by a release node; the node-level validator is dead code and the consensus-side call is a stripped assertion
- **Severity**: REFUTED
- **Verified**: REFUTED by review 2026-09-03
- **Deviation**: MUST-INHERIT — inverted, and worth stating plainly: the `3k/f` check sits behind an `assert` no release build runs, so the behaviour Bean must reproduce is *not enforcing it*; implementing it as a startup gate refuses genesis files every real node accepts.
- **Applies to**: all current node versions — recorded here as a disproved trap, so the check is
  not reimplemented as a validation the network does not perform
- **Behaviour**: **The disproved claim** was that `Shelley.validateGenesis` is "invoked by the node
  at Shelley-genesis-read time via `Cardano.Node.Protocol.Shelley.validateGenesis`", making the
  `3k/f` bound (and the `maxKESEvolutions ≤ 64` and `updateQuorum` checks alongside it) a live
  startup validation whose only subtlety was that its message says `10k/f`.

  The factual half is right. `Cardano.Ledger.Shelley.Genesis.validateGenesis` really does compute
  `minLength = ceiling(3 * securityParam / activeSlotsCoeff)` while
  `describeValidationErr` really does say *"Epochs should be at least 10k/f slots long"*
  (`Genesis.hs:684-695` and `:737-751`). Mainnet (`k=2160`, `f=0.05`, `epochLength=432000`)
  satisfies both formulas, so nothing on mainnet ever probes the difference.

  The conclusion is wrong: **no release node runs the check at all.** There are exactly two call
  sites and both are inert.
  - `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:155-159` — the node-level
    `validateGenesis` — is called only from `mkSomeConsensusProtocolShelley`
    (`Protocol/Shelley.hs:72-84`), and grepping the whole `cardano-node` repository finds no
    caller of `mkSomeConsensusProtocolShelley` anywhere: the export list and the definition are
    its only occurrences. The live Cardano path is `mkSomeConsensusProtocolCardano`
    (`Protocol/Cardano.hs:112-160`), which reads the Shelley genesis with `Shelley.readGenesis`
    and never validates it.
  - The remaining call is `assertWithMsg (validateGenesis genesisShelley)` inside
    `protocolInfoCardano`
    (`ouroboros-consensus-cardano/…/Ouroboros/Consensus/Cardano/Node.hs:624-625`, and the same
    pattern at `…/Shelley/Node/TPraos.hs:205`). `assertWithMsg` is the **identity function**
    unless the module is compiled with `-DENABLE_ASSERTIONS`
    (`ouroboros-consensus/…/Ouroboros/Consensus/Util/Assert.hs:9-13`), which is gated by cabal
    flag `asserts`, `default: False` (`ouroboros-consensus/ouroboros-consensus.cabal:34-37, 67`).
    cardano-node's nix exposes a separate `asserted` passthru variant
    (`cardano-node/nix/haskell.nix`, `cardano-node/flake.nix`); the default build does not set the
    flag.

  So a **release node accepts any `epochLength`**, any `maxKESEvolutions` (including values above
  64), and any `updateQuorum`. Only an asserts-enabled build fails, and when it does it fails with
  `error` (an `ErrorCall`, routed to exit 1 by CFG-51) rather than the
  `GenesisValidationError`/`[ValidationErr]` the node's own error type suggests.

  This is a specific instance of the general hazard written up as entry 11 of
  `conformance/JAVA-TRAPS.md` ("Some checks in the source do not run in a release build"). Note
  the contrast with `ADR-38` in `conformance/catalogue/07-address-crypto-encodings.md`, where the
  same suspicion — that a `assert`-guarded KES period bound is stripped from release builds — was
  **refuted**, because there the bound is enforced elsewhere (the OCERT rule) before the stripped
  assertion is ever reached. Absence of a live assertion is not by itself absence of enforcement;
  here, uniquely, nothing else enforces it.
- **Naive-implementation trap**: None as originally stated. The real trap is implementing
  `validateGenesis` at all as a startup gate — under either formula. A reimplementation that
  rejects a genesis with `3k/f > epochLength` rejects a network the reference node runs on, and
  will refuse to join a testnet that every real node accepts. If the check is implemented, it must
  be a warning, not a refusal.
- **Evidence**: the formula and the mismatched message,
  `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:684-695` (message) and
  `:737-751` (check)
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
  the caller-less node-level wrapper,
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:155-159`, reachable only from
  `:72-84`; the live path that skips it,
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:112-160`; and the stripped
  assertion,
  `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:624-625`
  ```haskell
        assertWithMsg
          (validateGenesis genesisShelley)
  ```
  with `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/Assert.hs:9-13`
  ```haskell
  assertWithMsg :: HasCallStack => Either String () -> a -> a
  #if ENABLE_ASSERTIONS
  assertWithMsg (Left msg) _ = error msg
  #endif
  assertWithMsg _ a = a
  ```
  and the flag that is off by default,
  `ouroboros-consensus/ouroboros-consensus.cabal:34-37`
  ```cabal
  flag asserts
    description: Enable assertions
    manual: False
    default: False
  ```
  (with `cpp-options: -DENABLE_ASSERTIONS` at `:67`, applied only when the flag is set).
- **Consequence if wrong**: a reimplementation that enforces `3k/f` (or, worse, the `10k/f` of the
  message text) refuses to start on custom testnets that real cardano-node runs on — rejecting
  data the network accepts. Getting the *formula* wrong is now moot; getting the *reachability*
  wrong is not.
- **Test vector**: `k=100`, `f=0.05` ⇒ `3k/f = 6000`. A Shelley genesis with `epochLength: 5000`
  — below even the lenient bound — is **accepted** by a release cardano-node, which starts
  normally with no error and no warning. The same genesis fed to a build with the `asserts` cabal
  flag enabled dies with `Epoch length is too low. Your epoch length of EpochSize 5000 does not
  meet the minimum epoch length of EpochSize 6000 …` raised as an `ErrorCall`. Any vector for this
  finding must state which build it targets; a vector that does not discriminate the two builds
  proves nothing.
- **Existing golden data**: NONE (needs a synthetic genesis plus two builds; real mainnet/testnet
  genesis files satisfy even the stricter 10k/f bound and cannot probe this)


### CFG-26: `securityParam` is a `NonZero Word64` — a genesis with `securityParam: 0` fails to parse, not just fails validation
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MECHANISM-FREE — the verdict is fixed, since `securityParam: 0` is refused either way, and only the failure point and message differ, so Bean may reject it in its own validation pass instead of at field decode.
- **Applies to**: all current node versions
- **Behaviour**: `sgSecurityParam :: !(NonZero Word64)`; if the JSON value is `0`, the `NonZero`
  wrapper's own `FromJSON` fails during decoding of the field itself. This is the *only* rejection
  a release node performs for `securityParam: 0`: `Shelley.validateGenesis`, which would otherwise
  catch it later, is never executed in a release build (CFG-25). The exact failure is
  `Encountered zero while trying to construct a NonZero value`
  (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes/NonZero.hs:126-129`);
  `securityParam: -1` fails earlier still, as a `Word64` range error.
- **Naive-implementation trap**: modeling `securityParam` as a plain `Word64` and only checking
  `> 0` in a separate validation pass — the real failure happens earlier, at raw field decode.
- **Evidence**: `cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:312`
  (`sgSecurityParam :: !(NonZero Word64)`) with the generic decode at `:494-508`
  (`<*> obj .: "securityParam"` — delegates straight to `NonZero Word64`'s own `FromJSON`).
- **Consequence if wrong**: error message/failure point differs (top-level genesis decode error
  vs a `ValidationErr`), which matters for byte-for-byte error-message conformance but not for
  whether the node ultimately refuses to start either way.
- **Test vector**: `{"securityParam": 0, ...}` → `Error in $.securityParam: Encountered zero while
  trying to construct a NonZero value` — a whole-genesis JSON decode failure, not a
  `[ValidationErr]`.
- **Existing golden data**: NONE

### CFG-27: Alonzo `costModels` accepts either a parameter-name-keyed JSON object or a plain JSON array of integers, per language
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — both the name-keyed object and the ordered array are legal and the parameter-count check is exact; a wrong cost model diverges on every Plutus transaction.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the six legacy key names fix the canonical array order, so using Plutus's own `ParamName` strings silently mis-assigns six of 166 PlutusV1 parameters.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — Conway's `plutusV3CostModel` takes only the array form, and the asymmetry with Alonzo's object-or-array field is the whole point.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — `lovelacePerUTxOWord` is the on-disk key whatever the Haskell record is called, and guessing it from the field name silently loses the value.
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
- **Verified**: CORRECTED by review 2026-09-03 — the quoted mainnet Byron hash was 63 hex characters, one digit short; and `mainnet-config.yaml:6-15` holds four `*GenesisHash` values plus `CheckpointsFileHash`, not "all five". The vectors now live in `HFK-36`/`HFK-37`; this entry keeps the node-side loader citations
- **Deviation**: MUST-INHERIT — Byron hashes the canonical re-rendering while the later eras hash the literal file bytes, and either substitution produces a hash that disagrees with every published network identity.
- **Applies to**: all current node versions
- **Behaviour**: for Byron, `readGenesisData` parses the file with `parseCanonicalJSON` (from the
  `canonical-json` package), then computes the genesis hash as `hashRaw (renderCanonicalJSON
  genesisDataJSON)` — i.e. blake2b-256 of the **canonicalized re-serialization** of the parsed
  value, not the original file bytes. For Shelley/Alonzo/Conway/Dijkstra, `readGenesisAny`
  computes `GenesisHash $ Crypto.hashWith id genesisBytes` where `genesisBytes` is the **raw file
  content exactly as read from disk** (`BS.readFile`/`mmapFileByteString`) — no canonicalization,
  no re-serialization; whitespace, key order, and formatting in the original file all affect the
  hash. The checkpoints file uses the raw-bytes rule too — `CheckpointsFileHash` is blake2b-256
  over the file as read, mismatching with `CheckpointsHashMismatch`
  (`cardano-node/cardano-node/src/Cardano/Node/Protocol/Checkpoints.hs:64-71`).

  This behaviour is catalogued with its vectors as `HFK-36`/`HFK-37` in
  `conformance/catalogue/08-era-translation-hardfork.md:1395-1494`; what is kept here is the
  node-side loader detail — which cardano-node function reads which file, and where the hash is
  compared.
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
  The node-side loaders that call these are
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:126-153` (Shelley, and via
  `readGenesisAny` also Alonzo and Conway),
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Byron.hs:92-113` (Byron), and
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Dijkstra.hs:49-53` (Dijkstra).
- **Consequence if wrong**: genesis hash mismatch on startup (`GenesisHashMismatch` →
  `ByronProtocolInstantiationError`/`ShelleyProtocolInstantiationError` → uncaught exception →
  exit code 1, CFG-51), or — worse — a reimplementation that trusts a self-computed hash instead
  of matching cardano-node's algorithm exactly will compute a *different* hash than official
  tooling for the same file, breaking interop with any hash published by IOG/Intersect for
  network verification.
- **Test vector**: the concrete vectors for this behaviour already exist and are not duplicated
  here — see `HFK-36` (Byron canonical JSON) and `HFK-37` (raw file bytes) in
  `conformance/catalogue/08-era-translation-hardfork.md:1395-1494`, backed by
  `conformance/vectors/hardfork/HFK-37.json` and reproducible with
  `conformance/generators/genesis_hashes.py`. In outline: take `mainnet-byron-genesis.json`,
  re-serialize it with different key order or extra whitespace but identical semantic content →
  the Byron canonical-JSON hash is **unchanged**, namely
  `5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb` (64 hex characters, from
  `mainnet-config.json:5` / `mainnet-config.yaml:9`). Blake2b-256 over that same file's **raw**
  bytes gives `dbbdaeab0ea4ea58225892d8b1294f178b417f4a9d1ed3bbf629c40d8f74e86b`, which must be
  **rejected** with `GenesisHashMismatch` — that is the discriminating case. Do the same
  reformatting to `mainnet-shelley-genesis.json` and its raw-bytes hash **changes**.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:6-15` (four
  `*GenesisHash` values — Alonzo, Byron, Conway, Shelley — plus `CheckpointsFileHash`; no shipped
  config carries a Dijkstra hash), `cardano-node/configuration/cardano/mainnet-config.json:2-9`,
  `conformance/vectors/hardfork/HFK-37.json`, `conformance/generators/genesis_hashes.py`

### CFG-32: Byron genesis numeric values are encoded as JSON *strings*, not numbers — the rule is per Haskell type in cardano-prelude's canonical-JSON instances, not per magnitude
- **Severity**: CONSENSUS-CRITICAL
- **Verified**: CORRECTED by review 2026-09-03 — the mechanism was mis-attributed to `Lovelace.hs` and to canonical-json's Int54 bound; the actual rule lives in cardano-prelude's per-type `ToJSON`/`FromJSON` instances, and the list of bare-number fields was incomplete
- **Deviation**: MUST-INHERIT — the string-versus-number split is fixed per Haskell type, and getting it wrong both fails the parse and changes the Byron genesis hash (CFG-31).
- **Applies to**: all current node versions
- **Behaviour**: whether a Byron genesis field is written as a JSON string or a JSON number is
  decided **by its Haskell type**, in cardano-prelude's canonical-JSON instances — not by how
  large the value happens to be:

  | Haskell type | canonical-JSON form |
  |---|---|
  | `Word64`, `Integer`, `Natural` | `JSString` — parsed with `parseJSString` + `readEither` |
  | `Int32`, `Word16`, `Word32` | `JSNum` |
  | `UTCTime` | `JSNum`, whole seconds since the epoch (`round`) |
  | `NominalDiffTime` | `JSNum`, microseconds |

  `Lovelace` is a `Word64` and its instance simply delegates
  (`Lovelace.hs:114-118`), which is why every `avvmDistr` value, `nonAvvmBalances` value and
  `blockVersionData` size/fee field is a string — `"9999300000000"`, `"2000000"`,
  `"18446744073709551615"` — even the ones that would fit comfortably in a JSON number. The
  `Int54` bound in the `canonical-json` package (`±(2^53-1)`, "JavaScript can only safely
  represent numbers" in that range) is the historical **motivation** for the string convention,
  not the mechanism that implements it: nothing consults it at encode time.

  The type rule has explicit exceptions: a record's own encoder may write `JSNum` directly,
  overriding what the field's type would give. `protocolConsts.k` is one — `BlockCount` wraps a
  `Word64`, but `GenesisData`'s encoder writes
  `("k", pure . JSNum . fromIntegral . unBlockCount $ gdK gd)` and reads it back through `Int54`
  (`Cardano/Chain/Genesis/Data.hs:78` and `:100`). `heavyDelegation.<hash>.omega` is another,
  with an in-source comment saying why: "omega is encoded as a number, because in genesis we
  always set it to 0" (`Cardano/Chain/Delegation/Certificate.hs:247-263`).

  The complete set of bare JSON numbers in `mainnet-byron-genesis.json`, verified by loading the
  file, is: `protocolConsts.k`, `protocolConsts.protocolMagic`, `protocolConsts.vssMaxTTL`,
  `protocolConsts.vssMinTTL`, `blockVersionData.scriptVersion`, `startTime`, every
  `bootStakeholders.<hash>` weight, every `heavyDelegation.<hash>.omega`, and every
  `vssCerts.<hash>.expiryEpoch`. Everything else in the file is a string. Note that this is a
  longer list than "`protocolConsts.k` and `scriptVersion`": the per-entry numbers nested inside
  `bootStakeholders`, `heavyDelegation` and `vssCerts` are easy to miss when scanning the top
  level of the file.

  By contrast, the *non*-canonical-JSON Shelley genesis has no such rule — it is plain `aeson`,
  with arbitrary-precision `Scientific`/`Integer` — so `maxLovelaceSupply: 45000000000000000`
  (4.5×10¹⁶, well over 2⁵³) is a bare JSON number there.
- **Naive-implementation trap**: (a) parsing Byron genesis numeric fields as JSON numbers because
  "they're numbers" conceptually — every `Word64`/`Integer`/`Natural`-typed one is wire-encoded as
  a string and must be parsed as such, or the parse fails outright; (b) deciding string-vs-number
  by magnitude ("string it if it might exceed 2⁵³") — that produces a *different* encoding for
  small `Lovelace` values than the reference, and a different canonical rendering, and therefore a
  different Byron genesis hash (CFG-31); (c) assuming the same convention applies to
  Shelley/Alonzo/Conway genesis fields — it does not.
- **Evidence**: the actual rule,
  `cardano-prelude/cardano-prelude/src/Cardano/Prelude/Json/Canonical.hs:78-85` (encode) and
  `:111-118` (decode)
  ```haskell
  instance Monad m => ToJSON m Word64 where
    toJSON = pure . JSString . CanonicalJSON.toJSString . show
  instance Monad m => ToJSON m Integer where
    toJSON = pure . JSString . CanonicalJSON.toJSString . show
  instance Monad m => ToJSON m Natural where
    toJSON = pure . JSString . CanonicalJSON.toJSString . show
  ...
  instance ReportSchemaErrors m => FromJSON m Word64 where
    fromJSON = parseJSString (I.readEither @Word64 @Text . toS)
  ```
  versus the number-typed instances at `:69-76` (`Int32`, `Word16`, `Word32` → `JSNum`) and the
  time instances at `:88-89` / `:120-121` (`UTCTime` → `JSNum` whole seconds), the delegation from
  `Lovelace`,
  `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Common/Lovelace.hs:114-118`
  ```haskell
  instance Monad m => Canonical.ToJSON m Lovelace where
    toJSON = Canonical.toJSON . unsafeGetLovelace
  instance Canonical.ReportSchemaErrors m => Canonical.FromJSON m Lovelace where
    fromJSON = fmap Lovelace . Canonical.fromJSON
  ```
  and the `Int54` bound that motivates it,
  `well-typed/canonical-json:Text/JSON/Canonical/Types.hs:93-101,120-122` (content confirmed
  against upstream `master`; the line numbers themselves are unverified — the package is not in
  any local cache)
  ```haskell
  -- | 54-bit integer values
  -- JavaScript can only safely represent numbers between @-(2^53 - 1)@ and @2^53 - 1@.
  newtype Int54 = Int54 { int54ToInt64 :: Int64 } deriving (...)
  instance Bounded Int54 where
    maxBound = Int54 (  2^(53 :: Int) - 1)
    minBound = Int54 (-(2^(53 :: Int) - 1))
  ```
  cross-checked against real file content: `mainnet-byron-genesis.json`'s `avvmDistr` values load
  as Python `str`, not `int`/`float`; `mainnet-shelley-genesis.json`'s `maxLovelaceSupply` loads as
  a Python `int` (`45000000000000000`).
- **Consequence if wrong**: Byron genesis fails to parse (type mismatch: expected string, got
  number, or vice versa) — node will not start; or a hand-rolled genesis emitted by the
  reimplementation with the wrong string/number split is rejected by real cardano-node's
  `readGenesisData`, and — because the Byron hash is taken over the canonical **re-rendering**
  (CFG-31) — a wrong split also changes the genesis hash, breaking network identity.
- **Test vector**: `avvmDistr` entry `{"<vk>": 9999300000000}` (a JSON number instead of the real
  `"9999300000000"` string) → Byron's `Canonical.FromJSON Lovelace` fails, expecting `JSString`
  and encountering `JSNum`. Conversely `{"protocolConsts": {"k": "2160"}}` (a string where the
  explicit `JSNum` encoder wants a number) → fails expecting `JSNum`, even though `BlockCount`
  wraps a `Word64` and the type rule alone would predict a string. And `{"startTime":
  "1506203091"}` → fails: `UTCTime` decodes through `Int54`, a `JSNum`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-byron-genesis.json`,
  `cardano-node/configuration/cardano/mainnet-shelley-genesis.json` (the contrasting convention)


### CFG-33: Genesis hash checking is opt-in per file — a `*GenesisHash` key omitted entirely means **no verification at all**, not "compute and trust"
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03 — severity re-graded down from CONSENSUS-CRITICAL: opt-in verification is an operator-safety property of startup, and the hash *value* (which is also the Praos initial nonce seed) is covered by CFG-31 / `HFK-37`
- **Deviation**: MUST-INHERIT — inverted: an absent `*GenesisHash` key means no verification at all, so requiring one, or checking against a built-in value, rejects configs the real node starts on.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — inverted: cardano-node performs no config-load cross-check between Byron's `protocolMagic` and Shelley's `networkMagic`, so adding a clean one rejects configs a release build starts on.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — there is no legacy-topology fallback and `EnableP2P` is inert, so adding a fallback branch accepts topology files the real node refuses.
- **Applies to**: all current node versions (legacy format fixtures still ship, but are dead)
- **Behaviour**: the P2P topology reader (`readTopologyFile`) expects the object shape
  `{"localRoots": [...], "publicRoots": [...], "bootstrapPeers": [...], "useLedgerAfterSlot": N,
  "peerSnapshotFile": "..."}`. A legacy `{"Producers": [{"addr": ..., "port": ..., "valency":
  ...}]}` file fails to parse; there is no fallback branch.

  The failure message mentions a config key that no longer exists. `EnableP2P` is dead: grepping
  the cardano-node source finds the literal string in exactly one place — the JSON-parse-error
  hint below — and no code branch reads an `EnableP2P` key from the config or the topology file.
  The NixOS service option `useNewTopology` (a proxy for the same toggle) was removed in 11.1.0
  with an explicit changelog note that it "no longer had an effect" even before removal. So an
  operator who follows the error's advice and "correctly setup EnableP2P" changes nothing.
  (Folded in from CFG-19.)
- **Naive-implementation trap**: (a) supporting the legacy format as a fallback when the P2P
  shape fails to parse — real cardano-node has no such fallback; it is P2P-only. (b) Implementing
  a legacy/P2P topology-format switch keyed on `EnableP2P` in the node config, as pre-10.6
  cardano-node actually had — the key is inert, and the only reason it is still visible is that
  it is quoted in the error text of the parser that ignores it.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Configuration/TopologyP2P.hs:56-61`
  (only calls `eitherDecode` against `NetworkTopology`'s P2P `FromJSON`, no fallback branch), the
  error text at `cardano-node/cardano-node/src/Cardano/Node/Configuration/TopologyP2P.hs:114-123`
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
  `cardano-node/cardano-node/ChangeLog.md` (11.1.0: `useNewTopology` removed; "P2P is the only
  networking mode, so `useNewTopology` no longer had an effect"), versus fixture content
  `cardano-node/configuration/defaults/byron-mainnet/topology.json` (legacy shape, kept only as a
  Byron-era example, never read by the P2P-only reader) and
  `cardano-node/configuration/cardano/mainnet-topology.json` (current P2P shape).
- **Consequence if wrong**: node startup failure on any config still shipping a legacy topology
  file; and any effort spent on an `EnableP2P`-keyed legacy fallback is wasted, because the real
  node has none.
- **Test vector**: `cardano-node/configuration/defaults/byron-mainnet/topology.json` fed to a
  current node → topology parse failure with the text above. `{"EnableP2P": false, ...}` in the
  node config alongside that same legacy topology file → identical outcome; the flag plays no
  role even though the error names it.
- **Existing golden data**: `cardano-node/configuration/defaults/byron-mainnet/topology.json`
  (legacy, negative test), `cardano-node/configuration/cardano/mainnet-topology.json` (current,
  positive test)

### CFG-36: Local-root group `valency`/`hotValency` are aliases (either key name accepted, `valency` tried first); `warmValency` defaults to the resolved hot-valency value
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — both key names are accepted with `valency` winning silently when both appear, and `warmValency` defaults to the resolved hot valency.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — an absent key, an explicit `null` and an empty array are three distinct states, and CFG-40's fatal trustable-peer check is evaluated against whichever one Bean produces.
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
- **Severity**: INTEROP
- **Verified**: CORRECTED by review 2026-09-03 — both shipped-fixture line citations were stale (`mainnet-topology.json:15` → `:27`, `testnet-template-topology-empty-p2p.json:11` → `:15`); added the `floor` behaviour on a fractional slot and the type-mismatch message; severity re-graded down from VALIDITY to INTEROP because nothing here changes config acceptance
- **Deviation**: MUST-INHERIT — the sign of a single number selects a three-way enum, with `0` meaning "always" rather than slot zero.
- **Applies to**: all current node versions
- **Behaviour**: `UseLedgerPeers`'s `FromJSON` maps a bare JSON `Number`: `slot > 0` →
  `UseLedgerPeers (After (SlotNo slot))`, `slot == 0` → `UseLedgerPeers Always`, `slot < 0` →
  `DontUseLedgerPeers`. Absent key defaults to `DontUseLedgerPeers`. The shipped
  `testnet-template-topology-empty-p2p.json` uses `-1` (never); mainnet uses a large positive
  slot number (use after that slot, i.e. once ledger state has stabilized enough). The positive
  branch applies `floor` to the `Scientific`, so a fractional value is silently truncated rather
  than rejected: `1.7` becomes `SlotNo 1`. A value that is not a JSON number at all — a string,
  an object, `null` — fails with
  `Parsing of slot number failed due to type mismatch. Encountered: <value>`.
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
  `o .:? "useLedgerAfterSlot" .!= DontUseLedgerPeers` (same file, `:214`; content verified at
  `ee101c8b`, line numbers unverified); real values in
  `cardano-node/configuration/cardano/mainnet-topology.json:27` (`"useLedgerAfterSlot":
  194140785`) and `cardano-node/configuration/cardano/testnet-template-topology-empty-p2p.json:15`
  (`"useLedgerAfterSlot": -1`).
- **Consequence if wrong**: node either uses ledger peers when it shouldn't (or vice versa),
  affecting peer-discovery interop and, in Genesis sync mode, the availability of the trusted
  peer set needed to make sync progress.
- **Test vector**: `"useLedgerAfterSlot": 0` → ledger peers always used, from genesis, no
  slot-gating. `"useLedgerAfterSlot": -1` → never. Key absent entirely → never (same as `-1`).
  `"useLedgerAfterSlot": 1.7` → `UseLedgerPeers (After (SlotNo 1))` — truncated, not rejected.
  `"useLedgerAfterSlot": "0"` → `Parsing of slot number failed due to type mismatch. Encountered:
  String "0"`.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-topology.json`,
  `cardano-node/configuration/cardano/testnet-template-topology-empty-p2p.json`

### CFG-39: A relay/root access point with an `address` but a missing or malformed `port` is silently reinterpreted as a DNS SRV domain, not rejected
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — a missing or malformed `port` is silently reinterpreted as an SRV domain, so rejecting it is a stricter parser that refuses topology files the real node accepts.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — Genesis mode downgrades `bootstrapPeers` with a warning rather than failing, while the earlier trustable-peer check is fatal; both directions are config acceptance.
- **Applies to**: node ≥ 10.2 (`ConsensusMode`/Genesis introduced)
- **Behaviour**: when `ncConsensusMode == GenesisMode` and the topology's `bootstrapPeers`
  resolves to `UseBootstrapPeers _` (non-`DontUseBootstrapPeers`, including the empty-list case
  from CFG-37), `readTopologyFile` overrides `extraConfig` to `DontUseBootstrapPeers` at read
  time and emits a `NetworkConfigUpdateWarning` — it does not fail to start. Separately, *before*
  that override, `isValidTrustedPeerConfiguration` is checked: it requires either a non-empty
  `bootstrapPeers` list, or — if that list is empty/absent — at least one local-root group marked
  `trustable: true` with a non-empty `accessPoints` list; failing that, `readTopologyFile` returns
  a `Left` (hard failure via `readTopologyFileOrError` → `error`, i.e. an uncaught exception →
  exit 1, CFG-51), with message `"You seem to have not configured any trustable peers..."`.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the exact `type` strings, KES depth suffix included, are what cardano-cli writes and cardano-node reads.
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

  The opcert's cold key may be **either** role. The devnet fixtures are run with a
  genesis-delegate cold key — `cardano-bean/devnet/data/delegate-keys/delegate1/key.vkey` is a
  `GenesisDelegateVerificationKey_ed25519`, not a `StakePool*` key — and the node accepts it
  because `mkPraosLeaderCredentials` `coerceKeyRole`s whatever it is read
  (`cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:275-292`). A reimplementation
  must not require the `StakePool*` type string on the cold key.

  Two things this list does **not** cover: Byron block-producer credentials, which are not
  TextEnvelopes at all (CFG-55), and which of these files the node actually opens at startup —
  only three of them (CFG-57).
- **Naive-implementation trap**: hard-coding a `type` string that omits the KES-depth suffix
  (e.g. just `"KesSigningKey_ed25519"`), or treating `type` as freely reformattable — real
  cardano-node/cardano-cli round-tripping expects these exact strings.
- **Evidence**: the strings themselves are produced by
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:183-204` reading
  `readFileTextEnvelope`, and their construction is broken down in CFG-57. Confirmed against real
  files read directly:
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the nested `[[hot_kes_vkey, counter, kes_period, cold_signature], cold_vkey]` shape is the file format, and flattening it validates against the wrong bytes.
- **Applies to**: all current node versions
- **Behaviour**: `opcert.cert`'s `cborHex` decodes as CBOR `array(2)`, whose first element is
  itself `array(4)` = `[hot_kes_vkey :: bytes(32), counter :: uint, kes_period :: uint,
  cold_signature :: bytes(64)]`, and whose second element is `cold_vkey :: bytes(32)`. This is
  the "double-CBOR-wrapped" structure the task brief warns about — the outer envelope's
  `cborHex` is *not* a flat record; it nests an inner 4-tuple.
- **Naive-implementation trap**: flattening this into a single 5-element array/record, or
  swapping the position of `cold_vkey` (it's the *outer* second element, not inside the inner
  4-tuple).
- **Evidence**: the structure is fixed by two encoders, not merely observed. The inner 4-tuple is
  `EncCBORGroup (OCert c)`,
  `cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/TPraos/OCert.hs:108-120`
  ```haskell
  instance Crypto c => EncCBORGroup (OCert c) where
    encCBORGroup = encodeOCertFields
    listLen _ = 4
  ...
  encodeOCertFields ocert =
    encodeFixedSized (ocertVkHot ocert)
      <> encCBOR (ocertN ocert)
      <> encCBOR (ocertKESPeriod ocert)
      <> encodeFixedSized (ocertSigma ocert)
  ```
  — so the group order is `[vkHot, n, c0, sigma]` with `listLen = 4`, and the outer pairing with
  the cold key is
  `cardano-api-10.19.1.0/src/Cardano/Api/Certificate/Internal/OperationalCertificate.hs:60-62`
  ```haskell
  instance ToCBOR OperationalCertificate where
      toCBOR (OperationalCertificate ocert vkey) =
        toCBOR (ocert, vkey)
  ```
  (cardano-api `10.19.1.0` from the cabal cache; the node pins `^>=11.6` — the encoders are
  unchanged, but the exact line numbers are for that version). Confirmed byte-for-byte against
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
  cold-signature/cold-vkey fields are silently swapped, causing KES/opcert validation (`PRA-21` in
  catalogue 09, `ADR-38` in catalogue 07) to fail or, worse, validate against the wrong bytes.
- **Test vector**: `cardano-bean/devnet/data/delegate-keys/delegate1/opcert.cert`'s `cborHex`
  hex-decoded and re-parsed as the structure above must reproduce
  `hotKesVkey == <bytes matching delegate1/kes.vkey's own cborHex payload>` and
  `coldVerificationKeyFromOpcert == <bytes matching delegate1/key.vkey's own cborHex payload>`.
- **Existing golden data**: `cardano-bean/devnet/data/delegate-keys/delegate1/opcert.cert`,
  `cardano-bean/node-app/src/main/java/com/zw3rk/bean/node/forge/PoolKeys.java`

### CFG-43: The `opcert.counter` file's human-readable `description` text is *not* authoritative — the real counter value lives only in the CBOR payload
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the counter every real tool reads is the CBOR payload, not the description text, and nothing keeps the two in sync.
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
  `cardano-bean/keys/pools/BEAN10/cold.vkey`'s own `cborHex` payload. The shape is fixed by the
  encoder,
  `cardano-api-10.19.1.0/src/Cardano/Api/Certificate/Internal/OperationalCertificate.hs:69-71`
  ```haskell
  instance ToCBOR OperationalCertificateIssueCounter where
      toCBOR (OperationalCertificateIssueCounter counter vkey) =
        toCBOR (counter, vkey)
  ```
  — a 2-tuple of `Word64` counter and cold verification key, with no field anywhere for the
  description text (cardano-api `10.19.1.0`; the node pins `^>=11.6`, encoder unchanged).
- **Consequence if wrong**: a reimplementation trusting the description text over the CBOR value
  will produce/accept a wrong operational certificate issue number whenever the two diverge
  (e.g. a hand-crafted or buggy-tool-produced counter file with a stale description).
- **Test vector**: `opcert.counter` with `"description": "Next certificate issue number: 99"` but
  `cborHex` still encoding counter value `1` → real cardano-cli/cardano-node uses `1`, not `99`.
- **Existing golden data**: `cardano-bean/keys/pools/BEAN10/opcert.counter`,
  `cardano-bean/keys/pools/BEAN10/cold.vkey`

### CFG-44: VRF private-key file permission check — "other" permissions are a hard startup error, "group" permissions are only a warning
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the asymmetry is the rule: "other" bits are fatal and "group" bits are only a warning, so treating group-readable as fatal refuses a VRF key the real node starts with.
- **Applies to**: all current node versions (Unix)
- **Behaviour**: on startup, if the configured `--shelley-vrf-key` file has any "other" (world)
  permission bit set (read/write/execute), `checkVRFFilePermissions` fails with
  `OtherPermissionsExist`, which propagates as an uncaught exception (exit code 1, CFG-51). If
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

### CFG-45: Covered by catalogue 09
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into PRA-21 in `conformance/catalogue/09-praos-vrf-nonces-opcert.md`; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: n/a — see `PRA-21`
- **Behaviour**: this finding duplicated `PRA-21`
  (`conformance/catalogue/09-praos-vrf-nonces-opcert.md:730-760`), which states the same
  `on_chain_counter ≤ opcert_counter ≤ on_chain_counter + 1` bounds *and* the era-dependent split
  this entry explicitly left out: the `n ≤ m + 1` half exists in Praos (Babbage+) only, while
  TPraos (Shelley–Alonzo) enforces `m ≤ n` alone. The catalogue-09 entry is kept because it is the
  more complete statement.
- **Naive-implementation trap**: n/a — see `PRA-21`.
- **Evidence**: see `PRA-21`.
- **Consequence if wrong**: n/a — see `PRA-21`.
- **Test vector**: n/a — see `PRA-21`.
- **Existing golden data**: n/a — see `PRA-21`.

### CFG-46: Covered by catalogue 07
- **Severity**: FOLDED
- **Verified**: FOLDED by review 2026-09-03 — merged into ADR-38 in `conformance/catalogue/07-address-crypto-encodings.md`; nothing in it was wrong
- **Deviation**: n/a — folded
- **Applies to**: n/a — see `ADR-38`
- **Behaviour**: this finding duplicated `ADR-38`
  (`conformance/catalogue/07-address-crypto-encodings.md:924-956`), which states the same
  `KESBeforeStartOCERT`/`KESAfterEndOCERT` bounds, the same `t = kp - c0` derivation, and the same
  test vector — and additionally records *why* those bounds matter: they are what makes the
  stripped `assert` inside `SingleKES.verifyKES` harmless. The catalogue-07 entry is kept.
- **Naive-implementation trap**: n/a — see `ADR-38`.
- **Evidence**: see `ADR-38`.
- **Consequence if wrong**: n/a — see `ADR-38`.
- **Test vector**: n/a — see `ADR-38`.
- **Existing golden data**: n/a — see `ADR-38`.

### CFG-47: KES signing key supplied via `--shelley-kes-key` must hash-match the hot key hash embedded in the operational certificate — checked by cardano-node itself, before consensus ever sees it
- **Severity**: VALIDITY
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MUST-INHERIT — the cross-check applies only to the file-based KES source, so extending it to the agent path rejects a setup the real node runs.
- **Applies to**: all current node versions
- **Behaviour**: the KES key source is chosen by which of two mutually exclusive CLI flags is
  given: `--shelley-kes-key <FILEPATH>` → `KESKeyFilePath`, or `--shelley-kes-agent-socket
  <SOCKET_FILEPATH>` → `KESAgentSocketPath` (`Parsers.hs:387-403`, the `KESSource` sum at
  `Types.hs:171-173`). When the KES key source is a plain file (as opposed to a KES agent socket),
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

### CFG-55: Byron block-producer credentials are NOT TextEnvelopes — a raw-CBOR `XPrv` file plus a canonical-JSON delegation certificate
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the Byron signing key is raw CBOR `XPrv` and the delegation certificate is canonical JSON, so a single TextEnvelope loader cannot configure a Byron block producer at all.
- **Applies to**: all current node versions, whenever Byron-era block production is configured
- **Behaviour**: every Shelley-onward key file the node reads is a `{"type","description","cborHex"}`
  TextEnvelope (CFG-41). The two Byron ones are not, and they are not even the same format as each
  other.

  `--byron-signing-key <FILEPATH>` is read with `LB.readFile` and handed straight to
  `deserialiseFromRawBytes (AsSigningKey AsByronKey)` — no JSON, no envelope, no hex. The file
  content **is** CBOR: a byte string wrapping the 128-byte `XPrv`
  (`encCBORXPrv a = encCBOR $ CC.unXPrv a`, decoded by `CC.xprv`).

  `--byron-delegation-certificate <FILEPATH>` is **canonical JSON**, decoded with
  `canonicalDecodePretty`, with exactly four fields: `omega` (an `Int54` bare number — see CFG-32
  for why this one is a number and most Byron genesis values are strings), `issuerPk`,
  `delegatePk`, and `cert`.

  The two flags are a pair. Supplying only the certificate fails with
  `SigningKeyFilepathNotSpecified`; only the key fails with
  `DelegationCertificateFilepathNotSpecified`. With both present, consensus then checks that
  `delegateVK cert` equals the signing key's verification key
  (`NodeSigningKeyDoesNotMatchDelegationCertificate`) and that the certificate's issuer is a
  genesis key (`DelegationCertificateNotFromGenesisKey`).
- **Naive-implementation trap**: writing one credential loader for the whole node and pointing it
  at every `--*-key` flag. A reimplementation that expects a TextEnvelope for
  `--byron-signing-key` rejects every Byron-era block-producer setup, including the ones
  `cardano-cli` produces, because there is no envelope to find — and one that expects ordinary
  `aeson` JSON for the delegation certificate mis-parses `omega` and the base64/hex field
  conventions that canonical JSON imposes.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Protocol/Byron.hs:138-155`
  ```haskell
  case (byronCertFile, byronKeyFile) of
    (Nothing, Nothing) -> pure Nothing
    (Just _, Nothing) -> left SigningKeyFilepathNotSpecified
    (Nothing, Just _) -> left DelegationCertificateFilepathNotSpecified
    (Just delegCertFile, Just signingKeyFile) -> do
         signingKeyFileBytes <- liftIO $ LB.readFile signingKeyFile
         delegCertFileBytes <- liftIO $ LB.readFile delegCertFile
         ByronSigningKey signingKey <- ...
                         $ deserialiseFromRawBytes (AsSigningKey AsByronKey) $ LB.toStrict signingKeyFileBytes
         delegCert  <- ...
                         $ canonicalDecodePretty delegCertFileBytes
  ```
  the raw-bytes decoder,
  `cardano-api-10.19.1.0/src/Cardano/Api/Byron/Internal/Key.hs:141-147`
  ```haskell
  instance SerialiseAsRawBytes (SigningKey ByronKey) where
    serialiseToRawBytes (ByronSigningKey sk) = toStrictByteString $ toCBOR sk
    deserialiseFromRawBytes (AsSigningKey AsByronKey) bs =
      ... ByronSigningKey . snd <$> CBOR.deserialiseFromBytes fromCBOR (LB.fromStrict bs)
  ```
  the `XPrv` CBOR shape,
  `cardano-ledger/eras/byron/crypto/src/Cardano/Crypto/Signing/SigningKey.hs:61-65, 79-83`
  ```haskell
  encCBORXPrv a = encCBOR $ CC.unXPrv a
  decCBORXPrv = toCborError . CC.xprv =<< decCBOR @ByteString
  ...
  instance EncCBOR SigningKey where
    encCBOR (SigningKey a) = encCBORXPrv a
  ```
  the certificate's canonical-JSON field list,
  `cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Delegation/Certificate.hs:247-263`
  ```haskell
  instance MonadError SchemaError m => FromJSON m Certificate where
    fromJSON obj =
      unsafeCertificate
        <$> (fromIntegral @Int54 <$> fromJSField obj "omega")
        <*> fromJSField obj "issuerPk"
        <*> fromJSField obj "delegatePk"
        <*> fromJSField obj "cert"
  ```
  and the consensus-side cross-checks,
  `ouroboros-consensus/ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Node.hs:87-117`.
- **Consequence if wrong**: a Byron-era block producer cannot be configured at all — the node
  starts and the reimplementation does not, or vice versa. Because the pairing check is on the
  consensus side, a reimplementation that skips it will happily forge with a signing key that the
  delegation certificate does not delegate to, producing blocks every real node rejects.
- **Test vector**: `--byron-delegation-certificate <cert>` with no `--byron-signing-key` → startup
  error `SigningKeyFilepathNotSpecified`; the reverse pairing → `DelegationCertificateFilepathNotSpecified`.
  A `--byron-signing-key` file whose bytes are a TextEnvelope JSON object rather than raw CBOR →
  `SigningKeyDeserialiseFailure <path>`. A well-formed key paired with a certificate whose
  `delegatePk` is a different key → `NodeSigningKeyDoesNotMatchDelegationCertificate` from
  consensus, not from the node's own loader.
- **Existing golden data**: NONE (the `cardano-bean/devnet` fixtures are Shelley-onward only; a
  Byron `XPrv` + delegation-certificate pair would have to be produced with `cardano-cli byron`)

### CFG-56: `--bulk-credentials-file` is a JSON array of `[opcert, vrf, kes]` envelope triples, performs no KES/opcert cross-check, and is capped at one entry on mainnet
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the triple order is `[opcert, vrf, kes]` and the single-entry cap applies only on `Mainnet`; the reference performs no KES/opcert cross-check on this path, and adding one rejects multi-pool testnet setups it runs.
- **Applies to**: all current node versions
- **Behaviour**: `--bulk-credentials-file <FILEPATH>` is an alternative to the three single-key
  flags, and its contents are a JSON **array of 3-element arrays**, each element itself a full
  `TextEnvelope` object. The order inside each triple is `[operational certificate, VRF signing
  key, KES signing key]` — note that this is *not* the order of the CLI flags, and not
  alphabetical.

  Three behaviours a reimplementation is likely to get wrong:
  - **Error locations are synthetic.** A malformed envelope at index `i` is reported against the
    path `<file>.<i>cert`, `<file>.<i>vrf` or `<file>.<i>kes` — a filename that does not exist on
    disk, assembled as `fp <> "." <> show ix <> ty`.
  - **No KES/opcert cross-check.** The file path builds `PraosCredentialsUnsound opCert kesKey`
    directly, without the `verificationKeyHash` comparison that `opCertKesKeyCheck` performs for
    single-file credentials (CFG-47). A bulk file pairing a KES key with someone else's
    operational certificate is accepted at startup.
  - **Mainnet allows exactly one.** If the Shelley genesis says `networkId: Mainnet` and more than
    one credential set survives, `protocolInfoCardano` aborts with the bare `error` string
    `Multiple Shelley-based credentials not allowed for mainnet` — an `ErrorCall`, exit 1
    (CFG-51). On any other network the list may be any length.

  The bulk list is concatenated with, not replaced by, the single-key credentials:
  `readLeaderCredentials = (<>) <$> readLeaderCredentialsSingleton pfp <*> readLeaderCredentialsBulk pfp`.
  Supplying an *incomplete* set of single-key flags alongside a bulk file therefore still fails
  with `OCertNotSpecified` / `VRFKeyNotSpecified` / `KESKeyNotSpecified`, whose messages name the
  missing flag (e.g. `To create blocks, the --shelley-vrf-key must also be specified`).
- **Naive-implementation trap**: (a) guessing the triple order from the flag order
  (`opcert`/`kes`/`vrf`) — the file is `opcert`/`vrf`/`kes`, and swapping the last two yields a
  KES key parsed as a VRF envelope and a type-mismatch error that points at a filename the
  operator cannot find; (b) applying CFG-47's KES/opcert hash check to the bulk path "for
  consistency", which rejects multi-pool testnet setups the real node runs; (c) enforcing the
  single-credential rule on every network instead of only on `Mainnet`.
- **Evidence**: the flag, `cardano-node/cardano-node/src/Cardano/Node/Parsers.hs:378-386`; the
  reader, `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:240-273`
  ```haskell
  readLeaderCredentialsBulk ProtocolFilepaths { shelleyBulkCredsFile = mfp } =
    mapM parseShelleyCredentials =<< readBulkFile mfp
   where
     parseShelleyCredentials ShelleyCredentials { scCert, scVrf, scKes } = do
       OperationalCertificate opCert vkey <- parseEnvelope scCert
       KesSigningKey kesKey <- parseEnvelope scKes
       let credentialsSource = PraosCredentialsUnsound opCert kesKey
       vrfSKey <- parseEnvelope scVrf
       pure $ mkPraosLeaderCredentials credentialsSource vkey vrfSKey
  ...
       mkCredentials ix (teCert, teVrf, teKes) =
        let loc ty = fp <> "." <> show ix <> ty
        in ShelleyCredentials (teCert, loc "cert")
                              (teVrf,  loc "vrf")
                              (teKes,  loc "kes")
  ```
  the concatenation at `Shelley.hs:168-169` and the missing-flag errors at `:207-212` (texts at
  `:376-378`), and the mainnet guard,
  `ouroboros-consensus/ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:617-620`
  ```haskell
  protocolInfoCardano (SomeHasFS hasFS) paramsCardano
    | SL.Mainnet <- SL.sgNetworkId genesisShelley
    , length credssShelleyBased > 1 =
        error "Multiple Shelley-based credentials not allowed for mainnet"
  ```
- **Consequence if wrong**: a multi-pool testnet cannot be started (order or cross-check wrong), or
  a node forges with a KES key its operational certificate does not authorise (cross-check added
  where the reference has none is the safe direction; omitting the mainnet guard is not).
- **Test vector**: a bulk file `[[<opcert envelope>, <vrf.skey envelope>, <kes.skey envelope>]]`
  built from `cardano-bean/devnet/data/delegate-keys/delegate1` → accepted. The same triple with
  the last two elements swapped → `TextEnvelope type error:  Expected: VrfSigningKey_PraosVRF
  Actual: KesSigningKey_ed25519_kes_2^6`, reported against the path `<file>.0vrf`. A triple mixing
  `delegate1`'s `kes.skey` with `delegate2`'s `opcert.cert` → **accepted** (no cross-check), where
  the same mismatch via `--shelley-kes-key`/`--shelley-operational-certificate` gives
  `MismatchedKesKey` (CFG-47). Two triples with a mainnet Shelley genesis → `Multiple
  Shelley-based credentials not allowed for mainnet`, exit 1; the same two triples with a testnet
  genesis → accepted.
- **Existing golden data**: `cardano-bean/devnet/data/delegate-keys/delegate{1,2}/{opcert.cert,vrf.skey,kes.skey}`
  (the envelopes to assemble a bulk file from, and the cross-pairing negative case)

### CFG-57: The node reads exactly three envelope files — `opcert.cert`, `kes.skey`, `vrf.skey`; it never reads a `.vkey`, and the envelope `type` string is `<Prefix>_<algorithm name>`
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — the node opens exactly three files and takes the cold key from the operational certificate, so demanding a `.vkey` refuses a directory the reference starts from.
- **Applies to**: all current node/cardano-cli versions
- **Behaviour**: for Shelley-onward block production the node opens the operational certificate,
  the KES signing key and the VRF signing key — and nothing else. The cold verification key it
  needs comes out of the operational certificate's own payload (the outer element of CFG-42), not
  from `key.vkey`/`cold.vkey`; the KES verification key comes out of the certificate too. No
  `.vkey` file is ever read by cardano-node. (`PoolKeys.java` in cardano-bean derives or
  cross-checks them; that is the reimplementation's choice, not the reference's requirement.)

  The envelope itself requires all three keys — `type`, `description`, `cborHex` — with `cborHex`
  base16-decoded; a missing key is an aeson `key "…" not found`, and bad hex fails in
  `Base16.decode`. A wrong `type` gives
  `TextEnvelope type error:  Expected: <expected> Actual: <actual>` (note the doubled space, from
  concatenating `"TextEnvelope type error: "` with `" Expected: "`).

  The `type` strings in CFG-41 are not magic constants — they are built as
  `<Prefix>_<algorithm name>`, where the algorithm name comes from the crypto class:
  - `ed25519` — `algorithmNameDSIGN` for `Ed25519DSIGN`.
  - `ed25519_kes_2^6` — `SingleKES` gives `<dsign name>_kes_2^0`, and each of the six `SumKES`
    levels applies `mungeName`, which increments the exponent in place. The depth is therefore a
    *derived* suffix, and a `Sum7KES` key would read `ed25519_kes_2^7`.
  - `PraosVRF` — `algorithmNameVRF`, prefixed `VrfVerificationKey_`/`VrfSigningKey_`.

  Payload sizes, read from the devnet fixtures: verification keys are `5820` + 32 B; the VRF
  signing key is `5840` + 64 B (seed ‖ public key); the KES signing key is `590260` + 608 B; the
  operational certificate is `82 84 …` (CFG-42); the counter is `82 <n> 5820 …` (CFG-43).
- **Naive-implementation trap**: (a) requiring the `.vkey` files to be present next to the signing
  keys, or reading the cold key from `cold.vkey` rather than from the operational certificate —
  the real node starts with only three files in the directory; (b) hard-coding the KES depth
  suffix rather than deriving it, which silently breaks the day a different `SumKES` depth is
  deployed; (c) reproducing the type-error message with a single space after the colon.
- **Evidence**: the three reads,
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Shelley.hs:183-204` (`readFileTextEnvelope`
  on `vrfFile`, then `opCertKesKeyCheck` on the KES file and the cert file); the envelope decoder,
  `cardano-api-10.19.1.0/src/Cardano/Api/Serialise/TextEnvelope/Internal.hs:109-117`
  ```haskell
  instance FromJSON TextEnvelope where
    parseJSON = withObject "TextEnvelope" $ \v ->
      TextEnvelope
        <$> (v .: "type")
        <*> (v .: "description")
        <*> (parseJSONBase16 =<< v .: "cborHex")
  ```
  the type-mismatch message at `Internal.hs:140-145` and the check that raises it at `:166-168`;
  the algorithm names,
  `cardano-base/cardano-crypto-class/src/Cardano/Crypto/DSIGN/Ed25519.hs:181`
  (`algorithmNameDSIGN _ = "ed25519"`),
  `cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/Single.hs:88`
  (`algorithmNameKES _ = algorithmNameDSIGN (Proxy :: Proxy d) ++ "_kes_2^0"`),
  `cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/Sum.hs:166`
  (`algorithmNameKES _ = mungeName (algorithmNameKES (Proxy :: Proxy d))`) with
  `cardano-base/cardano-crypto-class/src/Cardano/Crypto/KES/Class.hs:609-615`
  ```haskell
  mungeName basename
    | (name, '^' : nstr) <- span (/= '^') basename
    , [(n, "")] <- reads nstr =
        name ++ '^' : show (n + 1 :: Word)
    | otherwise =
        basename ++ "_2^1"
  ```
  and `cardano-api-10.19.1.0/src/Cardano/Api/Key/Internal/Praos.hs:247`, `:253`
  (`"VrfVerificationKey_" <> … algorithmNameVRF`, `"VrfSigningKey_" <> …`). Payload sizes read
  from `cardano-bean/devnet/data/delegate-keys/delegate1/*` directly. (cardano-api citations are
  against `10.19.1.0` from the cabal cache; the node pins `^>=11.6` and the envelope strings are
  stable, but the line numbers are for that version.)
- **Consequence if wrong**: a block producer that will not start because it demands files the
  reference never opens, or one that reads the cold key from a file that disagrees with the
  operational certificate and then forges under the wrong pool identity.
- **Test vector**: a directory containing only `opcert.cert`, `kes.skey` and `vrf.skey` from
  `cardano-bean/devnet/data/delegate-keys/delegate1` (the four `.vkey` files and `opcert.counter`
  deleted) → the node starts and forges. `vrf.skey` with its `type` edited to
  `"VrfSigningKey_praosvrf"` → `TextEnvelope type error:  Expected: VrfSigningKey_PraosVRF
  Actual: VrfSigningKey_praosvrf`. `kes.skey` with the `description` key removed →
  `key "description" not found`. `kes.skey` with `"type": "KesSigningKey_ed25519"` (depth suffix
  dropped) → type error against `KesSigningKey_ed25519_kes_2^6`.
- **Existing golden data**: `cardano-bean/devnet/data/delegate-keys/delegate1/{opcert.cert,kes.skey,vrf.skey}`,
  `cardano-bean/keys/pools/BEAN10/{cold.vkey,cold.skey,opcert.counter}`

---

## Tracing / metrics contract findings

### CFG-48: EKG/Forwarder metric names are exposed under the fixed prefix `"cardano.node.metrics."`
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — metric names are diagnostics: the `cardano.node.metrics.` prefix costs drop-in dashboard compatibility and nothing else.
- **Applies to**: all current node versions (new tracing system)
- **Behaviour**: `tcMetricsPrefix = Just "cardano.node.metrics."` in the built-in default trace
  config; every bare metric name registered by a tracer (e.g. `"txsInMempool"`,
  `"operationalCertificateStartKESPeriod"`) is exposed under this dotted prefix to EKG/forwarding
  consumers. This matches the legacy tracing system's naming, per an explicit code comment,
  specifically to avoid breaking existing Grafana dashboards/alerts.

  This dotted name is the **EKG/forwarder** surface only. The Prometheus exposition (CFG-50) does
  not serve it verbatim: `prepareName` rewrites `.` to `_` and drops every character outside
  `[A-Za-z0-9_]`, and — unless the backend is configured `nosuffix` — appends a type suffix. The
  shipped mainnet config uses `PrometheusSimple suffix …`, so the same metric appears on the
  Prometheus endpoint as `cardano_node_metrics_txsInMempool_int`. Two different names for one
  metric, depending on which surface a dashboard scrapes.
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
  `cardano-node/configuration/cardano/mainnet-config.yaml:123-125`. The Prometheus rewriting is
  `trace-dispatcher/src/Cardano/Logging/Prometheus/Exposition.hs` (`prepareName` plus the
  suffix/`nosuffix` switch) at cardano-node rev `0d697f14`; the node pins trace-dispatcher
  `^>=2.13.0`, so that citation is **UNVERIFIED at the exact pin**.
- **Consequence if wrong**: monitoring/dashboard interop breaks for a reimplementation using a
  different metric-name prefix convention.
- **Test vector**: with default config, the mempool size metric reaches EKG and the forwarder as
  `cardano.node.metrics.txsInMempool` — not `txsInMempool`, and not `cardano_node_txsInMempool`.
  The *same* metric on the shipped `PrometheusSimple suffix` endpoint is
  `cardano_node_metrics_txsInMempool_int`. A conformance check must say which surface it means.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:123-125`

### CFG-49: KES-expiry metric names and severity thresholds — Info above 7 periods remaining, Warning at 2–7, Alert at ≤1
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — the metric names and the two-tier severity split are diagnostics; matching them buys operator alerting parity, not correctness.
- **Applies to**: all current node versions
- **Behaviour**: four EKG integer metrics are published every time `HotKey.KESInfo` is traced:
  `operationalCertificateStartKESPeriod`, `operationalCertificateExpiryKESPeriod`,
  `currentKESPeriod`, `remainingKESPeriods` (all under the `cardano.node.metrics.` prefix,
  CFG-48). The accompanying trace message's severity is computed from
  `kesPeriodsUntilExpiry = max 0 (expiryPeriod - currentPeriod)`: `Info` if `> 7`, `Alert` if `<=
  1`, `Warning` otherwise (i.e. `2..7` inclusive) — and the message *kind* itself switches from
  `"KESInfo"` to `"ExpiryLogMessage"` at the same `> 7` boundary.

  The machine-readable JSON has two of its labels **swapped against the values they carry**:
  `"endPeriod" .= currKesPeriod'` and `"evolution" .= endKesPeriod`. So the field named
  `endPeriod` holds the *current* period and the field named `evolution` holds the *expiry*
  period. Both branches of the `forMachine` case do it, so it is not a one-off. This is not a
  documentation slip that a reimplementation may quietly fix — the log contract is the emitted
  JSON, and a consumer parsing real cardano-node output expects the swap.
- **Naive-implementation trap**: using a single threshold (e.g. "warn below 7") instead of the
  real two-tier `Warning`/`Alert` split; getting the boundary comparisons' inclusivity wrong
  (`<= 1` for Alert, not `< 1`); or emitting `endPeriod`/`evolution` with the values their names
  imply, which produces a log a real dashboard reads backwards.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Tracing/Tracers/KESInfo.hs:60-163`
  (the swapped labels appear twice, at `:71-72` in the `KESInfo` branch and `:79-80` in the
  `ExpiryLogMessage` branch; the namespace leaf is `Namespace [] ["StateInfo"]` at `:126`,
  rendered `Forge.StateInfo` once the forge tracer's prefix is applied)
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
- **Test vector**: `KESInfo{start = 0, evolution = 55, end = 62}` (mainnet
  `maxKESEvolutions = 62`) → `remainingKESPeriods = 7`, severity `Warning` (not `Info`, since the
  check is strictly `> 7`), and the emitted object is
  `{"kind":"ExpiryLogMessage","keyExpiresIn":7,"startPeriod":0,"endPeriod":55,"evolution":62}` —
  note `endPeriod` carrying 55 and `evolution` carrying 62. `evolution = 61` →
  `remainingKESPeriods = 1`, severity `Alert`.
- **Existing golden data**: NONE (needs a synthetic `HotKey.KESInfo` fixture)

### CFG-50: `cardano-node` can expose Prometheus metrics *directly* on its own port (`PrometheusSimple`) without any external `cardano-tracer` process
- **Severity**: INTEROP
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — whether Bean serves Prometheus itself or only forwards to a collector is local operational plumbing, though the shipped default listens on 12798 out of the box.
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
  The metric *names* on this endpoint are not the dotted EKG names: the exposition applies
  `prepareName` and, in `suffix` mode, a type suffix — see CFG-48. The endpoint is served by
  `trace-dispatcher/src/Cardano/Logging/Prometheus/Exposition.hs` (cardano-node rev `0d697f14`;
  the node pins trace-dispatcher `^>=2.13.0`, so the citation is **UNVERIFIED at the exact pin**).
  The HTTP path `/metrics` used in the vector below could **not** be located in that module and is
  likewise unverified — a conformance harness should discover the path rather than assume it.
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
- **Verified**: CONFIRMED by review 2026-09-03
- **Deviation**: MAY-HARDEN — exit codes are an operator-facing contract rather than an acceptance rule; differentiated codes break supervisor policy, not the chain.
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

## Configuration behaviours added from the review's gap analysis

### CFG-52: `ChainSyncIdleTimeout: 0` disables the chain-sync idle timeout entirely — it does not mean "time out immediately"
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — `0` disables the timeout rather than setting it to zero, so honouring the number literally disconnects every chain-sync peer the moment it goes idle.
- **Applies to**: all current node versions
- **Behaviour**: `ChainSyncIdleTimeout` is parsed as an optional `DiffTime` and turned into a
  three-way value at startup:
  - key absent → `NoTimeoutOverride` → the diffusion-layer default,
    `Cardano.Network.Diffusion.Configuration.defaultChainSyncIdleTimeout` (3373 seconds). Note
    this constant lives in **cardano-diffusion**, not in consensus, contrary to how the appendix
    used to describe it.
  - `0` → `ChainSyncNoIdleTimeout` — the timeout is switched **off**. An idle chain-sync peer is
    never disconnected on this account.
  - any other value `t` → `ChainSyncIdleTimeout t`.

  The `0` case is a sentinel, not a duration. Nothing in the config file or its comments says so;
  it is visible only in the `case` at the wiring site.
- **Naive-implementation trap**: treating the number as a plain duration and honouring `0`
  literally. A reimplementation that does so disconnects every chain-sync peer the instant it goes
  idle, which on a quiet network is every peer — a self-inflicted partition that looks like a
  networking fault rather than a config misreading.
- **Evidence**: `cardano-node/cardano-node/src/Cardano/Node/Run.hs:513-517`
  ```haskell
  customizeChainSyncTimeout :: ChainSyncIdleTimeout
  customizeChainSyncTimeout = case ncChainSyncIdleTimeout nc of
    NoTimeoutOverride -> Configuration.defaultChainSyncIdleTimeout
    TimeoutOverride t | t == 0    -> ChainSyncNoIdleTimeout
                      | otherwise -> ChainSyncIdleTimeout t
  ```
  used at `Run.hs:501` (`srnChainSyncIdleTimeout = customizeChainSyncTimeout`), with
  `Configuration` imported from `Cardano.Network.Diffusion.Configuration` at `Run.hs:88`. The
  config side is `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:398`
  (`pncChainSyncIdleTimeout <- Last <$> v .:? "ChainSyncIdleTimeout"`), `:759` (`mempty` default)
  and `:883-887`
  ```haskell
  ncChainSyncIdleTimeout <-
    Right
    $ maybe NoTimeoutOverride TimeoutOverride
    $ getLast
    $ pncChainSyncIdleTimeout pnc
  ```
- **Consequence if wrong**: an operator who sets `ChainSyncIdleTimeout: 0` to disable the timeout
  — the documented-by-code meaning — gets the opposite behaviour from a reimplementation, and the
  node cannot hold a chain-sync peer long enough to sync.
- **Test vector**: key absent → 3373 s. `{"ChainSyncIdleTimeout": 0}` → `ChainSyncNoIdleTimeout`,
  no idle disconnection ever. `{"ChainSyncIdleTimeout": 120}` → `ChainSyncIdleTimeout 120`.
- **Existing golden data**: NONE (no shipped config sets the key)

### CFG-53: `Test*HardForkAtVersion` keys are parsed but never reach a hard-fork trigger — only `Test*HardForkAtEpoch` does
- **Severity**: VALIDITY
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MUST-INHERIT — inverted: the `…AtVersion` keys are parsed and then ignored, so wiring them to a trigger forks a testnet chain the reference never forks.
- **Applies to**: all current node versions
- **Behaviour**: for each of Shelley, Allegra, Mary, Alonzo, Babbage, Conway and Dijkstra the
  config parser reads a pair of keys, `Test<Era>HardForkAtEpoch` and `Test<Era>HardForkAtVersion`.
  Only the first half is wired to anything. `mkSomeConsensusProtocolCardano` destructures
  `NodeHardForkProtocolConfiguration` and binds **only** the seven `…AtEpoch` fields; every
  `cardanoHardForkTriggers` entry is `npcTest<Era>HardForkAtEpoch & maybe
  CardanoTriggerHardForkAtDefaultVersion CardanoTriggerHardForkAtEpoch`. No `…AtVersion` value
  appears anywhere in that function.

  The `…AtVersion` fields have exactly one consumer in the source, `npcTestStartingEra`, which
  uses them (alongside the `…AtEpoch` fields) to pick which era's rules decode the Alonzo genesis
  — and grepping the cardano-node repository finds **no caller of `npcTestStartingEra`** either:
  its export and its definition are its only occurrences. As of `a38eac60b`, therefore, setting a
  `Test*HardForkAtVersion` key has no observable effect at all.
- **Naive-implementation trap**: reading the key names as a symmetric pair and wiring
  `…AtVersion` to a "trigger the hard fork when the protocol major version reaches N" rule. That
  is a plausible and even useful semantics — it is simply not what the reference does, so a
  testnet configured with `…AtVersion` forks on the reimplementation and does not fork on
  cardano-node. That is a chain split on a testnet, produced by a config key the real node
  silently ignores.
- **Evidence**: the parse sites,
  `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:670-690` (both halves of each
  pair are read); the destructuring that takes only the epochs,
  `cardano-node/cardano-node/src/Cardano/Node/Protocol/Cardano.hs:101-108`
  ```haskell
   npcTestShelleyHardForkAtEpoch,
   npcTestAllegraHardForkAtEpoch,
   npcTestMaryHardForkAtEpoch,
   npcTestAlonzoHardForkAtEpoch,
   npcTestBabbageHardForkAtEpoch,
   npcTestConwayHardForkAtEpoch,
   npcTestDijkstraHardForkAtEpoch,
   npcExperimentalHardForksEnabled
  ```
  and the triggers built from them alone, `Protocol/Cardano.hs:204-260`
  ```haskell
  , Consensus.cardanoHardForkTriggers =
    Consensus.CardanoHardForkTriggers' {
      triggerHardForkShelley =
        npcTestShelleyHardForkAtEpoch & maybe
           Consensus.CardanoTriggerHardForkAtDefaultVersion
           Consensus.CardanoTriggerHardForkAtEpoch
    , triggerHardForkAllegra = ...
  ```
  and the sole (itself uncalled) consumer,
  `cardano-node/cardano-node/src/Cardano/Node/Types.hs:399-427`.
- **Consequence if wrong**: divergent era transitions on any testnet whose config sets
  `…AtVersion` — the two implementations enter the new era at different points, which is a hard
  fork of the test chain. On mainnet the keys are absent and nothing happens.
- **Test vector**: `{"TestShelleyHardForkAtVersion": 1}` with no `TestShelleyHardForkAtEpoch` →
  the Byron→Shelley trigger is `CardanoTriggerHardForkAtDefaultVersion`, exactly as if neither key
  were present. `{"TestShelleyHardForkAtEpoch": 0}` → `CardanoTriggerHardForkAtEpoch (EpochNo 0)`.
  Setting both → the epoch wins and the version is ignored.
- **Existing golden data**: `cardano-node/configuration/cardano/testnet-template-config.json`
  (a template that carries the `Test*HardFork*` shape)

### CFG-54: `MempoolCapacityBytesOverride` is rounded **up to a whole number of max-block-size units**, minimum one — the mempool never holds exactly the byte count configured
- **Severity**: INTEROP
- **Verified**: NEW 2026-09-03, added from review gap analysis
- **Deviation**: MAY-HARDEN — mempool capacity is a local admission bound (MEM-05); rounding the override up to whole block units changes only how much Bean is willing to hold, never what a block contains.
- **Applies to**: all current node versions
- **Behaviour**: the config value (CFG-13) is not used as a byte capacity. Consensus converts it
  to a **block count**: `ceiling(override / maxBlockBodySize)`, clamped to at least `1`, and then
  the actual capacity is that many whole `blockCapacityTxMeasure` units. With no override the
  block count is `2` — that is where the familiar "two blocks' worth" default comes from.

  So for a chain whose current `maxBlockBodySize` is `B`, an override of `N` bytes yields a
  capacity of `max 1 (ceiling(N/B)) × B` bytes, never `N`. With `B = 65536` (the value the mainnet
  Shelley genesis ships, `mainnet-shelley-genesis.json` `protocolParams.maxBlockBodySize`) an
  override of `1000000` gives `ceiling(1000000/65536) = 16` blocks = 1,048,576 bytes. An override
  of `1` byte gives one whole block, not one byte. And because the arithmetic is `Word32`, an
  override close to `maxBound` wraps: the code detects the overflow (`x + oneBlockBytes < x`) and
  rounds **down** instead, `x div oneBlockBytes`. `B` is the *live* protocol parameter, so the
  same config value yields a different capacity after any block-size update proposal.

  The unit is `TxMeasure`, not bytes alone — on eras with multi-dimensional block capacity, every
  dimension is multiplied by the same block count, so a byte-oriented override also scales the
  script-execution-unit capacity.
- **Naive-implementation trap**: implementing the override as a literal byte budget and admitting
  transactions until that many bytes are held. The reimplementation then accepts a different set
  of transactions into its mempool than the reference under the same config — visible to clients
  as spurious `MempoolFull` rejections (or the absence of expected ones) and, for a block producer,
  as a different transaction set offered to the forge.
- **Evidence**: the config side,
  `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:475-487` (CFG-13); the
  conversion,
  `ouroboros-consensus/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Capacity.hs:56-79`
  ```haskell
  computeMempoolCapacity cfg st override = capacity
   where
    oneBlock = blockCapacityTxMeasure cfg st
    ByteSize32 oneBlockBytes = txMeasureByteSize oneBlock

    blockCount = case override of
      NoMempoolCapacityBytesOverride -> 2
      MempoolCapacityBytesOverride (ByteSize32 x) ->
        -- This calculation is happening at Word32. If it was to overflow, it
        -- will round down instead.
        max 1 $
          if x + oneBlockBytes < x
            then x `div` oneBlockBytes
            else (x + oneBlockBytes - 1) `div` oneBlockBytes

    SemigroupViaMeasure capacity =
      stimes blockCount (SemigroupViaMeasure oneBlock)
  ```
  with `ByteSize32` a `Word32`
  (`ouroboros-consensus/…/Ouroboros/Consensus/Ledger/SupportsMempool.hs:468`).
- **Consequence if wrong**: mempool admission diverges from the reference under any explicit
  override — a client that submits a transaction the real node accepts gets `MempoolFull` from the
  reimplementation, or the reverse.
- **Test vector**: with `maxBlockBodySize = 65536`: `{"MempoolCapacityBytesOverride": 1000000}` →
  capacity is `16 × oneBlock`, i.e. 1,048,576 bytes, **not** 1,000,000.
  `{"MempoolCapacityBytesOverride": 65536}` → exactly `1 × oneBlock`.
  `{"MempoolCapacityBytesOverride": 65537}` → `2 × oneBlock`, i.e. the capacity more than doubles
  for one extra configured byte. `{"MempoolCapacityBytesOverride": 1}` → `1 × oneBlock` (the
  `max 1` floor), not a one-byte mempool. `{"MempoolCapacityBytesOverride": "NoOverride"}` →
  `2 × oneBlock`, the same as omitting the key.
- **Existing golden data**: `cardano-node/configuration/cardano/mainnet-config.yaml:265-277`
  (the commented documentation of the field, which describes it purely in bytes and does not
  mention the rounding)

---

## Appendix: config field reference

Source: `FromJSON PartialNodeConfiguration` in
`cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs:322-473`, defaults in
`defaultPartialNodeConfiguration` (`:726-796`) and role-dependent overrides in
`makeNodeConfiguration` (`:804-999`), cross-referenced with `ouroboros-network`'s
`Diffusion/Configuration.hs` for concrete default numbers. "Required" = parse fails if absent and
no default fills it in.

Two facts govern the whole table and are easy to miss:

**The file may be YAML or JSON.** It is read with `Data.Yaml.decodeFileThrow` (`POM.hs:71` for
the import, `:1017` for the call), so every shipped `.json` config is simply the JSON subset of
YAML. Consequences: YAML 1.1 scalar rules apply, so `PeerSharing: yes` is the boolean `true`, and
`MinNodeVersion: 11.1.0` is a string only because it contains two dots (`11.1` would be the number
11.1). Parse failures surface as `AesonException "Error in $: …"`, which is why every error string
quoted in this catalogue is shown with an `Error in $:` prefix.

**Relative paths resolve against the file that names them, not the working directory.** After
decoding, `parseNodeConfigurationFP` rewrites every path in the config with
`adjustFilePaths (takeDirectory fp </>)` (`POM.hs:1018-1019`), so `ByronGenesisFile:
mainnet-byron-genesis.json` means "next to the config file". The topology reader does the same
against the *topology* file's own directory (`TopologyP2P.hs:102-103`), which matters for
`peerSnapshotFile`. A reimplementation that resolves either against `getcwd` finds the files only
when the node happens to be started from the right directory.

**Merge order** is `defaultPartialNodeConfiguration <> configYamlPc <> partialConf`
(`Run.hs:217`) — built-in defaults, then the config file, then the CLI. Because `Last` keeps the
rightmost `Just`, any field carrying a `Last (Just …)` default in `POM.hs:726-796` can never be
`Nothing` by the time `makeNodeConfiguration` runs, which makes the corresponding `"Missing …"`
error branch unreachable from the config-file path (see CFG-07 and CFG-16 for two such branches).

| JSON field | Type | Default when omitted | file:line |
|---|---|---|---|
| `Protocol` | string enum (`"Cardano"` only; any other value is a parse failure, CFG-01) | `CardanoProtocol` | POM.hs:348, Protocol/Types.hs:36-40 |
| `SocketPath` | string (path) | — (CLI/env alternative exists) | POM.hs:328 |
| `DatabasePath` | string (path) **or** object `{"ImmutableDbPath": …, "VolatileDbPath": …}` → `MultipleDbPaths`; anything else fails `NodeDatabasePaths must be an object or a string` | `OnePathForAllDbs "mainnet/db/"` | POM.hs:329, 730; Orphans.hs:35-43 |
| `DiffusionMode` | `"InitiatorOnly"` \| `"InitiatorAndResponder"`; else `Parsing NodeDiffusionMode failed: can be either 'InitiatorOnly' or 'InitiatorAndResponder'` | `InitiatorAndResponderDiffusionMode` | POM.hs:330-331, 732; Types.hs:157-165 |
| `ExperimentalProtocolsEnabled` (was `TestEnableDevelopmentNetworkProtocols`) | bool; old key present without the new one is a parse failure (CFG-07) | `False` | POM.hs:332-341, 733 |
| `MaxConcurrencyBulkSync` | int (`Word`) | unset (`Nothing`) | POM.hs:344, Types.hs:117-125 |
| `MaxConcurrencyDeadline` | int (`Word`) | unset (`Nothing`) | POM.hs:345, Types.hs:117-125 |
| `ByronGenesisFile` / `GenesisFile` | string (path) | **required** (one of the two; both present is an error whose text lacks a space, CFG-02) | POM.hs:585-595 |
| `ByronGenesisHash` | hex string, exactly 64 hex chars (`Hash Blake2b_256`) | unset (no hash check, CFG-33) | POM.hs:596, Types.hs:205-206 |
| `RequiresNetworkMagic` | `"RequiresMagic"` \| `"RequiresNoMagic"`, **plus the legacy aliases** `"NMMustBeJust"` (= Magic) and `"NMMustBeNothing"` (= NoMagic) | `RequiresNoMagic` | POM.hs:598-599; ProtocolMagic.hs:136-144 |
| `PBftSignatureThreshold` | double | unset | POM.hs:600 |
| `LastKnownBlockVersion-Major` | int (Word16) | **required** | POM.hs:601 |
| `LastKnownBlockVersion-Minor` | int (Word16) | **required** | POM.hs:602 |
| `LastKnownBlockVersion-Alt` | int (Word8) or `null` | **required to be present** — `.:` fails on a missing key; only an explicit `null` yields `0` (CFG-06) | POM.hs:603 |
| `MaxKnownMajorProtocolVersion` | int | *unparsed — no effect* (CFG-18) | n/a |
| `MinNodeVersion` | string | *unparsed — no effect* (CFG-18) | n/a |
| `ApplicationName` | string | *unparsed — no effect*, same class as CFG-18 | n/a (present at testnet-template-config.json:3) |
| `ApplicationVersion` | int | *unparsed — no effect*, same class as CFG-18 | n/a (present at testnet-template-config.json:4) |
| `EnableP2P` | bool | *unparsed — no effect*; the literal string survives only inside a topology parse-error hint (CFG-35) | n/a (TopologyP2P.hs:120) |
| `ShelleyGenesisFile` / `GenesisFile` | string (path) | **required** (one of the two) | POM.hs:615-625 |
| `ShelleyGenesisHash` | hex string | unset (no hash check) | POM.hs:626 |
| `AlonzoGenesisFile` | string (path) | **required** | POM.hs:634 |
| `AlonzoGenesisHash` | hex string | unset | POM.hs:635 |
| `ConwayGenesisFile` | string (path) | **required** (CFG-09) | POM.hs:642 |
| `ConwayGenesisHash` | hex string | unset | POM.hs:643 |
| `DijkstraGenesisFile` | string (path) | required only if `ExperimentalHardForksEnabled` (CFG-08) | POM.hs:650 |
| `DijkstraGenesisHash` | hex string | unset | POM.hs:651 |
| `ExperimentalHardForksEnabled` (was `TestEnableDevelopmentHardForkEras`) | bool; old key alone is a parse failure, same rule as CFG-07 | `False` | POM.hs:659-668 |
| `TestShelleyHardForkAtEpoch` | int | unset | POM.hs:670 |
| `TestShelleyHardForkAtVersion` | int | unset; **never reaches a hard-fork trigger** (CFG-53) | POM.hs:671 |
| `TestAllegraHardForkAtEpoch`/`Version` | int | unset; `Version` inert (CFG-53) | POM.hs:673-674 |
| `TestMaryHardForkAtEpoch`/`Version` | int | unset; `Version` inert (CFG-53) | POM.hs:676-677 |
| `TestAlonzoHardForkAtEpoch`/`Version` | int | unset; `Version` inert (CFG-53) | POM.hs:679-680 |
| `TestBabbageHardForkAtEpoch`/`Version` | int | unset; `Version` inert (CFG-53) | POM.hs:682-683 |
| `TestConwayHardForkAtEpoch`/`Version` | int | unset; `Version` inert (CFG-53) | POM.hs:685-686 |
| `TestDijkstraHardForkAtEpoch`/`Version` | int | unset; only read if `ExperimentalHardForksEnabled`; `Version` inert (CFG-53) | POM.hs:688-690 |
| `CheckpointsFile` | string (path) | unset (no checkpoints) | POM.hs:718 |
| `CheckpointsFileHash` | hex string (blake2b-256 of the raw file bytes; mismatch → `CheckpointsHashMismatch`) | unset | POM.hs:719, Protocol/Checkpoints.hs:64-71 |
| `MempoolCapacityBytesOverride` | int (`Word32`) \| `"NoOverride"` | unset → 2 blocks. **The override is rounded up to whole blocks, minimum 1** — the capacity is never the literal byte count (CFG-54) | POM.hs:475-487; Mempool/Capacity.hs:56-79 |
| `SnapshotInterval` (top-level, deprecated) | int (slots); `≤ 0` → `Non-positive SnapshotInterval: Just 0` | fallback under `LedgerDB`/`LedgerDB.Snapshots`; ignored when `Snapshots: "Mithril"`; presence logs a `MovedTopLevelOption` Warning at startup | POM.hs:494-497, 522-523; Run.hs:548-553 |
| `NumOfDiskSnapshots` (top-level, deprecated) | int | as above (fallback + `MovedTopLevelOption` Warning) | POM.hs:498, 522-523 |
| `LedgerDB.QueryBatchSize` | int | `DefaultQueryBatchSize` | POM.hs:544 |
| `LedgerDB.Backend` | `"V2InMemory"` \| `"V2LSM"` | `"V2InMemory"` | POM.hs:545-552 |
| `LedgerDB.LSMDatabasePath`/`LSMExportPath` | string (path), only read when `Backend: V2LSM` | unset | POM.hs:549-550 |
| `LedgerDB.Snapshots` | `"Mithril"` \| object; any other name → `Unknown named ledger snapshot policy: X. Expected "Mithril" or an object with snapshot options.` | flat/legacy fields (CFG-11) | POM.hs:565-581 |
| `LedgerDB.Snapshots.SnapshotInterval` | int (slots) | `40 × securityParam` (dynamic, CFG-11) | Snapshots.hs:639-676 |
| `LedgerDB.Snapshots.NumOfDiskSnapshots` | int | `2` | Snapshots.hs:675 |
| `LedgerDB.Snapshots.SlotOffset` | int (slots) | `0` | Snapshots.hs:671 |
| `LedgerDB.Snapshots.RateLimit` | integer seconds only — goes through `secondsToDiffTime :: Integer -> DiffTime`, so a fractional value is a parse error | `600` (10 min) | Snapshots.hs:672, POM.hs:525 |
| `LedgerDB.Snapshots.MinDelay`/`MaxDelay` | integer seconds. Setting **only one is silently ignored** (the pair falls back to the default range) — it is not an error. `MinDelay > MaxDelay` **is** an error: `Invalid ledger snapshot delay range, MinDelay > MaxDelay: 700 > 600` | `300`/`600` | POM.hs:526-535 |
| `ProtocolIdleTimeout` | seconds (DiffTime) | `5` — *value UNVERIFIED at the pinned version; the constant is not in the fetched `Configuration.hs`* | POM.hs:751; wiring at :368 |
| `TimeWaitTimeout` | seconds (DiffTime) | `60` — *value UNVERIFIED at the pinned version, as above* | POM.hs:753; wiring at :369 |
| `EgressPollInterval` | seconds (DiffTime) | `0` (`defaultEgressPollInterval`) | POM.hs:755 |
| `ChainSyncIdleTimeout` | seconds. **`0` is a sentinel meaning "no idle timeout at all"**, not "time out immediately" (CFG-52) | `NoTimeoutOverride` → `defaultChainSyncIdleTimeout` = `3373`s, defined in **cardano-diffusion** (`Cardano.Network.Diffusion.Configuration`), not consensus | POM.hs:398, 759, 883-887; Run.hs:88, 513-517 |
| `MempoolTimeoutSoft` | seconds (`DiffTime` — a JSON **number** only; a string fails at parse time) | `1.0` (all-or-nothing with the other two, CFG-14) | POM.hs:889-897 |
| `MempoolTimeoutHard` | seconds (DiffTime) | `1.5` | POM.hs:889-897 |
| `MempoolTimeoutCapacity` | seconds (DiffTime) | `5.0` | POM.hs:889-897 |
| `AcceptedConnectionsLimit` | object `{hardLimit,softLimit,delay}` — all three keys required by the instance | hard `512`/soft `384`/delay `5`s | POM.hs:757, DiffConfig:76-81 |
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
| `ConsensusMode` | `"GenesisMode"` \| `"PraosMode"` — the **constructor names**, via a generic `FromJSON`. `"Genesis"`/`"Praos"` are parse failures (CFG-16) | `PraosMode` | POM.hs:396, 785; ConsensusMode.hs:15-29 |
| `PeerSharing` | bool (bare, not enum string) | role-dependent (CFG-15) | POM.hs:405, 899-905 |
| `LowLevelGenesisOptions` | object (`GenesisConfigFlags`); sub-keys `EnableCSJ`, `EnableLoEAndGDD`, `EnableLoP` (each default `true`), `BlockFetchGracePeriod`, `BucketCapacity`, `BucketRate`, `CSJJumpSize`, `GDDRateLimit` (each unset) | **never required** — `defaultGenesisConfigFlags` survives the merge, so `"Missing GenesisConfigFlags"` is unreachable (CFG-16). Ignored entirely in `PraosMode` | POM.hs:408, 789, 907-913; Orphans.hs:48-58; Node/Genesis.hs:88-99 |
| `ResponderCoreAffinityPolicy` / `ForkPolicy` (deprecated alias; **the deprecated key wins** when both are set, CFG-20) | `"NoResponderCoreAffinity"` \| `"ResponderCoreAffinity"` | `NoResponderCoreAffinity` | POM.hs:216, 410-413, 791 |
| `EnableRpc` | bool | `False` — supplied by `makeRpcConfig`, not by the parser. *Verified against `cardano-rpc-11.0.0.0`; the node pins `^>=11.2`, so UNVERIFIED at the exact pin* | POM.hs:417, 950; cardano-rpc `Cardano/Rpc/Server/Config.hs:73` |
| `RpcSocketPath` | string (path) | `rpc.sock` in the **node socket's own directory** — not unset. Enabling RPC without a node socket is a hard error: `Configuration error: gRPC endpoint was enabled but node socket file was not specified…`. *Same version caveat as `EnableRpc`* | POM.hs:418, 950; cardano-rpc `Config.hs:76-79, 88-91` |
| `TxSubmissionLogicVersion` | `"TxSubmissionLogicV1"` \| `"TxSubmissionLogicV2"`; else `Invalid JSON for TxSubmissionLogicVersion` | `TxSubmissionLogicV1` (CFG-21) | POM.hs:421, 794 |
| `TxSubmissionInitDelay` | seconds (number). `null` also yields the default; `NoTxSubmissionInitDelay` is unreachable from the config file | `TxSubmissionInitDelay 60` — `defaultTxSubmissionInitDelay` in **ouroboros-network** (`Ouroboros/Network/TxSubmission/Inbound/V2/Types.hs`), not consensus | POM.hs:422-425, 795 |
| `StartAsNonProducingNode` | bool. Only suppresses `setBlockForging`; the role-based defaults for `PeerSharing` and the peer targets still key off `hasProtocolFile`, so a node with credentials still gets block-producer defaults | `False` | POM.hs:325, 738; Run.hs:397-398 |
| `TraceOptionMetricsPrefix` | string | `"cardano.node.metrics."` (CFG-48) | DefaultTraceConfig.hs:14 |
| `TraceOptionResourceFrequency` | int (ms) | trace-dispatcher default | mainnet-config.yaml:132 |
| `TraceOptionForwarder` | object | trace-dispatcher default | mainnet-config.yaml:145-148 |
| `TraceOptionNodeName` / `TraceOptionLedgerMetricsFrequency` | string / int | trace-dispatcher defaults | trace-dispatcher `ConfigurationParser.hs` |
| `TraceOptions` | object (per-namespace tracer config). At trace-dispatcher rev `0d697f14` this key is **required**, and a non-empty value **replaces** `defaultCardanoConfig`'s option map wholesale rather than merging per namespace. *UNVERIFIED at the pinned `^>=2.13.0`* | `defaultCardanoConfig` (DefaultTraceConfig.hs) | DefaultTraceConfig.hs:12-68 |

Note: `TraceOption*`/`TraceOptions` are **not** parsed by `PartialNodeConfiguration`'s
`FromJSON` instance at all — they are parsed independently, from the same YAML/JSON file, by
`Cardano.Logging`'s own `TraceConfig` decoder (outside this repo's scope). Aeson tolerates the
same file being decoded twice by two different partial records, each ignoring keys it doesn't
recognize, which is how these two independently-defined config surfaces coexist in one file.
