---
type: Research
title: "cardano-node trace parity — how upstream tracing works and what bean would need to match it"
---

# cardano-node trace parity — how upstream tracing works and what bean would need to match it

> **What this is.** A source-grounded account of the cardano-node 11.0.1 tracing
> subsystem, of what bean emits today, and of what "identical trace output"
> between the two can mean, so that the traces of a bean node and a Haskell relay
> can later be compared.
>
> **Status.** Research only. No code, configuration or deployed node was changed.
> Nothing here is a decision or a request to start work. Section 6 lists options
> for the owner.
>
> **Provenance.** Three research passes on 2026-10-13 (the framework and its
> output; the inventory of trace points; bean today and the gap), 136 findings.
> Two independent verifiers re-read each area against the cited source at the
> pinned revision. A second verification round on the same day then re-read,
> at the same revisions, the 37 statements that had one confirming verifier
> (one further check each), ruled on the seven disputed items (D1 to D7), and
> put the 23 single-reader items (U1 to U23) to two further readers each. A
> third reading on the same day then went to the source for the 12 items still
> disputed (D2, the remainder of D6, D8 to D17) and for the one statement left
> at 1/2 (H05): 11 items are settled and now stated in the body, one sub-clause
> of D12 stays in section 9.1, and H05 is 2/2. The results of both are folded
> in below; the final numbers are in section 11. No node and no cardano tool
> was run, and there was no ssh; the one thing executed was a time-format
> string evaluated in a GHC interpreter for the ruling on D7.
> Working notes are outside this repository
> (`bean-agent-work/grok/reports/tracing/notes-{framework,inventory,bean}.md`).
>
> **Reference revision.** cardano-node tag 11.0.1, the version the owner's relays
> run. Differences at 11.1.0 are noted where they change output.
>
> **Connects to:** `lode/research/performance/iog-perf-frameworks.md` (locli and
> the workbench), `lode/research/reference-nodes/cardano-node-haskell.md`.

## Reading guide

**Tags.** Statements in sections 2 to 8 end in a tag `[ID · basis · n/2]`.
Summary rows that only restate tagged statements (the table in section 8, the
risk list in section 6) give the finding IDs in parentheses instead.

- **ID** is the finding number in the working notes: `F` = framework,
  `INV` = inventory, `B`/`H`/`G`/`M`/`L`/`C`/`D` = bean and the gap. `U1` to
  `U23` are statements first made by one reader (formerly listed in section
  9.2). `D1` to `D17`, written without a leading zero, are the disputed items
  of section 9.1; `D01` is a finding.
- **basis** is `READ` (the researcher read it in the cited source) or `INFERRED`
  (deduced from the cited sources; the deduction is named).
- **2/2** means two verifiers confirmed it, with the same correction where one
  was needed. Since the second round this includes a statement that a
  first-round verifier confirmed and a second-round check either confirmed or
  corrected without negating it (added detail, a narrowed scope, corrected
  names or line numbers). Detail added by such a correction has the
  second-round check as its only reader. For a `U` item, 2/2 means both
  second-round readers confirmed it or corrected it to the same statement.
- **2/2 after ruling** marks a formerly disputed statement on which a later
  ruling (the second-round ruling or the third reading) and at least one
  earlier reader agree. Detail that the third reading added is marked where it
  occurs and has that reading as its only reader.
- **1/2** means one verifier confirmed it and no second reader was given that
  statement. No statement is left at 1/2: the last one (H05, in 3.13) was
  confirmed by the third reading.
- Where the verifiers corrected a finding, the corrected wording is used.
- Statements where the readers disagree, and statements only one reader made, are
  not in sections 2 to 8. They are in section 9. Where a second-round
  correction negates a clause that the first-round verifier had confirmed, only
  that clause went to section 9.1 (D8 to D17), with both readings; the rest of
  the statement, on which the two agree, stayed in the body with a pointer.
  The third reading then decided those clauses from the source. Each settled
  clause is now in the body under its `D` id, next to the statement it came
  from. One sub-clause of D12 is still open in section 9.1.

**Source shorthands.** A citation is `<source> <path>:<lines>`.

| Short | Repository | Revision |
|---|---|---|
| `CN` | cardano-node | tag 11.0.1 = `97036a66bcf8c89f687ae57a048eecc0389977ef` |
| `CN'` | cardano-node | tag 11.1.0 = `94ec4195f15f1fd290ab647be5e518b4e8b82e39` |
| `HT` | IntersectMBO/hermod-tracing | `0af5e41f81a6463a53b9ea109d85436b014de40e` (tag `trace-dispatcher-2.12.1`) |
| `HT'` | IntersectMBO/hermod-tracing | `3d7aeb85d9ef01df48a44c751e45609b4c6dea00` (trace-dispatcher 2.13.0) |
| `OC` | ouroboros-consensus | `c87aa760001e60f0f0d3353f793eb089adb917e7` (3.0.1.0) |
| `ON` | ouroboros-network | `a98c88583fa27ac4e567095f8766216442cbb74d` (1.1.0.0) |
| `CDf` | cardano-diffusion | `17525c337a6209011fabd6916fa757efd44df6f8` (1.0.0.0) |
| `AE` | aeson 2.2.3.0 | Hackage tarball |
| `BEAN` | cardano-bean | `63ac62738` (branch head when read) |

| Path short | Stands for |
|---|---|
| `T/` | `cardano-node/src/Cardano/Node/Tracing/` in cardano-node |
| `TF/` | `trace-forward/src/Trace/Forward/` in cardano-node |
| `CT/` | `cardano-tracer/src/Cardano/Tracer/` in cardano-node |
| `L/` | `trace-dispatcher/src/Cardano/Logging/` in hermod-tracing |
| `ONf/` | `ouroboros-network/framework/tracing/` in ouroboros-network |
| `ONt/` | `ouroboros-network/tracing/Ouroboros/Network/Tracing/` in ouroboros-network |
| `OBS/` | `node-observability-api/src/main/java/com/zw3rk/bean/observability/` |
| `APP/` | `node-app/src/main/java/com/zw3rk/bean/node/` |
| `CONS/` | `consensus/src/main/java/com/zw3rk/bean/consensus/` |
| `DIFF/` | `node-diffusion/src/main/java/com/zw3rk/bean/node/` |
| `PROTO/` | `network-protocols/src/main/java/com/zw3rk/bean/network/protocols/` |
| `LEDGER/` | `ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/` |
| `STORE/` | `storage/src/main/java/com/zw3rk/bean/storage/` |

---

## 1. The answer

"Identical trace output" cannot mean byte-identical logs. Three of the six
envelope fields always differ between two nodes (`at`, `thread`, `host`), the
order of lines from different threads and the survivors of the rate limiters
depend on wall-clock time, resource numbers describe the GHC runtime, peer
identity and mempool content are per node, and about 220 of the 668 listed
namespaces (`Net.*`) describe state machines bean does not run (M01, F37, G12).
What can be made identical is the six-key JSON envelope, the namespace (`ns`) and
`kind` for the same chain event, and every chain-derived field: slot, block
number, hashes, `<hash>@<slot>`, select-view values, tx ids, the block-size
estimate, KES periods. That is enough to join two logs on (`ns`, block hash) or
(`ns`, slot) and compare them as parsed JSON (M01, M02). Bean has none of this
today: its log is free text with a write-time stamp, its typed events are JFR
events and CSV files, and none of its metrics shares a name with an upstream one
(B01, B02, B05, B06, B12). Closing the gap takes four things: a trace-event layer
in bean that writes the upstream envelope; emission at seams that mostly exist
already, for a chosen subset, where the roughly two dozen namespaces the upstream
analysis tool locli reads are the ready-made first set (H05); decisions where
bean's design differs, namely runs of blocks adopted in one step, a different
meaning of "adopted" for a forged block, no block queue and no fetch-decision
logic (G01, G02, G06, G09); and a relay-side tracing configuration chosen for the
comparison, because the shipped mainnet configuration prints human-format text,
hides several of the needed messages and rate-limits others (F13, INV-41). Three
things are not known and come first: which tracing configuration the relays run,
which follow mode the bean nodes run, and what a real machine-format line from an
11.0.1 node looks like, since every 11.0.1 rendering below was read from source
and the only real sample in the upstream tree is from 10.6.1 (INV-45).

---

## 2. How cardano-node tracing works at 11.0.1

Two verifiers returned for this area (45 findings). Counted from their verdict
lists: the first confirmed 43 and corrected 2; the second confirmed 41, corrected
3 and could not check 1. None was refuted. In the second round the two
statements of this section then at 1/2 were re-read (F40 confirmed, D01
corrected), the disputed items D1, D3 and D7 were ruled on, and the
single-reader items U1 to U8 and U21 were read by two further readers. All of
these are now in this section.

### 2.1 Where the code lives

- The tracing framework is not in the cardano-node tree at 11.0.1.
  `trace-dispatcher` is a CHaP dependency with bound `^>= 2.12.0`. Two versions
  satisfy the bound before the pinned CHaP index-state: 2.12.0 (`772f8c4d`,
  2026-03-20) and 2.12.1 (`0af5e41f`, 2026-04-07). This report reads 2.12.1 on
  the assumption that the solver takes the newest. No freeze file or build plan
  proves it. `CN cardano-node/cardano-node.cabal:207`; `CN cabal.project:15-17`
  (CHaP index-state 2026-05-02T16:21:41Z); `CN` commit `bfc1a70be` ("Remove
  `trace-dispatcher/` ... Rely on CHaP"); CHaP `main`
  `_sources/trace-dispatcher/{2.12.0,2.12.1,2.13.0}/meta.toml`.
  `[F01, INV-02, H01 · INFERRED · 2/2]`
- The other packages that define trace points resolve to one version each:
  ouroboros-consensus 3.0.1.0 (`OC`), ouroboros-network 1.1.0.0 (`ON`),
  cardano-diffusion 1.0.0.0 (`CDf`). `CN cardano-node/cardano-node.cabal:189-191`;
  `CN cabal.project:15-17`; CHaP `main` `_sources/<pkg>/<ver>/meta.toml`.
  `[INV-01 · READ · 2/2]`
- ouroboros-consensus 3.0.1.0 has a cabal revision (number 1) dated
  2026-05-28T08:12:31Z, after the CHaP index-state. The source revision stays
  `c87aa760`; a revision edits only the cabal file. One of the two second-round
  readers diffed it against the original and found one added bound
  (`validation <1.2`); the other did not diff it. CHaP `main`
  `_sources/ouroboros-consensus/3.0.1.0/meta.toml` and `revisions/1.cabal:1421`;
  CHaP commit `4f2c79c6`; `CN cabal.project:15-17`. `[U21 · READ · 2/2]`
- The rendering code is split over four repositories. ChainDB, ChainSync
  client and server, BlockFetch, Mempool, Forge, KES, Startup, Shutdown and the
  wire-message instances are in cardano-node (`T/Tracers/ChainDB.hs` 3266 lines,
  `T/Tracers/Consensus.hs` 2307 lines, and others). Connection manager, inbound
  governor, server, mux, handshake, peer selection, DNS and TxSubmission
  inbound/outbound are in ouroboros-network sublibraries `tracing` and
  `framework-tracing`. Bootstrap-peer counters and churn mode are in
  cardano-diffusion `tracing`. `ResourceStats` is in the in-tree
  `trace-resources` package. No instance is in ouroboros-consensus.
  `CN` `git ls-tree -r --name-only 11.0.1 -- cardano-node/src/Cardano/Node/Tracing`
  (28 files); `CN cardano-node/cardano-node.cabal:190-191`; `ON` tree `ONf/**`
  (7 files), `ouroboros-network/tracing/**` (13 files),
  `cardano-diffusion/tracing/**` (3 files);
  `CN trace-resources/src/Cardano/Logging/Resources/Types.hs:102-163`.
  `[INV-03 · READ · 2/2]`

### 2.2 Two tracing systems in one binary

- The 11.0.1 binary contains two tracing systems: the trace-dispatcher one ("new
  tracing") and the legacy iohk-monitoring one. The node config key
  `UseTraceDispatcher` (default true) selects between them. `TurnOnLogging`
  (default true) switches tracing off entirely. The shipped mainnet config sets
  `UseTraceDispatcher: true`. `CN cardano-node/cardano-node.cabal:174,180-183,207-209`;
  `CN cardano-node/src/Cardano/Node/Configuration/POM.hs:356-365`;
  `CN cardano-node/src/Cardano/Tracing/Config.hs:104-108`;
  `CN cardano-node/src/Cardano/Node/Run.hs:263-336`;
  `CN configuration/cardano/mainnet-config.json:113`;
  `CN configuration/cardano/mainnet-config-legacy.json:66`.
  `[F02, H01 · READ · 2/2]`
- 11.1.0 removed the legacy system and the `UseTraceDispatcher` switch.
  trace-dispatcher is the only system there, at `^>= 2.13.0`, with trace-forward
  at `^>= 2.5.0`. `CN' cardano-node/ChangeLog.md:25-27`;
  `CN' cardano-node/cardano-node.cabal:196-198`;
  `git grep -n UseTraceDispatcher 11.1.0 -- 'cardano-node/src/*.hs'` is empty;
  `git diff 11.0.1 11.1.0 -- configuration/cardano/mainnet-config.json`.
  `[F03 · READ · 2/2]`

The rest of this report describes the trace-dispatcher system only. The legacy
output format was not studied (section 10).

### 2.3 The data model

- A tracer is `Trace m a`, a contra-tracer over
  `(LoggingContext, Either TraceControl a)`. The context carries the namespace
  prefix, the inner namespace, and optional severity, privacy and detail level.
  Configuration, reset and documentation requests travel down the same pipe as
  `TraceControl` values (`TCReset`, `TCConfig`, `TCOptimize`, `TCDocument`).
  `HT L/Types.hs:90-91, 112-114, 235-241, 582-586`. `[F04 · READ · 2/2]`
- A message type declares its rendering through class `LogFormatting`:
  `forMachine :: DetailLevel -> a -> Aeson.Object` (mandatory),
  `forHuman :: a -> Text` (default empty, meaning fall back to the JSON),
  `asMetrics :: a -> [Metric]` (default none). Metric constructors are `IntM`,
  `DoubleM`, `CounterM`, `PrometheusM`. `HT L/Types.hs:152-169, 186-205`.
  `[F05 · READ · 2/2]`
- A message type declares its metadata through class `MetaTrace`:
  `namespaceFor`, `severityFor :: Namespace a -> Maybe a -> Maybe SeverityS`
  (it may inspect the message value), `privacyFor` (default Public),
  `detailsFor` (default DNormal), `documentFor`, `metricsDocFor`,
  `allNamespaces`. `HT L/Types.hs:172-184`. `[F06 · READ · 2/2]`
- Severities are Debug, Info, Notice, Warning, Error, Critical, Alert,
  Emergency. The config-only filter value `Silence` hides everything. Detail
  levels are DMinimal, DNormal, DDetailed, DMaximum. Privacy is Confidential or
  Public. `HT L/Types.hs:270-280, 285-319, 251-257, 263-267`.
  `[F07 · READ · 2/2]`
- The printed namespace is the tracer's prefix (the list given to
  `mkCardanoTracer`, for example `["ChainDB"]`) followed by the message's inner
  namespace from `namespaceFor`, joined with dots. The tracers and prefixes a
  running node uses are in `mkDispatchTracers`. The `kind` key inside `data` is
  only a per-instance convention that upstream says will be phased out.
  `HT L/Trace.hs:157-164`; `HT L/Formatter.hs:90`;
  `HT trace-dispatcher/doc/trace-dispatcher.md:69`; `CN T/Tracers.hs:90-716`.
  `[F08, INV-04 · READ · 2/2]`

### 2.4 The path of one message

- Per tracer a message passes, in order: an optional hook; whole-tracer
  silencing; names and severity from `MetaTrace`; the severity filter from the
  configuration; detail and privacy; a namespace-error check; the frequency
  limiter; backend selection and formatting. The timestamp (`getCurrentTime`) and
  thread id (`myThreadId`) are taken in the formatter, after filtering and
  limiting, on the thread that emitted the trace. One pre-formatted value feeds
  both stdout and the forwarder. `forHuman` is evaluated only when a human
  stdout backend or the Forwarder is among the backends.
  `HT L/Tracer/Composed.hs:57-104, 106-130, 139-153`; `HT L/Formatter.hs:81-95`.
  `[F09 · READ · 2/2]`
- Metrics take a separate path: `asMetrics` of ordinary trace messages, with no
  severity filter and no backend check. Silencing a namespace stops its log
  lines but its gauges and counters keep updating. The metrics path of a tracer
  is switched off only when `metricsDocFor` is empty for every namespace of its
  type. The config value `EKGBackend` is parsed and documented but never
  consulted for routing, and the node always installs the EKG tracer. The
  library documentation says otherwise.
  `HT L/Tracer/Composed.hs:76-93`; `HT L/Configuration.hs:137-142`;
  `CN T/API.hs:112-114, 148-155`;
  `HT trace-dispatcher/doc/trace-dispatcher.md:264`.
  `[F34, INV-37 · READ · 2/2]`

### 2.5 Configuration

- The tracing configuration is read from the node config file itself (JSON or
  YAML). Three layouts are accepted: the top-level keys `TraceOptions`
  (required), `TraceOptionForwarder`, `TraceOptionNodeName`,
  `TraceOptionMetricsPrefix`, `TraceOptionResourceFrequency`,
  `TraceOptionLedgerMetricsFrequency`, `TracePrometheusSimpleRun`; or a
  `HermodTracing` object; or the keys `Options`, `Forwarder`, `ApplicationName`,
  `MetricsPrefix`, `PrometheusSimpleRun`. A string-valued `HermodTracing` is a
  path to another file. `CN T/API.hs:73-75`;
  `HT L/ConfigurationParser.hs:30-31, 49-80, 180-205`. `[F10 · READ · 2/2]`
- `HermodTracing`, the `Options` layout, the `_root_` alias,
  `TracePrometheusSimpleRun` and `!include` arrived in trace-dispatcher 2.12.1
  (April 2026); the 2.12.0 changelog entry lists only robustness changes. If
  the relays were built with 2.12.0, the statements in this section that use
  them do not hold. `HT' trace-dispatcher/CHANGELOG.md:19-34`.
  `[U4 · READ · 2/2]`
- The `HermodTracing` and `Options` layouts cannot set the resource or
  ledger-metrics frequency. Only the top-level layout parses
  `TraceOptionResourceFrequency` and `TraceOptionLedgerMetricsFrequency`; the
  inner parser fills both with `Nothing`.
  `HT L/ConfigurationParser.hs:60-61, 76-78`. `[U6 · READ · 2/2]`
- When the file lacks them, the metrics prefix comes from the node's
  compiled-in `defaultCardanoConfig` (`cardano.node.metrics.`) through
  `mergeWithDefault`. The forwarder options are not in `defaultCardanoConfig`:
  `tcForwarder` stays `Nothing` after the merge, and the node then applies
  trace-dispatcher's `defaultForwarder` at use time.
  `HT L/ConfigurationParser.hs:207-219`; `CN T/API.hs:73-75, 139`;
  `CN T/DefaultTraceConfig.hs:12-15`; `HT L/Types.hs:565-574`.
  `[U7 · READ · 2/2]`
- `TraceOptions` maps a dotted namespace (the root is `""` or the alias
  `_root_`) to a record with optional `severity`, `detail`, `backends` and
  `maxFrequency` (messages per second). Backend strings are
  `Stdout MachineFormat`, `Stdout HumanFormatColoured`,
  `Stdout HumanFormatUncoloured`, `Forwarder`, `EKGBackend`, `DatapointBackend`
  and `PrometheusSimple [suffix|nosuffix] [bindhost] <port>`. The node has no
  file backend, and no backend string selects the CBOR formatter that exists in
  the library. `HT L/ConfigurationParser.hs:92-110, 253-268`;
  `HT L/Types.hs:374-380, 392-420, 429-440`; `HT L/Formatter.hs:158-179`.
  `[F11 · READ · 2/2]`
- The stdout format is exclusive, not additive: the code picks coloured human,
  else uncoloured human, else machine. Listing `Stdout MachineFormat` together
  with a human format yields only human output.
  `HT L/Tracer/Composed.hs:144-150, 159-160`. `[U2 · READ · 2/2]`
- Each option is looked up hierarchically: the full namespace first, then with
  the last segment dropped, down to the root. A message is visible when its
  severity is at or above the configured one. If the root lacks a value, the
  library forces severity Notice, detail DNormal and backends
  `[Stdout MachineFormat]`. `HT L/Configuration.hs:418-430, 259-270`;
  `HT L/ConfigurationParser.hs:167-177, 233-246`. `[F12 · READ · 2/2]`
- If the file contains any `TraceOptions` they replace the node's compiled-in
  defaults entirely; there is no per-key merge. The compiled-in
  `defaultCardanoConfig` (root Notice, DNormal, `[Stdout MachineFormat,
  EKGBackend]`) is used only when the file's map is empty, and it differs from
  the shipped file (Mempool is Info in code and Silence in the file). A tracer
  is switched off as a whole when every one of its namespaces is filtered by the
  configured severity. A config with `UseTraceDispatcher: true` and no
  `TraceOptions`, `HermodTracing` or `Options` key fails to parse; this is
  deduced from the parser, not observed. `CN T/DefaultTraceConfig.hs:12-69`;
  `HT L/ConfigurationParser.hs:208-219, 51, 196-205`;
  `HT L/Configuration.hs:74-135`. `[F14, INV-42 · INFERRED · 2/2]`
- `maxFrequency` creates one limiter per message namespace, driven only by
  wall-clock time. Each message adds or removes budget (at most 10 either way
  per message, 30 in total). Limiting starts at +30 and stops at -30. While
  active, a message passes only if more than 1/f seconds have passed since the
  last passed one. A frequency of 0 disables the limiter. There is no random
  source, although the documentation calls it probabilistic.
  `HT L/FrequencyLimiter.hs:19-24, 76-174`;
  `HT L/Configuration.hs:332-346, 410-415`;
  `HT trace-dispatcher/doc/trace-dispatcher.md:274`. `[F15 · READ · 2/2]`
- The node hard-codes one limiter that no configuration can remove:
  `ChainDB.AddBlockEvent.AddedToCurrentChain` messages whose ledger-event list
  is empty are limited to 1.25 per second. The hook wraps the metrics path of
  the ChainDB tracer as well as the message path. This limiter's own message
  tracer is `mempty`. `CN T/Tracers/ChainDB.hs:74-87`; `CN T/Tracers.hs:118-119`;
  `HT L/Tracer/Composed.hs:77-91`. `[F16, INV-14 · READ · 2/2]`

**The mainnet configuration shipped at 11.0.1**
(`CN configuration/cardano/mainnet-config.json:26-113`; the YAML twin is
`CN configuration/cardano/mainnet-config.yaml:103-256`). The `TraceOptions` block
is unchanged at 11.1.0. `[F13, INV-40, H04 · READ · 2/2]`

| Setting | Value |
|---|---|
| Root backends | `EKGBackend`, `Forwarder`, `PrometheusSimple suffix 127.0.0.1 12798`, `Stdout HumanFormatColoured` |
| Root severity, detail | Notice, DNormal |
| `TraceOptionMetricsPrefix` | `cardano.node.metrics.` |
| `TraceOptionResourceFrequency` | 1000 |
| `TraceOptionForwarder` | `connQueueSize` 64, `disconnQueueSize` 128, `maxReconnectDelay` 30 |
| Raised to Info (9) | `BlockFetch.Decision`, `ChainDB`, `Forge.Loop`, `Forge.StateInfo`, `Net.ConnectionManager.Remote`, `Net.InboundGovernor.Remote`, `Net.Mux.Remote`, `Net.PeerSelection`, `Startup.DiffusionInit` |
| Warning (2) | `ChainSync.Client`, `Net.InboundGovernor` |
| Silence (6) | `ChainDB.AddBlockEvent.AddBlockValidation`, `ChainDB.LedgerEvent.Forker`, `Mempool`, `Mempool.AttemptAdd`, `Mempool.SyncNotNeeded`, `Resources` |
| `maxFrequency: 2.0` (5) | `BlockFetch.Client.CompletedBlockFetch`, `ChainDB.AddBlockEvent.AddBlockValidation.ValidCandidate`, `ChainDB.AddBlockEvent.AddedBlockToQueue`, `ChainDB.AddBlockEvent.AddedBlockToVolatileDB`, `ChainDB.CopyToImmutableDBEvent.CopiedBlockToImmutableDB` |

So the stdout of a node with the shipped configuration is human-format coloured
text, not JSON. A machine-format precedent in the tree is the benchmarking
workbench (`CN nix/workbench/service/tracing.nix:28-36`).

### 2.6 The output

#### The machine line

- The machine stdout line is one compact JSON object per line with exactly six
  keys in this fixed order: `at`, `ns`, `data`, `sev`, `thread`, `host`. Each
  message is one `putStrLn` followed by a flush. The envelope schema in the tree
  requires the same six keys and allows no others.
  `HT L/Types/TraceMessage.hs:25-32, 62-77`; `HT L/Formatter.hs:141-156`;
  `HT L/Tracer/Standard.hs:82`;
  `CN bench/trace-schemas/TraceMessage.schema.json:8-50`.
  `[F17, INV-10, H02 · READ · 2/2]`

| Key | Content | Source · tag |
|---|---|---|
| `at` | UTC as `YYYY-MM-DDTHH:MM:SS[.fraction]Z`. The fraction is omitted when zero and otherwise has up to 12 digits with trailing zeros removed, so its width varies from line to line. That 11.0.1 links aeson 2.2.3.0 is deduced from the Hackage index-state (2.2.4.0 was uploaded after it). | `AE src/Data/Aeson/Encoding/Builder.hs:231-258, 270-276`; `HT trace-dispatcher/test/Cardano/Logging/Test/Unit/Aggregation.hs:84-86` `[F18 · INFERRED · 2/2]` |
| `ns` | Dot-joined namespace: tracer prefix plus inner namespace. | `HT L/Formatter.hs:90` `[F08 · READ · 2/2]` |
| `data` | `forMachine` at the configured detail level (default DNormal). Keys inside `data` and nested objects come out in ascending key order, because aeson's KeyMap is ordered by default and the node sets no aeson flag. | `HT L/Formatter.hs:85-95`; `AE aeson.cabal` (flag `ordered-keymap`), `AE src/Data/Aeson/Encoding/Builder.hs:95-101`; `CN bench/cardano-recon-framework/examples/extracts/ok-1.txt:2` `[F20, INV-10 · INFERRED · 2/2]` |
| `sev` | The severity constructor name (`Info`, `Debug`, `Notice`, ...). `Info` when the message has no severity. The shipped envelope schema lists only six severities although the type has eight. | `HT L/Types.hs:270-280`; `HT L/Formatter.hs:141-154`; `CN bench/trace-schemas/TraceMessage.schema.json:29-36` `[F19, INV-10 · READ · 2/2]` |
| `thread` | The decimal number of the GHC thread that emitted the trace, as a string. | `HT L/Formatter.hs:91` `[F19 · READ · 2/2]` |
| `host` | The environment variable `TRACE_DISPATCHER_LOGGING_HOSTNAME` if set, otherwise the system hostname cut at the first dot. Evaluated once per process. The trimming and the variable entered with cardano-node commit `4b3867aa6` (2026-02-05). | `HT L/Formatter.hs:49-55` `[F19 · READ · 2/2]` |

- JSON strings escape only backslash, double quote, `\n`, `\r`, `\t` and other
  bytes below 0x20 (as `\u00XX`). All other characters are raw UTF-8. Integral
  numbers print as plain decimal integers. The rendering of non-integral numbers
  was not read. `AE src/Data/Aeson/Encoding/Builder.hs:124-137, 143-148`.
  `[F23 · INFERRED · 2/2]`
- A real machine line from the tree at the tag. It was recorded before hostname
  trimming existed, hence the dotted host.
  `CN bench/cardano-recon-framework/examples/extracts/ok-1.txt:1`.
  `[F21 · READ · 2/2]`

```json
{"at":"2025-12-01T07:06:48.001779Z","ns":"Forge.Loop.StartLeadershipCheck","data":{"kind":"TraceStartLeadershipCheck","slot":3},"sev":"Info","thread":"50","host":"russoul-mac.local"}
```

- All stdout output goes through one bounded queue of 2048 entries and one
  writer thread. Line order is the order of arrival in that queue, while `at`
  was taken earlier on the producing thread. A message whose rendering throws is
  dropped with a note on stderr. `HT L/Tracer/Standard.hs:45-54, 68-73, 77-83`.
  `[F24 · READ · 2/2]`
- Stdout messages produced before the writer thread exists are dropped
  silently; the thread starts on the first `TCReset`.
  `HT L/Tracer/Standard.hs:45-60, 68-73`. `[U1 · READ · 2/2]`
- Once the writer thread exists, producers block on a full queue; they do not
  drop. The queue is a bounded unagi-chan (`newChan 2048`), and the blocking
  rests on that library's documented `writeChan` semantics: neither reader read
  the unagi-chan source. `HT L/Tracer/Standard.hs:13, 48, 53, 70`.
  `[U3 · INFERRED · 2/2]`
- Upstream's own test equality for two trace lines compares only `ns`, `data`
  and `sev`. It ignores `at`, `thread` and `host`.
  `HT trace-dispatcher/test/Cardano/Logging/Test/Tracer.hs:44-67`.
  `[F22 · READ · 2/2]`

#### The human line

- The human stdout format is
  `[<time>][<host>:<namespace>](<Severity>,<thread>) <text>` with time format
  string `"%F %H:%M:%S%4QZ"`. `<text>` is `forHuman` when non-empty, otherwise
  `{"data":<forMachine object>}`. With colour, only the bracketed prefix is
  wrapped in an ANSI colour (red for Error and above, yellow Warning, magenta
  Notice, blue Info, none Debug). So a human line carries no `data` object when
  the message has a `forHuman` text. `HT L/Formatter.hs:182-216, 227-245`.
  A documentation sample of the layout (edited text, not formatter output; see
  the next bullet), `CN' cardano-submit-api/README.md:51`:
  `[2026-08-04 23:08:42.77Z][host:TxSubmitApi.Metrics.Started](Info,8) Starting metrics server on port 8081`.
  `[F25 · READ · 2/2]`
- The timestamp of a human line has exactly four fractional digits. In
  time-1.12.2 `%Q` is `formatGeneral True False 12 '0'`; a width of 4 gives
  `Pad 4 '0'`, and `showPaddedFixedFraction` then truncates to, or zero-pads
  to, four digits, never fewer: `2026-08-04 23:08:42.7700Z`,
  `2026-08-04 23:08:42.0000Z`. The logic is the same in time 1.14 and 1.15,
  and evaluating the format string in an interpreter (GHC 9.14, time-1.15)
  gave four digits. The README sample above shows two digits and cannot be
  verbatim output: it exists only at 11.1.0, whose trace-dispatcher 2.13.0 has
  the same format string, it was added by the README rewrite `054e91e99`, and
  its host name is the literal `host`. `HT L/Formatter.hs:197` (the same line
  at `772f8c4d` and `HT'`); haskell/time tag 1.12.2
  `lib/Data/Time/Format/Format/Instances.hs:70-74`,
  `lib/Data/Time/Format/Format/Class.hs:41-63, 91-100`;
  `CN' cardano-submit-api/README.md:51, 52, 150`; `CN nix/haskell.nix:45`.
  `[D7 · READ · 2/2 after ruling]`

#### Lines on stdout that are not ordinary trace lines

- Before tracing starts the node prints the plain-text line
  `Node configuration: <show of the config>`. After the tracers are built it
  emits the self-reports `Reflection.TracerInfo`, `Reflection.TracerConfigInfo`
  and, if any, `Reflection.TracerConsistencyWarnings`. These are JSON machine
  lines even when the configured stdout format is human, and they are not
  subject to the severity filter. The "always JSON" part is composed from the
  code, not observed. The first line of the 10.6.1 sample log is a
  `Reflection.TracerConsistencyWarnings` line.
  `CN cardano-node/src/Cardano/Node/Run.hs:200-201`; `CN T/Tracers.hs:161-167`;
  `HT L/Tracer/Composed.hs:155-157, 163-215`;
  `CN bench/trace-schemas/scripts/schema-gen/README.md:81`;
  `CN bench/cardano-recon-framework/examples/extracts/ok-3.txt:1`.
  `[F26 · INFERRED · 2/2]`
- The three `Reflection` self-reports are also forwarded when forwarding is
  active: each is built with the default backend list
  `[Forwarder, Stdout MachineFormat]`.
  `HT L/Tracer/Composed.hs:140-143, 155-157, 163-215`. `[U8 · READ · 2/2]`
- The limiter and unknown-namespace meta-messages are never printed or
  forwarded at trace-dispatcher 2.12.1. `StartLimiting`, `StopLimiting`,
  `RememberLimiting` and `UnknownNamespace` are sent to a per-tracer internal
  tracer that passes through the severity-filter stage. That stage's reference
  starts as `Left (Map.empty, Nothing)` and drops data messages in that state,
  and the internal tracer never receives a `TCConfig`: control messages reach
  only the tracers handed to `configureTracers`, and the limiter and
  namespace-error stages forward control messages to the main trace only. If
  the messages were printed they would be named `<TracerPrefix>.StartLimiting`
  and so on, not `Reflection.*`, because `withNames tracerPrefix` overwrites
  the prefix. `newNamespaces.txt` lists `Reflection.RememberLimiting`,
  `StartLimiting`, `StopLimiting` and `UnknownNamespace`; that is the
  documentation, not the output. The `Reflection.*` lines that do print are
  the three self-reports above, which come from separately built, unfiltered
  tracers. The 10.6.1 sample has one `Reflection.TracerConsistencyWarnings`
  line and no limiter or `UnknownNamespace` line. A comparison should drop
  `Reflection.*` lines and, defensively, any `ns` ending in `.StartLimiting`,
  `.StopLimiting`, `.RememberLimiting` or `.UnknownNamespace`.
  `HT L/Tracer/Composed.hs:69-74, 97-104, 110-114, 119-129, 163-215`;
  `HT L/Configuration.hs:54-59, 153, 173, 360-364`;
  `HT L/FrequencyLimiter.hs:85-88, 119-122, 138-141, 153-157`;
  `HT L/Trace.hs:157-164`; `CN bench/trace-schemas/newNamespaces.txt:539-541, 545`;
  `CN bench/cardano-recon-framework/examples/extracts/ok-3.txt`.
  `[D1 · READ · 2/2 after ruling]`

#### The forwarder

- Forwarding runs only when some namespace lists the `Forwarder` backend and a
  socket is given on the command line: `--tracer-socket-path-connect FILEPATH`
  or `--tracer-socket-network-connect HOST:PORT` (node is initiator),
  `--tracer-socket-path-accept FILEPATH` or
  `--tracer-socket-network-accept HOST:PORT` (node is responder).
  `CN T/API.hs:120-146, 181-187`;
  `CN cardano-node/src/Cardano/Node/Parsers.hs:185-210`. `[F27 · READ · 2/2]`
- The forwarder speaks the Ouroboros mux with its own handshake. The codec
  knows `ForwardingV_1` (CBOR int 1) and `ForwardingV_2` (CBOR int 2), but both
  node sides offer only `ForwardingV_1`. The version data is the network magic
  and must be equal on both sides. It runs three mini-protocols: number 1 EKG
  metrics, number 2 TraceObjects, number 3 DataPoints. trace-forward is 2.4.1 at
  the tag. `CN TF/Forwarding.hs:266-306, 327-370`;
  `CN TF/Utils/Version.hs:25-71`; `CN trace-forward/trace-forward.cabal:4`.
  `[F28, L03 · READ · 2/2]`
- The TraceObject protocol is pull-based. The acceptor sends a request (CBOR
  `[1, blocking-bool, count]`), the node replies `[3, list of TraceObject]`,
  done is `[2]`. Items use `Codec.Serialise`. A TraceObject carries `toHuman`
  (Maybe Text), `toMachine` (the same JSON text as a machine stdout line),
  `toNamespace` (a one-element list holding the dotted namespace), `toSeverity`,
  `toDetails`, `toTimestamp`, `toHostname`, `toThreadId`.
  `CN TF/Protocol/TraceObject/Codec.hs:45-65`;
  `CN TF/Run/TraceObject/Forwarder.hs:49-56`; `HT L/Types.hs:358-371`;
  `HT L/Formatter.hs:102-133`. `[F29 · READ · 2/2]`
- Messages with privacy Confidential are never forwarded; they still reach
  stdout. The node-side forward queue has `queueSize` entries (default 192).
  With the shipped mainnet block (64 / 128) the effective size is the larger
  one, 128. When the queue is full the whole queue content is dropped, the new
  item is enqueued, and stderr gets
  `TraceObject queue overflowed. Dropped N messages from T1 to T2`. Stdout is
  not affected. `HT L/Tracer/Composed.hs:140-143`; `HT L/Types.hs:496-526`;
  `CN TF/Utils/TraceObject.hs:51-68`; `CN TF/Forwarding.hs:109-115, 169-177`;
  `CN T/API.hs:134`; `CN configuration/cardano/mainnet-config.json:26-30`.
  `[F30 · READ · 2/2]`

#### cardano-tracer

- cardano-tracer with `logFormat: ForMachine` writes each TraceObject's
  `toMachine` text verbatim, so its `.json` files contain the same lines as the
  node's machine stdout. With `ForHuman` it writes the bare `forHuman` text (no
  time, namespace or severity) or, when there is none, the JSON line. Each batch
  is written as a newline followed by the items joined with newlines, so a file
  starts with an empty line and has no trailing newline.
  `CN CT/Handlers/Logs/File.hs:38-75`; `CN CT/Utils.hs:199-204`.
  `[F31 · READ · 2/2]`
- Its log files are
  `<logRoot>/<nodeName>/node-<YYYY-MM-DDTHH-MM-SS>.json` (or `.log`) with a
  symlink `node.json` / `node.log` to the current file. If a `rotation` block is
  configured it checks every `rpFrequencySecs` (default 60), starts a new file
  when the current one reaches `rpLogLimitBytes`, and deletes files older than
  `rpMaxAgeMinutes` or `rpMaxAgeHours` (default 24 hours) while always keeping
  the newest `rpKeepFilesNum`. `CN CT/Handlers/Logs/Utils.hs:32-40, 68-103`;
  `CN CT/Handlers/Logs/Rotator.hs:35-67, 113-175`;
  `CN CT/Configuration.hs:83-107, 116-130`. `[F32 · READ · 2/2]`
- It names a connected node by requesting its `NodeInfo` DataPoint and using
  `niName` (`TraceOptionNodeName`, or a host-and-port string built by the node),
  falling back to the connection id. It requests 100 trace objects per request
  and EKG metrics every 1.0 s unless configured otherwise.
  `CN CT/Utils.hs:126-176`; `CN CT/Acceptors/Run.hs:65, 71`;
  `CN cardano-node/src/Cardano/Node/Startup.hs:206-257`;
  `HT L/Types/NodeInfo.hs:18-27`. `[F33 · READ · 2/2]`
- When `TraceOptionNodeName` is absent, the `NodeInfo` fallback name is
  `<full hostname>_<port>` when a `--port` is configured and the bare hostname
  when none is. This hostname is the full `getHostName` result, not cut at the
  first dot, unlike the `host` field of a trace line.
  `CN cardano-node/src/Cardano/Node/Startup.hs:248-265`;
  `HT L/Formatter.hs:49-55`. `[U5 · READ · 2/2]`

#### Metrics

- In the EKG store a metric is named `<TraceOptionMetricsPrefix><name>` plus a
  type suffix: `IntM` becomes a gauge with suffix `_int`; `DoubleM` a text label
  with suffix `_real` holding the rendered double; `CounterM` a counter with
  suffix `_counter` (`Nothing` adds 1, `Just n` adds n); `PrometheusM` a label
  with no suffix holding `{k="v",...} 1`. The shipped prefix is
  `cardano.node.metrics.`. `HT L/Tracer/EKG.hs:31-104`;
  `CN T/DefaultTraceConfig.hs:14`. `[F35, INV-36 · READ · 2/2]`
- The in-process `PrometheusSimple` backend is taken only from the root
  namespace's backends and serves only the path `/metrics`. The exposed name
  replaces space, dash and dot with underscore and drops other characters
  outside `[A-Za-z0-9_]`; `nosuffix` strips `_int`, `_counter`, `_real`; the
  shipped `suffix` keeps them. Gauges and counters get a `# TYPE` line, labels
  starting with `{` are typed `info`, and a `DoubleM` (`_real`) label gets no
  `# TYPE` line, only the optional `# HELP` and the value. The output ends with
  `# EOF`. Applying the rules, `IntM "blockNum"` becomes
  `cardano_node_metrics_blockNum_int` and `Forge.node-is-leader` becomes
  `cardano_node_metrics_Forge_node_is_leader_counter`; these two names are
  derived, not read from a sample. `CN T/API.hs:157-179`;
  `CN T/Tracers/ChainDB.hs:715`; `HT L/Prometheus/Exposition.hs:27-98`;
  `HT L/Prometheus/TCPServer.hs:142-157`. `[F36, INV-36 · INFERRED · 2/2]`
- The EKG store also carries GHC runtime metrics that no tracer produces: the
  node calls `EKG.registerGcMetrics ekgStore`. Their names were not read.
  `CN T/API.hs:113`. `[F34 · READ · 2/2]`

#### Timer-driven streams

- Two message streams are driven by timers, not by chain or peer events.
  `Resources` is emitted every `TraceOptionResourceFrequency` milliseconds
  (default 1000). `LedgerMetrics` is emitted every Nth slot, 700 ms after the
  slot changes, where N defaults to 1 when the node can forge and 0 otherwise.
  A frequency of 0 disables the stream, so a relay emits no `LedgerMetrics`
  unless `TraceOptionLedgerMetricsFrequency` is set. `CN T/API.hs:91-103`;
  `CN T/Tracers/Resources.hs:19-37`; `CN T/Tracers/LedgerMetrics.hs:41-68`.
  `[F38, INV-30 · READ · 2/2]`

#### Documentation and lists of trace messages

- The node binary has a hidden subcommand that generates the documentation of
  all trace messages:
  `cardano-node trace-documentation --config FILE --output-file FILE
  [--output-metric-help FILE] [--output-namespace-list FILE]`.
  `CN T/Documentation.hs:130-173, 178-195`;
  `CN cardano-node/app/cardano-node.hs:38, 57`; `CN Makefile:38-39`.
  `[F39 · READ · 2/2]`
- The generated Markdown lists, per namespace, the doc text, the coded
  severity, privacy and detail level, and for the given config the backends,
  whether it is filtered, and limiters; then metrics with the namespaces that
  dispatch them, datapoints, and the effective configuration. It does not list
  the fields of a message's `data` object.
  `HT L/DocuGenerator.hs:132-146, 198-279, 433-479`;
  `CN T/Documentation.hs:781-805`. `[F40 · READ · 2/2]`
- The generated document is not in the repository at 11.0.1 or 11.1.0. The
  Makefile target writes `doc/new-tracing/tracers_doc_generated.md`, a path that
  exists in neither tree. The published copy lives in the cardano-node-wiki
  repository on branch `main`, which is not tied to a release. The wiki page was
  not read. `CN Makefile:38-39`;
  `git ls-tree -r --name-only 11.0.1 | grep -i -E 'tracers_doc|new-tracing'` is
  empty (same for 11.1.0); `CN cardano-tracer/docs/cardano-tracer.md:453`;
  `HT trace-dispatcher/doc/trace-dispatcher.md:607`. `[F41 · READ · 2/2]`
- A namespace list is committed at `bench/trace-schemas/newNamespaces.txt` with
  668 names. It is the identical blob at 11.0.1 and 11.1.0
  (`1cc179ff52aabc6b158d238ab8bdff370cc3a3fb`) although the tracer source
  changed between the tags, so it is a stale generated artifact and not an
  authority for what is emitted.
  `git show 11.0.1:bench/trace-schemas/newNamespaces.txt | wc -l` = 668;
  `git rev-parse 11.0.1:bench/trace-schemas/newNamespaces.txt
  11.1.0:bench/trace-schemas/newNamespaces.txt`;
  `git diff 11.0.1 11.1.0 -- cardano-node/src/Cardano/Node/Tracing/Tracers/ChainDB.hs`.
  `[F42, INV-09, H09 · READ · 2/2]`
- The repository has tooling that generates one JSON schema per trace message
  and validates a real node log against them (`make trace-schemas-regenerate`,
  `nix run .#validate-trace-log -- --log-file <stdout>`). The generated schema
  directories are git-ignored. Only the envelope schema, the meta schema, the
  namespace list and manual overrides are committed.
  `CN bench/trace-schemas/scripts/schema-gen/README.md:1-27, 76-81`;
  `CN .gitignore:68-69`; `CN Makefile:41-42`;
  `git ls-tree -r --name-only 11.0.1 bench/trace-schemas/` (40 files).
  `[F43 · READ · 2/2]`

### 2.7 What changes at 11.1.0

- Between trace-dispatcher 2.12.1 and 2.13.0 the JSON envelope and the human
  and machine formatters are unchanged. Output-visible changes: namespace
  `Reflection.TracerConfigInfo` becomes `Reflection.TracerInfoConfig`; limiter
  messages gain a `limiter` field at detail DDetailed and above; a dot is
  appended to the metrics prefix when missing; the `NodeStartupInfo` field
  `suiEra` is renamed `suiLatestSupportedEra`.
  `git diff 0af5e41f 3d7aeb85 -- trace-dispatcher/src/Cardano/Logging/Formatter.hs
  trace-dispatcher/src/Cardano/Logging/Types/TraceMessage.hs` (hermod-tracing);
  `HT' trace-dispatcher/CHANGELOG.md` section "2.13.0 -- July 2026".
  `[F44 · READ · 2/2]`
- The node's tracer modules changed substantially between the tags, so the
  message catalogue of the two releases cannot be assumed equal even though the
  framework output format is.
  `git diff --stat 11.0.1 11.1.0 -- cardano-node/src/Cardano/Node/Tracing`
  (20 files; `Tracers/ChainDB.hs` 510 lines, `Tracers/Consensus.hs` 309,
  `Tracers.hs` 206). `[F45 · READ · 2/2]`
- Changes that affect trace output at 11.1.0: the legacy tracing code is
  deleted (13 files, 9,875 lines under `cardano-node/src/Cardano/Tracing`);
  dependencies move to ouroboros-consensus `^>= 4.1`, ouroboros-network
  `^>= 1.2`, cardano-diffusion `^>= 1.1.1`; the ouroboros-network
  `framework-tracing` sublibrary is no longer a dependency; ChainDB gains
  `SnapshotRequestDelayed` / `SnapshotRequestCompleted` and loses the LMDB V1
  traces; `enclosedTime` / `enclosingTime` change to an `{edge: ...}` object;
  `BlockFetch.Decision.PeersFetch.decisions` and
  `Mempool.ManuallyRemovedTxs.txsRemoved` change rendering; new Peras cert and
  vote inbound/outbound tracers appear.
  `git diff --stat 11.0.1 11.1.0 -- cardano-node/src/Cardano/Tracing`;
  `CN' cardano-node/cardano-node.cabal:179-181, 196-197`;
  `git diff 11.0.1 11.1.0 -- cardano-node/src/Cardano/Node/Tracing/Tracers/ChainDB.hs`
  (and `Tracers/Consensus.hs`, `Tracers.hs`). `[INV-44 · READ · 2/2]`
- The fields of the core subset (forge, ChainSync client, BlockFetch client and
  server, AddedToCurrentChain / SwitchedToAFork) do not change between 11.0.1
  and 11.1.0. One change sits in a BlockFetch namespace outside client and
  server: in `BlockFetch.Decision` the `PeersFetch` event keeps the key
  `decisions`, but its value changes from `toJSON xs` /
  `toJSON (Verbose <$> xs)` to `map (forMachine dtal) xs`. `trace-resources`
  leaves the tree as a local package but stays a dependency (`^>= 0.2.4`);
  cardano-recon-framework leaves the tree; cardano-tracer loses RTView. Diff of
  all `"key" .=` lines of `T/Tracers/Consensus.hs` and `T/Tracers/ChainDB.hs`
  between the tags; `CN T/Tracers/Consensus.hs:667-669`;
  `CN' cardano-node/src/Cardano/Node/Tracing/Tracers/Consensus.hs:680`;
  `CN' cardano-node/cardano-node.cabal:179-180, 196-198`; cardano-node commits
  `86ac3bfaa`, `dbf6d5e2d`, `9b9620f73`. `[D01 · READ · 2/2]`
- Between 11.0.1 and 11.1.0 the Peras certificate-DB events are replaced, not
  merely moved. At 11.0.1 the node emits
  `ChainDB.PerasCertDbEvent.AddedPerasCert`, `.IgnoredCertAlreadyInDB`,
  `.OpenedPerasCertDB`, `.ClosedPerasCertDB` and `.AddingPerasCert` (Info,
  except `AddingPerasCert` Debug), and seven `ChainDB.AddPerasCertEvent.*`
  names (`AddedPerasCertToQueue`, `PoppedPerasCertFromQueue`,
  `IgnorePerasCertTooOld`, `PerasCertBoostsCurrentChain`,
  `PerasCertBoostsGenesis`, `PerasCertBoostsBlockNotYetReceived`,
  `ChainSelectionForBoostedBlock`). At 11.1.0 it emits
  `ChainDB.PerasCertDbEvent.AddCert` and `.GarbageCollected`, the new group
  `ChainDB.PerasVoteDbEvent.AddVote` and `.GarbageCollected` (all four Info),
  and the same seven `ChainDB.AddPerasCertEvent.*`. The group name
  `PerasCertDbEvent` is unchanged, and the import moves from
  `Ouroboros.Consensus.Storage.PerasCertDB.Impl` to
  `Ouroboros.Consensus.Storage.PerasCertDB`. `newNamespaces.txt` at 11.1.0
  (lines 173-177) still lists the five old names. This matters only for a
  comparison against 11.1.0.
  `CN T/Tracers/ChainDB.hs:51, 201-204, 3166-3183, 3214-3221`;
  `CN' cardano-node/src/Cardano/Node/Tracing/Tracers/ChainDB.hs:49-50, 184-185, 206-209, 1669-1683, 1703-1717, 2992-2998`;
  `git diff 11.0.1 11.1.0` on that file. `[D3 · READ · 2/2 after ruling]`

---

## 3. What a node emits

Two verifiers returned for this area (45 findings). Counted from their verdict
lists: the first confirmed 39 and corrected 6; the second confirmed 38 and
corrected 7. None was refuted. Where the two gave different corrections, or
only one gave a correction, the item is in section 9. In the second round the
three statements of this section then at 1/2 were re-read (H07 and H05
confirmed, H03 corrected), the disputed items D2, D4, D5 and D6 were ruled on,
and the single-reader items U9 to U20 and U23 were read by two further readers.
They are now in this section. D2 and part of D6 stayed in section 9.1 after
the second round; a third reading settled both and confirmed the H05 parser
details, and they are now in 3.11, 3.12 and 3.13.

### 3.1 The groups

The committed list has 668 names in 20 top-level groups.
`CN bench/trace-schemas/newNamespaces.txt` (counted with `awk -F.`).
`[F42, INV-05 · READ · 2/2]`

| Group | Names | Larger sub-groups |
|---|---|---|
| `Net` | 222 | PeerSelection 70, ConnectionManager 49, InboundGovernor 39, Mux 24, Peers 24, Server 12, AcceptPolicy 3, KeepAliveClient 1 |
| `ChainDB` | 143 | AddBlockEvent 22, LedgerEvent 48, ImmDbEvent 22 |
| `ChainSync` | 64 | Client 14, Remote 32 |
| `TxSubmission` | 59 | TxInbound 9, TxOutbound 3 |
| `Startup` | 41 | DiffusionInit 16 |
| `BlockFetch` | 37 | Client 9, Remote 24 |
| `Forge` | 21 | Loop 19 |
| `StateQueryServer`, `Consensus` | 16 each | |
| `NodeState` | 12 | |
| `RPC`, `Reflection`, `Mempool` | 8 each | |
| `Shutdown` | 5 | |
| `BlockchainTime` | 3 | |
| `Version`, `Resources`, `NodeStartupInfo`, `NodeInfo`, `LedgerMetrics` | 1 each | |

### 3.2 The list is not what the node emits

- cardano-node builds its tracer set three separate times (runtime,
  documentation, config check) and they disagree. The committed list comes from
  the documentation copy. 23 names in it are never emitted as a log message
  under that name: `BlockFetch.Decision.{Accept,Decline,EmptyPeersFetch}`,
  `BlockFetch.Client.ClientMetrics`, `Forge.StateInfo`,
  `Forge.ThreadStats.ForgingStats`, `Net.PeerSelection.Counters.Counters`,
  `Net.PeerSelection.Responder.GovernorState`, `Net.AcceptPolicy.*` (3),
  `ChainDB.AddBlockEvent.IgnoreBlockOlderThanK`,
  `Net.Peers.Ledger.TraceUseLedgerAfter`,
  `Startup.LedgerPeerSnapshot.Incompatible`, `NodeInfo`, `NodeStartupInfo`, and
  seven `NodeState` names. The runtime names are `Forge.StateInfo.StateInfo`,
  `Forge.Stats.ForgingStats`, `Net.PeerSelection.Counters`,
  `BlockFetch.Decision.{PeersFetch,PeerStarvedUs}`. The deduction is from
  comparing the three copies; a 10.6.1 log in the tree shows the runtime names.
  `CN T/Tracers.hs:268-270, 298-301, 605-607`; `CN T/Tracers/KESInfo.hs:130`;
  `CN T/Documentation.hs:184-186, 340-342, 386-388, 605-607, 612-614, 690-695`;
  `CN T/Consistency.hs:135-461`;
  `CN bench/cardano-recon-framework/examples/extracts/ok-3.txt`.
  `[INV-06 · INFERRED · 2/2]`
- About 92 namespaces that the runtime wires are absent from the list:
  `Net.Handshake.{Remote,Local}.{Send,Receive}.*` (20),
  `Net.Mux.{Remote,Local}.Channel.*` (8) and `.Bearer.*` (26), `Net.DNS.*` (4),
  `KeepAlive.Remote.*` (6), `PeerSharing.Remote.*` (6), `txLogic.Remote.*` (2),
  `txCounters.Remote.Counters` (1), `Consensus.KESAgent.*` (13),
  `Net.PeerSelection.ChurnMode.PeerSelection.ChurnMode` (1),
  `Startup.{BlockForgingUpdateError,NetworkConfigUpdateInfo,NetworkConfigUpdateWarning}`
  (3), `Net.ConnectionManager.{Remote,Local}.InboundConnectionNotFound` (2). The
  count is summed from `namespaceFor` literals.
  `CN T/Tracers.hs:155, 334-352, 490-498, 545-578, 660-663`;
  `ON ONf/Network/Mux/Tracing.hs:193-219, 312-320`;
  `ON ONf/Ouroboros/Network/Tracing.hs:68-74`;
  `ON ONt/PeerSelection/RootPeersDNS/DNSActions.hs:58-66`;
  `ON ONt/TxSubmission.hs:48-52, 81-82`;
  `CN T/Tracers/NodeToNode.hs:355-361, 407-413`;
  `CN T/Tracers/Consensus.hs:2209-2307`;
  `CDf cardano-diffusion/tracing/Cardano/Network/Tracing/Churn.hs:23-25`.
  `[INV-07 · INFERRED · 2/2]`
- Inside single `MetaTrace` instances, `namespaceFor` (what is emitted) and
  `allNamespaces` (what is documented and configured) disagree in four places.
  `ChainDB.TraceAddBlockEvent` emits `IgnoreBlockOlderThanImmTip` but declares
  `IgnoreBlockOlderThanK`. `StartupTrace` emits `BlockForgingUpdateError`,
  `NetworkConfigUpdateInfo`, `NetworkConfigUpdateWarning` undeclared and
  declares `LedgerPeerSnapshot.Incompatible` unemitted. `ConnectionManager.Trace`
  emits `InboundConnectionNotFound` undeclared. `TraceLedgerPeers` emits
  `TraceUseLedgerPeers` but declares `TraceUseLedgerAfter`.
  `CN T/Tracers/ChainDB.hs:744-745, 781, 943`;
  `CN T/Tracers/Startup.hs:329, 341, 343, 498`;
  `ON ONf/Ouroboros/Network/Tracing/ConnectionManager.hs:236, 316-336`;
  `ON ONt/PeerSelection.hs:305, 378`. `[INV-08, H09 · READ · 2/2]`

### 3.3 What the shipped configuration prints

- With the shipped mainnet configuration a node prints, of the chain-following
  messages, only: `AddedToCurrentChain` and `SwitchedToAFork` (the first
  rate-limited when it carries no ledger events), `TrySwitchToAFork`, the
  `Ignore*` messages, ChainDB open, init, snapshot and replay messages, and on a
  block producer the Info-and-above `Forge.Loop` messages plus
  `Forge.StateInfo.StateInfo` each slot. All of it is in human format. It does
  not print `ChainSync.Client.DownloadedHeader` or `RolledBack` (group cut-off
  Warning), `BlockFetch.Client.CompletedBlockFetch` (Info under root Notice,
  despite its limiter entry), `BlockFetch.Server.SendBlock`,
  `ChainSync.ServerHeader.Update`, any Mempool or TxSubmission per-transaction
  message, `CopiedBlockToImmutableDB`, `AddedBlockToVolatileDB`,
  `LedgerMetrics`, `Resources`, or the Info-level `Startup.*` facts outside
  `Startup.DiffusionInit`. Derived from the configuration, the static
  severities below and the filter rule.
  `CN configuration/cardano/mainnet-config.yaml:144-256`;
  `HT L/Configuration.hs:250-270, 418-430`. `[INV-41, H04 · INFERRED · 2/2]`
- The whole `ChainDB.AddBlockEvent.AddBlockValidation` sub-tree is silenced by
  that configuration. This includes `InvalidBlock` (static severity Error;
  fields `block`, `error`), `ValidCandidate` (`block` as `"hash@slot"`) and
  `UpdateLedgerDb`. The `ValidCandidate` entry only sets a frequency limit, so
  it inherits the Silence of its parent.
  `CN configuration/cardano/mainnet-config.yaml:196-200`;
  `CN T/Tracers/ChainDB.hs:1287-1303, 1313-1315`;
  `HT L/Configuration.hs:418-430, 258-262`. `[INV-16 · INFERRED · 2/2]`
- A message whose `MetaTrace` instance returns no severity passes the severity
  filter whatever the cut-off and is rendered with `sev` `"Info"`, unless the
  whole tracer is silenced first (which happens when every namespace of the
  tracer is below the cut-off). This applies to
  `ChainDB.AddBlockEvent.IgnoreBlockOlderThanImmTip` (its `severityFor` clause
  only knows the old name), and to every received mini-protocol message of the
  send/receive wrapper (the `"Receive"` clause pattern-matches the send
  constructor) once that tracer has at least one visible namespace.
  `HT L/Configuration.hs:258-264`; `HT L/Formatter.hs:150`;
  `HT L/Tracer/Composed.hs:76-91, 116-130`; `CN T/Tracers/ChainDB.hs:781-812`;
  `ON ONf/Ouroboros/Network/Tracing/Driver.hs:56-64, 109-118`.
  `[INV-43 · INFERRED · 2/2]`
- The 12 `Consensus.KESAgent.ServiceClient*` messages have no static severity,
  so on a node using a KES agent they print with `sev` `"Info"` whatever the
  cut-off. The outer `MetaTrace KESAgentClientTrace` instance has `severityFor`
  clauses only for `KESAgentClientException` (Error) and `KESAgentClientTrace`
  (Info); the inner instance, which assigns a severity per constructor, is
  never consulted. `CN T/Tracers/Consensus.hs:2209-2277, 2293-2301`;
  `CN T/Tracers.hs:334-337`; `HT L/Configuration.hs:262-267`;
  `HT L/Formatter.hs:150`. `[U9 · INFERRED · 2/2]`
- `Net.Peers.Ledger.TraceUseLedgerPeers` has no `severityFor` clause either:
  the clause that exists is keyed by the stale name `TraceUseLedgerAfter`, and
  the catch-all returns no severity. `ON ONt/PeerSelection.hs:304-305, 323-338`;
  `CN T/Tracers.hs:657`. `[U10 · READ · 2/2]`

### 3.4 Shapes used across messages

- Chain positions are rendered in four different shapes: a Point object
  `{"kind":"BlockPoint","slot":n,"headerHash":hex}` or
  `{"kind":"GenesisPoint"}`; a RealPoint object
  `{"kind":"Point","slot":n,"hash":hex}`; text `"<hex>@<slot>"` (or
  `"genesis (origin)"`); and a tip as keys `slot`, `block`, `blockNo` (`block` =
  `"genesis"`, `blockNo` = -1 at genesis). Hashes are full hex at every detail
  level except DMinimal, which keeps the first 7 characters.
  `CN T/Formatting.hs:38-56`; `CN T/Render.hs:100-108, 123-135, 162-184`;
  `CN T/Tracers/Consensus.hs:326-337`. `[INV-11 · READ · 2/2]`
- Peer-labelled events (ChainSync client, BlockFetch client) carry
  `peer: {connectionId: "<show local address> <show remote address>"}`.
  `CN T/Tracers/Consensus.hs:121-126`;
  `ON ONf/Ouroboros/Network/Tracing/ConnectionId.hs:15-20`.
  `[INV-18, H10 · READ · 2/2]`
- `BlockFetch.Decision.PeerStarvedUs` renders `peer` through `ToJSON`
  (`"peer" .= toJSON peer`), not the `connectionId` shape above. So do some
  connection-manager messages (for example `"connectionId" .= toJSON connId`).
  For the connection-manager part the two second-round readers read different
  files: one the new-tracing instances in
  `ON ONf/Ouroboros/Network/Tracing/ConnectionManager.hs:52-170, 380`, the
  other the legacy tracing's instances in
  `CN cardano-node/src/Cardano/Tracing/OrphanInstances/Network.hs:1971-2083`.
  The `ToJSON` shape itself was not read. `CN T/Tracers/Consensus.hs:660-674`.
  `[U15 · READ · 2/2]`

### 3.5 ChainDB

Namespaces below are under `ChainDB.`; fields are at DNormal unless stated.

| Namespace | `kind` | Fields | Severity | Source · tag |
|---|---|---|---|---|
| `AddBlockEvent.AddedToCurrentChain` | `AddedToCurrentChain` | `newtip` (`"hash@slot"`); `newSuffixSelectView` {`blockNo`, `weightBoost`, `kind` `PraosTiebreakerView`, `slotNo`, `issuerHash`, `issueNo`, `tieBreakVRF`}; `oldSuffixSelectView` when present; `events` when not empty. Only at DDetailed: `headers` [{`kind` `ShelleyBlock`, `hash`, `slotNo`, `blockNo` as strings}], `tipBlockHash`, `tipBlockParentHash`, `tipBlockIssuerVKeyHash` | Notice; Critical if a ledger warning event is attached | `CN T/Tracers/ChainDB.hs:598-631, 792-795, 2894-2896`; `CN T/Era/HardFork.hs:356-361`; `CN T/Era/Shelley.hs:1571-1583, 207-216` `[INV-12, H06 · READ · 2/2]` |
| `AddBlockEvent.SwitchedToAFork` | `TraceAddBlockEvent.SwitchedToAFork` | As above plus `reason`. Reason strings include `"extension"`, `"Longer"`, `HigherOCert`, `VRFTiebreak`; a heavier candidate (`Heavier`) is rendered `"HigherOCert"`, the same string as the real operational-certificate tiebreak | Notice (same rule) | `CN T/Tracers/ChainDB.hs:632-667, 458-461, 485-486, 498-503, 792-799` `[INV-13, H06 · READ · 2/2]` |
| `AddBlockEvent.AddedBlockToQueue` | `AddedBlockToQueue` | `block` (point object), then `risingEdge: true` or `queueSize`; two per block | Debug | `CN T/Tracers/ChainDB.hs:563-596, 781-791` `[INV-15 · READ · 2/2]` |
| `AddBlockEvent.AddedBlockToVolatileDB` | `AddedBlockToVolatileDB` | `block` (point object), `blockNo` as a JSON string, `risingEdge`; two per block | Debug | `CN T/Tracers/ChainDB.hs:669-675, 781-791` `[INV-15 · READ · 2/2]` |
| `AddBlockEvent.PoppedBlockFromQueue`, `TryAddToCurrentChain`, `StoreButDontChange`, `ChangingSelection` | see the first bullet below | `block` (point object) | Debug | `CN T/Tracers/ChainDB.hs:563-596, 781-791` `[INV-15 · READ · 2/2]` |
| `AddBlockEvent.TrySwitchToAFork`, `IgnoreBlockAlreadyInVolatileDB`, `IgnoreInvalidBlock` | see the first bullet below | `block` (point object); `IgnoreInvalidBlock` adds `reason` | Info | `CN T/Tracers/ChainDB.hs:563-596, 781-791` `[INV-15 · READ · 2/2]` |
| `CopyToImmutableDBEvent.CopiedBlockToImmutableDB` | | a key named `slot` whose value is a Point object (`kind`, `slot`, `headerHash`) | Debug | `CN T/Tracers/ChainDB.hs:1113-1117, 1125-1126` `[INV-17 · READ · 2/2]` |
| `GCEvent.*` | | `slot` as `{"kind":"SlotNo","slot":n}` | | `CN T/Tracers/ChainDB.hs:1150-1156`; `CN T/Formatting.hs:33-36` `[INV-17 · READ · 2/2]` |
| `OpenEvent.OpenedDB`, `ClosedDB` | `ClosedDB` uses `TraceOpenEvent.ClosedDB` | `immtip` and `tip` as Point objects | | `CN T/Tracers/ChainDB.hs:1359-1383` `[INV-17 · READ · 2/2]` |
| `InitChainSelEvent.*` | `Follower.StartedInitChainSelection`, `Follower.InitialChainSelected` | | | `CN T/Tracers/ChainDB.hs:1194-1197` `[INV-17 · READ · 2/2]` |

- `kind` strings in the add-block group are irregular: `PoppedBlockFromQueue`,
  `TrySwitchToAFork`, `ChangingSelection` and `SwitchedToAFork` carry a
  `TraceAddBlockEvent.` prefix; the other messages do not.
  `CN T/Tracers/ChainDB.hs:563-596, 632-667`. `[INV-13 · READ · 2/2]`
- `AddedToCurrentChain` / `SwitchedToAFork` are emitted once per
  chain-selection change (`SwitchedToAFork` when the rollback is greater than
  0), not once per block.
  `OC ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:931-939`.
  `[INV-14 · READ · 2/2]`
- The `block` key has two object shapes in the add-block messages.
  `IgnoreBlockOlderThanImmTip`, `IgnoreBlockAlreadyInVolatileDB`,
  `IgnoreInvalidBlock`, `AddedBlockToQueue`, `PoppedBlockFromQueue`,
  `StoreButDontChange`, `TryAddToCurrentChain`, `TrySwitchToAFork` and
  `AddedBlockToVolatileDB` carry a `RealPoint`, rendered
  `{"kind":"Point","slot":<n>,"hash":"<hex>"}`. Only `ChangingSelection`
  carries a `Point`, rendered
  `{"kind":"BlockPoint","slot":<n>,"headerHash":"<hex>"}`, or
  `{"kind":"GenesisPoint"}` at genesis. So the hash key is `hash` in one shape
  and `headerHash` in the other, and the `kind` strings differ. Nested messages
  under the same namespace use a third shape:
  `PipeliningEvent.SetTentativeHeader`, `.TrapTentativeHeader`,
  `.OutdatedTentativeHeader` and `AddBlockValidation.ValidCandidate` render
  `block` as the string `<hash>@<slot>`, while `AddBlockValidation.InvalidBlock`
  uses the RealPoint object.
  `OC ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Types.hs:877-906, 934`;
  `CN T/Formatting.hs:38-56`;
  `CN T/Tracers/ChainDB.hs:563-596, 671-675, 983, 987, 990, 1289, 1293`;
  `CN T/Render.hs:129-135`;
  `CN bench/cardano-recon-framework/examples/extracts/ok-2.txt:2`, `ok-3.txt`.
  `[D5 · READ · 2/2 after ruling]`
- `LedgerDB.ReplayedBlock` events (nested as `ChainDB.TraceLedgerDBEvent`,
  `LedgerDB.LedgerReplayEvent`, `LedgerDB.TraceReplayProgressEvent`) are
  filtered out of the `ChainDB` tracer and handled by a separate
  `ChainDB.ReplayBlock` tracer, where `withReplayedBlock` turns them into
  `ReplayBlockStats` progress records; the raw events are not re-emitted.
  `CN T/Tracers.hs:126-140, 173-175`;
  `CN T/Tracers/BlockReplayProgress.hs:92-121`. `[U11 · READ · 2/2]`

### 3.6 ChainSync

| Namespace | Fields | Severity | Source · tag |
|---|---|---|---|
| `ChainSync.Client.DownloadedHeader` | `peer`, `slot`, `block` (header hash hex), `blockNo`; once per header per upstream peer | Info | `CN T/Tracers/Consensus.hs:230-302, 326-337, 370-401`; `OC .../MiniProtocol/ChainSync/Client.hs:1452, 1463, 1946` `[INV-18 · READ · 2/2]` |
| `ChainSync.Client.RolledBack` | `peer`, `tip` as a Point object | Notice | same `[INV-18 · READ · 2/2]` |
| `ChainSync.Client.ValidatedHeader` | `peer`, `headerHash` | Debug | same `[INV-18 · READ · 2/2]` |
| `ChainSync.Client.FoundIntersection`, `Exception`, `Termination` | `peer`; `Exception` adds the exception text, `Termination` adds `reason` | Info, Warning, Notice | same `[INV-18 · READ · 2/2]` |
| The other eight client messages (forecast horizon, LoP token, jumping, draining) | `peer` | Debug | same `[INV-18 · READ · 2/2]` |
| `ChainSync.ServerHeader.Update` | `kind` `ChainSyncServer.Update`, `peer`, `tip` {`slot`, `block`, `blockNo`}, either `addBlock` or `rollBackTo` (`"hash@slot"`), `blockingRead` (bool), `risingEdge: true` on the rising edge. Emitted twice per header served | Info rising, Debug falling | `CN T/Tracers/Consensus.hs:463-501`; `CN T/Tracers.hs:217-234, 357-361`; `OC ouroboros-consensus-diffusion/.../Node/Tracers.hs:68-69`; `OC .../MiniProtocol/ChainSync/Server.hs:132, 141` `[INV-19 · READ · 2/2]` |
| `ChainSync.ServerBlock.Update` | the same without `peer` | | same `[INV-19 · READ · 2/2]` |
| `ChainSync.Remote.{Send,Receive}.*` | only {`kind` `Send` or `Recv`, `msg` {`kind` `Msg...`, `agency`}} plus `peer`. No slot and no hash at any detail level | | `CN T/Tracers/NodeToClient.hs:28-65`; `ON ONf/Ouroboros/Network/Tracing/Driver.hs:23-54` `[INV-20 · READ · 2/2]` |

### 3.7 BlockFetch

| Namespace | Fields | Severity | Source · tag |
|---|---|---|---|
| `BlockFetch.Client.CompletedBlockFetch` | `peer`, `kind`, `block` (hash hex or `"Genesis"`), `size` (bytes), `delay` (Double seconds). No slot or block number | Info | `CN T/Tracers/Consensus.hs:763-834` `[INV-21 · READ · 2/2]` |
| `BlockFetch.Client.SendFetchRequest` | `peer`, `head` (hash), `length`; `deltaq` at DDetailed or above | Info | same `[INV-21 · READ · 2/2]` |
| `BlockFetch.Client.AddedFetchRequest`, `AcknowledgedFetchRequest`, `StartedFetchBatch`, `CompletedFetchBatch`, `RejectedFetchBatch` | `peer`, `kind` only | Info | same `[INV-21 · READ · 2/2]` |
| `BlockFetch.Client.ClientTerminating` | `peer`, `outstanding` | Notice | same `[INV-21 · READ · 2/2]` |
| `BlockFetch.Decision.PeersFetch` | `kind` spelled `PeerFetch`, `decisions`. The documented `Accept` / `Decline` / `EmptyPeersFetch` belong to a list type the runtime tracer no longer carries | Debug | `OC ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/Tracers.hs:70`; `CN T/Tracers.hs:241-244, 364-365`; `CN T/Tracers/Consensus.hs:644-674, 676-756`; `CN T/Documentation.hs:311-314` `[INV-22 · READ · 2/2]` |
| `BlockFetch.Decision.PeerStarvedUs` | `peer` | Info | same `[INV-22 · READ · 2/2]` |
| `BlockFetch.Server.SendBlock` | `kind` `BlockFetchServer`, `peer`, `block` (header hash hex or `"GenesisHash"`); once per block sent to a downstream peer. Counter `served.block`; a metrics-only fold produces gauge `served.block.latest` | Info | `CN T/Tracers/Consensus.hs:883-952`; `CN T/Tracers.hs:261-266, 369-371`; `OC .../MiniProtocol/BlockFetch/Server.hs:144` `[INV-23 · READ · 2/2]` |
| `BlockFetch.Remote.*.Block` | `blockHash`, `blockSize`, and above DMinimal `txIds`. `RequestRange` renders no range | | `CN T/Tracers/NodeToNode.hs:49-86` `[INV-20 · READ · 2/2]` |

- `SendFetchRequest.length` is the block number of the fragment's last header
  minus that of its first, plus 1 (0 for an empty fragment). It is not a count
  of entries. `CN T/Tracers/Consensus.hs:769-787`. `[U17 · READ · 2/2]`

### 3.8 Forge and KES

| Namespace | Fields | Severity | Source · tag |
|---|---|---|---|
| `Forge.Loop.StartLeadershipCheck`, `NodeNotLeader`, `NodeIsLeader` | `slot` only | Info | `CN T/Tracers/Consensus.hs:1309-1442, 1572-1634` `[INV-26 · READ · 2/2]` |
| `Forge.Loop.LedgerState`, `LedgerView` | `slot` only | Debug | same `[INV-26 · READ · 2/2]` |
| `Forge.Loop.BlockContext` | `current slot` (a key with a space), `tip` (`"hash@slot"`), `tipBlockNo` | Debug | same `[INV-26 · READ · 2/2]` |
| `Forge.Loop.ForgedBlock` | `slot`, `block` (hash hex), `blockNo`, `blockPrev` (hash hex or `"GenesisHash"`) | Info | `CN T/Tracers/Consensus.hs:1388-1398` `[INV-27, H07 · READ · 2/2]` |
| `Forge.Loop.AdoptedBlock` | `slot`, `blockHash`, `blockSize`; `txIds` only at DDetailed | Info | `CN T/Tracers/Consensus.hs:1410-1432` `[INV-27, H07 · READ · 2/2]` |
| `Forge.Loop.DidntAdoptBlock`, `NoLedgerState`, `NoLedgerView` | `slot` only (no hash) | Error | `CN T/Tracers/Consensus.hs:1309-1442, 1572-1634` `[INV-26, INV-27 · READ · 2/2]` |
| `Forge.Loop.BlockFromFuture`, `SlotIsImmutable` | `current slot` and `tip` (a slot number); `slot`, `tip`, `tipBlockNo` | Error | same `[INV-26 · READ · 2/2]` |
| `Forge.Loop.NodeCannotForge`, `ForgedInvalidBlock` | `slot`, `reason` | Error | same `[INV-26 · READ · 2/2]` |
| `Forge.Loop.ForgeStateUpdateError` | `slot`, `reason`; privacy Confidential | Critical | same `[INV-26 · READ · 2/2]` |
| `Forge.Loop.ForgeTickedLedgerState`, `ForgingMempoolSnapshot` | | Debug | same `[INV-26 · READ · 2/2]` |
| `Forge.Loop.AdoptionThreadDied` | | Error | same `[INV-26 · READ · 2/2]` |
| `Forge.StateInfo.StateInfo` | `credentials`, `kind` `KESInfo`, `startPeriod`, `endPeriod`, `evolution`. When 7 or fewer periods remain the kind is `ExpiryLogMessage` with an extra `keyExpiresIn`. Once per slot per forging credential | Info; Warning at 7 or fewer remaining; Alert at 1 or fewer | `CN T/Tracers/KESInfo.hs:60-86, 110-120, 129-150`; `CN T/Tracers/Consensus.hs:92-94`; `CN T/Tracers.hs:268-271, 372-373`; `OC ouroboros-consensus/.../Block/Forging.hs:221`; `OC .../NodeKernel.hs:641-651` `[INV-28, H08 · READ · 2/2]` |
| `Forge.Stats.ForgingStats` | `kind` `ForgingStats`; `nodeCannotForge`, `nodeIsLeader`, `blocksForged`, `slotsMissed` as JSON strings; once per leadership check; gauges of the same four names | | `CN T/Tracers/ForgingStats.hs:41-56, 83-92` `[INV-29 · READ · 2/2]` |

- Kinds in `Forge.Loop` are the constructor names with the `Trace` prefix
  (`TraceStartLeadershipCheck`, `TraceForgedBlock`, ...).
  `CN T/Tracers/Consensus.hs:1309-1442`. `[INV-26 · READ · 2/2]`
- Further `Forge.Loop` fields, each next to `kind`: `ForgeTickedLedgerState`
  {`slot`, `prev`}, `ForgingMempoolSnapshot` {`slot`, `prev`, `mempoolHash`,
  `mempoolSlot`}, `AdoptionThreadDied` {`slot`, `blockHash`, `blockSize`}.
  `CN T/Tracers/Consensus.hs:1376-1391, 1433-1442`. `[U19 · READ · 2/2]`
- `blockSize` in `AdoptedBlock` is an estimate computed from the header (7 + 1
  + header size + declared body size, + 2 for the hard-fork wrapper), not the
  wire size. `CN T/Tracers/Consensus.hs:1420, 1431`;
  `OC ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Node/Serialisation.hs:135-146`;
  `OC ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:254-260`.
  `[H07 · READ · 2/2]`
- Per slot the forging loop traces, in order: `StartLeadershipCheck`,
  `BlockContext`, (`No`)`LedgerState`, (`No`)`LedgerView`, then
  `ForgeStateUpdateError` / `NodeCannotForge` / `NodeNotLeader` /
  `NodeIsLeader`, `ForgeTickedLedgerState`, `ForgingMempoolSnapshot`,
  `ForgedBlock`, then `DidntAdoptBlock` / `ForgedInvalidBlock` /
  `AdoptedBlock`.
  `OC ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs`
  trace sites at lines 568-790. `[INV-27 · READ · 2/2]`
- The KES field names do not say what they hold, at both 11.0.1 and 11.1.0:
  `endPeriod` holds the current KES period (evolution + start) and `evolution`
  holds the certificate's end period. A faithful reproduction has to copy the
  mislabelling. The message also sets gauges
  `operationalCertificateStartKESPeriod`, `operationalCertificateExpiryKESPeriod`,
  `currentKESPeriod`, `remainingKESPeriods`.
  `CN T/Tracers/KESInfo.hs:70-72, 78-79, 110-120` (same lines at `CN'`).
  `[INV-28, H08 · READ · 2/2]`
- KES and operational-certificate failures appear as
  `Forge.Loop.ForgeStateUpdateError.reason` {`kind` `KESCouldNotEvolve` or
  `KESKeyAlreadyPoisoned`, `kesInfo`, `targetPeriod`},
  `Forge.Loop.NodeCannotForge.reason` {`kind`
  `PraosCannotForgeKeyNotUsableYet`, `currentKesPeriod`,
  `opCertStartingKesPeriod`}, and as header-validation error objects with kinds
  such as `KESBeforeStartOCERT`, `InvalidSignatureOCERT`,
  `InvalidKesSignatureOCERT`, `NoCounterForKeyHashOCERT`.
  `CN T/Tracers/KESInfo.hs:170-182`; `CN T/Era/Shelley.hs:833-885, 1278-1323`.
  `[INV-29 · READ · 2/2]`
- On the `ForgeStateUpdateError` path the gauge `Forge.StateUpdateError` is set
  to the slot number. Only when the error carries KES info,
  `operationalCertificateStartKESPeriod` and
  `operationalCertificateExpiryKESPeriod` are set to the certificate's periods
  and `currentKESPeriod` and `remainingKESPeriods` are set to 0.
  `CN T/Tracers/Consensus.hs:1519-1535`. `[U20 · READ · 2/2]`
- In the 10.6.1 sample log all 13 lines with a `credentials` key are
  `Forge.StateInfo.StateInfo` lines; no `Forge.Loop` line has one. For 11.0.1
  see the next bullet.
  `CN bench/cardano-recon-framework/examples/extracts/ok-3.txt`.
  `[INV-45 · READ · 2/2]`
- `Forge.Loop` events carry no `credentials` key at 11.0.1. The runtime wiring
  strips the label before tracing
  (`Tracer (\(Consensus.TraceLabelCreds _ x) -> traceWith forgeTr x)`, the only
  use of `forgeTr`; the same for `forgeStatsTr`). The formatting instance
  `LogFormatting (TraceLabelCreds a)` does add `"credentials"`, but it is
  applied only where a tracer is typed `TraceLabelCreds …`, which in the new
  tracing is `forgeKESInfoTr` alone. So only `Forge.StateInfo.StateInfo` keeps
  the key. `CN T/Tracers.hs:268-271, 293-296, 372-373, 384-387`;
  `CN T/Tracers/Consensus.hs:92-94`; `CN T/Tracers/KESInfo.hs:31-51, 130`.
  `[D4 · READ · 2/2 after ruling]`

### 3.9 Mempool and TxSubmission

| Namespace | Fields | Severity | Source · tag |
|---|---|---|---|
| `Mempool.AddedTx` | `kind` `TraceMempoolAddedTx`; `tx` {`txid`; `tx` only at DDetailed}; `mempoolSize` {`numTxs`, `bytes`} | Info | `CN T/Tracers/Consensus.hs:1109-1167, 1202-1229`; `CN T/Era/Shelley.hs:92-99` `[INV-24 · READ · 2/2]` |
| `Mempool.RejectedTx` | `tx`, `mempoolSize`; `err` and `errdetails` at DDetailed or above | Info | same `[INV-24 · READ · 2/2]` |
| `Mempool.RemoveTxs` | `txs` [{`tx`; `err` only at DDetailed or above}], `mempoolSize` | Info | same `[INV-24 · READ · 2/2]` |
| `Mempool.ManuallyRemovedTxs` | `txsRemoved`, `txsInvalidated`, `mempoolSize` | Warning | same `[INV-24 · READ · 2/2]` |
| `Mempool.Synced`, `SyncNotNeeded`, `AttemptAdd`, `TipMovedBetweenSTMBlocks` | `enclosingTime`; `tip` as a Point object; `tx`; none | Debug | same `[INV-24 · READ · 2/2]` |
| `TxSubmission.TxInbound.Collected` | `peer`, `count`; `txIds` at DDetailed | Debug | `ON ONt/TxSubmission/Inbound.hs:17-122`; `CN T/Tracers.hs:273-281` `[INV-25 · READ · 2/2]` |
| `TxSubmission.TxInbound.Processed` | `peer`, `accepted`, `rejected` | Debug | same `[INV-25 · READ · 2/2]` |
| `TxSubmission.TxInbound.AddedToMempool`, `RejectedFromMempool` | `peer`, `count`, `dt`; `txIds` at DDetailed | Debug | same `[INV-25 · READ · 2/2]` |
| `TxSubmission.TxInbound.CanRequestMoreTxs`, `CannotRequestMoreTxs`, `Error`, `Decision`, `Terminated` | `count`; `count`; `error`; `decision`; none | Debug; `Terminated` Notice | same `[INV-25 · READ · 2/2]` |
| `TxSubmission.TxOutbound.RecvMsgRequest`, `SendMsgReply`, `ControlMessage` | `txIds` at DDetailed; `txs` at DDetailed; `kind` = `TraceControlMessage` + show of the message | Info | `ON ONt/TxSubmission/Outbound.hs:18-49` `[INV-25 · READ · 2/2]` |
| `TxSubmission.Remote.*` | `txIds` only on `RequestTxs` and `txs` on `ReplyTxs`, both as Haskell `show` text | | `CN T/Tracers/NodeToNode.hs:179-212` `[INV-20 · READ · 2/2]` |

- `AddedTx`, `RejectedTx` and `AttemptAdd` are per transaction. The shipped
  configuration silences the whole Mempool group.
  `CN configuration/cardano/mainnet-config.yaml:220-221, 252-256`.
  `[INV-24 · READ · 2/2]`
- `Mempool.AddedTx` always emits the `tx` object. The inner `tx` (the condensed
  transaction, next to `txid`) appears only when the detail level is exactly
  DDetailed, not at DMaximum. `CN T/Tracers/Consensus.hs:1109-1114`;
  `CN T/Era/Shelley.hs:95-100`; `CN T/Era/Byron.hs:119-123`.
  `[U18 · READ · 2/2]`

### 3.10 Timers, startup, shutdown, node state

- `LedgerMetrics` (namespace exactly `LedgerMetrics`) renders `kind`, `slot`,
  `utxoSize`, `delegMapSize`, `chainDensity`; severity Info; gauges `utxoSize`
  and `delegMapSize`. Leadership-check messages therefore no longer carry
  `utxoSize` / `delegMapSize` / `chainDensity`.
  `CN T/Tracers/LedgerMetrics.hs:135-168`; `CN T/Tracers.hs:109-110`;
  `CN T/Tracers/Consensus.hs:1309-1313`. `[INV-30 · READ · 2/2]`
- `Resources` (namespace exactly `Resources`) renders `kind` `ResourceStats`
  and `CentiCpu`, `CentiGC`, `CentiMut`, `GcsMajor`, `GcsMinor`, `Alloc`,
  `Live`, `Heap`, `RSS`, `CentiBlkIO`, `NetRd`, `NetWr`, `FsRd`, `FsWr`,
  `Threads`; severity Info. Gauges: `Stat.cputicks`, `RTS.gcticks`,
  `RTS.mutticks`, `RTS.gcMajorNum`, `RTS.gcMinorNum`, `RTS.alloc`,
  `RTS.gcLiveBytes`, `RTS.gcHeapBytes`, `Mem.resident`, `Stat.blkIOticks`,
  `Stat.netRd`, `Stat.netWr`, `Stat.fsRd`, `Stat.fsWr`, `RTS.threads`. The
  shipped configuration silences the message, not the gauges.
  `CN trace-resources/src/Cardano/Logging/Resources/Types.hs:102-161`;
  `CN T/Tracers/Resources.hs:19-37`;
  `CN configuration/cardano/mainnet-config.yaml:125, 238-239`.
  `[INV-31, H11 · READ · 2/2]`
- Startup has 27 emitted names plus 16 under `Startup.DiffusionInit`. Every
  Startup message is Info unless listed. Error: `SocketConfigError`,
  `NetworkConfigUpdateError`, `RpcConfigUpdateError`, `RpcForceDisabled`,
  `BlockForgingUpdateError`, `BlockForgingBlockTypeMismatch`. Notice:
  `NetworkConfigUpdate`, `RpcConfigUpdate`, `LedgerPeerSnapshot`. Warning (six):
  `NetworkConfigUpdateWarning`, `NetworkConfigUpdateUnsupported`,
  `NonP2PWarning`, `WarningDevelopmentNodeToNodeVersions`,
  `WarningDevelopmentNodeToClientVersions`, `MovedTopLevelOption`.
  `Startup.Common` renders `configPath`, `networkMagic`, `protocol`, `version`,
  `commit`, `nodeStartTime`. `Startup.ShelleyBased` renders `era`,
  `systemStartTime`, `slotLength`, `epochLength`, `slotsPerKESPeriod` (strings).
  `CN T/Tracers/Startup.hs:153-299, 313-387`; `ON ONt/PeerSelection.hs:99+`.
  `[INV-32 · READ · 2/2]`
- Shutdown has `Requested`, `Requesting` (`reason`), `ArmedAt` (`limit`) at
  Warning, and `Abnormal`, `UnexpectedInput` at Error (both with kind
  `AbnormalShutdown`). `Version.NodeVersion` has no `kind` key.
  `CN T/Tracers/Shutdown.hs:25-73`; `CN T/Tracers/NodeVersion.hs:62-103`.
  `[INV-32 · READ · 2/2]`
- Of the 12 `NodeState` names only `NodeTracingOnlineConfiguring`,
  `NodeTracingForwardingInterrupted`, `PrometheusSimple.Start` / `Stop` and
  `NodeKernelOnline` are sent to the log tracer. `OpeningDbs`, `NodeReplays`,
  `NodeInitChainSelection`, `NodeAddBlock` (which holds the sync percentage),
  `NodeStartup` and `NodeShutdown` are sent only to the `NodeState` data point;
  `NodeTracingFailure` has no trace site. `NodeInfo` and `NodeStartupInfo` are
  data points too. Data points are not log lines.
  `CN T/Tracers.hs:94-104, 173-175, 181-188`; `CN T/API.hs:87, 133, 162-166`;
  `CN cardano-node/src/Cardano/Node/Run.hs:287, 333`;
  `CN T/StateRep.hs:254-336`. `[INV-33, INV-06 · READ · 2/2]`

### 3.11 Net

- Peer selection: `Net.PeerSelection.Selection` has 61 documented names, mostly
  Info. Notice: `LocalRootPeersChanged`, `TargetsChanged`,
  `UseBootstrapPeersChanged`, `ChurnTimeout`. Debug: `PeerShareRequests`,
  `PeerShareResults`. Warning: `DemoteLocalAsynchronous`,
  `BootstrapPeersFlagChangedWhilstInSensitiveState`. Error:
  `PublicRootsFailure`, `VerifyPeerSnapshot`, `OutboundGovernorCriticalFailure`
  and the `CoolingToColdTimeout` variants. `Net.PeerSelection.Counters` (Debug)
  renders `kind` `PeerSelectionCounters` and 34 integer fields in lower camel
  case except one spelled `ActiveBootstrapPeersDemotions`, and sets 42
  `peerSelection.*` gauges. All fields are node-internal.
  `ON ONt/PeerSelection/Governor/TracePeerSelection.hs` (`severityFor`
  clauses); `ON ONt/PeerSelection/Governor/PeerSelectionCounters.hs:29-59,
  66-125, 130`;
  `CDf cardano-diffusion/tracing/Cardano/Network/Tracing/PeerSelectionCounters.hs:20-38`.
  `[INV-34 · READ · 2/2]`
- Connection manager messages (`Net.ConnectionManager.Remote.*` and
  `.Local.*`, 25 emitted names each) render connection facts only:
  `remoteAddress` {`addr`, `port`} or `connectionId`, `provenance`,
  `diffusionMode`, `reason`, `state`. `ConnectionHandler.*` render
  `HandshakeSuccess` (`versionNumber`, `agreedOptions`), `HandshakeClientError`
  / `ServerError` (`reason`), `Error` (`context`, `reason`, `command`).
  Severities: Debug for `IncludeConnection`, `UnregisterConnection`, `Connect`,
  `TerminatingConnection`, `TerminatedConnection`, `ConnectionNotFound`,
  `ConnectionCleanup`, `ConnectionTimeWait`; Notice for `PruneConnections`;
  Error for `UnexpectedlyFalseAssertion`; most of the rest Info (the full list,
  with the exceptions, is in the next bullet). Gauges
  `connectionManager.fullDuplexConns`,
  `duplexConns`, `unidirectionalConns`, `inboundConns`, `outboundConns` come
  only from the remote tracer. Inbound governor gauges are
  `inboundGovernor.idle/cold/warm/hot` and `localInboundGovernor.*`.
  `ON ONf/Ouroboros/Network/Tracing/ConnectionManager.hs:36-232, 234-281`;
  `ON ONf/Ouroboros/Network/Tracing/InboundGovernor.hs:32-70`;
  `CN T/Tracers.hs:615-618, 645-648`. `[INV-35 · READ · 2/2]`
- The full severity list of that group, with the exceptions to "Info for the
  rest". Under `Net.ConnectionManager.Remote` and `.Local`: Debug for
  `IncludeConnection`, `UnregisterConnection`, `Connect`,
  `TerminatingConnection`, `TerminatedConnection`, `ConnectionNotFound`,
  `ConnectionCleanup`, `ConnectionTimeWait`; Info for `ConnectError`,
  `Shutdown`, `ConnectionExists`, `ForbiddenConnection`, `ConnectionFailure`,
  `ForbiddenOperation`, `ConnectionTimeWaitDone`, `ConnectionManagerCounters`,
  `State`; Notice for `PruneConnections`; Error for
  `UnexpectedlyFalseAssertion`. `ConnectionHandler.*` is delegated to the
  handler's own instance: `HandshakeSuccess` Info, `HandshakeQuery` Info (this
  message also exists), `HandshakeClientError` Notice, not Info,
  `HandshakeServerError` Info, and `Error` Critical when the command is
  `ShutdownNode` and Info when it is `ShutdownPeer` or when no message is
  supplied. `InboundConnectionNotFound` has a `namespaceFor` clause but no
  `severityFor` clause, and it is absent from `allNamespaces` and from the
  documentation clauses. So it has no severity: it passes the severity filter
  at any cut-off unless the whole tracer is silent, and prints `sev` `"Info"`.
  `Net.ConnectionManager.Transition.Transition` is Debug. One detail has the
  third reading as its only reader: the delegation applies only when a message
  is supplied, which is the case for every traced message
  (`HT L/Trace.hs:188-192`); asked without a message, as the silent-tracer
  check does (`HT L/Configuration.hs:120-128`), the outer instance answers Info
  for every `ConnectionHandler.*` name (line 267), `HandshakeClientError`
  included.
  `ON ONf/Ouroboros/Network/Tracing/ConnectionManager.hs:234-281, 283-304, 316-337, 340-354, 389-394`;
  `HT L/Configuration.hs:262-267`; `HT L/Formatter.hs:150`.
  `[D6 · READ · 2/2 after ruling]`
- `Net.ConnectionManager.Transition`, `Net.InboundGovernor.Transition` and
  `Net.Server.{Remote,Local}` are separate runtime tracers. No finding in this
  report describes their fields; that part is a statement about this report,
  and the two readers confirmed the source part only.
  `CN T/Tracers.hs:622, 627, 642, 652`. `[U14 · READ · 2/2]`

### 3.12 Metrics a comparison could use

- The chain-position metrics come from `AddedToCurrentChain` and
  `SwitchedToAFork`: `blockNum` (IntM, block number of the new tip), `slotNum`
  (IntM, slot of the new tip), `epoch` (IntM), `slotInEpoch` (IntM), `density`
  (DoubleM), `tipBlock` (PrometheusM with labels `hash`, `parent_hash` and
  `issuer_verification_key_hash`; on `SwitchedToAFork` the third label is named
  `issuer_VKey_hash`), and `forks` (CounterM, `SwitchedToAFork` only). The
  in-source help text calls `slotNum` and `blockNum` the number of slots or
  blocks in the chain fragment, which is not what the code computes.
  `CN T/Tracers/ChainDB.hs:704-739, 834-889, 2926-2973`.
  `[INV-38 · READ · 2/2]`
- The `tipBlock` label `parent_hash` comes from `tipBlockParentHash`, which is
  the head hash of the old fragment (`AF.headHash oldFrag`). So on a fork
  switch it is the previous tip, not the new tip's parent.
  `CN T/Tracers/ChainDB.hs:704-739, 2919-2943`. `[U16 · READ · 2/2]`
- Forge counters `Forge.about-to-lead`, `Forge.node-is-leader`,
  `Forge.node-not-leader`, `Forge.forged`, `Forge.adopted`,
  `Forge.didnt-adopt`, `Forge.forged-invalid`, `Forge.could-not-forge`,
  `Forge.slot-is-immutable`, `Forge.block-from-future`,
  `Forge.adoption-thread-died`, and gauge `forgedSlotLast`. Mempool gauges
  `txsInMempool`, `mempoolBytes`, `txsSyncDuration` and counters
  `txsProcessedNum`, `txsMempoolTimeoutSoft`, `txsSyncDurationTotal`. Block
  fetch `blockfetchclient.blockdelay` (DoubleM), `blockfetchclient.blocksize`
  (IntM), `blockfetchclient.lateblocks` (CounterM, delay above 5 s),
  `blockfetchclient.blockdelay.cdfOne/cdfThree/cdfFive` (DoubleM).
  `served.block`, `served.header`, `ChainSync.HeadersServed` (CounterM),
  `served.block.latest` (IntM). `submissions.submitted/accepted/rejected`
  (CounterM). `GSM.state` (IntM: 0 PreSyncing, 1 Syncing, 2 CaughtUp).
  `blockReplayProgress` (DoubleM). `forging_enabled`, `node.start.time` (IntM).
  Documented but never emitted at 11.0.1: `connectedPeers` and
  `connectionManager.prunableConns`.
  `CN T/Tracers/Consensus.hs:476-477, 533-550, 890-891, 926-927, 1169-1200,
  1519-1570, 1964-1975, 743-746`; `CN T/Tracers.hs:224-229`;
  `CN T/Tracers/BlockReplayProgress.hs:71-72`; `CN T/Tracers/Startup.hs:300-311`;
  `ON ONt/TxSubmission/Inbound.hs:82-90`;
  `ON ONf/Ouroboros/Network/Tracing/ConnectionManager.hs:181-197, 306-313`.
  `[INV-39 · READ · 2/2]`
- The `blockfetchclient.*` metrics come from a stateful fold over
  `CompletedBlockFetch` events: a slot map trimmed once it exceeds 1080
  entries, three CDF counters (1 s, 3 s and 5 s), a 45-sample warm-up before
  the CDF values are traced, and a start-up guard that skips a sample while the
  slot map is empty and the block's forge delay exceeds 20 s. The guard is a
  condition on the forge delay, not a 20-second timer.
  `CN T/Tracers/Consensus.hs:513-550, 571-637`. `[U12 · READ · 2/2]`
- `Version.NodeVersion` sets the metrics `cardano_version_major` / `minor` /
  `patch`, `haskell_compiler_major` / `minor` / `patch` and
  `cardano_build_info` (a labelled metric).
  `CN T/Tracers/NodeVersion.hs:74-86, 110-129`. `[U13 · READ · 2/2]`
- The counter `txsMempoolTimeoutHard` is not in the list above, because the new
  tracing does not emit it at 11.0.1. ouroboros-network defines and documents
  it: `asMetrics` of `instance LogFormatting Mux.Trace` yields it for a
  `Mux.TraceExceptionExit` whose exception text starts with
  `ExnMempoolTimeout `. But the node's mux tracers carry
  `Mux.WithBearer (ConnectionId addr) Mux.Trace`, and the only
  `LogFormatting (Mux.WithBearer peer tr)` instance defines `forMachine` and
  `forHuman` and no `asMetrics`. So the class default `[]` applies and the
  metrics formatter receives no metric. Neither ouroboros-network at the pinned
  revision nor cardano-node at 11.0.1 has another `LogFormatting` instance for
  `WithBearer`. Only the legacy tracing increments the counter, as
  `cardano.node.metrics.txsMempoolTimeoutHard`; the new mempool tracer has only
  `txsMempoolTimeoutSoft`.
  `ON ONf/Network/Mux/Tracing.hs:28-35, 345-359, 451-460, 539-540`;
  `HT L/Types.hs:152-169`; `HT L/Formatter.hs:59-71`;
  `ON ouroboros-network/lib/Ouroboros/Network/Diffusion/Types.hs:189-190, 213-214`;
  `CN T/Tracers.hs:65, 524-543, 560-563, 666-667, 674-675`;
  `CN cardano-node/src/Cardano/Tracing/Tracers.hs:542-564, 574`;
  `CN T/Tracers/Consensus.hs:1088-1089, 1178`.
  `[D2 · READ · 2/2 after ruling]`

### 3.13 The subset the upstream analysis tool reads

- locli, the analysis tool in the cardano-node tree, needs only `at`, `ns`,
  `data` (with `kind`), `host` and `thread` from the envelope; it does not read
  `sev`. It interprets these new-tracing
  namespaces with named fields: `Resources`; `LedgerMetrics`;
  `Forge.Loop.{StartLeadershipCheck, BlockContext, LedgerState, LedgerView,
  NodeIsLeader, NodeNotLeader, ForgedBlock, AdoptedBlock}` and the ticked-ledger
  and mempool-snapshot steps; `ChainSync.Client.DownloadedHeader`;
  `BlockFetch.Client.{SendFetchRequest, CompletedBlockFetch}`;
  `ChainSync.ServerHeader.Update`; `BlockFetch.Server.SendBlock`;
  `ChainDB.AddBlockEvent.AddedToCurrentChain` (it takes the first 64 characters
  of `newtip`); `ChainDB.LedgerEvent.TookSnapshot`;
  `TxSubmission.TxInbound.{Collected, Processed}`;
  `Mempool.{AddedTx, RemoveTxs, RejectedTx}`. Between 11.0.1 and 11.1.0 only
  `locli.cabal` changes.
  `CN bench/locli/src/Cardano/Unlog/LogObject.hs:166-330, 446-464, 477-497`.
  `[H05 · READ · 2/2]`
- locli accepts `ns` as a string or a one-element array, and it unwraps a
  `{"credentials":…,"val":{…}}` wrapper. These two parser details were not in
  the statement put to the second-round check; the third reading confirmed both
  against the source and corrected the line numbers. Detail it added: the array
  must hold exactly one string and any other shape of `ns` stops the parse with
  an error; the unwrap applies when `data` has no `kind` of its own and has both
  `credentials` and an object `val`, and then the fields and the `kind` are
  read from `val`.
  `CN bench/locli/src/Cardano/Unlog/LogObject.hs:446-456, 472-481`.
  `[H05 · READ · 2/2]`

### 3.14 The real sample in the tree

- The cardano-node repository at the tag contains a 260-line machine-format log
  (`ok-3.txt`), but from node 10.6.1, not 11.0.1. It confirms the envelope, the
  runtime names `Forge.StateInfo.StateInfo`, `Net.PeerSelection.Counters`,
  `Net.Peers.Ledger.TraceUseLedgerPeers`, the string `blockNo`, and the
  `current slot` key. It also shows a field rename between versions: the 10.6.1
  `AddedToCurrentChain` has `newTipSelectView` where 11.0.1 has
  `newSuffixSelectView` with an added `weightBoost`. The other extracts in that
  directory have 4 to 8 lines each.
  `CN bench/cardano-recon-framework/examples/extracts/ok-3.txt`;
  `CN T/Tracers/ChainDB.hs:609, 625`; `CN T/Era/HardFork.hs:356-361`.
  `[INV-45 · READ · 2/2]`
- The `at` values in that sample have 4, 5 or 6 fractional digits (1, 23 and
  236 lines). A 9-digit form appears only in source comments:
  `CN bench/locli/src/Cardano/Unlog/LogObject.hs:286-287`,
  `CN bench/locli/src/Cardano/Unlog/BackendDB.hs:162` and
  `CN cardano-tracer/test/Cardano/Tracer/Test/ForwardingStressTest/Types.hs:40`.
  `data` keys in the sample are in alphabetical order.
  `CN bench/cardano-recon-framework/examples/extracts/ok-3.txt`.
  `[H03 · READ · 2/2]`
- The example file `ok-2.txt` is at least partly hand-written. Line 4 has `ns`
  `Placeholder` and empty `data`, and the `at` values `…58.200000Z` (line 3)
  and `…05.000000Z` (line 4) have padded zeros, which the encoder described in
  2.6 would not print (`ok-3.txt` drops trailing zeros, for example
  `…43.96223Z`). Treat `ok-3.txt` as the real capture.
  `CN bench/cardano-recon-framework/examples/extracts/ok-2.txt:3-4`;
  `CN bench/cardano-recon-framework/examples/extracts/ok-3.txt:1, 3`.
  `[U23 · READ · 2/2]`

---

## 4. What bean emits today

Two verifiers returned for this area (46 findings, sections 4 to 7). The first
read every cited source: it confirmed 41 and corrected 5. The second read only
part of the bean sources: it confirmed 12, confirmed 18 in part and could not
check 16, so 32 statements in sections 4 to 8 rested on the first verifier's
reading alone. In the second round each of those 32 was re-read by one further
check, against the clean checkout at the same commit: 18 were confirmed and 14
corrected. Four of the corrections only add detail or fix names and line
numbers. Ten negate a clause the first verifier had confirmed; those clauses
went to section 9.1 as D8 to D17 and the rest of each statement stayed here. A
third reading then decided the ten from the source: each clause is now stated
in sections 4 to 8 under its `D` id, except one sub-clause of D12, which is
still in section 9.1. The single-reader item U22 is now at the end of this
section. All bean citations are at `BEAN` = `63ac62738`.

- **Logging.** Bean's only logging API is the JDK `System.Logger`, served by
  one backend that prints the bare message with `println`: WARNING and ERROR to
  stderr, everything else to stdout, DEBUG and TRACE dropped unless
  `-Dcardano.bean.log.debug=true`. The line has no level, logger name, thread
  or structure. No build file names slf4j, logback or log4j.
  `OBS/log/BeanConsoleLogger.java:43-101` (routing `:72-74`, debug flag `:45`,
  `:66-68`, println `:85`, `:99`);
  `node-observability-api/src/main/resources/META-INF/services/java.lang.System$LoggerFinder`;
  `OBS/log/BeanLoggerFinder.java:36-46`. `[B01 · READ · 2/2]`
- **Timestamps.** A bean log line is `<yyyy-MM-ddTHH:mm:ss.SSSZ> <free text>`.
  The UTC millisecond stamp is injected into the stdout/stderr byte stream when
  the line is written, not when the event happened. Some hot lines (followed
  block, forge) are written by a FIFO drain thread, so their stamp is the drain
  time. `APP/StdioTimestamps.java:55-57` (format), `:53`, `:86-88` (opt-out
  property `cardano.bean.log.timestamps`), `:127-128` (clock read inside the
  stream); installed at `APP/FullNodeMain.java:352`;
  `CONS/ForgeTelemetrySink.java` (class doc), used at
  `APP/NodeFollower.java:1093-1100`. `[B02 · READ · 2/2]`
- **Levels.** Main sources contain about 856 logger call sites (504 WARNING,
  318 INFO, 28 ERROR, 4 DEBUG; 675 in node-app) plus 112 raw `System.out` /
  `System.err` print sites. The level is a stream-routing choice, not a
  severity, so bean levels cannot be mapped onto cardano-node's eight
  severities. Example of a routine line at WARNING:
  `APP/NodeFollower.java:689-692`. Counts are from a scan of
  `*/src/main/**/*.java` and reproduce within ±2. `[B03 · INFERRED · 2/2]`
- **Metrics endpoint.** Off by default and loopback-bound: a JDK `HttpServer`
  serving Prometheus text 0.0.4 on `/metrics` and a JSON document on `/peers`,
  enabled only by `--metrics-port` / `BEAN_METRICS_PORT` above 0.
  `APP/perf/MetricsServer.java:306-307, 318, 336, 358`;
  `APP/NodeConfig.java:367, 546-547`; `APP/ServeStage.java:120`.
  `[B04 · READ · 2/2]`
- **Metric names.** Bean has 35 `bean_*` metric-name literals: 34 full names
  and one name prefix (`bean_multipeer_gate_`). They cover block counts and
  latencies, heap, mempool, tx ingest, the multi-peer gate, block rejections,
  header VRF-key-binding monitor mismatches
  (`bean_header_vrf_key_binding_monitor_mismatches_total`), per-connection
  thread failures (`bean_peer_thread_failures_total`), Mithril and fast
  catch-up. None equals a cardano-node base name for the same fact, and the
  upstream exported names carry the `cardano.node.metrics.` prefix and type
  suffixes on top. `APP/perf/MetricsServer.java:506-534` (top-level render),
  `:544, 569-610, 625, 674-717`; `APP/mithril/MithrilPrometheus.java:38-89`;
  `APP/sync/SettledCatchUpMetrics.java:101-115`. `[B05 · READ · 2/2]`
- **Typed events.** The only typed events on bean's block and forge paths are
  JFR events. 11 names are declared (`bean.block.Noticed` / `Requested` /
  `Fetched` / `Validated` / `Adopted` / `Announced`, `bean.stage.Stage`,
  `bean.mux.Sdu`, `bean.mempool.Tx`, `bean.forge.Leadership` / `Forged`),
  described in the source as the live-performance framework's "LogObject"
  vocabulary, and emitted only under `shouldCommit()`.
  `OBS/jfr/BeanEventNames.java:20-21, 35-67`;
  `APP/perf/jfr/BlockEvents.java:42-159`; `APP/perf/jfr/ForgeEvents.java:41-73`;
  `APP/perf/jfr/StageEvent.java:38-49`; emission at
  `APP/NodeFollower.java:813, 1160, 1802, 1484, 1301, 1517`,
  `APP/forge/ProducerService.java:1278, 1635, 1736-1745, 1759-1768`,
  `APP/perf/JfrStageTimer.java:36`. `[B06 · READ · 2/2]`
- Three declared JFR events have no producer: `bean.mux.Sdu`,
  `bean.mempool.Tx` and `bean.block.Announced`.
  `OBS/jfr/BeanEventNames.java:58, 61`; `APP/perf/jfr/BlockEvents.java:146-159`.
  `[B07 · READ · 2/2]`
- Block-lifecycle JFR events are emitted only by the single-peer follower. The
  multi-peer path emits none. `grep -c 'BlockEvents|jdk.jfr|shouldCommit'`:
  `APP/NodeFollower.java` 14, `APP/MultiPeerFollower.java` 0,
  `APP/ReorgCoordinator.java` 0, `APP/ChainDbReorgExecutor.java` 0.
  `[B08 · READ · 2/2]`
- The `/metrics` series `bean_blocks_noticed_total`,
  `bean_blocks_adopted_total`, `bean_last_adopted_slot` and both latency
  summaries are fed only from those JFR events, so they do not move when the
  node follows in multi-peer (`--peers`) mode. Deduced from the code; not
  confirmed by running a node. `APP/perf/LiveMetrics.java:132-146, 164-174`.
  `[B09 · INFERRED · 2/2]`
  - 2026-11-18, fixed for the adoption series (confirmed by an external mainnet
    relay report and by `Regression_adopted_metrics_every_adoption_path`):
    `bean.block.Adopted` is now emitted once per adopted block by the chain
    store's adoption seam (`ChainDb.AdoptionObserver`, installed in
    `FullNodeMain.openChainDb`), not by the follower. `bean_blocks_noticed_total`
    and the two latency summaries still need `Noticed`/`Fetched`, which the
    multi-peer path still does not emit.
- **The observability module.** `node-observability-api` is a dependency-free
  layer-0 module of 8 files and 581 lines holding the logger backend, the JFR
  name constants, a percentile summary and a tip-event SPI. Only node-app and
  testkit depend on it. storage, cbor and crypto are also layer 0 and may not
  depend on it (the rule is `layer(a) > layer(b)`, strictly).
  `node-observability-api/build.gradle.kts`;
  `config/architecture/module-layers.tsv`. `[B10 · READ · 2/2]`
- **Tip events.** The tip-event SPI (`TipEventV1(slot, blockNo, hash,
  adoptedAtMillis)`, schema `cardano-bean.tip-event.v1`) has no implementation
  in this repository, is published only from the multi-peer follower, has no
  rollback variant, and delivers only the latest tip (intermediate tips are
  skipped while a sink is busy). `OBS/tip/TipEventV1.java:33-35`;
  `OBS/tip/TipEventSinkV1.java:21-24`;
  `OBS/tip/TipEventSinkProviderV1.java:27-32`; `APP/BootServices.java:1032`;
  `APP/MultiPeerFollower.java:4975, 5115`; `APP/TipEvents.java:91-107`;
  `APP/TipEventSinkWiring.java:83-85`. `[B11 · INFERRED · 2/2]`
- **CSV files.** Bean's forge-decision and adoption record is a family of CSV
  files, not events: forge-metrics, led-slot-outcomes, forge-adoption-ledger,
  forge-diffusion, forge-pull-detail, forge-restarts, forge-run,
  forge-stage-detail, forge-schedule-build, forge-loop-health, and a Leios
  vote-ledger, each network-scoped (`<base>-<network>.csv`). They do not share
  one set of key columns (next bullet).
  `APP/forge/ProducerService.java:82-96, 253-345`;
  `APP/ForgeAdoptionLedger.java:51-56`;
  `APP/DiffusionTracker.java:80-81, 100-104, 116-119`;
  `APP/leios/LeiosVoteLedger.java:103-108`; `DIFF/MetricsCsvPath.java:39-94`.
  `[B12 · READ · 2/2]`
- The key columns of the CSV families differ. forge-metrics,
  forge-stage-detail, led-slot-outcomes and forge-adoption-ledger carry
  `ts_iso`, `slot` and `hash`. forge-diffusion and forge-pull-detail carry
  `forged_iso,slot,block_no,hash` and no `ts_iso`. The vote-ledger carries
  `ts_iso,announce_slot,rb_hash,eb_hash`. forge-loop-health carries
  `ts_iso,network,from_slot,to_slot`. forge-restarts and forge-run are one row
  per producer start with `ts_iso,network` and no slot or hash.
  forge-schedule-build carries
  `build_start_ts,build_finish_ts,…,schedule_epoch,from_slot,to_slot` and none
  of `ts_iso`, `slot`, `hash`.
  `APP/forge/ProducerService.java:86-88, 95-96, 254, 296-297, 309-313, 319-321, 328`;
  `APP/ForgeAdoptionLedger.java:53-56`; `APP/DiffusionTracker.java:100-104, 118-119`;
  `APP/leios/LeiosVoteLedger.java:106-108`. `[D8 · READ · 2/2 after ruling]`
- **Existing seams.** Observer seams that a trace layer could attach to already
  exist: a mempool admission observer with a verdict per attempt; a serve-path
  observer for headers announced and blocks pulled; a ChainSync-server
  served-forward hook; a named boot-stage hook with 12 stages.
  `LEDGER/TxObserver.java:30-56`; `LEDGER/Mempool.java:2423-2425, 2505-2760`;
  `DIFF/DiffusionObserver.java`;
  `DIFF/relay/LoggingChainReader.java:152-157, 162-168, 190-205`;
  `PROTO/ChainReader.java:136-142`; `PROTO/chainsync/ChainSyncResponder.java:264`;
  `APP/BootHooks.java`; `APP/FullNodeMain.java:401-500`. `[B13 · READ · 2/2]`
- **Two follow paths.** Bean has two follow implementations chosen by flag:
  `--target` runs the single-peer `NodeFollower`; `--peers` runs
  `MultiPeerFollower`, marked experimental and off by default in the source.
  Every event site differs between them. Which mode each deployed node runs was
  not checked. `APP/NodeConfig.java:315-320`; `APP/FollowStage.java:262-264`;
  `APP/MultiPeerFollowBoot.java:843`. `[B14 · READ · 2/2]`
- **Counting in the bean tree.** In the primary cardano-bean working copy,
  plain recursive searches (`grep -r`, `find`, ripgrep with its ignore rules
  off) also hit full copies under `.claude/worktrees/agent-*/`. Those
  directories are untracked and excluded through `.git/info/exclude`, so
  `git grep` and ripgrep with default rules skip them, and the clean checkout
  `bean-remedy-ws/head` has none. Counts used as evidence must exclude them.
  `.git/info/exclude:11` in the primary working copy. `[U22 · READ · 2/2]`

---

## 5. The gap, group by group

| Group | Upstream | Bean today | What stands between them | Sources · tag |
|---|---|---|---|---|
| Envelope | Six-key JSON line (2.6) | Free text with a write-time stamp | Bean has no structured line and no JSON library in the build; it has hand-written JSON writers elsewhere | `BEAN node-app/build.gradle.kts:8-33`; `APP/perf/PeersJson.java` `[L01 · READ · 2/2]` |
| ChainDB add-block steps | `AddedBlockToQueue`, `PoppedBlockFromQueue`, `AddedBlockToVolatileDB`, `TryAddToCurrentChain`, `TrySwitchToAFork`, `StoreButDontChange`, `ChangingSelection`, pipelining events (`CN T/Tracers/ChainDB.hs:743-779`) | A single linear chain store with no block queue, no store of unselected blocks and no chain selection inside it. Blocks received from peers are adopted at one `addBlock` call on the single-peer path and one `switchToFork` call on the multi-peer path. Those are not the only callers of `addBlock` (D9, below the table) | These upstream events have no event in bean to attach to | `STORE/ChainDb.java:547, 568-587, 1193-1198, 1216, 1231`; `APP/NodeFollower.java:1946`; `APP/ReorgCoordinator.java:241` `[G01 · READ · 2/2]` |
| `AddedToCurrentChain` / `SwitchedToAFork` | One per selection change, with select views (3.5) | Bean's `SelectView` record is (`blockNo`, `slot`, `issuer`, `issueNo`, `tieBreakVRF`), the same quantities as upstream's select view except `weightBoost`, for which bean has no source. The reorg executor returns the ancestor's block number, rollback depth and suffix size. No log line carries hashes. The report is consumed today, not discarded (D10, below the table) | The values exist. Value equality of `tieBreakVRF`, and `weightBoost` = 0, were not checked against a real 11.0.1 line | `CONS/SelectView.java:30-42, 56`; `APP/ChainDbReorgExecutor.java:258-268`; `APP/ReorgCoordinator.java:244-252`; `CN T/Era/HardFork.hs:356-361`; `OC ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Protocol.hs:35-38` `[G03 · INFERRED · 2/2]` |
| Per-block granularity | One add-block event per block | On the multi-peer path a run of blocks is adopted in one switch (a peer's buffered run flushes at 64 headers or at the peer's tip; a forward catch-up commits up to 512 blocks), with one log line and one tip event per run | Per-block events would have to be synthesised from one action with one timestamp | `APP/MultiPeerFollower.java:428, 4513-4517, 4958-4978`; `APP/ChainDbReorgExecutor.java:179` `[G02 · INFERRED · 2/2]` |
| Order of add and apply | Validate, then select | On the single-peer path bean moves the chain tip before the ledger applies the block (store add first, apply second, undo on failure) | An "added to current chain" event must be emitted after both steps, where `bean.block.Adopted` is emitted today, to mean the same thing | `APP/NodeFollower.java:1906-1920, 1946, 1968, 1977, 1517` `[G04 · READ · 2/2]` |
| ChainSync client | `DownloadedHeader`, `ValidatedHeader`, `RolledBack`, `FoundIntersection` plus jumping (`OfferJump`, `JumpResult`, `JumpingWaitingForNextInstruction`, `JumpingInstructionIs`, `DrainingThePipe`) and LoP (`GaveLoPToken`) messages in `ChainSync.Client` (`CN T/Tracers/Consensus.hs:339-368`). GSM, GDD and CSJ messages are separate `Consensus.GSM`, `Consensus.GDD` and `Consensus.CSJ` tracers, not ChainSync client messages (`CN T/Tracers.hs:321-331`) | A real counterpart for the first four on both paths, with slot, block number, hash and a peer label. Header validation happens at a different moment on the single-peer path (at batch flush, not at download) | Bean has no ChainSync jumping, LoP/LoE, GSM or GDD, so those client and `Consensus.*` namespaces cannot be produced | `APP/NodeFollower.java:771-813, 873-905, 700-728, 1123-1124, 1263`; `APP/MultiPeerFollower.java:4417, 4453, 4468, 4520, 4161` `[G05 · READ · 2/2]` |
| BlockFetch client | `SendFetchRequest` {`head`, `length`}, `CompletedBlockFetch` {`delay`, `size`, `block`}, decision and batch messages (`CN T/Tracers/Consensus.hs:769-796`) | One range request per run of blocks, which maps onto `SendFetchRequest`. The followers learn of completion only when the whole range has returned | Emitted from the followers, per-block `CompletedBlockFetch` times would be the batch time, and nothing computes `delay` today. No fetch-decision logic and no request queue, so `BlockFetch.Decision.*`, `AddedFetchRequest` and `AcknowledgedFetchRequest` have no counterpart. Lower in the stack, the protocol client does distinguish the batch messages and sees each block arrive (D11, below the table) | `APP/NodeFollower.java:1159-1162, 1168, 1802`; `APP/MultiPeerFollower.java:400` `[G06 · INFERRED · 2/2]` |
| Serving side | `ChainSync.ServerHeader.Update`, `BlockFetch.Server.SendBlock` (`CN T/Tracers/Consensus.hs:463-490, 883-898`) | Exact hook points: a header served and a block pulled are each observed once per item with hash, slot and peer label | Enough for `SendBlock` {`block`}. `ServerHeader.Update` also needs the tip, the blocking flag and a rising/falling pair that the hook does not carry | `PROTO/chainsync/ChainSyncResponder.java:264`; `PROTO/ChainReader.java:136-142`; `DIFF/relay/LoggingChainReader.java:152-157, 162-168, 190-205`; `PROTO/blockfetch/BlockFetchServer.java:173` `[G07 · READ · 2/2]` |
| Mempool and TxSubmission | `Mempool.AddedTx` / `RejectedTx` / `RemoveTxs`; `TxSubmission.TxInbound.Processed` {`accepted`, `rejected`} (3.9) | An admission observer with a verdict per attempt, and prune calls | The Mempool messages are reproducible in shape. `TxInbound.Processed` is not available where transactions arrive, because the protocol-side consumer interface returns `void` and never learns the mempool verdict | `PROTO/txsubmission2/TxConsumer.java:28, 31`; `PROTO/txsubmission2/TxSubmission2Server.java:625, 715`; `LEDGER/Mempool.java:494-504, 2441, 2454, 4361, 3678, 3923` `[G08 · READ · 2/2]` |
| Forge adoption | `AdoptedBlock` / `DidntAdoptBlock` / `ForgedInvalidBlock` right after forging (`CN T/Tracers/Consensus.hs:1399-1432`) | Bean reports ADOPTED / ORPHANED after the network has settled 120 slots past the slot | The upstream event corresponds to bean's own chain-store append succeeding inside the forge step; a failed append (`TIP_MOVED`) is the nearest equivalent of `DidntAdoptBlock`. No equivalent of `ForgedInvalidBlock`, because a self-forged block is not run through the ledger sinks | `CONS/ForgeLoop.java:1388-1395, 87-97`; `APP/ForgeAdoptionTracker.java:30-80, 92`; `APP/ReorgCoordinator.java:255-256` `[G09 · INFERRED · 2/2]` |
| Forge loop | 19 `Forge.Loop` namespaces (`CN T/Tracers/Consensus.hs:1572-1610`) | One thread driving all pools from a precomputed leadership schedule (falling back to a live per-slot check of every pool when no schedule is available), with its own 12-value outcome taxonomy | `StartLeadershipCheck`, `NodeIsLeader`, `NodeNotLeader`, `ForgedBlock` can be emitted from it. `LedgerState`, `LedgerView` and `ForgeTickedLedgerState` are not steps in bean. `BlockContext` and `ForgingMempoolSnapshot` do have counterpart steps in the forge step (D12, below the table; one sub-clause on their order is still in section 9.1). Bean's reasons `NO_ETA`, `NO_SIGMA`, `FORGE_VETO`, `CHAIN_VETO`, `LOCAL_SLOT_SUPPRESSED`, `ERA_NOT_FORGEABLE` have no upstream namespace | `APP/forge/ProducerService.java:1173-1300`; `APP/forge/BlockProducer.java:61-75` `[G10 · INFERRED · 2/2]` |
| KES | `Forge.StateInfo.StateInfo` each slot, thresholds 7 and 1 (3.8) | Bean computes the facts (periods used, maximum, remaining, expired, expiring soon). Its periodic check runs about hourly (every 3600 slots) and reports only when expiring or expired, with a warning threshold of 5 periods. It also reports once at boot for every pool (D13, below the table) | Cadence and threshold differ | `CONS/ForgeLoop.java:1599, 1613-1614`; `APP/forge/ProducerService.java:1015-1042, 1226-1241` `[G11 · READ · 2/2]` |
| Resources | GHC-runtime shaped `ResourceStats` (3.10) | `rss`, `footprint`, `heap_used`, `heap_committed` in a memory text line written every 30 s, and one heap gauge (`bean_heap_used_bytes`). These are not bean's only resource figures (D14, below the table) | The fields describe a different runtime | `APP/BootServices.java:177`; `DIFF/ProcessMemory.java:155-164`; `APP/perf/MetricsServer.java:516` `[H11 · READ · 2/2]` |
| Peer identity | `peer: {connectionId: "<local> <remote>"}` (3.4) | A string label `<scheme>:<address>` such as `outbound:1.2.3.4:3001` | Different shape and content | `APP/DiffusionWiring.java:71-74, 79` `[H10 · READ · 2/2]` |
| `Net.*` | 222 of the 668 listed namespaces: peer-selection governor, connection manager, inbound governor, mux, server, peers (plus 3 accept-policy names and 1 keep-alive-client name) | By default the live model has no warm/hot split and the governor library is not used for live selection. The connection-manager classes (`ConnectionManager`, `MuxConnectionManager`) are not referenced from node-app or node-diffusion. A warm/hot split and a governor that trims the live follow set both exist behind flags (D15, below the table) | These groups describe state machines (connection manager, inbound governor, server, the full cold/warm/hot governor) that bean does not run | `APP/p2p/ShadowGovernor.java:52-54`; `CN bench/trace-schemas/newNamespaces.txt` `[G12 · READ · 2/2]` |
| Where emission can live | | storage is layer 0 like `node-observability-api` | The chain store cannot call a trace API placed in that module (equal layers may not depend on each other); chain-store events have to be emitted by its callers in node-app, as the JFR events are today. A trace forwarder, which needs the mux (layer 1) and CBOR (layer 0), must live at layer 2 or above. The layer rule is enforced by a check: `scripts/check-dependency-direction.sh` rule R4, run by `make boundary-check`, which `make policy-check` depends on. The second-round check read that script; it was not run | `config/architecture/module-layers.tsv:24-27, 46, 53, 58, 60`; `scripts/check-dependency-direction.sh:36, 269`; `Makefile:81, 104-105, 115` `[G13 · INFERRED · 2/2]` |

**Clauses settled by the third reading.** Each was a disputed clause of the row
named (section 9.1). The wording is the one on which two readings agree.

- **Callers of the chain store (row "ChainDB add-block steps", G01).** The two
  calls named in the row are where the two follow paths adopt blocks. They are
  not the only places a block enters the store: `addBlock` has four callers in
  main code and `switchToFork` one. Besides the single-peer follower
  (`APP/NodeFollower.java:1946`), `addBlock` is called by the forge step
  appending bean's own block (`CONS/ForgeLoop.java:1388`, which the
  forge-adoption row already describes), by the turbo settled-residue store
  (`APP/sync/ResidueLedgerStore.java:191`) and by the standalone Leios follow
  tool (`APP/leios/LeiosFollowMain.java:315`). Detail with the third reading as
  its only reader: the class comment of the residue store says it is no longer
  on the node path, and in main code only a benchmark driver constructs it
  (`APP/sync/ResidueLedgerStore.java:66-70`;
  `APP/bench/CatchUpParityRun.java:679-680`).
  `STORE/ChainDb.java:547, 1216, 1231`; `APP/ReorgCoordinator.java:241`.
  `[D9 · READ · 2/2 after ruling]`
- **The reorg executor's report (row "`AddedToCurrentChain` /
  `SwitchedToAFork`", G03).** The report is not discarded. The one `[reorg]`
  text line does not print the executor's values: it comes from the reorg
  coordinator, which prints its own depth in slots and the size of the new
  branch, and only on a real rollback (`APP/ReorgCoordinator.java:239-253`).
  The multi-peer follower consumes the report. On a successful switch the
  rollback depth is used to un-observe header formats
  (`APP/MultiPeerFollower.java:4927, 5095`), and the ancestor's block number,
  the rollback depth and the suffix size are printed in the stuck-adopt and
  trusted-seed re-anchor diagnostic lines
  (`APP/MultiPeerFollower.java:5221-5233, 5263-5297, 5424-5442`). None of these
  lines carries a hash. `APP/ChainDbReorgExecutor.java:258-268`;
  `APP/MultiPeerFollower.java:4817-4825, 5077-5082`.
  `[D10 · READ · 2/2 after ruling]`
- **Batch messages and `delay` (row "BlockFetch client", G06).** What the row
  says holds for the two followers only. The protocol client underneath them
  (`BlockFetchClient.collectBatch`) receives `StartBatch`, each `Block`,
  `BatchDone` and `NoBlocks` as separate messages. Upstream traces
  `StartedFetchBatch` on `MsgStartBatch`, `CompletedFetchBatch` on
  `MsgBatchDone` and `RejectedFetchBatch` on `MsgNoBlocks`, so those events
  correspond to messages bean already distinguishes, and a per-block arrival
  moment exists there, where the code sees raw bytes and no header. Upstream's
  `delay` is the receive time minus the start time of the header's slot. Bean
  computes it nowhere and the fetch path holds no slot clock, but a
  slot-to-time function exists (`SlotClock.startOf`).
  `PROTO/blockfetch/BlockFetchClient.java:87-93, 135-176`;
  `PROTO/blockfetch/BlockFetchMessage.java:23-43`;
  `APP/NodeFollower.java:1157-1168`; `APP/MultiPeerFollower.java:399-400`;
  `CONS/SlotClock.java:54`;
  `ON ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:210-240, 270`.
  Citations added by the third reading:
  `ON ouroboros-network/lib/Ouroboros/Network/BlockFetch/ClientState.hs:574-575, 651-652, 690-691`
  (the three trace sites) and
  `OC ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/BlockFetch/ClientInterface.hs:294-297`
  (the header's forge time is its slot's start time).
  `[D11 · READ · 2/2 after ruling]`
- **`BlockContext` and `ForgingMempoolSnapshot` (row "Forge loop", G10).** Both
  have counterpart steps in bean's forge step. It reads the tip once and
  derives the block number and the previous hash from it
  (`CONS/ForgeLoop.java:925-926, 1121-1127`), and it takes the body snapshot
  lazily, only after the leadership, KES and forgeable-gate checks have passed
  (`CONS/ForgeLoop.java:884-890, 1145-1161`). So in bean both steps come after
  the leadership check, whereas upstream traces `BlockContext` before its
  leadership check
  (`OC ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:586, 643-665`,
  lines added by the third reading). Bean records no mempool hash or slot at
  its snapshot step. Where upstream's `ForgingMempoolSnapshot` sits relative to
  the leadership check is still disputed and is not stated here (section 9.1,
  D12). `[D12 · READ · 2/2 after ruling]`
- **KES status at boot (row "KES", G11).** Bean also reports the KES facts once
  at boot for every pool, healthy or not: each pool's start-up calls
  `logKesStatus` with the label `boot`
  (`APP/forge/ProducerService.java:970-977`), which prints one of three INFO
  lines, for an expired, an expiring or a healthy certificate (`:1015-1042`).
  The hourly, only-when-expiring rule of the row applies to the periodic check
  alone, which reports expiring-soon once per KES period and expired on every
  check (`APP/forge/ProducerService.java:1226-1241`).
  `[D13 · READ · 2/2 after ruling]`
- **Resource figures (row "Resources", H11).** The four memory fields and the
  heap gauge are not bean's only resource figures. The same heap-used figure is
  repeated as `heap=<n>MiB` in the perf summary line, printed when
  `--metrics-port` is set (`APP/perf/MetricsServer.java:758-768`;
  `APP/NodeBootstrap.java:147-166`; `APP/ServeStage.java:120, 149-152`). The
  default-off sync timers (`-Dcardano.bean.sync.timers=true`) print per-phase
  CPU time and allocated bytes per block plus `gc-pause` and `load`
  (`APP/sync/SyncTimers.java:34, 46-52, 731-737, 918-975`).
  `[D14 · READ · 2/2 after ruling]`
- **Warm/hot split and live governor (row "`Net.*`", G12).** What the row says
  is the default only: `--peer-governor` defaults to off, and `shadow` only
  computes and logs. Both exist behind flags. `--warm-pool` (environment
  `BEAN_WARM_POOL`) turns on a warm/hot split in the multi-peer follow loop,
  and `--peer-governor` with `flag` or `enforce` lets the governor's decision
  trim the live follow set. `APP/p2p/ShadowGovernor.java:38-41, 94-98`;
  `APP/MultiPeerFollower.java:2166-2184, 3265-3297, 3351-3368`;
  `APP/NodeConfig.java:209-228, 454-459, 577-579`. Detail with the third
  reading as its only reader: the comment above the mode enum still calls
  `flag` and `enforce` reserved and not implemented
  (`APP/NodeConfig.java:203-207`); the parser below it and the follower accept
  and act on both. `[D15 · READ · 2/2 after ruling]`

---

## 6. Levels of ambition (options for the owner)

These are the researcher's proposals. The size figures are projections,
calibrated on `node-observability-api` (581 lines) and `APP/perf` (1,571 lines).
No verifier in either round could check the projections, and nothing was
measured; the second round confirmed the two calibration counts. The facts each
level rests on are now confirmed by two readers. The mux clause of level 3 was
the last one open; the third reading settled it (D16, below the table).

| Level | What it is | What it needs in bean | Rough size | Tag |
|---|---|---|---|---|
| 1 | The envelope plus the locli core subset (3.13), written as JSON lines to a file | A trace-event type, a sink interface, a hand-written JSON writer and severity/detail enums in `node-observability-api`. Emission at the existing seams on both follow paths, the forge driver, the mempool observer, the serve path and the memory loop. Golden tests against upstream example lines | 2,000 to 3,000 lines | `[L01 · INFERRED · 2/2]` |
| 2 | The full chain-following and forging groups with upstream-style `TraceOptions` | Level 1 plus: the remaining meaningful `ChainSync.Client` messages, ChainDB validation and copy-to-immutable, `Forge.Loop` error events, `Forge.StateInfo`, `TxSubmission.TxInbound.Processed` (needs `TxConsumer.receive`, which returns `void` today, to return a verdict so that `accepted` and `rejected` can be counted), a startup/shutdown subset, `LedgerMetrics`, DDetailed variants, frequency limiters, a per-namespace severity table, and a home for bean-only reasons. Spread across consensus, ledger-conway, network-protocols and node-app | 6,000 to 9,000 lines | `[L02 · INFERRED · 2/2]` |
| 3 | Forwarding to cardano-tracer | The trace-forward protocol: an Ouroboros mux connection with its own handshake (version `ForwardingV_1`, version data = network magic), mini-protocols 1 (EKG metrics), 2 (trace objects) and 3 (data points), trace objects in the `serialise` Generic encoding. Bean's mux has two predefined protocol-number sets, `N2N_PROTOCOLS` and `N2C_PROTOCOLS` (`network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:77, 83`). It does not admit only those, so the mux is not what bean lacks for forwarding (D16, below the table) | 2,500 to 4,000 lines more | `[L03 · INFERRED · 2/2]` |

- **The mux and forwarding (level 3, L03).** Bean's mux is not the obstacle to
  forwarding. Its constructor takes any caller-supplied allow-list of protocol
  numbers, the list can be replaced at run time, and with no allow-list the mux
  admits 0 to 10 and 16 to 19, which covers 1, 2 and 3. The relay-upstream sets
  are a third family already in use. What bean has no code for is the
  forwarding handshake (its version codec and magic-only version data) and the
  three mini-protocols with their codecs.
  `network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:70, 77, 83, 91-93, 222-235, 789-793`;
  `DIFF/relay/RelayUpstreamProtocols.java:60-70`.
  `[D16 · READ · 2/2 after ruling]`

**What each level does not give.**

- Level 2 still does not cover `Net.*` or storage internals, and it carries a
  standing cost of tracking upstream field changes. `[L02 · INFERRED · 2/2]`
- Level 3 adds no content over level 1: cardano-tracer in `ForMachine` mode
  writes the forwarded object's `toMachine` text, which is the same JSON line.
  `CN CT/Handlers/Logs/File.hs:41-48, 74-75`. `[L03, F31 · READ · 2/2]`

**Decisions level 1 would need first** `[L01 · INFERRED · 2/2]`:

1. Whether to synthesise per-block events when bean adopts a run in one step
   (G02).
2. Whether `Forge.Loop.AdoptedBlock` means "appended to bean's own chain store"
   (G09).
3. How to render `peer` (H10) and `credentials` (D4, in 3.8).

**Main risks, each from a confirmed finding.**

- Upstream field names move between releases: `newTipSelectView` (10.6.1)
  became `newSuffixSelectView` (11.0.1), and 11.1.0 changes more (INV-45,
  INV-44). A bean emitter is tied to one upstream release.
- There is no authoritative list of what 11.0.1 emits in the tree. The
  committed list is stale and differs from the runtime in both directions
  (INV-06, INV-07, INV-09).
- There is no real 11.0.1 machine-format sample. Golden tests built on the
  in-tree examples would encode 10.6.1 field names (INV-45).
- Upstream quirks have to be copied to match: the swapped KES field names
  (INV-28), `Heavier` rendered as `"HigherOCert"` (INV-13), `blockNo` as a JSON
  string in one message and a number in others (INV-15), a key with a space
  (`current slot`, INV-26).
- Two follow paths double the emission sites, and only one of them has typed
  events today (B08, B14).
- Level 3 has interoperability risk: the `serialise` Generic wire shape, the
  ekg-forward protocol and what cardano-tracer requires from a forwarder were
  not read (section 10).

No finding covers the runtime cost of emitting trace events on bean's hot paths.
It was not measured.

---

## 7. How a comparison would be run, and what can be reused

- **Procedure (a proposal; the relays' actual configuration was not
  checked).** Give the Haskell relay a tracing configuration chosen for the
  run: machine-format stdout, or `Forwarder` plus cardano-tracer with
  `logFormat: ForMachine`; Info or Debug on the compared namespaces; limiters
  removed. Have both nodes follow the same upstream peers with synchronised
  clocks. Then parse both logs, project to agreed fields, key by block hash, and
  report: set differences per namespace, per-step time differences as
  distributions, and equality of chain-derived fields.
  `CN cardano-tracer/configuration/minimal-example.yaml` (`logMode: FileMode`,
  `logFormat: ForMachine`). `[C01 · INFERRED · 2/2]`
- The hard-coded 1.25 per second limiter on empty-event `AddedToCurrentChain`
  cannot be removed by configuration. So on the Haskell side that namespace can
  have gaps when such messages arrive in bursts, for example during sync. The
  size of the gaps was not measured. `CN T/Tracers/ChainDB.hs:74-87`;
  `HT L/FrequencyLimiter.hs:76-174`. `[F16, F15 · INFERRED · 2/2]`
- **Reusable from the cardano-node tree at 11.0.1.** Three tools: locli (the
  field contract and its block-propagation and machine-performance analyses;
  its command line works on a benchmark run with `meta.json` and a run-log
  manifest); `bench/trace-schemas` (the envelope schema and a log validator,
  whose per-message schemas are generated by a GHCi-based script and not
  committed); cardano-recon (linear-temporal-logic checks over machine-format
  trace files, for example "`ForgedBlock{slot=i}` implies `AdoptedBlock{slot=i}`
  within 3 time units"; it left the tree in 11.1.0 for hermod-tracing). None of
  the tools was run. `CN bench/locli/src/Cardano/Command.hs:111-126`;
  `CN bench/locli/src/Cardano/Analysis/BlockProp.hs`, `MachPerf.hs`;
  `CN bench/trace-schemas/scripts/schema-gen/README.md`; `CN .gitignore:68-69`;
  `CN bench/cardano-recon-framework/README.md`,
  `CN bench/cardano-recon-framework/examples/cfgs/formulas.yaml`; cardano-node
  commit `9b9620f73`. `[C02 · READ · 2/2]`
- **A ready equality rule.** Upstream's own test equality compares `ns`,
  `data` and `sev` and ignores the rest (2.6).
  `HT trace-dispatcher/test/Cardano/Logging/Test/Tracer.hs:44-67`.
  `[F22 · READ · 2/2]`
- **An authoritative list for the relay's version** can be produced by running
  `cardano-node trace-documentation` from the 11.0.1 binary (2.6). It gives
  namespaces, severities, privacy and detail, not `data` fields. It was not
  generated here. `CN T/Documentation.hs:130-173`. `[F39 · READ · 2/2]`

---

## 8. What cannot match, and how to normalise it

- For a fixed chain and fixed peer behaviour, `ns`, `sev`, the envelope shape
  and the key order are reproducible. `at`, `thread`, `host`, the relative
  order of lines from different threads, the set of surviving messages in
  rate-limited namespaces, and the timer streams are not. Composed from the
  findings in 2.4 to 2.6; not measured on a running node.
  `HT L/Formatter.hs:49-55, 85-91`; `HT L/FrequencyLimiter.hs:76-174`;
  `HT L/Tracer/Standard.hs:45-54`. `[F37 · INFERRED · 2/2]`
- Byte-identical logs are not attainable or meaningful. What can be made
  identical is the envelope, the namespace and kind for the same chain event,
  and every chain-derived field (slot, block number, hashes, `<hash>@<slot>`,
  select-view values, tx ids, the `blockSize` estimate, KES periods), which is
  enough to join two logs on (`ns`, block hash) or (`ns`, slot). Synthesis of
  the findings in sections 2, 3 and 5. `HT L/Formatter.hs:49-55, 91`.
  `[M01 · INFERRED · 2/2]`
- A fair comparison parses rather than text-compares, drops `thread` (the GHC
  thread number), treats `host` as the node label (the short hostname, or
  `TRACE_DISPATCHER_LOGGING_HOSTNAME` when set), compares `at` as a difference,
  restricts itself to an agreed namespace list at one detail level (block
  hashes are cut to 7 characters at DMinimal, and
  `ChainDB.AddBlockEvent.AddedToCurrentChain` gains fields at DDetailed), strips
  or separates peer-labelled fields (the `peer` key), and compares block events
  as sets keyed by block hash, not as ordered sequences. Two limits on the set
  comparison: upstream's `BlockFetch.Client.SendFetchRequest` is one event per
  requested fragment (`head`, `length`), so it cannot be keyed per block; and
  the shipped 11.0.1 configuration sets `maxFrequency: 2.0` on
  `BlockFetch.Client.CompletedBlockFetch`,
  `ChainDB.AddBlockEvent.AddedBlockToQueue` and
  `ChainDB.AddBlockEvent.AddedBlockToVolatileDB`, so the upstream set has gaps
  during catch-up unless those limiters are removed. Why sets are needed
  differs by follow path (next bullet). Synthesis.
  `HT L/Types/TraceMessage.hs:25-32, 62-77`; `HT L/Formatter.hs:46-55, 85-93`;
  `CN T/Render.hs:122-134, 162-184`; `CN T/Tracers/ChainDB.hs:565-680`;
  `CN T/Tracers/Consensus.hs:121-127, 769-800`;
  `CN configuration/cardano/mainnet-config.json:33-66`;
  `ON ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:163-175`;
  `CN bench/locli/src/Cardano/Unlog/LogObject.hs:128-136, 447-462`.
  `[M02 · INFERRED · 2/2]`
- Why block events must be compared as sets depends on the follow path. On the
  single-peer path, the only one that emits `bean.block.*` events (B08), the
  reason is ordering, not event count. Bean emits one event per block, as
  upstream does. But during catch-up it buffers a run of headers (32 headers
  or 8 MiB of body bytes), fetches the run in one range request, emits
  `bean.block.Requested` for the whole run before the fetch, and emits
  `Fetched`, `Validated` and `Adopted` only after the whole run has arrived.
  At the tip it flushes block by block. Upstream emits `CompletedBlockFetch`
  and the `ChainDB.AddBlockEvent.*` events for each block as it streams in. On
  the multi-peer path the reason is batching: that path buffers runs of up to
  64 headers, emits no `bean.block.*` event, and adopts a run in one step with
  one log line and one tip event (G02). Neither reason holds for both paths.
  The reasons are deduced from the event sites cited; which path the compared
  nodes run is open (section 10, question 2).
  `APP/NodeFollower.java:182, 811-816, 1012-1036, 1157-1168, 1181-1187, 1232-1272, 1484, 1517, 1656, 1794-1802`;
  `APP/MultiPeerFollower.java:428, 4513-4516`;
  `ON ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:219-290`;
  `OC ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/ChainSel.hs:395-432, 700-708, 930-940`.
  `[D17 · INFERRED · 2/2 after ruling]`

| Item | Why it differs | Normalise by |
|---|---|---|
| `at` | Upstream reads the clock when the line is formatted, on the emitting thread, and prints a variable-width fraction (F09, F18). Bean stamps at write time, some lines on a drain thread (B02) | Parse as a time. Compare differences as distributions. Never text-compare |
| `thread` | A GHC thread number (F19) | Drop |
| `host` | Short hostname or an environment variable (F19) | Treat as the node label |
| Line order | One queue, arrival order, while `at` was taken earlier (F24) | Compare per namespace as sets keyed by hash or slot, not line by line |
| Rate-limited namespaces | Wall-clock limiters decide which lines survive (F15, F16) | Remove the configured limiters on the relay for the run. Accept gaps in empty-event `AddedToCurrentChain` |
| Key order, escaping, number format | Sorted `data` keys, aeson escaping (F20, F23) | Parse the JSON. These matter only for a byte-level comparison |
| Hash length | DMinimal keeps 7 characters (INV-11) | Run both sides at DNormal |
| Per-block against per-run | Bean adopts runs in one step (G02) | Compare sets of block hashes, not event counts or per-block times |
| Fetch completion | Bean learns of completion per range (G06) | Compare the range request; leave `delay` out |
| Forge adoption | Different meaning of "adopted" (G09) | Fix one meaning first (section 6) |
| `peer` | Different shape and content (H10) | Strip, or map to a shared peer id |
| `Resources` | GHC runtime numbers (H11) | Not comparable. Keep apart |
| `Resources`, `LedgerMetrics` timing | Timer-driven (F38) | Exclude, or join `LedgerMetrics` on `slot` |
| Preamble and `Reflection.*` | A plain-text first line and self-report lines (F26) | Skip non-JSON lines. Drop `Reflection.*` |
| Fields that changed between releases | 10.6.1, 11.0.1 and 11.1.0 differ (INV-44, INV-45) | Pin the comparison to the relay's release |
| Metric names | No shared names; upstream adds a prefix and type suffixes (B05, INV-36) | A hand-written name map |

---

## 9. Disputed or unverified

Nothing that is still open in this section is used in sections 1 to 8 as a
fact. Items marked settled are stated in the body under their own tag.

### 9.1 Disputed: the readings differ

State after the third reading. D1, D3, D4, D5 and D7 were settled in the second
round by a ruling that agrees with an earlier reader. The third reading went to
the source for the rest. It confirmed the second-round rulings on D2 and on the
remainder of D6, whose deciding facts had one reader until then. It decided D8
to D17, the ten clauses where a second-round check had contradicted the
first-round verifier. Each settled statement is in the body and keeps a pointer
here that names the fact which settled it. One item is still open: a sub-clause
of D12.

**D1. Are the limiter and unknown-namespace meta-messages printed?** Settled:
no (reading B, the researcher's, and the writer's third reading). The statement
is in 2.6. Settling fact: the internal tracer these messages go to starts with
an unconfigured severity stage (`HT L/Configuration.hs:153`), which drops data
messages (`HT L/Configuration.hs:173`), and it never receives a `TCConfig`.
Reading A (both framework verifiers) describes what the code attempts and what
`newNamespaces.txt` documents, not what is emitted. One detail has the ruling as
its only reader: if the limiter messages were printed they would not be at
Info, because `withLoggingContext` replaces the context after
`setSeverity Info` (`HT L/Trace.hs:103-108`); their declared severities are
Notice, and Error for `UnknownNamespace`
(`HT L/TraceDispatcherMessage.hs:122-125`).

**D2. Is the counter `txsMempoolTimeoutHard` emitted by the new tracing at
11.0.1?** Settled: no (the second-round ruling, confirmed by the third
reading; reading B has the conclusion, not the reason). The statement is in
3.12. Settling fact: the only `LogFormatting (Mux.WithBearer peer tr)`
instance defines no `asMetrics` (`ON ONf/Network/Mux/Tracing.hs:28-35`), so the
class default `[]` applies (`HT L/Types.hs:168-169`).

**D3. Does 11.1.0 "rename the Peras DB events"?** Settled: they are replaced,
five leaves by two, and a vote-DB group is added (reading A, first inventory
verifier, with one addition by the ruling: `IgnoredCertAlreadyInDB` is removed
too). The statement is in 2.7. Settling fact: the two
`MetaTrace (PerasCertDB.TraceEvent blk)` instances,
`CN T/Tracers/ChainDB.hs:3166-3183` against
`CN' cardano-node/src/Cardano/Node/Tracing/Tracers/ChainDB.hs:1703-1717`.
Reading B is right only in that the group name is unchanged, the import moved
and `PerasVoteDbEvent` is new.

**D4. Do `Forge.Loop` events carry a `credentials` key at 11.0.1?** Settled:
no (reading A, the inventory finding and both inventory verifiers). The
statement is in 3.8. Settling fact: `CN T/Tracers.hs:385` strips the label and
is the only use of `forgeTr`; the instance reading B cites
(`CN T/Tracers/Consensus.hs:92-94`) is real but applies only to
`forgeKESInfoTr`. The 10.6.1 sample agrees: none of its 69 `Forge.Loop.*` lines
has the key, and all 13 `Forge.StateInfo.StateInfo` lines do.

**D5. The shape of `block` in the add-block messages.** Settled: reading B
(second inventory verifier) is the exact one, with "most" tightened to all nine
other messages; reading A is the same claim in looser notation. The statement
is in 3.5. Settling fact: the constructor types at
`OC ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/Types.hs:877-906`
(`RealPoint`) and `:934` (`Point`), and the two renderings at
`CN T/Formatting.hs:38-56`.

**D6. Severities in the connection-manager group other than those listed in
3.11.** Settled in full: the second-round ruling's list, confirmed clause by
clause by the third reading's own full reading of lines 234-399. The statement
is in 3.11. Settling fact: the `severityFor` clauses at
`ON ONf/Ouroboros/Network/Tracing/ConnectionManager.hs:259-281, 347-354, 393`,
among them `HandshakeClientError` at Notice (line 349).

**D7. How many fractional digits does the human-format timestamp print?**
Settled: exactly four (reading A, first framework verifier, and the
researcher's own reading of the `time` source). The statement is in 2.6.
Settling fact: `showPaddedFixedFraction` in time-1.12.2
(`lib/Data/Time/Format/Format/Class.hs:91-100`) truncates or pads to the
requested width; the two-digit README sample is edited documentation, not
output.

**D8. Do bean's CSV families share key columns?** (from B12, section 4)
Settled: no (reading B, the second-round check). The statement is in section 4.
Settling fact: the header literals, for example `forged_iso,slot,block_no,hash`
at `APP/DiffusionTracker.java:100-104` and `build_start_ts,build_finish_ts,…` at
`APP/forge/ProducerService.java:319-321`, against `ts_iso,slot,…,hash` at
`APP/forge/ProducerService.java:86-88`.

**D9. Does a block enter bean's chain store in exactly two places?** (from G01,
section 5) Settled: no (reading B, the second-round check). The statement is in
section 5, below the table. Settling fact: under `*/src/main`, `addBlock` has
four callers (`APP/NodeFollower.java:1946`, `CONS/ForgeLoop.java:1388`,
`APP/sync/ResidueLedgerStore.java:191`, `APP/leios/LeiosFollowMain.java:315`)
and `switchToFork` one (`APP/ReorgCoordinator.java:241`). Reading A names the
two that the follow paths use.

**D10. What is done with the reorg executor's report today?** (from G03,
section 5) Settled: it is consumed, not discarded (reading B, the second-round
check). The statement is in section 5, below the table. Settling fact:
`APP/MultiPeerFollower.java:4927, 5095` pass `report.rollbackDepth()` on, and
`:5221-5233, 5424-5442` print the report's fields; the `[reorg]` line reading A
cites is built from the coordinator's own values
(`APP/ReorgCoordinator.java:239-253`).

**D11. Do `delay` and the batch events have a source in bean?** (from G06,
section 5) Settled: yes, in the protocol client below the followers (reading B,
the second-round check); reading A holds for the two followers only. The
statement is in section 5, below the table. Settling fact: `collectBatch` at
`PROTO/blockfetch/BlockFetchClient.java:135-176` handles `StartBatch`, `Block`,
`BatchDone` and `NoBlocks` one message at a time, and upstream's `delay` is
`diffUTCTime now (headerForgeUTCTime header)`
(`ON ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:240, 270`).

**D12. Do `BlockContext` and `ForgingMempoolSnapshot` have counterpart steps in
bean?** (from G10, section 5) Settled in part: yes, both exist as steps
(reading B, the second-round check). That statement is in section 5, below the
table. Settling fact: the single tip read at `CONS/ForgeLoop.java:925`, with
block number and previous hash derived from it at `:1125-1127`, and the lazy
body snapshot at `:1160-1161`.

One sub-clause of reading B is still open. It is not in the body.

- Reading A (first bean verifier): no statement about the order of the steps.
- Reading B (second-round check): both steps happen after the leadership check
  in bean, "not before it as upstream".
- Third reading: that holds for `BlockContext` only. Upstream traces
  `TraceBlockContext` before its leadership check and
  `TraceForgingMempoolSnapshot` after `TraceNodeIsLeader`, inside the branch
  that has established leadership. So upstream, like bean, takes the forging
  mempool snapshot only once it knows it leads.
  `OC ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:568, 586, 643-665, 686-710`.
- Established, by two readings each: both steps exist in bean; both come after
  bean's leadership check; upstream's `BlockContext` comes before upstream's
  leadership check; bean records no mempool hash or slot at its snapshot step.
- Not established: where upstream's `ForgingMempoolSnapshot` sits relative to
  the leadership check. Reading B and the third reading differ, and each has
  one reader.
- Settles it: one more reading of lines 640-710 of that file.

**D13. Does bean report KES status at boot?** (from G11, section 5) Settled:
yes (reading B, the second-round check). The statement is in section 5, below
the table. Settling fact: the `logKesStatus` call labelled `boot` at
`APP/forge/ProducerService.java:973-977`, which prints an `opcert ok` line for
a healthy pool (`:1031-1041`).

**D14. Are the four memory fields and one heap gauge bean's only resource
figures?** (from H11, section 5) Settled: no (reading B, the second-round
check). The statement is in section 5, below the table. Settling fact:
`heap=%dMiB` in `summaryLine` at `APP/perf/MetricsServer.java:758-768`, and the
CPU, allocation, GC and load readings of the sync timers at
`APP/sync/SyncTimers.java:918-975`, printed at `:731-737`.

**D15. Does bean have a warm/hot split and a live governor?** (from G12,
section 5) Settled: both exist behind flags (reading B, the second-round
check); reading A describes the default. The statement is in section 5, below
the table. Settling fact: `APP/MultiPeerFollower.java:2172-2175` lets the
governor trim the desired peer set under `FLAG` or `ENFORCE`, and `:2182-2184`
recomputes the hot set under `--warm-pool`.

**D16. Does bean's mux admit only the N2N and N2C protocol numbers?** (from L03,
section 6) Settled: no (reading B, the second-round check). The statement is in
section 6, below the table. Settling fact: the allow-list is a constructor
argument that can be replaced at run time
(`network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:222-235`),
and with none the demuxer admits every id up to 10 and 16 to 19 (`:789-793`).

**D17. Why must block events be compared as sets?** (from M02, section 8)
Settled per follow path: reading B (the second-round check) on the single-peer
path, reading A (first bean verifier) on the multi-peer path; neither holds for
both, as the writer's note had it. The statement, split by path, is in section
8. Settling fact: the single-peer path emits `Requested` for the whole run
before its one range fetch (`APP/NodeFollower.java:1159-1168`) and `Fetched`,
`Validated` and `Adopted` once per block after it (`:1802, 1484, 1517`); the
multi-peer path has no `bean.block.*` emission site and flushes runs of up to
64 headers (`APP/MultiPeerFollower.java:428, 4513-4516`). Which path the
compared nodes run stays open (section 10, question 2).

### 9.2 Read by one reader only

Empty after the second round. Each of U1 to U23 was put to two further readers.
All 23 were confirmed by both, or corrected to the same statement, and are now
in the body under their `U` id.

| Items | Now in |
|---|---|
| U21 | 2.1 |
| U2, U4, U6, U7 | 2.5 |
| U1, U3, U5, U8 | 2.6 |
| U9, U10 | 3.3 |
| U15 | 3.4 |
| U11 | 3.5 |
| U17 | 3.7 |
| U19, U20 | 3.8 |
| U18 | 3.9 |
| U14 | 3.11 |
| U12, U13, U16 | 3.12 |
| U23 | 3.14 |
| U22 | 4 |

Eight changed wording on the way: U3 (the capacity and the line numbers), U5
(the `_<port>` suffix appears only when a port is configured), U7 (the
forwarder options do not come from the merged default), U11 (the separate
tracer emits progress records, not the raw events), U12 (the 20 s guard is a
condition on the forge delay, not a timer), U18 (the outer `tx` object is
always present), U20 (the gauge is set to the slot number, not to 0) and U22
(which search tools are affected). Four carry a caveat inside the statement:
U3 (library documentation, not source), U14 (one part is a statement about
this report), U15 (the two readers read different files for the
connection-manager part) and U21 (one reader diffed the revision).

### 9.3 Not verifiable

- The size figures in section 6. They are projections; no verifier in either
  round could check them against source. The second round confirmed the two
  line counts they are calibrated on (581 lines in 8 files; 1,571 lines under
  `APP/perf`), not the projections.

---

## 10. Open questions

**About the two nodes to be compared.**

1. Which tracing configuration do the owner's Haskell relays run: machine or
   human stdout, a cardano-tracer or not, which severities and detail level?
   Not checked (no ssh). It decides what there is to compare against.
2. Which follow mode do the bean nodes to be compared run, single-peer
   `--target` or multi-peer `--peers`? It decides which event seams exist today.
3. What does the 11.0.1 binary on the relays link? trace-dispatcher 2.12.1 (not
   2.12.0), aeson 2.2.3.0 and the `time` version are deduced from index-states,
   not read from a build plan.

**Settled by one short machine-format capture from an 11.0.1 relay.**

4. D1, D4 and D7 were settled from source in the second round (section 9.1). A
   capture would confirm them but is no longer needed for that.
5. Is `weightBoost` 0 on real lines from mainnet, preprod and preview, and is
   `tieBreakVRF` there byte-equal to bean's `SelectView.tieBreakVRF` for the
   same header?
6. How many `AddedToCurrentChain` lines and `blockNum` / `slotNum` gauge
   updates does a syncing node drop under the hard-coded limiter?

**Not read upstream.**

7. The authoritative namespace list for 11.0.1 (the output of
   `cardano-node trace-documentation` from that binary). The wiki copy tracks
   `main` and was not read.
8. Payloads produced through Aeson `ToJSON` instances, not `forMachine`:
   `decisions` in `BlockFetch.Decision.PeersFetch`, `enclosedTime` /
   `enclosingTime`, `ToJSON ConnectionId`, `diffusionMode`, `agreedOptions`,
   the `ApplyTxError` reason, the ledger update and warning objects inside
   `events`, and the rendering of the `tx` object.
9. What `delay` in `BlockFetch.Client.CompletedBlockFetch` measures. Answered
   since: the receive time minus the start time of the header's slot, read by
   a second-round check and by the third reading (section 5, D11).
10. The forwarding wire layout: the generic `Codec.Serialise` encoding of
    `TraceObject` (and of `UTCTime`, `SeverityS`, `DetailLevel`), the
    ekg-forward protocol, what cardano-tracer requires from a forwarder before
    it logs, and whether trace-forward 2.4.1 to 2.5.x changes the wire. This
    matters only for level 3.
11. Whether the stdout tracer blocks or drops when its queue is full. U3 (in
    2.6) says it blocks, from the library's documented semantics; the
    unagi-chan source was not read.
12. Whether code paths other than `CN cardano-node/src/Cardano/Node/Run.hs:200-204`
    write plain text to stdout.
13. The names of the GHC runtime metrics that `registerGcMetrics` adds.
14. The rendering of non-integral JSON numbers. This matters only for a
    byte-level comparison.
15. The legacy iohk-monitoring output format (selectable at 11.0.1 with
    `UseTraceDispatcher: false`).
16. Where the `Net.AcceptPolicy.*` events surface at runtime; they are
    documented but not wired in `T/Tracers.hs`.
17. Only machine-extracted into the notes, not hand-checked: the 58
    peer-selection `forMachine` clauses, inbound governor and server fields,
    ChainDB iterator, forker, LMDB, LSM, ImmDB and VolatileDB messages, the 16
    `Startup.DiffusionInit` messages, the RPC group and the node-to-client
    protocol groups.
18. Byron-era and hard-fork-wrapped renderings beyond the header and select
    view. They matter only across the Byron section or at a hard-fork boundary.
19. Where the mux, connection-manager and handshake instances live at
    ouroboros-network 1.2.0.0 (for 11.1.0), now that `framework-tracing` is no
    longer a dependency.
20. The `testnet-template` and `mainnet-ci` configurations were not compared
    with the mainnet one.

**About tooling and bean.**

21. Can locli be driven on a two-node capture from a real network without a
    workbench run directory (`meta.json`, run-log manifest)? Not established.
22. What does emitting trace events cost on bean's hot paths? Not measured; no
    finding covers it.
23. Is bean's module-layer rule enforced by a check? Answered in the second
    round by one reader: yes (section 5, last row). The check was read, not
    run.

---

## 11. What was read, and what was not

**Read at these revisions.**

| Source | Revision | How |
|---|---|---|
| cardano-node | tags 11.0.1 (`97036a66`) and 11.1.0 (`94ec4195`) | Local checkout, `git show` / `git grep` at the tag |
| hermod-tracing (trace-dispatcher) | `0af5e41f` (2.12.1) and `3d7aeb85` (2.13.0) | Upstream, exact revisions; one verifier used a fresh clone. The second round fetched single files at those revisions (no local checkout exists), and one line (`Formatter.hs:197`) at `772f8c4d` (2.12.0). The third reading fetched `Types.hs`, `Formatter.hs`, `Configuration.hs` and `Trace.hs` at `0af5e41f` |
| ouroboros-consensus | `c87aa760` (3.0.1.0) | Local checkout; the tag `release-ouroboros-consensus-3.0.1.0` resolves to it. The third reading read `NodeKernel.hs`, `ClientInterface.hs` and `ChainSel.hs` there with `git show` at that commit |
| ouroboros-network | `a98c8858` (1.1.0.0) | Upstream, exact revision (no local checkout exists). The third reading made a shallow fetch of that commit into a scratch directory and searched it with `git grep` |
| cardano-diffusion | `17525c33` (1.0.0.0) | Upstream, exact revision; it is the `cardano-diffusion` directory of the ouroboros-network repository at that commit. The third reading fetched and searched it the same way |
| cardano-haskell-packages (CHaP) | `main` metadata (`_sources/*/meta.toml`) | Upstream. The local CHaP checkout is stale (2026-03-07). A fetch at the flake-pinned rev `e8a48352` returned 404 for one verifier. The second round also read commit `4f2c79c6` and `revisions/1.cabal` of ouroboros-consensus 3.0.1.0 |
| aeson | 2.2.3.0 | Hackage tarball; the version is deduced from the index-state |
| cardano-bean | `63ac62738` | Local, read-only. The second round and the third reading used the clean checkout `bean-remedy-ws/head` at that commit |
| haskell/time | tag 1.12.2 (compared with 1.14 and 1.15) | Upstream, second round, for the ruling on D7 |
| unagi-chan | Hackage documentation of `Control.Concurrent.Chan.Unagi.Bounded` | Documentation only, not the source (U3) |

**How it was checked.** Each of the three areas was re-read by two independent
verifiers. No finding was refuted. The verifiers' own summary tallies do not all
match their verdict lists; the tallies in this report are counted from the
lists. The second bean-area verifier read only part of the bean sources.

**Second round.** Nine further readers.

- Four checks re-read the 37 statements then tagged 1/2, one check per
  statement: 21 confirmed, 16 corrected, none refuted, none left unchecked. Six
  corrections add detail, narrow a scope or fix names and line numbers (D01,
  H03, B05, G05, G13, L02); the corrected wording is used and the tag is 2/2.
  Ten negate a clause the first-round verifier had confirmed (B12, G01, G03,
  G06, G10, G11, H11, G12, L03, M02); the clause went to section 9.1 as D8 to
  D17 with both readings, and the rest of the statement is 2/2.
- One reader ruled on the seven disputed items. D1, D3, D4, D5 and D7 agree
  with an earlier reader and are in the body; D6 in part; D2 stayed in 9.1
  until the third reading.
- Four readers, two per item, read the 23 single-reader items: 35
  confirmations and 11 corrections in 46 verdicts, no refutation. All 23 are in
  the body.

**Third reading.** One further reader, on the same day, went to the source for
the 12 items then open in section 9.1 and for the one statement then at 1/2. It
ran no build, test or tool; it used `git show`, `git grep` and fetches of
source at the pinned revisions.

- D2 and the remainder of D6: the second-round rulings were confirmed, so each
  deciding fact now has two readers. Both statements are in the body.
- D8 to D17: reading B (the second-round check) is right on D8, D9, D10, D11,
  D13, D14, D15 and D16. On D12 reading B is right that both steps exist, and
  that is in the body; one sub-clause of it, on where upstream takes the
  forging mempool snapshot, is contradicted by the third reading and stays in
  section 9.1. On D17 each reading is right for one follow path, reading B for
  the single-peer path and reading A for the multi-peer path; the statement in
  the body is split by path.
- H05: both locli parser details were confirmed, with corrected line numbers.
- The third reading added detail in six statements (D6, D9, D11, D12, D15,
  H05). Each addition is marked where it occurs and has that reading as its
  only reader.

**Final numbers.**

- Tagged statements in sections 2 to 8: 217. Of these 200 are 2/2, 17 are 2/2
  after ruling, and none is 1/2.
- The 200: 139 were 2/2 after the first round, 37 moved up from 1/2 in the
  second round, 23 are the former single-reader items, and 1 is the pair of
  locli parser details in 3.13 (H05), which moved up from 1/2 with the third
  reading.
- The 17: 6 from the second-round rulings (D1, D3, D4, D5, D6, D7) and 11 from
  the third reading (D2 and D8 to D17). The D6 statement was extended in
  place, so it counts once.
- Section 9.1 holds 1 open item: the sub-clause of D12 on where upstream's
  `ForgingMempoolSnapshot` sits relative to the leadership check. The
  second-round check and the third reading differ on it, and each has one
  reader. All other items of 9.1 are settled and keep a pointer only.
- Section 9.2 is empty. Section 9.3 holds one item, the size projections of
  section 6, which cannot be verified from source.
- No verdict in the first two rounds was "refuted". The ten clauses of D8 to
  D17 are the places where a second-round reader contradicts a first-round
  one; the third reading decided them as listed above.

**Writer's own spot checks** (local sources only): the example lines in
`ok-1.txt`, `ok-2.txt` and `ok-3.txt`; the shipped `TraceOptions` in
`mainnet-config.json`; `CN T/Tracers/ChainDB.hs:779-800`; `CN T/API.hs:113`; the
writer's own readings on D1 and D2 (not the third reading described above; the
one on D2 stood in section 9.1 until the item was settled); and the full paths
of the cited bean files. In the second round: the locli parser lines
(`CN bench/locli/src/Cardano/Unlog/LogObject.hs:446-470`) for the split of H05
in 3.13. The writer's notes that stood in D9 and D17 pointed to other
statements of this report; they were not new readings of source.

**Not read or not done.**

- No node was run and no tool was executed (locli, the schema validator,
  cardano-recon, cardano-tracer, `trace-documentation`). The one execution in
  either round was a time-format string evaluated in a GHC interpreter for D7.
  Bean's layer check was read, not run.
- No relay was inspected. No ssh.
- No machine-format log from an 11.0.1 node was available.
- The cardano-node-wiki copy of the generated trace documentation.
- ekg-forward, the `serialise` wire encoding, and trace-forward 2.5.
- The legacy iohk-monitoring tracing.
- The items listed in section 10.
