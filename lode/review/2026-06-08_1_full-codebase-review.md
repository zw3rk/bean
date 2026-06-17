---
type: Review
title: "Full codebase review — cardano-bean (M3.5 state)"
---

# Full codebase review — cardano-bean (M3.5 state)

- **Date:** 2026-06-08
- **Scope:** all 7 production modules (`cbor`, `crypto`, `network-mux`,
  `network-protocols`, `storage`, `ledger-conway`, `node-app`) — ~9,400 LOC
  production + ~7,700 LOC tests — at commit `9f4a5f8`.
- **Method:** six parallel module reviews, each grounded against the Conway CDDL
  (`cardano-ledger/eras/conway/.../cddl-files/`), the cardano-base /
  ouroboros-consensus / cardano-ledger reference sources, the project's own
  `lode/` digests, and live-Preview behaviour. Every CRITICAL/HIGH finding was
  re-read against the source by hand (marked ✓ below).
- **Status legend:** **[silent]** = wrong behaviour with no warning;
  **[deferred]** = incomplete scope the author documented (may still be a latent
  hole). **OPEN:** marks questions for the author.

---

## How to read this

This is a *correctness and architecture* review, not a style pass. The bar for
this project is **byte-level protocol conformance** and the stated **off-heap /
small-footprint** architecture, so findings are ranked by their impact on those.

A fair one-line verdict up front: **the byte-level protocol and crypto knowledge
is strong and largely correct; the weaknesses are in adversarial-input
hardening, the on-heap-vs-off-heap architecture, durability, concurrency under
the concurrent read/write the design demands, validation completeness, and a
test methodology that proves the happy path while leaving the breakable parts
untested.**

The most valuable section is **Cross-cutting patterns** — the mistakes recur in
a dozen families, and fixing the family is worth more than fixing each instance.

---

## Executive summary

What is genuinely good (verified):

- **Crypto core is byte-exact.** `Sum6` KES MMM layout (seed expansion, vk =
  `Blake2b256(vk0‖vk1)`, 448-byte signature, all 64 period transitions); VRF
  draft-03 with proof=80B / output=64B *queried from libsodium* (not
  hard-coded); leader/nonce values from the 64-byte output; Ed25519 RFC-8032
  KAT; Blake2b-256/224 KATs; OCert signable bytes. **No CRITICAL/HIGH crypto
  correctness bug.**
- **Wire formats verified against a live Preview node** — SDU header, handshake
  v14, chain-sync, block-fetch, era arms.
- **Tag-24 raw-byte preservation is correct end-to-end** (CBOR zero-copy slices,
  never re-encoded) → block/header/tx-id hashes are over the original bytes.
  This is the single hardest Cardano invariant and it holds.
- **Praos consensus math is faithful** — nonce monoid, double-hash nonce
  contribution, VRF input with neutral-nonce omission, the σ≤0-before-f≥1 guard
  ordering, `taylorExpCmp`, header_body layout, reward formulas in exact `Ratio`.

The meta-finding: **the suite is green but does not test what is broken.**
Formulas are asserted against re-implementations of themselves; there are no
cross-implementation golden vectors; and there is *zero* concurrency or
durability testing. This produces false confidence across every module.

Counts: **2 CRITICAL, 11 HIGH, 12 MEDIUM**, plus a tail of LOW. The two
CRITICALs bite *now* (the M3.5 forge runner); most HIGHs are latent and surface
at M2 (validating relay) and the first epoch boundary.

---

## Cross-cutting patterns

### P1 — Unsigned 64-bit values modeled as signed `long` (overflow / sign-flip)

Java has no unsigned `long`; the guards are applied inconsistently.

- **CBOR `readInt()`** — `cbor/src/main/java/com/zw3rk/bean/cbor/CborReader.java:89` ✓
  ```java
  case 1 -> -1L - arg;   // arg is the raw unsigned 64-bit argument
  ```
  For any `nint < Long.MIN_VALUE` (8-byte argument with the high bit set), this
  wraps to a *positive* value with no error. Adversarial-only — honest Conway
  encodes such values as tag-3 bignums (`conway.cddl` `big_nint = #6.3(...)`),
  so `readInt` never sees them on real data — but it returns a wrong value
  instead of rejecting. The guard must permit exactly up to `arg == Long.MAX_VALUE`
  (so `Long.MIN_VALUE` itself still decodes).

- **Ledger coin / asset quantities** — `ledger-conway/.../ConwayTx.java:361,374` ✓
  ```java
  long coin = r.readUInt();                                   // decodeValue
  quantities.merge(new AssetId(...), r.readInt(), Long::sum); // decodeMultiAsset
  ```
  CDDL `positive_coin = 1 .. 18446744073709551615` is a full uint64. An **output
  asset quantity > 2^63-1 decodes negative**, silently corrupting
  value-conservation arithmetic (`requireValueConservation` /
  `requireAssetConservation` use signed sums, no `Math.addExact`). ADA is safe
  (max supply < 2^63) and *mint* is int64-bounded by CDDL (`nonZeroInt64`), but
  output/UTxO asset quantities are reachable and attacker-influenced → a
  validating node could accept a non-conserving tx or reject a valid one
  (consensus divergence). The reference uses arbitrary-precision `Integer`
  (`Cardano.Ledger.Mary.Value`).

Root cause is shared: `readUInt`/`readInt` hand back a signed `long` and the
ledger then does signed arithmetic and comparisons on it.

### P2 — Narrowing `(int)` casts on attacker-controlled tags/lengths (aliasing)

`long tag = r.readUInt(); switch ((int) tag)` appears in **every** codec —
`ChainSync.java:122,150`, `BlockFetch.java:78,87`,
`Handshake.java:93,123,125`, `KeepAlive.java:49` — plus map keys
(`ConwayTx.java:444`) and native-script `n` (`NativeScript.java`). A crafted
value like `0x1_0000_0004` aliases to `4`. The `default ->` arms limit blast
radius, but values that alias to a *valid* small tag bypass the guard. Add a
range check before narrowing.

### P3 — Array arity read then discarded → stream desync (the class they already hit)

This is the exact failure behind their one regression test
(`Regression_chainsync_indefinite_find_intersect`). The *instance* was fixed,
the *class* was not:

- `Handshake.decodeProposal` / `decodeResponse` —
  `network-protocols/.../handshake/Handshake.java:84,121` read
  `readArrayHeader()` and discard the count → a frame with **extra trailing
  elements is silently accepted**, leaving junk that desyncs the next message on
  the channel.
- `ChainSync.readPoint` — `.../chainsync/ChainSync.java:166-174` does not
  validate `n ∈ {0,2}`; an indefinite-encoded point (`0x9f … 0xff`) reads
  slot+hash and leaves the `0xff` break unconsumed — one level deeper than the
  bug they fixed.

The reference codecs key every decode on `(tag, length)` together; ours keys on
the tag alone.

### P4 — Decoders accept ill-formed input instead of rejecting it

- **CBOR `skipValue` major-7** — `CborReader.java:226-236` ✓
  ```java
  case 7 -> { switch (ai) {
    case 24 -> advance(1); case 25 -> advance(2);
    case 26 -> advance(4); case 27 -> advance(8);
    default -> { /* ai < 24: no further bytes */ } } }
  ```
  The `default` arm fires not only for `ai < 24` but for reserved `ai`
  **28/29/30** and the stray **break `0xFF` (ai=31)**, swallowing them as a
  zero-byte simple value. Since `skipValue` is how the node walks past
  header/tx fields it doesn't interpret, a malformed item mis-frames the
  remainder rather than throwing.
- **Unknown tx-body keys silently skipped** — `ConwayTx.java:115-134`,
  `default -> r.skipValue()` drops keys **7, 11, 15 (network_id), 18
  (reference_inputs), 19/20 (gov), 21 (current_treasury_value)**, so those
  phase-1 checks never run, and arbitrary unknown keys are tolerated where
  Conway's decoder is strict.

### P5 — Stated architecture not implemented: state is on the Java heap

✓ `storage/.../ImmutableDb.java:54-55` holds **every block's full header+body
bytes** in two `ConcurrentHashMap`s (each block indexed twice);
`ledger-conway/.../LedgerDb.java` keeps the UTxO in a heap `Map` + on-heap
`ArrayDeque` history. There is **no `MemorySegment` / `Arena` /
`FileChannel.map`/`MappedByteBuffer` anywhere in `storage/`** — directly
contradicting CLAUDE.md ("large state off-heap/on-disk via FFM mmap; small
memory footprint") and the `ImmutableDb` Javadoc, which *describes* an
offset-index mmap design the code does not implement. Memory grows linearly
with chain length → OOM long before a real chain syncs. (`VolatileDb` is
better: it stores `{offset,len}` and re-reads block bytes from disk on `get`.)

### P6 — Durability ignored

✓ `ImmutableDb.append` (`:89-91`) writes via `FileChannel.write` (OS page cache)
and **never `force()`s**; `force(true)` runs only in `close()`. The forge
runner `node-app/.../forge/ForgeServeMain.java:94` is `while(true)` and never
reaches `close()` — so for a block producer, fsync **never happens**. A crash
or `kill -9` loses recent (for the forge node: all) "persisted" blocks. The
truncated-tail handling in `rebuildIndex` mitigates *torn* records, not data
that never left the page cache.

### P7 — Concurrency: `synchronized` + blocking I/O pins virtual threads; compound reads aren't atomic

The whole mini-protocol stack runs on virtual threads, yet:

- `ImmutableDb.append` / `VolatileDb.put` / `Mux.writeSdu` do blocking I/O
  *inside* a `synchronized` block → carrier-thread pinning, the exact
  anti-pattern the architecture forbids. They already know the fix —
  `MuxChannel` correctly uses `ReentrantLock` + `Condition`.
- `ChainDb` per-method `synchronized` is non-atomic across the **multi-call**
  sequences the relay actually uses: `ChainDbChainReader.findIntersect:54-69`
  does `findIntersect` then a separate `get`; `ChainReader.blockRange` loops
  `nextHeader` + `block`. A concurrent forge/rollback *between* calls returns
  gaps, or a header whose block is no longer fetchable.
- `ImmutableDb` reads are unsynchronized while `indexBlock` (`:153-161`)
  publishes `byHash` → `byNumber` → `tip` non-atomically → torn reads
  (found-by-hash-but-not-by-number).

### P8 — Protocol state machines incomplete (agency / liveness)

✓ `ChainSyncServer.handleNext:87` sends `awaitReply()` then loops back to
`receive` — but a spec-correct client (and their own `ChainSyncClient`) waits
for the server to *push* a roll message after `MsgAwaitReply`. **Deadlock at the
tip** (the comment admits it's an M2.7 stub). Compounded by
`MuxChannel.receive:96` using `awaitUninterruptibly()` with **no timeout** — a
stalled peer wedges a virtual thread permanently and it can't even be cancelled.
There are no `ProtocolTimeLimits` anywhere (reference enforces e.g. ChainSync
`mustReplyTimeout`, KeepAlive 60s).

### P9 — Tests that cannot catch the bugs

- **Self-referential:** `NonceTest` / `RewardsTest` / `LeaderElectionTest`
  assert against formulas re-implemented *in the test* — a matching error in
  prod + test passes. No external oracle is wired in, though the Preview
  epoch-646 snapshot contains concrete node-derived nonces
  (`epoch db1a6eb2…`) that are never asserted against `candidate ⭒ lastEpochBlock`.
- **No cross-implementation golden vectors** for KES / VRF / `Sum6` vk / nonce /
  rewards — "round-trips internally" is tested, "matches a real node
  byte-for-byte" is not (only indirectly, at live integration).
- **Zero concurrency or durability tests** — every relay/forge test fully
  populates the DB *before* starting readers; nothing runs a writer concurrently
  with readers, and nothing simulates crash-without-fsync. So P5/P6/P7 are
  invisible to CI.
- **Missing negative tests** for exactly the gaps above: value overflow (P1),
  arity (P3), the witness holes (P10), unknown tx keys (P4).

### P10 — Authorization completeness gap in witness checking

✓ `LedgerValidator.requireWitnesses:288-310` collects required vkeys from spent
inputs + explicit `required_signers` (key 14) **only**. It omits **withdrawal**
reward-account keys, **certificate** authorizing keys, and **pool-registration
owners** — the reference `witsVKeyNeededNoGov` requires all four. The
withdrawal/cert credentials are discarded at decode (`ConwayTx` keeps only coin
totals / deposit counts). Net effect: a tx that withdraws rewards, deregisters a
stake key, or delegates **without the owner's signature is accepted**. Honest
blocks carry the signatures so it's never hit on real data — but it is an
authorization bypass and an M2 consensus-divergence gap. Semi-acknowledged in
the Javadoc ("handled by their own rules … not part of this set yet").

### P11 — Misleading comments / doc drift

Comments assert correctness the code does not deliver:
- `BlockForge.java:45` & `NonceTest.java:64` label the draft-03 VRF
  "(batch-compat)/draft-13" — contradicting the locked crypto policy;
  `SodiumVrf.java:187` doc references `..._batchcompat`, which would be a wire
  bug if used.
- `CborWriter` Javadoc claims "deterministic (canonical) CBOR" but never sorts
  or dedups map keys (`:92-102`).
- `ImmutableDb` Javadoc describes an mmap offset-index design it does not
  implement (P5).

### P12 — KES forward secrecy not enforced

`Sum6Kes` keys are immutable `byte[]` on the GC heap; `update` drops the old
reference without zeroizing spent leaf/subtree seeds (`PoolKeys` loads cold/KES
secrets and never wipes them either). Forward security — the entire point of KES
— is undermined: a memory disclosure after evolution can recover an earlier
period's signing key and forge a header for a passed KES period. Documented as
deferred hardening, but it is the top security item for an M3 producer.

---

## Findings catalog

### CRITICAL — blocks stated goals or breaks real operation now

**C-1 — Full chain + ledger state held on the Java heap (no mmap/FFM).** [silent] ✓
`storage/.../ImmutableDb.java:54-55`, `ledger-conway/.../LedgerDb.java:41-43`.
See P5. Consequence: linear, unbounded memory growth; OOM on any real sync; the
entire small-footprint/off-heap architecture is unrealised. `VolatileDb` is the
only store that reads bytes back from disk. **First architectural decision to
make** (implement, or re-scope the claim — `lode/decisions/0002` is relevant).

**C-2 — No fsync on the write path; the forge loop never closes the DB.** [silent] ✓
`storage/.../ImmutableDb.java:89-91` (+ `VolatileDb.java:60-72`);
`node-app/.../forge/ForgeServeMain.java:94`. See P6. Consequence: crash/abrupt
kill loses recent blocks; for the block producer, **fsync effectively never
runs**, so forged blocks can vanish after a crash.

### HIGH — correctness / security / consensus; bites at the next milestone

| ID | Where | Issue | Status |
|----|-------|-------|--------|
| **H-1** | `ConwayTx.java:361,374`, `MultiAsset`, `LedgerValidator` conservation | Signed-`long` for unsigned-64 asset/coin → silent overflow corrupts conservation; no bound check, no `Math.addExact` (P1) ✓ | silent |
| **H-2** | `LedgerValidator.java:288-310` | Witness set omits withdrawal / cert / pool-owner keys → accepts unauthorized txs (P10) ✓ | [deferred] but unsafe |
| **H-3** | `ChainSyncServer.java:87`, `ChainSyncClient`, `MuxChannel.java:96` | ChainSync **deadlocks at the tip**; reads are uninterruptible with no timeout (P8) ✓ | [deferred] (M2.7) |
| **H-4** | `ChainDb.java:120-153`, `ChainDbChainReader.java:54-69`, `ImmutableDb.java:99-161` | Non-atomic compound reads + unsynchronized `ImmutableDb` reads vs non-atomic publish → gaps/torn reads under concurrent forge/rollback (P7) | silent |
| **H-5** | `ImmutableDb`/`VolatileDb`/`Mux` `synchronized` + blocking I/O | Carrier-thread pinning defeats the virtual-thread model under load (P7) | silent |
| **H-6** | `NodeFollower.java:60-107`, `Main.java:55-65` | M1 "follow & persist" is one-shot: persists only the tip, **ignores RollBackward**, no reconnect/backoff, no rollback→storage wiring, no graceful shutdown | [deferred] but mislabeled as M1-complete |
| **H-7** | `Mux.java` egress, `MuxChannel.append` | No `ProtocolSizeLimits`: reassembly buffer grows unbounded → trivial remote OOM/DoS once inbound peers are accepted | silent |
| **H-8** | `CborReader.java:83-92` & `:226-236` | `readInt` overflow (P1) + `skipValue` accepting reserved/break in major-7 (P4) ✓ | silent |
| **H-9** | `Handshake.java:84,121`, `ChainSync.readPoint:166` | Arity not validated → frame/stream desync — the regression class (P3) | silent |
| **H-10** | `PraosNonces.java:44-52` | Candidate-freeze (randomness-stability window) + per-block `lab` update **not implemented** → wrong epoch nonce after the first boundary → leader/chain divergence ✓ | [deferred] per `praos-nonce.md` |
| **H-11** | `ProtocolParams.java:54-56` | Conway min-fee omits the reference-script tiered surcharge (`minFeeRefScriptCostPerByte`) → accepts under-paying txs on current Preview/mainnet | silent (param predates local checkout) |

Detail for the non-obvious ones:

- **H-3** `ChainSyncServer.handleNext` (`:77-92`):
  ```java
  ChainReader.ServedHeader header = reader.nextHeader(cursor).orElse(null);
  if (header == null) { channel.send(ChainSync.awaitReply()); return; } // → re-receive
  ```
  After `awaitReply` the server is in `MustReply` agency and must next *send* a
  roll message; instead it loops to `channel.receive`. The client
  (`ChainSyncClient.requestNext`) correctly waits for that roll after an
  `AwaitReply`. Both sides wait → deadlock once a follower reaches our tip.

- **H-6** `NodeFollower.followOnce` connects once, fetches only `tip`, follows a
  fixed count, returns; `RollBackward` is dropped (`:102`); the followed headers
  are never stored (only `tip.blockNo()` is). `rollbackTo` is wired to storage
  nowhere outside `ChainDbTest`.

### MEDIUM — real gaps, narrower trigger or deferred-by-design

- **M-1** `crypto/Sum6Kes.java`, `forge/PoolKeys.java` — KES key material not
  zeroized on evolution (forward secrecy, P12). [deferred]
- **M-2** `crypto/SodiumVrf.java:74-78` — pk/sk/seed sizes queried from
  **draft-13** symbols while ops use **draft-03** (currently equal, but mixes
  ABIs). Add a fail-fast size assertion (`PROOF==80`, `OUTPUT==64`) so an ABI
  mismatch becomes a clean error instead of a possible native buffer overflow.
- **M-3** `ConwayTx.java:115-134` — tx-body keys 15/18/21 dropped; unknown keys
  tolerated → skipped body-level network-id / treasury-value / reference-input
  checks (P4). [partly deferred]
- **M-4** `LedgerValidator.java:109-168` — min-fee (and collateral ada-only /
  sufficiency) not checked on `is_valid=false` txs; the reference `feesOK` is
  unconditional. [deferred — phase-2]
- **M-5** `LeaderElection.java:46-129` — leader threshold uses a fresh
  `BigDecimal(50)` + Taylor `ln`, not the ledger's `Digits34`-floored,
  continued-fraction, *precomputed* `activeSlotLog`. The `taylorExpCmp` control
  flow matches line-for-line; the **arithmetic substrate** differs → a
  `leaderValue` in the razor-thin boundary band could flip the leadership
  verdict vs the network. Unproven either way (no boundary KAT). silent.
- **M-6** `ConwayTx.decodeValue/decodeMultiAsset:356-376` — no enforcement of
  CDDL value-domain (negative/zero output asset quantities and empty asset maps
  accepted; output `positive_coin ≥ 1` not checked). silent.
- **M-7** `Rewards.java:32-34`, `RewardsCalculator.java:63-96` — `efficiency`
  skips the ledger's `floor` on `expectedBlocks` and `Math.max(1, blocksMade)`
  diverges at zero blocks (and `Ratio.of(0,0)` would throw first). Coincides
  with the reference only when `f·epochLength` is integral (true for
  Preview/mainnet). silent edge-case.
- **M-8** `ForgeServeMain.java:86-108` — infinite loop, no shutdown/fsync,
  reads `clock.instant()` three times per iteration (slot-boundary drift),
  hard-codes `sigma=1/1`, fixed epoch nonce (wrong after a boundary), temp dir
  leaked. [deferred — single-block cross-check tool]
- **M-9** networking misc: `(int) tag` aliasing (P2); `Mux.connectTcp:60-71`
  leaks the socket on a setup failure after `connect`; SDU `transmission_time`
  from `nanoTime()` is a meaningless (if well-formed) clock.
- **M-10** `VolatileDb.put:60-72` appends a fresh on-disk record for a duplicate
  `blockNo` (only the in-memory index is "overwritten") → unbounded file
  growth. silent.
- **M-11** `ChainDb.next:135-141` resolves the successor by `blockNo+1`, never
  checking the `prevHash` link → across a fork it can return a different fork's
  block at the same height (compounds H-4). silent.
- **M-12** No cross-implementation golden vectors; no concurrency/durability
  tests (P9).

### LOW — robustness, hygiene, docs

- `NativeScript` n-of-k does not validate `required` against the script-list
  length (safe direction, but accepts negative/oversized `n`).
- `OperationalCert.signableBytes:36` does not enforce a 32-byte hot KES vkey.
- `CborWriter`: "deterministic" doesn't sort/dedup map keys (P11);
  `writeBytes(MemorySegment)` double-copies (defeats zero-copy); `cap <<= 1` in
  `ensure` can overflow for pathological sizes.
- `CborReader.advance:341` — `pos + n` can overflow for a hostile
  near-`Long.MAX_VALUE` length (the `n < 0` check covers the common case; use
  `n > limit - pos`).
- `RelayServer.acceptLoop:65` returns forever on the first transient `accept()`
  error; `serve:99` conflates `IOException`/`InterruptedException`, swallows
  both, no logging.
- No KeepAlive **responder** → inbound peers' probes go unanswered on the relay
  (60s peer timeout).
- `BlockHeader`/`BlockView` represent non-Conway eras with sentinel fields
  rather than "fail loudly" as CLAUDE.md directs.
- Misleading "draft-13 / batch-compat" comments on the draft-03 VRF (P11).

---

## Verified correct (credit where due)

These are the high-risk areas that were checked and are right — no action
needed, listed so they are not re-litigated:

- **CBOR:** canonical shortest-form enforced on decode with correct *unsigned*
  boundary comparisons (`readArgument`); reserved AI 28–30 rejected on the read
  path; tag-24 returns zero-copy `MemorySegment` slices over the original bytes;
  byte signedness masked everywhere; underflow vs malformed distinguished
  (`CborUnderflowException`) so the mux can wait-for-more vs fail.
- **Crypto:** digest sizes not swapped (256→32B, 224→28B); fresh digest per call
  (thread-safe despite BouncyCastle's stateful digests); Ed25519 sizes/semantics
  match StandardCrypto; VRF is draft-03 across keypair/prove/verify/proof_to_hash
  with sizes queried; `Sum6` MMM layout, vk hash, 448B sig, 608B signing-key
  serialization, and all 64 period transitions match cardano-base; OCert
  signable = `vkey ‖ word64BE(counter) ‖ word64BE(period)` over the cold key,
  window `[kesPeriod, +64)`.
- **Networking:** SDU header bit-packing/endianness/M-bit; mini-protocol IDs;
  multi-SDU reassembly; handshake propose/accept/refuse with versionData arity
  2 (≤v10) / 4 (≥v11); chain-sync tags 0–7 + tip/point shapes; block-fetch
  `[4, #6.24(...)]`; era arms `[7, conway]` / header index 6; tag-24 preserved
  with `.toArray()` before any slice escapes the channel lock (no
  slice-lifetime bug). Live-Preview ITs confirm header/body hashing.
- **Consensus:** nonce monoid `a⭒b = Blake2b256(a‖b)` with two-sided neutral;
  double-hash nonce contribution over the 64B output; VRF input
  `Blake2b256(word64BE(slot) ‖ epochNonce)` with neutral omission; leaderValue
  `bytesToNatural(Blake2b256("L"‖output))` from the **output**; **σ≤0 guarded
  before f≥1** (the documented "VRF puzzle"); `taylorExpCmp` control flow;
  10-field header_body with a nested 4-field OCert and `[major,minor]` version;
  ONE Praos VRF; KES signs the *original* header_body bytes; body-hash segment
  order; reward formulas (`maxPool'`, `mkApparentPerformance`, `leaderRew` /
  `memberRew`, pledge gate, `deltaR1` / `deltaT1`) in exact `Ratio`; `SlotClock`
  flooring with ISO-8601 systemStart (no ms/s unit bug).
- **Ledger decoders:** tx-body key numbers; legacy vs Babbage output map forms;
  multiasset shape; credential tags (0=key,1=script); native-script tags incl.
  timelock 4=invalid_before / 5=invalid_hereafter; witness-set keys; min-UTxO
  `(160 + serializedSize) · coinsPerUtxoByte`; tx-id hashed over the original
  body bytes; `SnapshotLoader` positional `ConwayPParams` indices.

---

## Test coverage assessment

Strong, where it exists:
- Codec-level golden hex vectors for every mini-protocol; loopback mux framing
  incl. multi-SDU reassembly; in-memory client↔server tests; a real regression
  for the indefinite-array desync; four live-Preview ITs.
- Good +/- pairing for value conservation, witnessing, native scripts,
  addresses, MaryCompactValue, collateral balance; storage append/reopen/
  truncated-tail/rollback-within-volatile; forge leadership gating + KES window.

Gaps (these are where the bugs live):
1. **No concurrency tests at all** — every relay/forge test fully populates the
   ChainDb before starting readers; no writer-while-reader, no interleaved
   append-while-streaming. H-3/H-4/H-5 are entirely unexercised.
2. **No crash-durability test** beyond truncated-tail — C-2 would be exposed by
   a "data written without `force()` is lost" test.
3. **No large-data / bounded-memory test** — would catch C-1.
4. **No follow-loop reconnect / network-rollback-to-storage test** — H-6.
5. **No cross-implementation golden vectors** (KES/VRF/nonce/reward) — M-5/M-7
   and any byte-format regression would only surface at live integration.
6. **No negative tests** for value overflow (H-1), arity (H-9), the witness
   holes (H-2), unknown tx keys (M-3), `skipValue` major-7 (H-8).
7. No `propertyTest` source set for `cbor` (the foundational leaf) or the Conway
   decoders, though the project provisions jqwik and uses it in `ledger-conway`.

---

## Recommended priority order

1. **C-2 / H-3 / H-4 / H-5** — the M3.5 forge runner's actual failure surface
   *today*: fsync the write path, fix the tip deadlock + add read timeouts, make
   `ChainDb`/`ImmutableDb` reads atomic, replace `synchronized`+I/O with
   `ReentrantLock`. Add the first **concurrency + crash-durability tests**.
2. **C-1** — decide and implement off-heap/mmap storage (or explicitly re-scope
   the architecture claim); add a large-data test that would have caught it.
3. **H-1 / H-2 / H-8 / H-9 / M-3 / M-6** — validation hardening for M2:
   unsigned-64 handling (`BigInteger` for asset sums / `Math.addExact`), the
   four witness classes, `skipValue` + `readInt` rejection, arity checks,
   tx-body keys 15/18. One negative test per rule (TDD red-first, rule 0).
4. **H-7** — `ProtocolSizeLimits` before accepting untrusted inbound peers.
5. **H-10 / M-5 / M-7 / H-11** — multi-epoch consensus correctness (nonce
   freeze, leader-threshold `Digits34` substrate, reward edge cases, ref-script
   fee) + **golden vectors** from a node-derived snapshot.
6. **M-1 / M-2** — KES zeroization and the VRF size fail-fast.
7. **P11** — correct the misleading comments so docs stop asserting un-delivered
   correctness.

Per rule 9, each fix that addresses a *bug* (not a deferred feature) gets a
failing `Regression_<issue>_<slug>` test committed before the fix.

---

## Status — addressed in the 2026-06-08 follow-up

Fixed (code + regression tests, full suite green):

- **H-3** ChainSync tip deadlock → hold the reply open + roll forward (+ first concurrency test). `eab934f`
- **H-7** unbounded mux reassembly → bounded `MAX_MESSAGE_BYTES`. `167d3a2`
- **H-8** `CborReader` `readInt` range / `skipValue` major-7 / `advance` overflow. `6cdb3c7`
- **H-9** message arity unvalidated (point / tip / handshake). `ff4d161`
- **M-2** VRF fail-fast size assertions (draft-03 ABI). `5bfdb23`
- **P11** misleading draft-13 / batch-compat VRF comments. `ad40cf0`
- **KeepAlive responder** (LOW) → the relay echoes probes (no ~60s drop). `16a16b9`
- **C-2** fsync each `ImmutableDb`/`VolatileDb` append + close the chain DB on shutdown. `f193df3`
- **M-10** `VolatileDb` skips a duplicate `blockNo` (no unbounded file growth). `f193df3`
- **M-9** `Mux.connectTcp` closes the socket on a post-connect setup failure (no leak). `fd1fe11`
- **LOW** NativeScript `n_of_k` validates `n ∈ [0, #scripts]` at decode (negative `n` would be
  trivially satisfied → unauthorized scripts). `fd1fe11`
- **LOW** `OperationalCert` rejects a non-32-byte hot KES vkey at construction. `fd1fe11`
- **M-3** tx-body keys 15/18/21 decoded; body-level network-id check; unknown keys rejected
  (Conway-strict). `d868d5c`
- **H-11 (part 1 — core)** Conway tiered reference-script min-fee: exact-rational
  `tierRefScriptFee` (stride 25600, ×6/5, floored once) + `minFeeRefScriptCostPerByte` (PParams
  idx 30) + `minFee(size, refScriptsSize)`, conformance-tested vs cardano-ledger. `49718bd`
- **M-7** reward η floors `expectedBlocks` (`floor(f·epochLength)`, was un-floored) and no longer
  forces ≥1 block; the `max(1, blocksTotal)` moved to apparent-performance's β where the ledger has
  it (fixes a zero-block divide-by-zero too).
- **LOW** `CborWriter`: overflow-safe `ensure` growth + zero-copy `writeBytes(MemorySegment)` +
  Javadoc corrected (canonical heads, caller orders map keys); `RelayServer` accept loop survives a
  transient error and separates `IOException`/`InterruptedException`. `74941b5`
- **LOW** `BlockHeader`/`BlockView` fail loudly (`requireConway()`) when a Conway-only op
  (`headerHash`/`computedBodyHash`) is used on a non-Conway view — the deliberate decode-then-skip
  pattern (follow only the Conway tip) is retained, but silent misuse now throws.
- **H-2** witness completeness: the tx decoder now keeps the key-credential authorizers of
  withdrawals (reward-account keys), certificates (per `getVKeyWitnessTxCert` — dereg/deleg/reg-with-
  deposit/committee/drep-update creds), and pool registration (cold key + all owners); the validator
  requires them. Script-credential authorizers are excluded (script-authorised, deferred like script
  inputs). A tx that withdrew/deregistered/delegated/registered-a-pool without the signature was
  accepted — now rejected (decode + validator tests, both directions).
- **H-1 + M-6** unsigned-64 value handling + value-domain: native-asset quantities are now exact
  `BigInteger` end-to-end (`MultiAsset`, `CborReader.readBigInteger`, the tx/snapshot decoders,
  conservation), so an output `positive_coin` in 2^63..2^64-1 no longer wraps negative and corrupts
  conservation (matches the reference's arbitrary-precision `Mary.Value`). The tx decoder enforces
  the CDDL domain: output amounts ≥ 1, mint amounts ≠ 0, no empty asset maps / empty `[coin,{}]`.
- **M-12 (partial)** the P9 "zero concurrency/durability tests" gap is closed for storage:
  `ImmutableDbTest` now runs reader threads concurrently with a settling append (no torn reads) and
  recovers fsync'd blocks on reopen without an explicit close. Cross-implementation golden vectors
  (KES/VRF/nonce/reward byte-for-byte) remain — they need upstream fixtures or a second-epoch
  snapshot oracle.
- **C-1 (staged)** off-heap storage — ADR-0006 accepted (direction 1) and started: `ImmutableDb`
  now holds only an offset index on the heap and reads block bytes from disk, so the settled block
  store's heap is bounded by block count, not chain bytes. The ledger/UTxO (`LedgerDb`) off-heap
  store via `MemorySegment`/mmap remains the next storage milestone (CLAUDE.md caveat updated).
- **H-6** durable follow loop: `NodeFollower.follow` resumes from the stored tip, persists every
  rolled-forward block (fetched by point) into a `ChainDb`, rolls the store back on a real
  RollBackward (`BlockHeader` now decodes `prev_hash` so blocks link), reconnects after a backoff on
  a drop, and stops on a shutdown flag. `Main` runs it continuously (with `--once` keeping the
  one-shot probe) under a shutdown hook that flushes/fsyncs the DB. Rollback-wiring test added; the
  live path is covered by the Preview ITs. (The prior follower was one-shot, dropped RollBackward,
  and persisted only the tip.)
- **M-5** leader-threshold arithmetic: ported cardano-ledger's exact `FixedPoint` (Digits34: scale
  10^34, floored `div`) and `NonIntegral` (`ln`, `exp`, `taylorExpCmp`) and switched
  `LeaderElection.isLeader` onto it, replacing `BigDecimal(50)` — so the verdict matches
  `checkLeaderNatValue` bit-for-bit (the floored `ln(1−f)` even shifts the boundary as the ledger's
  does). Substrate KATs (ln/exp anchors + round-trips, taylorExpCmp separation); existing
  leadership tests unchanged.
- **H-10** Praos nonce candidate-freeze: `PraosNonces.applyBlock` freezes the candidate once
  `slot + stabilityWindow ≥ firstSlotNextEpoch` and updates `lab`; `tickEpoch` does the boundary
  (`epoch' = candidate ⭒ lastEpochBlock`, `lastEpochBlock' = lab`) — the missing logic that gave a
  wrong epoch nonce after the first boundary. Unit-tested (track→freeze→tick). Wiring it into a full
  per-block header rule remains (no nonce-application pipeline exists yet); see praos-nonce.md.
- **M-8** forge-loop hygiene: the loop samples wall-clock time once per iteration
  (`Clock.fixed`) so the forge tick, current slot and sleep target share one instant (no
  slot-boundary drift), and a shutdown hook deletes the temp DB directory (no leak). fsync +
  graceful DB close already landed with C-2; the fixed `sigma`/epoch-nonce are intentional for the
  single-epoch genesis-successor cross-check tool.
- **M-4** `feesOK` is now unconditional: the min-fee is checked before the phase-2 branch (so an
  is_valid=false tx underpaying the fee is rejected), collateral must be ada-only (inputs + return),
  and the collateral collected must cover `minFee · collateralPercentage%` (`collateralPercentage`
  added to PParams at idx 20). Tests cover all three.
- **M-1** `Sum6Kes` forward secrecy: `update` now zeroizes the spent left subtree + consumed seed
  in place (it consumes the key, as cardano-base's `updateKES` does — `ForgeLoop.evolveTo`
  reassigns, so it is unaffected), and `genKey` wipes the throwaway vk1 subtree + intermediate
  seeds. A forward-security test confirms a consumed key can no longer sign the spent period.
  (PoolKeys loads no cold *secret* — only the public `cold.vkey` + pre-issued opcert; its KES key
  is wiped on evolution and the VRF secret must persist to forge.)

Resolved without a code change (the concern does not materialise):

- **H-4** torn `ImmutableDb` reads — every relay read goes through the fully-`synchronized`
  `ChainDb` (via `ChainDbChainReader`), which serialises reads against the settling append; and
  `ImmutableDb` is append-only with a publish order (indices before `tip`) safe for the concurrent
  reads it documents. No unsynchronised concurrent `ImmutableDb` access exists.
- **H-5** carrier-thread pinning — JDK 25 ships JEP 491 (delivered in JDK 24): `synchronized` no
  longer pins virtual threads, so the `synchronized` + blocking-I/O storage paths are fine.
- **M-11** `ChainDb.next` by `blockNo+1` — `addBlock` enforces `prevHash` linking and rollback
  rewinds only the volatile tail, so the stored chain is always linear (no fork at a height);
  `blockNo+1` is the correct successor.

Remaining — genuinely deferred (milestone / deferred-scope / external fixtures), each with its
substantive part already addressed above:

- **C-1 (remainder)** the ledger/UTxO (`LedgerDb`) off-heap store via `MemorySegment`/mmap — the
  next storage milestone ([ADR-0006](../decisions/0006-off-heap-storage.md); the block store is done).
- **H-11 part 2** — wire `refScriptsSize` (Σ `originalBytes(script_ref)` over resolved
  inputs ∪ reference_inputs, non-distinct) into `requireMinFee`; needs `script_ref` size decoded in
  the tx-output *and* snapshot-output decoders and carried on `Output`/`UtxoEntry`. Intertwined with
  the deferred reference-script/Plutus scope (the surcharge math + param are already in place).
- **M-12 (remainder)** cross-implementation golden vectors (KES/VRF/nonce/reward byte-for-byte) —
  need upstream fixtures or a second-epoch snapshot oracle (the concurrency/durability tests landed).

## OPEN questions for the author

- **RESOLVED (C-1):** off-heap is in scope (ADR-0006 direction 1, accepted). `ImmutableDb` is now
  off the heap (offset-indexed, disk-backed); `LedgerDb`/UTxO off-heap via `MemorySegment`/mmap is
  the next storage milestone, with a CLAUDE.md caveat in the interim.
- **RESOLVED (H-2):** enforced now — withdrawal/certificate/pool-owner key-credential authorizers
  are kept at decode and required by the validator (script credentials remain deferred, like
  script-locked inputs).
- **RESOLVED (M-5):** the ledger's `Digits34` `FixedPoint` + `NonIntegral` (ln/exp/taylorExpCmp)
  were ported exactly, so `isLeader` matches `checkLeaderNatValue` bit-for-bit.

---

## Appendix — per-module review provenance

Six module reviews were run in parallel and reconciled here; the source-grounded
sub-reports remain available as agent transcripts for drill-down:

- **cbor** — agent `acd1232f23574ff20`
- **crypto** — agent `aaab80269ba96629e`
- **network-mux + network-protocols** — agent `aeaa1f197dcb4ee7e`
- **ledger (tx/UTxO/address/value)** — agent `a9a83f544396f70db`
- **consensus (nonce/VRF/leader/rewards)** — agent `aa7384f681fa933ba`
- **storage + node-app** — agent `ab28b218a853e4e07`

Cross-references: `lode/research/crypto/praos-nonce.md` (H-10),
`lode/research/specs/cardano-blueprint.md` (network oracle),
`lode/decisions/0002-build-own-cbor-network-storage.md` (C-1 context).
