---
type: Plan
title: "Plan — bean-native Mithril signer (in-JVM, no stock signer, no cardano-node socket)"
---

# Plan — bean-native Mithril signer (in-JVM)

- **Status:** in progress (2026-07-20). S1/S2/S3 landed; **S4 offline-complete + live-wired** — the in-JVM
  register+sign loop is built and proven by an offline closed-loop gate (§6.4), and the running-node wiring
  (live `SignerContext`, restart-durable per-epoch keystore, `--mithril-sign` flags, `FullNodeMain` hook,
  σ-equivalence startup gate) is implemented + offline-tested (§6.5). **`MithrilStakeDistribution` is now
  wired (§6.6)** — the snapshot-friendly entity (seed-parts-only, no immutable digest), so the
  Mithril-snapshot-bootstrapped ZW3RK **mainnet** producer can sign Mithril natively even though
  `CardanoDatabase` needs a from-genesis store it lacks. The live release-preprod
  register→sign→accept trial (then the mainnet flip, S5) is the residual **operator** step — steps in §6.5.
- **Goal:** make **bean itself** a first-class Mithril **signer** on mainnet (and preprod/preview),
  so the ZW3RK producer that moved from cardano-node to bean (2026-07-19) resumes Mithril signer
  participation — **without** running a stock `mithril-signer`, **without** a cardano-node-format
  immutable DB, and **without** a cardano-node socket for LocalStateQuery. bean supplies both gaps the
  stock signer hit: (a) the immutable-file digests, from its own store; (b) the chain queries
  (stake distribution, epoch, era, KES period, tip), from its own ledger.
- **Ground truth:** [../research/mithril/bean-native-signer.md](../research/mithril/bean-native-signer.md)
  (source-cited digest; read it first). Reuses the already-shipped verify side
  ([mithril-in-node-verification.md](mithril-in-node-verification.md), `node-app/.../mithril/`).
- **Non-goals:** aggregation / certificate production (aggregator's job — bean never does it); a public
  Mithril aggregator; the SNARK/halo2 proof systems (feature-gated upstream, not deployed);
  `CardanoTransactions`/`CardanoStakeDistribution`/`CardanoImmutableFilesFull` signing (later, if ever).

---

## 0. Strategy in one paragraph

The signer role decomposes into **crypto** (already ~90% present), **data** (immutable digests — bean
already reproduces the *root* on the verify side; now needs the *files/per-file digests* from its own
store), **queries** (stake distribution + epoch/era/tip/KES — all internal to bean), and
**orchestration** (a per-epoch register→sign→publish loop + the aggregator POSTs + a per-epoch BLS key
store). Because bean already ported the STM concatenation **verify** math and already custodies the KES
hot key for forging, the net-new work is small and almost entirely pure-Java. **Recommended architecture:
implement the signer in-JVM as a `mithril-signer` package in `node-app`, reusing `node-app/.../mithril/`,
`Bls12381`, `crypto/Sum6Kes`, and bean's σ — not as a sidecar and not as an FFM binding to the Rust
`mithril-stm` crate.**

---

## 1. Crypto — rule 10 compliant, reuse the blst FFM leaf (do NOT bind mithril-stm)

**Decision: NO FFM binding to the Rust `mithril-stm` crate, and NO new `crypto-ffi-*` module.** The
2026-06-09 survey's "Option B (bind the Rust crate)" is unnecessary: bean already has the blst primitive
(`Bls12381` in `crypto-ffi-sodium`, the sole native leaf) and the STM concatenation math ported to Java
(`MithrilBls`, `Lottery`, `MithrilMerkle`, `ProtocolMessage`). Binding the async, Tokio-based Rust crate
would add a perpetual Rust/cross-compile maintenance burden and a fragile FFI boundary for zero crypto
gain — the crypto is one primitive (blst) bean already bridges. Rule 10 is satisfied because **every
cryptographic operation is a blst call; the Java code is protocol math**, exactly as on the verify side.

The **only** genuinely new native op is **BLS key generation**. Everything else reuses existing ops.

### 1.1 Binding surface (what must be added)

Add to the existing `Bls12381` FFM leaf (`crypto-ffi-sodium/src/main/java/.../sodium/Bls12381.java`), the
same file/pattern as the current blst downcalls — **no new module, no new build target**:

- **`blst_keygen(byte[] ikm) -> byte[] sk32`** — the one new downcall. `BlsSigningKey::generate` fills 32
  random IKM bytes and calls blst `key_gen(ikm, &[])` (HKDF-based; salt/expand internal to blst — bind it,
  do not re-derive). Maps to `blst_keygen` + `blst_sk_serialize`/`blst_bendian_from_scalar` (32-byte scalar).
- **`g1Generator()`** (const) — for `k2 = g1_generator · sk` in the PoP. (`g2Generator()` already exists;
  add the G1 generator, or expose `blst_sk_to_pk_in_g1`.)

That is the whole native delta. **No new Rust crate.** (If a G1-generator const is awkward, the precedent
`crypto-ffi-sodium/native/ed25519-batch` shows how a tiny Rust cdylib is added + built — but keep it in
reserve; a blst const is simpler.)

### 1.2 Pure-Java produce-side (promote verify → sign), in `node-app/.../mithril/`

Extend `MithrilBls` with the **sign** direction (each line reuses an existing `Bls12381` op):

- **`sign(sk, msg) = Bls12381.g1ScalarMul(Bls12381.g1HashToGroup(msg, EMPTY_DST), skScalar)`** — the BLS
  min_sig individual signature. `MithrilBls` already hashes to G1 with the empty DST for verify.
- **`verificationKey(sk) = Bls12381.g2ScalarMul(Bls12381.g2Generator(), skScalar)`** — 96-byte G2 vk.
- **`proofOfPossession(sk)`**: `k1 = sign(sk, POP_CONST)` (a G1 sig of the fixed `POP` tag — confirm bytes,
  OQ-3), `k2 = Bls12381.g1ScalarMul(g1Generator(), skScalar)`, `pop = k1(48) ‖ g1Compress(k2)(48)`.
- **`Initializer`/single-signature builder**: `messageWithCommitment = msgHash ‖ avkRoot`,
  `sigma = sign(sk, messageWithCommitment)`, then reuse `Lottery.isWon` + `MithrilBls.evaluateDenseMapping`
  over `i ∈ [0,m)` to collect winning indices (identical to the verify-side lottery, just with our own sk).
  These are **the same functions the verifier already exercises** — a strong differential test hook.

**Effort: ~1 week** (0.5 wk FFM keygen + generator; 0.5 wk the sign/PoP/single-sig Java + tests). Validate
byte-for-byte against the mithril-stm golden vectors embedded in the Rust source
(`initializer.rs` `GOLDEN_CBOR_BYTES`/`GOLDEN_JSON`, `signing_key.rs`, `proof_of_possession.rs`), and
round-trip **sign → bean's own `MithrilBls.verify`/`verifyAggregate`** (closed loop, no oracle).

---

## 2. Data — how bean serves the immutable digests

The `CardanoDatabase` message is a **Merkle root over per-immutable-file SHA-256 digests** (research §0.1,
§5). bean's store is not the cardano-node chunk layout, so bean must produce those per-file digests. Two
options; **recommend (ii) with (i) as an optional interop milestone.**

### Option (i) — bean emits cardano-node-format immutable chunk files (enables the STOCK signer)

Write `NNNNN.chunk/.primary/.secondary` trios alongside bean's own `ImmutableDb`, byte-identical to
ouroboros-consensus `ImmutableDB` framing. **Value:** a stock `mithril-signer` binary could run against
bean's emitted directory — a fast, low-risk **intermediate milestone** that de-risks everything else
(proves bean's data is digest-correct against the real signer) even before bean signs natively. **Cost:**
must be **byte-exact** — the `.chunk` block framing *and* the `.primary`/`.secondary` secondary-index files
are all SHA-256'd (research OQ-1); getting the index files bit-exact is the hard part; plus ~disk for a
second copy of settled bytes (or emit lazily/on-demand up to the beacon). **Still requires a stock signer +
its KES/socket** for the actual signing — so it does **not** fully solve the owner's problem; it is a
**correctness harness / fallback**, not the destination.

### Option (ii) — bean computes the digests natively (RECOMMENDED destination)

bean computes `hex(SHA-256(file_i))` for each immutable file `≤ beacon.immutable_file_number` and builds
the Merkle root **from its own settled block store**, reusing the verify-side `CardanoDatabaseDigests` +
`MithrilMmr` that already **live-reproduced a real preview root** (`1c06470d…` at beacon 26582). The only
new requirement vs verify: on verify bean consumed a *fetched digests list*; to **produce**, bean must
generate the *per-file digests itself* — i.e. reconstruct each chunk file's exact bytes (or hash them
streaming) from its store. **This still needs byte-exact chunk reconstruction** (OQ-1), so Option (i)'s
framing work is a **shared prerequisite** — do (i)'s byte-exact framer first as a library, then (ii) hashes
its output without persisting whole files.

**Recommended sequence:** build the byte-exact **chunk framer** as a reusable component; validate it via
Option (i) (emit files, digest with a stock signer, or diff SHA-256 vs a cardano-node ImmutableDB on the
same chain range) → then wire Option (ii) (native per-file digest → `MithrilMmr` root → protocol message).
The framer + a live root match against a stock cardano-node ImmutableDB **is the phase gate** for data.

**Effort: ~2–3 weeks** (dominated by byte-exact `.chunk`/`.primary`/`.secondary` framing + its validation;
the Merkle root itself is done).

---

## 3. Queries — bean feeds its OWN chain state; no LSQ, no sidecar

The stock signer's `ChainObserver` (research §7.1) pulls `stake distribution / epoch / era / chain point /
KES period / era-datums` from a cardano-node via cardano-cli or pallas N2C. **bean has every one of these
internally** — so bean implements the `ChainObserver` role **against itself**, not against an external node:

| ChainObserver query | Bean source |
|---|---|
| `get_current_stake_distribution` (PoolId→Stake) | `ledger-conway/StakeSnapshots` + `PoolDistributionSource` + `consensus/LeaderElection` σ (the "set" snapshot; mind `SIGNER_RETRIEVAL_OFFSET = −1`) |
| `get_current_epoch` / `get_current_chain_point` | SlotClock + chain tip |
| `get_current_era` | era tracker (Conway/Dijkstra) |
| `get_current_kes_period` | `tip_slot / slotsPerKESPeriod` (genesis params) |
| `get_current_datums(address)` (era-reader) | follow-chain UTxO/datum read at the Mithril `era.addr` (OQ-5) |

**Recommendation: implement the signer IN-JVM (not a sidecar).** A sidecar would re-introduce the very
socket-query dependency we are removing (the sidecar would need to ask *bean* for σ over some IPC anyway) and
would need the KES hot key shipped to a second process. In-JVM, the signer reads bean's ledger objects
directly, reuses `MithrilAggregatorClient` + the `node-app/.../mithril/` verify code, and shares the KES
custody the forge already has. The signer runs on a **virtual thread** (bean's mini-protocol idiom): a tick
loop mirroring the Rust state machine (`Init → Unregistered → ReadyToSign/RegisteredNotAbleToSign`,
research §2).

**Critical correctness gate (OQ-8):** bean's internal σ must equal cardano-cli `query stake-distribution`
value-for-value for the epoch, or the aggregator's PoolID/stake check rejects registration (or the AVK's
`total_stake` diverges from every other signer's). Gate this with a differential vs a stock node on preprod
before mainnet.

**Effort (queries adapter): ~1 week** (thin adapters over existing bean state) + the σ-equivalence gate.

---

## 4. Orchestration — the in-JVM signer loop

New package `node-app/src/main/java/com/zw3rk/bean/node/mithril/signer/` (proposed):

- **`MithrilSignerLoop`** (virtual thread) — the state machine (research §2). Tick → read time point →
  on epoch change re-register; in `ReadyToSign`, poll the beacon-to-sign, build+sign+publish.
- **`SignerRegistration`** — per epoch: `blst_keygen` → `Initializer` (§1) → KES-sign the 192-byte vkPoP with
  bean's KES hot key at `kes_evolutions = currentKesPeriod − opcert.startPeriod` (reuse `Sum6Kes` evolve on
  an **ephemeral copy** — never mutate the forge's on-disk base key) → `POST /register-signer`.
- **`MithrilKeyStore`** — persist the per-epoch `Initializer` (Mithril `sk` + params) keyed by epoch (the
  Rust signer uses SQLite `protocol_initializer`; bean can use a small on-disk store — gitignored, like the
  forge keys). Retain a few epochs (warm-up = 2, research §2).
- **`SingleSignatureBuilder`** — build the epoch `Signer` from the aggregator's `current_signers_with_stake`
  (AVK over the whole set, our `signer_index`, `total_stake`), compute the `ProtocolMessage` for the beacon
  (`CardanoDatabaseMerkleRoot` from §2; seed parts `next_aggregate_verification_key` etc.), sign, collect
  won indices.
- **`SignaturePublisher`** — `POST /register-signatures` (HTTP `RegisterSignatureMessageHttp`) first; **DMQ**
  binary path later (research §6.1, OQ-7).
- **Aggregator client extension** — add the POSTs + `GET /epoch-settings` (+ beacon-to-sign) to the existing
  `MithrilAggregatorClient`.
- **CLI flags** — `--mithril-sign`, `--mithril-aggregator <url>`, `--mithril-kes-key`/`--mithril-opcert`
  (default to the forge's), `--mithril-signer-store <dir>`; off by default (owner-gated, like forge enforce).

**Effort: ~2 weeks** (loop + registration + key store + publisher + wire serialization). The wire
serialization (hex-of-JSON vkPoP, single-sig JSON, opcert/KES JSON — OQ-4) is the fiddly part; goldens are in
the Rust `messages/*.rs`.

---

## 5. Security / custody

- **The KES hot key is the only sensitive secret, and bean already custodies it** for forging. Mithril adds
  **one extra signature per epoch** over a 192-byte Mithril vkey — not a new secret, just a new use. Reuse
  the forge's KES key + opcert; sign on an **ephemeral evolved copy** so the signer never advances/persists
  the forge's key state (research §4). Confine KES access behind the existing forge key-custody contract.
- **The Mithril BLS `sk` is low-value**: it certifies snapshots, not blocks; compromise is bounded to ≤ the
  epoch and capped by the party's stake share; it is rotated every epoch by construction. Store it like the
  forge hot keys (local, gitignored, never `git add`), scoped per network.
- **In-JVM ≠ new attack surface**: the signer only *reads* bean's ledger σ and *writes* to the aggregator; it
  opens no new inbound port. A sidecar would be *worse* (ship the KES key + an IPC for σ).
- **Fail-safe**: the signer must never block or destabilise forging. Run it on an isolated virtual thread;
  a signer error is logged and retried next tick (`KeepState`), never fatal to the node (mirror the Rust
  `RuntimeError::is_critical` discipline).
- **Registration honesty**: bean must present the **true** opcert-derived PoolID and its **true** stake; the
  aggregator verifies both. No spoofing is possible or attempted.

---

## 6. Phased plan, gates, and effort

Each phase is independently valuable and independently gated. Total ≈ **7–10 weeks** to mainnet signing,
front-loaded with the cheap, high-confidence crypto phase.

| Phase | Scope | Gate (how we know it's done) | Effort |
|---|---|---|---|
| **S0 — Ground-truth lock** | Resolve OQ-1..8 against pinned mithril source + a live preprod node; vendor golden vectors (initializer, single-sig, register messages, a real chunk trio + its SHA-256s) | Every OQ answered with a source cite + a vendored fixture in `src/test/resources/mithril/`; σ-equivalence method fixed | 0.5–1 wk |
| **S1 — Produce-side crypto** | `blst_keygen`+G1 gen in `Bls12381`; `MithrilBls.sign`/`vk`/`PoP`; single-signature builder | Byte-exact vs mithril-stm goldens; **sign→bean-verify** round-trips green (`propertyTest`); rule-10 native-access check passes | ~1 wk |
| **S2 — Immutable digest framer** | Byte-exact cardano-node chunk framer; native per-file SHA-256 → `MithrilMmr` root from bean's store | bean's root == a stock cardano-node `ImmutableDB` root over the **same** mainnet immutable range (live diff); optional: a stock `mithril-signer` digests bean-emitted files without error (Option (i) harness) | ~2–3 wk |
| **S3 — ChainObserver-over-bean + σ gate** | In-JVM query adapters; σ source | bean σ == cardano-cli `query stake-distribution` value-for-value on preprod for ≥1 epoch boundary (differential) | ~1 wk (overlaps S2) |
| **S4 — Registration + loop (preview/preprod)** | `MithrilSignerLoop`, `MithrilSignerKeyCustody`, `MithrilSingleSignature`, `MithrilAvk`, `MithrilSignerWire`, `SignerAggregatorClient`/`HttpSignerAggregatorClient` | **Offline gate MET** (`MithrilSignerOfflineLoopTest`, §6.4): the whole register+sign pipeline verifies self-consistently vs bean's own crypto, wire byte-exact vs mithril goldens. **Live residual:** on **release-preprod** bean **registers** (`/epoch-settings` lists bean's PoolID as a `next_signer`), then in `e+2` **signs** a `CardanoDatabase` beacon and the aggregator **accepts** the single signature | ~2 wk (offline done; live run pending) |
| **S5 — Mainnet enablement** | Flip on for the ZW3RK mainnet producer; MithrilStakeDistribution too | bean's `party_id` appears in a **release-mainnet** certificate's signer set; forge metrics unaffected; tagged deploy | ~0.5 wk + soak |
| **S6 — Later (optional)** | DMQ publish path; `CardanoTransactions`/`CardanoStakeDistribution` signing | as scoped when needed | TBD |

### 6.1 What can be validated before mainnet (the testnets)

- **Offline / CI (no network):** all of S1 (goldens + closed-loop sign→verify); S2's root match can run against
  a vendored real immutable range; the σ gate can replay a settled preprod epoch. This follows bean's
  "synthesize the gate offline first" discipline — most of the risk is retired with **zero** live infra.
- **`release-preprod` aggregator** (`https://aggregator.release-preprod.api.mithril.network/aggregator`,
  pinned in `networks.json`): the **full live loop** — register, wait the 2-epoch warm-up, sign a
  `CardanoDatabase` beacon, and confirm acceptance — **before** touching mainnet. preprod has real
  multi-signer certificates, so a wrong AVK/lottery/serialization fails visibly there.
- **`release-preview`**: fastest epochs — quickest iteration on the register→sign→accept loop.

Only **S5** is genuinely mainnet-only, and it is a config flip on a path already proven on preprod.

### 6.2 S3 status (2026-07-20) — query adapters landed, live differential still open

The in-JVM `ChainObserver` query layer is implemented: `node-app/.../mithril/{MithrilChainObserver,
MithrilBeacon, MithrilChainObserverException, BeanMithrilChainObserver}.java`. `epoch`/`stakeDistribution`
reuse `PoolDistributionSource`/`LedgerStateTracker` (the exact σ Praos leader election consumes) verbatim —
no second stake pipeline. Per the project's "synthesize the gate offline first" discipline (§6.1 above),
the σ-equivalence proof landed as a **synthetic** ground-truth test
(`BeanMithrilChainObserverSigmaEquivalenceTest`: a known-by-construction ledger scenario, driven through
`applyStakeCerts`/`applyTransaction`/`tickEpoch`, asserting the observer's output equals both the
hand-computed truth and `PoolDistributionSource#poolDistributionForEpoch`'s own numbers) — this is
**necessary but not sufficient** for this row's stated gate. The table's gate is a **live** differential
(bean σ == cardano-cli `query stake-distribution` on preprod); that residual live cross-check is
**still open** and should run before S4 registers against a real aggregator.

Two items flagged for the concurrent review rather than resolved here:

- **`immutableFileNumber` is a numeric proxy, not byte-exact.** `BeanMithrilChainObserver` derives it as
  `immutableDb.tipSlot() / EpochSchedule.byronSlotsPerEpoch()`, citing
  `Ouroboros.Consensus.HardFork.Combinator.Node.InitStorage` ("we use the chunk info from the first era" —
  a single chunk size applies network-wide, so `byronSlotsPerEpoch` — which already models each network's
  first-era epoch length, Byron or otherwise — is the right divisor). This gives the **correct chunk
  number containing the settled tip slot**, but not byte-exact cardano-node chunk-file identity (closed-vs-
  open boundary, `.primary`/`.secondary` numbering) — that is S2's job (OQ-1), not yet built. Do not feed
  this field into a real signable digest before S2 lands.
- **Which epoch a signer would pass `stakeDistribution`** (Mithril's `SIGNER_RETRIEVAL_OFFSET = -1`
  bookkeeping — *when* the signer calls the observer relative to the epoch it registers/signs for) is
  deliberately **not** baked into this query layer; `stakeDistribution(epoch)` answers "what governs
  Praos leadership in `epoch`" for an explicit `epoch` the caller supplies, and S4's orchestration owns
  translating the retrieval offset into which `epoch` to ask for.

### 6.3 S2 status (2026-07-20) — byte-exact framer landed; digest wired; Byron/EBB residual flagged

The byte-exact chunk-trio framer + native digester are implemented in
`node-app/.../mithril/{ImmutableChunkInfo,ImmutableBlock,ImmutableFileReconstructor,
MithrilImmutableDigester}.java`, and every layout constant is re-derived from the local
`ouroboros-consensus` source (rule 3) and pinned by tests. The **acceptance gate** (offline, per
[../research/mithril/REVIEW.md](../research/mithril/REVIEW.md) §3.3) is met with a **vendored real
trio**: `MithrilImmutableTrioByteExactTest` reconstructs a real preview **Conway** chunk
(`27201.chunk/.primary/.secondary`, vendored to `src/test/resources/mithril/immutable/`)
**byte-for-byte** from block bytes alone (slot + identity hash decoded via `BlockView`, independent
of the index files it reproduces), and the per-file SHA-256s match. `MithrilImmutableDigester.digest`
folds the reconstructed per-file digests into the `CardanoDatabaseMerkleRoot` via the same
verify-side `MithrilMmr`/ordering (`CardanoDatabaseDigests.rootHexFromDigests`).

Verified layout (source-cited): `.chunk` = `body`s concatenated (`Impl.hs::appendBlockImpl`, no
framing); `.secondary` = fixed **56-byte** big-endian entries `blockOffset(u64) ‖ headerOffset(u16)
‖ headerSize(u16) ‖ CRC-32(u32) ‖ headerHash(32) ‖ blockOrEBB(u64)` (`Index/Secondary.hs::putEntry`;
CRC = IEEE `java.util.zip.CRC32` = `Data.Digest.CRC32`); `.primary` = version byte `1` + backfilled
`u32be` secondary-offsets, `backfillChunk`-padded to the chunk size when **sealed**
(`Index/Primary.hs`); `headerOffset = 3` for a Conway block = consensus's `shelleyBinaryBlockInfo`
`headerOffset (=1) + 2` (the two-byte `CardanoBlock` envelope, `Cardano/Node.hs`).

**Key finding — the ImmutableDB chunk size is the Byron genesis `10*k`, NOT the epoch length.** The
whole chain uses one chunk size from the first era (Byron): mainnet/preprod **21600**, **preview
4320** (k=432) — confirmed empirically (real slot `117508327 / 4320 = 27201`, the file number). This
**corrects the S3 `immutableFileNumber` proxy** in `BeanMithrilChainObserver`, which divides by
`EpochSchedule.byronSlotsPerEpoch` (= 86400 for preview, the *epoch* length) and so computes the
wrong chunk number for a Byron-less net. When S4 feeds a real signable beacon it must derive
`immutable_file_number` from `ImmutableChunkInfo` (the 4320/21600 chunk size), not the epoch length.

**Residual (OQ-1a, marked — not faked):** the vendored trio is Conway (no EBB). The Byron/EBB
relative-slot-0 + `blockOrEBB = epoch` framing is pinned by a hand-computed known-answer
(`ImmutableFileReconstructorTest`), but **real** Byron byte-exactness (Byron block header nesting;
EBB classification of a deep Byron block, which needs the Byron codec) still needs a **vendored real
Byron+EBB trio** — a mainnet/preprod `00000.chunk/.primary/.secondary` (chunk 0 = Byron epoch 0,
relative slot 0 a real EBB). Drop it into `src/test/resources/mithril/immutable/` and add it to the
byte-exact gate to retire OQ-1a. Until then, `MithrilImmutableDigester` treats every block as a
regular block (correct for bean's Conway-and-later snapshot-bootstrapped store; a from-genesis Byron
range needs the EBB adapter).

### 6.4 S4 status (2026-07-20) — offline closed loop complete; live release-preprod run is the residual

The in-JVM signer register+sign loop is **built and offline-proven**, tying the S1/S2/S3 foundations
into an end-to-end signer. New code (all in `node-app/.../mithril/`, package-flat so it reuses the
package-private `MithrilBls`/`MithrilMerkle`/`Lottery`/`ProtocolMessage`/`MithrilImmutableDigester`):

- **`MithrilSignerWire`** — the byte-exact wire codec. The three fiddly hex-of-JSON registration
  fields (`verification_key` = `{"vk":[..],"pop":[..]}`, the 6-level-nested `Sum6Kes`
  `verification_key_signature`, the `operational_certificate` array) and the STM single-signature
  `{"sigma":[..],"indexes":[..],"signer_index":N}` — each **round-tripped byte-for-byte against the
  real mithril golden vectors** (`register_signer.rs` / `register_signature.rs` @ `e5f3c86b`),
  closing OQ-4 offline. Plus the two outer request-body builders.
- **`MithrilAvk`** — the produce-side AVK Merkle root over the epoch signer set, reproducing
  mithril-stm `MerkleTree::new` (leaves ordered by `(stake, vk)` per `ClosedRegistrationEntry::cmp`,
  leaf `Blake2b256(vk96‖stake_be64)`, absent sibling `Blake2b256([0])`), cross-checked against the
  **live-validated** verify-side `MithrilMerkle` (every single-leaf path it emits is accepted).
- **`SignerAggregatorClient`** (interface) + **`HttpSignerAggregatorClient`** — endpoints pinned to
  `openapi.yaml`: `GET /epoch-settings`, `GET /`, `POST /register-signer` (201), `POST
  /register-signatures` (201/202). JDK `HttpClient`, no new dependency, fail-closed on non-2xx.
- **`MithrilSignerKeyCustody`** — per-epoch fresh BLS keygen (cached by epoch) + the `/register-signer`
  body; KES-signs the 192-byte `vk‖pop` on an **ephemeral evolved copy** of the forge KES key
  (deserialize the period-0 base, evolve `currentKesPeriod − opcert.start`, sign, discard) so the
  forge's key state is never advanced/persisted.
- **`MithrilSingleSignature`** — the pure produce pipeline: `CardanoDatabase` `ProtocolMessage` →
  AVK → STM lottery (`MithrilBls.createSingleSignature` over `signed_message ‖ avk_root`) → the
  `/register-signatures` body with the correct `signer_index`.
- **`MithrilSignerLoop`** — the fail-safe virtual-thread state machine mirroring the stock signer
  (`state_machine.rs`): `Init → register-on-epoch-change → sign-when-a-CardanoDatabase-message-is-open`.
  A tick error is logged and retried, **never fatal to forging**. Live-only inputs (KES period, S2 db
  root, S3 signer set + σ, open message) sit behind a `SignerContext` seam.

**Offline acceptance gate — MET** (`MithrilSignerOfflineLoopTest`, per §6.1 "synthesize the gate
offline first"). It drives the whole pipeline — real `BeanMithrilChainObserver` beacon + σ stake (S3),
the S2 `CardanoDatabaseMerkleRoot` fold, `ProtocolMessage`, register payload, single signature —
through `MithrilSignerLoop` against a **recorded/mock aggregator**, and asserts with **no network and
no oracle**: (1) the registration payload verifies (`Sum6Kes` over `vk‖pop` at the right evolution;
PoP `k1` a valid BLS sig of `b"PoP"`; the opcert's cold sig authorizes the KES key); (2) the single
signature verifies via bean's **own** `MithrilBls.verify` at the exact `signed_message ‖ avk_root`
preimage and `signer_index`; (3) every won index matches bean's **own** S1 `Lottery` eligibility.
Plus `LOTTERY_LOST` and `NOT_ELIGIBLE` (pre-warm-up) cases.

**Residual = the LIVE `release-preprod` register→warm-up→sign→accept run** (needs network + a funded
preprod pool — out of an offline agent's scope). To run it:

1. Point the loop at `https://aggregator.release-preprod.api.mithril.network/aggregator` (per
   `networks.json`) via `HttpSignerAggregatorClient`; wire `SignerContext` to the running node
   (`currentKesPeriod` from tip slot / `slotsPerKESPeriod`; `cardanoDatabaseMerkleRoot` from
   `MithrilImmutableDigester` over the settled `ImmutableDb`; `registeredSignerSet` from
   `/epoch-settings` current-signers joined with `BeanMithrilChainObserver.stakeDistribution`; the
   open message + seed parts from the aggregator's pending certificate).
2. Construct `MithrilSignerKeyCustody.forForgeKeys(...)` from the preprod pool's **forge** KES key +
   opcert + cold vkey (`PoolKeys.loadFrom`) and its registered `--mithril-party-id pool1…`.
3. Start the loop; confirm the aggregator's `/epoch-settings` next-signers lists bean's `party_id`
   (registration accepted), then after the 2-epoch warm-up confirm a `CardanoDatabase` certificate's
   signer set includes bean's `party_id` (signature accepted).

**Live-run pre-checks (verify against a live signer before the flip):**
- **σ-equivalence (OQ-8, S3 gate):** bean's `stakeDistribution(epoch)` must equal cardano-cli
  `query stake-distribution` value-for-value for the target epoch (mark/set/go, `SIGNER_RETRIEVAL_OFFSET
  = −1`), or the aggregator rejects the PoolID/stake at registration / the AVK `total_stake` diverges.
- **AVK leaf ordering + `signer_index`:** the `(stake, vk)` order + blst vk `Ord` assumption should be
  confirmed against a real preprod certificate's signer set (the offline gate is self-consistent
  regardless; a live cert pins the aggregator-side order).
- **ProtocolMessage seed parts:** the `next_aggregate_verification_key` / `next_protocol_parameters` /
  `current_epoch` seed values must match the aggregator's open message exactly (bean signs whatever it
  computes; a mismatch → the single-sig is over the wrong `signed_message` and is rejected).
- **Per-epoch key durability (warm-up continuity):** a signer must reuse the *same* BLS key it
  registered 2 epochs earlier; `MithrilSignerKeyCustody`'s cache is in-memory only, so a restart-durable
  per-epoch key store (the stock signer's SQLite `protocol_initializer`) is needed before a real
  multi-epoch live run.

The corrected `immutableFileNumber` (#12, the 10·k chunk size — S2 finding above) landed first as its
own commit.

---

## 6.5 S4 live wiring (2026-07-20) — the running-node signer + release-preprod→mainnet enablement

The four S4 residuals (§6.4) are now **implemented and offline-proven** — bean can run the signer against
a live aggregator with real forge keys. New code, all in `node-app/.../mithril/`:

- **`LiveSignerContext`** — the `MithrilSignerLoop.SignerContext` over the running node. `currentKesPeriod`
  = `currentSlot / HeaderMonitor.SLOTS_PER_KES_PERIOD` (the forge's own derivation); `cardanoDatabaseMerkleRoot`
  folds bean's settled `ImmutableDb` via the S2 `MithrilImmutableDigester`; `registeredSignerSet` joins the
  aggregator's `/epoch-settings` `current_signers` (party_id + vk) with bean's σ by pool id (via `PoolIdBech32`,
  a minimal in-package bech32 decoder — non-crypto plumbing); `openCardanoDatabaseMessage` reads the epoch's
  **seed parts** (`next_aggregate_verification_key`, `next_protocol_parameters`) **verbatim** from the
  aggregator's newest certificate for the epoch (`GET /certificates`), so bean signs the identical
  `ProtocolMessage` every other signer does (no recomputation drift).
- **`MithrilSignerKeyStore`** — the restart-durable per-epoch BLS keystore under `<db-dir>/mithril-signer`
  (`bls-epoch-<N>.key`, raw 32-byte scalar, **atomic write-tmp + fsync + `ATOMIC_MOVE`**, `0600`,
  length-checked on load, pruned to a trailing window). `MithrilSignerKeyCustody.forForgeKeys(…, keyStore)`
  consults it, so a **restart mid-warm-up reuses the identical registered key** (the two-epoch warm-up needs
  the key registered in `e` to still exist when signing in `e+2`).
- **`MithrilSignerService.startIfEnabled(…)`** — the factory `FullNodeMain` calls: loads the forge pool keys
  (strict cold-key↔party-id match — never signs as a mismatched identity), builds the observer + HTTP
  aggregator client + custody + context, and starts the loop on a virtual thread. **Fail-safe:** any
  misconfiguration logs and returns empty (the node runs normally); the loop itself catches every tick error.
- **CLI flags** (`NodeConfig`): `--mithril-sign` (default **OFF**, `BEAN_MITHRIL_SIGN`), `--mithril-aggregator
  <url>` (`BEAN_MITHRIL_AGGREGATOR`), `--mithril-party-id pool1…` (`BEAN_MITHRIL_PARTY_ID`). Wired into
  `FullNodeMain` after the σ source (`LedgerStateTracker`) + settled store are ready; a shutdown hook stops it.
- **σ-equivalence startup gate (OQ-8):** before **every** registration the loop consults
  `LiveSignerContext.registrationRejectionReason(epoch)`, which **logs bean's per-pool σ** for the signing
  epoch and returns `TickOutcome.REGISTRATION_BLOCKED` (fail-closed, loudly logged, **never registers**) if
  bean's own σ does not credit the pool with positive stake. The join key is `hex(Blake2b-224(coldVk))` — the
  authoritative opcert-derived pool id, not the (spoofable) `--mithril-party-id` string.

**Tests** (offline, no network): `MithrilSignerLiveWiringTest` drives the fully-wired loop through the real
`LiveSignerContext` over a real `ImmutableDb` + `LedgerStateTracker` σ + durable keystore — register→sign,
with the single signature verified via bean's **own** `MithrilBls` at the exact `signed_message ‖ avk_root`
preimage over a root folded from the real settled store (the **last sealed** chunk, not the open tip chunk);
plus a **keystore-restart** case (a fresh keystore + custody re-registers the **identical** BLS key), a
**fail-safe** case (aggregator down ⇒ every tick `ERROR`, nothing submitted, no throw), and the **σ-gate**
case (no stake ⇒ `REGISTRATION_BLOCKED`, never registered). `MithrilSignerKeyStoreTest`, `PoolIdBech32Test`
(pinned against a **real** release-preprod pool id), `MithrilSignerServiceTest` (every fail-safe config guard),
and `NodeConfigMithrilSignerTest` (the flags) round it out.

### 6.5.1 Trial on release-preprod FIRST (do this before mainnet)

Aggregator `https://aggregator.release-preprod.api.mithril.network/aggregator`. Use a **preprod** pool's
**forge** KES/opcert (the signer reuses them — no separate key) and its registered `pool1…` party id.

```
nix develop -c gradle :node-app:run --args="\
  --network preprod --producer \
  --pool-keys <preprod-forge-keys-dir> \
  --db-dir <preprod-db-dir> \
  --mithril-sign \
  --mithril-aggregator https://aggregator.release-preprod.api.mithril.network/aggregator \
  --mithril-party-id pool1<preprod-pool-id> "
```
(Or set `BEAN_MITHRIL_SIGN=1 BEAN_MITHRIL_AGGREGATOR=… BEAN_MITHRIL_PARTY_ID=…` on the existing producer
command; the darwin-2 producer scripts add the three flags to the preprod JVM.)

Acceptance, in order:
1. **σ gate green** — the node logs `mithril: σ gate for epoch <e> — pool <id> stake=<n> of total=<T>` with
   `stake > 0`. If it logs `NOT registering … σ gate refused`, the node is still catching up (or σ diverges) —
   wait for the fold to reach the epoch; do **not** proceed until green.
2. **Registration accepted** — after `mithril: registered signer for epoch <e>`, confirm the pool appears in
   the aggregator's next-signers within an epoch:
   `curl -s …/aggregator/epoch-settings | jq '.current_signers[].party_id, .next_signers[]?.party_id'`
   contains the party id (registration is recorded for `e+1`, `SIGNER_RECORDING_OFFSET`).
3. **Signature accepted (after the 2-epoch warm-up)** — from `e+2`, confirm a `CardanoDatabase` certificate's
   signer set includes the party id:
   `curl -s …/aggregator/certificates | jq '.[] | select(.signed_entity_type.CardanoDatabase) | .metadata.signers[].party_id'`
   contains it. The node logs `mithril: submitted single signature for CardanoDatabase beacon …`.

### 6.5.2 The full value-for-value σ cross-check (OQ-8, do once on release-preprod)

The code gate only checks `stake > 0`. Before mainnet, prove bean's σ equals the network's **value-for-value**
for the signing epoch (a wrong `total_stake` diverges the AVK and rejects the signature):

```
# bean's σ (logged at registration, or add a one-shot dump); the network's, from a stock node on preprod:
cardano-cli query stake-distribution --testnet-magic 1   # (or query stake-snapshot per pool)
```
Compare bean's per-pool stake for the signing epoch (`SIGNER_RETRIEVAL_OFFSET = −1`, mark/set/go) against the
cardano-cli output. `BeanMithrilChainObserverSigmaEquivalenceTest` already proves the observer == bean's own
`PoolDistributionSource` by construction; this live diff closes the remaining aggregator-side equivalence.
A single successful **accepted signature** on preprod is itself the end-to-end σ proof (the aggregator rebuilds
the AVK from its stakes and would reject a mismatch).

### 6.5.3 Enable on the MAINNET producer (only after preprod is green)

Aggregator `https://aggregator.release-mainnet.api.mithril.network/aggregator`, the ZW3RK party id, the
**existing forge** KES/opcert (reused — **never a separate key**, KES custody unchanged). Pre-conditions,
all hard gates:
- **σ gate must be green** on mainnet (the node caught up, pool credited) — the registration is fail-closed
  otherwise, so a not-yet-synced node simply will not register (safe).
- **preprod trial passed** §6.5.1 + the σ cross-check §6.5.2.
- Add the three flags to the mainnet producer (the node command, or `ops/darwin-2/` in the
  operations repository), tag the deploy
  (`deploy/darwin2-mainnet/<UTC>`), and restart the mainnet producer JVM (owner-gated).
- Confirm bean's `party_id` appears in a **release-mainnet** `CardanoDatabase` certificate's signer set after
  the warm-up (§6.5.1 step 3 against the mainnet aggregator). Forge metrics must be unaffected (the signer is
  an isolated virtual thread; a signer error is logged, never fatal).

### 6.5.4 Remaining residuals / risks before a live mainnet register

- **OQ-6 — beacon selection.** bean signs its **signer-observed** last-sealed chunk
  (`SignerContext.signableBeacon`), not an aggregator-advertised beacon (the `/certificate-pending` endpoint
  404s on the current API; there is no pull). If the aggregator's open `CardanoDatabase` message is for a
  different `immutable_file_number`, the signature is queued/rejected (fail-safe, retried). Confirm on preprod
  that a signer-observed sealed beacon is accepted; if not, the residual is to source the beacon from the
  aggregator's open message. **CardanoDatabase signing also needs a from-genesis store** (the digest is over
  chunks `[0, N]`) — a Mithril-snapshot-bootstrapped store cannot fold chunk 0 and will fail-safe;
  **`MithrilStakeDistribution` (empty entity part, seed-parts-only) is now wired** (§6.6) and is the
  snapshot-friendly path for exactly this producer.
- **OQ-8 — σ exactness.** Covered by the code gate (`stake > 0`) + the §6.5.2 cross-check; the first accepted
  preprod signature is the real proof.
- **Open-message seed parts** are sourced from `GET /certificates` (full list, newest-first, `MAX_BODY` 8 MB).
  If a network's certificate list grows past that cap the fetch fails-safe (no signing, node unaffected);
  revisit with a bounded/paged query if it ever trips.
- **Warm-up continuity across a key-store loss.** The keystore lives under `--db-dir`; wiping the db dir mid-
  warm-up loses the registered key (a fresh key would be registered, re-starting the 2-epoch clock). Back it up
  with the forge hot keys (it is gitignored runtime state, per-network by db dir).

---

## 6.6 MithrilStakeDistribution wired (2026-07-20) — the snapshot-friendly entity + entity-type selection

The **`MithrilStakeDistribution`** signed-entity-type is now wired into the in-JVM signer, so a
Mithril-**snapshot**-bootstrapped node — precisely the ZW3RK mainnet producer, which moved off
cardano-node and holds no `ImmutableDb` chunk 0 — can **sign Mithril natively**. `CardanoDatabase`
cannot serve this node (its digest is over immutable chunks `[0, N]`, so the from-genesis fold
fail-safes, §6.5.4); `MithrilStakeDistribution` needs **no digest at all**.

**Ground truth (mithril @ `e5f3c86b`).** The MSD signable is `ProtocolMessage::new()` — an **empty
entity part** (`internal/.../signable_builder/mithril_stake_distribution.rs`); so the whole signed
message is exactly the **seed parts** the seed builder injects into *every* message
(`mithril-signer/src/services/signable_builder/signable_seed_builder.rs`):
`next_aggregate_verification_key`, `next_protocol_parameters`, `current_epoch`. Its beacon is the
**epoch alone**, and the `/register-signatures` `entity_type` is **`{"MithrilStakeDistribution": E}`**
— a *bare integer* (externally-tagged serde arm; `Epoch` is a transparent `u64`), vs
`CardanoDatabase`'s `{"CardanoDatabase":{epoch,immutable_file_number}}` object
(`mithril-common/src/entities/signed_entity_type.rs`; `openapi.yaml` example
`{"MithrilStakeDistribution": 246}`). Everything else — the AVK over the epoch's registered
signer-set + σ (`MithrilAvk`), the STM lottery, the single signature over `signed_message ‖ avk_root`,
the `signer_index` — is **identical** to `CardanoDatabase`; MSD is strictly the *simpler* entity (drop
the merkle-root part + swap the beacon).

**What landed** (all in `node-app/.../mithril/`, package-flat reuse):
- **`MithrilSignerWire`** — `entityType{CardanoDatabase,MithrilStakeDistribution}Json` + a generic
  `registerSignatureBody` the two entities share (only the beacon differs). The MSD entity beacon is
  byte-pinned against the `openapi.yaml` example.
- **`MithrilSingleSignature`** — `mithrilStakeDistributionMessage` (seed parts only); `build` now takes
  the `entity_type` JSON, so the AVK/lottery/single-sig pipeline is reused verbatim across entities.
- **`MithrilSignerLoop`** — **entity-type selection**: each tick attempts *every* supported entity that
  is advertised + open + eligible, **isolating** each so one's failure never blocks another.
  `MithrilStakeDistribution` is **always attempted** (needs only σ, which bean always has);
  `CardanoDatabase` is attempted but **self-fail-safes** — when its from-genesis digest throws on a
  snapshot store the loop reports `CARDANO_DATABASE_UNAVAILABLE` (a graceful skip, never a hard error,
  never blocking the MSD signature). The register gate now fires when the aggregator advertises **any**
  entity bean supports, and the **σ-equivalence startup gate (OQ-8) is shared**, so it still applies to
  MSD.
- **`LiveSignerContext.openMithrilStakeDistributionMessage`** — sources the same certificate seed parts
  as `CardanoDatabase` (both certify the epoch's next-AVK link).

**Offline-proven** (no network, no oracle): the MSD register→sign path over the real
`BeanMithrilChainObserver` σ, with the single signature verifying via bean's **own** `MithrilBls` at the
exact `signed_message ‖ avk_root` preimage; a **snapshot-bootstrapped store (no genesis) signs MSD while
`CardanoDatabase` fails safe** (the key test — `MithrilSignerLiveWiringTest`); the MSD
`/register-signatures` body byte-exact vs the wire format (`MithrilSignerWireTest`); and the σ gate still
refuses a pool with no stake. `nix develop -c gradle :node-app:check` green.

**So the mainnet producer can now register + sign `MithrilStakeDistribution` natively** (offline-proven,
end-to-end). `CardanoDatabase` remains a from-genesis-only entity for this node until an M8 from-genesis
store is available. **Remaining live-only residual** (unchanged from §6.5.1–§6.5.3, now applied to MSD):
the release-preprod → release-mainnet **register → 2-epoch warm-up → sign → accepted-in-a-certificate**
run, gated on the σ value-for-value cross-check (§6.5.2). The `SIGNER_RETRIEVAL_OFFSET = −1` /
`SIGNER_SIGNING_OFFSET = 2` cadence is the same for both entities; retiring the external
`mithril-signer` is the S5 flip once a preprod MSD signature is accepted.

### 6.6.1 Registration-epoch = aggregator-advertised + recording offset (first-mainnet-register fix)

The **first live mainnet register** (2026-07-20, ZW3RK producer vs release-mainnet) was rejected
**`HTTP 500: unexpected signer registration round epoch: current_round_epoch: 645, received_epoch: 643`**.
Root cause: `MithrilSignerLoop.register` used bean's **local** ledger epoch (`observer.currentEpoch()`,
which lagged the network by a epoch — 643 while the network was at 644) as the registration epoch. The
registration epoch is **not** a local value — it is **authoritative from the aggregator**.

**Verified model (mithril @ `e5f3c86b`, cross-checked against the live release-mainnet aggregator on
2026-07-20 when Koios tip = epoch 644):**

- `GET /epoch-settings` `.epoch` = the aggregator's **current** epoch (`epoch_of_current_data()`,
  mithril-aggregator `services/message.rs`). Live value: **644** (== the network's current epoch).
- The signer registers for the **recording** epoch = `.epoch.offset_to_recording_epoch()` =
  `.epoch + SIGNER_RECORDING_OFFSET` where `SIGNER_RECORDING_OFFSET = 1` (mithril-common
  `entities/epoch.rs`). The **stock signer** applies this: `mithril-signer`
  `runtime/runner.rs::register_signer_to_aggregator` POSTs
  `epoch_of_current_data().offset_to_recording_epoch()` and keys its per-epoch protocol initializer
  (BLS key) by that same recording epoch. The **aggregator** opens the round at
  `new_time_point.epoch.offset_to_recording_epoch()` (`runtime/runner.rs`) and rejects any other epoch
  in `services/signer_registration/leader.rs::register_signer` (the exact error above). So the round
  epoch = 644 + 1 = **645**.

> **Note:** the registration epoch is `/epoch-settings.epoch` **+ 1**, not `/epoch-settings.epoch`
> directly. `/epoch-settings.epoch` advertises the aggregator's *current* epoch (644), and the fixed
> `SIGNER_RECORDING_OFFSET (+1)` is applied on top — confirmed live (endpoint returned 644 while Koios
> tip was 644 and the round wanted 645). Sourcing the *current epoch* from the aggregator (not bean's
> lagging ledger) is the key correction; the +1 is a fixed protocol constant, not a per-network value.

**Fix (landed):** `MithrilSignerLoop` reads `/epoch-settings` once per tick and registers for
`epochSettings.epoch() + SIGNER_RECORDING_OFFSET`. The per-epoch BLS key + durable keystore
(`MithrilSignerKeyStore`) are keyed by that **registration epoch**, so a restart within the round
reuses the identical registered key; the KES period stays the current-slot evolution (it authorizes
the registration-epoch BLS vk under the forge opcert). The σ-equivalence gate stays on bean's own
**signing-side** epoch (the one bean's ledger can answer σ for via its `set`/`mark` snapshots) — an
advisory "do we have any stake" pre-check; the authoritative stake check is aggregator-side against
the recording epoch's stakes. Reproducing regression:
`MithrilSignerLiveWiringTest.registerUsesAggregatorAdvertisedEpochNotLocalLedgerEpoch` (aggregator
advertises 644, bean's ledger at 643 ⇒ bean registers for **645**, not 643).

**Signing-side offset — the 2-epoch warm-up residual (confirm on a live preprod cert BEFORE relying
on the signature step).** The loop still signs for bean's own **current** epoch **without** the
`SIGNER_RETRIEVAL_OFFSET = −1` on the key/σ/signer-set lookup. Per the same mithril source, when a
signer signs at current epoch `C` it must use the key + stake it recorded for
`C.offset_to_signer_retrieval_epoch() = C − 1` (the round registered two epochs earlier,
`SIGNER_SIGNING_OFFSET = 2`), so its vk matches the aggregator's `current_signers` set for `C`.
bean's current single-epoch model is correct only when register-epoch and sign-epoch coincide (the
offline gate's single coherent epoch). **Before the signature step (2 epochs after a successful
register), confirm against a real release-preprod `CardanoDatabase`/`MithrilStakeDistribution`
certificate whether bean's `party_id` + vk appear in the aggregator's current-signer set for the
signing epoch; if not, apply the −1 retrieval offset to the signing-side key/σ/signer-set lookup.**
Registration succeeding (this fix) is the prerequisite and is independently verifiable via
`/epoch-settings` next-signers.

### 6.6.2 Registered but never signed (2026-08-30) — B1+B2+B3, now fixed; corrects the `C − 1` claim above

**Live status when this section was written:** the ZW3RK mainnet producer had registered as a
Mithril signer every epoch **649 through 653** (18 days) and had **never signed once**. Three
independently fatal defects stacked on top of the residual §6.6.1 flagged:

- **B1 — no retrieval offset was ever applied.** `MithrilSignerLoop` looked its own key and the
  AVK up at the signing epoch's own label `C` directly — not `C` minus any offset. Verified live
  against a real mainnet round: the epoch-652 certificate's own AVK (`nr_leaves 237`, `total_stake
  4201704774311371`) is byte-for-byte `/signers/registered/650`'s party set + stakes, and that same
  round's party-id set is byte-for-byte `epoch-settings-652.json`'s `current_signers` (never round
  651's, which instead matches `next_signers` — the round that will sign epoch 653). **The correct
  offset is `C − 2`, not `C − 1`** — this corrects the residual paragraph immediately above, which
  said `SIGNER_RETRIEVAL_OFFSET = −1`/`C − 1`; that number was never cross-checked against a live
  certificate, and the live data settles it at `2`. (`registered_at + 2 == signing_at` is a field
  the aggregator states outright, e.g. round 651 → `signing_at: 653`.) With no offset applied at
  all, the membership check found nothing and every tick returned `NOT_ELIGIBLE`, silently.
- **B2 — the AVK was built from bean's own σ, not the aggregator's recorded stakes.**
  `LiveSignerContext.registeredSignerSet` joined the aggregator's vkeys with bean's own
  observed stake distribution. The certificate AVK is built from whatever the aggregator's closed
  registration round recorded — proven by the same round-650 byte-for-byte match above. Bean's own
  σ differs from the recorded stakes at the ppm level, so every signature bean built was over the
  wrong AVK root and would have been discarded even had B1 not blocked it first.
- **B3 — seed parts were read from a certificate that usually doesn't exist yet.** The epoch's
  first certificate is not sealed until roughly two minutes after the epoch opens; a
  certificate-only `openSeedParts` misses that window almost every epoch, reporting
  `NO_OPEN_MESSAGE` for most of it.

**Fixed** (`MithrilSignerLoop.SIGNER_RETRIEVAL_OFFSET = 2`, `LiveSignerContext.registeredSignerSet`
sourcing stakes from `SignerAggregatorClient.registeredSigners(epoch − 2)`, and
`LiveSignerContext.openSeedParts` falling back to a local computation —
`MithrilSeedParts` — when no certificate exists yet). Every construction is pinned byte-for-byte
against a real epoch-652 mainnet certificate captured live 2026-08-30
(`node-app/src/test/resources/mithril/live-652/`), including `MithrilAvk.build`'s Merkle root
itself (previously unchecked against a live certificate — it needed no change; the one real gap
the fixture caught was the AVK wire encoder missing the certificate's trailing `"hasher":null`
field inside `mt_commitment`). The live deploy + confirmation that a submitted signature is
accepted into a real certificate (epoch 653, eligible from 2026-09-01 21:44:51 UTC) remains
operator-gated.

#### Erratum (2026-09-22) — §6.6.2's `C − 2` is the ROUND index, not the KEY label

§6.6.2's B1 bullet says *"The correct offset is `C − 2`, not `C − 1`"* and closes with *"Fixed
(`SIGNER_RETRIEVAL_OFFSET = 2` …)"*. That conflated two different epochs, and the conflation
shipped in `da1caba8a`. Both numbers were right, about different things:

- **`C − 2` is the round index** — correct, and unchanged. `/signers/registered/{E}` means
  "registered **during** `E`"; the aggregator states `registered_at + 2 == signing_at`, so the round
  in force at signing epoch `C` is `C − 2`. Every byte-for-byte proof §6.6.2 cites (round 650 vs
  the epoch-652 certificate's AVK, round 650 vs `epoch-settings-652.json`'s `current_signers`) is
  about *that round*, and all of it still holds. `LiveSignerContext` was and remains correct here.
- **`C − 1` is the key label** — which is what §6.6.1 said, and §6.6.2 wrongly "corrected".
  `registered_at` is **not** the epoch a signer POSTs. A signer POSTing while the aggregator
  advertises `E` carries `E + 1` (`SIGNER_RECORDING_OFFSET`), and bean stores its BLS key under that
  same label — the aggregator's own `signer_routes.rs` notes *"the given epoch is the epoch at
  which the signer registered, the store works on the recording epoch, so we need to offset"*. So
  the key in force at `C` was POSTed during `C − 2` and is stored under `(C − 2) + 1 = C − 1`.
  This is mithril-common's `SIGNER_RETRIEVAL_OFFSET = −1`.

Applying the round relationship to the key label made `MithrilSignerLoop` load last round's key and
report `NOT_ELIGIBLE` on every tick from `da1caba8a` (2026-08-30) until 2026-09-22 — the same
symptom B1 had described, from the opposite side. The mainnet producer registered at every epoch
boundary in that window and never signed.

Fixed by naming Mithril's two offsets and deriving the third by composition:
`signingKeyLabel(C) = recordingEpoch(registeredDuring(C)) = C − 1`, so no third, independently
settable number exists. Diagnosis:
[2026-09-22 Mithril signing analysis](../reports/2026-09-22-mithril-signing-analysis.md) (F1/F2);
implementation: [2026-09-22 Mithril retrieval-offset fix](2026-09-22-mithril-retrieval-offset-fix.md);
pinned by `Regression_mithril_signs_with_the_key_it_registered`.

The history above is left as written — both mistakes are the record of how one number came to be
used for two quantities.

---

## 7. Recommendation (summary)

1. **In-JVM signer**, reusing `node-app/.../mithril/` + `Bls12381` + `crypto/Sum6Kes` + bean's σ — **not** a
   sidecar, **not** an FFM binding to the Rust `mithril-stm` crate.
2. **Crypto delta is tiny** — one blst downcall (`blst_keygen`) + promote the verify math to sign; rule-10 clean.
3. **Digests computed natively** (Option ii) on top of a **byte-exact chunk framer**; keep Option (i)
   (emit cardano-node chunk files) as an **interop/correctness harness** and a stock-signer fallback, not the
   destination.
4. **Queries served from bean's own ledger** (σ, epoch, era, tip, KES period) — this is what removes the
   cardano-node socket dependency entirely.
5. **KES key reused (ephemeral evolved copy), Mithril BLS key new + per-epoch**; no new sensitive secret.
6. **Prove it on release-preprod** (register→warm-up→sign→accept) before the mainnet flip; front-load the
   offline gates.

See [../research/mithril/bean-native-signer.md](../research/mithril/bean-native-signer.md) for the source
citations behind every claim here, and its §9 for the open questions S0 must close.
