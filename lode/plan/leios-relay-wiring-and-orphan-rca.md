---
type: Plan
title: "Leios relay wiring + the 100%-orphan RCA — push path for the NAT'd magic-164 producer"
date: 2026-07-04
---

# Leios relay wiring + the 100%-orphan RCA

Two things: (1) an evidence-backed **RCA of why 100% of leios forges orphan** on the magic-164
"Musashi Dojo" testnet, which **corrects** the "no relay ⇒ 0 propagation ⇒ orphan" hypothesis; and
(2) a **zero-code, deployable package** to wire up a producer-dial-in Leios relay — mirroring the
preview/preprod `--relay` topology — for its real benefits (PeerSharing tip-currency + diffusion),
with an **honest verdict** that it is an *enhancement*, not the orphan fix.

**Landing state:** design/ops pass only. No production code changes are needed on either side (see
§3). No `ops/` or `cloud/` files were edited by this pass — every change below is a ready-to-apply
snippet the owner runs (owner-gated).

---

## 0. TL;DR

- **100% orphaned is real** (`forge-adoption-decided-leios.csv`: every recent forged block's
  `canonical_hash ≠ our_hash`).
- **It is NOT a propagation gap.** bean's forged RBs *do* reach the network: peers dial in on `:3003`
  over a WireGuard tunnel and BlockFetch them (`n_pulls` up to 866 on some blocks). Those pulled
  blocks **still orphan.**
- **Root cause = forge-on-stale-tip.** Across **194 forges the tip gap has median 52 slots, p90 593,
  max 2552**; only **3/194** forged on a current tip (gap ≤ 2), **174/194** on a tip > 10 slots
  stale. bean forges on a stale/forked parent, then immediately reorgs onto the network's heavier
  chain and orphans its own block (**168 orphans by reorg**, depths 1–17, mostly 3–9).
- **The relay is an enhancement, not the fix.** A producer-dial-in Leios relay adds (a) PeerSharing
  discovery of magic-164 peers and (b) faster fan-out diffusion. Neither closes the **tip-currency**
  gap that actually causes the orphans — that is a *follow-side* problem (#110 multi-peer follow /
  #124 stall watchdog), not a diffusion problem.
- **Wiring the relay needs ZERO new Java.** The light `--relay-mode` (`RelayMain`/`RelayService`)
  already supports a custom `magic=164`, `upstream-listen` producer dial-in, `pool-cold-vkey` auth,
  `swarm`, `bootstrap` (PeerSharing), and **Dijkstra-aware** header/block decode. The producer side
  (`FullNodeMain.startRelayClients`) is magic-agnostic and already invoked on the leios path. It is
  **config + creds + producer flags only.**

---

## 1. RCA — why every leios forge orphans (evidence, 2026-07-04)

### 1.1 Propagation is NOT the bottleneck

The initial hypothesis was: the leios producer has no `--relay` push path (unlike preview/preprod), so
its forged RBs never leave the box. **The live evidence refutes this.**

- **The producer IS reachable and IS pulled.** darwin-2 runs two WireGuard tunnels (`wg0`, `relay`;
  `wireguard-go`). External peers reach the leios `:3003` listener through the `relay` tunnel and
  appear as `inbound:/10.2.0.1:*`. `node.log` shows a steady stream of
  `🤝 [diffuse] inbound:/10.2.0.1:… handshake OK (v14) — serving our chain` and
  `📤 [diffuse] inbound:/10.2.0.1:… is pulling our chain — N block(s) served`.
- `forge-diffusion-leios.csv` records real pulls of forged blocks, e.g. block 132851 (slot 3152047):
  `n_pulls=712, ready_consumers=3`; block 132845: `n_pulls=866`; block 132771: `n_pulls=122`.
- **Those pulled blocks are STILL orphaned** (`forge-adoption-decided-leios.csv` verdict `ORPHANED`
  for all of 132771, 132845, 132851, …).

So blocks that propagate widely still lose. Propagation is not the cause.

### 1.2 Root cause — forge-on-stale-tip → self-reorg → orphan

Worked example, block **132851** (`node.log`):

```
⚒️  forge pool=fb873aec slot=3152047 (tip slot 3152004, gap 43 slots) …
⚒️  forged block 132851 at slot 3152047 …, hash a1c89266…
📤 [diffuse] inbound:/10.2.0.1:… is pulling our chain — 265 block(s) served, latest at slot 3152047
[reorg] rollback depth=43 (tip slot 3152047 → ancestor slot 3152004), +1 new block(s)
⤳  reorg: adopted network block 132851 at slot 3152066 off our forked tip (#170)
📥 [adoption] our block 132851 slot 3152047 a1c89266… ORPHANED (reorg depth 5)
```

bean forged 132851 on a parent that was **43 slots stale**. The network's block at that same height
arrived at slot **3152066** on a heavier chain that diverged ~5 blocks back. bean adopts the network
chain (correct fork choice) and **orphans its own** block. The pulls were irrelevant — bean's block
was on a losing fork the moment it was forged.

### 1.3 This is systemic, not a one-off

Aggregated over `node.log`:

| Metric | Value |
|---|---|
| Forges sampled (`gap N slots`) | 194 |
| Tip-gap median / p90 / max (slots) | **52 / 593 / 2552** |
| Forges on a current tip (gap ≤ 2) | **3 / 194 (1.5%)** |
| Forges on a stale tip (gap > 10) | **174 / 194 (90%)** |
| `[reorg] rollback` events | 170 |
| Orphans attributed to reorg (`ORPHANED (reorg depth …)`) | **168** |
| Reorg-depth distribution | depth 5 (40), 3 (39), 7 (31), 1 (25), 9 (17), 11 (6), 13/15/17 (few) |

The follow is chronically behind/forked (some `tip … behind wall-clock 122605s` samples show a
stalled/forked follow instance ~34 h stale). This is the **same class** as the preview/preprod
forge-on-fork root cause (memory `forge-on-fork-root-cause`: "bean forges on a stale/fork tip …
reorg depth 25–34 right after forging"), amplified on Musashi by the **single `--target` hub-follow**
fragility (#124/#110).

### 1.4 What actually fixes the orphans (out of scope for this doc, but must be stated)

The dominant lever is **tip currency** — bean must forge on the network's *current canonical parent*.
That is a follow/fork-choice fix, not a relay fix:

- **#110 multi-peer follow** of the real magic-164 peers (currently rolled back — the multi-peer
  bundle `edd56bb09` had a tip-rollback bug; the box runs single-peer `--target` on `00e17ec4b`).
- **#124 single-peer follow watchdog** (deployed; necessary but insufficient — it force-reconnects a
  keepalive-masked stall but does not make a single lagging hub current).
- Sanity-check the leadership schedule volume (one pool with 81 leader slots in an epoch suggests a
  σ/stake over-count — cf. #158; if bean forges an over-long private fork it can never be adopted).

**The relay below does not address §1.4.** It is deployed for its own merits (§2), and its PeerSharing
discovery is a *prerequisite input* to #110, but it is not the orphan fix. Do not deploy it expecting
the orphan rate to drop on its own.

---

## 2. What the Leios relay actually buys (correct framing)

Preview/preprod forge **and land** without depending on the relay for basic propagation — a producer
diffuses over the direct N2N connections it already holds (peers pull over the bidirectional mux). The
relay is an **amplifier**, valuable for two reasons:

1. **PeerSharing tip-currency (the important one).** A fly relay that *dials* magic-164 bootstrap
   peers and gossips via PeerSharing discovers **more/better** magic-164 relays and advertises a
   reachable address. That discovered peer set is the raw material #110 needs to multi-peer-follow the
   real SPOs and hold a **current** tip — the actual orphan lever.
2. **Diffusion help.** Fan-out from a well-connected datacenter host reaches more public peers faster
   than the single NAT'd producer can. (Already not the bottleneck per §1.1, but strictly additive.)

**Honest crux (does the hub even pull from bean's relay?)** On a hub-and-spoke net where all stake
advertises the one hub (`peer-snapshot.json`), a relay that merely *advertises itself* only helps if
the network's peers actually **dial discovered peers** (PeerSharing is bidirectional there). If the
Musashi hub only accepts inbound and never dials out to gossiped peers, bean's relay reaches the peers
that dial *it*, but the canonical chain is still whatever the hub extends. Either way, a well-diffused
block on a **stale parent still orphans** — so the relay's payoff is realized only *together with* the
tip-currency fix (§1.4). Deploy it as the discovery/diffusion substrate, measure peer discovery, and
treat the orphan rate as gated on #110.

---

## 3. Design — reuse the light `--relay-mode` (zero new code)

The cleanest path is **not** to extend `LeiosFollowMain` (the current fly `leios` group is a
*follower* that dials the public hub — wrong direction). It is to run the existing crypto-free light
relay for magic-164. Verified against the code:

| Requirement | Already supported by | Evidence |
|---|---|---|
| Custom network magic 164 | `--net leios:…,magic=164` | `RelayMain.parseNetSpec` `case "magic"`; `deriveConfig` uses `explicitMagic` and bypasses `NetworkTarget.resolve` |
| Producer dial-in on :4003 (auth-gated) | `upstream-listen=4003,pool-cold-vkey=<hex>` | `RelayMain` + `RelayUpstreamListener` (serve-on-outbound inversion, ADR-0017); auth via `RelayAuth`/`RelayAuthCert` |
| Fan-out RBs on :3003 | `listen=3003` | `RelayServer` serves raw window bytes (opaque bodies) |
| PeerSharing discovery + self-advertise | `bootstrap=<host:port>` + `advertise=<ip>:3003` + `swarm` | `RelayService.start()` starts `bootstrapDialer` (RelayBootstrapDialer), `swarm`, listener, and fan-out **together** |
| **Dijkstra RB header decode** (window) | `BlockHeader.decode` accepts `DIJKSTRA_ERA` | `WindowedChainReader` line ~522; `BlockHeader` `isConway()||isDijkstra()` |
| **Dijkstra RB block decode** (diffusion/logging) | `BlockView.decode` accepts `DIJKSTRA_BLOCK` arm | `LoggingChainReader`/`SwarmBodyFetcher` `BlockView.decode` |
| Producer side dials the relay + serves its chain | `--relay <ip>:4003 --relay-auth-skey/--relay-auth-cert` | `FullNodeMain.startRelayClients` (line 404, **unconditional**, magic-agnostic via `target.magic()`); `RelayUpstreamClient.serve`; leios `--target …:164` ⇒ `NetworkTarget.fromSpec` magic 164 |

The light relay serves **RB chain-sync/block-fetch (+ tx-submission)** and has **no EB/vote wire** —
which is exactly right for RB propagation onto the canonical chain (the canonical chain *is* the RB
chain; the EB layer is separate and not needed for RB adoption). The current follower's EB re-serving
of the *public hub* is orthogonal and can be retired for this group (or kept on a separate machine if
EB observability is still wanted — see §7).

**Conclusion:** no `--relay-mode` change, no `LeiosFollowMain` change, no `FullNodeMain` change. The
work is entirely fly config + a small entrypoint shell + creds + producer flags.

---

## 4. Deployable package (owner-gated; nothing here was applied)

### 4.1 fly.toml — convert the `leios` process group to a producer-dial-in relay

In `cloud/relay-fly/fly.toml`:

**(a) Repoint the leios process to a relay entrypoint** (`[processes]`):

```toml
[processes]
relays = "/entrypoint.sh"
leios  = "/entrypoint-leios-relay.sh"   # was /entrypoint-leios.sh (LeiosFollowMain follower)
```

**(b) Replace the leios follower env with relay env** (`[env]` — drop `LEIOS_MODE`,
`LEIOS_UPSTREAM_HOST`, `LEIOS_UPSTREAM_PORT`; add):

```toml
# leios (magic 164) — PRODUCER-DIAL-IN RELAY (was public-upstream follower).
LEIOS_LISTEN          = "3003"   # public fan-out (peers fetch the RB chain)
LEIOS_UPSTREAM_LISTEN = "4003"   # the darwin-2 leios producer DIALS IN here (topology i)
# BEAN1/pool1f888 cold vkey — SAME as preview/preprod (leios reuses the shared cold keys).
LEIOS_POOL_COLD_VKEY  = "271e1e538b13987664e30c176fbcdc30e36986197f275085f095277cb3182f03"
LEIOS_MAGIC           = "164"
# PeerSharing discovery seed (the public Musashi hub); the relay dials it + advertises itself.
LEIOS_BOOTSTRAP       = "leios-node.play.dev.cardano.org:3001"
```

**(c) Add the :4003 producer dial-in service** (bound to the leios group; keep the existing :3003
fan-out service unchanged):

```toml
# leios upstream-listen (the darwin-2 leios producer dials in; auth-gated). No proxy_proto.
[[services]]
protocol = "tcp"
internal_port = 4003
processes = ["leios"]
auto_stop_machines = "off"
auto_start_machines = false
min_machines_running = 1
[[services.ports]]
port = 4003
```

Nothing else changes: `PUBLIC_IP = "149.248.207.219"` (the anycast v4 the producer dials) and the
`[[vm]]` 256 MB tier stay as-is.

### 4.2 New entrypoint `cloud/relay-fly/entrypoint-leios-relay.sh`

A small shell mirroring `entrypoint.sh`'s small-VM JVM tuning and execing `--relay-mode` with a single
leios `--net` spec. (Fly `[env]` is global, so the leios group can't reuse `entrypoint.sh`'s
`RELAY_NETWORKS` fan-out without the relays group also binding leios ports — hence a dedicated
one-network entrypoint.) Content to create:

```sh
#!/bin/sh
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
# SPDX-License-Identifier: Apache-2.0
#
# `leios` fly process group — PRODUCER-DIAL-IN Leios relay (magic 164) on the light --relay-mode.
# Accepts the NAT'd bean leios producer's dial-in on :4003 (auth-gated by LEIOS_POOL_COLD_VKEY),
# follows it into the window, fans the RB chain out on :3003, and uses PeerSharing (LEIOS_BOOTSTRAP +
# advertise) to discover magic-164 peers. Crypto-free (RB chain-sync/block-fetch only — no EB wire);
# a plain JRE suffices. Supersedes entrypoint-leios.sh (the public-hub FOLLOWER).
set -e

: "${LEIOS_LISTEN:=3003}"
: "${LEIOS_UPSTREAM_LISTEN:=4003}"
: "${LEIOS_MAGIC:=164}"
: "${LEIOS_POOL_COLD_VKEY:?LEIOS_POOL_COLD_VKEY is required (the BEAN1 cold vkey the dial-in is authed against)}"

adv=""
[ -n "${PUBLIC_IP:-}" ] && adv=",advertise=${PUBLIC_IP}:${LEIOS_LISTEN}"
boot=""
[ -n "${LEIOS_BOOTSTRAP:-}" ] && boot=",bootstrap=${LEIOS_BOOTSTRAP}"

SPEC="leios:listen=${LEIOS_LISTEN},upstream-listen=${LEIOS_UPSTREAM_LISTEN},pool-cold-vkey=${LEIOS_POOL_COLD_VKEY},magic=${LEIOS_MAGIC},swarm,body-store=disk,body-dir=/data/leios${adv}${boot}"

# native-heap hygiene + heap (identical to entrypoint.sh's small-VM RCA config)
export MALLOC_ARENA_MAX=1
for jem in /usr/lib/x86_64-linux-gnu/libjemalloc.so.2 /usr/lib/libjemalloc.so.2; do
  if [ -e "$jem" ]; then
    export LD_PRELOAD="$jem"
    export MALLOC_CONF="background_thread:true,narenas:2,dirty_decay_ms:5000,muzzy_decay_ms:5000"
    break
  fi
done
: "${JVM_XMX:=160m}"
export JAVA_OPTS="-XX:+UseContainerSupport -Xmx${JVM_XMX} -XX:+UseSerialGC \
 -XX:MinHeapFreeRatio=5 -XX:MaxHeapFreeRatio=20 \
 -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=32m -XX:MaxDirectMemorySize=64m -Xss512k \
 -XX:NativeMemoryTracking=summary -XX:+ExitOnOutOfMemoryError"

mkdir -p /data/leios
echo "🛰  bean Leios producer-dial-in relay (256 MB, magic ${LEIOS_MAGIC}): await dial-in :${LEIOS_UPSTREAM_LISTEN}, fan-out :${LEIOS_LISTEN}"
exec /opt/node-app/bin/node-app --relay-mode --net "$SPEC"
```

> The `Dockerfile` must `COPY`/chmod this file like the other entrypoints — verify it is included in
> the image (the existing `COPY entrypoint*.sh` glob, if present, already covers it; otherwise add it).

### 4.3 Relay-auth creds (OWNER runs — keys are gitignored, never committed/generated by an agent)

On the machine where the leios BEAN1 cold signing key lives (darwin-2, `keys-leios/BEAN1/cold.skey`),
mint a **magic-164** relay-auth credential (the existing `keys-leios/BEAN1/relay-auth.*` from Jun 29
predate the pv-12/magic-164 flip and are network-bound to whatever magic they were minted for — mint
fresh for 164):

```sh
cd <cardano-bean-checkout>
nix develop -c gradle :node-app:relayAuthKeygen \
  -PkeygenArgs="/Users/angerman/bean/keys-leios/BEAN1/cold.skey 164 0 30" > relay-auth-leios.out
#                                                                   ^magic ^counter ^ttl-days

mkdir -p /Users/angerman/bean/relay-creds/leios
grep '^relay-auth-secret-hex' relay-auth-leios.out | awk '{print $2}' > /Users/angerman/bean/relay-creds/leios/relay-auth.skey
grep '^relay-auth-cert-hex'   relay-auth-leios.out | awk '{print $2}' > /Users/angerman/bean/relay-creds/leios/relay-auth.cert
grep '^pool-cold-vkey-hex'    relay-auth-leios.out | awk '{print $2}'   # MUST equal LEIOS_POOL_COLD_VKEY (271e1e…)
chmod 600 /Users/angerman/bean/relay-creds/leios/relay-auth.skey
shred -u relay-auth-leios.out
```

`counter=0` to start (bump on rotation, like an op-cert counter); `ttl-days=30` — re-mint before
expiry with a higher counter (no relay redeploy needed). Runbook: `lode/runbooks/relay-auth-keygen.md`.

### 4.4 Producer flags — `ops/darwin-2/leios-supervisor.sh` **and** `bean-node.sh` (keep in sync)

Add to the leios `ARGS` (mirroring the preview/preprod pattern already in `bean-node.sh`):

```sh
--relay 149.248.207.219:4003
--relay-auth-skey /Users/angerman/bean/relay-creds/leios/relay-auth.skey
--relay-auth-cert /Users/angerman/bean/relay-creds/leios/relay-auth.cert
```

The producer dials the anycast v4 `:4003` **outbound** (NAT-clean — it no longer needs the WireGuard
inbound tunnel for diffusion, though the tunnel can stay). `startRelayClients` reads the skey/cert,
presents the cold-signed cert to the relay's `RelayAuth` challenge, and serves the Dijkstra RB chain
over the authenticated connection. Both launchers must be edited (they are kept in sync per the
darwin-2 ops rules); deploy with `bash ops/darwin-2/deploy.sh darwin-2` then an owner-gated restart.

---

## 5. Deploy order (owner-gated)

1. Mint the magic-164 leios relay-auth cred (§4.3) — verify `pool-cold-vkey-hex == 271e1e…`.
2. Apply the fly.toml + new entrypoint (§4.1–4.2). `make relay-fly-deploy`, then **`make
   relay-fly-scale`** to re-spread ALL groups across regions (DEPLOY ≠ SCALE — memory
   `relay-fly-deploy-not-scale`).
3. Confirm the relay logs `🛰 bean Leios producer-dial-in relay … await dial-in :4003` and
   `🌐 relay: outbound-peering 1 bootstrap relay(s) (PeerSharing discovery)`.
4. Add the producer `--relay` flags (§4.4), `deploy.sh`, owner-gated restart of the leios producer.
5. Confirm the producer logs `📤 topology (i): dialing relay 149.248.207.219:4003 — serving our
   chain` and the relay logs the authenticated dial-in + fan-out.

---

## 6. Verification (what "working" looks like — and what it will NOT prove)

**Relay is wired (necessary):**
- Producer: `📤 topology (i): dialing relay …:4003 — serving our chain` (no auth refusal).
- Relay: producer dial-in accepted; `relay[magic 164]` heartbeat shows a non-zero peer/parked count;
  PeerSharing discovers > 0 magic-164 peers over time.
- `forge-diffusion-leios.csv` `relay_announce_ms`/`relay_n_pulls` columns populate (they are currently
  blank/`0` — the relay-egress path is what fills them).

**Orphans (the real goal) — will NOT move on relay wiring alone.** Track
`forge-adoption-decided-leios.csv` verdict rate and the `gap N slots` distribution. Expect **no
material orphan-rate improvement** until the tip-currency fix (§1.4) lands. If orphans *do* drop after
only the relay, re-open the RCA — it would mean the producer was starved of *any* current-tip peer and
the relay's PeerSharing incidentally fed it one (possible but not the primary mechanism).

---

## 7. Alternatives considered

- **(A) Fold leios into the `relays` group** (`RELAY_NETWORKS=preview,preprod,leios`). Rejected:
  fly `[env]` is global, so the relays machines would also bind 3003/4003 and dial the leios
  bootstrap — wasteful/confusing — and it drops the machine isolation the leios group has today. The
  dedicated `entrypoint-leios-relay.sh` (§4.2) keeps leios on its own machine + `/data/leios`.
- **(B) Add a producer-dial-in mode to `LeiosFollowMain`.** Rejected: unnecessary. The light relay
  already does RB producer-dial-in + fan-out + PeerSharing + Dijkstra decode. `LeiosFollowMain`'s only
  extra is the EB/vote wire, which RB propagation does not need.
- **(C) Keep the public-hub follower too, for EB observability.** Optional: if the EB-layer view of
  the public hub is still wanted, run the *old* `entrypoint-leios.sh` follower on a **separate**
  machine/port (e.g. a `leios-obs` group on :3013) so it does not conflict with the producer-dial-in
  relay on :3003/:4003. Not required for this milestone.

---

## 8. Source anchors

- Relay side: `node-app/.../relay/RelayMain.java` (`parseNetSpec` `magic=`/`upstream-listen`/
  `bootstrap`), `RelayService.java` (`start()` wires listener+swarm+bootstrap+fan-out together),
  `RelayUpstreamListener.java` (serve-on-outbound + `RelayAuth`), `WindowedChainReader.java`,
  `LoggingChainReader.java`/`SwarmBodyFetcher.java`.
- Dijkstra decode: `network-protocols/.../chainsync/BlockHeader.java` (`DIJKSTRA_ERA`),
  `network-protocols/.../blockfetch/BlockView.java` (`DIJKSTRA_BLOCK`).
- Producer side: `node-app/.../FullNodeMain.java` `startRelayClients` (line ~404, unconditional),
  `RelayUpstreamClient.java` (`serve`), `NodeConfig.java` (`--relay`/`--relay-auth-*`, magic-agnostic),
  `NetworkTarget.java` (`fromSpec` magic 164).
- Fly config: `cloud/relay-fly/fly.toml` (port map, `PUBLIC_IP`), `entrypoint.sh` (the generic
  `--net` builder that already supports `magic=`/`bootstrap=`/`upstream-listen`), `entrypoint-leios.sh`
  (the follower being superseded).
- Creds: `lode/runbooks/relay-auth-keygen.md`, `RelayAuthKeygen.java`.
- RCA evidence (darwin-2): `~/bean/leios/node.log`, `forge-adoption-decided-leios.csv`,
  `forge-diffusion-leios.csv`, `forge-metrics-leios.csv`.
- Port map + topology: `CLAUDE.md` §"Deployment topology & fly port map" (leios fan-out 3003,
  upstream-listen 4003).
- Tip-currency lever (the actual orphan fix, out of scope here):
  `lode/plan/leios-full-node-roadmap.md` (#110/#124), memory `forge-on-fork-root-cause`.
