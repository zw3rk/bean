# bean-sentry on fly.io

Deploy edge capture agents to fly.io and validate the public inbound mempool path.

The current `fly.toml` is **inbound-capable**: it exposes raw TCP ports for preview `3001`, preprod
`3002`, and mainnet `3000`, advertises the Fly IPs, and uses the `global-dedup` profile so captured
transaction bodies are uploaded through the Cloudflare coordinator into R2. The production mempool
feed is the distributed sentry fleet: peers dial sentry inbound ports and push TxSubmission2 traffic;
a controlled `cardano-node` that dials one of those ports via `localRoots` is only the deterministic
single-peer harness.

`flyctl` comes from nix (`make sentry-fly-*`); `fly deploy` builds the `Dockerfile` on fly's remote
builder, so **no local docker** is needed.

## Prereqs
- The **coordinator** deployed (its URL + `AUTH_TOKEN`) — see `../coordinator-cf`.
- `fly auth login` once.

## Deploy
```bash
# 1. one-time: pick a globally-unique app name + region, then create the app
fly apps create bean-sentry                     # then set the same name in fly.toml ([app])
#    edit fly.toml: primary_region, SENTRY_COORDINATOR_URL (+ SENTRY_PEERS / network if not preview)
#    NOTE: the LIVE app is still `bean-sentry-preview`; renaming to `bean-sentry` is a migration
#    (fly has no in-place rename) — see lode/runbooks/bean-sentry-rename-migration.md.

# 2. the coordinator token as a SECRET (never in fly.toml)
nix develop ../..#sentry-fly -c fly secrets set SENTRY_COORDINATOR_TOKEN=<AUTH_TOKEN> -a bean-sentry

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

## Validate runtime health
```bash
make sentry-fly-logs   # expect "🛰  bean-sentry up", handshake_complete, in=<peers>, captures — and NO restarts
make sentry-fly-mem    # peak bytes the cgroup has used; ÷ 1048576 = MB. <~230 MB & stable ⇒ 256 is enough
```
- The JVM is tuned for 256 MB in `entrypoint.sh` (SerialGC, `-Xmx96m`, capped metaspace/code-cache,
  `-Xss512k`, `-XX:+ExitOnOutOfMemoryError`). Measured heap in a live run was ~16 MB, so this *should*
  fit — but the JVM's non-heap floor is the unknown this trial settles.
- **If it OOMs** (logs show a restart / `ExitOnOutOfMemoryError`, or `memory.peak` pins at ~256 MB):
  bump `memory = "512mb"` in `fly.toml` and `make sentry-fly-deploy` again. (Try `-Xmx64m` first if
  you want to squeeze 256 a bit harder.)
- Events upload to the configured collector when `SENTRY_COLLECTOR_URL` and
  `SENTRY_COLLECTOR_TOKEN` are set; otherwise inspect local spool files with
  `fly ssh console -C "head /data/out/events.jsonl"`. Bodies go to R2 via the coordinator — watch the
  bucket fill under `raw/<network>/…`.

## After it's proven
- Verify the **ingest** has ClickHouse, Chain Hub, coordinator, and tokens configured so events flow
  to ClickHouse and pending-order overlays reach `/v1/stream`.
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
  [`lode/runbooks/sentry-mempool-feed.md`](../../lode/runbooks/sentry-mempool-feed.md)): N2N
  tx-submission is directional — the **dialer pushes** its mempool and the **acceptor receives**.
  Production evidence should come from the distributed sentry fleet plus Cloudflare collector/R2
  artifacts. For a deterministic fallback proof, configure a controlled mainnet `cardano-node` with a
  `localRoots` access point of Fly IPv4 `137.66.56.242`, port `3000`, `advertise: false`,
  `trustable: true`, and `valency: 1`. The heartbeat should then show `in=1+`, `tx_id_seen`,
  `tx_body_seen`, and body upload counters increasing.
