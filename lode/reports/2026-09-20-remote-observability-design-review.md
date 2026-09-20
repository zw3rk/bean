---
type: REPORT
title: "Adversarial review — lode/plan/remote-node-observability.md"
---

# Review: remote node observability design (2026-09-20)

- **Reviewed:** `lode/plan/remote-node-observability.md` (778 lines, status Proposed).
- **Method:** every `file:line` the design relies on for its eight load-bearing claims was opened
  and read at the cited line. Line numbers below are the ones I saw, not the ones the design
  cites, where they differ. The JFR claim was checked against the JDK 25 sources the project
  builds with (`/nix/store/…-temurin-bin-25.0.0/lib/src.zip`, per `flake.nix:26`).
- **Not done:** nothing was implemented, and the design file was not edited.

## Verdict

**Build with changes.** P0 (SSH transport, published N2C client, bounded log tail, `ss` on `x`)
rests on claims that verified cleanly and needs no node change; it should go ahead. The single
most important change: **§14 names the wrong biggest risk.** The JFR repository that
`LiveMetrics` opens is *not* unbounded — the JDK's `RecordingStream` deletes each chunk as soon as
the consumer finishes it, so the on-disk footprint is about one 12 MiB chunk — while the real
producer-touching load in this design (a 6 MB `tail -c` every 15 s and a full-mempool
`Acquire` every 2 s on the mempool's `synchronized` monitor) is neither bounded nor measured.
The P1 decision ("may `--metrics-port` be enabled on darwin-2") should be re-taken on the
corrected facts, and the poll rates must be measured on the box before P0 is left running.

## The eight claims

| # | Claim | Result | What I inspected |
|---|---|---|---|
| 1 | Transport: N2C runs unconditionally on a 0600 socket; `/metrics` loopback-only; no new listener | **VERIFIED** | `FullNodeMain.java:570-574` (default `<dbDir>/node.socket`), `:889-890` (ctor, no flag), `:915` (`localClient.start()`), `:936-943` (metrics gate), `:953-960` (off-box warning); `NodeToClientServer.java:61-69` (ids 0/6/7/9/5), `:76` (`MAX_CONNECTIONS = 64`), `:84` (10 s watchdog), `:131-134` (bind), `:142-166` (0600, fail-closed); `NodeConfig.java:345, :513, :515-516`; `MetricsServer.java:90-92` (loopback default), `:94` (`/metrics`). |
| 2 | A complete, publishable N2C client exists | **VERIFIED** | `NodeToClientSession.java:112` `connect(Path,long)`, `:322` `query`, `:380` `monitor()`, `:386` `chainSync()`, `:478` `MempoolSize`, `:488` `acquire`, `:499` `size`, `:506` `nextTransaction`; `network-protocols/build.gradle.kts:3` `cardano-bean.local-publication`; `NodeToClientHandshake.java:49/:52` (16..23). Caveat in F5: "publishable" means the *local* artifact repository. |
| 3 | LocalTxMonitor is complete (`GetSizes`/`NextTx`) | **VERIFIED** | `LocalTxMonitorServer.java:59-95` (Acquire/NextTx/HasTx/GetSizes/Release/Done); `MempoolTxMonitor.java:54-83`; wired at `NodeToClientServer.java:266-271`. Cost caveat in F2; bodies-on-the-wire caveat in F8. |
| 4 | Ingress bytes are a method-local logged at teardown; egress has no counter | **VERIFIED** | `Mux.java:81` (N2C allowlist), `:436` (ingress thread), `:446-447` (locals), `:486-487` (accumulate), `:517-531` (teardown WARNING, `quietTermination` gate); egress `:627` `writeSdu`, `:640` `writeChunksAtomic`, no counter through `:740`; `StreamBearer.java:115-123`; `MuxChannel.java:128-129` (`AtomicLong sent/received` — messages), `:191`, `:432`, package-private `describe :204-218`. |
| 5 | `RttTracker` has no enumeration; `ConsumerRegistry.snapshot()` is the only both-direction table | **VERIFIED** | `RttTracker.java:51, :54, :57, :60, :82, :94, :100` (also `forget :106`, unmentioned); `ConsumerRegistry.java:36-40, :58, :185, :198-208`; `DiffusionWiring.java:57, :71-84`; `KeepAliveRtt.java:42-44`; `git grep` — zero `Direction.INBOUND` / `PeerSelectionRuntime` refs in `node-app/src/main`; `KeepAliveServer` has no `RttTracker` reference (echo only; its responder is at `RelayServer.java:1015-1019`, not `:1000-1004`). |
| 6 | Live fork graph buildable today; historical forks unrecoverable | **VERIFIED** (one wording nit) | `CandidateRegistry.java:130, :141`; `CandidateFragment.java:315`; `MultiPeerFollower.java:300, :1626` (package-private); `ChainDb.java:642, :664, :1140-1141, :1291-1293, :1313, :1387, :1398, :1646`; `VolatileFragment.java:215`; `ChainDbReorgExecutor.java:210-219`; `ReorgCoordinator.java:150-157`. Nit: `ExecReport` is *consumed* (`MultiPeerFollower.java:4630-4637`, `:4876-4878` branch on `outcome()`); only its depth/suffix fields go unretained. |
| 7 | `ProxyProtocolHeader` exists; `RelayServer:875` rewrites the label; `FullNodeMain:896` uses the 9-arg ctor hardwiring `false`; one flag fixes req 7 | **PARTLY** | Verified: `ProxyProtocolHeader.java:58-77` (sealed), `:87` `V1_MAX_LEN=108`, `:92` `PEEK_BYTES=12`, `:113` `V2_MAX_LEN=1024`, `:151-171` (Absent pushback), `:201-207` (deadline); `RelayServer.java:867` (guard), `:875` (rewrite), `:878-887` (reject), `:1035` (proxied `peer` reaches `TxSubmission2Server`/ingest labels); 9-arg ctor `:497-519` with `false` at **`:518`** (design says `:515`); 10-arg `:531-542`; `FullNodeMain.java:896-913` = 9 args; no `proxy` string in `NodeConfig`. **Wrong:** "in the mux drop log" — `RelayServer.java:904` `mux.peerLabel("in " + socket.getRemoteSocketAddress())` keeps `127.0.0.1`. See F3. |
| 8 | Enabling metrics starts an *unbounded* JFR disk repository | **PARTLY — mechanics right, conclusion wrong** | Verified: `FullNodeMain.java:936-943` gates both; `LiveMetrics.java:168` `new RecordingStream()`, `:169-171` enables three events only; `git grep` finds no `FlightRecorderOptions` / `jdk.jfr.repository` / `maxchunksize` in main sources or scripts; dist launcher `scripts/stage-local-node-distribution.sh:267-270` passes none; the only `maxsize=512m` is the dev-only `-PbeanJfr` task (`node-app/build.gradle.kts:263-275`). **Overturned:** JDK 25 `RecordingStream.java:64-78` `ChunkConsumer` → `PlatformRecording.removeBefore` (`PlatformRecording.java:879-891`) → `removed()` `:612-618` → `RepositoryChunk.release()` → `Files.delete` (`RepositoryChunk.java:94-136`), fired at every chunk boundary (`EventDirectoryStream.java:216`). Default chunk 12 MiB (`Options.java:53`). Events are `@StackTrace(false)` (`BlockEvents.java:45/67/83`). See F1. |

Score: **6 verified, 2 partly, 0 wrong, 0 unverifiable.** The design's map of the node (§2) is
accurate and can be trusted; its two *judgements* built on that map (§8's payoff, §14's risk
ranking) are where the errors are.

## Findings, by severity

### F1 — MEDIUM — §14's "biggest risk" is built on a wrong premise (the most serious defect)

**Claim:** "Nothing … configures that repository's … max size or max age. It therefore defaults
to `java.io.tmpdir`, unbounded."

**Evidence:** the *configuration* half is true (no `FlightRecorderOptions` anywhere; the launcher
passes none). The *conclusion* is false. JDK 25's `RecordingStream` installs a `ChunkConsumer`
(`jdk.jfr/jdk/jfr/consumer/RecordingStream.java:64-78`) that calls
`PlatformRecording.removeBefore(chunkEnd)` each time the directory stream finishes a chunk
(`EventDirectoryStream.java:216`); `removeBefore` (`PlatformRecording.java:879-891`) releases the
chunk, and `RepositoryChunk.release()` deletes the file at refcount 0
(`RepositoryChunk.java:94-136`). The repository therefore holds roughly one live chunk (default
`maxchunksize` 12 MiB, `Options.java:53`) plus the one being rotated. `LiveMetrics` enables only
three `@StackTrace(false)` events (`LiveMetrics.java:169-171`, `BlockEvents.java:45/67/83`), so the
byte rate is a few hundred bytes per block; a chunk takes a very long time to fill and stays under
12 MiB regardless. The residual, real risk is narrow: if the stream thread dies or stalls, removal
stops and growth is bounded only by the tmp volume (which on macOS is the root volume).

**Consequence:** §14 steers P1 towards either a node code change (mitigation 2, decoupling
`MetricsServer` from `LiveMetrics`) or not enabling `/metrics` at all — for a problem measured in
tens of MiB.

**Fix:**
1. Rewrite §14 as "small and bounded, verify on the box": enable `--metrics-port`, then read
   `du -sk $TMPDIR/20*_<pid>` hourly for a day. Expected: ≤ 24 MiB, flat.
2. Keep mitigation 1 but correct it: the JDK 25 syntax is
   `-XX:FlightRecorderOptions=repository=/Users/<user>/bean/leios/jfr,maxchunksize=16m`
   (`=`, and an absolute path — the JVM does not expand `~`). Add the directory to
   `~/bean/disk-guard.sh`'s sweep as the design says.
3. Drop mitigation 2 as a P1 *blocker*; it remains a reasonable tidy-up.
4. Add to §13: *the supervisor's JVM args are unverifiable from this repo* —
   `~/bean/leios/leios-supervisor.sh` is not tracked here (`git ls-files` finds no supervisor,
   `bean-boot.sh` or `disk-guard.sh`); read the live `ps` argv.

### F2 — MEDIUM — the tool's own polling is the unmeasured producer-touching load

Two of §5's rates touch the producer on every tick, and the design offers no measurement for
either (the project's rule is instrument first).

**(a) `tail -c 6000000` every 15 s.** That is 24 MB/min of disk read plus ssh encryption, on a box
where the runbook records that "under load a 20 MB tail can exceed a 300 s ssh timeout"
(`lode/runbooks/leios-darwin2-operations.md:312`). The log has grown to >5 GB in roughly six days
(`:305`), i.e. about 150 KB per 15 s, so each tick re-reads ~40× the new data. The 6 MB figure was
chosen for a *one-shot* forensic pull, not a poller.

*Fix:* incremental offset reads. BSD `tail` (macOS) supports `tail -c +N`; keep the last byte
offset, `stat -f %z` the file each tick, treat a shrink as rotation/truncation and reset, cap a
single read at ~2 MB. Same information, ~40× less I/O, and no re-parsing of the same 6 MB.

**(b) N2C `Acquire` every 2 s to serve `GetSizes`.** `GetSizes` requires an acquired snapshot
(`LocalTxMonitorServer.java:81-86`), and `Acquire` calls `MempoolTxMonitor.snapshot()`
(`:54-83`), which calls `Mempool.snapshot()` — **`synchronized`** (`Mempool.java:3959`). That is
the monitor ingest holds through per-tx Ed25519 / phase-2 validation; the `forgeSnapshot()`
javadoc directly beneath (`:3964-3972`) explains this is exactly the lock the forge was moved off
because "a ~50 tx/s flood froze the forge". After the lock, the handler wraps *every* tx body in
`GenTx` CBOR (`:57-67`), so each Acquire allocates up to the mempool's byte capacity (8 MiB in the
mockup) — every 2 s, on a producer that was itself the 600 tx/s flood source.

*Fix:* size polling should not go through `Acquire` at all. Cheapest: a lock-free
`bean_mempool_txs` gauge from `Mempool.servedView()` (`:4127`, lock-free) or `sizeLockFree()`
(`:4110`) on the existing `/metrics` — a two-line addition with no cardinality issue; note that
`byteSize()` (`:4141`) is `synchronized`, so a bytes gauge needs a volatile mirror or
`servedView()` arithmetic. If N2C must be used, poll at ≥ 10 s and reserve `Acquire` for the
operator-initiated inventory, as §5 already does for `NextTx`.

**(c) Exit criterion missing.** Add to P0: run for one hour against darwin-2 and report the node
JVM's CPU and RSS delta (`ps -o %cpu=,rss= -p <pid>`) with the tool on vs off. The design's rates
are hypotheses until then.

### F3 — MEDIUM — §8 overclaims what `--expect-proxy-header` delivers, and understates the change

**Verified good news first:** enabling the flag is *not* a silent break for existing un-proxied
peers. `ProxyProtocolHeader.parse` peeks 12 bytes and, with no signature, pushes them back and
returns `Absent` (`ProxyProtocolHeader.java:151-171`); `RelayServer.java:867-877` then keeps the
socket address. The only behavioural change for an un-proxied peer is cosmetic: a peer that sends
fewer than 12 bytes and then stalls is now logged as "malformed PROXY protocol header" (`:878-885`)
rather than as a handshake timeout — misleading text, not a regression. The `TxIngestActivity`
labels *do* receive the proxied identity (`peer` is passed at `:1035`).

**Overclaims:**
- "every inbound peer gains its real IP … in the mux drop log" — false. `RelayServer.java:904`
  sets `mux.peerLabel("in " + socket.getRemoteSocketAddress())`, so the teardown line at
  `Mux.java:521-531` still says `in /127.0.0.1:<port>`. One-line fix in the node if wanted, but
  say so.
- The per-IP eclipse cap stays keyed on the socket address (`:833-837`, deliberately). §8 mentions
  this, but the summary "Requirement 7 stops being a join problem" reads as if the per-IP defence
  is restored too. It is not: with every peer still arriving as loopback the cap stays waived
  (`:1183-1191`). State it plainly.
- "The reverse-SSH topology is unchanged." HAProxy must own `x:3001`, so the `ssh -R` on darwin-2
  must move to a loopback port on `x` and be restarted (a brief inbound outage), and `GatewayPorts`
  on `x` becomes unnecessary. Small, but it is a change to the live tunnel command that the
  supervisor owns.

**Citation drift** (substance right, numbers off by 1–15): 9-arg ctor is `:497-519` with `false`
at `:518`; the guard is `:867`; the catch is `:878-887`; the KeepAlive responder is `:1015-1019`;
the 10-arg ctor is `:531-542`.

### F4 — LOW — §2.7 "no getters" is false

`LeiosProducerService.java:2695-2720` has six public getters (`rbAnnouncementsObserved`,
`voteSkipTipNotAnnouncer`, `voteSkipNoClosure`, `voteSkipWindowMissed`, `voteSkipNoLocalSeat`,
`voteSkipExpiredBacklog`) on a `public final class` (`:117`), plus committee accessors at
`:1970-1995`. Roughly half of the "skips" row of the mockup is already structured. N5 is smaller
than stated and should start from these rather than re-extract them.

### F5 — LOW — "publishable" and "pin the negotiated version" need tightening

- `cardano-bean.local-publication` (`network-protocols/build.gradle.kts:3`) is the *local*
  artifact-repository convention; `CLAUDE.md` allows exact immutable coordinates only after their
  separate acceptance. P0's "bean-ops consumes it as a Maven artifact" is gated on that publication
  path — name the gate in §11.
- "refuses to run against a different negotiated N2C version" pins the wrong key. The N2C version
  (16..23, `NodeToClientHandshake.java:49/:52`) does not encode bean's build; the runbook's
  "same bean jars" constraint (`:36-49`) is about era CBOR decoders. Pin on the artifact version
  string and surface it in the header line (the mockup's `bundle 281477e7d` is the right idea).

### F6 — LOW — transport mechanics the mockup will trip over on day one

- `ssh -L /tmp/bn/l.sock:…` fails on the second run with `bind: Address already in use` unless the
  client config has `StreamLocalBindUnlink yes` (or the tool unlinks first). With
  `ExitOnForwardFailure yes` that is a hard exit — correct, but it needs the one-liner.
- The *remote* side of a stream-local forward must be an absolute path; sshd does not expand `~`.
  `/Users/<user>/bean/leios/db/leios/node.socket` is ~50 bytes, safely inside the ~104-byte limit
  the runbook records at `:339` (the design cites `:341`).
- The node deletes and re-binds the socket on every start (`NodeToClientServer.java:131-133`), so
  after each supervisor respin the tool must reconnect and re-handshake, not just retry reads. The
  `DISCONNECTED` rule in §4 covers the display; the reconnect loop should be stated.

### F7 — LOW — §2.5 "returned and discarded" is imprecise

`MultiPeerFollower.java:4630-4637` and `:4876-4878` read `report.outcome()` and branch on it. The
report is consumed; its depth/suffix/bytes fields are the part that goes unretained. The
conclusion (no reorg retention exists) is right.

### F8 — LOW — "never bodies" must be a transport/storage rule, not a display rule

`NextTx` replies with the full era-wrapped `GenTx` (`LocalTxMonitorServer.java:70-74`,
`MempoolTxMonitor.java:60-67`), so tx bodies of a block producer's mempool do cross the tunnel on
every inventory walk. §9 should say: the tool hashes and discards each body in memory, the ring
never stores bodies, and the inventory view is ids + sizes only. (Also: `MempoolTxMonitor.TRACE`
emits a WARNING per read when enabled — do not turn it on for this tool.)

### F9 — LOW — §10 working-tree claims

`sentry-*/` and `node-ops-*/` are untracked residue as stated (`git ls-files` empty, dirs present);
`bean-index` and `kalxas-*/` do not exist in the working tree at all. Cosmetic; the "read via
`git show 84cc4711a:<path>`" instruction is correct — both `84cc4711a` and `ee45c36b1` exist, and
ADR-0038, ADR-0040 and `bean-index/.../OgmiosRpc.java` are present at `84cc4711a`.

### F10 — INFO — null-mempool edge

`new MempoolTxMonitor(mempool)` (`NodeToClientServer.java:270`) has no null guard while
`FullNodeMain.java:896` treats `mempool` as nullable. A mempool-less node would NPE on `Acquire`.
Not the leios producer's configuration; relevant only to the P0 fallback logic (treat a channel
closed on `Acquire` as "mempool unavailable", not as a transport fault).

## What the design gets right

- **The map is accurate.** Claims 1–6 verified at the cited lines, most within one or two lines.
  §2 can be used as-is by whoever builds this; it saves the next reader the survey.
- **Right shape for a producer.** No new listener, SSH keys as the only auth, pull not push,
  zero bytes written on darwin-2, never rotating `node.log`, marginal rates not cumulative
  counters, `ExitOnForwardFailure` and a loud `DISCONNECTED`. Each of these matches a recorded
  incident in the runbook.
- **The `x`-side `ss -tin` collector** is the best idea in the document: real inbound identity,
  kernel RTT and byte counts with zero producer risk. It should be the first thing built.
- **Laptop-derived reorg ring.** Verified sound: the N2C LocalChainSync server delegates to the
  shared `ChainSyncResponder` (`LocalChainSyncServer.java:45-49`), which emits `RollBackward`
  (`ChainSyncResponder.java:192/203/222/243`); it is offered whenever a reader exists
  (`NodeToClientServer.java:272`, `FullNodeMain.java:890`).
- **ADR-22 cardinality rule** correctly read (`MetricsServer.java:205-210`) and correctly routed
  around (JSON for per-peer detail, aggregates in Prometheus).
- **N4's `LongAdder`-not-`AtomicLong` reasoning**, the refusal to implement it as a per-SDU JFR
  event, and deferring N4/N5 to P3 are all proportionate.
- **The frozen-stale lesson** (absolute lag against a reference tip, never per-machine progress)
  is the right invariant for the swarm panel.
- **Awareness of the repo gates** — `scripts/check-config-key-docs.sh` (header verified),
  `make boundary-check` (`Makefile:73-78`), "no ninth bean-ops module"
  (`cardano-bean-publication-doc-migration.md:58-59`) — all exist as described.
- **§13 is honest** and the phasing lets P0 ship with no node change.

## What it missed — things a block-producer operator would want on the first screen

1. **Disk headroom.** The box was killed by a full disk (`runbook:214-217`) and the design cites
   that incident three times, yet the TUI never *reads* disk. One `df -k /` and
   `stat -f %z ~/bean/leios/node.log` per minute over the same ControlMaster; header shows
   `DISK 61% · log 5.2 GB · guard 4m ago`; alarm at 85 %. Also the disk-guard's last tick
   (`~/bean/disk-guard-loop.log` mtime).
2. **Node process RSS / CPU** on a 16 GB box: `ps -o rss=,%cpu= -p <pid>`, pid via
   `lsof -iTCP:3003 -sTCP:LISTEN` (the runbook's own habit, `:205-206`). `bean_heap_used_bytes`
   exists only once `/metrics` is on.
3. **A forge panel.** Scheduled vs forged slots, next leader slot (`--leadership-ical` exists,
   `NodeConfig.java:519`), adopt/orphan outcome per forge (`forge-diffusion.csv`), and **KES period
   / opcert expiry countdown**. For a producer this is panel one; it is absent from the
   requirement list.
4. **Health canaries the runbook already names:** `UNOBTAINABLE` and `closure-gap` counts
   ("both MUST be 0", `runbook:314`), the last `🫘` boot banner (respin count), and the
   `LEIOS STALE` cadence check §14 proposes. All fall out of the incremental tail from F2 for free.
5. **On-chain registration state.** Project memory records that pool re-registrations silently
   dropped Leios keys and produced 0 votes/0 forges with perfectly healthy diffusion. A
   `seats n/10 · keyed n/10` line (from the `committee seats:` log line the design already knows
   about) or a link to `pool-registration-guard.sh`'s last report would have caught that.
6. **Clock offset** on darwin-2 (`sntp -d time.apple.com`, or the node's own slot-vs-wallclock
   drift): slot timing is the one input a producer cannot recover from.
7. **A measured cost for the tool itself** (F2c) as a P0 exit criterion.

## Bottom line for the decision

P0 is safe and worth building now; start with the `x`-side collector and the incremental tail.
Before P1, re-decide `--metrics-port` on the corrected JFR facts (F1) and land the two lock-free
mempool gauges (F2b) instead of polling `Acquire`. P2 is sound but should carry F3's three
corrections. P3 stands as written.
