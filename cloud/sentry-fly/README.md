# bean-sentry on fly.io

Deploy ONE edge agent to fly.io to trial it live — and validate whether the **smallest** VM
(`shared-cpu-1x` / **256 MB**) is enough before paying ~2× for 512 MB.

The agent is **outbound-only** (dials Cardano peers + the coordinator; no inbound), so there are no
`[[services]]` and no public IP. `flyctl` comes from nix (`make sentry-fly-*`); `fly deploy` builds
the `Dockerfile` on fly's remote builder, so **no local docker** is needed.

## Prereqs
- The **coordinator** deployed (its URL + `AUTH_TOKEN`) — see `../coordinator-cf`.
- `fly auth login` once.

## Deploy
```bash
# 1. one-time: pick a globally-unique app name + region, then create the app
fly apps create bean-sentry-preview            # then set the same name in fly.toml ([app])
#    edit fly.toml: primary_region, SENTRY_COORDINATOR_URL (+ SENTRY_PEERS / network if not preview)

# 2. the coordinator token as a SECRET (never in fly.toml)
nix develop ../..#sentry-fly -c fly secrets set SENTRY_COORDINATOR_TOKEN=<AUTH_TOKEN> -a bean-sentry-preview

# 3. build the bundle + image + deploy (from the repo root)
make sentry-fly-deploy
```

### Production alternative: the prebuilt nix image (GHCR)
`make sentry-fly-deploy` uses the local `Dockerfile` (fly's remote builder) — simplest for a trial.
For releases, the `.github/workflows/bean-sentry-release.yml` workflow builds the **nix
`bean-sentry-image`** on a `bean-sentry-<ver>` tag and pushes it to **GHCR**, so you can skip the
build entirely:
```bash
fly deploy --image ghcr.io/<owner>/bean-sentry:<ver>
```
(Make the GHCR `bean-sentry` package public, or give fly a GHCR pull token, so fly can pull it.)

## Validate the 256 MB question
```bash
make sentry-fly-logs   # expect "🛰  bean-sentry up", handshake_complete, captures — and NO restarts
make sentry-fly-mem    # peak bytes the cgroup has used; ÷ 1048576 = MB. <~230 MB & stable ⇒ 256 is enough
```
- The JVM is tuned for 256 MB in `entrypoint.sh` (SerialGC, `-Xmx96m`, capped metaspace/code-cache,
  `-Xss512k`, `-XX:+ExitOnOutOfMemoryError`). Measured heap in a live run was ~16 MB, so this *should*
  fit — but the JVM's non-heap floor is the unknown this trial settles.
- **If it OOMs** (logs show a restart / `ExitOnOutOfMemoryError`, or `memory.peak` pins at ~256 MB):
  bump `memory = "512mb"` in `fly.toml` and `make sentry-fly-deploy` again. (Try `-Xmx64m` first if
  you want to squeeze 256 a bit harder.)
- Events spool locally for this trial (no `SENTRY_COLLECTOR_URL`); inspect with
  `fly ssh console -C "head /data/out/events.jsonl"`. Bodies go to R2 via the coordinator — watch the
  bucket fill under `raw/preview/…`.

## After it's proven
- Add the **ingest**: set `SENTRY_COLLECTOR_URL` (+ a secret `SENTRY_COLLECTOR_TOKEN`) so events flow
  to the central pipeline → ClickHouse.
- Fan out: `make sentry-fly-scale` (one sentry per region; the bloom dedups bodies across them —
  capture-once). fly compute is uniformly priced across regions, so spread for ASN/geographic
  diversity, not cost.
- **Capture several networks from one machine** (one JVM, shared coordinator/spool — see
  [`lode/plan/bean-sentry-multi-network.md`](../../lode/plan/bean-sentry-multi-network.md)): set
  `SENTRY_NETWORKS` + a `SENTRY_<NET>_PEERS` per network, and bump the VM to `512mb` (heap scales with
  the VM, so `~256 MB` per network):
  ```toml
  [env]
  SENTRY_NETWORKS = "preview,preprod,mainnet"
  SENTRY_PREVIEW_PEERS = "preview-node.play.dev.cardano.org:3001"
  SENTRY_PREPROD_PEERS = "preprod-node.play.dev.cardano.org:3001"
  SENTRY_MAINNET_PEERS = "backbone.cardano.iog.io:3001"
  [[vm]]
  memory = "512mb"
  ```
  The heartbeat then reports per network: `net[preview:1/10 preprod:2/10 mainnet:3/10]`.
- **Capture the mempool** (see
  [`lode/plan/bean-sentry-componentize.md`](../../lode/plan/bean-sentry-componentize.md)): N2N
  tx-submission is directional — the **dialer pushes** its mempool, the **acceptor receives** — so an
  outbound-only sentry gets blocks but **no transactions**. To capture the mempool the sentry must
  **accept inbound**: allocate IPs (`fly ips allocate-v6` free; `fly ips allocate-v4` $2/mo), add a
  raw-TCP `[[services]]` per inbound port, and set `SENTRY_<NET>_INBOUND_PORT` + `SENTRY_ADVERTISE_V4`
  /`SENTRY_ADVERTISE_V6` (advertised over PeerSharing so peers discover + dial us). The heartbeat then
  shows `in=<inbound peers>` per network. Getting peers to dial in is best-effort (PeerSharing
  trickle); the reliable feed is a cardano-node you control pointed at us via `localRoots`, or
  registering as a pool relay.
