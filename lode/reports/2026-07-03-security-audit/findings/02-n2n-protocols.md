---
type: Report
title: "N2N mini-protocol findings"
---

# N2N mini-protocol findings

Scope: the N2N mini-protocol codecs + state machines under
`network-protocols/.../network/protocols/`. Files read: base (`Point`, `Tip`, `ChainReader`,
`Responders`, `ProtocolViolationLog`); `handshake/` (`Handshake`, `HandshakeServer`,
`HandshakeClient`, `VersionData`); `chainsync/` (`ChainSync`, `ChainSyncResponder`, `ChainSyncServer`,
`ChainSyncClient`, `ChainSyncMessage`, `BlockHeader`, `EraHeaderPoint`); `blockfetch/` (`BlockFetch`,
`BlockFetchServer`, `BlockFetchClient`, `BlockFetchMessage`); `txsubmission2/` (`TxSubmission2`,
`TxSubmission2Server`, `TxSubmission2Client`, `TxSubmission2Message`, `TxConsumer`); `keepalive/`
(`KeepAlive`, `KeepAliveServer`); `peersharing/` (`PeerSharing`, `PeerAddress`, `PeerSharingClient`,
`PeerSharingServer`); `era/Era`; `leios/` (`LeiosCbor`, `LeiosFetch`+Server, `LeiosVotes`+Server,
`LeiosVote`, `LeiosCertificate`, `LeiosAnnounce`, `LeiosBlockNotify`+Server, `EndorserBlock`);
`leios/demo/` (`DemoCbor`, `DemoLeiosNotify`+Server, `DemoLeiosFetch`+Server, `DemoPoint`). Also
read `cbor/CborReader`, `mux/MuxChannel` (ingress caps), and the responder-wiring in
`node-app/.../relay/N2nResponders.java` + `NodeFollower.java` to establish reachability. The core
N2N four (Handshake/ChainSync/BlockFetch/TxSubmission2/KeepAlive/PeerSharing) are well-hardened; the
substantive findings cluster in the **Leios** codecs/servers (both core CIP-0164 and the demo wire),
which are the newer, less-defended surface.

---

### [HIGH] Leios responder threads die silently on any malformed message (F1 regression)
- **ID:** LEIOS-1
- **Location:** `leios/LeiosFetchServer.java:50-75`; `leios/LeiosVotesServer.java:63-83`;
  `leios/LeiosBlockNotifyServer.java:68-90`; `leios/demo/DemoLeiosNotifyServer.java:56-82`;
  `leios/demo/DemoLeiosFetchServer.java:61-87`. Wired at `node-app/.../NodeFollower.java:466-509`
  and `node-app/.../relay/N2nResponders.java:127-143` (bare `Thread.ofVirtual()...start(...serve/run)`).
- **Category:** error-handling / resource-exhaustion
- **Confidence:** high
- **Description:** Every Leios responder loop catches only `MuxException` (and `InterruptedException`),
  never `RuntimeException`. A malformed inbound message makes the decoder throw
  `ProtocolException`/`CborException`/`IllegalArgumentException` (core codecs) or
  `ArrayIndexOutOfBoundsException`/`IllegalStateException`/`ArithmeticException` (`DemoCbor`, see
  LEIOS-2). That exception is uncaught, so the virtual thread dies with no uncaught handler. This is
  exactly the "F1 half-dead connection" the codebase documents as fixed for
  ChainSync/BlockFetch/TxSubmission2/KeepAlive/PeerSharing (all of which route
  `catch (RuntimeException) -> Responders.endOnViolation(...)`), but the Leios servers were never given
  that guard.
- **Impact:** A single crafted Leios message silently kills the responder thread; the peer's other
  mini-protocols on the same mux may keep running (the connection is not deterministically torn down
  as it is for the guarded protocols), the violation is never logged/attributed/counted (peer is not
  de-peerable), and a Leios relay can be selectively disabled per-peer. No stderr trace of why.
- **Recommendation:** Wrap each Leios `run()`/`serve()` body in the same
  `catch (RuntimeException v) { Responders.endOnViolation(violations, peer, "<proto>", v); }` the other
  servers use, and pass a peer label + `ProtocolViolationLog` into these servers (they currently take
  none).

### [HIGH] `DemoCbor` is an unbounded hand-rolled CBOR reader (no position/length checks)
- **ID:** LEIOS-2
- **Location:** `leios/demo/DemoCbor.java` (whole file: `readUInt`:58, `readBytes`:77-88,
  `readContainer`:110-122, `readArg`:125-138, `readBE`:140-146, `readBool`:91). Reached via
  `DemoLeiosNotify.decode`/`DemoLeiosFetch.decode` from `channel.receiveItem()` in the demo servers.
- **Category:** wire-parsing/DoS / memory-safety
- **Confidence:** high
- **Description:** `DemoCbor` indexes `b[pos]`/`b[pos++]` throughout with **no bounds check against
  `b.length`** and reads container/string lengths straight from the wire with no cap.
  `readBytes()` does `int len = Math.toIntExact(n); byte[] out = new byte[len];` where `n` is fully
  attacker-controlled — a declared length allocates before `System.arraycopy` validates it. There is
  no `MAX_NESTING`, no reject of reserved additional-info, and array/map counts (`readArrayLen`,
  `readMapLen`) are returned uncapped to the decode loops (`DemoLeiosNotify.decode` case 4,
  `DemoLeiosFetch.decode` cases 1/3, `decodeBitmaps`). Contrast with the shared production
  `CborReader`, which bounds every `advance()`, rejects over-range counts, caps nesting depth, and is
  the deliberate hardened path.
- **Impact:** A malformed/truncated demo-Leios message throws `AIOOBE`/`ArithmeticException`, which
  (per LEIOS-1) escapes uncaught and kills the responder. The `mux` per-item scan
  (`MuxChannel.scanItem`) + the 16 MiB ingress cap on mux ids 18/19 bound a single delivered item, so
  the worst-case `new byte[len]` and array-loop counts are capped at ~16 MiB rather than 2 GiB — which
  is why this is HIGH not CRITICAL — but it is still a robust remote crash of the Leios relay path and
  a large allocation/CPU spike per message.
- **Recommendation:** Either route the demo wire through the hardened `CborReader` (it already accepts
  non-canonical integer widths — the only reason `DemoCbor` was written), or add bounds checks
  (`pos < b.length` before every read; `len <= b.length - pos` before `new byte[len]`; a cap on
  array/map counts and nesting) mirroring `CborReader`.

### [MEDIUM] `LeiosCertificate.decode` pre-allocates a list sized from an attacker-declared count
- **ID:** LEIOS-3
- **Location:** `leios/LeiosCertificate.java:176-187` (`new ArrayList<>((int) pCount)` and
  `new ArrayList<>((int) npCount)`).
- **Category:** wire-parsing/DoS
- **Confidence:** medium
- **Description:** The persistent-voters array count `pCount` and non-persistent map count `npCount`
  come from `readArrayHeader()`/`readMapHeader()`, which only reject counts ≥ 2^63. A count of, e.g.,
  `0x1a 7fffffff` (2^31-1) passes, is cast `(int)` and handed to `new ArrayList<>(capacity)`, which
  immediately tries to allocate a ~8 GiB `Object[]` backing array *before reading a single element* →
  `OutOfMemoryError`. Sibling codecs (`EndorserBlock.decode:127`, `LeiosFetch.readByteList:154`) cap
  the *initial capacity* with `Math.min(n, 1<<16)`; `LeiosCbor.readByteList`/`readHashList` cap the
  *loop bound* at `MAX_LIST_ITEMS`. `LeiosCertificate` does neither.
- **Impact:** Remote OOM from one small message. Reachability: `LeiosCertificate.decode` is invoked on
  RB/Dijkstra block-body bytes (untrusted BlockFetch data) — era-gated to the Leios/Dijkstra chain
  today, so not yet on the mainnet accept path, but it is a decode of peer-supplied bytes.
- **Recommendation:** Cap `pCount`/`npCount` against a `MAX_LIST_ITEMS`-style bound before allocating
  (and size the `ArrayList` with `Math.min(count, cap)`), consistent with `LeiosCbor`.

### [MEDIUM] `DemoLeiosFetchServer` throws `IllegalStateException` on a peer-requested unknown EB
- **ID:** LEIOS-4
- **Location:** `leios/demo/DemoLeiosFetchServer.java:65-71`
  (`store.block(req.point()).orElseThrow(() -> new IllegalStateException("no EB body for " + point))`).
- **Category:** error-handling / resource-exhaustion
- **Confidence:** high
- **Description:** A `MsgLeiosBlockRequest` for a `DemoPoint` the relay does not hold throws an
  uncaught `IllegalStateException`. Combined with LEIOS-1 (no `RuntimeException` guard in `serve`),
  this is directly attacker-triggerable — the peer simply requests any EB the relay lacks.
- **Impact:** A downstream peer can kill the demo-Leios-fetch responder thread at will by requesting a
  non-existent EB. The correct protocol behaviour is to answer with nothing / an empty response, not
  to fault the connection.
- **Recommendation:** Treat a missing EB as "serve nothing" (skip / reply empty), not `orElseThrow`.

### [MEDIUM] TxSubmission2 consumer does not bind returned tx bodies to the requested txids
- **ID:** TXSUB-1
- **Location:** `txsubmission2/TxSubmission2Server.java:133-152` (`for (byte[] tx : txs.txs()) consumer.receive(tx);`).
- **Category:** consensus-correctness / logic-bug
- **Confidence:** medium
- **Description:** After requesting the bodies for a set of announced txids (`toRequest`), the consumer
  checks only that the reply count is `<= toRequest.size()` — it never checks that each returned tx's
  recomputed txid is actually one it requested/announced. A provider can announce txid A, we request A,
  and it replies with an unrelated tx body B. cardano-node's tx-submission logic verifies
  `txId(receivedTx)` is in the outstanding-requested set and rejects/disconnects otherwise; bean relies
  entirely on downstream mempool validation to re-derive the id and reject a mismatch.
- **Impact:** A misbehaving peer can feed the mempool bodies it never announced (bypassing the
  announce→request→dedup flow), and the outstanding-window accounting (`ackNext = ids.txIds().size()`)
  can drift from what was actually delivered. Not a fund-loss/consensus split on its own because the
  mempool re-validates, but it is a missing protocol-layer integrity check and a defense-in-depth gap
  the reference node enforces.
- **Recommendation:** Recompute the txid of each received body and require it to be in `toRequest`
  (drop/violation otherwise), as cardano-node does.

### [LOW] Leios `credit` in `RequestNext` is decoded unbounded (server serve-loop bound)
- **ID:** LEIOS-5
- **Location:** `leios/LeiosVotes.java:71`, `leios/LeiosBlockNotify.java:110`,
  `leios/LeiosAnnounce.java:87` (`new RequestNext((int) r.readUInt())`); consumed at
  `LeiosVotesServer.java:68` / `LeiosBlockNotifyServer.java:74` (`for (... served < rn.credit(); ...)`).
- **Category:** wire-parsing/DoS
- **Confidence:** low
- **Description:** `credit` is read as an unchecked `(int) readUInt()` (may be negative after cast, or up
  to `Integer.MAX_VALUE`). The server loops `served < rn.credit()`, but each iteration blocks on
  `source.awaitNext()` and only emits when a real offer/vote exists, so a huge credit does not by itself
  amplify output — it just means the server won't return to read the next request for a long time. Still,
  it is an unvalidated peer-controlled loop bound; a negative cast value would make the loop a no-op
  (benign) and a huge one starves the request-read. Contrast `LeiosCbor.requireCredit` (used by the demo
  path) which bounds credit to `[1, 10000]`.
- **Impact:** Minor; a peer can pin a producer's per-stream server thread in a long-lived serve window.
- **Recommendation:** Validate `credit` into a bounded positive range (e.g. reuse
  `LeiosCbor.MAX_CREDIT`) at decode time for the core Leios protocols too.

### [LOW] `LeiosFetch`/`EndorserBlock` decode loop bounds are not capped (only initial capacity is)
- **ID:** LEIOS-6
- **Location:** `leios/LeiosFetch.java:149-171` (`readByteList`/`readIntList`);
  `leios/EndorserBlock.java:121-134` (`decode`). `LeiosFetchServer.java:55-59` then iterates
  `req.ebHashes()` (one store lookup + `channel.send` per entry).
- **Category:** wire-parsing/DoS
- **Confidence:** medium
- **Description:** These decoders size the `ArrayList` with `Math.min(len, 1<<16)` (so no up-front
  over-allocation, unlike LEIOS-3) but then loop `for (i=0; i<len; i++)` over the full attacker-declared
  `len`. Because each element consumes ≥1 byte of a segment bounded by the ingress cap, the loop is
  bounded by that cap rather than by an explicit `MAX_LIST_ITEMS` — inconsistent with the sibling
  `LeiosCbor.readByteList`/`readHashList`, which reject `n > MAX_LIST_ITEMS (65536)`. For
  `MultiBlockRequest`, up to `MAX(ingress)/~33` (~500k for a 16 MiB-capped channel) ebHashes each drive a
  store lookup + a `channel.send`, an unbounded-per-message fetch amplification against the relay.
- **Impact:** A single `MsgMultiBlockRequest` can force a large burst of store lookups + block sends;
  bounded by the ingress cap, not by protocol semantics.
- **Recommendation:** Apply the `LeiosCbor.MAX_LIST_ITEMS` cap to the loop bound in
  `LeiosFetch`/`EndorserBlock` decoders (reject an over-cap count), and cap the number of EBs a single
  `MultiBlockRequest` will serve in `LeiosFetchServer`.

### [LOW] PeerSharing reply is not validated against the requested amount at decode
- **ID:** PS-1
- **Location:** `peersharing/PeerSharing.java:114-127` (`decodePeerList` — uncapped);
  mitigated at `peersharing/PeerSharingClient.java:42-49` (post-hoc `subList(0, amount)`).
- **Category:** wire-parsing/DoS
- **Confidence:** low
- **Description:** `decodeSharePeers` decodes the peer list with no cap and no check that the reply is
  `<= amount` (the word8 the client asked for). The client (`requestPeers`) truncates to `amount`
  afterward, so the excess is discarded — but the full list is decoded/allocated first. Reachability is
  bounded because mux id 10's ingress cap is 5,760 bytes (~640 IPv4 addrs), so this is at most a small
  over-share, not a DoS. Noted as the reference node treats an over-count `MsgSharePeers` as a protocol
  violation rather than silently truncating.
- **Impact:** Negligible (bounded by the small ingress cap); a mildly non-conformant peer is tolerated
  where the reference rejects it.
- **Recommendation:** Optionally reject a reply whose decoded size exceeds the requested `amount` as a
  protocol violation, matching the reference; at minimum cap `decodePeerList` at 255.

---

## Notes / things that looked OK

- **`CborReader` (shared, production path)** is well-hardened: `advance()` guards
  declared-length-vs-remaining without `pos+n` overflow; array/map/tag counts with the high bit set
  (≥ 2^63) are rejected so the indefinite `-1` sentinel is unambiguous; `skipValue` is iterative with a
  `MAX_NESTING_DEPTH` (65536) heap work-stack (no `StackOverflowError`); reserved major-7 info and
  non-canonical simple values are rejected; indefinite strings materialise chunk-by-chunk within bounds.
- **Mux per-protocol ingress caps** (`MuxChannel.ingressCapFor`) bound reassembled N2N messages tightly
  (Handshake 5,760; ChainSync 462,000; BlockFetch 23 MiB; TxSubmission2 721,424; KeepAlive 1,408;
  PeerSharing 5,760). This is what keeps the "decode-then-check-window" ordering in `TxSubmission2Server`
  from being an OOM (the list is bounded to ~19k entries by the 721 KB cap). **Leios mux ids 16–19 fall
  through to the 16 MiB default**, which is what limits the LEIOS-2/-3/-6 blast radius.
- **ChainSync** codec caps `FindIntersect` points at `MAX_INTERSECT_POINTS (1000)` (both definite and
  indefinite forms) and `RollForward` headers at `MAX_HEADER_BYTES (16 KiB)`; `readPoint` rejects any
  arity other than 0/2 (no partial-point stream desync); the `ChainSyncResponder` state machine handles
  the intersect→rollback-first invariant, reorg-while-parked, and does not loop back to `receive` while
  holding agency at the tip (no self-deadlock).
- **BlockFetch** client bounds a batch by `HARD_MAX_BLOCKS (200k)` / `maxBlocksFor(slot span)` and
  `MAX_BATCH_BYTES (256 MiB)`; the server streams block-by-block (no whole-range materialisation).
- **Header decoders** (`BlockHeader`, `EraHeaderPoint`) capture the header bytes verbatim via
  `readRawItem()`/`readCborInCbor()` and hash over *those* bytes — no re-encode-before-hash bug; tag-24
  CBOR-in-CBOR is preserved; unparsed eras store the era index only and `headerHash()` fails loudly.
- **TxSubmission2** (both sides) enforces the window/reply/outstanding bounds
  (`MAX_UNACKED`, `MAX_REQUEST_TXIDS`, `MAX_REPLY_BYTES`, `MAX_OUTSTANDING`), de-dups requested ids,
  range-checks Word16 ack/req, and `requireDecodableEra` rejects unknown era arms. (Gap: TXSUB-1.)
- **KeepAlive / PeerSharing / Handshake** codecs validate arity, tags, and Word8/16/32 ranges;
  `HandshakeClient.validateAccepted` rejects an unproposed accepted-version (downgrade) or a mismatched
  network magic (N2N-7). `PeerAddress` compact constructors range-check all words/ports.
- **The core N2N four are all wired with peer-attributed `Responders.endOnViolation` `RuntimeException`
  guards** — the exact defense the Leios servers (LEIOS-1) are missing.
