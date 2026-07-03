---
type: Runbook
title: "Runbook — deploy the multi-network relay to a new fly.io app (256 MB) (#58)"
---

# Runbook — deploy the multi-network relay to fly.io (256 MB) (#58)

Create a **new fly app** and run **one relay per machine serving preview + preprod** (different ports),
on **256 MB boxes**, deployed the same way as the bean-sentries (`make relay-fly-*` ≈ `make
sentry-fly-*`). The darwin-2 preview + preprod producers both dial this app (topology i).

> ## ⚠ DEPLOY ≠ SCALE — re-run `make relay-fly-scale` after every deploy/rebuild
> `make relay-fly-deploy` (`fly deploy`) only ever touches the **`primary_region` (fra)** and updates
> machines **in place** — it does NOT spread across regions and does NOT re-spread. Regional spread is the
> **separate** `make relay-fly-scale`, which clones **BOTH** process groups (`relays`=preview+preprod,
> `leios`=:3003) into every region in `RELAY_REGIONS` (default `fra,iad,sjc,sin,nrt,gru`). **A rebuild /
> scale-down collapses the whole fleet to fra-only, and it stays that way across deploys** — a
> single-region relay can't reach the network fast → **Δ>5 propagation losses**. Incident 2026-07-03:
> fra-only survived four deploys unnoticed. Always `make relay-fly-status` after deploying + re-run
> `relay-fly-scale` if any region is missing a group. (`scale.sh` is idempotent.)

> **The multi-network 256 MB relay is the current `cloud/relay-fly`.** One JVM serves every network in
> `RELAY_NETWORKS` (preview + preprod) on the 4-port model, with bodies off-heap via `body-store=disk`
> so the heap stays tiny on a 256 MB box. Deploy with `make relay-fly-deploy` + `make relay-fly-scale`.
> **Stay on the 256 MB tier** — bump to 512 MB only on a *proven* OOM, never by default. (History: this
> superseded the earlier single-network 512 MB relay; design in
> [multi-network-relay.md](../plan/multi-network-relay.md).)

> **Owner-gated.** `fly apps create` / IP allocation / `deploy` create billed, public infrastructure —
> run these yourself (or explicitly authorise). The agent does not run them.

## 0. Prerequisites

- `flyctl` authenticated to your org (`fly auth login`); `nix develop` for the build.
- Auth credentials: **preview** (`wallet/preview/relay-auth.{skey,cert}`, pool-cold-vkey
  `271e1e53…` — done) and **preprod** (mint per [relay-auth-keygen.md](relay-auth-keygen.md), AK2).

## 1. Create the app

```sh
fly apps create bean-relays            # one app, all networks (machines are multi-network)
```

## 2. Allocate IPs (the stable address the producers + peers reach)

```sh
fly ips allocate-v6 -a bean-relays     # free
fly ips allocate-v4 -a bean-relays     # $2/mo — the anycast IPv4 the darwin-2 producers DIAL
```

The IPv4 is anycast: each darwin-2 producer reaches the **nearest** machine for its network port; that
machine becomes that network's ingress and the swarm diffuses to the rest.

## 3. Configure `cloud/relay-fly/fly.toml` (after MN5)

Non-secret only — the relay holds **public** material (pool cold vkeys), no fly secrets needed.

```toml
app = "bean-relays"
primary_region = "fra"
[env]
  RELAY_NETWORKS         = "preview,preprod"
  PREVIEW_LISTEN         = "3001"   # fan-out (peers fetch)
  PREVIEW_UPSTREAM_LISTEN= "4001"   # the preview producer dials here
  PREVIEW_POOL_COLD_VKEY = "271e1e538b13987664e30c176fbcdc30e36986197f275085f095277cb3182f03"
  PREPROD_LISTEN         = "3002"
  PREPROD_UPSTREAM_LISTEN= "4002"
  PREPROD_POOL_COLD_VKEY = "<preprod pool cold vkey>"
  SWARM                  = "true"   # join the diffusion swarm (header-gossip + on-demand bodies)
  BODY_STORE             = "disk"   # off-heap bodies on /data — keeps the 256 MB heap tiny
  JVM_XMX                = "160m"   # 256-box tuned (sentry tuning in entrypoint.sh)
# four raw-TCP services — two fan-out + two upstream-listen:
[[services]]
  protocol = "tcp"
  internal_port = 3001
  auto_stop_machines = "off"
  min_machines_running = 1
  [[services.ports]]
    port = 3001
# … repeat [[services]] for 3002, 4001, 4002 …
[[vm]]
  size = "shared-cpu-1x"
  memory = "256mb"
```

## 4. Deploy

```sh
nix develop -c make relay-fly-deploy   # builds the crypto-free bundle (dist-relay) + fly deploy
```

## 5. Point the darwin-2 producers at the relay (topology i)

On darwin-2, add `--relay <relay-ipv4>:<upstream-listen> --relay-auth-skey … --relay-auth-cert …` to
each node:

```sh
# preview node:
--relay <relay-ipv4>:4001 \
  --relay-auth-skey wallet/preview/relay-auth.skey --relay-auth-cert wallet/preview/relay-auth.cert
# preprod node:
--relay <relay-ipv4>:4002 \
  --relay-auth-skey <preprod>/relay-auth.skey --relay-auth-cert <preprod>/relay-auth.cert
```

Transfer the `relay-auth.skey`/`.cert` to darwin-2 over a secure channel; they stay on the producer.

## 6. Verify

```sh
nix develop -c make relay-fly-logs     # watch for, per network:
#   🔗 relay: authenticated producer dialed in (<producer-ip>) — following
#   📡 relay peer connected: <real peer ip>        (peers fetching on 3001 / 3002)
nix develop -c make relay-fly-mem      # RSS must stay < 150 (the 256-box kill line) — MN6 gate
```

An impostor on an upstream-listen port is dropped (`🛑 … failed auth`). Cross-check a peer syncs the
preview chain on 3001 and the preprod chain on 3002.

## 7. Scale across regions

```sh
nix develop -c make relay-fly-scale RELAY_REGIONS=fra,ams,lhr,ord,iad,sjc,gru,jnb,bom,sin,nrt,syd
```

Each new 256 MB machine runs both networks; the per-network swarms mesh them automatically via
`<FLY_APP_NAME>.internal` (W8). A producer reaches the nearest ingress per network; bodies flow on
demand through the mesh, so intra-swarm bandwidth stays minimal.

## Rollback

`fly apps destroy bean-relays` (or scale to 0). The producers keep their other relays / direct
diffusion; nothing on the producer side depends on the fly app being up.
