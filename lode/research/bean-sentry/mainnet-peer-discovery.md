---
type: Research
title: "Sentry mainnet peer discovery — seed expansion + IPv6 egress on fly"
---

# Sentry mainnet peer discovery (seed expansion + IPv6 egress)

- **Status:** **RESOLVED** (2026-06-24). Mainnet coverage went from `1-2/10` in three regions to
  `10/10` fleet-wide. Fix shipped + deployed + verified live.
- **Subject:** several fly sentries (`syd`, `ams`, `bom`) were stuck at `mainnet:1-2/10(pool=3)` while
  `preview`/`preprod` were `10/10` everywhere and mainnet reached `pool=42` on `jnb`/`ord`.
- **Scope:** `sentry-agent/.../SentryAgent.java` (`expandSeeds`), `cloud/sentry-fly/fly.toml`
  (`SENTRY_MAINNET_PEERS`, `SENTRY_ADVERTISE_*`). Commit `b3bfe2b7`.

## Symptom & first cut

`mainnet:N/10(pool=M)` in the heartbeat reads: `N` connected of target 10, `M` discovered candidates
(incl. seeds). `SentryAgent`'s own note: **`pool>peers` ⇒ discovered peers failing to connect;
`pool==seeds` ⇒ PeerSharing yielded nothing.** The thin regions sat at `pool=3` (= the 3 mainnet
seeds), i.e. **mainnet PeerSharing returned nothing** there — yet preview/preprod pools expanded fine,
so it was mainnet-specific, not a general discovery failure.

## Root cause — one IP per seed name, then total dependence on PeerSharing

`SENTRY_MAINNET_PEERS` is the 3 IOG/CF/Emurgo backbone **DNS names**. The agent built one
`PeerAddress(name, port)` per name, so the pool started at **3** and relied entirely on PeerSharing to
grow. But **mainnet backbones share peers unreliably / region-dependently** (they are bootstrap
relays, not discovery roots; mainnet operators commonly run PeerSharing restricted), so whichever
region's reachable backbones didn't share was stranded at 3 — while preview/preprod test relays share
freely (why only mainnet was affected).

Crucially, **the peers were already in DNS, unused**: resolving the 3 names on a sensor (`getent
ahosts`) returns **~29 distinct relay IPs** (iog 8, CF 11, Emurgo 10 for IPv4) — plus AAAA (below).

## Fix — expand each seed to ALL its resolved addresses

`SentryAgent.expandSeeds(seeds)` resolves each seed via `InetAddress.getAllByName` (deduped, port
preserved; an IP literal → itself; an unresolvable seed kept verbatim so a configured seed is never
dropped) **before** seeding the `PeerPool` and the `PeerSelectionOutbound`. Every sensor now starts
with ~29+ mainnet candidates and connects target/10 regardless of PeerSharing; PeerSharing then adds
more on top. Injectable `HostResolver` + tests (`SentryAgentSeedExpansionTest`: multi-A expand, dedup,
IP-literal, resolve-failure fallback).

**Verified:** post-deploy all 12 at `mainnet:10/10` (`syd`/`ams` `pool=58`, `bom` `pool=48`, growing
to ~79 as PeerSharing piles on). Heap fix unaffected (RSS ~100–109, heap `/61`, no OOM).

## IPv6 / AAAA — KEEP both families (do NOT filter v6)

`getAllByName` returns **A and AAAA**, and the backbones publish AAAA (iog 8×, CF 11×; Emurgo is
v4-only), so ~19 IPv6 backbone relays enter the pool. This is **correct and wanted**, despite a
misleading interface view:

- The fly NIC shows only the **`fdaa::/8` ULA (6PN private mesh)** — no global v6 on-interface. An
  interface-only "do we have global v6?" heuristic would conclude *no v6 egress* and **wrongly drop
  the AAAA candidates**.
- But fly **does** route outbound IPv6 — via the fleet's **shared anycast egress**
  (`SENTRY_ADVERTISE_V6 = 2a09:8280:1::12f:d029:0`, paired with v4 `137.66.56.242`; these are the
  inbound-advertised anycast addresses, terminated at fly's edge, not per-machine NIC addresses).
- **Proven** by a direct connect probe from a sensor (2026-06-24): both v6 backbones answered —
  `[2406:ef80:1:7f35::1]:3001` 393 ms, `[2a05:d014:4be:ff00:…]:3001` 150 ms — alongside the v4
  backbones (~150 ms). So the AAAA peers are genuinely dialable: more diversity + dual-stack
  resilience. **Lesson: test egress, don't infer it from interface addresses** (fly's egress v6 is
  invisible on the NIC).

## Tooling — diagnosing a JRE-only fly sensor

The image is `eclipse-temurin:25-jre` (no `jcmd`/`jstack`/`javac`; no `curl`/`wget`). What worked:

- **flyctl** is not on PATH locally → `nix run nixpkgs#flyctl` (or the `.#sentry-fly` dev shell).
- **`fly logs -a bean-sentry-preview --no-tail`** is reliable; its buffer is large and spans
  pre-deploy, so filter by timestamp when reading post-deploy state.
- **`fly ssh console -C "<simple single command>"`** works; heavily nested-quoted payloads come back
  empty (use one command per call, or pipe a script to an interactive session).
- **Live NMT / heap histogram without a restart** (a redeploy *resets* the warmed/leaked state):
  fetch a static `jattach-linux-x64` locally, `fly ssh sftp put jattach /data/jattach`, then
  `fly ssh console -C "/data/jattach \$(pgrep -n java) jcmd 'VM.native_memory summary'"` (and
  `GC.class_histogram`). `/data` is ephemeral (wiped on restart).
- **Outbound connectivity probe**: there's no `javac` on the JRE, so compile a tiny `Socket.connect`
  probe **off-box** (`javac --release 21`), `sftp put Probe.class /data/`, `java -cp /data Probe`.

See also [memory-oom-rca.md](memory-oom-rca.md) (the microVM memory RCA, same investigation).
