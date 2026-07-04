---
type: Research
title: "TxSubmission2 (N2N mini-protocol 4) — implementation digest"
---

# TxSubmission2 (N2N mini-protocol 4) — implementation digest

Byte-exact reference for cardano-bean's TxSubmission2. Sources: the
`cardano-scaling/cardano-blueprint` network CDDL (oracle-grade), `ouroboros-network`
`Ouroboros/Network/Protocol/TxSubmission2/{Type,Codec,Client,Server}.hs`, the local
foliage cache (`foliage/_cache/ouroboros-network/0.1.0.0/test-cddl/specs/tx-submission2.cddl`,
read directly — wire-identical to current), the consensus diffusion + HFC
serialisation wiring, and cardano-ledger `TxIn`/`SafeHash`. Two independent
research passes; reconciliation at the foot.

## Roles — inverted vs ChainSync/BlockFetch

The protocol is **pull-based**, so the terminology is reversed:

- typed-protocol **Client** = tx **provider/supplier** = mux **Initiator** (dialer).
  Sends `MsgInit` first, then only ever *replies*.
- typed-protocol **Server** = tx **consumer/puller** = mux **Responder**.
  *Requests* txids and txs; drives the exchange.

So our **responder** side (`MuxChannel.responderChannel`) is the *consumer* that
pulls a peer's txs into our mempool; our **initiator** side is the *provider* that
offers our mempool to a peer. (Opposite of ChainSync, where the responder serves.)

## State machine + agency

| State | Agency | Acting peer sends |
|---|---|---|
| `StInit` | Client | `MsgInit` → `StIdle` |
| `StIdle` | **Server** | `MsgRequestTxIds`(blk)→`StTxIdsBlocking` · (non-blk)→`StTxIdsNonBlocking` · `MsgRequestTxs`→`StTxs` |
| `StTxIdsBlocking` | Client | `MsgReplyTxIds`(non-empty)→`StIdle` · `MsgDone`→`StDone` |
| `StTxIdsNonBlocking` | Client | `MsgReplyTxIds`(maybe empty)→`StIdle` |
| `StTxs` | Client | `MsgReplyTxs`→`StIdle` |
| `StDone` | — | terminal |

**`MsgDone` is sent by the Client from `StTxIdsBlocking`** (a blueprint README
table row wrongly puts it at `StIdle`; the Haskell type
`MsgDone :: (StTxIds StBlocking) → StDone` is authoritative). Termination only
when the Client holds agency in the blocking-txids state.

## Messages — exact CBOR

Each message is a definite-length array, first element an integer tag.

| Msg | Tag | Encoding |
|---|---|---|
| `MsgInit` | 6 | `[6]` |
| `MsgRequestTxIds` | 0 | `[0, blocking:bool, ackNo:word16, reqNo:word16]` |
| `MsgReplyTxIds` | 1 | `[1, ‹indef› *[txid, size:word32] ‹break›]` |
| `MsgRequestTxs` | 2 | `[2, ‹indef› *txid ‹break›]` |
| `MsgReplyTxs` | 3 | `[3, ‹indef› *tx ‹break›]` |
| `MsgDone` | 4 | `[4]` |

- `blocking` is a **CBOR bool** (`true`=blocking), not an int.
- **All three lists are indefinite-length (`0x9f … 0xff`)** on the wire — encode
  *and* decode. (The blueprint prose claiming `MsgReplyTxIds` is definite is wrong;
  the Haskell codec uses `encodeListLenIndef` for all three.) cf. the FindIntersect
  indefinite-array fix — see [mini-protocols.md](mini-protocols.md).
- No tag-24 on the protocol messages themselves (only inside the `tx` payload).

## Cardano txid / tx encoding (HardFork-wrapped)

The `txid`/`tx` types come from consensus, not ouroboros-network. For the
CardanoBlock both are wrapped by the HFC `encodeNS` = `[eraIndex:word8, payload]`,
**Conway = era index 6** (Byron 0 … Babbage 5, Conway 6, Dijkstra 7). *Distinct
from* the BlockFetch block arm `[7, conway_block]` (the block union has Byron's two
block types, shifting it by one); GenTx uses the header-side index 6.

- **txid** = `[6, bstr32]` — `bstr32` = **Blake2b-256 of the original tx-body CBOR
  bytes** (`SafeHash` over `originalBytes`), i.e. exactly our `Transaction.id()` /
  `Blake2b.hash256(rawBody)`. No tag-24.
- **tx** = `[6, #6.24(bstr .cbor conway_transaction)]` — the standalone
  `transaction = [body, witness_set, bool, auxiliary_data/null]` (what
  `ConwayTx.decodeTransaction` / `Mempool.Tx.decode` parse), tag-24-wrapped, inside
  the era arm. Preserve the inner bytes verbatim (hashing/relay).
- **Dijkstra (pv-12) tx arity is 3, not 4.** Past the Conway→Dijkstra fork the
  standalone `transaction` is the native **3-element** `[body, witness_set,
  auxiliary_data/null]` — Dijkstra dropped the top-level `is_valid` bool (it moved
  to the block-level `invalid_transactions`), tagged with the Dijkstra era arm
  (`[7, #6.24(…)]`). `transaction_body` is still the **first** element, so the txid
  `Blake2b256(body)` is unchanged across the fork. `TxSubmission2Server.txIdOf`
  therefore accepts **arity 3 (Dijkstra) or 4 (Conway)** and hashes the first
  element for both; a live Musashi/Leios peer's arity-3 tx is handled per its era,
  not rejected. (Earlier it demanded arity 4 and threw a fatal `ProtocolException`
  on arity 3 — the `648×` `arity 3, expected 4` teardowns.)

## Error isolation — a bad tx must not kill block diffusion

TxSubmission2 is an **additive** mempool-pull multiplexed onto a bearer that also
carries **block diffusion** (ChainSync + BlockFetch). A tx-submission2 error (a
malformed tx, a wrong txid/size, an over-window reply) ends the tx-sub responder
loop, but on the **inbound** serving path (`RelayServer`) it must drop **only the
tx-submission2 mini-protocol** — never the whole mux. The normal MUX-W2 rule
(a responder exit closes the bearer, as cardano-node does on a protocol violation)
is the right default for the **essential** responders (ChainSync/BlockFetch), whose
failure genuinely means the connection is unusable; it is **wrong** for tx-sub,
whose failure is orthogonal to whether the peer can still send/pull blocks. On a
live Leios/Musashi producer this bearer is the egress path forged blocks travel out
on, so `RelayServer` runs the tx-sub responder via `startNonFatalResponder` (exit
does not close the mux). Safe because tx-sub is **pull-driven by the consumer**: a
peer whose txs we stop requesting simply idles that mini-protocol and cannot flood
the abandoned channel. Regression:
`Regression_txsub_dijkstra_arity3_bearer_survives`.

## ack/req windowing

A notional **FIFO of outstanding** (announced-but-unacked) txids:
- `reqNo` = max *new* txids the reply may contain (reply size ≤ reqNo).
- `ackNo` = number of oldest outstanding txids now acknowledged (dropped from the
  FIFO front; the txids are implicit by order, never named on the wire).
- outstanding − ack + reqNo ≤ a fixed in-flight limit.
- The provider **MUST announce txids in mempool order** (dependent txs).
- `MsgRequestTxs` may ask for any subset of outstanding txids, once each.

**Blocking choice is forced:** blocking MUST be used iff zero outstanding remain
after acks (reply blocks, must be non-empty, reqNo>0); non-blocking iff some remain
(reply may be empty, must be prompt; ack or req must be non-zero). Requesting zero
of both, or txids never announced / already requested, is connection-killing
misbehaviour (→ negative tests).

## Wiring to our pieces

- **Consumer (responder/inbound):** decode received `tx` → `Mempool.Tx.decode(inner
  tx CBOR)` → `mempool.add`. txid we expect = `Transaction.id()`.
- **Provider (initiator/outbound):** announce `mempool.snapshot()` in order
  (txid=`tx.transaction().id()`, size=`tx.size()`); on `MsgRequestTxs` reply with
  the era-wrapped tag-24 tx bytes.
- Mini-protocol id 4 (`MiniProtocolId.TX_SUBMISSION2`); responder sets the mux M-bit.

## Reconciliation (rule 11)

Two independent passes + the directly-read foliage CDDL agree on every message tag,
array shape, the bool/word16/word32 field types, and that **all three outer lists
are indefinite-length** — both passes explicitly correct the blueprint prose that
calls `MsgReplyTxIds`'s list definite; the real codec emits and requires indefinite.
Both confirm `txid = Blake2b-256(original tx-body bytes)` (= our `Transaction.id()`)
and the envelopes `[6, bstr32]` (txid) / `[6, #6.24(tx)]` (tx).

**Era index 6 for Conway** (both passes) — even though the shipped `txId.cddl` files
carry buggy/inconsistent era orderings, the authoritative `nsToIndex` over
`CardanoEras` is Babbage=5, **Conway=6** for both txid and tx. **Confirmed against a
live node (2026-06-08):** our consumer (`TxSubmission2Server`, wired into
`RelayServer`) pulled a transaction submitted to a stock cardano-node
byte-for-byte — `pulled tx 3831dfbd…79107ce3 (207 bytes)` equals the node's reported
txhash. So the era arm 6, the `[6, #6.24(tx)]` tx envelope, the `[6, bstr32]` txid,
the indefinite lists and the ack/req window are all wire-correct (consumer
direction). The provider direction is loopback-tested; a live provider check (a
node pulling our mempool) is the remaining verification.

Pass B pins the semantics the state machines (next increment) need:
- Window `maxUnacked = 10`; responder policy `maxTxIdsToReq = 3`, `maxTxToReq = 2`.
- Blocking MUST be used iff zero outstanding remain after acks (reply non-empty,
  `reqNo > 0`); non-blocking iff some remain (reply may be empty, `ack|req ≠ 0`).
- FIFO: announce in mempool order, acknowledge from the front; txs may be requested
  out of order, at most once each.
- Protocol errors (→ negative tests): acked-too-many, requested-too-many (> window),
  requested-nothing, blocking-when-non-empty, non-blocking-when-empty,
  requested-unavailable-tx, txids-not-requested, tx-not-requested; codec: wrong
  `(len, tag)`, empty blocking reply, definite list where indefinite required.
- Outbound streams via a monotone mempool index (not the txid) — "txs after N";
  inbound pre-acks txs already in the mempool (dedup) and submits a FIFO prefix in
  order. Size field = wire size including the CBOR-in-CBOR overhead.
