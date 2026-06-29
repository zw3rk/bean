# cardano-bean light relay on fly.io

A datacenter **fan-out relay** for a NAT'd bean producer. It follows ONE upstream (the producer),
caches a `k + margin` header window + a block-body LRU, and serves chain-sync / block-fetch to many
public peers from a fast uplink — and forwards inbound peer txs back up to the producer. It runs
`bin/node-app --relay-mode`, which routes to `RelayMain` **before** any native-crypto load: the relay
validates nothing, holds no keys/ledger/mempool, and needs **no native libs** (a plain `25-jre` image).
It is the proper successor to the per-port socat/SSH forwarder. Design:
`lode/research/networking/light-relay-design.md`; deploy: `lode/runbooks/light-relay-deploy.md`.

`flyctl` comes from nix (`make relay-fly-*`, reusing the `sentry-fly` devShell); `fly deploy` builds the
`Dockerfile` on fly's remote builder, so **no local docker** is needed. One relay app == one network
(single upstream, single fan-out port): preview → `:3001`, preprod → `:3002`.

## Reaching the upstream producer (pick ONE)
The producer is NAT'd, so the relay must have a path to it. Set `UPSTREAM` in `fly.toml` accordingly:

- **(i) WireGuard peer fly↔producer.** Bring up a WG link from this machine to the producer and point
  `UPSTREAM` at the producer's WG IP:port (`10.2.0.4:3001`). The relay dials the producer.
- **(ii) Producer-dials-relay (ADR-0017 topology (i)).** bean serves N2N **responders on its outbound
  connection**, so the producer dials THIS relay and the relay follows back over that same connection.
  `UPSTREAM` then points at wherever the relay can reach bean (e.g. the local endpoint the dial-in
  terminates at).

## Deploy
```bash
# 1. one-time: pick a globally-unique app name + region, then create the app
fly apps create bean-relay-preview              # then set the same name in fly.toml ([app])
#    edit fly.toml: primary_region, NETWORK, LISTEN, and UPSTREAM (replace the placeholder)

# 2. allocate a dedicated (anycast) IP for the public fan-out listener
nix develop ../..#sentry-fly -c fly ips allocate-v6 -a bean-relay-preview   # free
nix develop ../..#sentry-fly -c fly ips allocate-v4 -a bean-relay-preview   # $2/mo (if peers need v4)

# 3. build the crypto-free bundle + image + deploy (from the repo root)
make relay-fly-deploy
```

## Validate + operate
```bash
make relay-fly-logs    # expect "🛰  bean light relay …", then "📡 relay peer connected: <REAL-IP>" (not 127.0.0.1)
make relay-fly-mem     # peak (VmHWM) + current (VmRSS) RSS in kB; ÷1024 = MB — should stay bounded
make relay-fly-status  # the fleet's machines + regions
make relay-fly-scale   # one relay per region — clones into any MISSING region (RELAY_REGIONS=…)
```

## Memory + disk notes
- The JVM is tuned for a small VM in `entrypoint.sh` (mirrors the sentry's RCA): SerialGC, explicit
  `-Xmx` (`JVM_XMX`, default `256m`), aggressive `Min/MaxHeapFreeRatio`, capped metaspace/code-cache,
  `-Xss512k`, jemalloc preload, `-XX:+ExitOnOutOfMemoryError`. A fly `512mb` microVM exposes ~460 MiB.
- **Preview/preprod** fit a `512mb` VM with bodies in RAM (the default).
- **Mainnet** (`k=2160`, a much larger body window) wants either `memory = "1gb"` in `fly.toml`, or
  `BODY_STORE = "disk"` (+ optional `BODY_DIR`) so block bodies spill to `/data` — the machine's
  **ephemeral** fs (re-synced on restart, **no paid volume**). Keyed off the `BODY_STORE`/`BODY_DIR`
  env vars; default OFF.
- The relay is **disk-free by default**. `/data` is only used when `BODY_STORE=disk`.
