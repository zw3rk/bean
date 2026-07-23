---
type: Report
title: "cardano-bean code, security, and functional-state review"
date: 2026-07-15
---

# cardano-bean code, security, and functional-state review

> **Historical source review.** Findings and statuses in this report describe commit `03b266328`.
> The remediation train was subsequently integrated. Consult the
> [remediation landing handoff](../handoff/2026-07-16-remediation-landing.md) and later
> subject-specific handoffs before treating any finding as open.

**Reviewed commit:** `03b2663282e220e3631571de6c85f2635416630a`
**Review branch:** `review/2026-07-15-code-security`
**Scope:** all production Java modules, `cloud/` Workers and deployment code, wallet, storage,
protocols, consensus, Conway/Dijkstra ledger code, Plutus, sentry, node and index composition roots,
plus tests and the prior 2026-07-03 and 2026-07-13 reviews.

## Executive conclusion

This codebase has strong local engineering in several areas: protocol messages are generally
bounded, the recent node/relay/sentry review resulted in real fixes with regression tests, the
multi-peer reorg path compensates failed sink application, the Dijkstra validator rejects features
it cannot yet type instead of silently authorizing them, and the coordinator now fails closed when
its auth secret is absent outside an explicit development mode.

The remaining risk is concentrated where mutable state spans more than one operation or component.
The most important newly confirmed defects are:

1. The single-peer block path can leave a partially mutated ledger undo frame after an apply
   exception, roll back only `ChainDb`, then overwrite the only undo frame on retry.
2. Mempool capacity eviction occurs before validation and does not repair the working UTxO overlay.
   Invalid submissions can evict valid transactions, and later admission can validate against
   outputs of transactions no longer held.
3. Consensus CBOR decoding remains materially more permissive than the Conway grammar in parallel
   block vectors, integer domains, maps, transaction envelopes, outputs and reference scripts.
4. Byron bootstrap witnesses are consumed and discarded, while Byron inputs are exempted from the
   Shelley witness requirement. A Byron input is therefore not authenticated.
5. Content-addressed storage is asserted rather than established at the coordinator and sentry
   ingest boundaries.
6. `HdWallet.toString()` prints the root extended private key. Record-generated `toString()` methods
   for wallet state/actions can transitively expose it.

The requested immutable-functional direction is appropriate, but it should not mean copying the
entire ledger or UTxO per block. The practical target is a pure decision/delta core with a small,
explicit commit boundary: decode and validate into an immutable `LedgerDelta` or `MempoolDecision`,
then atomically apply it to the mutable/off-heap store. Today several methods decide while mutating,
which is the common cause behind the first two findings.

No claim in this report is based only on file size or style. File size is used only to prioritize
decomposition after a behavioral issue or repeated dependency bundle has been identified.

## Severity and status

- **HIGH:** plausible consensus divergence, unauthorized spend, private-key disclosure, persistent
  trust-store poisoning, or reliable exhaustion/corruption of a critical service.
- **MEDIUM:** important availability, integrity, durability, local-security or containment gap with
  a narrower precondition or blast radius.
- **LOW:** operational/security hygiene issue or code-reduction opportunity without a direct critical
  failure demonstrated.
- **New:** first surfaced in this review.
- **Verified open:** independently re-read in current source; also present in an earlier audit.
- **Partially mitigated:** a downstream/default-path guard exists, but the root issue remains.

## Finding index

| ID | Sev | Status | Finding |
|---|---|---|---|
| STATE-01 | HIGH | New; corrects prior negative | Single-peer block apply is not atomic across chain and sinks |
| POOL-01 | HIGH | New | Eviction before validation corrupts mempool membership/overlay invariants |
| CBOR-01 | HIGH | Verified open | Parallel block vectors are not checked for equal length or valid indices |
| CBOR-02 | HIGH | Verified open | Unsigned/narrowed numeric fields escape consensus domains |
| CBOR-03 | HIGH | Verified open, expanded | Required/non-empty/no-duplicate Conway grammar is not enforced consistently |
| CBOR-04 | HIGH | New | Malformed/unknown reference scripts fail open |
| CBOR-05 | HIGH | New | Standalone transaction envelope does not enforce declared arity |
| AUTH-01 | HIGH | Verified open | Byron bootstrap inputs have no verified bootstrap witness |
| DOS-01 | HIGH | Verified open | Plutus CBOR length can request a multi-GB allocation before budget charging |
| CLOUD-01 | HIGH | Verified open; partially mitigated | Coordinator does not establish content-address integrity before immutable storage |
| KEY-01 | HIGH | New | Wallet string rendering discloses the root private key |
| POOL-02 | MEDIUM | Verified open | Phase-2 executes under the mempool monitor before the ExUnits cap |
| NET-01 | MEDIUM | New | Hand-rolled WebSocket and JSON stack has aggregate/depth/deadline gaps |
| API-01 | MEDIUM | New | Index/admin surfaces default too broadly and permit unbounded work |
| BOOT-01 | MEDIUM | Verified open; partially mitigated | Mithril fetch/extract lacks URI and resource budgets |
| STORE-01 | MEDIUM | Verified open, expanded | Persistent file metadata drives unchecked paths, allocations and mmap access |
| IMM-01 | MEDIUM | New | Consensus value objects expose mutable array/list aliases, including map keys |
| SENTRY-01 | MEDIUM | New | `RawObject` accepts and exposes a false content address |
| KEY-02 | MEDIUM | Verified open, expanded | Wallet vault save and secret lifecycle are not crash-safe or zeroable |
| CRYPTO-01 | MEDIUM | New | Process-global crypto providers remain mutable after verification starts |
| GOV-01 | MEDIUM | Verified open | Recurring RATIFY/ENACT is incomplete and opt-in |
| TEST-01 | MEDIUM | New | Correctness gates are deterministically red on a stale protocol test and timing benchmark |
| OPS-01 | LOW | New | Production stealth credentials are public constants and the cookie is forgeable |

## Detailed findings

### STATE-01: single-peer block application can commit partial state

**Evidence.** `LedgerStateTracker.applyBlock` opens an undo frame and mutates epoch state and block
counts before decoding the Conway-shaped body:

- `LedgerStateTracker.java:161-197`: `beginBlock(point)` at 188, `advanceEpochTo` at 189,
  `recordBlock` at 192, body decode only at 197.
- `LedgerStateTracker.java:198-220`: later transaction/EB decoding and mutation can also throw before
  `commitBlock()`.
- `LedgerState.java:1871-1885`: `beginBlock` assigns `current = new BlockUndo(point)` without
  rejecting or undoing an already-open frame.
- `NodeFollower.java:1277-1323`: after a sink exception, the catch rolls `ChainDb` back to the parent
  but never calls `ledger.rollbackTo(parentPoint)`.
- `CompositeBlockSink.java:35-43`: sinks are called sequentially with no compensation if a later sink
  throws.
- `NodeFollower.java:1257-1263` claims decoding precedes mutation. That is false for the tracker and
  potentially false for earlier sinks in the composite.

**Failure mode.** A malformed/truncated or newly unsupported body can throw after the tracker has
mutated state. `ChainDb` goes back but the open ledger frame remains. On reconnect/retry,
`beginBlock` overwrites that frame, destroying the inverse operations. The early mutations can then
be doubled or become permanent. If a prior composite sink succeeded and a later one failed, their
applied points also diverge.

The multi-peer path is better: `ReorgCoordinator.java:101-141` rolls both the sink and chain store
back to the last fully applied block. This finding is therefore live on the documented single-peer
fallback path, not the current multi-peer producer path. It also corrects the July 3 audit's broad
statement that rollback journaling was sound; the journal internals work when rollback is actually
invoked, but the cross-component failure path does not invoke it.

**Recommendation.** Introduce a transactional `BlockSink` protocol:

```text
PreparedBlock prepare(point, raw)       // decode + validate; no shared mutation
CommitReceipt commit(prepared)          // typed delta applied atomically per sink
void compensate(CommitReceipt receipt)  // reverse already-committed sinks on fan-out failure
```

As an immediate containment fix, make every stateful sink roll itself back in a `catch`, make
`beginBlock` reject a nested frame, and have `NodeFollower` compensate the composite before rolling
back `ChainDb`. Add fault-injection tests at every sink and at every decode/mutation boundary.

### POOL-01: eviction happens before validation and leaves a stale overlay

**Evidence.** `Mempool.admit` is synchronized and does this in order:

- `Mempool.java:612-660`: decode and deduplicate.
- `Mempool.java:662-669`: call `evictToFit(tx.size())`.
- `Mempool.java:670-685`: validate; rejection returns without restoring evicted entries.
- `Mempool.java:686`: store only after validation.
- `Mempool.java:1311-1337`: eviction removes the oldest item from `accepted`, origin/age metadata and
  byte count.
- The method comment explicitly says it does not rebuild `working`; the next `revalidate` is expected
  to reconcile it.
- `Mempool.java:1232-1256` validates against `validator`, whose backing `working` overlay contains
  all previously admitted transaction effects; `LedgerValidator.applyTransaction` mutates that
  overlay only after checks (`LedgerValidator.java:810-833`).

**Failure modes.** First, an invalid but well-formed transaction can remove up to
`MAX_EVICTIONS` valid transactions, then be rejected. This is an unauthenticated eviction primitive.
Second, removing an accepted parent does not remove its outputs from `working`. A later child can be
accepted by spending the evicted parent's output even though the parent is no longer present in
`snapshot()`/`bodyTxs()`. The forge can observe the inconsistent held set before the next adopted
block triggers revalidation.

The existing capacity test at `MempoolTest.java:695-736` covers valid replacement only. It does not
assert rejection leaves membership unchanged or that the overlay equals replay of the held set.

**Recommendation.** Make admission a pure decision over a snapshot:

```text
AdmissionDecision decide(MempoolState before, Candidate tx)
// Rejected(before, reason) or Accepted(after, evictedIds)
```

At minimum, validate against a candidate overlay before eviction, compute the complete survivor set
(including dependent descendants), rebuild/apply a new overlay, then publish membership, overlay,
bytes and metadata together. Rejection must be bit-for-bit state preserving. Prefer hard rejection
or fee-per-byte replacement to FIFO displacement.

### CBOR-01: block transaction vectors can be silently reinterpreted

`ConwayBlockBody.java:94-111` decodes bodies, witnesses, aux data and invalid indices independently.
For each body it substitutes an empty witness map when the witness vector is short; extra witnesses
are ignored; aux/invalid indices outside the body range are never rejected. The Conway `TxSeq`
decoder requires equal body/witness counts and in-range indices. A block rejected during network
deserialization can therefore be reinterpreted and processed by bean.

Require exact vector cardinality and validate all indices before decoding any transaction. The
check must run on both three-segment pre-Alonzo and four-segment Alonzo-and-later shapes. Add reject
vectors for short/long witness lists, negative-equivalent/narrowed indices, duplicate indices and
indices equal to the transaction count.

### CBOR-02: unsigned reads and narrowing bypass ledger integer domains

This is a repeated API-design defect, not a collection of unrelated casts:

- `CborReader.java:91-103` documents that `readUInt()` returns a negative `long` for wire values
  at or above `2^63`.
- `ConwayTx.java:1283-1318` reads redeemer tag/index with unchecked `(int)` casts and ExUnits with
  `readUInt()`.
- `LedgerValidator.java:551-558` sums ExUnits with unchecked `long` addition. Negative values and
  overflow can bypass the maximum.
- `ConwayOutputCodec.java:322-348` reads mint quantities as `BigInteger` but rejects only zero;
  Conway requires signed non-zero Int64.
- `ConwayTx.java:1037-1039` accepts a transaction input index above the CDDL `uint .size 2` domain.
- `ConwayTx.java:1093-1097` narrows invalid transaction indices to `int`.
- Small discriminants throughout `ConwayTx` and `ConwayCbor` are narrowed before their domain is
  established, allowing a large uint's low bits to alias a valid tag/key.
- The ExUnits totals use `+=`; even individually valid Int64 components can overflow their sum.

Add domain-specific reader methods such as `readUInt16Exact`, `readUInt32Exact`, `readUInt63`,
`readSmallTag(max)` and `readPositiveCoin`. Use `Math.addExact` or `BigInteger` for totals. These
methods reduce code and make the wire constraint visible at the call site.

### CBOR-03: the decoder does not consistently enforce Conway map/field grammar

Current examples:

- `ConwayOutputCodec.java:299-340` uses `forEachByteKey` and `quantities.merge`, so duplicate policy
  or asset keys are accepted and combined. It also lacks the ledger's compact multiasset size bound.
- Withdrawals, cost-model and governance maps retain similar overwrite/sum behavior. The top-level
  transaction body and witness maps were hardened with `forEachMapEntryNoDuplicateKeys`, but the
  invariant was not applied recursively.
- `ConwayTx.java:315-399` defaults required fields to empty/zero. It does not track presence of body
  keys 0 (inputs), 1 (outputs) and 2 (fee) at decode time.
- Present-but-empty keys for certificates, withdrawals, mint, collateral, required signers,
  reference inputs, voting and proposals are accepted. The local construction catalog at
  `lode/research/fuzzing/conway-tx-surface.md:8-38` records which are required/non-empty.
- `ConwayTx.java:394-395` accepts donation `0`, although key 22 is `positive_coin`.
- `ConwayOutputCodec.java:212-245` supplies empty address/zero value for missing required TxOut keys,
  accepts duplicate keys, and skips unknown keys.

These are consensus issues because the reference decoder rejects before validation. A later
semantic check is not a substitute: it may be disabled by missing protocol parameters, may produce
a different error, or may accept a default that is otherwise legal.

Replace the many map walkers with one strict schema decoder that tracks seen keys and required
fields, supports an explicit unknown-key policy, and accepts a per-field non-empty/domain validator.
Generate or table-drive these schemas from the vendored/pinned CDDL where feasible.

### CBOR-04: malformed and unknown reference scripts fail open

`ConwayOutputCodec.java:181-209` catches every `RuntimeException` while decoding `script_ref` and
returns `RefScript.NONE`. It also maps every type other than 1, 2 or 3 to `null`, effectively treating
unknown tags as native instead of requiring tag 0. `referenceScriptSize` repeats the fail-open policy
at lines 83-112 and returns zero on malformed input.

A malformed reference script can therefore disappear from script resolution and from the reference
script fee calculation. This converts a deserialization failure into a different transaction with a
lower apparent fee. Require array arity 2, an exact type in 0..3, the type-appropriate payload,
complete consumption of the inner CBOR and successful native-script parsing. Never translate a
consensus decode error to absence.

### CBOR-05: standalone transaction array arity is advisory

`ConwayTx.decodeTransaction` reads `n` at lines 81-87, but only uses `n >= 4` to decide whether to
read `is_valid`. It never requires `n == 3` or `n == 4`. A header declaring five elements followed
by only the four Conway elements is accepted because there are no trailing bytes, even though the
declared array is incomplete. N2N returned-body binding now rejects non-3/4 arities, but N2C and
other direct mempool callers reach this decoder.

Require exactly the era-appropriate arity, reject indefinite transaction envelopes unless the
reference accepts them, and require the number of consumed elements to match the header. Keep the
Conway-to-Dijkstra reshaping after strict decode.

### AUTH-01: Byron spends are not authenticated

`ConwayTx.java:1213-1217` consumes bootstrap witness values without modelling or verifying them.
`LedgerValidator.java:919-927` skips the key requirement when a spent UTxO has no Shelley payment
credential, which is the Byron case. Consequently the witness set can parse while no bootstrap
signature/chain-code/attributes check authorizes the Byron input.

Implement the bootstrap witness structure and verification rules before treating Byron inputs as
spendable. Until that exists, fail closed on any transaction spending a Byron-addressed UTxO. Add a
real Byron UTxO positive vector and forged/missing/other-key negative vectors against a node oracle.

### DOS-01: Plutus CBOR byte-string length can allocate before charging

`BuiltinCbor.decodeCborLength` explicitly returns a signed `long` for an unsigned 64-bit length
(`BuiltinCbor.java:396-423`). `decodeCborByteString` checks `pos + len > cbor.length` at 475, then
allocates `new byte[(int) len]` at 479. Negative values and signed addition overflow can bypass the
check; a crafted nine-byte length can narrow to a very large positive array request. This work occurs
inside builtin decoding before the CEK budget can meaningfully contain the Java allocation.

Separately, `UplcFlatDecoder.java:125-149` grows a `BigInteger` for every continuation chunk and only
checks the result after decoding. The input byte limit bounds the absolute work but still permits
pre-budget amplification.

Reject any byte-string length greater than the remaining input and `Integer.MAX_VALUE` using
subtraction/checked conversion before allocation. Bound Flat natural chunks/bits per target domain;
decode small tags/indices directly into bounded primitives instead of constructing arbitrary
`BigInteger`s.

### CLOUD-01: coordinator content addresses are capabilities, not verified identities

`cloud/coordinator-cf/src/worker.ts:148-172` issues a signed PUT URL for a requested
`raw/<network>/<kind>/<idhex>` key. `putBody` validates the capability and byte limit, but at lines
175-196 stores the supplied bytes at that key without recomputing the transaction ID or block header
hash. The comment at line 192 that racing PUTs overwrite identical bytes is therefore an unproved
assumption. `getBody` then serves the object with a one-year immutable public cache at 204-214.

`CoordinatorEnricher.java:331-357` correctly verifies identities before producing enriched rows, so
that path is partially protected. The public Worker endpoints at
`cloud/sentry-api-cf/src/rest.ts:263-337` fetch, decode and cache the requested block without first
checking its header hash. Bloom state also records the poisoned key.

Verify the key-specific identity in the coordinator before the first R2 write. A generic SHA-256 of
bytes is insufficient because the key is a Cardano tx ID or block-header hash, not the raw-object
SHA-256. Use conditional creation, quarantine mismatches, and never overwrite an established key.
Revalidate on public read until existing R2 objects have been audited.

### KEY-01: `HdWallet.toString()` prints spend authority

`bean-wallet/.../core/HdWallet.java:151-154` returns
`HdWallet[root=<root extended private key hex>]`. `WalletState.WalletInfo` and
`WalletAction.AddWallet` are records containing `HdWallet`; their generated string rendering calls
the wallet's `toString`. Logging state, an exception context, debugger display or UI diagnostic can
therefore copy the root private key into logs/heap dumps/telemetry.

Delete this representation immediately and return only a redacted stable identifier, for example a
short hash of the root public key. Remove or narrow `rootKey()` (`HdWallet.java:139-141`), which
exports the highest-authority key object without a demonstrated external need. Add a test that scans
all secret-bearing `toString()` results for known secret bytes.

### POOL-02: expensive phase-2 runs under a global lock before cheap rejection

`Mempool.admit` holds the object monitor for its full decode/validation/store sequence.
`Mempool.java:1194-1209` invokes `Phase2Validator.evaluateScripts` before
`LedgerValidator.applyTransaction`; the max transaction ExUnits check is only reached later at
`LedgerValidator.java:822-825`. An attacker can therefore declare an excessive budget and occupy
the monitor with CEK work before the cheap cap rejects it. Snapshot, forge draw, revalidation and
other admissions are serialized behind the same monitor.

Enforce all structural/size/ExUnits limits before evaluation. Evaluate against an immutable
snapshot outside the commit lock, then recheck the snapshot version and inputs during a short commit
phase. This pairs naturally with the `MempoolDecision` refactor in POOL-01.

### NET-01: hand-rolled WebSocket/JSON parser lacks whole-message budgets

The HTTP transports now have useful payload, connection and idle limits. The separate Ogmios
WebSocket server does not inherit them:

- `OgmiosWebSocketServer.java:113-125,160-186` creates an unbounded virtual-thread-per-connection
  accept loop with no connection semaphore.
- `handleConnection` at 189-233 sets no socket read/handshake timeout.
- `readHttpHeaders`/`readLine` at 430-465 have no total header, line-count or line-length limit.
- `WebSocketFraming.java:38-40` caps each frame at 16 MiB, but fragmented-message assembly at
  112-135 has no aggregate cap and repeatedly grows `ByteArrayOutputStream`.
- `JsonParser.java:51-107` recursively builds arrays/maps with no depth or node count. Duplicate
  object keys silently overwrite at line 77, and only `RuntimeException` is caught by the WebSocket
  response path, not `StackOverflowError`.

Use Helidon's supported WebSocket facility or another maintained RFC 6455 implementation rather
than extending this parser. Use a single streaming JSON library configured with depth, number,
string and duplicate-key constraints across HTTP, WebSocket, Mithril and wallet/index JSON. This is
both a security fix and substantial code deletion.

### API-01: index surfaces default broad and expose unbounded/administrative work

`BeanIndexMain.Ports` defaults `bindHost` to blank (`BeanIndexMain.java:3430-3465`). HTTP surfaces
receive `bindHostOrNull`; `JdkHttpTransport.java:68-71` maps blank to `new InetSocketAddress(port)`,
which binds wildcard, and `HelidonHttpServer.java:136-139` omits an explicit host. The WebSocket
alone defaults to `127.0.0.1`. There is no authentication layer.

The impact is greater than read-only indexing when optional features are wired:

- `OgmiosRpc.java:361-383` exposes `submitTransaction` when N2C submission is configured.
- `KupoHttpServer.java:116-130,226-233` permits an unpaginated full index scan and materialized JSON
  response whenever the caller supplies `allow_full_scan=true`.
- `BeanIndexMain.java:355-391` starts the optional RocksDB checkpoint admin on the same broad bind.
  `RocksDbCheckpointAdmin.java:115-143` accepts any POST, creates a fresh checkpoint and returns its
  filesystem path. Repeated calls can consume disk.

Default every surface to loopback. Require an explicit public-bind flag and print the exact address.
Split admin onto its own loopback/unix-socket listener with authentication and rate/disk quotas.
Replace boolean full-scan escape hatches with mandatory cursor pagination and server-side result
budgets.

### BOOT-01: Mithril bootstrap fetch/extract has no complete resource policy

`MithrilArchive.java:48-70` streams every tar entry to disk without total decompressed-byte,
entry-count, per-entry, compression-ratio or free-space limits. `extractSingleTarZst` at 79-89 uses
`readAllBytes`. Verification occurs after extraction, so signatures cannot prevent resource
exhaustion during extraction.

`MithrilAggregatorClient.java:103-121` accepts a preferred archive URI from aggregator metadata
without scheme, host or resolved-address policy. Metadata/certificate GETs use unbounded
`BodyHandlers.ofByteArray` at 147-156, while archive streams at 163-177 have no request deadline.
A compromised/misconfigured aggregator can direct the client to internal HTTP services or serve an
unbounded/bomb response.

`NodeBootstrap.java:99-120` now correctly defaults public-network **producers** to strict snapshot
verification and requires two explicit overrides for insecure mode. Other public nodes still default
to `WARN_ONLY`; this is a policy gap if they are intended to be trustless, not a claim that public
producers currently fail open.

Centralize outbound fetch policy: HTTPS-only by default, allowed-host/redirect validation, reject
loopback/private/link-local resolved addresses, connect/request/idle deadlines and bounded response
handlers. Extract into a temporary directory under explicit byte/entry budgets, verify there, fsync
and atomically publish.

### STORE-01: corrupt persistent metadata is trusted too far

The storage formats are crash-aware, but their read paths treat local disk metadata as trusted:

- `Manifest.java:88-116` allocates from an unbounded signed `count`, accepts arbitrary run names and
  metadata, and does not require EOF/checksum.
- `LsmUtxoStore.java:181-188` passes manifest names to `UtxoRun.open`; deletion at 731-734 resolves
  the same name. A `../` name can escape the store directory.
- `UtxoRun.java:209-234` computes `HEADER_BYTES + count * RECORD_BYTES` without checked arithmetic.
  `valueAt` at 289-302 trusts disk-derived length/offset before allocation/mmap copy.
- `SortedRun.java:342-399` trusts index offsets and key/value lengths before allocation/access.
- `BloomFilter.java:166-183` does not establish positive/aligned `mBits`, a sane hash count or
  checked expected size before slicing.

These are primarily corrupted/hostile snapshot and local-disk failures, not unauthenticated network
RCE. The likely result is startup OOM, deletion/open outside the intended directory, or raw FFM
exceptions. The write-side temp/fsync/atomic manifest sequence reduces accidental corruption but
does not authenticate restored/downloaded artifacts.

Create a shared versioned artifact reader with checked arithmetic, exact file-size/EOF checks,
checksums and explicit maximums. Validate every manifest name as a basename and require normalized
resolved paths to start with the store root. Fuzz all open paths with truncated, extended and
bit-flipped files.

### IMM-01: mutable aliases undermine value semantics

Examples in consensus-adjacent types:

- `Transaction.java:36-59` clones only `txId`; caller-owned lists and nested arrays are retained and
  record accessors expose them.
- `Transaction.Input` at 275-290 neither clones `txId` nor overrides the accessor. Its content-based
  hash changes when the array changes, even while it is a `Map` key in the UTxO.
- `AssetId.java:27-50` clones in the constructor but record accessors return the internal arrays.
  Mutating `policyId()` or `assetName()` changes equality/hash while used as a `Map` key.
- `WitnessSet.java:36-43` does not `List.copyOf` or deep-copy its collections. Several nested records
  clone in constructors but expose their arrays through generated accessors.
- `ByteArrayDefensiveCopyTest` covers only a subset and encodes the unenforceable convention that
  returned arrays are "read-only".

This is not merely defensive style. A mutable hash key can become unreachable in a map and produce
state-dependent validation failures. Replace raw hash arrays with `Hash28`, `Hash32` and `BytesKey`
value types that cache stable content hash and do not expose backing storage. Use `List.copyOf` plus
deep immutable element construction at boundaries. Add a reflection/architecture test rejecting
public record `byte[]` components unless both construction and accessor copying are verified.

### SENTRY-01: `RawObject` does not prove its own key

`RawObject.java:33-49` clones construction inputs but does not require a 32-byte digest or verify
`SHA-256(bytes) == sha256`; generated accessors return the internal arrays. `IngestServer.java:150-156`
decodes network-supplied raw records and sends them directly to `ObjectStore.put`.
`LocalFsObjectStore.java:47-60` trusts `object.key()` and treats an existing path as proof that the
content is already stored.

An authenticated but compromised sensor/token can mis-key an object, block the correct object from
being written later and mutate the key after construction in-process. Establish the digest at
`RawObject` construction/from-CBOR, clone on access, and make the store use create-new/no-overwrite
semantics with a verified existing-content fallback.

### KEY-02: wallet vault updates and secret lifetime are unsafe

- `WalletVault.java:99-119` truncates/writes the final path directly. A crash or disk error can
  destroy the only vault. It does not explicitly set owner-only permissions.
- `load` at 125-145 uses `Files.readAllBytes` before any size bound.
- `deriveKey` at 156-163 creates an immutable `String` copy of a `char[]` passphrase.
- `StoredWallet` at 77-91 and `ImportWalletDialog.Imported` store mnemonics/private keys in `String`,
  which cannot be zeroed and is copied through UI state.

The AES-GCM plus scrypt construction itself is reasonable, and key/plaintext byte arrays are wiped
in `finally`; the surrounding lifecycle defeats part of that care. Introduce a shared `AtomicFiles`
utility: create a 0600 sibling temp file, write+force, atomic rename, fsync the parent directory and
retain a recoverable prior version. Bound vault bytes before reading/decrypting. Represent secrets
with closeable `char[]`/`byte[]` holders and keep display/state records secret-free.

### CRYPTO-01: crypto accept-set can change during process lifetime

`Blake2b.java:53-60` and `Ed25519.java:59-73` store backends in public, process-global volatile
fields. Comments say callers must set them once at startup, but the API permits any thread or test to
replace them at any time. Concurrent validation can therefore observe different implementations,
and test order can contaminate later tests.

Pass an immutable `CryptoSuite` through the composition root, or at least use a one-shot CAS install
followed by an explicit freeze before worker threads start. Keep pure static convenience methods
delegating to a final suite only if dependency injection is too invasive.

`PoolKeys.java:43-69` is a related boundary: it retains hot VRF arrays without defensive copying and
exposes them via record accessors. Treat hot keys as scoped capabilities, not general data records.

### GOV-01: recurring governance transition is incomplete

`RatifyLoop.java:49-53` explicitly treats `validCommitteeTerm` and `withdrawalCanWithdraw` as true.
The acceptance loop at 129-158 has no gates for them. `enactInto` at 161-172 changes only protocol
parameters/hard-fork version; treasury, committee and constitution actions are recorded as enacted
without applying their state transition. The comment that committee terms/withdrawal amounts are
not decoded is stale relative to current `Governance` models.

`FullNodeMain.java:1484-1542` keeps recurring enactment off unless
`-Dcardano.bean.ratify.enact=true`. Off means served governance/pparams can become stale; on means
unsupported actions can be accepted without their required state checks/effects. This is a staged
feature, so the safe action is containment: do not allow public producer enforce mode until every
action has a typed pure transition and epoch-by-epoch differential evidence.

Model RATIFY/ENACT as `GovState -> GovEvent -> Either<Failure, GovDelta>` and apply deltas at the
same atomic block/epoch boundary as other ledger changes. Remove boolean/system-property feature
gates from consensus decisions in favor of an explicit, validated `EnforcementPosture` value.

### TEST-01: the default correctness gate is deterministically red

Verification on the reviewed commit found two independent failures:

1. `N2nConsumerFuzzTest.adversarialTxsDeliveredInWindowAreNeverAdmitted` fails reproducibly at line
   180. The July 4 binding code in `TxSubmission2Server.java:167-200` correctly tears down a provider
   returning an undecodable body, while the June 19 test corpus includes structurally malformed
   `REJECT_ANY` bodies and expects the connection to continue. Split malformed protocol vectors
   (expect teardown) from structurally valid semantic rejects (expect mempool rejection/continue).
2. `ConcurrentReadBenchmark.readsScaleWithCoresUnlikeTheOldMonitor` fails reproducibly at lines
   133-137 on a reported 10-core host. In two runs, the 8-thread read-lock result was only 1.16x the
   1-thread result and remained about 23-29% of the no-lock ceiling, although it still beat the old
   monitor. A 700 ms wall-clock throughput assertion is not a deterministic unit test and
   `availableProcessors()` does not model performance/efficiency-core topology. Move it to JMH or a
   dedicated noise-aware performance gate; retain only deterministic lock/correctness tests in
   `check`.

`make verify-rules` also stops because the repository tech-debt ritual is 473 commits overdue. The
license and commit-trailer checks before it pass. These failures mean a branch cannot currently
demonstrate a clean default gate even when its change is unrelated.

### OPS-01: production stealth gate is not access control

`cloud/sentry-api-cf/src/worker.ts:123-152` hard-codes `kalxas:beta`; the cookie is merely base64 of
those credentials. `wrangler.toml:77-84` enables this gate. Anyone with source can authenticate or
forge the cookie. The comments describe this as pre-launch stealth, so the direct security impact is
low if no confidential data is assumed. Rename/document it as a crawl/UI obscurity measure, or if
access control is intended, move a rotated secret to Worker secrets and use a random/HMAC-signed,
expiring, secure cookie.

## Still-open inherited backlog

The detailed findings above contain the highest-impact current issues. The following July 3 items
also remain structurally present and should be kept in the remediation backlog rather than lost:

| Prior ID | Current evidence / disposition |
|---|---|
| `LEDGER-5/6/7/8/9/10/11` | Folded into CBOR-02/03 or still open at the cited current classes; require oracle-backed reject tests before broad refactors |
| `PLUTUS-2/3/4/5/6/7/8` | Flat natural bound, integer narrowing, builtin semantics/cost gaps remain; DOS-01 is the urgent allocator case |
| `STORE-1..5` | Folded into STORE-01; write-side atomicity does not remove read-side validation need |
| `MITHRIL-1/3` | Folded into BOOT-01; `MITHRIL-2` is mitigated for public producers only |
| `N2C-1`, `LSQ-1/2`, `N2C-2`, `LTM-1` | Local socket idle/amplification/acquire/snapshot atomicity remain defense-in-depth work; keep the socket local and owner-only |
| `LEIOS-3/5/6` | Attacker counts still preallocate/narrow/loop in Leios codecs; mux byte/depth caps reduce but do not remove allocation amplification |
| `CRYPTO-1/FFM-1`, `KEYS-1`, `CRYPTO-3/4` | Keep native/hand-rolled crypto and hot-key lifecycle work separate from the provider mutability finding |
| `INFRA-2/3/4/5` | Container user/image pinning and public listener exposure remain deployment hardening work |

The full descriptions and lower-risk catalogue remain in
[`lode/reports/2026-07-03-security-audit/README.md`](2026-07-03-security-audit/README.md). Treat that
report as historical: its own header lists cloud findings fixed after publication, and several more
network/relay findings were fixed later.

## Findings not carried forward

Critical review also means removing stale claims:

- The July 13 `FOLLOW-*`, `DIFF-*`, `RELAY-*`, `SENTRY-*` headline defects were followed by a large
  regression-backed fix series before this commit. They are not repeated as current findings.
- TxSubmission2 now binds returned bodies to requested IDs/sizes (`TxSubmission2Server.java:155-175`),
  so old `TXSUB-1` is fixed. The failing fuzz test is a stale expectation caused by that hardening.
- `MuxChannel.scanItem` now has a depth limit and rejects signed-overflow arguments
  (`MuxChannel.java:360-443`), so old `MUX-6/7` are fixed.
- `SwarmBodyFetcher` verifies the fetched header hash/point before caching, so old relay body-poison
  claims are superseded there. This does not fix CLOUD-01 at R2 ingestion.
- Coordinator missing-secret auth is fail closed unless `ALLOW_INSECURE_DEV=1`; the content-ID check
  remains missing.
- Public-network producer snapshots are strict by default. BOOT-01 does not claim otherwise.
- Dijkstra witness novelties are explicitly rejected/deferred by `DijkstraLedgerValidator`, not
  silently authorized. Incompleteness should stay capability-gated until implemented.

## Functional architecture and code reduction

### 1. Make transitions pure and commits explicit

Define immutable input/output contracts for the two most dangerous state machines:

```text
BlockTransition.evaluate(LedgerSnapshot, DecodedBlock)
  -> Either<BlockError, LedgerDelta>

MempoolTransition.admit(MempoolSnapshot, CandidateTx)
  -> Either<Reject, AdmissionDelta>
```

`LedgerDelta` should contain UTxO puts/deletes, stake/cert/governance/pot changes and the new point.
It need not contain a full state copy. The current mutable/off-heap stores apply the delta only after
all validation succeeds. Rollback stores typed inverse deltas, not `Runnable` closures. Encode the
journal state as `Idle | Open(point, deltaBuilder)` so nested/abandoned frames are unrepresentable.

### 2. Libraryize repeated trust-boundary mechanics

Create small shared libraries/modules with narrow policies:

- **`StrictCbor`**: checked integer domains, exact arity, strict maps, required/non-empty fields,
  bounded collections and complete-consumption helpers.
- **`ContentIdentity`**: `Hash28`, `Hash32`, tx ID, block ID and raw SHA-256 types; verify on creation.
- **`BoundedHttp`**: URI/redirect/IP policy, body caps, timeouts and streaming byte budgets for
  Mithril, sentry coordinator, anchors and other outbound clients.
- **`AtomicFiles`**: secure permissions, temp+force+rename+directory fsync, recovery and bounded reads
  for wallet, manifests/checkpoints and small state files.
- **`VerifiedArtifact`**: version/header/length/checksum/path validation for storage and snapshot
  files.
- **one JSON stack**: replace `JsonParser`, `MithrilJson`, regex TextEnvelope parsing and repeated
  generic tree walkers with a constrained streaming parser.

These abstractions remove real duplicated security logic. Avoid generic `Utils` classes; policy and
types should be visible in each name.

### 3. Split composition roots by immutable dependency bundles

Production Java contains 234,996 lines. The highest-risk concentration is not simply their length,
but telescoping wiring and mixed ownership:

- `BeanIndexMain.java`: 3,495 lines and fourteen `Servers.start` overloads at lines 2909-3312.
  Replace them with `IndexServerConfig` plus `IndexServerDependencies`; construct once and call one
  start method.
- `MultiPeerFollower.java`: 3,374 lines. The recent `MultiPeerConfig` extraction helps; continue by
  isolating peer session, candidate selection, fetch and adoption state machines behind immutable
  events/snapshots.
- `FullNodeMain.java`: 3,093 lines after meaningful wiring extractions. Make it a lifecycle owner of
  already-built `StorageRuntime`, `FollowRuntime`, `ProducerRuntime`, `ApiRuntime` records only.
- `LedgerState.java` (1,910), `Mempool.java` (1,473) and `LedgerValidator.java` (1,414) mix state,
  decisions, mutation and rollback. Split by pure transition domain, not arbitrary line count.
- `BeanIndexMain`/HTTP surfaces duplicate transport/start/error/binding behavior. One server host
  with route registration can remove multiple wrappers and make security defaults uniform.

### 4. Make capability posture a value, not ambient state

System properties such as `cardano.bean.ratify.enact`, mutable crypto providers, blank bind hosts and
nullable validation dependencies make behavior implicit. Parse once into an immutable, validated
configuration. Reject impossible combinations at startup. Pass explicit capabilities to components;
absence should make the operation unavailable rather than silently reduce validation.

### 5. Enforce invariants with generative tests

- For every rejected block/transaction, assert all state digests and applied points are unchanged.
- For mempool operations, compare the optimized implementation with a slow pure model after every
  generated admit/reject/evict/remove/revalidate sequence.
- Differential all strict CBOR reject vectors against the pinned cardano-node/cardano-ledger oracle.
- Fuzz every persistent format open path and every public parser under heap/time budgets.
- Add invariant tests for public array aliases and for content-address constructors.
- Keep performance assertions in JMH/noise-aware gates, not JUnit correctness tasks.

## Prioritized remediation

1. **Stop state corruption:** fix STATE-01 and POOL-01 with failing fault/invariant tests first.
2. **Close consensus acceptance gaps:** AUTH-01, CBOR-01 through CBOR-05, plus exact numeric/map
   helpers. Run reject differentials before enabling producer enforcement.
3. **Remove immediate secret/trust hazards:** KEY-01, CLOUD-01 and SENTRY-01; audit existing R2/raw
   objects after the ingestion checks land.
4. **Bound hostile work:** DOS-01, POOL-02, NET-01, API-01 and BOOT-01.
5. **Harden durable state and value semantics:** STORE-01, IMM-01, KEY-02, CRYPTO-01.
6. **Restore trustworthy gates:** fix TEST-01 and complete the scheduled tech-debt sweep.
7. **Then reduce code:** transition cores, strict CBOR/hash/file/HTTP libraries and composition-root
   dependency bundles. Do this behind characterization tests, not as a simultaneous rewrite.

## Verification and limitations

Commands were run from the isolated worktree through the required Nix/Make/Gradle entry points:

- `make`: project menu and environment discovery passed.
- `nix develop -c make verify-rules`: license and commit-trailer checks passed; stopped at the
  scheduled tech-debt gate (473 commits since the last sweep, threshold 50).
- `nix develop -c make test`: compiled all production/test modules and ran the suite; failed on the
  deterministic `N2nConsumerFuzzTest` contract mismatch after 36 sibling tx-fuzzer tests passed.
- Isolated rerun of that method failed identically.
- `nix develop -c gradle check -x :tx-fuzzer:test`: progressed through the remaining modules and
  failed at `bean-index:test` with 1 of 1,682 tests failed and 3 skipped.
- Two runs of `ConcurrentReadBenchmark.readsScaleWithCoresUnlikeTheOldMonitor` failed identically at
  the 8-thread-vs-1-thread scaling assertion.
- `nix develop -c make docs-check`: links, anchors, ADR numbering, OKF frontmatter and generated
  indexes passed. The index generator emitted its existing binary-file warning for the July 13
  node/relay/sentry report.

This was a source/manual review plus existing-test execution, not a formal proof, live-network
penetration test, dependency-CVE database scan, or full cardano-node differential replay. Findings
that require upstream accept-set proof are identified as such. No production deployment or secret
was changed.

The cross-session pickup note is
[`lode/handoff/2026-07-15-code-security-review.md`](../handoff/2026-07-15-code-security-review.md).
