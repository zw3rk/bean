---
type: Report
title: "DRAFT upstream bug report — LeiosFetch closure requests for not-yet-complete EBs kill the connection (leios-prototype)"
---

# DRAFT — upstream bug report: `MsgLeiosBlockTxsRequest` on an incompletely-acquired EB hits a connection-killing `error`

> **Status: DRAFT — NOT FILED.** The owner files this (against
> `IntersectMBO/ouroboros-consensus`, branch `leios-prototype`). Prepared 2026-07-18 from the
> 2026-07-17 bean closure-loss RCA. Source pin for all line numbers: `leios-prototype` tip
> `e013c2003613af1bf675350572fa0b6752ae56ea` ("Leios prototype-2026w27 fixes (#2113)", 2026-07-10)
> — the release the Musashi (magic 164) relays run (`prototype-2026w28` era).

## Summary

A node that receives `MsgLeiosBlockTxsRequest` (LeiosFetch, agency-correct, well-formed) for an EB
it has **offered but whose tx closure its own DB has not yet completed** crashes the serving thread
with Haskell `error`, which tears down the **whole connection** (TCP reset) — including the
LeiosNotify stream multiplexed on it. Because the demo wire never re-offers an EB to a reconnecting
peer that already saw the offer, every such reset permanently prevents the requesting peer from
acquiring that EB's closure — and therefore from voting on it.

This is a benign, expected timing race (offer-before-closure-complete is by design) escalated into
a connection-killing fault.

## The mechanism (all in `LeiosDemoLogic.hs`)

1. **Offers precede closure completion by design.** A node relays `MsgLeiosBlockOffer` for an EB
   as soon as it has the EB *body*; its own tx closure is still outstanding in
   `missingEbTxs` (`LeiosDemoLogic.hs:431` and the fetch-decision logic around
   `:244-279`, `:845-857`). Downstream consumers are expected to pull txs proactively
   (`MsgLeiosBlockTxsRequest` with tx bitmaps).
2. **Serving a closure request assumes the DB is complete.** `msgLeiosBlockTxsRequest`
   (`LeiosDemoLogic.hs:149-186`) batch-retrieves the requested offsets from the Leios DB and, for
   any offset whose bytes are absent, hits:

   ```haskell
   -- LeiosDemoLogic.hs:182
   Nothing -> error $ "Missing txBytes for offset " ++ show offset
   ```

3. **The `error` kills the connection.** The exception propagates out of the mini-protocol server
   (`leiosFetchServerPeer`, `LeiosDemoOnlyTestFetch.hs:468`); the mux layer tears down the bearer
   → TCP reset. The peer's LeiosNotify subscription on the same connection dies with it.
4. **No recovery path.** After the requester reconnects, the EB is not re-offered (offers are
   delivered once per peer), so the closure is unreachable from that upstream forever.

## Evidence (bean, Musashi, 2026-07-17)

bean's dedicated EB follower (standing LeiosNotify/LeiosFetch connection to one upstream relay)
audited over one boot:

- **89 TCP resets : 89 closure-pull failures — exactly 1:1.** Every reset occurred immediately
  after bean sent a `MsgLeiosBlockTxsRequest` for an EB the upstream had offered via
  `MsgLeiosBlockOffer` but had never followed with `MsgLeiosBlockTxsOffer` (i.e. the upstream's
  own closure was still incomplete). EB **body** fetches never failed (0 failures ever).
- **0 of the 89 EBs were ever re-offered** after reconnect → their closures were permanently
  lost to bean.
- Net effect: **~75% of announced-EB closures lost**; bean voted on ~31% of EBs. bean holds
  ≈29.5% of Musashi committee weight with quorum τ = 3/4, so each EB bean cannot vote on is
  likely to miss certification **network-wide** — the bug degrades the whole net's cert rate,
  not just one consumer.
- bean's request encoding was audited clean (agency, CBOR shape, MSB-first bitmaps, byte budget
  under `maxRequestBytesSize`); replaying the same request after the upstream completed its
  closure succeeds.

## Suggested fix

Make an incomplete closure a **non-fatal, protocol-level outcome** rather than a crash. Options,
least-invasive first:

1. **Serve the partial subset**: reply `MsgLeiosBlockTxs` with only the offsets whose bytes are
   present (the wire already carries reply bitmaps, so a subset reply is expressible). The
   requester re-requests the missing subset later — this matches how consumers already handle
   partially-answered requests.
2. **Empty reply**: reply with an empty tx list for a not-yet-complete EB (requester backs off and
   retries).
3. At minimum, **catch the miss and terminate only the LeiosFetch mini-protocol** (or trace +
   ignore the request), leaving the connection and the LeiosNotify stream alive.

Additionally (independent hardening): re-offering known EBs to a (re)connecting peer would make
closure acquisition recoverable after any connection loss.

## Workaround deployed in bean (for context)

bean no longer sends bare-offer closure requests on the standing connection: it defers briefly for
the upstream's `MsgLeiosBlockTxsOffer` (the completeness signal — an on-offer pull cannot hit the
`error`), and otherwise pulls on short-lived **throwaway connections** with a front-loaded,
vote-window-shaped retry ladder, so an upstream kill costs a throwaway socket and a retry instead
of the notify stream. (bean commit series on branch `fix/leios-closure-fetch-strategy`;
`LeiosClosurePuller` / `LeiosEbFollower`.)

## Repro sketch

1. Node A acquires an EB body (offer relayed) while its own closure pull is still outstanding
   (any EB whose txs A has not yet fetched — trivial to arrange by rate-limiting A's upstream).
2. Node B, connected to A, receives A's `MsgLeiosBlockOffer` and sends
   `MsgLeiosBlockTxsRequest` for the full bitmap.
3. A crashes the serving thread (`error "Missing txBytes for offset …"`); B observes a TCP reset;
   B's notify subscription to A is gone; A never re-offers the EB to B.
