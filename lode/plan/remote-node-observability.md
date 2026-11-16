---
type: PLAN
title: "Remote node observability — a live operator view of a bean node behind a reverse-SSH forward"
---

# Remote node observability

- **Status:** Proposed — design only, nothing implemented.
- **Date:** 2026-09-20 (revised 2026-09-20 after adversarial review)
- **Related:** [ADR-0007](../decisions/0007-node-to-client-interface.md) (the N2C surface this
  transport rides), [ADR-0035](../decisions/0035-leios-architecture.md),
  [the darwin-2 runbook](../runbooks/leios-darwin2-operations.md); and, in history at
  `84cc4711a` (removed by `ee45c36b1`, ADR-0040): ADR-0011 `bean-index`, ADR-0026 observatory
  streaming transport, ADR-0038 relay swarm as a bidirectional network window.
- **Review:** [2026-09-20 remote observability design review](../reports/2026-09-20-remote-observability-design-review.md)
  (verdict: build with changes). F1–F10 are absorbed below.
- **Owner split:** the tool is a `bean-ops` deliverable in `node-ops-tools`; only §6's accessors
  land here.

Design only. Nothing here is implemented. Every claim about current behaviour carries a
`file:line`; anything not read is marked **unverified**.

## 1. Decisions, up front

| Question | Decision |
|---|---|
| Transport | **SSH multiplexed from the operator's laptop**: N2C over a forwarded Unix socket, plus `ssh -L` to the node's loopback `/metrics`, plus an **incremental** log tail (not a 6 MB re-read). |
| New listener on darwin-2 | **None.** Both endpoints the tool uses already exist and stay loopback/0600-bound. |
| Where the tool runs | The operator's laptop. |
| Where time series live | The operator's laptop. **Zero new bytes written on darwin-2.** |
| View | **Local Swing GUI** on the laptop. Not a TUI (cannot plot the 24 h ring). Not a served web UI (design §9 / ADR-0026). `--dump` is the headless twin for tests. |
| Where the code lives | **`bean-ops`** module **`node-ops-tools`** (no ninth module — `lode/plan/cardano-bean-publication-doc-migration.md:58-60`). Only the §6 accessors land in `cardano-bean`. |
| Auth | **OpenSSH keys** (already the only way onto the box) + the N2C socket's existing `0600` mode. No new auth mechanism, no crypto written here. |
| Artifact pin | Pin on the **zw3rk cut version string** the GUI was built against, not on the negotiated N2C version (16..23 does not encode the bean build). |
| Requirement 7 join | Solved by turning on a **PROXY-protocol parser that is already in the tree** and putting HAProxy in front of the existing `ssh -R`. Without that, the join is *not* recoverable — see §8. |

Biggest risk is named in §14: the tool's own polling, not JFR.

## 2. What the node already exposes

### 2.1 N2C — running unconditionally today

`NodeToClientServer` is constructed and started with no flag guarding it
(`node-app/src/main/java/com/zw3rk/bean/node/FullNodeMain.java:889-890`, started `:915`).
It binds a Unix socket (`node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:131-134`),
default path `<dbDir>/node.socket` (`FullNodeMain.java:570-574`), `--socket <path>` to override
(`node-app/src/main/java/com/zw3rk/bean/node/NodeConfig.java:513`).

Mini-protocols served (`NodeToClientServer.java:61-69`, mux allowlist
`network-mux/src/main/java/com/zw3rk/bean/network/mux/Mux.java:81`):

| id | protocol | relevance |
|---|---|---|
| 0 | Handshake | versions 16..23 (`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/handshake/NodeToClientHandshake.java:49,52`), magic-gated |
| 5 | LocalChainSync | **req 3, 4** — whole-block roll-forward/backward (`.../localchainsync/LocalChainSyncServer.java:42-69`) |
| 6 | LocalTxSubmission | not needed by this tool |
| 7 | LocalStateQuery | 21 queries, dispatch at `node-app/.../localclient/LocalStateQueryDispatcher.java:133-144`, `:197-251` |
| 9 | **LocalTxMonitor** | **req 5, complete** — Acquire / NextTx / HasTx / GetSizes / Release (`.../localtxmonitor/LocalTxMonitorServer.java:59-95`) |

**Authentication: none.** The only access control is the file mode: `restrictSocketPermissions`
sets `rw-------` and *fails closed* if the filesystem refuses
(`NodeToClientServer.java:142-166`). `MAX_CONNECTIONS = 64` (`:76`) and a 10 s handshake
watchdog (`:84`) are DoS guards, not auth.

**A complete N2C client already exists and is publishable.**
`network-protocols/src/main/java/com/zw3rk/bean/network/protocols/n2c/NodeToClientSession.java:112`
gives `connect(Path socketPath, long networkMagic)`, then `query(byte[])` `:322`,
`monitor()` `:380` (`acquire` `:488`, `size` `:499` → `MempoolSize(capacityBytes, sizeBytes,
numberOfTransactions)` `:478`, `nextTransaction` `:506`), and `chainSync()` `:386`. The module
carries `cardano-bean.local-publication` (`network-protocols/build.gradle.kts:3`), so `bean-ops`
consumes it as a Maven artifact. **The tool writes no protocol code.**

### 2.2 `/metrics` — exists, opt-in, loopback by default

`node-app/src/main/java/com/zw3rk/bean/node/perf/MetricsServer.java:42` — JDK
`com.sun.net.httpserver`, one context `/metrics` (`:94`), Prometheus text 0.0.4.
Binds **loopback unless `--metrics-bind` names an interface** (`:60-62`, `:88-93`), with an
explicit off-box warning at `FullNodeMain.java:953-960`. Off unless `--metrics-port > 0`
(`NodeConfig.java:345` default 0, flags `:515-516`).

Series today (`MetricsServer.java:170-265`): `bean_blocks_noticed_total`,
`bean_blocks_adopted_total`, `bean_last_adopted_slot`, `bean_noticed_to_adopted_ms`,
`bean_fetched_to_adopted_ms`, `bean_heap_used_bytes`, and the peer-labelled
`bean_txsub2_ingest_{sessions,sessions_closed_total,offers_all_total,txids_all_total,idle_seconds,offers_total,txids_total}`.

**No network-byte, no RTT, no connection-count, no reorg, no mempool and no Leios series exist.**

Binding constraint on any addition: `MetricsServer.java:205-210` records
BEAN-ADR-20260817-22 — per-connection Prometheus labels are forbidden (unbounded cardinality);
per-peer families must use the bounded `TxIngestActivity.Sample#label()`
(`network-protocols/.../txsubmission2/TxIngestActivity.java:243`).

### 2.3 Peer state — three disjoint structures, no single registry

- **`ConsumerRegistry`** (`node-app/src/main/java/com/zw3rk/bean/node/ConsumerRegistry.java:60`)
  is the only table holding **both directions**. `snapshot()` `:185` returns
  `ConsumerSnapshot(id, connectedAt, lastRequestNextAt, requestNextCount, parked, blocksServed,
  lastServedSlot, lastRequestNextIntervalMillis, lastAnnounceToPullMillis)` `:199-208`.
  Direction is recoverable only from the id prefix — `inbound:`
  (`network-protocols/.../relay/RelayServer.java:838`), `outbound:`
  (`node-app/.../MultiPeerFollower.java:300`), `relay-egress:`
  (scheme set documented at `node-app/.../DiffusionWiring.java:71-84`).
  `lastAnnounceToPullMillis` is the **only inbound-peer latency signal that exists**.
- **`RttTracker`** (`network-protocols/.../keepalive/RttTracker.java:51`) —
  `ConcurrentHashMap<String, Reading>` `:60`, EWMA α=0.2 `:54`, `last(peer)` `:94`,
  `smoothed(peer)` `:100`. One shared instance for the node
  (`node-app/.../DiffusionWiring.java:57`). Probes **only outbound dials**; `Direction.INBOUND`
  exists (`node-app/.../KeepAliveRtt.java:43-44`) but is never passed in main sources.
  **It has no enumeration accessor** — you cannot list the peers it knows.
- **`PeerSelectionLoop`** (`network-protocols/.../peerselection/PeerSelectionLoop.java:104-109`,
  cold/warm/hot) is a library that **`node-app` never instantiates** — `PeerSelectionRuntime` has
  zero references from `node-app/src/main`. Do not design against it.

`PeerScoreboard.Stats(throughputBytesPerSec, samples, failures, latencyEwmaNanos)`
(`node-app/.../sync/PeerScoreboard.java:53-54`) is the **only** bytes/s-per-peer tracker in the
tree, and it is wired only into from-genesis bulk sync (`node-app/.../sync/FromGenesisSync.java:876`).
It is dead in steady state.

### 2.4 Byte counters — effectively absent

`Mux.ingressLoop` keeps `long sdus` / `long bytes` as **method locals**
(`network-mux/.../Mux.java:446-447`, accumulated `:486-487`) and writes them into one WARNING
line at teardown (`:521-531`), gated by `quietTermination` `:517`. Nothing reads them.
**Egress has no counter at all** (`Mux.java:627-722`, `StreamBearer.java:116-123`).
`MuxChannel` has `AtomicLong sent/received` (`MuxChannel.java:128-130`, `:191-192`, `:432-433`)
but they count **messages, not bytes**, and are exposed only through the package-private
`describe()` `:204-218`.

`BeanEventNames.MUX_SDU = "bean.mux.Sdu"` and `MEMPOOL_TX` are **declared**
(`node-observability-api/.../jfr/BeanEventNames.java:58,61`) but **no producer exists** — grep for
`jdk.jfr` in main sources yields only `node-app/.../perf/jfr/{BlockEvents,ForgeEvents,StageEvent}.java`
and `JfrStageTimer`/`LiveMetrics`.

### 2.5 Chain / fork state

- `ChainDb.tip()` lock-free `storage/.../ChainDb.java:1387`; `settledTip()` `:1398`;
  `atNumber(blockNo)` `:1646` (the contiguous "last N blocks" primitive — there is no
  `lastNBlocks(n)`); `tipVersion()` `:642` and **`awaitTipChange(version, timeout)` `:664`** —
  a push seam, no polling needed.
- `CandidateRegistry.candidateTips()` (`node-app/.../CandidateRegistry.java:141`) returns every
  peer's candidate tip; `fragment(peerId)` `:130` returns that peer's `CandidateFragment`, whose
  `snapshot()` (`consensus/.../CandidateFragment.java:315`) is `(anchorHash, headers)` —
  the intersection point plus up to k retained headers.
  **A live fork graph is therefore buildable today with no new retention**: the union of the
  canonical chain and each peer's (anchor, headers) is a real DAG.
  The one blocker is visibility: `MultiPeerFollower.registry()` is package-private
  (`node-app/.../MultiPeerFollower.java:1626`).
- **Historical forks are unrecoverable.** `ChainDb` is explicitly a single linear chain
  (`storage/.../ChainDb.java:1140-1141`); the displaced suffix is snapshotted only for
  restore-on-exception (`:1291`, restore `:1324` from the `catch` at `:1315`) and dropped on a
  successful switch (`rollbackToLocked` `:1297`, `VolatileFragment.truncateAfter` `:215`).
  `ChainDbReorgExecutor.ExecReport(outcome, tipBlockNo, ancestorBlockNo, ancestorStored,
  rollbackDepth, suffixBlocks, chunkBlocks, chunkBytes, bodiesFetched)`
  (`node-app/.../ChainDbReorgExecutor.java:210-225`) is **returned and discarded**.
  The only reorg trace is an INFO line `[reorg] rollback depth=… (tip slot … → ancestor slot …)`
  (`node-app/.../ReorgCoordinator.java:149-158`) — no hashes, no new tip, no timestamp.
  `sentry-forktracker/` in the working tree is untracked build residue (`git ls-files` empty);
  it was removed by `ee45c36b1 refactor(split): retain only zw3rk node source`. Treat it as dead.
- `TipEventV1(slot, blockNo, hash, adoptedAtMillis)`
  (`node-observability-api/.../tip/TipEventV1.java:33`) is an adopted-tip notification loaded by
  `ServiceLoader` (`FullNodeMain.java:6376-6390`, pump `node-app/.../TipEventSinkWiring.java:47-72`).
  **There is no rollback variant.** This is the cleanest existing seam for a push feed, and the
  one place a `RollbackEventV1` would belong.

### 2.6 Mempool — already complete

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java:64`.
`size()` `:4090`, `sizeLockFree()` `:4110`, `byteSize()` `:4141`, `capacityBytes()` `:4146`,
`txIds()` `:4082`, `snapshot()` `:3959`, `transactionRefs()` `:4071` ((txId,size) pairs),
`servedView()` `:4127` → `Served(list, generation, version)` `:1018`.
Per-tx: `Tx(…, int size, …)` `:182-191`, fee via `Transaction.fee()`
(`ledger-conway/.../Transaction.java:41`).
Change seams: `changeVersion()` `:4452` / `awaitChange(version, timeout)` `:4466`
(`MempoolChangeSignal.java:26,62,70,100`) and the single-slot `observe(TxObserver)` `:1720`.

Two honest gaps: `awaitChange` bumps **only on accept**, never on drain/evict, so a size watcher
must fall back to `servedView().version()`; and **per-tx arrival time is not exposed** —
`admittedAtSlot` is private (`:702`) and slot-valued, not wall-clock.

`MempoolTxMonitor` already renders exactly the inventory the tool wants
(`node-app/.../localclient/MempoolTxMonitor.java:54,84`).

### 2.7 Leios — rich, but string-only

`LeiosProducerService.status()` (`node-app/.../leios/LeiosProducerService.java:3494`, format
`:3548-3560`) is emitted every **60 s** (`STATUS_LOG_EVERY_MILLIS = 60_000` `:782`, gate
`statusLogDue` `:3481`, emit `:2558`). Fields, in order:

`EBs forged`, `EBs received`, `RBs announced`, `votes cast`, `votes received`,
`unknown-rb`, `certs ready`, `best-tally` (`rb <hash12> <pct>% signers/dropped,
is-bean-tip|NOT-bean-tip`), `live-tallies resolved/dropped-unrecoverable/invalid` (the
`recovered` counts were removed with HC64, 2026-11-16),
`certify decisions/embeds/last-skip`, `vote-skips tip-not-announcer/no-closure/window-missed/
no-local-seat/expired-backlog`, `pulse-age`, `own-vote-in-cert(seat:before/total)`, then seven
optional fragments: `vote-egress`, `eb-closure`, `voting=SUSPENDED`, `closure-repair`,
`vote-validate`, `offer-book`, `vote-dedup`.

Same 60 s tick also emits `🔎 leios tallies (top by weight)` (`:2561`, builder `tallyDump()`
`:3618-3650`, ≤12 rows) and `🗳 vote-ledger` (`:2563-2566`, builder
`node-app/.../leios/LeiosVoteLedger.java:530`, fields `:542-557`: `votable`, `voted`, rate,
`spec-excluded catchup/moved-past/shutdown`, `misses no-closure-exhausted/no-closure-timeout/
too-late-closure/other/unknown-rb`, `pending`, plus optional `unattributed`, `closure-check`,
`late-votes-finalized`, `retro-resolved-unknown-rb`).
Per-EB rows go to `vote-ledger-<network>.csv` (header `LeiosVoteLedger.java:106-108`).

**There is no Leios query API.** The counters exist as `AtomicLong` fields
(`LeiosProducerService.java:523,532,544,546,551,554,560,563,565,567,570,579,582,585`) but have
**no getters** — they are reachable only through the formatted `status()` string. The only
structured seam is the *push* observer `LeiosVoteAccounting`
(`node-app/.../leios/LeiosVoteAccounting.java:29-79`).

## 3. Per-requirement verdict

`E` = exists today · `A` = needs a new read-only accessor · `I` = needs new instrumentation ·
`X` = not cheaply available.

| # | Requirement | Source | Verdict |
|---|---|---|---|
| 1a | Outbound peers + RTT | `RttTracker` `.../keepalive/RttTracker.java:51`; values `:94,:100` | **A** — values exist, no enumeration accessor |
| 1b | Peer list, both directions, with age/served/parked | `ConsumerRegistry.snapshot()` `.../ConsumerRegistry.java:185` | **E** in-process; **A** to reach it remotely |
| 1c | Inbound-peer latency | `lastAnnounceToPullMillis` `ConsumerRegistry.java:207`; KeepAlive responder records nothing (`RelayServer.java:1000-1004`) | **A** (proxy metric) / **I** for true inbound RTT |
| 1d | Inbound peer *identity* | every inbound peer is `127.0.0.1:<ephemeral>` (`ConsumerRegistry.java:36-40`, `RelayServer.java:838,981-983`) | **X** today → **E** once §8 lands |
| 2a | Bytes/s per bearer, ingress | `Mux.java:446-447,486-487` — method locals, logged at teardown only | **I** |
| 2b | Bytes/s egress | no counter anywhere (`Mux.java:627-722`) | **I** |
| 2c | Bytes/s per mini-protocol | `MuxChannel` counts **messages** only (`MuxChannel.java:128-130`) | **I** |
| 2d | Bytes/s per real inbound peer, **without touching the node** | `ss -tin` on the forwarder `x` | **E** (off-node) |
| 3a | Current tip | `ChainDb.tip()` `storage/.../ChainDb.java:1387`; push via `awaitTipChange` `:664`; also N2C `GetChainPoint`/`GetChainBlockNo` (`LocalStateQueryDispatcher.java:139-140`) | **E** |
| 3b | **Live** fork graph | `CandidateRegistry.candidateTips()` `:141` + `fragment().snapshot()` `CandidateFragment.java:315` | **A** — only `MultiPeerFollower.registry():1626` visibility blocks it |
| 3c | **Historical** forks / reorg log | `ExecReport` discarded (`ChainDbReorgExecutor.java:210-225`); losing suffix truncated (`ChainDb.java:1297`) | **I** — genuinely new retention |
| 4 | Latest blocks | `ChainDb.atNumber(n)` `:1646`, or N2C LocalChainSync (`LocalChainSyncServer.java:42-69`) | **E** |
| 5 | Mempool size + items | N2C LocalTxMonitor `GetSizes`/`NextTx` (`LocalTxMonitorServer.java:81-86,70-76`); handler `MempoolTxMonitor.java:84` | **E**, complete |
| 5b | Per-tx arrival time | `admittedAtSlot` private, slot-valued (`Mempool.java:702`) | **X** — do not promise it |
| 6a | Leios status (25 fields) | `LeiosProducerService.status():3494`, logged 60 s `:2558` | **E** via log tail; **A** for a struct |
| 6b | Vote ledger + miss breakdown | `LeiosVoteLedger.summaryLine():530`; CSV `:106-108` | **E** via log/CSV |
| 6c | Per-RB tallies | `tallyDump():3618` | **E** via log tail |
| 6d | Vote wire hops | `VTRACE` (`network-protocols/.../leios/demo/LeiosVoteTrace.java:167-183`) | **E**, but high volume — sample only |
| 7 | Relay swarm | see §8 | **A** (one flag) + off-node collector |

Honest summary: **4, 5, 6 are already there.** **1 and 3b need three trivial accessors.**
**2 and 3c are the only real work**, and 2's most valuable half (real inbound peers and their
byte rates) can be taken off the node entirely.

## 4. Transport

### Chosen: one SSH ControlMaster from the laptop, three channels over it

```
laptop                                             darwin-2 (aarch64-darwin-2.lan)
┌────────────────────────┐   ssh -N -M            ┌──────────────────────────────┐
│ bean-observe (GUI)     │══════════════════════▶ │ sshd                         │
│  ├ N2C client ─────────┼─ -L /tmp/bn/l.sock:<abs dbDir>/node.socket ─▶ node.socket │ 0600
│  ├ HTTP scraper ───────┼─ -L 19100:127.0.0.1:<metricsPort> ───────▶ /metrics    │ loopback
│  └ log tailer ─────────┼─ exec: incremental tail (offset, 2 MB cap) ───────────▶ │
│  └ swarm collector ────┼──▶ x.zw3rkpool.com: ss -tin '( sport = :3001 )'        │
│ ring buffer (24 h)     │                                                        │
└────────────────────────┘                        └──────────────────────────────┘
```

Why:

1. **It adds no listener.** The box has already been taken down once by resource exhaustion
   (`lode/runbooks/leios-darwin2-operations.md:215-217`). N2C is already listening
   (`FullNodeMain.java:889,915`) and `/metrics`, when enabled, is loopback-only
   (`MetricsServer.java:60-62`). Neither becomes reachable off-box.
2. **Auth is solved and is not ours.** OpenSSH public-key auth is the only way onto darwin-2
   already; the socket adds a `0600` owner check (`NodeToClientServer.java:142-166`).
   A new authenticated TCP endpoint would mean designing a token scheme on a block producer —
   strictly worse for no gain.
3. **It is the established pattern.** `scripts/leios-vote-table.py:58-72,629-630` already runs on
   the laptop and SSHes into `aarch64-darwin-2.lan`, with the recorded agent-flake bypass
   `-o IdentityAgent=none -o IdentitiesOnly=yes -i ~/.ssh/id_rsa` (`:64-65`).
4. **Local socket path stays short.** `/tmp/bn/l.sock` is 15 bytes, far inside the ~104-byte
   `sun_path` limit (`lode/runbooks/leios-darwin2-operations.md:341`). Never forward into a
   worktree path.

Mechanics:

- Tool-owned SSH options, so `~/.ssh/config` is not required:
  `ControlMaster=auto`, `ControlPath=/tmp/bn/%C`, `ControlPersist=60s`,
  `ServerAliveInterval=15`, `ExitOnForwardFailure=yes`, **`StreamLocalBindUnlink=yes`**
  (without it the second run dies on `bind: Address already in use`).
- A dead tunnel must fail loudly. A GUI showing a frozen last-good *chart* is worse than one
  showing `DISCONNECTED`.
- The *remote* side of a stream-local forward must be an **absolute** path; sshd does not expand
  `~`. Default `/Users/<user>/bean/leios/db/leios/node.socket` (~50 bytes, inside the ~104-byte
  `sun_path` limit at runbook `:339`). Re-read it from `ps` after any supervisor change; never
  trust the supervisor's prose header (`lode/runbooks/leios-darwin2-operations.md:207-208`).
- The node deletes and re-binds the socket on every start (`NodeToClientServer.java:131-133`).
  After a supervisor respin the tool must reconnect and re-handshake, not retry reads.
- **`bean-wallet` already connects to exactly this socket** (`lode/runbooks/…:41-52`), which is
  standing proof the transport works: it is the era-agnostic replacement for `cardano-cli`, which
  cannot query Dijkstra and sums silently to zero under `2>/dev/null` (`lode/runbooks/…:12-33`).
  One constraint carries over — the client must run on **the same bean jars as the node**
  (`lode/runbooks/…:41-52`), so `bean-observe` pins the **artifact version string** it was built
  against (the mockup's `bundle …` line) and refuses to decode era bodies from a different cut.
  The negotiated N2C version (16..23) is a protocol handshake, not a build id.

### Fallback, in order

1. **`/metrics` unavailable** (port 0 today, `NodeConfig.java:345`): the GUI runs on N2C + log
   tail alone. Requirements 3a, 4, 5 are unaffected; 1 and 2 degrade to the off-node `ss`
   collector.
2. **N2C unavailable** (socket path wrong, 64-connection cap `NodeToClientServer.java:76`):
   fall back entirely to bounded log tail. Everything becomes 60 s-granular, and mempool
   inventory is lost.
3. **Never** propose opening a port. `--metrics-bind 0.0.0.0` is out of scope for this tool; the
   node already warns about it (`FullNodeMain.java:953-960`).

### Rejected

- **A new authenticated TCP/HTTP endpoint on the node.** New listener, new auth code, new
  failure surface, on a producer, to reach data an SSH tunnel already reaches.
- **Push from the node to a collector.** Requires the node to hold a connection out, to buffer on
  disk when the collector is down, and to have a retention policy — on the box that ran out of
  disk. Also inverts the trust direction.
- **Pull-from-log only.** Sufficient for 4/5/6, useless for 1/2/3b, and the 5 GB log
  (`lode/runbooks/leios-darwin2-operations.md:305`) makes anything but a bounded tail a hazard.

## 5. Push vs pull, and where state lives

**Pull, at two rates, into a laptop-side ring buffer. The node stores nothing new.**

| Channel | Rate | Why |
|---|---|---|
| N2C LocalChainSync | event-driven (`requestNext`) | tip, blocks, laptop reorg ring from `RollBackward`; `ChainDb.tip()` is lock-free (`ChainDb.java:1387`) |
| N2C `GetChainPoint` / `GetChainBlockNo` | 1 s fallback | only if chain-sync is down |
| N2C LocalTxMonitor `GetSizes` | **≥ 10 s** until P1 gauges | `Acquire` takes `Mempool.snapshot()` under the ingest `synchronized` monitor (`Mempool.java:3959`) and wraps every body in `GenTx`. A 2 s poll is producer-touching load. Prefer lock-free `/metrics` gauges once they exist. |
| N2C LocalTxMonitor `NextTx` walk | on demand, operator button | a full inventory walk is O(mempool); never on a timer. Bodies cross the tunnel; the tool hashes and discards them in memory (see §9). |
| `/metrics` scrape | 5 s | matches Prometheus convention; counters are cumulative; optional |
| `node.log` tail | 15 s, **incremental offset**, cap **2 MB**/tick | Leios lines are 60 s-periodic. `stat` size, `tail -c +N`; a shrink is rotation and resets the offset. The 6 MB figure was a one-shot forensic pull, not a poller (`lode/runbooks/leios-darwin2-operations.md:311-312`). |
| `ss -tin` on `x` | 10 s | gives real peer IPs and per-connection `bytes_acked` / `bytes_received` |

Retention and footprint, stated as the brief requires:

- **On darwin-2: 0 bytes.** No file is created, no log line is added, no counter is persisted.
- **On `x`: 0 bytes.** `ss` is read-only.
- **On the laptop:** one ring buffer, 24 h at the rates above. ~30 series × 86 400 s / mean 3 s
  ≈ 0.9 M samples; at 16 B/sample (u32 ts + f64 value) that is **~15 MB**, plus a capped
  1 000-entry block ring and a 200-entry reorg ring. Written to
  `~/.cache/bean-observe/<host>-<network>.ring` as a fixed-size mmapped file, preallocated, so it
  cannot grow. Older data is *not* kept: if you want history, feed `bean-index` (§10).
- Rates 2 and 3 are the ones that need history, and 24 h is enough for both: a bytes/s graph is
  read over minutes, and the Leios overlay stalls the runbook documents run 44–90 min
  (`lode/runbooks/leios-darwin2-operations.md:318-328`).

Two disciplines this must not get wrong:

- **Cumulative counters are read as marginal rates between consecutive samples**, never divided by
  uptime (`lode/runbooks/leios-darwin2-operations.md:315`).
- **The tool never truncates or rotates `node.log`.** Other tools mine it: truncating to the last
  50 MB once cut the flood-throughput `REVALIDATE` series from 7 932 samples to 848
  (`lode/runbooks/leios-darwin2-operations.md`, §5). Rotation belongs to `~/bean/disk-guard.sh`
  alone. `bean-observe` reads incrementally and writes nothing on the box — this is the same rule
  as "0 bytes on darwin-2", stated for the one file where it is tempting to break it.

## 6. What must be added to the node

Five changes, ranked by value/risk. Every one is read-only. Nothing is always-on that is not
already always-on.

Three repo gates constrain where they may go, and they are cheap to trip:

- **`node-diagnostics` is not a home for any of this.** It has no `main()` and is a library of
  *offline* analysis; its public surface is contract-pinned by
  `config/architecture/node-diagnostics-supported-api.txt` and enforced by three scripts run from
  `make boundary-check` (`Makefile:75-78`). Adding a public API there is a gated change for no gain.
- **Any new `cardano.bean.*` system property must be documented** in
  `lode/research/multi-network/system-properties.md` or `scripts/check-config-key-docs.sh` fails
  (rationale in its header, `:1-27`). This applies to N4's proposed opt-out flag.
- **`node-observability-api` is the one module designed for this.** `TipEventSinkProviderV1` is a
  working `ServiceLoader` seam, not a hypothetical: `node-ops-forge` registered a real provider
  against it (`META-INF/services/…TipEventSinkProviderV1`, at `84cc4711a`), and the node loads it
  at `FullNodeMain.java:6376-6390`. If any node-side *push* is ever wanted, that is the seam —
  but this design needs none.

### N1 — `RttTracker.snapshot()` (required for req 1a)

```java
/** All peers with a reading, as an immutable point-in-time copy. */
public Map<String, Duration> smoothedAll();
```
`network-protocols/.../keepalive/RttTracker.java` — the map is already a `ConcurrentHashMap`
(`:60`) and `Reading` is immutable (`:57`). ~8 lines, no call-site change.
**Justification:** `last`/`smoothed` (`:94`, `:100`) require a key you do not have; there is no way
to discover which peers the tracker knows.
**Failure mode if it breaks:** the copy is inconsistent across peers under concurrent `record`.
That is acceptable for a display and must be said in the javadoc. No production path reads it.

### N2 — a `/peers` JSON context on the **existing** `MetricsServer` (req 1b, 1c, 3b)

`MetricsServer.java:94` already calls `server.createContext("/metrics", …)`. Add a second context
on the same `HttpServer`, same bind, same loopback default, rendering JSON:

```
{ "peers":[ {"id":"outbound:1.2.3.4:3001","dir":"out","connectedAtMillis":…,"requestNextCount":…,
             "parked":false,"blocksServed":…,"lastServedSlot":…,"announceToPullMillis":…,
             "rttMillis":12.3,"rttEwmaMillis":11.8,"ingestIdleSeconds":…} … ],
  "candidates":[ {"peer":"…","tipSlot":…,"tipBlockNo":…,"anchorHash":"…","headerCount":…} … ] }
```
Sources: `ConsumerRegistry.snapshot()` (`:185`), N1, `TxIngestActivity.samples()` (`:320`),
`CandidateRegistry.candidateTips()` (`:141`) + `fragment().snapshot()`
(`CandidateFragment.java:315`).

**Why JSON and not Prometheus:** BEAN-ADR-20260817-22 (`MetricsServer.java:205-210`) forbids
per-connection labels. A JSON document has no cardinality contract to violate. Aggregates
(`bean_peers_inbound`, `bean_peers_outbound`, `bean_peer_rtt_ms{quantile}`) can still go into the
Prometheus families.
**Justification:** one `createContext` call reuses an endpoint, a bind policy, a lifecycle and an
exception handler that already exist. A separate server would duplicate all four.
**Failure mode:** a render throw. Copy `MetricsServer.java:107-119` verbatim — log server-side,
return a fixed information-free 500, always `exchange.close()`. A handler that abandons the
exchange blocks the scraper until its own timeout on every poll.
**Cost:** `ConsumerRegistry.snapshot()` allocates a list per call (`:185-192`); at 5 s with tens of
peers that is noise.

### N3 — widen `MultiPeerFollower.registry()` to public (req 3b)

`node-app/.../MultiPeerFollower.java:1626`, package-private today. One modifier. Without it N2 has
no path to the candidate fragments.
**Failure mode:** none at runtime; it widens an API surface. Acceptable — `CandidateRegistry`'s
own accessors are already public and read-only.

### N4 — mux byte counters (req 2, the only genuinely new instrumentation)

Three hook points, all of which already execute per SDU:

| where | today | add |
|---|---|---|
| `Mux.java:486-487` | `bytes += SduHeader.SIZE + sdu.length()` — a **local** | publish to a `volatile long ingressBytes` field |
| `Mux.java` egress (`writeSdu` `:627`, `writeChunksAtomic` `:640`) | nothing | a `LongAdder egressBytes` |
| `MuxChannel.java:191,432` | `sent`/`received` message counts | add `LongAdder bytesOut/bytesIn` alongside |

Plus `Mux.stats()` returning `record MuxStats(String peerLabel, long ingressBytes, long
egressBytes, Map<Integer,long[]> perProtocol)`, and a registry of live `Mux` instances to
enumerate — `RelayServer` already keeps `Set<Mux> activeMuxes` (`RelayServer.java:209`,
added `:900`).

**Justification:** requirement 2 has no other source. The per-bearer ingress value is *already
computed*; only the publication is new.
**Failure modes, honestly:**
- Ingress is single-threaded per bearer (`ingressLoop` on one virtual thread, started
  `Mux.java:436`), so a plain `volatile` store costs a store-release per SDU and cannot contend.
- **Egress is multi-threaded** — several mini-protocols write the same bearer. Use `LongAdder`,
  never `AtomicLong`: an `AtomicLong` CAS on the shared egress path of a block producer under a
  600 tx/s flood is a real contention risk, and this is a display feature. If a measurement (not a
  guess) shows even `LongAdder` costs, gate the whole thing behind
  `-Dcardano.bean.mux.bytecount` default-off — and then it must be added to
  `lode/research/multi-network/system-properties.md` or `scripts/check-config-key-docs.sh`
  fails (see its header, `:1-27`).
- If the counters are wrong, a graph is wrong. Nothing on the consensus path reads them.

**Do not** implement this as a JFR `bean.mux.Sdu` event, despite the name being reserved
(`BeanEventNames.java:58`). Per-SDU JFR events at line rate are a far larger cost than a
`LongAdder`, and they would grow the JFR repository — see §14.

### N5 — a structured Leios snapshot (req 6, phase 3 only)

`LeiosProducerService` already exposes six public getters
(`rbAnnouncementsObserved`, `voteSkipTipNotAnnouncer`, `voteSkipNoClosure`,
`voteSkipWindowMissed`, `voteSkipNoLocalSeat`, `voteSkipExpiredBacklog` at `:2695-2720`) plus
committee accessors at `:1970-1995`. N5 starts from those, then extracts `record LeiosStatusV1(...)`
for the rest; `status()` renders *from* the record so the log line stays byte-identical (golden
test).
**Why this is phase 3, not phase 1:** parsing the existing line is ugly but works today and costs
the node nothing. Do it only if the parse proves brittle in practice.
**Failure mode:** a refactor of a 25-field format string on a live producer's most-read log line.
Gate it on a golden test asserting the rendered string is unchanged.

### F2b — lock-free mempool gauges on `/metrics` (P1, before N2)

`bean_mempool_txs` from `Mempool.sizeLockFree()` (`:4110`); `bean_mempool_bytes` from
`servedView()` arithmetic, **not** `byteSize()` (`:4141` is `synchronized`). No cardinality
issue. This is the size path the GUI should prefer over N2C `Acquire`.

### Explicitly rejected node changes

- A reorg event store. Requirement 3c wants it, but retaining losing suffixes means new
  persistence on the disk-constrained box. Instead: **the laptop derives reorgs** from the N2C
  LocalChainSync `MsgRollBackward` stream it is already consuming, and keeps its own 200-entry
  ring. Same information, zero node cost. A node-side `RollbackEventV1` beside
  `TipEventV1` (`node-observability-api/.../tip/TipEventV1.java:33`) is the right long-term home,
  but it is not needed for this tool.
- Inbound KeepAlive probing. `Direction.INBOUND` exists unused (`KeepAliveRtt.java:43-44`) and the
  responder only echoes (`RelayServer.java:1015-1019`). Probing inbound peers means the producer
  initiating traffic to unauthenticated dialers. Use `lastAnnounceToPullMillis`
  (`ConsumerRegistry.java:207`) instead; it is a delivery-path latency, which is what an operator
  actually cares about.

## 7. Requirement 3 — the fork view

The live graph needs no new retention (§2.5). The GUI holds:

- the canonical spine from `ChainDb.atNumber()` (`ChainDb.java:1646`) walked back N from `tip()`;
- one branch per peer from `CandidateFragment.snapshot()` `(anchorHash, headers)`
  (`CandidateFragment.java:315`), attached at its anchor;
- a reorg ring built on the laptop from LocalChainSync `MsgRollBackward` — each entry
  `(atMillis, oldTip, newTip, intersection, depth)`, which is strictly more than the node's own
  `[reorg]` line carries (`ReorgCoordinator.java:149-158`).

Tie-break ordering, if the view ever ranks branches, must use the node's rule and not invent one:
`SelectView(blockNo, slot, issuer, issueNo, tieBreakVRF)`
(`consensus/.../SelectView.java:42`) with `ChainOrder` restricted to depth 5.

## 8. Requirement 7 — the relay swarm, and the `127.0.0.1` problem

### The constraint, confirmed

Every inbound peer arrives as `127.0.0.1:<ephemeral>` through the reverse `ssh -R`. The codebase
states this in five places: `ConsumerRegistry.java:36-40`, `RelayServer.java:838`, `:981-983`,
`:1185-1189` (the per-IP eclipse cap is waived for loopback for exactly this reason),
`network-protocols/.../peerselection/PublicAddressFilter.java:33`. The research digest adds that
`RelayHealthCheck` proves reachability but still "can't count distinct external inbound peers"
(`lode/research/ouroboros-network/block-diffusion-and-pull-trigger.md:186-189`).

### Is the join key recoverable today? No.

The candidate join is `(node: 127.0.0.1:<ephemeral>)` ↔ `(x: realIP:realPort → 127.0.0.1:<R-port>)`.
The ephemeral port on darwin-2 is chosen by darwin-2's `sshd` when it opens the local connection
for a forwarded channel. **sshd does not record or expose the mapping** between the inbound
channel on `x` and the local socket it opens on darwin-2. So the only join available is **timing
correlation** — match a bean `🤝 inbound … handshake OK` timestamp against an `ss` connect on `x`
— which is ambiguous under concurrent connects and is a heuristic, not an identity. Do not ship it
as one.

### The fix that is already 95 % written

`ProxyProtocolHeader` — a hardened HAProxy PROXY v1/v2 reader — **exists in the tree**
(`network-protocols/.../relay/ProxyProtocolHeader.java:25-115`): v1 and v2, `Proxied`/`Local`/
`Absent` sealed result, byte-pushback so un-proxied siblings still work, `V1_MAX_LEN=108`,
`V2_MAX_LEN=1024`, and a deadline against dribbled headers (BEAN-AR2-20260818-16, `:95-110`).
`RelayServer` already consumes it and **rewrites the peer label to the real client IP**:

```java
peer = "inbound:/" + proxied.source().getHostAddress() + ":" + proxied.sourcePort();
```
`network-protocols/.../relay/RelayServer.java:875` (guarded by `expectProxyHeader`, `:866`;
the per-IP accounting key deliberately stays the socket address, `:832-836`).

**It is unreachable from the node binary.** `FullNodeMain.java:896-913` calls the 9-arg
constructor, whose last parameter is `forwardedInbound`, and which hardwires
`expectProxyHeader = false` (`RelayServer.java:497-519`, `false` at **`:518`**).
There is no `--expect-proxy-header` flag in `NodeConfig`.

### The change

**Node (one flag):** add `--expect-proxy-header` / `BEAN_EXPECT_PROXY_HEADER` to `NodeConfig`
(beside `--inbound-forwarded`, `NodeConfig.java:549`) and pass it to the 10-arg canonical
constructor (`RelayServer.java:528-541`). Default **off** — byte-identical behaviour when unset.

**Forwarder `x` (no node change):** put HAProxy in TCP mode in front of the existing tunnel:

```
frontend n2n       bind :3001                 default_backend darwin2
backend  darwin2   server d2 127.0.0.1:<R-port> send-proxy-v2   # <R-port> = the ssh -R port
```
Peer → `x:3001` → HAProxy prepends PROXY v2 carrying the real source → existing `ssh -R` →
darwin-2:3003. HAProxy must **own** `x:3001`, so the `ssh -R` on darwin-2 must move to a loopback
port on `x` and be restarted (a brief inbound outage). That is a change to the live tunnel
command the supervisor owns.

bean rewrites the peer label for `ConsumerRegistry` and `TxIngestActivity` (`RelayServer.java:875`,
passed at `:1035`). **It does not rewrite the mux drop log** — `RelayServer.java:904` still sets
`mux.peerLabel("in " + socket.getRemoteSocketAddress())`, so teardown stays `127.0.0.1` until
that one line uses the proxied source. The per-IP eclipse cap stays keyed on the socket address
(`:833-837`) and stays waived for loopback (`:1183-1191`); PROXY does not restore that defence.

Un-proxied peers still work with the flag on: `ProxyProtocolHeader.parse` peeks 12 bytes and
returns `Absent` with pushback (`:151-171`). A peer that sends fewer than 12 bytes and stalls is
logged as a malformed PROXY header rather than a handshake timeout — misleading text, not a
drop.

Two things to check before shipping it, not after:

1. **Label cardinality.** The `TxIngestActivity` label becomes real public IPs.
   `stableLabel(peer)` (`TxIngestActivity.java:243-260`) already strips the ephemeral port on
   accepted connections (`inbound:/20.0.0.11:51234` → `inbound:/20.0.0.11`), so `/metrics`
   cardinality stays bounded. Real IPs live in `/peers` JSON; Prometheus keeps `stableLabel`.
2. Roll out flag-off, confirm HAProxy is in the path, then flip.

### Until then, and in parallel: collect from `x`

`x` is `x86_64-linux-1.zw3rk.com` (`lode/research/ouroboros-network/block-diffusion-and-pull-trigger.md:175`),
so `ss` is available and gives everything the node cannot:

```sh
ss -tin state established '( sport = :3001 )'   # real peer IPs, rtt, bytes_acked, bytes_received
```
This answers **req 7 (swarm breadth and identity)** and the inbound half of **req 2 (bytes/s per
peer)** with **zero node change and zero producer risk** — strictly better than instrumenting the
producer for the same numbers. `ss -i` also reports the kernel's own RTT per connection, which is
a truer inbound latency than anything the node could measure.

The tool therefore joins three views: node-side outbound (N2C + `/peers`), node-side inbound
(counts and delivery latency, identity-less until the flag lands), and `x`-side inbound (real
identity and bytes). The GUI must **label which view each number came from**, because they will
disagree — `x` counts TCP bytes including the tunnel's own framing; the node counts SDU bytes.

### The `bean-relays` swarm proper — a fourth view, and it is not in this repo

"Relay swarm" in the operator's request most likely means the multi-region `bean-relays` fly swarm,
not only the `x` forwarder. That code — `RelayService`, `RelayFollower`, `RelayBootstrapDialer`,
`--relay-mode`, `cloud/relay-fly/` — **is not in this tree**; `git ls-files` retains only
`RelayServer` (the inbound N2N listener). It moved to `bean-ops` with the ADR-0040 split
(`git show 84cc4711a:lode/decisions/0040-three-owner-repository-boundary.md`).

Design consequence, and it is a good one: **the swarm collector is a `bean-ops` concern end to
end**, in the same repo as the swarm it observes and the tool that displays it. Nothing about
requirement 7 argues for a change to the retained node beyond the single `--expect-proxy-header`
flag above.

Read `git show 84cc4711a:lode/decisions/0038-relay-swarm-bidirectional-network-window.md` before
building the swarm half. It records two failure modes the collector must be able to *show*, both
observed live on 2026-07-06 and both invisible to a naive "is it up" check:

- **One-way.** `RelayBootstrapDialer` (#89) is serve-only — it PeerSharing-advertises bean's
  address and never runs an initiator follow — so nothing reads an external chain into the swarm.
- **Frozen-stale.** Non-fed machines follow a sibling, so when a feed froze, `sjc`/`iad`/`nrt`
  stranded **~1165 blocks** behind `fra` while all three reported `Δ=0` — "current relative to
  their frozen upstream". The `⚠ PARKED` heartbeat measures forward progress with no absolute-lag
  reference and could not tell frozen-stale from a quiet chain.

**Therefore the swarm panel must show absolute lag against a reference tip, never per-machine
forward progress.** A swarm view that would have read green through that incident is worse than no
swarm view. The reference tip is the producer's own `ChainDb.tip()` over N2C, which the tool
already holds.

## 9. Security

- **Who may connect: whoever already holds an SSH key for darwin-2.** That is the entire
  authorisation model, and it is unchanged by this design. No token, no TLS, no new secret, no
  hand-rolled anything — the mechanism is OpenSSH public-key auth.
- **No unauthenticated listener is proposed, and no existing bind is widened.** `/metrics` stays
  loopback (`MetricsServer.java:60-62,88-93`); the N2C socket stays `0600`
  (`NodeToClientServer.java:142-166`). If `--metrics-bind` is ever set to a non-loopback address
  for this tool, the design has been implemented wrong — the node itself warns about it
  (`FullNodeMain.java:953-960`).
- **This tool exposes a block producer's mempool contents and peer topology.** Both are
  exploitable: mempool inventory enables front-running, and peer topology enables targeted
  eclipse. Consequences, non-negotiable:
  - the ring buffer is `0600` under `~/.cache`, on the operator's machine only;
  - **no export path in phase 1** — no ClickHouse push, no shared dashboard, no HTTP serve of the
    GUI (not even loopback), no screenshot-to-chat of the peer table;
  - the mempool *inventory* walk is operator-initiated, never on a timer. `NextTx` replies with
    the full era-wrapped `GenTx` (`LocalTxMonitorServer.java:70-74`), so bodies *do* cross the
    tunnel. The tool hashes and discards each body in memory; the ring never stores bodies; the
    inventory view is ids + sizes only. Do not enable `MempoolTxMonitor.TRACE`.
- **The `/peers` context inherits `/metrics`' posture and must not be given a weaker one.** It is
  strictly more sensitive than `/metrics` is today, so if the two ever need to differ, `/peers`
  is the one that gets the stricter bind, not the looser.
- The `x`-side collector runs `ss` read-only. It must not be given the ability to change HAProxy
  or the tunnel.

## 10. What this must not duplicate

Everything in this section was **removed from this repo** by `ee45c36b1 refactor(split): retain
only zw3rk node source` (ADR-0040). The last full-source commit is **`84cc4711a`** — read those
files with `git show 84cc4711a:<path>`. The directories `sentry-*/`, `node-ops-*/`, `bean-index`
artifacts and `kalxas-*/` in the working tree are stale `build/` output with no source
(`git ls-files` on each returns nothing).

- **`bean-index`** (Kalxas) already answers every chain-level Leios question over HTTP —
  `git show 84cc4711a:bean-index/src/main/java/io/iohk/cardano/bean/index/http/OgmiosRpc.java`
  L144-150 (declaration), L322-385 (handlers): `queryLeios/endorserBlocks`, `/endorserBlock`,
  `/votes`, `/voterParticipation`, `/ebTxRefs`, `/onchainCerts`, `/status`; the same data as REST
  at `RichHttpServer.java:319-399` (`/leios/status`, `/leios/ebs`, `/leios/eb/<hash>[/votes|/tx-refs]`,
  `/leios/voters`, `/leios/rb-certs`). ADR-0011
  (`git show 84cc4711a:lode/decisions/0011-bean-index-component.md`).
  **This tool is a live view with a 24 h ring, not an index.** Anything chain-wide, or older than
  24 h, is a `bean-index` query — link to it, do not recompute it.
- **The sentry/observatory stack** (Kalxas) already does edge capture → CBOR batch over HTTPS →
  ClickHouse → a Cloudflare-fronted observatory, deployed in 12 regions with a magic-164 entry.
  Do not build a second ingest path. Two specific pieces exist if this tool ever needs them, and
  this design deliberately needs neither: `sentry-spool/.../Spool.java` (CRC-framed append-only
  segments, torn-tail truncation, bounded, ack/replay) and `sentry-event/.../SentryEventCodec.java`.
  **Pull-only means no queue, no spool, no retention policy on the node.** That is the point.
- **ADR-0026** (`git show 84cc4711a:lode/decisions/0026-observatory-streaming-transport.md`) is the
  lesson to read *before* anyone proposes a web UI for this: SSE over a Cloudflare Durable Object
  hub was built, failed (the DO was evicted between alarm ticks), and was replaced with WebSocket +
  Hibernation. A **local Swing window on the laptop** has none of that surface — no listener, no
  browser URL, no Durable Object. That is why the view is a desktop GUI and not a served dashboard.
  A TUI cannot plot the 24 h ring the design already allocates.
- **The node's own capture story stops at the network boundary.** The sentry fleet observes what
  *peers* show a sensor; nothing in it exports node-internal state (mempool depth, vote ledger, seat
  status, forge skips, closure canaries). That gap is exactly and only what this tool fills — and
  it is why the answer is a new *view*, not a new *pipeline*.
- **`scripts/leios-vote-table.py`** already builds the Leios roll-call from the kleioscan API plus
  the node's `committee seats:` log line (`:7-11,32,89`). Reuse its output; do not re-derive the
  seat ordering — that line is the **only** place the seat ordering exists (`:7-9`).
  One defect not to copy: `:89` does `grep -ah … {logpath}` — a **whole-file grep of a 5 GB log**,
  exactly what the runbook forbids (`lode/runbooks/leios-darwin2-operations.md:305`).
- **`scripts/leios-latency-cdf.py`** is the model to follow instead: it joins `VTRACE` hops
  (`:44-45`) into announce→closure→cast→serve→recv CDFs from a **bounded `--mb 60` tail** (`:468`,
  `:622-647`), with `--local <file>` to skip SSH entirely. It also documents that widening VTRACE
  past our own seats needs `-Dcardano.bean.leios.vote.trace.seats=all` (`:22`, gate at
  `network-protocols/.../leios/demo/LeiosVoteTrace.java:285`) — which multiplies the line rate, so
  the GUI samples VTRACE and never leaves it wide open.
- **Prior art for the transport already shipped twice.** `StakingQueryCaptureMain`
  (`git show 84cc4711a:node-ops-tools/src/main/java/io/iohk/cardano/bean/node/tools/localclient/StakingQueryCaptureMain.java`)
  is an N2C client that connects to a *running* node's Unix socket and dumps raw `MsgResult` CBOR;
  the deleted `scripts/darwin2-resource-sample.sh` was a read-only SSH sampler of the three
  darwin-2 JVMs that resolved port→pid via `lsof -iTCP:LISTEN` rather than `pgrep -f` — copy that
  habit, since `pgrep -f` matches the ssh command string itself on this box
  (`lode/runbooks/leios-darwin2-operations.md:204-205`). Both now live in `bean-ops`.
- **`:node-ops-tools:voteMisses`** (referenced at `FullNodeMain.java:2095`) lives in `bean-ops`;
  `node-ops-tools` is untracked here. The vote-miss RCA already exists — link to it, do not rebuild it.
- **Do not add a ninth `bean-ops` module** (`lode/plan/cardano-bean-publication-doc-migration.md:58-60`).
  `bean-observe` goes into an existing one.

## 11. Phasing

**P0 — no node change at all.** SSH transport, N2C client over the already-pinned
`com.zw3rk.bean:network-protocols` cut (`cardano-bean.local-publication` is the *local*
artifact convention; bean-ops already consumes the immutable cut), incremental log tail, `ss`
collector on `x`, local Swing GUI. Delivers: **4, 5, 6 complete; 3a complete; 3c (reorgs,
laptop-derived); 7 partial (real IPs and byte rates from `x`, not joined to node sessions); 2
partial (inbound bytes from `x`)**. `GetSizes` at ≥ 10 s. Disk/RSS/CPU/canaries on the header.
Exit criterion: one hour on vs off, `ps -o %cpu=,rss=` of the leios JVM via `lsof`. Treat a
channel-close on `Acquire` as "mempool unavailable" (a mempool-less node NPEs today,
`NodeToClientServer.java:270`), not a transport fault.

**P1 — N1, N3, lock-free mempool gauges, then N2 `/peers`.** Delivers **1 complete** and **3b**.
`--metrics-port` may be enabled after the operator pins JFR to an absolute path and confirms
`du` is flat for a day (see §14). Decoupling `LiveMetrics` is a tidy-up, not a P1 blocker.

**P2 — one flag plus HAProxy on `x`.** Delivers **7 natively**: real inbound peer identity inside
the node, and the `x`/node join disappears rather than being solved.

**P3 — the expensive half.** N4 mux byte counters (**2 complete**, per-peer and per-mini-protocol),
N5 structured Leios snapshot, and — only if a reason appears — node-side reorg retention.

Order is deliberate: everything before P3 is either free or a getter.

## 12. Primary view

A **local Swing window** on the operator laptop. The ASCII below is the information layout, not
the rendering: bytes/s, heap, adopt, mempool, and fork state are **charts and a DAG** drawn from
the 24 h ring with `Graphics2D`. Default chart window 15 min, scrubber out to 24 h. No HTTP
server, no browser, no new Maven dependency (JDK Swing). `--dump` prints the same model as
text/JSON for tests (`java.awt.headless=true`).

Also on the first screen, from the same SSH channel: `DISK` percent, log size, disk-guard mtime
(alarm at 85 %), node RSS/CPU via `lsof -iTCP:3003` (never `pgrep -f`), `UNOBTAINABLE` /
`closure-gap` / last `🫘` boot / `committee seats:` keyed count, and `LEIOS STALE (Ns)` if the
60 s status line lapses.

```
 bean-observe ── aarch64-darwin-2.lan · leios (magic 164) · bundle 281477e7d      14:22:07 ▲2d 4h
 ────────────────────────────────────────────────────────────────────────────────────────────────
 TIP  slot 5 812 344  block 1 204 887  a91f…3c2e   +1.8s ago      MEMPOOL  412 tx  3.1/8.0 MiB
 NET  in 1.42 MiB/s ▁▂▄█▆▃▂▁▂▃  out 0.88 MiB/s ▁▁▂▃▅▄▃▂▂▁        HEAP 4.2 GiB   adopt p50 214ms
 ────────────────────────────────────────────────────────────────────────────────────────────────
 PEERS  6 out · 23 in                                    FORKS (live, depth ≤ 5)
  dir  peer               rtt  ewma   served  idle        1204887 ●━━━━━━━━━━━ us  a91f…3c2e
  out  relay1.iog:3001    11  12.4ms   1 204   0s         1204886 ┃
  out  relay4.iog:3001    28  26.9ms     880   1s         1204885 ┣━━━━━━━━━━━ 3 peers
  out  h7.stakepool:3001  74  71.2ms     412   0s                 ┃        └── 1204886 b2c1…
  in   88.99.x.x:52114     –  a→p 92ms    n/a  2s         1204884 ┃
  in   88.99.x.x:52119     –  a→p 88ms    n/a  0s                 ┗━━ 1204885 7de4… (peer h7) ✗ lost
  in   127.0.0.1:61882*    –  a→p 310ms   n/a 14s         last reorg 13:57:02  depth 2
  … 20 more inbound        * no PROXY header — identity unknown (§8)
 ────────────────────────────────────────────────────────────────────────────────────────────────
 LEIOS  ⟳61s   EB forged 12 / recv 380 │ RB ann 402 │ votes cast 66 recv 7 412 (unknown-rb 3)
        certs ready 2 │ best-tally rb 4c1a…  72.4% (sig 84 rec 11 drop 0) NOT-bean-tip
        skips  tip-not-announcer 41  no-closure 9  window-missed 2  no-seat 0   pulse-age 411ms
        vote-ledger  votable 402  voted 66 (16.4%)   misses: no-closure-timeout 9  other 2
 ────────────────────────────────────────────────────────────────────────────────────────────────
 BLOCKS  1204887 a91f 0 tx  1204886 3b77 14 tx  1204885 7de4 2 tx ✗  1204884 c019 31 tx
 ────────────────────────────────────────────────────────────────────────────────────────────────
 [p]eers [f]orks [m]empool [l]eios [b]locks   [i] inventory (on demand)   [q]uit    n2c✓ http✓ x✓
```

Notes on the mockup: `a→p` is `lastAnnounceToPullMillis` (`ConsumerRegistry.java:207`), the only
inbound latency that exists; `*` marks a peer whose identity is unrecoverable until §8 lands;
the status bar's `n2c✓ http✓ x✓` is the three channels, and a failed one must read `✗`, never go
blank. Inventory is a **button**, not a key in a TUI. Every peer/byte number is tagged `node` /
`x` / `swarm`.

## 13. Unverified — check before building

These are operator steps. This repository does not authorize live-system SSH.

1. **Whether `--metrics-port` is set on the live leios node.** The runbook never mentions it and
   the default is 0 (`NodeConfig.java:345`), so assume **off**. Read the real argv from `ps` via
   `lsof -iTCP:3003`.
2. **The supervisor's JVM args** are unverifiable from this repo (`~/bean/leios/leios-supervisor.sh`
   is not tracked here). Read the live `ps` argv for `FlightRecorderOptions`.
3. **Whether HAProxy may be installed on `x`.** `x` is shared infrastructure; §8's P2 depends on it.
4. **`TxIngestActivity.stableLabel` cardinality** under real public IPs (`:243`) — §8 check 1.
5. Whether the leios node runs with `--listen` at all, i.e. whether `RelayServer` (and therefore
   the inbound half of `ConsumerRegistry`) is live on it. Ports per the runbook are leios `:3003`,
   preview `:3001`, preprod `:3002` (`lode/runbooks/leios-darwin2-operations.md:201-202`), and
   only the leios node is up since the 13 Sep outage.
6. Whether the `bean-relays` fly swarm is currently up for magic-164. Its source is **not in this
   tree** (see §8), so this must be answered in `bean-ops`.

## 14. The biggest risk

**The tool's own polling is the unmeasured producer-touching load.** A 6 MB `tail -c` every 15 s
is 24 MB/min of disk + ssh on a box where a 20 MB tail has exceeded a 300 s ssh timeout
(runbook `:312`). An `Acquire` every 2 s takes the mempool's ingest monitor. Those rates were
hypotheses; P0 uses incremental tails and ≥ 10 s `GetSizes`, and must report JVM CPU/RSS delta
after one hour on vs off before it is left running.

**JFR is small and bounded, verify on the box.** `metricsPort > 0` still gates both
`MetricsServer` and `LiveMetrics` (`FullNodeMain.java:936-943`), and `LiveMetrics.start()`
constructs `new RecordingStream()` (`LiveMetrics.java:168`). Nothing in this tree sets
`FlightRecorderOptions`. JDK 25's `RecordingStream` nevertheless installs a `ChunkConsumer` that
deletes each finished chunk, so the on-disk footprint is about one 12 MiB chunk (default
`maxchunksize`) plus the one being rotated — not an unbounded `java.io.tmpdir` dump. Residual
risk: if the stream thread dies, removal stops. Enable `--metrics-port` only after:

1. Pinning `-XX:FlightRecorderOptions=repository=/Users/<user>/bean/leios/jfr,maxchunksize=16m`
   (`=`, **absolute** path — the JVM does not expand `~`) and adding that directory to
   `~/bean/disk-guard.sh`.
2. Reading `du -sk $TMPDIR/20*_<pid>` (or the pinned repo) hourly for a day. Expected: ≤ 24 MiB,
   flat.

Decoupling `MetricsServer` from `LiveMetrics` remains a reasonable tidy-up; it is not a P1
blocker.

The second-order risk is worth naming too: this design's value depends on the node's log
discipline holding. If a future change makes `🌿 leios status` non-periodic again — it once
printed only on committee refresh, which "repeatedly cost live debugging time"
(`LeiosProducerService.java:2554-2556`) — requirement 6 silently degrades to nothing, with no
alarm. A P0 tool should assert the line's 60 s cadence and show `LEIOS STALE (Ns)` when it lapses.
