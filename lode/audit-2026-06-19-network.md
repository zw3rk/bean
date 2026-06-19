---
type: Audit
title: "Network-Layer Adversarial Review — cardano-bean (2026-06-19)"
---

# Network-Layer Adversarial Review — cardano-bean (2026-06-19)

**Scope:** the whole network layer — the multiplexer substrate (`network-mux`), the
CBOR decoder (`cbor`, the substrate every wire message is parsed from), the handshake
and connection-management layer, the N2N data protocols (ChainSync / BlockFetch /
KeepAlive), TxSubmission2, the peer-discovery / peer-sharing / DNS / peer-selection
subsystem, and the N2C local protocols (LocalTxSubmission / LocalStateQuery /
LocalChainSync / LocalTxMonitor). **Question asked:** can a malicious or buggy *network
peer* (or a flood of connections, or a local client) crash, hang, OOM, wedge, desync,
or otherwise attack a bean node through the network layer — and what does cardano-node's
network layer defend that bean (and Amaru) lack?

**Method.** Eight focused agents each read a slice in full and reported findings grounded
in `file:line`, cross-checked against the prior audits (`lode/audit-2026-06-12-security.md`,
`lode/audit-2026-06-13-security.md`) and the tx-fuzzer hardening work
(`lode/research/fuzzing/`). A ninth pass produced the cardano-node-vs-Amaru defence
reference from primary sources (current `IntersectMBO/ouroboros-network` + the local
`foliage` cabal cache + `pragma-org/amaru`). Every CRITICAL/HIGH/MEDIUM finding below
was **re-verified by hand against the current source** before inclusion. This review is
**read-only** — no code was modified.

---

## TL;DR

**The network *substrate* is genuinely well-hardened.** The classic remote crash / OOM
classes are closed: CBOR length-prefixes are bounds-checked before allocation,
`skipValue` is iterative with a `MAX_NESTING_DEPTH = 65536` backstop (no `StackOverflow`),
bignums are not decoded at the wire level, every mini-protocol has a real per-channel
reassembly cap (the `byteLimits` analogue, using the exact ouroboros `maximumIngressQueue`
values), the mux rejects unknown protocol-ids before allocating, connections are capped
**256 global + 32/IP**, and the previously-unbounded `TxSubmission2` `outstanding` map
(POOLCRY-2) is now capped at 1024. A peer **cannot** make bean allocate a giant buffer or
smash the stack from a small message.

**The real gaps cluster in three themes**, none a remote memory-corruption, each a genuine
adversarial exposure:

1. **No connection-progress enforcement.** bean bounds connection *count* but not
   *liveness/progress*: no write timeout, no per-protocol-state timeout, and the read
   timeout is *deliberately disabled* once a peer handshakes. This is exactly cardano-node's
   "inbound governor + per-state `timeLimits`" machinery that bean lacks. (§1)
2. **Header/block validation is monitor-only on the default follow path (CONS-1).** bean
   *detects* an invalid header from its upstream but adopts it anyway. Deliberate and
   soak-gated, but a live trust-your-upstream exposure. (§2)
3. **The peer-discovery / sharing / DNS subsystem has no address filtering or ingress
   bounds — but it is dormant** (gated behind experimental `--peers`/`--ledger-peers`; the
   peer-sharing client loop and `PeerSharingServer` are not wired into the live node). It
   must be hardened *before* P2P is switched on. (§6)

---

## Remediation status (2026-06-19)

All six prioritized recommendations below were implemented on `work/tx-fuzzer-hardening`
(TDD; each fix has a test). Every change was verified not to introduce an *over-strict*
follower-wedge: the connection/responder fixes are additive, and the decode-strictness
fixes (F2/F3/F4) were confirmed **node-rejects** against the actual cardano-ledger decoder
framework (`decodeSparse`/`SparseKeyed` rejects duplicate + unknown keys; `decodeFull`
rejects trailing bytes) and re-checked against the real-tx/golden/block-decode suites.

| Item | Fix | Commit |
|---|---|---|
| §1 MUX-W1 | egress write deadline (shared watchdog) | `network-mux: bound egress writes…` |
| §1 MUX-W2 / HS-2 | close mux on responder exit; bounded post-handshake idle timeout | `relay: bound post-handshake idle…` |
| §3 F1 | N2N responders catch `RuntimeException` + default uncaught handler | `network-protocols: N2N responders end cleanly…` |
| §4 N2C-A1 | malformed N2C frame ends only its protocol | `n2c: end the protocol cleanly…` |
| §4 N2C-A2 | bounded concurrent by-address scans | `n2c: bound concurrent by-address…` |
| §6 PS-1 | public-address filter on discovered peers | `peerselection: filter non-public…` |
| §6 PS-5 / PS-3 | DNS timeout + result caps; known-set ceiling | `peerselection: bound DNS resolution…` |
| §5 F2/F3/F4 | trailing-byte / dup-key / unknown-witness-key rejection | `ledger-conway: tighten standalone tx decode…` |
| §2 CONS-1 | **no change** — owner-gated on the G1 soak; `--peers` already enforces | — |

**Residual §7 LOW/defense-in-depth — now also DONE** (second remediation pass, commits
`3cf94d5c`..`326e3eec`; each TDD'd, formatted, module checks green):

| Item | Fix | Commit |
|---|---|---|
| TxSub Word16 (Finding A) | range-validate ack/req (reject > 65535) | `txsubmission2: range-validate Word16…` |
| §5 F5 | reject a non-258 tag on a set field (verified node-rejects via `decodeSet` ≥9) | `ledger-conway: reject a non-258 tag…` |
| §7 F6 | explicit depth cap on `Builtins.skipCborValue` | `plutus-uplc: explicit depth cap…` |
| §7 MUX-A1 / MUX-A2 | per-SDU cap (per-protocol) + per-bearer protocol allow-set | `mux: per-bearer protocol allow-set…` |
| §1 HS-1 | N2C handshake timeout watchdog | `n2c: bound the handshake…` |
| §7 CONS-9 | explicit 16 kB DoS bound on a followed header | `chainsync: explicit DoS size bound…` |
| §7 HS-3 / PS-2 | IPv6 /64 per-IP grouping + cap peer-share reply | `relay/peersharing: IPv6 /64…` |
| N2N-PTS-1 | cap ChainSync FindIntersect points (1000) | `chainsync/ledgerpeers: cap FindIntersect…` |
| PS-6 | per-pool ledger relay-count cap (32) | `chainsync/ledgerpeers: …per-pool relays` |

**PS-4 (PeerSharingServer "share only opt-in peers") — no code change, deferred seam.** The
server already truncates a reply to the requested amount; the opt-in/sharing policy belongs to
the peer-source the governor injects when P2P is wired (it isn't today). Nothing to fix in the
server itself.

**Owner-gated, no change:** CONS-1 / CONS-5 / CONS-10 (Praos header validation is monitor-only
on the default follow path; the enforce-flip is gated on the G1 soak — the `--peers` multi-peer
path already enforces via `PeerHeaderValidator`).

> MUX-A1 note: the audit's "enforce the 12288 SDU max on ingress" was **wrong** — foliage
> `decodeMuxSDU` reads SDUs up to the 16-bit max with no read-side 12288 limit, so a flat cap
> would break interop. The implemented fix instead bounds a single SDU at the protocol's
> reassembly cap (what the node's per-protocol ingress queue enforces).

**Genuinely left as INFO / by-design** (not "fix" items): N2N-KA-1 (KeepAlive has no rate
limit — 1:1 echo, no amplification, matches cardano-node), MUX-Q1 (reassembly cap is a
buffer bound, not a backpressure queue — bounded, by design).

> MUX-Q1 — a backpressure queue would be **worse here, and would diverge from cardano-node**.
> Verified against the foliage mux source: cardano-node's single-thread demuxer
> (`Network/Mux/Ingress.hs`) does **not** backpressure — on a full per-protocol ingress queue
> it `throwSTM MuxIngressQueueOverRun` (tears the connection down), byte-for-byte what bean's
> `MuxChannel.append` does. That is deliberate: (1) with one shared demuxer per bearer,
> blocking on a full channel would head-of-line-block <em>every</em> protocol on the
> connection; (2) flow control belongs at the protocol layer — the windowed protocols
> (BlockFetch in-flight, TxSubmission2 ack/req, ChainSync pipelining) size the generous
> per-protocol cap so it is never approached under correct operation, so an overrun signals a
> flow-control <em>violation</em> that should drop the peer, not be masked by stalling; (3)
> throw-on-overrun is deterministic (no indefinite stall needing a separate reaper). bean is
> already faithful; no change.

---

## Cross-branch reality check (the audit/remediation above is master-scoped)

The "dormant / not-wired" framing for the peer-discovery subsystem (§6) is accurate for **master**
and `work/tx-fuzzer-hardening`, but **stale relative to the in-flight `m8-net-genesis-sync` branch**
(10 ahead / 12 behind master, not merged). That branch adds a `node-app/.../sync/` package
(`FromGenesisSync`, `PeerDiscovery`, `GenesisSyncProbe`) — a **trustless from-genesis N2N sync with
live P2P discovery + parallel multi-peer BlockFetch + continuous/transitive PeerSharing**. So P2P
*is* wired there (in its own `*Main` entry points, not the default `FullNodeMain` follow).

Implications:
- **PS-1 gap on M8 (ported):** M8's live `PeerDiscovery` dialed every discovered / peer-shared
  address **unfiltered** (no loopback/private/own filter), and the `PublicAddressFilter` from this
  remediation isn't on that branch. PS-1 was ported there (applied in `PeerDiscovery.toPeer`, which
  every discovery path funnels through; seeds — operator roots — stay unfiltered).
- **CONS-1/5/10:** still **monitor-only on the default single-peer follow path** on *all three*
  branches (`HeaderMonitor` "never throws/rejects"). Enforcement exists only in the multi-peer
  `PeerHeaderValidator` (`--peers`); M8's `FromGenesisSync` explicitly defers header enforcement
  ("layered separately") — its new commits add transport/storage, no header validator. So the
  enforce-flip is **not** done anywhere on the default path.

---

## Deployment framing (decides every severity)

The exposed surface depends entirely on how the node is run:

| Mode | How | Exposed surface |
|---|---|---|
| **Default follower** (`make node`) | dials **one** configured upstream relay; duplex-serves responders back to *that* peer | one trusted-by-config upstream + **N2C** (local, `0600`) |
| **Relay** (`--listen <port>`, `FullNodeMain.java:513`) | adds the inbound `RelayServer` accept loop | **arbitrary untrusted inbound N2N peers** |
| **P2P** (`--peers` / `--ledger-peers`; OFF by default, `FullNodeMain.java:145-152`) | adds ledger-peer discovery + DNS via the governor | ledger/DNS-sourced peers |

The default follower's *untrusted* surface is small (the local N2C socket + whatever its
single configured upstream sends). The findings get their teeth when bean runs as a
**public relay/SPO** — the role the project is building toward. `PeerSharingServer` is
**not referenced anywhere in `node-app`** (grep-confirmed) — the peer-sharing *server* is
dormant too; `NodeToClientServer` starts unconditionally (`FullNodeMain.java:520`) so N2C
is live by default.

---

## §1 — Connection-progress DoS cluster — MEDIUM (HIGH for a public `--listen` relay)

The strongest theme: four findings, one root cause — **bean enforces no liveness once a
connection is established.**

- **MUX-W1 — no write timeout; a slow / zero-window peer pins the egress lock.**
  `Mux.writeSdu` holds `synchronized (egressLock)` across `bearer.writeFully`
  (`Mux.java:273,294`); `StreamBearer.writeFully` is a blocking `out.write()`/`flush()`
  with **no write deadline** (`StreamBearer.java:70-77` — Java's `SO_TIMEOUT` governs reads
  only, *verified*). A peer that opens a large BlockFetch reply then stops reading (zero
  TCP receive window) blocks that write indefinitely, starving **every other protocol's
  egress** on that connection; ×256 connections = parked serving threads.
- **MUX-W2 — teardown can't unblock the stuck writer; the serve thread `join()`s forever.**
  `RelayServer.serve` blocks on `chainSync.join()`/`blockFetch.join()`
  (`RelayServer.java:199-204`) with no interrupt; closing the stream may not unpark a
  virtual thread parked mid-`write`. Slot + thread leak. This is the open **C8 "hang"**
  vector, on the write path.
- **HS-2 / N2N-TL-1 — no idle read timeout on *accepted* inbound; only OS keepalive (~2h)
  reaps a silent peer.** After a successful handshake `RelayServer.serve` does
  `socket.setSoTimeout(0)` ("version agreed: no steady-state read timeout",
  `RelayServer.java:169`, *verified*). A peer that handshakes then goes silent holds its
  global + per-IP slot indefinitely; an N2N responder thread parks forever in
  `MuxChannel.receive`'s `more.awaitUninterruptibly()`.
- **HS-1 (LOW)** — N2C inbound has *no* handshake timeout at all (a local client that
  connects and stalls holds one of the 64 N2C slots); mitigated by the `0600` socket.

**cardano-node defence:** per-state `timeLimits` (ChainSync `CanAwait` 10 s, `MustReply`
601–911 s, BlockFetch 60 s, TxSub 10 s, Handshake 10 s) plus the inbound governor's
`protocolIdleTimeout = 5 s` and `AcceptedConnectionsLimit` (hard 512 / soft 384 / delay
5 s). bean has the *count* caps (256 + 32/IP) but not the *time* limits.

---

## §2 — CONS-1: Praos header validation is monitor-only on the default follow path — CRITICAL (standing, deliberate / soak-gated)

*Verified.* `HeaderMonitor.check` is documented "**Never throws and never rejects —
monitor mode**" (`HeaderMonitor.java:246`); `NodeFollower.flushBatch:488` calls it and
**discards the boolean**. `--enforce-validation` wires only the CONS-2 *body* phase-1
`BlockValidator` (`FullNodeMain.java:416`) — the `HeaderMonitor` constructor takes **no**
enforce parameter (`FullNodeMain.java:452-463`) and is built **only for Preview/Preprod**
(`systemStart.isPresent()`, `:450`), so on **mainnet there is no Praos header validation
on the follow path at all**. A malicious/buggy upstream serving a header with a forged
VRF/KES/ocert is **adopted** — bounded only by CONS-3 body-hash integrity (which proves
the body matches the header, not that the header is valid).

Fair framing: the validation *logic* is proven correct against the live oracle (the G1
soak — byte-identical nonces, header = 0 divergences across Preview/Preprod), so this is
not "bean's checks are wrong." It is that bean **does not act on a detected divergence**
on the single-peer default path. The multi-peer `--peers` path *does* enforce
(`PeerHeaderValidator` returns `false` to reject). The enforce-flip is deliberately gated
on the G1 cross-boundary nonce soak ([roadmap §9.1]). Still the #1 consensus-layer
exposure for any default-path deployment.

---

## §3 — F1: N2N responder loops catch only `MuxException`; malformed CBOR silently kills the protocol thread — MEDIUM

*Verified.* `BlockFetchServer.run` (`:46-50`), `KeepAliveServer.run` (`:37-42`), and
`TxSubmission2Server.run` (`:58-130`; the `receive` at `:115` is not in any `try`) catch
**only `MuxException`**, while `MuxChannel.receive` catches only `CborUnderflowException`
(`MuxChannel.java:143`). A malformed-but-buffered CBOR message from an untrusted inbound
peer throws `CborException`/`ProtocolException` straight onto a **bare virtual thread with
no uncaught-exception handler anywhere in the codebase** → that responder dies silently
(stderr trace only), the connection becomes a partial zombie, and the slot is held
(compounds §1). The N2C servers were already hardened to `catch (RuntimeException)`; the
N2N responders were not. **cardano-node** treats a malformed message as a protocol
violation and tears the connection down cleanly. **Fix:** widen the N2N responder catches
to `RuntimeException` + add a default uncaught-exception handler that logs-and-closes.

---

## §4 — N2C local protocols (local, `0600`) — MEDIUM each

- **N2C-A1 — a malformed frame on the LocalTxMonitor / LocalTxSubmission channel drops the
  *whole* connection.** `LocalTxMonitorServer.java:50-52` / `LocalTxSubmissionServer.java:47-49`
  `throw` on a decode error → escapes to `NodeToClientServer.serve` (`:220`) → closes the
  mux → kills any in-flight `transaction submit`/`query` on the same connection. The
  STOR-15 fix was applied only to LSQ (which now `return`s cleanly). Apply the same
  `return`-this-protocol pattern.
- **N2C-A2 — `query utxo` by-address is an unbounded, spammable O(total-UTxO) mmap scan**
  (`SnapshotUtxo.byAddress:250-273`, fresh `mmap` + linear scan of ~3–12M entries per call,
  no rate limit/cache/cost bound). A local client loop pegs a core. Mitigated: it is
  *unsynchronized* so it does not stall block-following, and the whole-UTxO dump is not
  offered (empty address set → empty map).

**Re-verified resolved/OK:** STOR-15 (LSQ malformed-query → clean `return`, **RESOLVED**);
STOR-5 (`0600` + 64-cap, pre-handshake, no slot leak); LocalChainSync holds no ChainDb
monitor while a slow client stalls; LocalTxMonitor snapshot is a reference copy that does
not pin the mempool lock.

---

## §5 — CBOR decode-leniency divergences (consensus-split class) — MEDIUM

On the tx/block decode path bean is more lenient than the Haskell ledger — the
**Poison-Piggy / Dugite family** (accept-what-the-network-rejects → mempool/diffusion
divergence). These overlap the tx-fuzzer's known **C7** work-item; confirmed still-open:

- **F2** — no trailing-byte check after a standalone tx (`ConwayTx.decodeTransaction:78-97`
  never calls the existing `hasRemaining()`).
- **F3** — duplicate CBOR map keys accepted (last-wins) in tx body & witness set
  (`ConwayCbor.forEachMapEntry:74-85`, no seen-key tracking).
- **F4** — unknown *witness-set* keys silently skipped (`ConwayTx.java:1058`); the tx
  *body* correctly throws (`:352`).
- **F5 (LOW-MED)** — set tag 258 is treated as optional and its tag value is not asserted
  `== 258` (multiple set fields in `ConwayTx`).

Partly mitigated today because the default node is monitor-mode (does not forge/enforce)
and refuses Plutus txs — but a relay that *diffuses* an over-lenient tx is the exact split
risk. **TX-14 (duplicate set inputs) is RESOLVED** (`ConwayTx.java:960-966` throws).

---

## §6 — Peer-discovery / sharing / DNS — HIGH *if enabled*, currently DORMANT

The least-audited subsystem and the richest in latent issues — but **none is active in the
default node** (the governor needs `--peers`+`--ledger-peers`; the peer-sharing client loop
and `PeerSharingServer` are not wired in). Gate these **before switching on P2P**:

- **PS-1 (HIGH-latent) — no address filtering anywhere.** Peer-shared, DNS-resolved, and
  ledger-peer relay addresses are dialed with **no** loopback/private/link-local/multicast/
  `0.0.0.0`/own-address filter (`PeerSelectionLoop.completePeerShare:335-339`,
  `SystemDnsResolver:48-58`, `LedgerPeerSource.peerAddress:103-122`). Amplification / SSRF /
  poisoning — cardano-node filters all of these.
- **PS-2 / PS-3** — peer-shared reply has no count cap (mitigated by the 5760 B PeerSharing
  ingress cap → ~800 entries max) and the `known` set has no insert-time ceiling.
- **PS-4** — `PeerSharingServer` would leak the whole shared set (count *is* truncated to
  the requested amount; the opt-in / sharing-policy filter is a deferred seam) — dormant.
- **PS-5** — DNS has no result cap, no resolver timeout, no cache; a slow resolver stalls
  the (synchronous) re-sample.
- **PS-6** — ledger peers have no per-pool relay cap and relays are dialed unvalidated; **the
  stake-weighting eclipse-resistance is solid**, so steering is probabilistically hard.

**Verified-safe here:** `PeerAddress` decode (arity/discriminator/port range checked);
`PeerSelectionTargets` hard caps (active ≤ 100, established ≤ 1000, known ≤ 10000, invariants
enforced); local roots never churned out; churn timing **not** attacker-influenceable; no
divide-by-zero; per-action isolation in the selection loop.

---

## §7 — Lower-severity / defense-in-depth — LOW

- **TxSubmission2 Word16 truncation** — `(int) r.readUInt()` (`TxSubmission2.java:114-115`)
  silently wraps an over-range `ack/req` into range instead of rejecting; not exploitable
  (downstream clamps + the 1024 `outstanding` cap), conformance only.
- **MUX-A1** — inbound per-SDU payload is not bounded to the 12288 SDU max (a peer forces a
  64 KiB transient alloc per SDU; bounded, churns until the reassembly cap tears down).
- **MUX-A2** — N2C protocol-ids (5/6/7/9) are accepted on an N2N bearer with the 16 MiB cap
  (the allow-list is a single global `≤ 10`, not per-bearer).
- **CONS-9** — no explicit max-header-size check (bounded only by the 462 KB ChainSync
  ingress cap).
- **F6** — `Builtins.skipCborValue` recurses without an explicit depth cap (runs only inside
  budget-gated CEK eval on the 128 MiB DeepStack thread; not wire-reachable).

---

## Verified-bounded (the good news)

CBOR length-prefix allocation (`advance` checks `n > limit - pos` before any allocation);
depth / StackOverflow (iterative `skipValue`, all structured decoders raw-bytes or
`Deque`-based); indefinite-length never-terminating; bignum (not decoded at wire level);
integer underflow (always `CborUnderflowException`, never `ArrayIndexOutOfBounds`). Mux:
protocol-id allow-list (MUX-1), deliver-failure full teardown (MUX-5), 256 + 32/IP caps
(MUX-7), real per-protocol ingress caps (CS 462k, BF ~23M, TxSub 721k, KA 1408, HS/PS
5760 B). Handshake: 10 s timeout (N2N), highest-mutual-version with magic check, outbound
accept validation (N2N-7), no propose-map DoS (5760 B cap). BlockFetch: 200k-block +
256 MiB batch bound (N2N-2), server streams one block at a time (N2N-6), body re-hash before
apply (CONS-3), non-linking RollForward never mutates the UTxO (**N2N-10b FIXED**).
TxSubmission2: **POOLCRY-2 CLOSED** (1024 cap), consumer over-delivery rejected, no window
under/overflow, pipeline counter not peer-drivable.

---

## cardano-node vs bean vs Amaru

Headline: **bean and Amaru are at a similar maturity tier — both have the substrate, both
lag cardano-node's fine-grained per-state limits and full inbound governor.** Amaru is
*more* mature than older "single-trusted-peer" descriptions (its own mux, full-duplex
connection manager, inbound accept + responder protocols, server-driven TxSub window) — but
the research could *not* confirm Amaru has per-state byte/time limits,
`AcceptedConnectionsLimit` defaults, peer-selection target caps, churn, DNS bounding, or
PeerSharing either. So "what Amaru lacks" is largely the *same list* bean lacks.

| Defence (cardano-node value) | bean | Amaru |
|---|---|---|
| Mux SDU cap (12288 / 65535) | ✅ 12288 egress; ⚠️ not enforced on inbound (MUX-A1) | ✅ 65535 |
| Per-protocol **ingress byte cap** | ✅ real ouroboros `maximumIngressQueue` values | ⚠️ `max_buffer` exists, values unverified |
| Per-state **byteLimits** (small 64k / large 2.5M) | ❌ only the coarser per-channel cap | ❌ likely none |
| Per-state **timeLimits** (CS 10s/601–911s, BF 60s, TxSub 10s) | ❌ **none** (135 s connection-wide outbound; `setSoTimeout(0)` on accepted inbound) → §1 | ⚠️ connect/tx-fetch timeouts only; no per-state |
| Handshake timeout (10 s) | ✅ 10 s N2N; ❌ none on N2C (HS-1) | ⚠️ connect timeout 10 s; handshake-state unverified |
| Version negotiation (highest-mutual + magic) | ✅ | ✅ |
| **AcceptedConnectionsLimit** (hard 512 / soft 384 / delay 5s) | ⚠️ hard 256 + **32/IP** (no soft/delay) | ⚠️ "subject to limits", defaults unverified |
| **Protocol-idle reaping** (5 s) / prune | ❌ none on inbound (HS-2/N2N-TL-1) → §1 | ⚠️ three-strike/retry; not the full set |
| TxSub **Word16 server-driven window** (maxUnacked 10/100) | ✅ 1024 outstanding cap, consumer maxUnacked 10; ⚠️ Word16 truncation (§7) | ✅ `max_window` NonZeroU16 = 10 |
| BlockFetch in-flight watermarks / bulk concurrency (100 / 1) | ⚠️ count + byte batch bound (no watermark) | ⚠️ present, knobs unverified |
| **PeerSharing**: ≤255 reply, address filter, opt-in | ❌ no address filter (PS-1), no decode count cap (PS-2) — **dormant** | ❌ disabled / not implemented |
| **DNS** bounding / timeout | ❌ none (PS-5) — gated off | ⚠️ unverified |
| Peer-selection target caps + big-ledger trust | ✅ `PeerSelectionTargets` caps + stake-weighting (PS-6) — gated off | ⚠️ stage exists, caps unverified |

cardano-node's mature defences absent from *both* young nodes: per-state `byteLimits`/
`timeLimits`, the soft/hard/delay `AcceptedConnectionsLimit` + idle reaping, and (for bean's
dormant path) peer-sharing address filtering. Motivating incidents the §5 leniency findings
map to: the 2023 `CanonicalMap` MultiAsset crash, and the **Nov-2025 "Poison Piggy"**
over-long-hash decoder-leniency partition (~14 h split).

---

## Prioritized recommendations

1. **Close the connection-progress cluster (§1)** — highest-leverage, most clearly
   missing-vs-cardano-node. Replace `RelayServer.java:169`'s `setSoTimeout(0)` with a bounded
   idle read timeout (lean on the already-answered KeepAlive to keep healthy peers alive),
   add a write deadline / move egress to a bounded queue (MUX-W1), and bound the `join()`
   (MUX-W2). Do this **before** running a public `--listen` relay.
2. **Harden the N2N responder exception posture (§3 / F1)** — widen the N2N responder catches
   to `RuntimeException` and add a default uncaught-exception handler that logs-and-closes.
   Small, removes a whole class of silent zombie-thread failures on the untrusted path.
3. **Fix N2C-A1 (§4)** — make LocalTxMonitor/LocalTxSubmission end only their own protocol on
   a decode error (mirror the LSQ fix); add a cost/rate bound to `query utxo` by-address.
4. **Address the CBOR leniency divergences (§5)** as part of the tx-fuzzer C7 differential —
   trailing-byte assert, dup-map-key rejection, unknown-witness-key rejection.
5. **Gate the peer-discovery subsystem (§6)** — add a single shared public-address filter
   (PS-1) + DNS timeouts/caps (PS-5) + a `known`-set ceiling (PS-3) **before** enabling
   `--peers`/P2P or wiring peer-sharing.
6. **CONS-1 (§2)** is owner-gated on the G1 soak; nothing to change unless the team wants to
   flip header enforce on the default path sooner (the multi-peer path already enforces).

---

## Provenance & confidence

Eight slice agents + one cardano-node/Amaru reference pass, each grounded in `file:line`.
Load-bearing findings (§1 MUX-W1 & HS-2/`setSoTimeout(0)`, §2 CONS-1 monitor-only + no
header enforce param + Preview/Preprod-only construction, §3 F1 responder catch posture,
the `--listen`/`--peers` gating, `PeerSharingServer` not wired) were **re-verified by hand**
against the current source. Part-A cardano-node constants are exact from the local `foliage`
cache + current `ouroboros-network` master; all Amaru "Partial/Unverified" rows reflect what
could not be confirmed in-source within budget, **not** confirmed absence. The "Dugite"
finding and the "moog" tool could not be confirmed from public primary sources (flagged
unverified). No prior-audit fix regressed (MUX-1/5/7, N2N-2/6/7, N2N-10b, CBOR depth/count
guards, POOLCRY-2 all re-verified bounded). **Review-only — no code modified.**
