---
type: Runbook
title: "Runbook - feed the bean-sentry mempool"
---

# Feed the bean-sentry mempool

> **Design principle — capture ALL traffic; integrity is VERIFY-AND-FLAG, never reject (owner directive,
> 2026-07-16).** The fleet's purpose is to capture **all** network traffic — including **invalid,
> malformed, and malicious** bodies — for later **forensic analysis**. Never gate *capture* on validity or
> on a content-hash match: dropping a mismatched/poisoned body would discard exactly the adversarial data
> forensics needs. The 2026-07-15 review's CLOUD-01/D2/D3 "content-address integrity" fix is therefore
> **reframed to separate _captured_ from _trusted_**: still capture everything, but compute each body's
> Cardano identity (tx-id = `Blake2b256(body)` / block-header hash — *not* a raw SHA-256) and record a
> `verified` bit (or a quarantine namespace); only the **trusted-serving paths** (`getBody`,
> `/v1/block-contents`, `/v1/tx-detail`, `/v1/mempool`, the ClickHouse `populateScriptRegistry` cron)
> consume `verified = true`, and first-writer-wins must not let an unverified body shadow the later
> verified one. This closes the R2-poisoning gap without breaking the capture-all mission. Anchors:
> `cloud/coordinator-cf/src/worker.ts` (`putBody`/`claim`), `RawObject`/`IngestServer`/`LocalFsObjectStore`.

> **Design principle — the sentry does NO incoming validation; it accepts ANY transaction (owner
> directive, 2026-07-17).** The capture agent MUST accept and record *every* tx it is offered off the
> wire — **valid, invalid, malformed, conflicting, double-spending, spoofed-txid, or outright
> adversarial** — with **no acceptance gate of any kind**. This is deliberate and load-bearing:
> adversary nodes try to diffuse malformed/invalid txs into the network, and capturing exactly those is
> the *point* of the sentry (a full, honest picture of the mempool as it really is on the wire).
> Validation is a **separate, downstream, FLAG-only** concern (`sentry-validator` /
> `sentry-dryrun-validator` → `tx_validation_result`); it never gates capture. Enforced in code — do not
> regress: `CapturingTxConsumer.hasTx` never rejects an announced txid and swallows every policy/sink
> error ("never let a policy hiccup abort capture"); `enforceReturnedTxBinding()` returns **`false`** so
> "adversarial / malformed / spoofed-txid bodies" reach `receive()`; `receive()` captures even an
> **undecodable** tx (spool fallback, `decodeStatus="undecodable"`, `VerifyStatus.UNKNOWN` — no verdict
> at capture). The coordinator's verify-at-ingest is **content-address integrity only** (does the body
> hash to its claimed id), never a validity check, and it returns **200** for a mismatch (routing it to
> `quarantine/`, still captured) — so it too never drops a tx. Never add an incoming validity/allow-list
> filter to the sentry inbound path.
>
> **Verified vs captured is byte-exact, so nothing legitimate is mis-quarantined (evidence, 2026-07-17).**
> The coordinator recomputes the tx-id / block-hash in TypeScript to route canonical-vs-quarantine; a
> divergence from bean's Java would false-quarantine a real tx. It does not: over **540 real captured
> bodies from live R2** — **500/500 txs** (`txIdOf` ≡ `ConwayTx.txId`) and **40/40 blocks** (`blockIdOf`
> ≡ `BlockView.headerHash`), across preprod/preview/leios/mainnet — **zero divergence**. So an honest
> body always lands in `raw/` (canonical); `quarantine/` holds only genuine mismatches; and the
> worst-case for a future exotic CBOR shape is fail-closed-**to-quarantine (retained)**, never dropped.

**Why.** N2N TxSubmission2 is directional: the dialer pushes its mempool and the acceptor receives
(see [bean-sentry-componentize](../plan/bean-sentry-componentize.md)). The production goal is a
distributed sentry fleet: multiple sentries in different regions accept inbound TxSubmission2 traffic,
publish body-capture counters, and feed the public mempool/pending-order surfaces.

A controlled `cardano-node` remains useful as a deterministic harness: point it at a sentry inbound
port when the fleet has no dated inbound evidence yet, or when you need a reproducible single-peer
test. It is not a production dependency for distributed sentry collection.

**One well-connected node ≈ most of the network mempool** (mempools converge). A few nodes in
different places also catch the fleeting/conflicting txs that never reach a block.

## Production topology - do not rediscover this

The production mempool body path already exists. It is not "missing cardano-node access"; it is the
distributed sentry fleet plus the Cloudflare collector/coordinator/R2 setup:

```
peer/cardano-node dials sentry inbound
  -> SentryInbound accepts TxSubmission2
  -> CapturingTxConsumer emits tx_id_seen and tx_body_seen
  -> BodyCaptureCoordinator POSTs /v1/bodies/claim
  -> Cloudflare coordinator checks R2 and returns SKIP or a PUT capability
  -> sentry PUTs /v1/bodies/put?key=raw/<network>/tx/<tx_id>&exp=&sig=
  -> coordinator writes R2, updates BloomDO/KV
  -> ClickHouse/API expose /v1/mempool rows with have_body
  -> body proof fetches GET /v1/bodies/<network>/tx/<tx_id>
```

Source anchors:

- [SentryInbound](../../sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/SentryInbound.java)
  documents the directional rule: the dialer pushes its mempool, the sentry acceptor receives it.
- [SentryAgent](../../sentry-agent/src/main/java/com/zw3rk/bean/sentry/agent/SentryAgent.java) wires
  `profile=global-dedup` plus `coordinator.url` into `KnownSet`, `HttpCoordinatorClient`, and
  `BodyCaptureCoordinator`, and starts inbound listeners from per-network inbound ports.
- [CapturingTxConsumer](../../sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/CapturingTxConsumer.java)
  emits `tx_id_seen` for every announcement and, for fetched bodies, emits `tx_body_seen` with
  `raw/<network>/tx/<tx_id>` while submitting the body to the coordinator.
- [BodyCaptureCoordinator](../../sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/BodyCaptureCoordinator.java)
  batches claims and uploads only `UPLOAD` decisions; `SKIP` means the body already exists in R2.
- [HttpCoordinatorClient](../../sentry-protocol/src/main/java/com/zw3rk/bean/sentry/protocol/HttpCoordinatorClient.java)
  speaks `GET /v1/known.bloom`, `POST /v1/bodies/claim`, and PUTs to the returned capability URL.
- [cloud/coordinator-cf worker](../../cloud/coordinator-cf/src/worker.ts) is the Cloudflare implementation:
  R2 `.head()` is authority, `PUT /v1/bodies/put` writes the bucket, and public
  `GET /v1/bodies/<network>/<kind>/<idhex>` reads the bytes back.
- [BodyKeys](../../sentry-event/src/main/java/com/zw3rk/bean/sentry/event/BodyKeys.java) is the JVM
  key contract: `raw/<network>/<kind>/<idHex>` and public suffix `<network>/<kind>/<idHex>`.
- [mempoolRows](../../cloud/sentry-api-cf/src/panels.ts) derives public `/v1/mempool` from ClickHouse
  `tx_id_seen` / `tx_body_seen`; `have_body` is `max(event_kind = 'tx_body_seen')`.

There is no `/v1/mempool/body` route. For tx-body evidence, fetch the coordinator body route:
`GET /v1/bodies/mainnet/tx/<tx_id>`. The Worker block-detail routes fetch block bodies with
`GET /v1/bodies/<network>/block/<hash>`.

## What mempool evidence is for

Do not use the mempool as a prerequisite for historical DEX/CNT totals. Confirmed pool/trade/CNT
analytics come from captured chain history, exports, ClickHouse loads, and public `/v1/dex/*` /
`/v1/cnt/*` evidence.

The mempool feed is needed for the sentry-only real-time layer:

- proving the distributed sentries receive live inbound TxSubmission2 traffic;
- showing public `/v1/mempool` rows with fresh `last_seen`, `size_bytes`, `sensors`, and `have_body`;
- decoding pending DEX orders from captured tx bodies before they are on-chain;
- pushing `pending_order` stream events and later replacing them with `filled` events;
- tying a filled event to the later transaction that spends `<pending_tx_id>#<output_index>`;
- proving body availability through R2 with byte counts and SHA-256 digests;
- measuring first-seen / multi-sensor timing for pending transactions.

## Current expected production inputs

Most durable chain/index inputs are expected on the existing boxes; verify before operating:

- `idx.kalxas.com` should provide `/srv/bean-index/fg/mainnet-lsm-idx`,
  `/srv/bean-index/fg/mainnet-fg.db`, `/srv/bean-index/cip26-registry/mappings`, and ClickHouse reach
  to `http://10.0.40.1:8123`.
- `ingest.kalxas.com` / `intel.kalxas.com` are the collector/ingest side for
  `SENTRY_COLLECTOR_URL=https://intel.kalxas.com/`; obtain operator SSH/secret access to inspect
  systemd logs and tokens.
- Cloudflare owns `coordinator.kalxas.com`, the `bean-sentry` R2 bucket, and `sentry-api.kalxas.com`.
  Obtain `wrangler` credentials and the relevant Worker/R2 tokens from the operator; do not invent
  them or treat absence on a laptop as absence in production.
- The sentry fleet config in [cloud/sentry-fly/fly.toml](../../cloud/sentry-fly/fly.toml) documents the
  non-secret production shape: mainnet inbound `3000`, advertised Fly IPs, `SENTRY_PROFILE=global-dedup`,
  `SENTRY_COORDINATOR_URL=https://coordinator.kalxas.com`, and
  `SENTRY_COLLECTOR_URL=https://intel.kalxas.com/`. Secrets are Fly/Cloudflare/operator inputs.

## Procedure

1. **Prefer collector/R2 fleet evidence when it exists.** For the production path, archive a dated,
   redacted sentry-fleet plus Cloudflare collector/R2 evidence bundle and set
   `SENTRY_COLLECTOR_R2_EVIDENCE=<bundle>`. Older names such as
   `SENTRY_MEMPOOL_FLEET_EVIDENCE` and `SENTRY_FLEET_MEMPOOL_EVIDENCE` appear in historical notes, but
   current `scripts/cnt-dex-gate-preflight.sh` does not read them. The bundle
   should prove which sentries were running, their network/region, inbound TxSubmission2 counters,
   body upload counters, ClickHouse/public-route agreement, R2 body-route availability, and stream/UI
   artifacts. This satisfies the preflight mempool-feed marker without requiring a local stock node.

2. **Use a controlled node only when you need a deterministic single-peer feed.** Pick the network
   and port. The sentry's inbound ports (per `cloud/sentry-fly/fly.toml`
   `[[services]]`): preview `3001`, preprod `3002`, mainnet `3000`. Mainnet uses `3000` to match the
   ZW3RK pool's registered relay port, so the sentry IPs can be added to that DNS round-robin without
   re-registering the relay. Its dedicated fly IPs:
   v4 `137.66.56.242`, v6 `2a09:8280:1::12f:d029:0` (anycast — a dialer reaches the nearest sentry).

3. **Add the sentry as a `localRoot` peer** in your cardano-node's P2P `topology.json` (the node will
   maintain `valency` connections to it, i.e. dial it and push its mempool):
   ```json
   {
     "localRoots": [
       {
         "accessPoints": [ { "address": "137.66.56.242", "port": 3000 } ],
         "advertise": false,
         "trustable": true,
         "valency": 1
       }
     ],
     "publicRoots": [ ... ],
     "useLedgerAfterSlot": -1
   }
   ```
   (Match the node's network to the port — a mainnet node → 3000, preprod → 3002, preview → 3001.)

4. **Restart the node** so it picks up the topology, and watch the sentry:
   ```
   make sentry-fly-logs   # the dialer's region shows in=1 and tx_id_seen / bodies[up] climb within seconds
   ```
   In R2, `raw/<net>/tx/…` then fills with the pushed mempool.

5. **Run the local evidence readiness wrapper before the mainnet proof.** This does not use real
   mainnet traffic; it proves the evidence bundle shape, local body route replay, pending/filled
   stream replay, consumed-output reconciliation, and UI renderer replay are wired together.
   ```
   scripts/pending-order-local-evidence.sh --run-id=<operator-run-id>
   ```
   The wrapper writes `lode/reports/pending-order-local-<run-id>/` by default, including:
   - `tx-body-seen.jsonl` — pending tx body and spending tx body announcements with UTC
     `observed_at` timestamps and `raw/<network>/tx/<tx_id>` object keys.
   - `bodies/<network>/<tx_id>.cbor` — captured body bytes for both transactions.
   - `coordinator-fetches.tsv` — body-route GET evidence with status, byte count, SHA-256 digest,
     and UTC `fetched_at`.
   - `pending-order-posts.jsonl` — pushed pending/filled order events with decoded `intent`.
   - `stream-frames.txt` — captured `event: pending_order` SSE frames.
   - `browser-ui-replay.log` — public mempool-panel replay against the generated evidence.
   - `production-evidence-checklist.md` — local readiness checks plus unchecked production gates.

6. **Attach the production proof package.** For a real mainnet run, copy the local evidence bundle
   shape, but replace the synthetic fixture with live artifacts from the sentry fleet or the
   controlled-node feed and public/UI routes. Do not mark either mainnet gate complete until the
   corresponding live artifact is archived.

## Production evidence checklist

Keep this checklist with the dated production evidence report. The local wrapper may check the local
readiness items in its generated `production-evidence-checklist.md`; the items below stay unchecked
until the production mainnet sentry-fleet or controlled-node run is complete.

- [ ] Deterministic mainnet body-capture proof from the distributed sentry fleet plus Cloudflare
  collector/R2 artifacts, or from a controlled mainnet cardano-node peered to `137.66.56.242:3000`
  (or the current mainnet sentry endpoint), with timestamped sentry logs showing `in=1+` and
  `tx_id_seen`, `tx_body_seen`, and body uploads increasing.
- [ ] Captured production body bytes, SHA-256 digests, and UTC timestamps archived for the pending
  order transaction and the later spending transaction.
- [ ] Production body-route evidence archived for `GET /v1/bodies/mainnet/tx/<tx_id>` with status,
  byte count, digest, and `fetched_at`, matching the captured body artifacts.
- [ ] Live mainnet `pending_order` stream frames archived for the pending event and the filled event.
- [ ] Live mainnet decoded pending order archived with `dex`, `tx_id`, `output_index`, `coin`, and
  non-empty `intent` fields.
- [ ] Live mainnet consumed-output filled reconciliation archived: the filled event is tied to the
  transaction that spends `<pending_tx_id>#<output_index>`.
- [ ] Browser/UI proof archived for mainnet showing the pending/filled overlay, decoded intent, body
  captured state, and timestamps.
- [ ] Live pending/filled proof for a real mainnet DEX order captured end-to-end.

## Notes / gotchas

- In the fleet path, each sentry's view depends on who dials it. Use enough regions/peers to cover
  transient and conflicting txs that may not reach every node.
- **The controlled node pushes its mempool**, so its view depends on how well it is connected — use a node that
  follows the network (not an isolated one). For a representative mainnet mempool, a node peered with
  the usual relays is enough.
- **Through fly-proxy the sentry sees the proxy's source**, not the node's real IP — fine for capture,
  but inbound events carry a single network-level peer id (not per-connection).
- Organic `in=` from PeerSharing self-advertisement is a slow bonus. The more reliable long-term path
  is a distributed sentry fleet with enough inbound dialers, or registering sentry IPs as pool relays
  so ledger peers dial them stake-weighted.
- The local readiness wrapper is intentionally synthetic. It must not be cited as deterministic
  mainnet body-capture proof or live pending/filled proof.
