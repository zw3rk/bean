---
type: Report
title: "CNT/DEX remaining work packages - 2026-07-01"
---

# CNT/DEX remaining work packages - 2026-07-01

Scope: concrete work packages for the remaining CNT/DEX follow-up lanes after reconciling the
production mempool model. This report is a todo surface, not evidence that any production gate is
closed. Do not claim new public DEX rows, deterministic mempool proof, live pending/filled proof,
deploy completion, source authority, or explicitly accepted inferred deployed-script coverage until the
acceptance artifacts below are archived.

Primary references:

- [Runbook - feed the bean-sentry mempool](../runbooks/sentry-mempool-feed.md) is the durable source
  for the production sentry fleet plus Cloudflare collector/R2 mempool path.
- [bean-cnt-dex-analytics](../plan/bean-cnt-dex-analytics.md) remains the master todo ledger.
- [Kalxas TapTools-plus roadmap](../plan/kalxas-taptools-plus-roadmap.md) and
  [TapTools-plus comparison research](../research/dex/taptools-plus-kalxas-comparison.md) remain the
  product-scope inputs for which CNT/DEX lanes are only the first data-product slice.
- [Next DEX worker batch - 2026-06-30](2026-06-30-next-dex-worker-batch.md) has command shapes for
  the earlier split; this report supersedes it for current package order.

## Current production input map

Known or expected existing inputs:

- `idx.kalxas.com` has been probed from this branch and returned:
  `/srv/bean-index/fg/mainnet-lsm-idx`, `/srv/bean-index/fg/mainnet-lsm-idx/tip`,
  `/srv/bean-index/fg/mainnet-fg.db`, `/srv/bean-index/cip26-registry/mappings`, and ClickHouse reach
  to `http://10.0.40.1:8123`.
- `cloud/sentry-fly/fly.toml` records the non-secret sentry fleet shape: mainnet inbound `3000`,
  advertised Fly IPs, `SENTRY_PROFILE=global-dedup`,
  `SENTRY_COORDINATOR_URL=https://coordinator.kalxas.com`, and
  `SENTRY_COLLECTOR_URL=https://intel.kalxas.com/`.
- Public API base is `https://sentry-api.kalxas.com`. Current alpha public row DEXes are
  `MINSWAP_V1,MINSWAP_V2,SUNDAESWAP_V3,WINGRIDERS_V2`; WingRiders coverage is the V2
  constant-product row set only, with no stableswap or unproven-variant claim.

Still missing as explicit operator inputs or evidence:

- SSH/secret access to `ingest.kalxas.com` / `intel.kalxas.com` to inspect collector, sentry-ingest,
  ChainHub token, and live logs.
- Cloudflare credentials for `coordinator.kalxas.com`, `bean-sentry` R2, and `sentry-api.kalxas.com`
  deploy/status evidence.
- Fly credentials for sentry fleet logs/secrets, unless an operator exports a redacted evidence bundle.
- A dated `SENTRY_COLLECTOR_R2_EVIDENCE` bundle proving live mainnet tx bodies through the
  sentry -> collector -> coordinator -> R2 -> ClickHouse -> public API path.
- Source-authority manifests or explicitly accepted inferred deployed-script manifests for
  Splash/Spectrum and VyFinance. Inferred manifests must be labeled inferred, not source authority.
- A dated TapTools-plus reconciliation artifact that maps the accepted CNT/DEX packages back to the
  roadmap and comparison research, so TapTools parity gaps are not mistaken for closed CNT/DEX gates.

## Package 0 - branch and gate preflight

Goal: confirm the branch and local environment before starting any operator lane.

Steps:

1. Rebase `work/cnt-dex-followups` onto current `master`; no merge commits.
2. Run:
   ```sh
   git rev-list --left-right --count master...HEAD
   git rev-list --count --merges master..HEAD
   git diff --check
   bash scripts/lode-check.sh
   bash scripts/lode-index.sh --check
   scripts/cnt-dex-gate-preflight.sh --out=lode/reports/<run>/preflight.properties
   ```
3. Record which lanes are ready or blocked in the package report for that run.

Acceptance:

- `master...HEAD` is `0 N`.
- merge count is `0`.
- lode/docs checks pass.
- No blocked lane is started without its named input.

## Package 1 - collector/R2 mempool evidence bundle

Goal: prove the production sentry fleet already feeds mempool bodies through Cloudflare collector/R2.
This replaces the older assumption that a local `cardano-node` socket is required.

Start inputs:

- Fly/sentry operator access or a redacted sentry-fleet log export.
- Ingest/collector access for `intel.kalxas.com` or a redacted collector log export.
- Cloudflare/R2 access or a redacted coordinator/R2 proof export.
- ClickHouse read access.
- Public API base.
- Evidence directory, e.g. `lode/reports/collector-r2-mempool-<run-id>/`.

Steps:

1. Archive redacted sentry fleet config proving:
   - `profile=global-dedup`;
   - `coordinator.url=https://coordinator.kalxas.com`;
   - mainnet inbound port is enabled;
   - collector URL is `https://intel.kalxas.com/`;
   - sensor ids / regions are recorded without leaking secrets.
2. Capture sentry logs or counters for a bounded window:
   - `in=1+` on mainnet;
   - increasing `tx_id_seen`;
   - increasing `tx_body_seen`;
   - increasing body upload / `bodies[up]` counters;
   - no sustained coordinator upload failures.
3. Capture collector/ingest evidence:
   - accepted `/v1/ingest/batch` traffic from sentries;
   - recent ClickHouse `sentry.events` rows for `event_kind in ('tx_id_seen','tx_body_seen')`;
   - sample `raw_object_key=raw/mainnet/tx/<tx_id>` values from `tx_body_seen`.
4. For at least two tx ids with `tx_body_seen`, fetch:
   ```sh
   curl -fsS "https://coordinator.kalxas.com/v1/bodies/mainnet/tx/<tx_id>" \
     -o bodies/mainnet/<tx_id>.cbor
   shasum -a 256 bodies/mainnet/<tx_id>.cbor
   ```
   Record HTTP status, byte count, SHA-256 digest, and UTC `fetched_at` in `coordinator-fetches.tsv`.
5. Run public evidence:
   ```sh
   scripts/public-mempool-recheck.sh \
     --network=mainnet \
     --api-base=https://sentry-api.kalxas.com \
     --out-dir=<evidence-dir>/public-mempool \
     --require-rows \
     --require-body
   ```
6. Set `SENTRY_COLLECTOR_R2_EVIDENCE=<evidence-dir>` and rerun:
   ```sh
   CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
   WORKER_VERSION=<current-worker-version> \
   SENTRY_COLLECTOR_R2_EVIDENCE=<evidence-dir> \
   scripts/cnt-dex-gate-preflight.sh --require-lane=mempool
   ```

Acceptance:

- Evidence bundle exists and is redacted.
- `tx_id_seen` and `tx_body_seen` are recent on mainnet.
- `GET /v1/bodies/mainnet/tx/<tx_id>` returns `200` for sampled tx ids.
- Public `/v1/mempool?network=mainnet` has at least one fresh `have_body=1` row.
- `mempool_feed_mode=sentry_collector_r2` in preflight output.

Fallback:

- If the fleet cannot produce dated inbound evidence, use the controlled-node harness in
  [sentry-mempool-feed](../runbooks/sentry-mempool-feed.md). That harness is acceptable evidence only
  for a reproducible single-peer feed; it is not a production dependency.

## Package 2 - live pending/filled DEX order proof

Goal: prove the real-time overlay path from captured mempool body to decoded pending order to filled
reconciliation.

Start inputs:

- Package 1 accepted.
- `STREAM_INGEST_TOKEN` / `chainhub.token` match, or a documented running poll path that can surface
  pending events.
- Production Minswap V2 pool-pair endpoint, e.g. `http://<bean-index>/dex/minswap-v2/pool-pairs`.
- Public stream access: `https://sentry-api.kalxas.com/v1/stream?network=mainnet`.

Steps:

1. Verify sentry-ingest runtime config has:
   ```properties
   chainhub.url = https://sentry-api.kalxas.com
   chainhub.token = <same as STREAM_INGEST_TOKEN>
   coordinator.url = https://coordinator.kalxas.com
   dex.minswap.v2.pool.pairs.url = http://<bean-index>/dex/minswap-v2/pool-pairs
   ```
2. Archive the pool-pair snapshot used for decode:
   ```sh
   curl -fsS "$MINSWAP_V2_POOL_PAIRS_URL" -o minswap-v2-pool-pairs.json
   ```
3. Capture public SSE while Package 1 traffic is live:
   ```sh
   timeout 1800 curl -Ns \
     "https://sentry-api.kalxas.com/v1/stream?network=mainnet" \
     > stream-frames.txt
   ```
4. For one pending order:
   - archive the `pending_order` event with `status:"pending"`;
   - archive tx body CBOR and coordinator fetch proof;
   - record `network`, `dex`, `tx_id`, `output_index`, `coin`, and non-empty `intent`.
5. For the corresponding filled event:
   - archive the later spending tx body;
   - prove it consumes `<pending_tx_id>#<output_index>`;
   - archive the `pending_order` event with `status:"filled"`.
6. Capture browser evidence that the pending row is replaced by filled with decoded intent, body status,
   and timestamps.

Acceptance:

- One real mainnet pending event and one filled event are archived.
- Pending and filled events match on `network`, `dex`, `tx_id`, `output_index`, and `coin`.
- Filled event is tied to a later spending tx.
- Browser/UI proof shows the replacement.

## Package 3 - Minswap V2 runtime deploy and proof

Goal: prove production sentry-ingest is running the Minswap V2 pool-pair resolver used for decoded
pending intents.

Start inputs:

- Bean-index endpoint serving `/dex/minswap-v2/pool-pairs`.
- Sentry-ingest deploy/restart authority.
- Package 1 or controlled harness traffic.

Steps:

1. Verify `bean-index` endpoint:
   ```sh
   curl -fsS "http://<bean-index>/dex/minswap-v2/pool-pairs" -o minswap-v2-pool-pairs.json
   ```
2. Confirm `pair_count > 0`, a current tip, and no stale/ambiguous context in the resolver logs.
3. Deploy or verify sentry-ingest bundle containing `CachedMinswapV2PoolPairResolver`.
4. Archive runtime config and logs showing cache refresh.
5. Use Package 2 evidence to prove decoded V2 intent on a live mainnet pending order.

Acceptance:

- Pool-pair endpoint is reachable from sentry-ingest.
- Resolver cache is fresh.
- Live pending order has decoded Minswap V2 intent when applicable.

## Package 4 - WingRiders V2 public coverage

Goal: preserve accepted `WINGRIDERS_V2` constant-product public row coverage and fail future reruns if
the off-heap export/load/public evidence regresses.

Start inputs:

- `MAINNET_IMMUTABLEDB=/srv/bean-index/fg/mainnet-fg.db` or existing raw export.
- `CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/`.
- Worker/static deploy credentials if public Worker changes are needed.
- `WORKER_VERSION`.

Steps:

1. Dry-run guarded backfill:
   ```sh
   scripts/wingriders-v2-backfill-load.sh \
     --network=mainnet \
     --immutabledb=/srv/bean-index/fg/mainnet-fg.db \
     --raw-out-dir=<raw> \
     --filtered-dir=<filtered> \
     --dry-run
   ```
2. Run export/filter/load with staged ClickHouse promotion.
3. Run operational evidence:
   ```sh
   CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
   scripts/dex-cnt-operational-evidence.sh \
     --network=mainnet \
     --api-base=https://sentry-api.kalxas.com \
     --out-dir=<evidence-dir> \
     --worker-version=<WORKER_VERSION> \
     --require-dex=WINGRIDERS_V2
   ```
4. Only after public evidence exists, run the claim step in `wingriders-v2-backfill-load.sh`.

Acceptance:

- Non-empty WingRiders pool/swap rows.
- ClickHouse promotion verified.
- `/v1/dex/coverage.public_row_dexes` includes `WINGRIDERS_V2`.
- Public WingRiders route samples are non-empty.
- Label audits and dashboard evidence pass.

## Package 5 - recurring CNT/CIP-26 reload health

Goal: make CNT/CIP-26 health repeatable, not a one-off successful load.

Start inputs:

- `CIP26_REGISTRY_MIRROR=/srv/bean-index/cip26-registry`.
- `MAINNET_OFF_HEAP_INDEX=/srv/bean-index/fg/mainnet-lsm-idx`.
- `CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/` or ClickHouse client args.
- Public API base and evidence output path.

Steps:

1. Refresh or verify registry mirror provenance:
   ```sh
   scripts/cip26-registry-refresh.sh /srv/bean-index/cip26-registry
   ```
2. Reload CNT/CIP-26:
   ```sh
   scripts/cip26-cnt-reload.sh \
     --network=mainnet \
     --registry-mirror=/srv/bean-index/cip26-registry \
     --skip-registry-refresh \
     --off-heap-index=/srv/bean-index/fg/mainnet-lsm-idx \
     --out-dir=<evidence-dir> \
     --public-api-base=https://sentry-api.kalxas.com \
     -- --host <clickhouse-host> --user <loader-user>
   ```
3. Run:
   ```sh
   scripts/cip26-public-evidence.sh --network=mainnet --api-base=https://sentry-api.kalxas.com
   scripts/cnt-label-audit.sh --network=mainnet --api-base=https://sentry-api.kalxas.com
   ```

Acceptance:

- Registry provenance archived.
- `cip26_rows > 0`.
- Staged promotion verified.
- HOSKY/top-CNT evidence remains labelled.
- Public `/v1/cnt/*` evidence archived.

## Package 6 - Worker/static deploy evidence

Goal: prove the public Worker/static bundle and status metadata match the claimed code.

Start inputs:

- Cloudflare deploy/read credentials.
- Concrete `WORKER_VERSION`, git SHA, build ID, deployed timestamp.
- ClickHouse read access.
- Screenshot command if UI screenshot is required.

Steps:

1. Deploy or verify the Worker/static bundle.
2. Run:
   ```sh
   CLICKHOUSE_HTTP_URL=http://10.0.40.1:8123/ \
   scripts/dex-cnt-operational-evidence.sh \
     --network=mainnet \
     --api-base=https://sentry-api.kalxas.com \
     --out-dir=<evidence-dir> \
     --worker-version=<WORKER_VERSION> \
     --require-observatory-screenshot \
     --observatory-screenshot-cmd=<screenshot-cmd>
   ```
3. Include `--require-dex=<DEX>` or `--require-orderbook-dex=<DEX>` only for protocols with accepted
   public evidence.

Acceptance:

- `/v1/status` has parseable git/build metadata.
- `/v1/status` and `/v1/dex/coverage` agree.
- Required route samples are non-empty.
- Label audits pass.
- HTML or screenshot evidence is archived.

## Package 7 - full-index real-vector audits

Goal: produce real vectors before assigning implementation workers for residual protocol gaps.

Start inputs:

- Complete mainnet off-heap/LSM index, expected at `/srv/bean-index/fg/mainnet-lsm-idx`.
- Ability to run Gradle audits on the machine with the index or equivalent mounted path.

Steps:

1. Export:
   ```sh
   IDX=/srv/bean-index/fg/mainnet-lsm-idx
   RUN=$(date -u +%Y%m%dT%H%M%SZ)
   ```
2. Run the fail-closed audit matrix from
   [Next DEX worker batch](2026-06-30-next-dex-worker-batch.md#full-index-and-authority-gated-worker-assignments),
   including:
   - `sundaeV3OrderAudit --require-record-order`;
   - `sundaeV3PoolSpendAudit --require-non-swap-order --require-after-pool-context`;
   - Muesli AMM one-side deposit;
   - Muesli order-book fill/cancel;
   - GeniusYield fill/cancel;
   - Splash/Spectrum consumed orders. The review-fix rerun is archived in
     [cnt-dex-review-fixes-20260701T211032Z/full-index-rerun-a5dd466b9](cnt-dex-review-fixes-20260701T211032Z/full-index-rerun-a5dd466b9/README.md);
     it completed with same-transaction consumed-order proof tx
     `288aec8730058f84820497aa8647018031c8f06fb182260ec950b08a309dc13d`. Use it as input for
     follow-up fixture/decoder work, not as public coverage.
3. Archive JSON artifacts under `lode/reports/`.

Acceptance:

- Positive JSON artifacts exist for any implementation worker that starts.
- Failed audits remain blockers with exact missing counts.
- No synthetic-only worker starts without a positive real-vector artifact.

## Package 8 - Splash/Spectrum and VyFinance source authority or inferred manifests

Goal: prevent public registration from relying on guessed credentials or screenshots.

Start inputs:

- Primary deployed-source/hash mapping, signed operator manifest, audit appendix, equivalent durable
  authority, or an explicitly accepted inferred deployed-script manifest for Splash/Spectrum and
  VyFinance.

Steps:

1. Prefer source authority from protocol teams or primary repos.
2. If source authority is unavailable, produce a chain-derived inferred manifest and label it
   `inferred`, not source authority.
3. Map live credentials/policies/scripts to source artifacts or inferred evidence.
4. Archive manifests and verification commands under `lode/reports/`.
5. Update protocol research docs only after the mapping policy is reviewable.

Acceptance:

- Exact live credentials map to source/deployed artifacts or accepted inferred evidence.
- Source or inferred manifests are durable and reviewable.
- No public DEX registration happens before this gate passes with a clear `source` or `inferred`
  label.

## Package 9 - TapTools-plus roadmap reconciliation

Goal: carry the TapTools research into the CNT/DEX landing record without conflating broad
TapTools-plus product parity with the narrower CNT/DEX evidence gates.

Start inputs:

- [Kalxas TapTools-plus roadmap](../plan/kalxas-taptools-plus-roadmap.md).
- [TapTools-plus comparison research](../research/dex/taptools-plus-kalxas-comparison.md).
- Accepted evidence from Packages 1-8.
- Current public API status/coverage outputs and route samples.

Steps:

1. Create `lode/reports/taptools-plus-reconciliation-<run-id>/`.
2. Build a table from the roadmap milestones that separates:
   - covered by accepted CNT/DEX packages;
   - implemented locally but not publicly accepted;
   - still blocked on source authority, full-index vectors, or production deploy evidence;
   - out of CNT/DEX scope and still owned by later TapTools-plus roadmap milestones.
3. For DEX/token rows that claim coverage, attach the exact evidence artifact:
   - public status and coverage JSON;
   - route samples;
   - ClickHouse/export promotion evidence;
   - decoder/source authority report;
   - UI screenshot or HTML evidence when the roadmap expects a user-facing surface.
4. Update [bean-cnt-dex-analytics](../plan/bean-cnt-dex-analytics.md) with one checked historical
   entry for the reconciliation run and leave exactly one unchecked todo for each remaining
   TapTools-derived gap.
5. Update [Kalxas TapTools-plus roadmap](../plan/kalxas-taptools-plus-roadmap.md) only for factual
   state changes backed by artifacts. Do not mark broad TapTools-plus parity complete from CNT/DEX
   coverage alone.

Acceptance:

- The reconciliation report links every accepted CNT/DEX claim to an artifact.
- Remaining TapTools-plus gaps are explicit and not duplicated across lode todo surfaces.
- Current public DEX rows remain stated exactly; WingRiders V2 constant-product rows are accepted, but
  WingRiders stableswap/unproven variants, MuesliSwap, GeniusYield, Splash/Spectrum, and VyFinance are
  not marked public unless their package gates passed.
- The roadmap still distinguishes read-only analytics from swaps/trading and wallet-secret handling.

## Package 10 - final linear landing

Goal: land only accepted work and evidence.

Steps:

1. Ensure all accepted package commits are present.
2. Rebase onto current `master`.
3. Run:
   ```sh
   git status --short
   git rev-list --left-right --count master...HEAD
   git rev-list --count --merges master..HEAD
   git diff --check
   bash scripts/lode-check.sh
   bash scripts/lode-index.sh --check
   ```
4. Run focused Gradle/Worker tests for any touched subsystem.
5. Fast-forward only; no merge commits.

Acceptance:

- Worktree clean.
- `master...HEAD = 0 N`.
- merge count `0`.
- Required docs/tests/public evidence passed.
