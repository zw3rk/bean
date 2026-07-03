# cardano-bean multi-network light relay on fly.io

A datacenter **fan-out relay** for NAT'd bean producers. The `bean-relays` app runs **two fly process
groups** off one image (each on its own 256 MB machine):

- **`relays`** (`entrypoint.sh`) — the light multi-network fan-out relay. ONE JVM serves **every network
  in `RELAY_NETWORKS` (preview + preprod) on its own ports** — each follows its upstream producer, caches
  a `k + margin` header window + an on-disk block-body store, and serves chain-sync / block-fetch to many
  public peers (and forwards inbound peer txs back up to the producer). It runs `bin/node-app
  --relay-mode` → `RelayMain` **before** any native-crypto load: it validates nothing, holds no
  keys/ledger/mempool, and needs **no native libs** (a plain `25-jre` image). It serves **ranking blocks
  only** — no EB/vote wire.
- **`leios`** (`entrypoint-leios.sh`) — the **EB-capable** Leios relay on `:3003`. It runs `bin/node-app
  --leios-follow` → `LeiosFollowMain`: it follows the live magic-164 testnet's **RB chain _and_ its EB
  layer** (LeiosNotify(18) offers/votes + LeiosFetch(19) EB + tx bodies), verifies each body byte-exact,
  and re-serves the whole followed layer to inbound peers (participation Level 1 — proven live). In
  relay-only mode it loads **no native crypto** either (the vote/blst classes are never class-loaded), so
  it shares the same plain `25-jre` image. It **dials** its upstream (default: the public IOG testnet
  relay), so there is no `4003` producer-dial-in for this group.

It mirrors how the bean-sentry runs multi-network on a single 256 MB box. Design:
`lode/plan/multi-network-relay.md` + `lode/plan/relay-sentry-leios-extension.md`; deploy:
`lode/runbooks/relay-fly-deploy.md`.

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
Each network needs **two** ports with different roles, so preview + preprod ⇒ **four** public services:

| network | fan-out (peers fetch) | upstream-listen (producer dials in) | `--pool-cold-vkey` |
|---|---|---|---|
| preview | `3001` | `4001` | `271e1e53…` (pool1f888 — `wallet/preview`) |
| preprod | `3002` | `4002` | `271e1e53…` (**shared cold key** — reused across testnets; hot keys differ) |
| leios (magic 164) | `3003` | — (**dial-mode** follower; no `4003`) | — (no dial-in to auth-gate) |

> leios runs in the separate **`leios` process group** (`entrypoint-leios.sh` → `LeiosFollowMain`), which
> **dials** its upstream rather than being dialled, so it has no `4003` upstream-listen / `--pool-cold-vkey`.
> `4003` stays reserved in the canonical map for a future upstream-listen-capable leios relay.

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
`--net <net>:listen=…,upstream-listen=…,pool-cold-vkey=…,swarm,body-store=disk,body-dir=/data/<net>` arg.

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
> `make relay-fly-deploy` runs `fly deploy`, which **only ever touches the `primary_region` (fra)** — it
> does **NOT** spread the fleet across regions. Geographic spread is a **separate** step:
> `make relay-fly-scale` (`scale.sh`), which clones **every process group** (`relays` = preview+preprod
> fan-out, `leios` = :3003) into each region in `RELAY_REGIONS`. Both groups must live in **every** region
> to serve preview/preprod/leios **together**.
>
> **If the fleet is ever rebuilt or scaled down, all machines land in `fra` and the spread is LOST — you
> MUST re-run `make relay-fly-scale`.** A single-region relay geographically can't reach much of the
> network fast, which surfaces as **Δ>5 propagation losses** (forged blocks orphaned to later-but-closer
> competitors). This bit us on **2026-07-03**: the fleet silently collapsed to fra-only and survived four
> `relay-fly-deploy` runs before anyone noticed — `deploy` updates machines *in place*, so it never
> re-spreads. `scale.sh` is idempotent (re-run any time; it only clones MISSING region×group slots) — make
> it a habit after every deploy. (An earlier `scale.sh` bug also cloned only the *first* machine's group;
> it now spreads **all** groups — don't regress that.)

After deploy, ensure BOTH process groups have a machine (fly creates one per group by default):
```bash
nix develop ../..#sentry-fly -c fly scale count relays=1 leios=1 -a bean-relays   # per-group machine count
```
The `leios` machine follows `leios-node.play.dev.cardano.org:3001` (magic 164) and fans the RB chain +
EB layer out on `:3003`. Expect a startup line `🛰  bean EB-capable Leios relay …`, then `📡 serving as a
Leios relay on port 3003` and `✎ N vote(s) over M EB(s)` as the EB/vote wire streams.

## Validate + operate
```bash
make relay-fly-logs    # expect "🛰  bean multi-network light relay …", then per network a
                       #   "📡 relay peer connected: <REAL-IP>" (peers fetching on 3001 / 3002) and a
                       #   "🔗 relay: authenticated producer dialed in …" (a producer on 4001 / 4002)
make relay-fly-mem     # peak (VmHWM) + current (VmRSS) RSS in kB; ÷1024 = MB — must stay < 150 (kill line)
make relay-fly-status  # the fleet's machines + regions
make relay-fly-scale   # one relay per region — clones into any MISSING region (RELAY_REGIONS=…)
```

## Memory + disk notes
- The `relays` JVM serves preview+preprod, and the `leios` JVM (its own machine) serves :3003 — each
  tuned for the 256 MB box (`entrypoint.sh` / `entrypoint-leios.sh`, mirroring the bean-sentry's RCA):
  SerialGC, an explicit `-Xmx` (`JVM_XMX`, default `160m`), aggressive `Min/MaxHeapFreeRatio`,
  capped metaspace/code-cache, `-Xss512k`, jemalloc preload, `MALLOC_ARENA_MAX=1`,
  `-XX:+ExitOnOutOfMemoryError` (fly RESTARTS — and we SEE — an OOM, never a hang). A fly `256mb`
  microVM exposes only ~207 MiB and the kernel OOM-kills around ~150 MiB RSS.
- Bodies are **off-heap on disk** (`body-store=disk`, `body-dir=/data/<net>`) for every network, so the
  heap is just the per-network header windows + offset indices — a few MB across preview + preprod. The
  bodies live on `/data`, the machine's **ephemeral** fs (re-synced on restart, **no paid volume**).
- **256 MB is the tier — stay on it.** Two networks on a 256 MB box is the design target (the bean-sentry
  runs three). Bump `[[vm]] memory` to `512mb` **only** as a last resort on a *proven* OOM (watch `make
  relay-fly-mem` — RSS must stay < 150), never by default.
