# Review of catalogue 14: node configuration, genesis, topology, key material

Reviewer scope: every finding `CFG-01`..`CFG-51` (50 findings) and the config-field appendix in
`conformance/catalogue/14-node-config-genesis.md`, verified by reading source.

Ground truth used (read-only):

- `cardano-node` at `a38eac60b` (`11.1.0-34-ga38eac60b`), especially
  `cardano-node/src/Cardano/Node/Configuration/POM.hs`, `Types.hs`, `Protocol/*.hs`,
  `Configuration/TopologyP2P.hs`, `Run.hs`, `Handlers/*.hs`, `Tracing/*.hs`, `Orphans.hs`,
  `Parsers.hs`, `Protocol/Checkpoints.hs`, and `configuration/cardano/*`.
- `ouroboros-consensus` at `0ce94ef2`, `cardano-ledger` at `a8202cd7`.
- `ouroboros-network`/`cardano-diffusion` at the catalogue's own cited commit `ee101c8b`,
  fetched from GitHub (no local checkout; the node pins `ouroboros-network ^>=1.2`,
  `cardano-diffusion ^>=1.1.1`). A local `ouroboros-network-0.22.4.0` tarball was used as a
  second witness for values that have not changed.
- `cardano-api-10.19.1.0` (cabal cache; node pins `^>=11.6`, envelope strings are stable),
  `aeson-2.2.3.0` (cabal cache), `cardano-prelude` (local checkout), `cardano-base` (local).
- `trace-dispatcher` at cardano-node rev `0d697f14` (CHaP 2.11.1; node pins `^>=2.13.0`) and
  `cardano-rpc` at cardano-api `master` (node pins `^>=11.2`) — both flagged UNVERIFIABLE at
  the exact pin where it matters.

Path prefixes below: `POM.hs` = `cardano-node/cardano-node/src/Cardano/Node/Configuration/POM.hs`;
other `cardano-node` module paths are relative to `cardano-node/cardano-node/src/Cardano/Node/`.

---

## Verdict summary

| Bucket | Count | IDs |
|---|---|---|
| CONFIRMED | 36 | CFG-04, 05, 08, 09, 10, 11, 12, 13, 14, 15, 17, 18, 21, 23, 24, 26, 27, 28, 29, 30, 33, 34, 35, 36, 37, 39, 40, 41, 42, 43, 44, 47, 48, 49, 50, 51 |
| CORRECTED | 9 | CFG-01, 02, 06, 07, 20, 22, 31, 32, 38 |
| REFUTED | 2 | CFG-16, CFG-25 |
| UNVERIFIABLE | 0 whole findings (sub-claims listed below) | — |
| DUPLICATE | 3 | CFG-19 (of CFG-35), CFG-45 (of catalogue 09), CFG-46 (of catalogue 07) |
| **Total** | **50** | |

UNVERIFIABLE sub-claims (finding otherwise judged on the rest of its content):

- Line numbers into `ouroboros-network`/`cardano-diffusion` files (CFG-15, 17, 36, 37, 38, 39, 40).
  Content was verified at commit `ee101c8b`; the fetch does not carry line numbers.
- `defaultProtocolIdleTimeout = 5` and `defaultTimeWaitTimeout = 60` (appendix): defined outside
  the fetched `Ouroboros/Network/Diffusion/Configuration.hs`; not found in the local 0.22.4.0 copy.
- `well-typed/canonical-json` line numbers `93-101,120-122` (CFG-32): content confirmed, lines not.
- CFG-19 "Applies to: node ≥ 10.6" and CFG-37 "Applies to: node ≥ 1.35.x": no ChangeLog entry
  supports either; `cardano-node/ChangeLog.md` shows P2P-by-default at 10.2 and `PeerSharing` at
  8.0.0 only. Bootstrap peers post-date 1.35.x.
- CFG-50 Prometheus HTTP path `/metrics`: not in the fetched `Prometheus/Exposition.hs`.
- trace-dispatcher `ConfigRepresentation` keys and cardano-rpc defaults at the exact pinned versions.

---

## Appendix verification

Re-derived from `POM.hs:322-473` (parser), `:726-796` (defaults), `:804-999`
(`makeNodeConfiguration`), `Run.hs:212-217` (merge order), `Orphans.hs`, `Types.hs`, and the
pinned network sources. Merge order is `defaultPartialNodeConfiguration <> configYamlPc <> partialConf`
(`Run.hs:217`), so any field with a `Last (Just …)` default in `POM.hs:726-796` can never produce a
`"Missing …"` error from `makeNodeConfiguration` via the file path.

Legend: OK = row correct; **WRONG** = type or default is wrong; *IMPRECISE* = correct but missing a
behaviour-changing detail.

| JSON field | Catalogue says | Verdict | Actual (with `file:line`) |
|---|---|---|---|
| `Protocol` | enum `"Cardano"`, default `CardanoProtocol` | OK | `POM.hs:348`; any other string fails: `Parsing of Protocol failed. "X" is not a valid protocol` (`Protocol/Types.hs:37-41`) |
| `SocketPath` | string | OK | `POM.hs:328, 428` |
| `DatabasePath` | string (path), default `"mainnet/db/"` | **WRONG type** | string **or** object `{"ImmutableDbPath": …, "VolatileDbPath": …}` → `MultipleDbPaths`; anything else: `NodeDatabasePaths must be an object or a string` (`Orphans.hs:35-43`). Default `OnePathForAllDbs "mainnet/db/"` (`POM.hs:730`) OK |
| `DiffusionMode` | enum, default `InitiatorAndResponder` | OK | `Types.hs:157-165`, `POM.hs:330-331, 732`; error text `Parsing NodeDiffusionMode failed: can be either 'InitiatorOnly' or 'InitiatorAndResponder'` |
| `ExperimentalProtocolsEnabled` | bool, default `False` | OK | `POM.hs:332-341, 733`; **but** `TestEnableDevelopmentNetworkProtocols` present with the new key absent is a parse failure (see CFG-07) |
| `MaxConcurrencyBulkSync` / `MaxConcurrencyDeadline` | int, unset | OK | `Word` (`Types.hs:117-125`), `POM.hs:344-345` |
| `ByronGenesisFile` / `GenesisFile` | required (one of two) | OK | `POM.hs:585-595`; both present is an error (exact text lacks a space, see CFG-02) |
| `ByronGenesisHash` | hex string | OK | `Types.hs:205-206` newtype over `Hash Blake2b_256`; must be exactly 64 hex chars or the config fails to parse |
| `RequiresNetworkMagic` | `"RequiresMagic"` \| `"RequiresNoMagic"`, default `RequiresNoMagic` | *IMPRECISE type* | Also accepts legacy `"NMMustBeNothing"` (= NoMagic) and `"NMMustBeJust"` (= Magic): `cardano-ledger/eras/byron/crypto/src/Cardano/Crypto/ProtocolMagic.hs:136-144`. Default OK (`POM.hs:598-599`) |
| `PBftSignatureThreshold` | double, unset | OK | `Maybe Double` (`Types.hs:258`), `POM.hs:600` |
| `LastKnownBlockVersion-Major` / `-Minor` | required, Word16 | OK | `POM.hs:601-602`, `Types.hs:267-268` |
| `LastKnownBlockVersion-Alt` | Word8, default `0` | **WRONG default** | `v .: "LastKnownBlockVersion-Alt" .!= 0` (`POM.hs:603`) uses `.:`, which fails on a **missing** key (`aeson-2.2.3.0 src/Data/Aeson/Types/FromJSON.hs:916-918`: `fail $ "key " ++ show key ++ " not found"`). The key must be present; only an explicit `null` yields `0`. Both shipped configs set it (`mainnet-config.json:11`, `testnet-template-config.json:11`) |
| `MaxKnownMajorProtocolVersion`, `MinNodeVersion`, `EnableP2P` | unparsed | OK | grep of `src/Cardano/Node` finds no reader; `EnableP2P` only in an error string (`TopologyP2P.hs:120`) |
| `ShelleyGenesisFile` / `GenesisFile`, `ShelleyGenesisHash` | as Byron | OK | `POM.hs:615-626` |
| `AlonzoGenesisFile`/`Hash`, `ConwayGenesisFile`/`Hash` | file required | OK | `POM.hs:633-647` |
| `DijkstraGenesisFile`/`Hash` | required only if `ExperimentalHardForksEnabled` | OK | `POM.hs:359, 649-655` |
| `ExperimentalHardForksEnabled` | bool, default `False` | OK | `POM.hs:659-668` (default applied inside the parser; old key `TestEnableDevelopmentHardForkEras` alone → parse failure, same pattern as CFG-07) |
| `Test{Shelley..Conway}HardForkAtEpoch`/`AtVersion` | int, unset | *IMPRECISE* | Parsed (`POM.hs:670-686`) but **only `AtEpoch` feeds the hard-fork triggers** (`Protocol/Cardano.hs:101-108, 204-260`); `AtVersion` is used solely by `npcTestStartingEra` (`Types.hs:399-427`) to pick the Alonzo-genesis decoding era |
| `TestDijkstraHardForkAtEpoch`/`AtVersion` | only read if flag | OK | `POM.hs:688-690` |
| `CheckpointsFile` / `CheckpointsFileHash` | unset | OK | `POM.hs:717-723`; hash = blake2b-256 of raw bytes, `CheckpointsHashMismatch` (`Protocol/Checkpoints.hs:64-71`) |
| `MempoolCapacityBytesOverride` | int \| `"NoOverride"`, unset → 2-block default | *IMPRECISE* | `POM.hs:475-487`; `ByteSize32` is `Word32` (`ouroboros-consensus/…/Ledger/SupportsMempool.hs:468`). Consensus rounds an override **up to a whole number of max-block-size units, minimum 1** (`…/Mempool/Capacity.hs:68-76`), so the capacity is not the literal byte count |
| `SnapshotInterval` / `NumOfDiskSnapshots` (top-level, deprecated) | see `LedgerDB.Snapshots` | *IMPRECISE* | Used as **fallback** under `LedgerDB`/`LedgerDB.Snapshots` (`POM.hs:522-523`); ignored when `Snapshots: "Mithril"`; each present key is reported at startup as a `MovedTopLevelOption` Warning (`Run.hs:548-553`, `Tracing/Tracers/Startup.hs:296-299, 387`). `SnapshotInterval ≤ 0` → `Non-positive SnapshotInterval: Just 0` (`POM.hs:494-497`) |
| `LedgerDB.QueryBatchSize` | default `DefaultQueryBatchSize` | OK | `POM.hs:544` |
| `LedgerDB.Backend` | `"V2InMemory"` \| `"V2LSM"`, default `"V2InMemory"` | OK | `POM.hs:545-552` |
| `LedgerDB.LSMDatabasePath` / `LSMExportPath` | unset | OK | `POM.hs:549-550`, only read when `Backend: V2LSM` |
| `LedgerDB.Snapshots` | `"Mithril"` \| object | OK | `POM.hs:565-581`; unknown name → `Unknown named ledger snapshot policy: X. Expected "Mithril" or an object with snapshot options.` |
| `LedgerDB.Snapshots.SnapshotInterval` | `40 × k` dynamic | OK | `Snapshots.hs:639-642, 670` |
| `LedgerDB.Snapshots.NumOfDiskSnapshots` / `SlotOffset` / `RateLimit` | `2` / `0` / `600` | OK | `Snapshots.hs:671-675`; `RateLimit` goes through `secondsToDiffTime :: Integer -> DiffTime` (`POM.hs:525`) so a fractional value is a parse error |
| `LedgerDB.Snapshots.MinDelay` / `MaxDelay` | `300`/`600` "(must set both or neither)" | **WRONG semantics** | Setting only one is **silently ignored** (falls to the default range, `POM.hs:526-535` `_ -> pure …`); it is not an error. `MinDelay > MaxDelay` **is** an error: `Invalid ledger snapshot delay range, MinDelay > MaxDelay: 700 > 600` (`:533-534`). Integer seconds only |
| `ProtocolIdleTimeout` / `TimeWaitTimeout` | `5` / `60` | UNVERIFIABLE values | Wiring OK (`POM.hs:368-369, 751-753`); constants not in the fetched module |
| `EgressPollInterval` | `0` | OK | `POM.hs:755`; pinned `defaultEgressPollInterval = 0` |
| `ChainSyncIdleTimeout` | `NoTimeoutOverride` → "consensus default 3373s" | *IMPRECISE* | `3373` is `Cardano.Network.Diffusion.Configuration.defaultChainSyncIdleTimeout` in **cardano-diffusion**, not consensus (`Run.hs:88, 513-517`). **`ChainSyncIdleTimeout: 0` disables the idle timeout entirely** (`ChainSyncNoIdleTimeout`, `Run.hs:516`) — not documented anywhere in the catalogue |
| `MempoolTimeoutSoft` / `Hard` / `Capacity` | `1` / `1.5` / `5`, all-or-nothing | OK | `POM.hs:889-897`; type `DiffTime` = JSON number only (`aeson FromJSON.hs:2252-2253`), strings fail at parse time |
| `AcceptedConnectionsLimit` | `{hardLimit,softLimit,delay}` 512/384/5 | OK | pinned `defaultAcceptedConnectionsLimit`; all three keys required by the instance |
| `TargetNumberOf*` (7) | 100/60, 100/150, 30, 20, 15, 10, 5 | OK | `POM.hs:817-839`; pinned `defaultDeadlineTargets` |
| `SyncTargetNumberOf*` (7) | 0, 150, 10, 5, 100, 40, 30 | OK | `POM.hs:774-780`; pinned `defaultSyncTargets` |
| `MinBigLedgerPeersForTrustedState` | `5` | OK | `POM.hs:783`; pinned `defaultNumberOfBigLedgerPeers = 5` |
| `ConsensusMode` | `"Genesis"` \| `"Praos"`, default `PraosMode` | **WRONG type** | `ConsensusMode` derives `FromJSON` generically (`cardano-diffusion/api/lib/Cardano/Network/ConsensusMode.hs`: `deriving (Eq, Show, Generic, FromJSON)`), so the accepted strings are the constructor names **`"GenesisMode"` / `"PraosMode"`**. Shipped configs use `"PraosMode"` (`mainnet-config.json:8`, `mainnet-config.yaml:69`, `testnet-template-config.json:6`). Default OK (`POM.hs:785`) |
| `PeerSharing` | bool, role-dependent | OK | `POM.hs:899-905`; pinned `withBool "PeerSharing"` |
| `LowLevelGenesisOptions` | "required only in GenesisMode" | **WRONG default** | Never required. `pncGenesisConfigFlags = Last (Just defaultGenesisConfigFlags)` (`POM.hs:789`) survives the merge, so `"Missing GenesisConfigFlags"` (`:911`) is unreachable from the file path. Sub-keys (`Orphans.hs:48-58`): `EnableCSJ`, `EnableLoEAndGDD`, `EnableLoP` (default `true`), `BlockFetchGracePeriod`, `BucketCapacity`, `BucketRate`, `CSJJumpSize`, `GDDRateLimit` (unset). Defaults in `ouroboros-consensus-diffusion/…/Node/Genesis.hs:88-99` |
| `ResponderCoreAffinityPolicy` / `ForkPolicy` | enum, default `NoResponderCoreAffinity` | OK | generic `FromJSON` (`POM.hs:216`), `:410-413, 791` |
| `EnableRpc` / `RpcSocketPath` | unset | **WRONG default** (UNVERIFIABLE at pin) | `makeRpcConfig` (cardano-api `master` `cardano-rpc/src/Cardano/Rpc/Server/Config.hs`): `isEnabled` defaults to `False`; the RPC socket defaults to `rpc.sock` in the node socket's directory. Not verified at `cardano-rpc ^>=11.2` |
| `TxSubmissionLogicVersion` | `V1` \| `V2`, default V1 | OK | `POM.hs:421, 794`; pinned strings `"TxSubmissionLogicV1"`/`"TxSubmissionLogicV2"`, else `Invalid JSON for TxSubmissionLogicVersion` |
| `TxSubmissionInitDelay` | "consensus default" | **WRONG default source/value** | `defaultTxSubmissionInitDelay = TxSubmissionInitDelay 60` (seconds) in **ouroboros-network** `…/TxSubmission/Inbound/V2/Types.hs` (pinned). Parsed as `Last DiffTime` (`POM.hs:422-425`): `null` → default; `NoTxSubmissionInitDelay` is unreachable from the config file |
| `StartAsNonProducingNode` | bool, `False` | OK | `POM.hs:325, 738`; note it only skips `setBlockForging` (`Run.hs:397-398`) — role-based defaults still key off `hasProtocolFile` |
| `TraceOptionMetricsPrefix` | `"cardano.node.metrics."` | OK | `Tracing/DefaultTraceConfig.hs:14`, merged via `<|>` |
| `TraceOptionResourceFrequency` / `TraceOptionForwarder` / `TraceOptions` | trace-dispatcher defaults | *IMPRECISE* | At trace-dispatcher rev `0d697f14`: `TraceOptions` is **required** (`obj .: "TraceOptions"`); a non-empty file `TraceOptions` **replaces** `defaultCardanoConfig`'s option map wholesale (no per-namespace merge); `TraceOptionNodeName` and `TraceOptionLedgerMetricsFrequency` are also read. UNVERIFIABLE at 2.13.0 |
| (missing rows) `ApplicationName`, `ApplicationVersion` | — | GAP | present in `testnet-template-config.json:3-4`, unparsed like CFG-18's keys |

Rows outright wrong (type or default): 5 — `LastKnownBlockVersion-Alt`, `ConsensusMode`,
`LowLevelGenesisOptions`, `DatabasePath`, `TxSubmissionInitDelay`. Materially imprecise: 4 —
`RequiresNetworkMagic`, `MinDelay/MaxDelay`, `ChainSyncIdleTimeout`, `EnableRpc/RpcSocketPath`
(plus the `TraceOptions`, top-level snapshot keys and `MempoolCapacityBytesOverride` notes).

Two general appendix facts that are missing and load-bearing:

- The config file is read with `Data.Yaml.decodeFileThrow` (`POM.hs:71, 1017`), so JSON and YAML
  are both accepted and YAML 1.1 scalar rules apply (`PeerSharing: yes` is `true`; `MinNodeVersion:
  11.1.0` is a string only because it has two dots). Errors surface as
  `AesonException "Error in $: …"`.
- Relative paths in the config file are resolved relative to the config file's directory
  (`POM.hs:1018-1019`); relative paths in the topology file relative to the topology file
  (`TopologyP2P.hs:102-103`).

---

## Corrections

### CFG-01
- Claim (test vector): `{"Protocol": "Byron", ...}` → "cardano-node still requires all of
  `ByronGenesisFile`/… and builds the full Cardano HFC block type".
- Truth: `FromJSON Protocol` accepts only `"Cardano"` (`Protocol/Types.hs:37-41`); any other value
  is a parse failure before any genesis key is examined.
- Replacement vector: `{"Protocol": "Byron"}` → parse error
  `Parsing of Protocol failed. "Byron" is not a valid protocol` (wrapped by Data.Yaml as
  `Error in $: …`). `{"Protocol": "Cardano"}` and the key omitted behave identically.

### CFG-02
- Claim: error text `"Specify either ByronGenesisFile or GenesisFile, but not both"`.
- Truth: `"Specify either ByronGenesisFile" ++ "or GenesisFile, but not both"` (`POM.hs:594-595`,
  Shelley `:624-625`) — **no space**: `Specify either ByronGenesisFileor GenesisFile, but not both`
  and `Specify either ShelleyGenesisFileor GenesisFile, but not both`. The missing-both message is
  `Missing required field, either ByronGenesisFile or GenesisFile` (`:592-593`, with the space).
- Replacement: quote the strings exactly as above. The "read twice" claim is confirmed.

### CFG-06
- Claim: "`-Alt` defaults to `0`".
- Truth: `v .: "LastKnownBlockVersion-Alt" .!= 0` (`POM.hs:603`). `.:` is `explicitParseField`,
  which fails when the key is absent (`aeson-2.2.3.0 …/FromJSON.hs:916-918`); `.!=` only replaces
  a parsed `null`. So the key is required to be present; `null` → `0`.
- Replacement text: "`LastKnownBlockVersion-Major`, `-Minor` **and `-Alt`** must all be present;
  `-Alt` may be `null` (→ 0)." Replacement vector: config with `-Alt` omitted → parse failure
  `key "LastKnownBlockVersion-Alt" not found`; with `"LastKnownBlockVersion-Alt": null` → `0`.
- The rest of CFG-06 (`cardanoProtocolVersion` 11/12 by `ExperimentalHardForksEnabled`,
  `Protocol/Cardano.hs:192-194`) is confirmed.

### CFG-07
- Claim (vector): `{"TestEnableDevelopmentNetworkProtocols": true}` alone → old value discarded,
  `pncExperimentalProtocolsEnabled = Last Nothing`, then `makeNodeConfiguration` fails with
  `"Missing ExperimentalProtocolsEnabled"`.
- Truth: with the new key absent, `mOldValue = Just True`, `mValue = Nothing`; `Just True /= Nothing`
  so the parser **fails** with
  `TestEnableDevelopmentNetworkProtocols has been renamed to ExperimentalProtocolsEnabled in the configuration file`
  (`POM.hs:337-339`). Even a `Last Nothing` would be filled by `defaultPartialNodeConfiguration`
  (`POM.hs:733`, `Run.hs:217`), so `"Missing ExperimentalProtocolsEnabled"` (`POM.hs:946-948`) is
  unreachable from the file path.
- Replacement text for "Behaviour": "If the old key is present it must equal the new key's value
  (both present and equal → accepted; old present and new absent → parse failure; both present and
  different → parse failure). The old key never supplies the value."
- Replacement vectors: `{"TestEnableDevelopmentNetworkProtocols": true}` → the rename error;
  `{"ExperimentalProtocolsEnabled": true, "TestEnableDevelopmentNetworkProtocols": true}` → `True`;
  neither key → `False`. Same for `TestEnableDevelopmentHardForkEras` (`POM.hs:662-668`).

### CFG-20
- Claim: prose is self-contradicting ("later one wins … actually the first operand … meaning
  `ForkPolicy` wins").
- Truth: `Last a <> Last b` with `a` = `ResponderCoreAffinityPolicy`, `b` = `ForkPolicy`
  (`POM.hs:410-413`); `Last` keeps the right operand when it is `Just`, so **`ForkPolicy` wins when
  both are present**. Values are the constructor names via generic `FromJSON` (`POM.hs:216`).
- Replacement vector: `{"ResponderCoreAffinityPolicy": "NoResponderCoreAffinity", "ForkPolicy":
  "ResponderCoreAffinity"}` → `ResponderCoreAffinity`.

### CFG-22
- Claim: the check is "known ≥ established ≥ active ≥ 0".
- Truth (`sanePeerSelectionTargets`, `ouroboros-network/lib/Ouroboros/Network/PeerSelection/Governor/Types.hs`
  at `ee101c8b`, also `ouroboros-network-0.22.4.0 …/Governor/Types.hs:292-310`): additionally
  `0 ≤ root ≤ known`, and upper bounds `active ≤ 100`, `established ≤ 1000`, `known ≤ 10000` for
  both the normal and the big-ledger-peer groups. The node's error message (`POM.hs:940-943`) does
  not mention the root or upper-bound inequalities.
- Replacement vectors: `{"TargetNumberOfRootPeers": 200}` (known stays 150) → rejected;
  `{"TargetNumberOfKnownPeers": 20000}` → rejected; `{"TargetNumberOfActivePeers": 101,
  "TargetNumberOfEstablishedPeers": 101}` → rejected (active > 100).

### CFG-31
- Claim (vector): Byron hash `5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940eb`.
- Truth: that string is 63 hex characters. The shipped value is
  `5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb` (`mainnet-config.json:5`,
  `mainnet-config.yaml:9`); re-rendering the file as canonical JSON (sorted keys, no whitespace)
  reproduces it, and the raw-bytes hash is `dbbdaeab…e86b` (does not match) — confirmed by
  `conformance/generators/genesis_hashes.py` and re-run here.
- Claim: `mainnet-config.yaml:6-15` holds "all five `*GenesisHash` values".
- Truth: lines 6-15 hold four genesis hashes (Alonzo, Byron, Conway, Shelley) plus
  `CheckpointsFileHash`; there is no Dijkstra hash in any shipped config.
- Also cross-catalogue duplicate of `HFK-36` (Byron canonical) and `HFK-37` (raw bytes) in
  `08-era-translation-hardfork.md:1196-1267`; keep the vectors there and make CFG-31 a pointer.

### CFG-32
- Claim: the string encoding is "because canonical-json's number type is bounded to ±(2^53-1)",
  evidenced by `Lovelace.hs:114-118`.
- Truth: `Lovelace.hs:114-118` only delegates to the `Word64` instance. The actual rule is in
  cardano-prelude `cardano-prelude/src/Cardano/Prelude/Json/Canonical.hs`: `ToJSON`/`FromJSON` for
  `Word64`, `Integer`, `Natural` go through `JSString`/`parseJSString` (`:78-85`, `:111-118`), while
  `Int32`, `Word16`, `Word32` are `JSNum` (`:69-76`, `:99-109`) and `UTCTime` is `JSNum` seconds
  (`:88-89`, `:120-121`). The Int54 bound (`canonical-json Text/JSON/Canonical/Types.hs`, content
  confirmed) is the motivation, not the mechanism.
- Claim: only `protocolConsts.k` and `scriptVersion` are bare numbers.
- Truth (mainnet-byron-genesis.json): bare numbers are `protocolConsts.k`, `protocolConsts.protocolMagic`,
  `protocolConsts.vssMaxTTL`, `protocolConsts.vssMinTTL`, `blockVersionData.scriptVersion`, and
  `startTime`; every `Word64`/`Integer`/`Natural`-typed value is a string.
- Replacement evidence line: cite `Canonical.hs:78-85,111-118` and keep `Lovelace.hs:114-118` as
  the delegation.

### CFG-38
- Claim (citations): `mainnet-topology.json:15` and `testnet-template-topology-empty-p2p.json:11`.
- Truth: `useLedgerAfterSlot` is at `mainnet-topology.json:27` and
  `testnet-template-topology-empty-p2p.json:15` in the current tree. Semantics confirmed at
  `ee101c8b` (`instance FromJSON UseLedgerPeers`, `networkTopologyFromJSON … .!= DontUseLedgerPeers`).
- Add: the parser uses `floor slot`, so `"useLedgerAfterSlot": 1.7` → `UseLedgerPeers (After (SlotNo 1))`;
  a non-number → `Parsing of slot number failed due to type mismatch. Encountered: …`.

Precision notes on CONFIRMED findings (not re-bucketed):

- CFG-05: the parser also accepts `"NMMustBeNothing"`/`"NMMustBeJust"` (`ProtocolMagic.hs:136-144`).
- CFG-10: the shadowing check only inspects keys directly under `LedgerDB` (`POM.hs:557-560,
  571-575`). A top-level `SnapshotInterval` next to a `LedgerDB.Snapshots` block is not an error;
  it is a fallback (`:522-523`) plus a `MovedTopLevelOption` warning (`Run.hs:548-553`).
- CFG-13: a JSON number that is not a `Word32` (e.g. `-1`, `1.5`, `5000000000`) fails both
  branches and surfaces aeson's `Maybe String` error (`parsing String failed, expected String, but
  encountered Number`), not the custom message.
- CFG-15: `--shelley-kes-agent-socket` (`Parsers.hs:396-402`, `Types.hs:180`) also makes
  `hasProtocolFile` true; `StartAsNonProducingNode: true` does not change the role (`Run.hs:397-398`).
- CFG-24: exact messages are `Value is too precise: …`, `Value is outside of bounds: …`,
  `Value is negative: …`, `Value is too big: …` (`BaseTypes.hs:449-466`); `maxDecimalsWord64 = 19`
  (`:209-210`); `PositiveUnitInterval` min is `1e-19` (`:510, 530-532`) so `0` is out of bounds.
- CFG-26: the exact failure is `Encountered zero while trying to construct a NonZero value`
  (`cardano-ledger/libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes/NonZero.hs:126-129`);
  `-1` fails earlier as a `Word64` range error.
- CFG-27: the Alonzo genesis reads **only** `costModels.PlutusV1` (`Alonzo/Genesis.hs:225`
  `parseCostModels False [PlutusV1]`, `CostModels.hs:151-157`); other language keys are silently
  ignored; a missing `PlutusV1` → `Expected "PlutusV1" cost model to be supplied` (`:235`). In the
  array form `validateCostModel` (plutus `mkEvaluationContext`) runs **before** the count guard
  (`CostModels.hs:188-191`), so a short array fails with a plutus error, not the count message. In
  the map form a missing name gives `Cost model language: PlutusV1\n  Parameter name missing from
  cost model: "<name>"` (`:205-215`) and a 167-key map gives `Number of parameters supplied 167 does
  not match the expected number of 166` (`:194-203`).
- CFG-44: on Windows the check is `GenericPermissionsExist` (`Run.hs:857-868`); the check runs only
  when `--shelley-vrf-key` is given (`Run.hs:192-193`); message texts in `Types.hs:530-541`.
- CFG-47: the bulk-credentials path (`Protocol/Shelley.hs:240-273`) performs no KES/opcert
  cross-check either; partial CLI triples fail with `OCertNotSpecified`/`VRFKeyNotSpecified`/
  `KESKeyNotSpecified` (`:206-212`, texts `:376-382`).
- CFG-48: the Prometheus exposition rewrites the name with `prepareName` (`.`→`_`, non
  `[A-Za-z0-9_]` dropped) and keeps a type suffix unless the backend is configured `nosuffix`
  (`trace-dispatcher/src/Cardano/Logging/Prometheus/Exposition.hs` at `0d697f14`), so the shipped
  `PrometheusSimple suffix …` exposes `cardano_node_metrics_txsInMempool_int`, not the dotted name.
- CFG-49: the machine JSON has its labels swapped relative to the values: `"endPeriod" .= currKesPeriod'`
  and `"evolution" .= endKesPeriod` (`Tracing/Tracers/KESInfo.hs:71-72, 78-79`). A reimplementation
  must reproduce the swap to be log-compatible. Namespace is `Forge.StateInfo` (`:130`).
- CFG-51: `error` calls on the startup path (`Run.hs:215`, `TopologyP2P.hs:149`) are `ErrorCall`
  exceptions and take the same `ExitFailure 1` route.

---

## Refutations

### CFG-16 — `ConsensusMode` strings and `LowLevelGenesisOptions` requirement
Two of the three load-bearing statements are false.

1. "accepts `"Genesis"`/`"Praos"`". `Cardano.Network.ConsensusMode.ConsensusMode` is
   `data ConsensusMode = GenesisMode | PraosMode deriving (Eq, Show, Generic, FromJSON)` at
   `ee101c8b`; a generically derived instance for a nullary sum accepts the constructor names, so
   the only valid strings are `"GenesisMode"` and `"PraosMode"`. Every shipped config writes
   `"ConsensusMode": "PraosMode"` (`mainnet-config.json:8`, `mainnet-config.yaml:69`,
   `testnet-template-config.json:6`). `POM.hs:396` parses the field with that instance, not with
   `NodeConsensusMode` (`Types.hs:134-142`), which is the one that would accept `"Genesis"`/`"Praos"`
   — the catalogue's claim that the two "accept the same literal strings" is exactly backwards.
2. "`LowLevelGenesisOptions` … errors with `"Missing GenesisConfigFlags"` if absent when
   `ncConsensusMode == GenesisMode`". `pncGenesisConfigFlags = Last (Just defaultGenesisConfigFlags)`
   in `defaultPartialNodeConfiguration` (`POM.hs:789`) is merged first (`Run.hs:217`), so the
   `Last` is never `Nothing`; `POM.hs:907-913` yields `Just defaultGenesisConfigFlags`.
3. Confirmed parts: default `PraosMode` (`POM.hs:785`); flags discarded in `PraosMode` (`:908`).

Correct vectors: `{"ConsensusMode": "Genesis"}` → parse failure (`Error in $.ConsensusMode: …`);
`{"ConsensusMode": "GenesisMode"}` with no `LowLevelGenesisOptions` → node starts with
`gcfEnableCSJ = gcfEnableLoEAndGDD = gcfEnableLoP = True`, other flags `Nothing`
(`ouroboros-consensus-diffusion/…/Node/Genesis.hs:88-99`); key omitted → `PraosMode`.

### CFG-25 — the `3k/f` epoch-length check is not executed by a release node
The formula and the "10k/f" message text are confirmed
(`cardano-ledger/eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:684-695, 737-751`), but
the claim that it is "invoked by the node at Shelley-genesis-read time via
`Cardano.Node.Protocol.Shelley.validateGenesis`" is false:

- `Protocol/Shelley.hs:155-159` is only called from `mkSomeConsensusProtocolShelley`
  (`Protocol/Shelley.hs:84`), which has no callers anywhere in the repository (grep). The Cardano
  path `mkSomeConsensusProtocolCardano` (`Protocol/Cardano.hs:112-160`) reads the Shelley genesis
  with `Shelley.readGenesis` and never validates it.
- The only remaining call is `assertWithMsg (validateGenesis genesisShelley)` in
  `protocolInfoCardano` (`ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:624-625`,
  and `…/Shelley/Node/TPraos.hs:205`). `assertWithMsg` is the identity unless compiled with
  `-DENABLE_ASSERTIONS` (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Util/Assert.hs:9-13`),
  which is gated by cabal flag `asserts`, `default: False`
  (`ouroboros-consensus/ouroboros-consensus.cabal:34-37, 67`). cardano-node's nix defines a separate
  `asserted` passthru (`nix/haskell.nix:415-422`, `flake.nix:370-372`); the default build does not
  set the flag.

Consequence: a release node accepts any `epochLength`, `maxKESEvolutions > 64`, and any
`updateQuorum`. Only an asserts-enabled build fails, and then with `error` (ErrorCall), not a
`GenesisValidationError`. Discriminating vector: `k=100`, `f=0.05`, `epochLength: 5000` (< 3k/f =
6000) → release node starts; asserts build dies with `Epoch length is too low. Your epoch length of
EpochSize 5000 does not meet the minimum epoch length of EpochSize 6000 …`.

---

## Severity re-grades

| ID | Current | Correct | Why |
|---|---|---|---|
| CFG-01 | COSMETIC | VALIDITY | Any non-`"Cardano"` value is a hard parse failure (`Protocol/Types.hs:37-41`); config acceptance differs. |
| CFG-06 | INTEROP | VALIDITY | `-Alt` is a required key; a reimplementation that defaults it accepts configs the node rejects. The protocol-version part stays INTEROP. |
| CFG-11 | VALIDITY | COSMETIC | Snapshot cadence does not affect config acceptance or chain validity; it is operational tuning. |
| CFG-16 | VALIDITY | VALIDITY (keep) but rewrite | The string set is the load-bearing acceptance fact; the "required in GenesisMode" part is dropped. |
| CFG-25 | VALIDITY | COSMETIC | Not executed in release builds; documents a message/code mismatch only. |
| CFG-33 | CONSENSUS-CRITICAL | VALIDITY | Opt-in hash verification is an operator-safety property of startup; the hash value itself (nonce seed) is covered by CFG-31/HFK-37. |
| CFG-38 | VALIDITY | INTEROP | No acceptance failure; only peer-discovery behaviour differs. |
| CFG-49 | INTEROP | INTEROP (keep) | Add the swapped-label quirk; it is part of the log contract. |

---

## Duplicates

- **CFG-19 ↔ CFG-35** — both say "P2P is the only topology format, legacy `Producers` files fail,
  `EnableP2P` is dead". Keep **CFG-35** (behavioural, has positive and negative fixtures); fold
  CFG-19's error-string evidence (`TopologyP2P.hs:114-123`) and the 11.1.0 ChangeLog note into it.
- **CFG-31 ↔ HFK-36 / HFK-37** (`08-era-translation-hardfork.md:1196-1267`). Keep the HFK entries
  (vectors already exist in `conformance/vectors/hardfork/HFK-37.json`); reduce CFG-31 to the
  node-side loader citations (`Protocol/Shelley.hs:126-153`, `Protocol/Byron.hs:92-113`,
  `Protocol/Dijkstra.hs:49-53`) and the "checkpoints file uses raw bytes too" note.
- **CFG-45 ↔ 09-praos-vrf-nonces-opcert.md:738-758** (same `CounterOverIncrementedOCERT`
  bounds, with the era-dependent TPraos/Praos split that CFG-45 explicitly leaves out). Keep the
  catalogue-09 entry.
- **CFG-46 ↔ 07-address-crypto-encodings.md:933-954** (same `KESBeforeStartOCERT`/`KESAfterEndOCERT`
  bounds and vector). Keep the catalogue-07 entry.
- **CFG-04 ↔ CFG-09** overlap on "`ConwayGenesisFile` is required"; not a full duplicate (CFG-09's
  dead-code point is distinct). Merge CFG-09 into CFG-04 as a note.

---

## Vector quality

Non-discriminating or wrong vectors, with concrete replacements (JSON in → exact value or error out).

| ID | Problem | Improved vector |
|---|---|---|
| CFG-01 | Vector contradicts the finding | `{"Protocol":"Byron"}` → `Error in $: Parsing of Protocol failed. "Byron" is not a valid protocol` |
| CFG-02 | Error text wrong | `{"ByronGenesisFile":"a","GenesisFile":"b", …}` → `Error in $: Specify either ByronGenesisFileor GenesisFile, but not both` |
| CFG-06 | Wrong default | `{… no "LastKnownBlockVersion-Alt"}` → `Error in $: key "LastKnownBlockVersion-Alt" not found`; `"LastKnownBlockVersion-Alt": null` → `npcByronSupportedProtocolVersionAlt = 0` |
| CFG-07 | Wrong outcome | `{"TestEnableDevelopmentNetworkProtocols": true}` → `Error in $: TestEnableDevelopmentNetworkProtocols has been renamed to ExperimentalProtocolsEnabled in the configuration file` |
| CFG-10 | Only one case | Add `{"LedgerDB":{"Snapshots":"Mithril","SlotOffset":0}}` → `Snapshot options ["SlotOffset"] are set directly under \`LedgerDB\`, but a \`LedgerDB.Snapshots\` block is also present. …`; `{"LedgerDB":{"Snapshots":"Foo"}}` → `Unknown named ledger snapshot policy: Foo. Expected "Mithril" or an object with snapshot options.`; top-level `{"SnapshotInterval":100,"LedgerDB":{"Snapshots":{"SlotOffset":0}}}` → accepted, `sfaInterval = RequestedSnapshotInterval 100`, startup Warning `MovedTopLevelOption "SnapshotInterval"` |
| CFG-12 | Fine; add `V2LSM` | `{"LedgerDB":{"Backend":"V2LSM"}}` → `V2LSM Nothing Nothing` |
| CFG-13 | Misses non-Word32 numbers | `{"MempoolCapacityBytesOverride": -1}` → aeson type error on `Maybe String` (`expected String, but encountered Number`), not the custom message; `4294967296` likewise |
| CFG-14 | Add type failure | `{"MempoolTimeoutSoft":"1"}` → parse failure at `DiffTime` (string), before the all-or-nothing rule |
| CFG-16 | Wrong strings/outcome | `{"ConsensusMode":"Genesis"}` → parse failure; `{"ConsensusMode":"GenesisMode"}` (no `LowLevelGenesisOptions`) → starts, `defaultGenesisConfigFlags` |
| CFG-22 | Misses root/upper bounds | `{"TargetNumberOfRootPeers":200}` → `Invalid peer selection targets. …`; `{"TargetNumberOfKnownPeers":20000}` → same |
| CFG-24 | No decimal-precision case | `{"activeSlotsCoeff": 0.05000000000000000001}` (20 decimals) → `Value is too precise: 5.000000000000000001e-2`; `{"activeSlotsCoeff": 0}` → `Value is outside of bounds: 0 % 1`; `{"activeSlotsCoeff":{"numerator":1,"denominator":0}}` → `Ratio denominator was 0` |
| CFG-25 | Does not discriminate builds | `k=100,f=0.05,epochLength=5000` → release build starts; `+asserts` build: `Epoch length is too low. …` |
| CFG-26 | No exact text | `{"securityParam":0}` → `Error in $.securityParam: Encountered zero while trying to construct a NonZero value` |
| CFG-27 | "same CostModel" is not an observable | Map form with `"blake2b-cpu-arguments-slope"` renamed to `"blake2b_256-cpu-arguments-slope"` (166 keys) → `Cost model language: PlutusV1\n  Parameter name missing from cost model: "blake2b-cpu-arguments-slope"`; 167 keys → `Number of parameters supplied 167 does not match the expected number of 166`; `costModels: {}` → `Expected "PlutusV1" cost model to be supplied` |
| CFG-29 | Fine; add exact error | `plutusV3CostModel` as object → `Error in $.plutusV3CostModel: parsing Array failed, expected Array, but encountered Object` |
| CFG-31 | Hash typo | Byron expected `5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb`; raw-bytes hash of the same file `dbbdaeab0ea4ea58225892d8b1294f178b417f4a9d1ed3bbf629c40d8f74e86b` must be **rejected** with `GenesisHashMismatch` |
| CFG-38 | Add float case | `"useLedgerAfterSlot": 1.7` → `UseLedgerPeers (After (SlotNo 1))` |
| CFG-39 | Misses port wrap/type | `{"address":"relay.example.com","port":"3001"}` (string) → `RelayAccessSRVDomain "relay.example.com."`; `{"address":"relay.example.com","port":70000}` → `RelayAccessDomain "relay.example.com." 4464` (`Int` → `PortNumber` via `fromIntegral`, wraps mod 65536) |
| CFG-44 | Add exact text | mode `0644` → exit 1, stderr contains `VRF private key file at: <path> has "other" file permissions. Please remove all "other" file permissions.`; mode `0640` → stdout `WARNING: VRF private key file at: <path> has "group" file permissions. …` and continues |
| CFG-47 | Add flag/error text | `MismatchedKesKey` renders `The KES key provided at: "<kes>" does not match the KES key specified in the operational certificate at: "<cert>"` (`Protocol/Shelley.hs:373-375`); `--shelley-operational-certificate` alone → `To create blocks, the --shelley-vrf-key must also be specified` |
| CFG-48 | Names the wrong surface | EKG/forwarder name `cardano.node.metrics.txsInMempool`; Prometheus (`suffix` mode) `cardano_node_metrics_txsInMempool_int` |
| CFG-49 | Add JSON quirk | `KESInfo{start=0, evolution=55, end=62}` → `{"kind":"ExpiryLogMessage","keyExpiresIn":7,"startPeriod":0,"endPeriod":55,"evolution":62}`, severity `Warning` |

---

## Missing golden data

All cited local paths exist:
`cardano-bean/devnet/data/delegate-keys/delegate{1,2,3}/{key,kes,vrf}.{vkey,skey}`,
`…/opcert.cert`, `…/opcert.counter`, `cardano-bean/keys/pools/BEAN10/{cold.vkey,cold.skey,opcert.counter,…}`,
`node-app/src/main/java/com/zw3rk/bean/node/forge/PoolKeys.java`,
`conformance/vectors/hardfork/HFK-37.json`, `conformance/generators/genesis_hashes.py`,
`cardano-node/configuration/cardano/*` (all 16 files), `configuration/defaults/byron-mainnet/topology.json`.

Problems:

- `ouroboros-network/…` paths (CFG-15, 16, 17, 36, 37, 38, 39, 40): not present locally; the
  catalogue says so, but every `file:line` into them is unverifiable and should be marked as
  "content verified at `ee101c8b`, lines unverified".
- `mainnet-topology.json:15` → actually `:27`; `testnet-template-topology-empty-p2p.json:11` →
  actually `:15` (CFG-38).
- `mainnet-config.yaml:6-15` "five `*GenesisHash`" → four plus `CheckpointsFileHash` (CFG-31).
- `well-typed/canonical-json:Text/JSON/Canonical/Types.hs:93-101,120-122` — not in any local cache;
  content confirmed from GitHub master, lines not.
- CFG-44, 45, 49: "NONE" is right; note that `cardano-bean/devnet/data/delegate-keys/delegate{1,2}`
  already provide the cross-pairing fixture for CFG-47.

---

## Gaps

### Key-material section (the interrupted area)

The section covers Shelley/Praos envelopes only. Missing, with the code that defines them:

1. **Byron credentials are not TextEnvelopes.** `--byron-signing-key` is read as raw bytes and
   decoded with `deserialiseFromRawBytes (AsSigningKey AsByronKey)` (`Protocol/Byron.hs:144-148`),
   i.e. a CBOR byte string wrapping a 128-byte `XPrv` (`cardano-api …/Byron/Internal/Key.hs:144-146`;
   `cardano-ledger/eras/byron/crypto/src/Cardano/Crypto/Signing/SigningKey.hs:64-65, 82-83`).
   `--byron-delegation-certificate` is **canonical JSON** decoded with `canonicalDecodePretty`
   (`Protocol/Byron.hs:149-151`) with fields `omega` (Int54), `issuerPk`, `delegatePk`, `cert`
   (`cardano-ledger/eras/byron/ledger/impl/src/Cardano/Chain/Delegation/Certificate.hs:257-263`).
   Supplying only one of the pair → `SigningKeyFilepathNotSpecified` /
   `DelegationCertificateFilepathNotSpecified` (`Protocol/Byron.hs:138-141`). Consensus then checks
   `delegateVK cert == toVerification sk` (`NodeSigningKeyDoesNotMatchDelegationCertificate`) and
   that the issuer is a genesis key (`DelegationCertificateNotFromGenesisKey`)
   (`ouroboros-consensus-cardano/src/byron/Ouroboros/Consensus/Byron/Node.hs:87-117`). Risk: a
   reimplementation expecting envelopes rejects every Byron-era BP setup.
2. **Bulk credentials file** (`--bulk-credentials-file`, `Parsers.hs:378-385`): a JSON array of
   3-tuples `[opcert, vrf, kes]` of `TextEnvelope` objects (`Protocol/Shelley.hs:256-273`); errors
   are reported with synthetic paths `<file>.<index>cert|vrf|kes` (`:270-273`); no KES/opcert hash
   cross-check (`:249-254`); on a genesis with `networkId: Mainnet`, more than one credential set
   aborts with `Multiple Shelley-based credentials not allowed for mainnet`
   (`ouroboros-consensus-cardano/…/Cardano/Node.hs:617-620`). Risk: multi-pool testnet setups.
3. **Which envelopes the node actually reads**: only `opcert.cert`, `kes.skey`, `vrf.skey`
   (`Protocol/Shelley.hs:188-202`); no `.vkey` is ever read by the node (PoolKeys.java derives or
   cross-checks them, the node does not). `TextEnvelope` requires all three keys `type`,
   `description`, `cborHex` and base16-decodes `cborHex` (`cardano-api …/TextEnvelope/Internal.hs:109-117`);
   a wrong `type` yields `TextEnvelope type error:  Expected: <exp> Actual: <act>` (`:140-145, 166-168`).
   Envelope strings are built as `<Prefix>_<algorithm name>`: `ed25519` (`cardano-base …/DSIGN/Ed25519.hs:181`),
   `ed25519_kes_2^6` for `Sum6KES` (`…/KES/Sum.hs:97, 166`; `Single.hs:88`), `PraosVRF`
   (`cardano-api …/Key/Internal/Praos.hs:246-253`). Payload sizes seen in the fixtures: vkeys
   `5820`+32 B, VRF skey `5840`+64 B (seed‖pk), KES skey `590260`+608 B, opcert `82 84 …`,
   counter `82 <n> 5820 …`.
4. **OCert group order** is `[vkHot, n, c0, sigma]` by `EncCBORGroup (OCert c)`, `listLen = 4`
   (`cardano-ledger/libs/cardano-protocol/src/Cardano/Protocol/TPraos/OCert.hs:108-117`), wrapped
   as `toCBOR (ocert, vkey)` (`cardano-api …/OperationalCertificate.hs:60-62`); the counter file is
   `toCBOR (counter, vkey)` (`:69-71`). CFG-42/43 state this from bytes only; cite the encoders.
5. **KES agent socket** flag name `--shelley-kes-agent-socket` (`Parsers.hs:396-402`) and the
   `KESSource` type (`Types.hs:171-174`) — CFG-47 refers to "a KES agent socket" without the flag.
6. **Byron genesis-delegate keys in the devnet fixtures** are
   `GenesisDelegateVerificationKey_ed25519` (`delegate1/key.vkey`), i.e. the node is run with a
   genesis-delegate cold key, not a `StakePool*` key; CFG-41 lists both without saying the opcert's
   cold key may be either (`mkPraosLeaderCredentials` coerces the key role, `Protocol/Shelley.hs:280-292`).

### Configuration behaviours not catalogued

7. `ChainSyncIdleTimeout: 0` disables the idle timeout (`Run.hs:513-517`). Risk: a reimplementation
   treating `0` literally disconnects every idle peer immediately.
8. `Test*HardForkAtVersion` keys have no effect on hard-fork triggers (`Protocol/Cardano.hs:101-108,
   204-260` use `AtEpoch` only); only `npcTestStartingEra` consumes them (`Types.hs:389-427`).
   Risk: wiring `AtVersion` to the trigger diverges on testnets.
9. `StartAsNonProducingNode`/`--start-as-non-producing-node` only suppresses `setBlockForging`
   (`Run.hs:397-398`, `:248-252`); `PeerSharing` and peer targets still use the block-producer
   defaults because `hasProtocolFile` is true (`POM.hs:822, 902`).
10. YAML acceptance and relative-path resolution (see appendix): `POM.hs:71, 1017-1019`,
    `TopologyP2P.hs:102-103`.
11. Merge precedence: defaults < config file < CLI (`Run.hs:217`); every `Last (Just …)` default in
    `POM.hs:726-796` makes the corresponding `"Missing …"` branch in `makeNodeConfiguration` dead.
12. Checkpoints file: `{"checkpoints":[{"blockNo":N,"hash":"<64 hex>"}]}`, duplicate `blockNo` →
    `Duplicate checkpoints for block numbers [...]`, bad hex/size errors (`Protocol/Checkpoints.hs:81-110`);
    hash over raw bytes (`:64-71`). Shipped `mainnet-checkpoints.json` hash reproduces
    (`3e6dee5b…31ade`).
13. Peer snapshot file: `peerSnapshotFile` in the topology is decoded as `LedgerPeerSnapshot`
    (`TopologyP2P.hs:153-164`) and rejected when older than `useLedgerAfterSlot`
    (`LedgerPeerSnapshotTooOld`, `Startup.hs:153-157`); several Warning/Info traces about
    BP-vs-relay recommendations (`TopologyP2P.hs:66-100`).
14. Mempool override rounding to whole blocks (`Capacity.hs:68-76`).
15. `ApplicationName`/`ApplicationVersion` unparsed (`testnet-template-config.json:3-4`), same
    class as CFG-18.
16. Trace config: `TraceOptions` required and option map replaced wholesale
    (`trace-dispatcher/src/Cardano/Logging/ConfigurationParser.hs` at `0d697f14`,
    `readConfigurationWithDefault`/`mergeWithDefault`); read by `Tracing/API.hs:74-76`. UNVERIFIABLE
    at 2.13.0 — needs a check against the pinned package before vectors are built.
17. The node prints the full parsed `NodeConfiguration` to stdout at startup
    (`Run.hs:189-190`), including every path; part of the observable startup contract.
18. Shelley genesis `systemStart` accepts only text (`aeson …/FromJSON.hs:2233-2234`); Byron
    `startTime` is integer seconds only, sub-second impossible (`Canonical.hs:88-89, 120-121`).
    CFG-23 states the formats but not the rejection behaviour for the other form.
19. `RequiresNetworkMagic` legacy strings (`ProtocolMagic.hs:143-144`).
20. `DatabasePath` object form (`Orphans.hs:35-43`) and `LowLevelGenesisOptions` sub-keys
    (`Orphans.hs:48-58`).

---

### Three most important corrections (for the coordinator)

1. **CFG-16 / appendix `ConsensusMode`**: the accepted strings are `"GenesisMode"`/`"PraosMode"`,
   not `"Genesis"`/`"Praos"`; and `LowLevelGenesisOptions` is never required.
2. **CFG-25**: the Shelley genesis sanity check (`3k/f`, KES evolutions, quorum) is compiled out of
   release nodes (`assertWithMsg`, `asserts` flag default `False`); the node-level `validateGenesis`
   is dead code on the Cardano path.
3. **CFG-06 / appendix `LastKnownBlockVersion-Alt`**: the key is required to be present (`.:`);
   only `null` gives `0`. Plus the CFG-07 vector (old key alone is a parse failure) and the CFG-31
   Byron hash typo (63 hex chars).
