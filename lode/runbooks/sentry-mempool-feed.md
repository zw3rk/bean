---
type: Runbook
title: "Runbook — feed the bean-sentry mempool (point a cardano-node at its inbound port)"
---

# Feed the bean-sentry mempool

**Why.** N2N TxSubmission2 is directional — the **dialer pushes** its mempool, the **acceptor
receives** (see [bean-sentry-componentize](../plan/bean-sentry-componentize.md)). The sentry follows
peers *outbound* (it gets blocks but pushes nothing), and *advertises* its inbound endpoint over
PeerSharing — but that is best-effort and slow (a relay must ask us, share our address onward, then a
node must pick and dial us; on mainnet maybe never). The **deterministic** way to feed the sentry's
mempool — and to validate the inbound path end-to-end on the live fleet — is to point a cardano-node
**you control** at the sentry: the node dials it (so the node is the *dialer*) and pushes its full
mempool into the sentry's inbound consumer.

**One well-connected node ≈ most of the network mempool** (mempools converge). A few nodes in
different places also catch the fleeting/conflicting txs that never reach a block.

## Procedure

1. **Pick the network + port.** The sentry's inbound ports (per `cloud/sentry-fly/fly.toml`
   `[[services]]`): preview `3001`, preprod `3002`, mainnet `3000`. Mainnet uses `3000` to match the
   ZW3RK pool's registered relay port, so the sentry IPs can be added to that DNS round-robin without
   re-registering the relay. Its dedicated fly IPs:
   v4 `137.66.56.242`, v6 `2a09:8280:1::12f:d029:0` (anycast — a dialer reaches the nearest sentry).

2. **Add the sentry as a `localRoot` peer** in your cardano-node's P2P `topology.json` (the node will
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

3. **Restart the node** so it picks up the topology, and watch the sentry:
   ```
   make sentry-fly-logs   # the dialer's region shows in=1 and tx_id_seen / bodies[up] climb within seconds
   ```
   In R2, `raw/<net>/tx/…` then fills with the pushed mempool.

## Notes / gotchas

- **The node pushes *its* mempool**, so its view depends on how well it is connected — use a node that
  follows the network (not an isolated one). For a representative mainnet mempool, a node peered with
  the usual relays is enough.
- **Through fly-proxy the sentry sees the proxy's source**, not the node's real IP — fine for capture,
  but inbound events carry a single network-level peer id (not per-connection).
- This is also the **only** way to exercise inbound capture *now*; the organic `in=` from PeerSharing
  self-advertisement is the slow bonus. The fully-reliable long-term path is registering the sentry's
  IP as a pool relay (ledger peers dial it, stake-weighted).
