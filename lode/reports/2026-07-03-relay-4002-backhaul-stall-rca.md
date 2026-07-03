---
type: Report
title: "Deep RCA — the fly relay :4002 backhaul stall (frozen fleet)"
date: 2026-07-03
---

# Deep RCA — the fly `bean-relays` `:4002` backhaul stall

## Symptom

After a `make relay-fly-deploy`, the whole fly relay fleet **froze ~745 blocks behind** the live
preprod tip and stayed frozen. Machines were **clustered at different heights** (`fra`+`sin`=4889640,
`nrt`+`iad`=4890663, `syd` empty `tip=-1`), all `Δ=0`, indefinitely. The producer's connection was
`ESTABLISHED` and it **reconnected repeatedly**, but data never sustained.

**This was surfaced by package B's `💓` heartbeat on its very first live run** (`Δ=0 ⚠ PARKED`) —
log-scraping never made it legible. That is the metrics work earning its keep.

## Corrected architecture (read this first)

> **The relay-swarm is NOT a one-way outbound megaphone — it is the producer's _bidirectional_ window
> into the wider network.** OUT: forged blocks → ingress machine → swarm → public peers. IN: the
> network's blocks + mempool → swarm → **available for the producer to pull** when the swarm sees
> something more current. **The producer talks to exactly ONE opaque relay endpoint (the fly anycast)
> and must NEVER learn the fleet exists** — no per-machine addressing, no fly/WireGuard coupling. The
> anycast "single-feed" (one nearest machine fed directly) is **by design**; reaching all machines +
> staying current is the **swarm's** job. Trust: the relay is crypto-free, so the **producer**
> validates whatever it pulls (the [[#52]] wrong-chain risk). Recorded in `CLAUDE.md` +
> `cloud/relay-fly/README.md`.

A tempting "fix" — have the producer join fly's WireGuard mesh and dial each machine's 6PN address —
was **rejected**: it leaks fleet topology into the producer and violates the one-opaque-endpoint
contract. The fix set is entirely relay-side + a stock producer keepalive.

## Root cause — a three-way compound failure

```
TRIGGER (infra):  fly edge-proxy deploy half-open  +  anycast → one machine
AMPLIFIER (code): the fed machine never self-recovers a stalled follow
AMPLIFIER (code): the swarm can't converge laggards to the leader
```

### 1. Trigger — the fly edge proxy (sourced)

`:4002` is a raw-TCP **anycast passthrough** (`fly.toml` `[[services]] internal_port=4002`, no
handlers) fronted by the fly **edge proxy**. Two documented properties combine:
- **Deploy-time half-open black hole:** fly staff acknowledged a race where a backend TCP close during
  a rolling restart is **not cleanly propagated (FIN/RST) to the client** — the producer is left with a
  half-open socket (locally `ESTABLISHED`, keepalives into the void, no data). Idle timeouts were
  removed in Sept 2023, so our 20 s keepalives were never the trigger — it's the deploy drain + this
  race. (fly community: "edge proxy leaves connection half-open"; "long-lived TCP dropped".)
- **Anycast routes one connection to the nearest machine only** — so the producer's single dial-in
  structurally fed just one machine; that's fine *by design*, the swarm is supposed to distribute.

### 2. Amplifier — relay never self-recovers a stalled follow (fixed: **R**)

`RelayUpstreamListener.serve()` accepted the producer dial-in, then set `socket.setSoTimeout(0)`
(**infinite** read) and parked in `RelayFollower.syncInto`. The parked `ChainSyncClient.receiveNext`
→ `MuxChannel.receive` blocks until the channel is *closed*; the channel only closes when the **Mux
ingress thread** tears down — but that thread was itself blocked in `bearer.readFully` → `socket.read`
with the infinite timeout. So a silently-dead backhaul blocked the ingress read **forever** → the
channel never closed → the follow never unblocked → the mux was **never removed from `activeMuxes`**
(the `finally` was unreachable). The `KeepAlive` prober *did* detect the stall (`probe()` throws after
the deadline) but `KeepAliveRunner.runPeriodic` merely returned — nothing closed the mux. Result: a
permanent freeze + a per-stall leak (serve thread, ingress thread, tx thread, mux, socket/fd,
`activeMuxes` entry) that accumulated across every fly-proxy re-dial. Topology-i means the relay can't
re-dial — it must wait for the producer.

### 3. Amplifier — swarm can't converge laggards (fix in progress: **S**)

`N2nFollowEngine` is **extend-only**: on `IntersectNotFound` for a non-empty shared window it does
`return 0` (SKIP) — the #33 anti-cascade fix, correct against *wipes*. But it gives a follower that
drifted **below** every sibling's (shallow, forward-only, ~28-block) retained window **no way to catch
up**. The observed leader/laggard gap was **1023 blocks** ≫ retained depth → every checkpoint missed →
permanent skip → clustered freeze. Deep-backfill re-anchor is disabled for swarm followers. There is
no "jump forward to a higher sibling tip."

## The fixes (all relay-side; producer stays a dumb single-endpoint client)

| Fix | What | Status |
|---|---|---|
| **R** (#90) | bounded 135 s follow read-timeout + keepalive-closes-mux + **sub-1s app-keepalive** (1 s deadline/interval; nearest relay RTT <100 ms) | ✅ **on master `6ab6787f9`, deployed, LIVE-VALIDATED** |
| **S** (#91) | swarm follower **strictly behind** a sibling (`found.tip().blockNo() > our tip().blockNo()`) re-anchors at the sibling's tip + rolls forward, **keeping its tail**; gated so it can't re-open #33/#52 | 🔄 building |
| Producer keepalive (#92) | tighten **generic** OS TCP keepalive + shorten the read backstop → faster reconnect to the SAME one endpoint; zero topology knowledge | ⏳ queued |
| Two-way flow (#93) | relay ingests network blocks/mempool + producer pulls the freshest — the bidirectional build | ⏳ design |

### R — live validation

Redeploying re-triggers the exact fly-proxy half-open that caused the freeze. **Before R:** frozen
~745 behind, clustered 1023 apart, permanent. **After R (same deploy path):** the fleet was back **at
the live tip** (~4891726) within ~1–2 min, all machines within **2 blocks**, and 3/5 actively
advancing (`Δ=73`). The permanent freeze is gone — the relay self-heals. (The residual — 2 machines
momentarily 2 behind — is the mild drift case that **S** closes.)

## Diagnostic gotchas (cost ~1 h; recorded so they don't recur)

- The relay image (`eclipse-temurin:25-jre`, **Ubuntu/glibc, NOT musl**) has **no `ss`/`ip`/`jcmd`**.
  An early `ss` check returned empty (command-not-found, suppressed) and was misread as "no
  connection" → a phantom "no IPv4 egress / IPv6 / musl" hunt. fly egress works over **both** families
  (proved with `RelayProbeMain` by hostname + IPv4 + IPv6 literal). Diagnose relay connectivity with B's
  heartbeat / `RelayProbeMain` / `/proc/net/tcp*` — never `ss`.
- `fly ssh console -C` runs via **execve** (no shell) — wrap pipes/globs/redirects in `sh -c '…'`.
- Virtual threads do **not** appear in a `kill -3`/SIGQUIT dump.

## References

- fly: [private networking](https://fly.io/docs/networking/private-networking/),
  [architecture/anycast](https://fly.io/docs/reference/architecture/),
  [edge-proxy half-open](https://community.fly.io/t/edge-proxy-leaves-connection-half-open/24617),
  [idle timeouts removed](https://community.fly.io/t/tcp-idle-timeouts-restrictions-have-been-removed/15160).
- code: `RelayUpstreamListener`, `RelayUpstreamClient`, `N2nFollowEngine`, `RelaySwarm`,
  `WindowedChainReader`, `RelayHeartbeat` (B).
- prior: `lode/reports/2026-06-30-relay-swarm-window-wipe-rca.md`,
  `lode/reports/2026-07-02-relay-swarm-wedge-fix-attempt.md`, `lode/plan/relay-metrics-tracking.md`.
