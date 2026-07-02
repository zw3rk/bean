---
type: Plan
title: "Multi-network light relay — scope, design, plan (#58)"
---

# Multi-network light relay — scope, design, plan (#58)

**Goal:** one relay running **preview + preprod (and later mainnet) in a single process**, each on its
own ports, so both darwin-2 producers (preview + preprod) dial the same fly app and peers fetch each
network's chain. Constraint: **only the small 256 MB fly boxes**.

## Why this needs a design (the relay is single-network today)

`RelayMain`/`RelayService` take one `--network` → one magic, one window, one `RelayServer`, one
upstream. So a relay process serves **one** network. Two networks today ⇒ two relay processes.

**Two processes per box does NOT fit 256 MB.** A fly "256mb" microVM exposes ~207 MiB and the kernel
OOM-kills a JVM around ~150 MiB RSS (the bean-sentry OOM RCA, 2026-06-24/25). One tuned JVM sits
~120–140; two JVMs blow the box. So multi-network must be **one JVM**.

**This is already proven:** the **bean-sentry runs preview+preprod+mainnet in one 256 MB VM**
(`SENTRY_NETWORKS=preview,preprod,mainnet`, per-network ports 3001/3002/3000). The relay mirrors that.

## Design — one process, N independent network instances

A `MultiNetworkRelay` holds **N `RelayService` instances** (one per network), started/closed together
in one JVM. Each instance is a *complete* single-network relay — its own magic, window, `RelayServer`
(fan-out port), upstream-listen (the producer dials in), pool-cold-vkey, and swarm. They share only the
JVM and the swarm **discovery** (the same machines run every network). No cross-network coupling
(networks are separate chains / genesis / magic — never one window).

### Ports — the 4-port model (per network: fan-out + upstream-listen)

| network | fan-out (peers fetch) | upstream-listen (producer dials in) | `--pool-cold-vkey` |
|---|---|---|---|
| preview | 3001 | 4001 | `271e1e53…` (pool1f888 — `wallet/preview`) |
| preprod | 3002 | 4002 | `271e1e53…` (**shared cold key** — testnets reuse it; hot keys differ) |
| leios (magic 164) | 3003 | 4003 | `271e1e53…` (shared cold key) — **`leios-m8` branch** |

> Canonical cross-app map (relay + sentry, incl. mainnet 3000) is in the repo `CLAUDE.md`. leios needs an
> explicit magic (`--net leios:…,magic=164`) — see the `magic=` grammar item below.

Fan-out and upstream-listen are **different roles** (serve responders vs accept-the-producer + run the
follow initiators), so they need **different ports** — 4 total. All 4 are public fly `[[services]]`
(the producers are external — darwin-2 — so the upstream-listen ports must be reachable; the option-(1)
auth gates them).

### Auth — shared cold key, a distinct hot credential per network

Testnets **share the pool cold key** (preview/preprod/leios all reuse `271e1e53…` — the cold + VRF keys
are one set, `keys/README.md`), so every network is configured with the **same** `--pool-cold-vkey`.
But each network gets its **own relay-auth *hot* credential** minted from that shared cold key (a distinct
`RelayAuthCert` with its own `counter`, so they rotate independently). The `RelayAuthCert` is **not**
network-bound (only the per-connection challenge binds the magic), so one credential *would* validate on
any network sharing the cold key — we still split per network for independent rotation + blast-radius:
- **preview:** minted from `pool1f888` (`wallet/preview/relay-auth.{skey,cert}`, done).
- **preprod:** mint from the **shared** cold key → `keys/BEAN1/relay-auth.preprod.{skey,cert}` (AK2).
- **leios:** mint from the shared cold key → `keys/BEAN1/relay-auth.leios.{skey,cert}` (AK3), when a
  leios producer stands up.

(The relay-auth hot key is **separate** from the SPO forging hot keys — KES + opcert — which are *also*
per-network with their own key-period counters; see `keys/README.md`.)

(Relay-auth is a *dedicated* key, not a pool's KES key, so a multi-pool node uses ONE credential per
network regardless of how many pools it forges — see [light-relay-roadmap.md](light-relay-roadmap.md)
W1.5.)

### Swarm — shared discovery, per-network follow

The fly app's machines all run every network, so **discovery is shared**: one `SwarmPeers`
(`<FLY_APP_NAME>.internal`) feeds all instances. Each instance's `RelaySwarm` + `SwarmBodyFetcher`
header-follow peers on **its own fan-out port** (peerPort = 3001 for preview, 3002 for preprod) — the
traffic-min header-gossip + on-demand body pull (W8.3) per network.

### CLI / config

A repeatable per-network spec keeps the binary self-describing and testable:

```
--net preview:listen=3001,upstream-listen=4001,pool-cold-vkey=271e1e53…[,swarm]
--net preprod:listen=3002,upstream-listen=4002,pool-cold-vkey=<hex>[,swarm]
```

≥1 `--net` ⇒ multi-network mode (`MultiNetworkRelay`); the existing single-network flags stay for the
simple `make relay` case. Shared flags (`--body-store`, `--window-headers`) are per-net defaults.
**Validation:** ports unique across the whole process; each upstream-listen net requires a
pool-cold-vkey. The fly **entrypoint** builds the `--net` args from `RELAY_NETWORKS` + per-network env
(mirrors the sentry's `SENTRY_NETWORKS` translation).

### Memory budget (256 MB)

One JVM, reuse the **sentry's hard-won 256 tuning** (SerialGC + explicit `-Xmx` + free-ratios +
jemalloc + `MALLOC_ARENA_MAX=1` + `ExitOnOutOfMemoryError`). The relay is **lighter than the sentry**
(no ledger/validation/native crypto — pure-JVM Ed25519 only). Keep the heap tiny: **`--body-store
disk`** per network (off-heap bodies on the ephemeral `/data`), so the heap is just the header windows
+ offset indices (preview k=432 + preprod k=2160 ≈ a few MB). Validate RSS < 150 (the kill line).

## Alternatives considered

- **N processes per box** — rejected: 2 JVMs > 256 MB.
- **One window, a network tag** — rejected: networks are separate chains/genesis/magic; a shared
  window is meaningless and unsafe. Separate instances is the only correct model.
- **Bigger (512 MB) boxes, one network each** — possible but doubles the box count + cost and the user
  wants 256 boxes; multi-network-on-one-JVM is strictly better here.

## Plan (todos)

**Build (gated on review of this design):**
- [ ] **MN1 `MultiNetworkRelay`** — hold N `RelayService` instances; start/close all; one JVM.
- [ ] **MN2 `--net` spec parse + validation** in `RelayMain` (or a `MultiRelayMain`) — grammar, unique
  ports, per-net pool-cold-vkey; +/- tests.
- [ ] **MN3 shared `SwarmPeers` + per-net swarm** — one discovery, N `RelaySwarm`/`SwarmBodyFetcher`
  keyed by each net's fan-out port.
- [ ] **MN4 two-network e2e test** — preview + preprod instances in one process, each followed
  (topology i) + served + swarm-pulled independently; no cross-talk.
- [ ] **MN5 256 MB multi-network packaging** — adapt `cloud/relay-fly` to the sentry's 256 template:
  `RELAY_NETWORKS` + per-net env → `--net` args, `--body-store disk`, 4 `[[services]]` ports, 256 `[[vm]]`,
  the sentry JVM tuning.
- [ ] **MN6 256 MB memory soak** — RSS < 150 with both networks following + serving (`make
  relay-fly-mem`); mirror the sentry OOM validation.

**Auth keys:**
- [x] **AK1 preview** — `wallet/preview/relay-auth.{skey,cert}` (pool1f888). *(Re-mint from a pool you
  call BEAN0 if you want a different/dedicated one — one offline command, see the keygen runbook.)*
- [ ] **AK2 preprod** — mint from the **shared** cold key → `keys/BEAN1/relay-auth.preprod.{skey,cert}`
  (distinct `counter`); [relay-auth-keygen.md](../runbooks/relay-auth-keygen.md).
- [ ] **AK3 leios** — mint from the shared cold key → `keys/BEAN1/relay-auth.leios.{skey,cert}` when a
  magic-164 producer stands up (gated on the leios adoption stack — see
  [relay-sentry-leios-extension.md](relay-sentry-leios-extension.md)).

**Deploy (owner-gated):** see [relay-fly-deploy.md](../runbooks/relay-fly-deploy.md) — new app + IPs +
4 ports + deploy + point the producers + scale + verify.
