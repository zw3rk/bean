---
type: Report
title: cardano-bean security audit & code review (node + relay)
date: 2026-07-03
---

# cardano-bean — security audit & code review

**Date:** 2026-07-03 · **Branch:** master · **Scope:** the cardano-bean node + the relay
subsystem + the relay/sentry cloud components. **Purpose:** a hand-off catalogue of every
substantiated bug, defect, security issue, gap, and oversight, with `file:line` anchors and a
recommended fix, so a follow-up pass (Opus) can work findings directly.

This top-level report is the **index + synthesis**. Every finding's full
Description / Impact / Recommendation lives in the per-area file under
[`findings/`](findings/). IDs here match the IDs there exactly.

> **2026-07-05 source refresh:** this audit is a historical snapshot. Keep `COORD-1` open beyond the
> enricher-only mitigation, but the following cloud/fleet rows are fixed/superseded in current source:
> `COORD-2`, `COORD-3`, `API-1`, `API-2`, and `INFRA-1`.

---

## 1. Method & coverage

The audit was run as **12 parallel scoped agents** (one per subsystem) plus **two orchestrator
manual passes** (relay trust boundary; key handling), each reading the actual source
adversarially against a shared rubric ([`findings/`](findings/) preserves each pass verbatim).
Decoder/validation findings in the ledger pass were cross-checked byte-for-byte against the local
cardano-ledger Haskell reference. The orchestrator independently **verified the load-bearing HIGH
findings** by reading the cited code directly: `MUX-6` (recursive scan), `PLUTUS-1` (signed-long
alloc overflow), `COORD-1`/`COORD-2` (content-address + fail-open auth), and the relay-auth and
key-handling findings. Confidence is stated per finding; `low` means "suspected, needs a repro."

| Area | File | Focus |
|---|---|---|
| CBOR codec + mux | [01-cbor-mux.md](findings/01-cbor-mux.md) | untrusted wire framing / reassembly |
| N2N mini-protocols | [02-n2n-protocols.md](findings/02-n2n-protocols.md) | peer-facing codecs + state machines |
| N2C protocols + server | [03-n2c-protocols.md](findings/03-n2c-protocols.md) | local client interface |
| Relay (Java) | [04-relay-java.md](findings/04-relay-java.md) | crypto-free relay + swarm trust boundary |
| Cloud deploy infra | [05-cloud-infra.md](findings/05-cloud-infra.md) | fly.io shell / Docker / config |
| Cloud CF Workers | [06-cloud-cf.md](findings/06-cloud-cf.md) | coordinator + sentry-api (R2 / ClickHouse) |
| Crypto + native FFM | [07-crypto.md](findings/07-crypto.md) | primitives, verification, key material |
| Ledger (Conway) | [08-ledger-conway.md](findings/08-ledger-conway.md) | tx/block decode + phase-1 + rewards/gov |
| Consensus | [09-consensus.md](findings/09-consensus.md) | header validation, nonce, leader election |
| Plutus UPLC | [10-plutus.md](findings/10-plutus.md) | CEK, flat decode, cost model / budget |
| Storage | [11-storage.md](findings/11-storage.md) | ImmutableDb + off-heap LSM UTxO (FFM/mmap) |
| Node-app core + Mithril | [12-node-app.md](findings/12-node-app.md) | follow/accept path, mempool, bootstrap |
| Relay trust boundary (manual) | [A0-relay-manual.md](findings/A0-relay-manual.md) | orchestrator pass (reconciled into 04) |
| Key handling (manual) | [A0b-key-handling.md](findings/A0b-key-handling.md) | wallet vault + PoolKeys (no agent) |

**Totals:** ~12 HIGH · ~32 MEDIUM · ~40 LOW · ~24 INFO (several INFO are deliberate *negative*
findings recording that a sub-area — reward/σ math, vote-tally, rollback undo, wired verification
paths — was audited and found sound).

---

## 2. Executive summary

The consensus-critical core is, on the whole, **well-built and already hardened**: the shared
`CborReader`/mux are overflow- and depth-safe; ADA/asset value conservation is done over unsigned
`BigInteger` (no `long` wrap); the reward/σ pure math, rollback-undo journaling, and vote-tally
were verified correct; the wired crypto verification paths (VRF, Ed25519, BLS subgroup checks,
KES) fail closed; storage FFM access coordinates Arena close so it throws rather than SIGSEGVs; and
the #52 relay invariant holds *for the producer* (it never runs a ChainSync initiator against the
relay, so it cannot adopt a swarm-poisoned chain as canonical).

The real risk clusters in **five recurring themes** (§3). The single most important pattern is
**decoder leniency** in the Conway ledger — bean accepts several classes of transaction/block that
cardano-node rejects at deserialization, each an "accept-what-the-network-rejects" **chain-split**
risk. The second is that the **newer Leios wire surface** never received the defenses the core N2N
four have (teardown guards, bounded decoders), giving a family of remote crash/DoS bugs. The
remaining three are the **Mithril bootstrap trust boundary**, the **cloud content-addressing +
fail-open auth** gap, and a **signed-`long`/`int`-truncation** class that spans Plutus, the ledger,
and the mux.

---

## 3. Cross-cutting themes (read this first)

**T1 — Decoder leniency = chain-split class (ledger).** bean's Conway decoders are looser than the
node in at least eight distinct places, each accepting a tx/block the network drops at decode:
missing body==witness count / index-range checks (`LEDGER-1`), `ex_units` not bounded to Int64
(`LEDGER-2`), mint amount not bounded to Int64 (`LEDGER-3`), value-maps silently merging duplicate
keys Conway rejects (`LEDGER-4`), no `isMultiAssetSmallEnough` bound (`LEDGER-5`), present-but-empty
collections accepted (`LEDGER-6`), zero treasury donation accepted (`LEDGER-7`), and — the one with
an auth angle — **Byron bootstrap witnesses decoded then discarded and never verified**
(`LEDGER-14`), so a Byron-input spend is unauthenticated. Any of these can fork bean off the network
or, if bean forges from a mis-decoded state, produce a chain only bean follows. This is the
top-priority theme.

**T2 — Leios surface under-hardened (mux + N2N).** The core N2N protocols route every decode fault
through `Responders.endOnViolation` (peer-attributed teardown); the Leios servers do not
(`LEIOS-1`), so one crafted message silently kills a responder thread. Compounding it: `DemoCbor`
is an unbounded hand-rolled reader with no bounds/nesting checks (`LEIOS-2`), `MuxChannel.scanItem`
(the `receiveItem()` path Leios uses) is an **unbounded recursive** CBOR scan that
`StackOverflowError`s on nested input — an `Error` that escapes the `catch(RuntimeException)`
guards (`MUX-6`, verified) — and several Leios decoders allocate/loop on attacker counts
(`LEIOS-3/-5/-6`, `LEIOS-4`). Blast radius is bounded by the 16 MiB mux cap (so DoS, not memory
corruption), and is era-gated to the Leios/Dijkstra chain today, but this whole surface needs the
core-N2N treatment before Leios enforcement.

**T3 — Signed-`long` / `int`-truncation class (plutus, ledger, mux).** Attacker-controlled 64-bit
lengths/counts read into a signed `long` (or narrowed with an unchecked `(int)` cast) bypass
size guards or truncate onto a valid value: `PLUTUS-1` (verified — `0xFFFFFFFF7FFFFFFF` length
bypasses `pos+len>cbor.length`, then `new byte[(int)len]` ≈ 2 GB, uncharged), `LEDGER-2`/`LEDGER-3`
(ex_units/mint), `LEDGER-9` (`(int) readUInt()` discriminants alias valid tags), `PLUTUS-4/5`
(`longValue()` truncation → consensus divergence), `MUX-7` (string length wedges a channel). Fix
pattern: read as unsigned/`BigInteger` and range-check before use; use `longValueExact()`.

**T4 — Mithril bootstrap trust boundary (node-app).** The snapshot download/extract runs *before*
crypto verification and is under-defended: the `.tar.zst` extractor has no
decompression-size/entry-count/disk-fill cap (`MITHRIL-1` — a zstd bomb or disk-fill lands before
any verify), and ancillary verification **fails open** when the manifest is absent (`MITHRIL-2` —
loads an unverified snapshot with only a warning, no `--insecure` flag needed). Aggregator
responses are also unbounded/untimed (`MITHRIL-3`).

**T5 — Cloud content-addressing not enforced + fail-open auth (coordinator).** The coordinator
stores uploaded bodies at content-addressed keys but **never verifies the bytes hash to the claimed
id** (`COORD-1`, verified), and *all* auth is gated on `if (env.AUTH_TOKEN)` so an unset token makes
the whole claim/put path unauthenticated and unsigned (`COORD-2`, verified). Together they allow
poisoning the R2 body store the public sentry-api trusts and edge-caches for a year. Bearer tokens
are also reflected onto the JVM argv (`INFRA-1`), and several ClickHouse queries are injection-safe
only via callsite regexes (`API-1`), with `CORS: *` on a worker that also has write routes
(`API-2`).

**Also spanning areas:** a **fail-open** habit (verification/rules that warn-and-continue rather
than abort: `MITHRIL-2`, `PLUTUS-7`, `LSQ-2`, the documented `-D` kill-switches `NODE-2`), and
**secret hygiene** (hot KES/VRF keys not defensively copied `KEYS-1`; passphrase String `KEYS-2`;
vault/argv/keygen-stdout exposure `KEYS-3`/`INFRA-1`/`RELAY-12`).

---

## 4. Recommended fix order (for the follow-up pass)

1. **Ledger decoder strictness (T1)** — `LEDGER-1..7`, `LEDGER-9`, `LEDGER-14`. Highest consensus
   impact; each is a localized decode-time check with a Haskell reference cited. `LEDGER-14`
   (Byron witness verification) is also an authorization fix.
2. **Plutus `PLUTUS-1`** (verified OOM) + the truncation siblings `PLUTUS-2/4/5` — bound lengths,
   charge before allocating.
3. **Leios hardening (T2)** — add the `endOnViolation` guard to all Leios servers (`LEIOS-1`),
   make `MuxChannel.scanItem` iterative with a depth cap (`MUX-6`, mirror `CborReader.skipValue`),
   route/bound `DemoCbor` (`LEIOS-2`), cap Leios counts (`LEIOS-3/-4/-5/-6`).
4. **Relay trust boundary** — `RELAY-3` (linkage check on `reanchorAhead`), `RELAY-4`
   (enforce/remove the relay-auth cert counter), `RELAY-5/-6/-7`.
5. **Cloud** — `COORD-1` (verify body hash == id), `COORD-2/-3` (fail-closed auth + bounds),
   `API-1/-2`, `INFRA-1`.
6. **Mithril (T4)** — `MITHRIL-1/-2/-3` bounds + fail-closed verify.
7. **Consensus chain-quality** — `CONS-1` (future-slot check) + `CONS-2` (rollback the nonce-fold
   high-water) together.
8. **Storage bounds symmetry** — `STORE-1/-2` (bounds-check disk-derived offsets on the LSM read
   path, matching the RawUtxoStore pattern).
9. Crypto `CRYPTO-1`/`FFM-1`; mempool `MEMPOOL-1`; N2C `N2C-1`/`LSQ-1`; then the LOW/INFO backlog.

---

## 5. Full finding catalogue (severity-ranked)

> RELAY-4/5/11 subsume the orchestrator's manual RELAY-M1/L1/L2 (same issues, independently
> corroborated). KEYS-* are the orchestrator key-handling pass. `(orch: MEDIUM)` on RELAY-4 notes a
> severity disagreement — escalated to HIGH because it is the sole gate on the producer dial-in port.

### HIGH

| ID | Area | Title | Location |
|---|---|---|---|
| LEDGER-1 | ledger | Block decoder doesn't enforce bodies==witnesses count / aux+invalid index range | `ConwayBlockBody.java:91-109` |
| LEDGER-2 | ledger | Redeemer `ex_units` not bounded to Int64 → accepts rejected block + negative CEK budget | `ConwayTx.java:1299-1314`, `LedgerValidator.java:551-556` |
| LEDGER-3 | ledger | Mint amount not bounded to signed Int64 | `ConwayOutputCodec.java:322,344-348` |
| LEDGER-4 | ledger | Value-maps silently merge/accept duplicate keys Conway rejects | `ConwayOutputCodec.java:299-341`, `ConwayTx.java:910-932`, `CostModels.java:85-89`, `Governance.java:411-431` |
| LEDGER-5 | ledger | No `isMultiAssetSmallEnough` (65535) bound — accept-what-node-rejects + unbounded alloc | `ConwayOutputCodec.java:299-341` |
| MUX-6 | cbor-mux | Unbounded recursive `scanItem` → remote StackOverflow DoS (Leios `receiveItem`) **[verified]** | `MuxChannel.java:329` |
| LEIOS-1 | n2n | Leios responder threads die silently on any malformed message (no teardown guard) | `LeiosFetchServer.java:50` + peers |
| LEIOS-2 | n2n | `DemoCbor` unbounded hand-rolled CBOR reader (no bounds/nesting caps) | `leios/demo/DemoCbor.java` |
| PLUTUS-1 | plutus | Signed-long length overflow → uncharged multi-GB alloc from ~9 bytes **[verified]** | `BuiltinCbor.java:471-484,412-421` |
| RELAY-3 | relay | Unauth 6PN sibling pushes bogus tip fleet-wide via `reanchorAhead` (no linkage check) | `WindowedChainReader.java:221-240` |
| RELAY-4 | relay | Relay-auth cert `counter` signed but never enforced — no revocation of a leaked key `(orch: MEDIUM)` | `RelayAuthCert.java:48-84`, `RelayAuth.java:139-159` |
| COORD-1 | cloud | Uploaded body bytes never verified to hash to the claimed content-address id **[verified]** | `coordinator-cf/worker.ts:123-139` |

### MEDIUM

| ID | Area | Title | Location |
|---|---|---|---|
| LEDGER-6 | ledger | Present-but-empty collections not rejected (certs/withdrawals/mint/…) | `ConwayTx.java:351-395` |
| LEDGER-7 | ledger | Treasury donation (key 22) accepts zero; node requires non-zero | `ConwayTx.java:395` |
| LEDGER-8 | ledger | Collateral min-fee arithmetic can overflow `long` | `LedgerValidator.java:346-353` |
| LEDGER-9 | ledger | Map/threshold discriminants read as truncating `(int) readUInt()` | `ConwayCbor.java:81-86` + sites |
| LEDGER-14 | ledger | Byron/bootstrap witnesses decoded then discarded — Byron spends unauthenticated | `ConwayTx.java:1213-1217`, `LedgerValidator.java:924-927` |
| LEDGER-50 | ledger | Enacted TreasuryWithdrawals never debit treasury / credit reward accounts (σ reward-half) | `RatifyLoop.java:164-172` |
| LEDGER-51 | ledger | Live governance enactment is one-shot, not per-epoch (stale served pparams) | `GovernanceEnactor.java:115-133` |
| CONS-1 | consensus | No future-slot / clock-skew check on the header accept path | `HeaderValidator.java:105-265` |
| CONS-2 | consensus | Nonce-fold idempotency guard is monotonic-only → post-rollback under-fold → wrong η | `HeaderMonitor.java:290`, `FromGenesisEpochNonce.java:108/147` |
| PLUTUS-2 | plutus | Flat `readNatural` has no chunk-count bound → large-BigInteger blowup, pre-budget | `UplcFlatDecoder.java:126-138` |
| PLUTUS-3 | plutus | `expModInteger` modInverse throw semantics + large-exp cost may diverge/under-charge | `BuiltinBitwise.java:237-251` |
| STORE-1 | storage | `UtxoRun.valueAt/keyAt` read mmap offset/len from index unchecked (live-UTxO LSM) | `UtxoRun.java:290-303,282-287` |
| STORE-2 | storage | `SortedRun.valueAt/keyAt/compareKeyToTarget` read keyLen/valLen from mmap unchecked | `SortedRun.java:346-399` |
| MITHRIL-1 | node-app | `.tar.zst` extract has no decompression/entry/disk-fill cap (bomb before verify) | `MithrilArchive.java:48-90` |
| MITHRIL-2 | node-app | Snapshot ancillary verify fail-OPEN when manifest/chain absent | `MithrilSnapshotVerification.java:74-78,116-121` |
| MEMPOOL-1 | node-app | Phase-2 CEK runs under the global lock BEFORE the maxTxExUnits cap → lock DoS | `Mempool.java:486,851-909` |
| N2C-1 | n2c | Accepted N2C connection has no idle-read timeout → 64 idle clients wedge the socket | `NodeToClientServer.java:184-264` |
| LSQ-1 | n2c | Query amplification: ~2-byte query drives all-stakers/all-pools/whole-UTxO alloc | `SnapshotNodeQueryState.java:454-480` |
| TXSUB-1 | n2n | TxSubmission2 never binds returned tx bodies to requested txids | `TxSubmission2Server.java:133-152` |
| LEIOS-3 | n2n | `LeiosCertificate.decode` pre-allocates list from attacker count → OOM | `LeiosCertificate.java:176-187` |
| LEIOS-4 | n2n | `DemoLeiosFetchServer` throws uncaught on a peer-requested unknown EB | `DemoLeiosFetchServer.java:65-71` |
| RELAY-5 | relay | `SwarmBodyFetcher` caches an unverified body against the requested hash | `SwarmBodyFetcher.java:57-75` |
| RELAY-6 | relay | PeerSharing-discovered peers dialed without `PublicPeerFilter` (internal-scan vector) | `RelayBootstrapDialer.java:288-357` |
| RELAY-7 | relay | `RelayTxForwarder` bounds tx count (1024) but not tx size → inbound-tx memory DoS | `RelayTxForwarder.java:77-98` |
| COORD-2 | cloud | **FIXED after audit:** claim/PUT/bloom auth skipped entirely when `AUTH_TOKEN` unset (fail-open) | `coordinator-cf/test/auth-bounds.test.ts` |
| COORD-3 | cloud | **FIXED after audit:** unbounded claim/put bodies + attacker item count → DoS / R2 disk-fill | `coordinator-cf/test/auth-bounds.test.ts` |
| API-1 | cloud | **FIXED after audit:** `dexOrderbookFillsSql`/`dexOhlcSql` pair self-guards | `sentry-api-cf/test/panels.test.ts` |
| API-2 | cloud | **FIXED after audit:** write-route CORS scoped away from wildcard public GET CORS | `sentry-api-cf/test/write-route-cors.test.ts` |
| INFRA-1 | infra | **FIXED after audit:** coordinator/collector bearer tokens removed from JVM command line | `cloud/sentry-fly/entrypoint.sh:86-99` |
| CRYPTO-1 | crypto | Hand-rolled BIP340 Schnorr verification is the wired production verifier | `SchnorrBip340.java:39-96` (wired `BuiltinCrypto.java:169`) |
| FFM-1 | crypto | `SchnorrBip340Native` passes raw 32-byte x-only key where a parsed 64-byte struct is expected (OOB; latent) | `SchnorrBip340Native.java:56-96` |
| KEYS-1 | keys | `PoolKeys` record holds hot KES/VRF secret keys without defensive copy | `PoolKeys.java:43-48` |

### LOW

| ID | Area | Title | Location |
|---|---|---|---|
| LEDGER-10 | ledger | Native-script sub-list tolerates any set tag, not only 258 | `NativeScriptDecoder.java:116-121` |
| LEDGER-11 | ledger | Ref-script min-fee tier loop can build a large exponential `Ratio` | `ProtocolParams.java:282-292` |
| LEDGER-52 | ledger | Expired-deposit return fires even for chain-enacted actions (late timing) | `LedgerState.java:1367-1383` |
| LEDGER-53 | ledger | `validCommitteeTerm` / `withdrawalCanWithdraw` RATIFY guards hard-coded true | `RatifyLoop.java:129-157` |
| LEDGER-54 | ledger | Live-tabled gov deposit tracking dropped when `govActionLifetime` unseeded | `LedgerState.java:644-657` |
| CONS-3 | consensus | `LeiosSortition` denominator relies on `2 ^ 127`==125 (XOR, not pow) — fragile | `LeiosSortition.java:54` |
| CONS-4 | consensus | `SlotClock` conversion truncates toward zero (not floor) and can overflow | `SlotClock.java:36-43` |
| PLUTUS-4 | plutus | `readBit`/`writeBits` use `longValue()` (silent truncation) not `longValueExact()` | `BuiltinBitwise.java:93,112` |
| PLUTUS-5 | plutus | `sliceByteString` start/count via `longValue()` truncation | `Builtins.java:404-405` |
| PLUTUS-6 | plutus | `Phase2Validator` uses declared exUnits as ceiling without clamping to `maxTxExUnits` | `Phase2Validator.java:165` |
| STORE-3 | storage | `BloomFilter.open` doesn't validate `mBits > 0` (corrupt bloom → raw exception) | `BloomFilter.java:166-184` |
| STORE-4 | storage | `ImmutableDb.loadIndex` trusts header/seg/entry counts; fast-open path allocates unbounded | `ImmutableDb.java:487-505`, `Segment.java:248-258` |
| STORE-5 | storage | `Manifest.read` uses unvalidated int `count` for alloc+loop; no checksum | `Manifest.java:101-110` |
| MUX-7 | cbor-mux | `scanItem` treats unsigned 64-bit string length as signed → can wedge a Leios channel | `MuxChannel.java:363-375` |
| LEIOS-5 | n2n | Leios `RequestNext` credit decoded unbounded `(int) readUInt()` | `LeiosVotes.java:71` + peers |
| LEIOS-6 | n2n | `LeiosFetch`/`EndorserBlock` loop bounds uncapped; `MultiBlockRequest` fetch burst | `LeiosFetch.java:149-171`, `EndorserBlock.java:121-134` |
| PS-1 | n2n | PeerSharing reply not validated against requested `amount` at decode | `PeerSharing.java:114-127` |
| LSQ-2 | n2c | LSQ falsely reports "acquired" for a specific point it doesn't hold | `LocalStateQueryServer.java:73-80` |
| N2C-2 | n2c | Socket-permission TOCTOU: bind precedes the 0600 chmod | `NodeToClientServer.java:128-146` |
| LTM-1 | n2c | LocalTxMonitor snapshot from four non-atomic mempool reads | `MempoolTxMonitor.java:42-64` |
| RELAY-8 | relay | `MempoolTxProvider.announced` set grows unbounded per long-lived connection | `MempoolTxProvider.java:52,70-83` |
| RELAY-9 | relay | `isInternal` uses `fdaa:` substring, not CIDR — misclassifies some public IPv6 | `RelayPeerRegistry.java:217-219` |
| RELAY-10 | relay | `reanchorAhead` leaves a non-contiguous window (parked peer neither rolled fwd nor back) | `WindowedChainReader.java:221-240` |
| RELAY-11 | relay | `DiskBodyStore` dead-byte amplification on re-put + blocking read under the window monitor | `DiskBodyStore.java:107-148` |
| INFRA-2 | infra | Containers run as root (no `USER`) — network-facing JVM as UID 0 | `relay-fly/Dockerfile`, `sentry-fly/Dockerfile` |
| INFRA-3 | infra | Base image pinned by mutable tag not digest; unpinned apt package | Dockerfiles |
| INFRA-4 | infra | Producer dial-in 4001/4002 public anycast, defended only by app-layer relay-auth | `relay-fly/fly.toml:137-157` |
| INFRA-5 | infra | Sentry public unauth mainnet inbound :3000 with IP in ZW3RK relay DNS round-robin | `sentry-fly/fly.toml:31-33,70-74` |
| COORD-4 | cloud | Coordinator CBOR reader trusts attacker length fields; mishandles `ai=27` u64 | `coordinator-cf/cbor.ts:12-36,48-61` |
| COORD-5 | cloud | `BloomDO /add` `unhex` throws on odd hex; trusts caller network/ids | `coordinator-cf/bloom-do.ts:18,44-51` |
| API-3 | cloud | `script_registry` INSERT string-concats decoder-derived `s.type` | `sentry-api-cf/worker.ts:224-231` |
| API-4 | cloud | Recursive CBOR block walker has no depth cap on R2-fetched bodies | `sentry-api-cf/block-contents.ts:76-104` |
| CRYPTO-2 | crypto | `Secp256k1.verifyOrThrow` enforces no low-S / accepts DER (canonicalization in caller only) | `Secp256k1.java:64-88` |
| CRYPTO-3 | crypto | KES `kes.skey` loaded at period 0, never rewritten as it evolves — no forward security on restart | `Sum6Kes.java:36-42`, `ForgeLoop.java:543-545` |
| CRYPTO-4 | crypto | KES/Ed25519/VRF secrets on GC heap; `Arrays.fill` can't reach relocated copies (CRY-7) | `Sum6Kes.java:284-291` |
| MEMPOOL-2 | node-app | Capacity eviction is FIFO with no fee/value priority → spam displaces honest txs | `Mempool.java:976-988` |
| NODE-1 | node-app | Single-peer fork buffer accumulates unboundedly before the `>k` refusal | `SinglePeerForkReorg.java:112,195-228` |
| MITHRIL-3 | node-app | Aggregator URLs via `URI.create`; response body unbounded; `getStream` no timeout | `MithrilAggregatorClient.java:106-178,74-90` |
| KEYS-2 | keys | Wallet passphrase copied into a non-zeroable `String` during key derivation | `WalletVault.java:157` |
| KEYS-3 | keys | Wallet vault file written with default (umask) perms, not owner-only | `WalletVault.java:100-119` |

### INFO / negative (audited, sound) / defense-in-depth

`MUX-8` (`append` int-double latent overflow) · `CBOR-1` (`CborDiagnostic.render` raw count) ·
`LSQ-3` (`(int) tag` truncation, no demonstrated exploit) · `RELAY-12` (`RelayAuthKeygen` prints
secret to stdout) · `INFRA-6` (Leios relay grants `--enable-native-access=ALL-UNNAMED`) ·
`INFRA-7` (sentry opts string-concat/eval footgun) · `API-5` (no open SSRF — hosts fixed/env) ·
`API-6` (MCP allowlist sound, intentionally public-read) · `API-7` (`/v1/blocks|tx` SQL 64-hex
regex-pinned) · `CRYPTO-5` (`OperationalCert` NPE on null coldSignature) · `LEDGER-12` (Byron/
malformed output addresses skip network-id check) · `LEDGER-13` (`WitnessSet` Javadoc stale) ·
`LEDGER-55/56/57` (**negative:** reward/σ math, vote-tally/thresholds, rollback-undo — audited
sound) · `CONS-5` (ForgeLoop `volatile` KES pair non-atomic — safe today) · `CONS-6` (header
decoders materialise attacker array lengths, bounded by CBOR layer) · `CONS-7` (Leios `verifyFa`
stake-proxy quorum, documented interim) · `PLUTUS-7` (builtins with no cost-model entry charge
zero and still execute — fail-open) · `PLUTUS-8` (`equalsData`/`serialiseData` re-decode subtrees,
cost keyed on node count) · `STORE-6/7/8` (LSM retry-cap throw / grow-move fragility / non-atomic
`pendingSync` — memory-safe) · `NODE-2` (documented `-D`/env consensus kill-switches).

---

## 6. What was verified as sound (don't re-litigate)

- `CborReader` + mux framing: overflow/depth-safe, per-protocol ingress caps, egress watchdog.
- ADA/native-asset value conservation over unsigned `BigInteger`; hash-length strictness at decode.
- Reward/σ pure math, vote-tally/thresholds, and rollback-undo journaling (`LEDGER-55/56/57`).
- Wired crypto verification (VRF, Ed25519 accept-set, BLS subgroup+identity, KES) fails closed;
  KES mutation is synchronized; leader test σ≤0-before-f≥1 ordering correct; nonce byte formats and
  fork-choice tiebreak match upstream (`09-consensus.md` negatives).
- Storage FFM: coordinated shared-Arena close → `IllegalStateException`, never SIGSEGV/UAF;
  crash-consistency (build+fsync → publish → atomic manifest → delete) correct.
- Relay #52: the producer cannot adopt a swarm-poisoned chain as canonical (it never runs a
  ChainSync initiator against the relay). No secret keys baked into images/git; Leios relay carries
  no hot keys.

---

## 7. Notes for the fixer

- IDs are stable across this report and `findings/`. Every finding in `findings/` carries a full
  Description / Impact / Recommendation and a Confidence rating; start there for the fix detail.
- HIGH `MUX-6`, `PLUTUS-1`, `COORD-1`, `COORD-2` and the relay/key findings were code-verified by
  the orchestrator; the ledger decoder findings were cross-checked against the local
  cardano-ledger Haskell. `low`-confidence findings (`LEDGER-8/10`, `RELAY` corroborations,
  several INFO) want a repro/confirmation before a large change.
- Per project policy (rule 9), each bug fix should land behind a failing regression test first
  (`…/regression/Regression_<issue>_<slug>`), and decode-strictness fixes (T1) must be checked
  against a real cardano-node accept-set, not only spec goldens (the LEDGER pass already cites the
  Haskell reference sites).
