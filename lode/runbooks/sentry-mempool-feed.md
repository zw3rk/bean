---
type: Runbook
title: "Runbook - feed the bean-sentry mempool"
---

# Feed the bean-sentry mempool

**Why.** N2N TxSubmission2 is directional: the dialer pushes its mempool and the acceptor receives
(see [bean-sentry-componentize](../plan/bean-sentry-componentize.md)). The production goal is a
distributed sentry fleet: multiple sentries in different regions accept inbound TxSubmission2 traffic,
publish body-capture counters, and feed the public mempool/pending-order surfaces.

A controlled `cardano-node` remains useful as a deterministic harness: point it at a sentry inbound
port when the fleet has no dated inbound evidence yet, or when you need a reproducible single-peer
test. It is not a production dependency for distributed sentry collection.

**One well-connected node ≈ most of the network mempool** (mempools converge). A few nodes in
different places also catch the fleeting/conflicting txs that never reach a block.

## Procedure

1. **Prefer collector/R2 fleet evidence when it exists.** For the production path, archive a dated,
   redacted sentry-fleet plus Cloudflare collector/R2 evidence bundle and set
   `SENTRY_COLLECTOR_R2_EVIDENCE=<bundle>`. Legacy aliases
   `SENTRY_MEMPOOL_FLEET_EVIDENCE` and `SENTRY_FLEET_MEMPOOL_EVIDENCE` remain accepted. The bundle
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
