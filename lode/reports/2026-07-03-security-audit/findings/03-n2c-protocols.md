---
type: Report
title: "N2C findings"
---

# N2C findings

Scope: the Node-to-Client (N2C) mini-protocol codecs + servers under
`network-protocols/.../localtxsubmission/`, `localstatequery/`, `localtxmonitor/`, `localchainsync/`,
`peerselection/`, and the N2C server wiring in `node-app/.../localclient/`. Files actually read:
`NodeToClientServer.java`, `LocalNodeMain.java`, `LocalStateQueryServer/Message/LocalStateQuery.java`,
`LocalStateQueryDispatcher.java`, `NodeQueryState.java`, `SnapshotNodeQueryState.java`,
`SnapshotUtxoView.java`, `SnapshotUtxoLsm.java`, `StakingQueryCodec.java`, `GenTx.java`,
`LocalTxSubmissionServer/Message/LocalTxSubmission/Handler.java`,
`LocalTxMonitorServer/Message/LocalTxMonitor/Handler.java`, `MempoolTxMonitor.java`,
`LocalChainSyncServer.java`, plus supporting `CborReader.java`, `Mux.java`, `MuxChannel.java`,
`StreamBearer.java`, `NodeToClientHandshake.java`, and a scan of the `peerselection/` package. The
CBOR reader and mux framing (16 MiB `MAX_MESSAGE_BYTES` per N2C message, `advance()` bounded by the
mmap `limit`) close off the classic "attacker length field → `new byte[n]`" class for decode; the
findings below are the residual issues.

---

### [MEDIUM] Accepted N2C connection has no idle-read timeout — 64 idle clients permanently wedge the socket
- **ID:** N2C-1
- **Location:** `node-app/src/main/java/com/zw3rk/bean/node/localclient/NodeToClientServer.java:81-86,184-264` (handshake watchdog is armed only around the handshake; no steady-state timeout), `network-mux/.../StreamBearer.java` (SocketChannel streams ignore `setSoTimeout`), `MuxChannel.receive(CborDecoder)` (the blocking, no-deadline variant every N2C server uses)
- **Category:** resource-exhaustion
- **Confidence:** high
- **Description:** The handshake is bounded by a watchdog that closes the channel after `handshakeTimeoutMillis` (10 s), but the `AtomicBoolean settled` disarms it the instant the handshake completes. After that, all four N2C server threads (`LocalTxSubmissionServer/LocalStateQueryServer/LocalTxMonitorServer/LocalChainSyncServer`) call the **blocking** `channel.receive(...::decode)`, which waits forever for the next inbound message. The N2C bearer is built from `Channels.newInputStream(channel)` over a `SocketChannel`; as the code comments note, such streams do not honour `setSoTimeout`, and unlike the N2N path (`Mux.DEFAULT_READ_TIMEOUT_MILLIS = 135_000`) no read deadline is set on the N2C bearer. A client that completes the handshake and then simply stops sending — without disconnecting — holds its connection slot indefinitely. `MAX_CONNECTIONS = 64` (`NodeToClientServer.java:73`); 64 such idle connections permanently exhaust the cap, and every subsequent client is refused at `acceptLoop` (line 171).
- **Impact:** A buggy or malicious local process (or, on a multi-user host, any user who can reach the socket) can wedge the entire N2C interface — no `cardano-cli` submit/query/tx-mempool/chain-sync can connect — with 64 do-nothing connections and near-zero cost. The block producer/operator loses its local control plane.
- **Recommendation:** Apply a steady-state idle-read timeout to the N2C bearer after the handshake settles (mirror the N2N `DEFAULT_READ_TIMEOUT_MILLIS`), or have the N2C servers use `receive(decoder, timeoutNanos)` with a generous per-message deadline and tear the connection down on timeout. Alternatively keep a lightweight idle watchdog per connection that closes the channel after N seconds of no inbound bytes across all its protocols.

### [MEDIUM] Query amplification: a ~2-byte LSQ query drives an all-stakers / all-pools / whole-UTxO allocation
- **ID:** LSQ-1
- **Location:** `node-app/.../SnapshotNodeQueryState.java:454-480` (`voteDelegateesCbor`: empty set → `delegatees.putAll(vds.delegations())`, the full map), `:329-358` (`poolStateCbor`: null filter → all registered pools), `:384-421` (`stakeSnapshotsCbor`: null filter → all pools), `node-app/.../SnapshotUtxoLsm.java:252-316` (`byAddress`: full O(n) base-table + overlay + volatile scan, no by-address index)
- **Category:** resource-exhaustion
- **Confidence:** medium
- **Description:** Several LSQ handlers let a tiny client query trigger the largest possible server-side allocation. `GetFilteredVoteDelegatees` (tag 28) with an *empty* credential set (`0x80`/`d90102 80`, ~2-3 bytes) returns the **entire** vote-delegatee map of the chain (matching cardano-node semantics, so not a divergence — but a client-triggered O(all-DReps) `LinkedHashMap` + CBOR result). `GetPoolState`/`GetStakeSnapshots` with a `Nothing` filter enumerate all pools. `GetUTxOByAddress` has no by-address index, so every by-address query is a full scan of the snapshot `tables` file plus the overlay's live runs plus the volatile net — the class Javadoc explicitly flags this as O(n). The result CBOR is built entirely on the heap before being handed to `channel.send`; a whole-UTxO-scale result can blow past the 16 MiB channel `MAX_MESSAGE_BYTES` (surfacing as a send-side failure) or exhaust heap as an uncaught `OutOfMemoryError` (the server catches `RuntimeException`, not `Error`).
- **Impact:** Cheap client queries can pin CPU (full table scans) and large heap on the query virtual thread, degrading the node; a large enough result throws `OutOfMemoryError` that the `catch (RuntimeException)` in `LocalStateQueryServer`/dispatcher does not catch. Local-only, but a low-effort local DoS lever, and it interleaves with the follow loop's own memory pressure.
- **Recommendation:** Bound the number of entries a single LSQ result may contain (or the encoded byte size) and answer `MsgFailure` past the limit; stream/paginate the truly-large replies where the protocol allows; and treat the by-address scan as needing the planned `bean-index` projection before exposing it as an un-rate-limited query. Consider catching `Throwable` (or at least `OutOfMemoryError`) at the server boundary so one oversized query cannot kill the thread mid-reply.

### [LOW] LocalStateQuery falsely reports "acquired" for a specific point it does not actually hold
- **ID:** LSQ-2
- **Location:** `network-protocols/.../localstatequery/LocalStateQueryServer.java:73-80`
- **Category:** consensus-correctness
- **Confidence:** high
- **Description:** Both `MsgAcquire [0, point]` (a specific historical point) and `MsgAcquire [8]` (volatile tip) — likewise `ReAcquire [6,point]`/`[9]` — unconditionally reply `MsgAcquired`, never inspecting `pointCbor`. The node keeps no historical ledger states, yet it answers every subsequent `Query` from the *current* tip while having told the client it acquired the requested (possibly stale, possibly not-on-chain) point. The upstream LSQ state machine returns `MsgFailure(pointTooOld=0)` / `MsgFailure(pointNotOnChain=1)` precisely for this case.
- **Impact:** A client that pins a specific point for a consistent multi-query read (e.g. `cardano-db-sync`, or any tool acquiring an older point) silently gets tip-state answers labelled as point-X answers — a correctness hazard for consumers that rely on the acquire contract. Impact is limited because a modern `cardano-cli` sends the `[8]` volatile-tip variant (per the dispatcher docstring), so the common path is honest; the risk is with point-acquiring clients.
- **Recommendation:** When `pointCbor != null` and the requested point is not the current tip (nor genesis when at origin), reply `MsgFailure(pointTooOld)`/`(pointNotOnChain)` rather than `MsgAcquired`. At minimum document loudly that only the tip can be acquired, and that a non-tip point acquire is answered against tip state.

### [LOW] Socket-permission TOCTOU: bind precedes the 0600 chmod, opening a brief world-accessible window
- **ID:** N2C-2
- **Location:** `node-app/.../NodeToClientServer.java:128-131,139-146`
- **Category:** auth/trust-boundary
- **Confidence:** medium
- **Description:** The constructor does `Files.deleteIfExists(socketPath)` → `serverChannel.bind(...)` → `restrictSocketPermissions(socketPath)`. The Unix domain socket is created by `bind()` with the process umask (commonly 0755/0775), and only *afterwards* chmod'd to `rw-------`. Between the `bind` and the `setPosixFilePermissions`, another local user can `connect()` to the socket. `restrictSocketPermissions` is also best-effort: on a filesystem without POSIX perms it logs and continues, leaving the socket at default perms for the whole run.
- **Impact:** On a multi-user host, a co-located user can, in the (small) race window, open a connection that survives the later chmod (chmod on the listening socket does not close established connections), then submit transactions / run state queries — the exact cross-user access the 0600 chmod is meant to prevent (N2C is otherwise unauthenticated). Low likelihood (narrow window, requires a hostile local user), but the mitigation is defeatable.
- **Recommendation:** Restrict access *before* the socket becomes connectable — set a restrictive umask around the `bind`, or bind inside a directory that is itself 0700 (so the path is unreachable regardless of the socket's own mode), or create the socket in a per-run private dir. Do not rely on a post-bind chmod. If POSIX perms are unavailable, fail closed (refuse to serve) rather than logging and continuing on a world-accessible socket.

### [LOW] LocalTxMonitor snapshot is assembled from four independent, non-atomic mempool reads
- **ID:** LTM-1
- **Location:** `node-app/.../MempoolTxMonitor.java:42-64` (`mempool.snapshot()`, `mempool.currentSlot()`, `mempool.capacityBytes()`, `mempool.byteSize()` are four separate calls), consumed by `network-protocols/.../localtxmonitor/LocalTxMonitorServer.java:76-81` (`GetSizes` reports the count from `snapshot.txs().size()` and the bytes from the separately-read `sizeBytes`)
- **Category:** concurrency
- **Confidence:** medium
- **Description:** `MempoolTxMonitor.snapshot()` reads the tx list, current slot, capacity, and used-bytes as four unsynchronized calls against a live, concurrently-mutated mempool. The LocalTxMonitor contract is that `Acquired` pins a *consistent* snapshot the client then walks with `NextTx`/`GetSizes`/`HasTx`. Here the reported `sizeBytes`/slot can reflect a different mempool state than the `txs`/`txIds` lists (e.g. a tx admitted or evicted between `snapshot()` and `byteSize()`), so `GetSizes` can report a byte total that does not match the enumerable set, and `slotNo` can be off by a tick.
- **Impact:** Inconsistent diagnostics for `cardano-cli query tx-mempool` (mismatched sizes/counts). Not consensus-affecting (LocalTxMonitor is read-only observability), but it violates the snapshot-consistency the protocol promises and could confuse tooling that reconciles the size triple against the enumerated txs.
- **Recommendation:** Have the mempool expose a single atomic snapshot object (txs + ids + slot + capacity + used bytes captured under one lock / one immutable view) and build `Snapshot` from it, so all fields describe the same instant.

### [INFO] `(int) tag` truncation on 64-bit query/message tags can alias a supported tag
- **ID:** LSQ-3
- **Location:** `node-app/.../LocalStateQueryDispatcher.java:103-110,118-123,141-160,299-306` and the codec `switch ((int) tag)` sites in `LocalStateQuery.decode`, `LocalTxSubmission.decode`, `LocalTxMonitor.decode`
- **Category:** wire-parsing/DoS
- **Confidence:** low
- **Description:** Message/query tags are read with `readUInt()` (a full 64-bit value; ≥2^63 comes back as a negative long) and then dispatched via `switch ((int) tag)`. A tag such as `2^32 + 3` truncates to `3` and would be treated as that query/message type; a value ≥2^63 becomes negative. Arities are validated separately, and the protocol payload must still be well-formed, so this cannot forge an accept/reject that matters — a wrong-but-valid query type is served or the arity/decode fails into `MsgFailure`/end-of-protocol. Still, it is a latent parsing-fidelity gap versus a strict `word`-typed tag.
- **Impact:** No demonstrated exploit; at worst a crafted oversized tag is dispatched as a different (still valid) branch or falls through to the `default` failure path. Noted for parsing rigor, not as an active vulnerability.
- **Recommendation:** Reject a tag outside the expected small range (e.g. `if (tag < 0 || tag > MAX_TAG) throw ...`) before the `(int)` narrowing, so an out-of-range tag is an explicit protocol error rather than a silent alias.

---

## Notes / things that looked OK

- **CBOR decode is well-bounded.** `CborReader.advance()`/`readBytesBigEndian()`/`readRawByte()` all check against the mmap/array `limit`, so an attacker length field cannot cause an over-allocation — a huge declared array/map/string count just runs the input out of bytes and throws `CborUnderflowException`. Container headers reject counts ≥2^63 (`readContainerHeader`), and there is a `MAX_NESTING_DEPTH` guard on `skipValue`. The `decodeTxInSet`/`decodeAddressSet`/`decodeCredentialSet`/`decodePoolIdSet` loops are therefore bounded by the (≤16 MiB) input size, not by the declared count.
- **Mux framing enforces N2C protocol IDs and a per-message cap.** `Mux.N2C_PROTOCOLS = {0,5,6,7,9}` (`Mux.java:73`) rejects any SDU for an N2N id on the N2C bearer (MUX-A2), and `MuxChannel.MAX_MESSAGE_BYTES = 16 MiB` bounds each un-decoded message (`MuxChannel.java:425`). The connection cap (`MAX_CONNECTIONS = 64`) and the handshake watchdog (slow-loris on the handshake) are present and correct.
- **Per-protocol fault isolation is good.** Each N2C server (`LocalTxSubmissionServer`, `LocalStateQueryServer`, `LocalTxMonitorServer`) catches `RuntimeException`/`MuxException` and ends only *its* protocol (one log line, no stack trace, no log flood), leaving sibling protocols on the same connection serving — the intended STOR-13/STOR-15/N2C-A1 hardening. Server-only messages illegally sent by a client (`MsgAcquired`/`MsgResult`/`MsgAcceptTx`…) are rejected via `ProtocolException`.
- **Malformed GenTx on submit is handled.** `NodeToClientServer.admit` wraps `GenTx.extractStandaloneTx` in try/catch and returns `MsgRejectTx` rather than throwing out of the protocol thread; the mempool verdict (accept/reject-with-structured-error) is mapped to the wire correctly. The `[9]`-with-no-inner `getCbor(null)` NPE path is caught by the server and degraded to `MsgFailure` (no crash).
- **`peerselection/` is outbound peer discovery, not N2C attack surface.** It has explicit bounds (`LedgerPeers.MAX_RELAYS_PER_POOL = 32`, `PeerSharingDiscovery.MAX_COOLOFF_ENTRIES = 8192` with eviction, `CachingDnsResolver` positive/negative TTLs). Its maps are keyed by finite configured/ledger-sourced relay sets, not by unbounded client input. Nothing here is reachable from the local socket. Not a source of N2C findings.
- **LSQ query threads read a consistent ledger view.** `SnapshotNodeQueryState.ledger()`/`voteDelegation()`/`liveGovState()` resolve through late-bound `volatile Supplier`s that return the tracker's synchronized current `LedgerState`, and `SnapshotUtxoLsm` reads an immutable `head` (`volatile LedgerHandle`) per query, so a query does not tear against the single follow-loop writer (per the documented single-writer/immutable-handle contract).
