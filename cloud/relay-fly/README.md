# cardano-bean multi-network light relay on fly.io

A datacenter **fan-out relay** for NAT'd bean producers. The `bean-relays` app runs **ONE fly process
group** (`relays`, `entrypoint.sh`) — one 256 MB machine per region (**6 machines**, #101):

- **`relays`** (`entrypoint.sh`) — the light multi-network fan-out relay. ONE JVM serves **every network
  in `RELAY_NETWORKS` (preview + preprod + leios) on its own ports** — each follows its upstream producer,
  caches a `k + margin` header window + an on-disk block-body store, and serves chain-sync / block-fetch to
  many public peers (and forwards inbound peer txs back up to the producer). It runs `bin/node-app
  --relay-mode` → `RelayMain` **before** any native-crypto load: it validates nothing, holds no
  keys/ledger/mempool, and needs **no native libs** (a plain `25-jre` image). It serves **ranking blocks
  only** — no EB/vote wire. leios (magic 164, fan-out `:3003`, producer dial-in `:4003`) is simply the
  third `RELAY_NETWORKS` entry, with the same producer-dial-in topology as preview/preprod.

> **Per-network fault isolation (#101 A1–A6).** One network stalling/failing must never take down the
> others in the shared JVM. Closed the four cross-net take-down gaps (transient upstream-accept `IOException`
> A1; swarm-reconcile catch-all A2; server accept-loop `RuntimeException` A3; **start-what-you-can** startup
> A4 — a net that fails to bind/start is skipped LOUDLY, not fatal, and only ALL-fail aborts), plus an
> escalating reconnect backoff for a poisoned upstream (A5) and an explicit **4-MiB in-flight catch-up byte
> bound** so a large-block burst can't OOM the shared `-Xmx48m` heap (A6). See
> `lode/plan/relay-unified-single-jvm.md`.

> The pre-#101 layout ran leios in a **separate** `leios` process group (`entrypoint-leios-relay.sh`, its
> own 2nd machine per region — 12 machines total). That is retired; `entrypoint-leios-relay.sh` is deleted.
> (`entrypoint-leios.sh`, the superseded EB-capable public-hub follower, remains in the image for separate
> observability only; no process group uses it.)

It mirrors how the bean-sentry runs multi-network on a single 256 MB box. Design:
`lode/plan/multi-network-relay.md` + `lode/plan/relay-unified-single-jvm.md` (the #101 unification) +
`lode/plan/relay-sentry-leios-extension.md`; deploy: `lode/runbooks/relay-fly-deploy.md`.

> ## ⚠ Architecture — a two-way window, NOT a one-way megaphone
> Despite the "fan-out" framing above, **the relay-swarm is the producer's _bidirectional_ extension
> into the wider network** — not merely an outbound amplifier. Blocks + mempool flow **both ways**:
> - **out:** the producer's forged blocks → ingress machine → swarm → public peers;
> - **in:** the network's blocks + mempool → swarm → **available for the producer to _pull_** whenever
>   the swarm sees something more recent/current than the producer holds.
>
> **The producer talks to ONE opaque relay endpoint** (the fly anycast) and **must never learn the fleet
> exists** — no per-machine addressing, no fly/WireGuard coupling. Reaching all N machines + staying
> current is the **swarm's** job (it distributes the single ingress feed internally and re-anchors
> laggards to the leading tip). The anycast "single-feed" (one machine fed directly) is **by design**.
> **Trust:** the relay validates nothing (crypto-free), so the **producer** validates whatever it pulls;
> the swarm must never serve an unvalidated network chain as canonical (the #52 wrong-chain risk).
> See the backhaul-stall RCA + the R/S self-recovery fixes in `lode/`.

`flyctl` comes from nix (`make relay-fly-*`, reusing the `sentry-fly` devShell); `fly deploy` builds the
`Dockerfile` on fly's remote builder, so **no local docker** is needed.

## The 4-port model (per network: fan-out + upstream-listen)
Each network needs **two** ports with different roles, so preview + preprod + leios ⇒ **six** public
services — **all in the one `relays` process group** (#101):

| network | fan-out (peers fetch) | upstream-listen (producer dials in) | `--pool-cold-vkey` |
|---|---|---|---|
| preview | `3001` | `4001` | `271e1e53…` (pool1f888 — `wallet/preview`) |
| preprod | `3002` | `4002` | `271e1e53…` (**shared cold key** — reused across testnets; hot keys differ) |
| leios (magic 164) | `3003` | `4003` | `271e1e53…` (BEAN1 cold key — auth-gated producer dial-in) |

> All three networks run in the ONE `relays` process group's JVM (#101). Each producer dials its
> upstream-listen port (`:4001`/`:4002`/`:4003`); peers pull from the matching fan-out (`:3001`/`:3002`/
> `:3003`). The former Leios producer-side `--relay-health` gate was deliberately removed: the known
> relay-carry limitation made the gate unable to pass and turned it into a daily restart trigger.
> Upstream dial-out remains — the Leios producer still dials `:4003` for egress diffusion. Same anycast
> IP + ports as before, so **neither the darwin-2 producers nor external peers need any config change**
> for the unification.

> Canonical, cross-app port map (relay + sentry, incl. mainnet 3000) lives in the repo `CLAUDE.md`
> ("Deployment topology & fly port map"). mainnet is sentry-only on 3000; there is no mainnet relay yet.

- **fan-out** (`<NET>_LISTEN`) — the public port peers fetch that network's chain on.
- **upstream-listen** (`<NET>_UPSTREAM_LISTEN`) — the port the NAT'd producer **dials in** on (ADR-0017
  topology i): bean serves N2N responders on its outbound connection, so the darwin-2 producers dial the
  relay and it follows back over that same connection. The dial-in is **auth-gated** against
  `<NET>_POOL_COLD_VKEY` — only **public** pool key material ever touches the relay.
  - To flip a network to **dial-mode** instead (the relay dials the producer), set
    `<NET>_UPSTREAM=<host:port>` rather than `<NET>_UPSTREAM_LISTEN`.

`entrypoint.sh` turns each network in `RELAY_NETWORKS` into one
`--net <net>:listen=…,upstream-listen=…,pool-cold-vkey=…,swarm,body-store=disk,body-dir=/data/<net>,tx-buffer-max-bytes=…`
arg.

## Deploy
```bash
# 1. one-time: create the app (machines are multi-network — one app, all networks)
fly apps create bean-relays                      # then set the same name in fly.toml ([app])
#    edit fly.toml: primary_region + the per-network env (PREPROD_POOL_COLD_VKEY is a placeholder — fill it)

# 2. allocate the stable (anycast) IPs the producers + peers reach
nix develop ../..#sentry-fly -c fly ips allocate-v6 -a bean-relays   # free
nix develop ../..#sentry-fly -c fly ips allocate-v4 -a bean-relays   # $2/mo (the anycast IPv4 producers DIAL)

# 3. build the crypto-free bundle + image + deploy (from the repo root)
make relay-fly-deploy
```

Full walk-through (create app, allocate IPs, point the darwin-2 producers at `:4001` / `:4002`, scale,
verify): **`lode/runbooks/relay-fly-deploy.md`**.

> ## ⚠ DEPLOY ≠ SCALE — re-run `make relay-fly-scale` after ANY rebuild
> `make relay-fly-deploy` runs `fly deploy`, which rolls the **existing** machines in place but does **NOT**
> spread the fleet into new regions. Geographic spread is a **separate** step: `make relay-fly-scale`
> (`scale.sh`), which clones the `relays` group (now serving preview+preprod+leios, #101) into each region
> in `RELAY_REGIONS`. The `relays` group must live in **every** region to serve all three networks close
> to peers.
>
> **If the fleet is ever rebuilt or scaled down, all machines land in `fra` and the spread is LOST — you
> MUST re-run `make relay-fly-scale`.** A single-region relay geographically can't reach much of the
> network fast, which surfaces as **Δ>5 propagation losses** (forged blocks orphaned to later-but-closer
> competitors). This bit us on **2026-07-03**: the fleet silently collapsed to fra-only and survived four
> `relay-fly-deploy` runs before anyone noticed — `deploy` updates machines *in place*, so it never
> re-spreads. `scale.sh` is idempotent (re-run any time; it only clones MISSING region slots). Post-#101 it
> **excludes** the retired `leios` group (leftover leios machines are decommissioned, never re-cloned). (An
> earlier `scale.sh` bug cloned only the *first* machine's group; it now spreads the `relays` group in every
> region — don't regress that.)

After deploy, one `relays` machine per region serves all three networks; verify with:
```bash
nix develop ../..#sentry-fly -c fly machines list -a bean-relays   # 6 relays machines, one per region
```
Expect a startup line `🛰  bean multi-network light relay …`, the `✅ relay: started 3/3 nets` summary,
then per-network `💓 [relay preview|preprod|leios]` heartbeats plus authenticated producer dial-ins on
`:4001`/`:4002`/`:4003` and public peer/fetch logs. A partial start prints `⚠ relay: started M/3 nets — …`
(A4) and keeps re-warning every 10 min while any net is down — never a silent degrade.

## Validate + operate
```bash
make relay-fly-logs    # expect "🛰  bean multi-network light relay …", then per network a
                       #   "📡 relay peer connected: <REAL-IP>" (peers fetching on 3001 / 3002) and a
                       #   "🔗 relay: authenticated producer dialed in …" (a producer on 4001 / 4002)
make relay-fly-mem     # peak (VmHWM) + current (VmRSS) RSS in kB; ÷1024 = MB — must stay < 150 (kill line)
scripts/relay-resource-sample.sh  # append reports/relay-resources.csv for the forge-adoption ops gate
make relay-fly-status  # the fleet's machines + regions
make relay-fly-scale   # one relay per region — clones into any MISSING region (RELAY_REGIONS=…)
```

## Memory + disk notes
- The ONE `relays` JVM serves preview+preprod+leios (#101), tuned for the 256 MB box (`entrypoint.sh`,
  mirroring the bean-sentry's RCA): SerialGC, an explicit `-Xmx` (`JVM_XMX`), aggressive
  `Min/MaxHeapFreeRatio`, capped metaspace/code-cache, `-Xss512k`, jemalloc preload, `MALLOC_ARENA_MAX=1`,
  `-XX:+ExitOnOutOfMemoryError` (fly RESTARTS — and we SEE — an OOM, never a hang). A fly `256mb`
  microVM exposes only ~207 MiB and the kernel OOM-kills around ~150 MiB RSS.
- **`JVM_XMX = "48m"` — set in `fly.toml [env]`, which is the EFFECTIVE `-Xmx`.** The `[env]` value is
  exported into the container and OVERRIDES the entrypoint's `: "${JVM_XMX:=…}"` default, so every `-Xmx`
  edit to `entrypoint.sh` is inert (2026-07-15 OOM RCA — an `[env] JVM_XMX=160m` once pinned 160m through
  four "fixes"). 48m held a 45-min live watch; heap live-set is ~16 MiB (three nets, `body-store=disk`), so
  48 + ~90 MiB native ≈ 138 < the ~150 kill line. If a **clean** heap OOM ever appears
  (`+ExitOnOutOfMemoryError`, non-137 exit), bump `[env] JVM_XMX` to `56m` — and **ALWAYS verify the live
  `/proc/<pid>/cmdline`, never the intended config** (`fly ssh console --machine <id> -C 'cat /proc/…'`).
- Bodies are **off-heap on disk** (`body-store=disk`, `body-dir=/data/<net>`) for every network, so the
  heap is just the per-network header windows + offset indices — a few MB across all three. The bodies live
  on `/data`, the machine's **ephemeral** fs (re-synced on restart, **no paid volume**). A catch-up
  BlockFetch burst is bounded to **4 MiB in flight** per net (A6, `FETCH_BATCH_MAX_BYTES`).
- Public tx relay buffers are capped by body count and bytes (`RELAY_TX_BUFFER_MAX_BYTES`, or the per-net
  `<NET>_TX_BUFFER_MAX_BYTES` override, default 8 MiB) so TxSubmission2 bursts cannot retain 1024 large tx
  bodies on the 256 MB relay heap.
- **256 MB is the tier — stay on it.** Three networks on a 256 MB box is the design target (the bean-sentry
  also runs three). Bump `[[vm]] memory` to `512mb` **only** as a last resort on a *proven* OOM (watch
  `make relay-fly-mem` — RSS must stay < 150), never by default.
