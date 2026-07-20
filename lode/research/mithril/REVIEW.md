---
type: Review
title: "REVIEW — bean-native Mithril signer (rule-11 second pass + OQ-1 empirical test)"
---

# REVIEW — bean-native Mithril signer (independent second pass)

- **Status:** review (2026-07-20). Rule-11 independent second pass over
  [bean-native-signer.md](bean-native-signer.md) (research) and
  [../../plan/bean-native-mithril.md](../../plan/bean-native-mithril.md) (plan).
- **Method:** every load-bearing claim re-derived from **primary** `input-output-hk/mithril`
  sources @ `e5f3c86bcdb9f6058c986071a80c41bcff6b884b` (the exact `.rs` files, read directly,
  not the first-pass summary) and from bean's own source; the ImmutableDB byte formats from the
  **local `ouroboros-consensus`** checkout (rule 3). OQ-1 exercised empirically against bean's
  storage code + a real block fixture.
- **Verdict in one line:** both ground-truth claims **CORROBORATE**; OQ-1 is **NO** as literally
  posed (bean's on-disk bytes are a different framing) but **CONDITIONAL-YES** for the question that
  actually gates S2 (can bean *reconstruct* byte-exact `.chunk/.primary/.secondary`), with the block
  bytes proven-equivalent and the residual risk isolated to the two **index files + Byron/EBB
  chunk layout**. The recommended **in-JVM** path **survives** review, with sharpened S2 scope.

---

## 1. Claim A — the CardanoDatabase digest is over per-immutable-FILE SHA-256 → **CORROBORATED**

**Claim:** the `CardanoDatabase` signed message is a Merkle root over per-immutable-**file** SHA-256
digests (`.chunk`, `.primary`, `.secondary` each hashed), ordered `(file number, .chunk<.primary<
.secondary)`, carried as message part `CardanoDatabaseMerkleRoot` — never per-block.

**Verified against primary source** (`internal/cardano-node/mithril-cardano-node-internal-database/src`):

- `digesters/cardano_immutable_digester.rs` — `compute_merkle_tree` lists every `ImmutableFile ≤
  beacon.immutable_file_number`, calls `process_immutables`, then
  `MKTree::new(entries.into_values())`. `digesters/immutable_digester.rs`
  `ComputedImmutablesDigests::compute_immutables_digests` computes, per entry,
  `hex::encode(entry.compute_raw_hash::<Sha256>())` — i.e. **`hex(SHA-256(file_bytes))`**, one leaf
  per file, no block parsing. **Corroborated.**
- **Files hashed:** all three per trio. The in-source test `can_compute_consistent_digests_for_range`
  pins the exact per-file digests for `00001.chunk`, `00001.primary`, `00001.secondary` separately —
  so the two index files' bytes are inside the signed root, not just the chunk. **Corroborated (and
  load-bearing for OQ-1).**
- **Ordering:** the leaves are the `entries` `BTreeMap<ImmutableFile, HexEncodedDigest>` values in key
  order; the test `can_list_files_to_process…` fixes that order as `00001.chunk, 00001.primary,
  00001.secondary` — (number, then `chunk<primary<secondary`). **Corroborated.**
- **Message part:** `signable_builder/cardano_database.rs`
  `CardanoDatabaseSignableBuilder::compute_protocol_message` sets
  `ProtocolMessagePartKey::CardanoDatabaseMerkleRoot = merkle_tree.compute_root().to_hex()`, and
  nothing else. **Corroborated.**

**Cross-check with bean's own verify side** (independent confirmation the tree/leaf are right):
`node-app/.../mithril/CardanoDatabaseDigests.java` builds the same tree from the fetched digests JSON —
**leaf = the ASCII bytes of the 64-char lowercase-hex digest**, ordered by parsed number then filename —
and `MithrilMmr` already **live-reproduced a real preview root** (`1c06470d…`, beacon 26582). So the
tree shape, leaf encoding, ordering and node-combine are already empirically correct on bean's side;
the produce path reuses them unchanged. One nuance the docs state correctly but is worth underlining:
**the leaf is the hex *string*, not the raw 32 digest bytes** — get that wrong on produce and the root
diverges silently.

**Residual nuance (not a refutation):** `entry.compute_raw_hash::<Sha256>()` hashes the **file
content bytes only** (streamed), not filename+content — so byte-exact *file content* is what matters
(confirmed by the append/CRC path, §3). The plan is right that this reduces to "reproduce the chunk
files' bytes (or their SHA-256s)".

---

## 2. Claim B — registration = fresh per-epoch BLS key, KES-bound over vk‖pop, forging KES reused → **CORROBORATED**

**Claim:** each epoch the signer generates a fresh BLS12-381 (min_sig) `Initializer`, KES-signs the
192-byte `vk‖pop` with the pool's **forging** KES hot key + presents the opcert; the KES key never
signs snapshots.

**Verified against primary source:**

- **Fresh per-epoch BLS key:** `mithril-common/.../cardano/key_certification.rs`
  `StmInitializerWrapper::setup` → `Initializer::new(params, stake, rng)`
  (`mithril-stm/.../participant/initializer.rs`), which calls `BlsSigningKey::generate(rng)` (32 IKM
  bytes → blst `key_gen`). **Corroborated.**
- **KES signs the 192-byte vk‖pop:** `key_certification.rs` line ~135 —
  `kes_signer.sign(stm_initializer.get_verification_key_proof_of_possession_for_concatenation()
  .to_bytes(), current_kes_period)`. The `.to_bytes()` is `vk(96 G2) ‖ pop(96)` = **192 bytes**.
  **Corroborated.**
- **PoP layout:** `signature_scheme/bls_multi_signature/proof_of_possession.rs` —
  `to_bytes()` = `k1(48) ‖ compress(k2)(48)` = 96 B, with `k1 = sk.sign(POP,&[],&[])` and
  `k2 = g1_generator·sk`. Matches the plan's `MithrilBls.proofOfPossession` sketch. **Corroborated.**
- **KES scheme = the forging KES, evolved on an ephemeral copy:**
  `crypto_helper/cardano/kes/signer_with_key.rs` `KesSignerStandard::sign` reads the KES sk + opcert
  **from the pool's files**, computes `kes_evolutions = current_kes_period − opcert.start_kes_period`,
  evolves an **in-memory** `Sum6Kes` forward that many times (`kes_sk.update()`), then
  `kes_sk.sign(message)` → `Sum6KesSig` (448 B). It is literally `kes_summed_ed25519::Sum6Kes` = bean's
  `Sum6KES Ed25519 Blake2b_256`. The evolution is on a loaded copy, never persisted — so reusing the
  forge's on-disk base key is safe exactly as the plan states. **Corroborated.**
- **KES never signs snapshots:** snapshots are signed with the BLS `sk` (`concatenation/signer.rs`
  `sigma = signing_key.sign(message‖avk_root)`); the KES signature appears only in the registration
  message. **Corroborated.**
- **Aggregator enforces it:** `KeyRegWrapper::register` verifies the KES sig over `vk_pop.to_bytes()`
  against the opcert, derives PoolID from the opcert, and requires that PoolID to carry stake — the
  non-certified path is decommissioned behind `allow_skip_signer_certification`. So on mainnet the
  opcert + KES sig are mandatory and the stake must be visible. **Corroborated** (this is what makes
  OQ-8, σ-equivalence, a real gate).

**One residual the plan already flags (OQ-3):** the exact `POP` domain-tag constant is `super::POP`
(imported into `proof_of_possession.rs`); the doc-comment says `H_G1(b"PoP" ‖ mvk)` but the code signs
`sk.sign(POP,&[],&[])` (empty aug/DST), so the literal `POP` bytes must be pinned from
`bls_multi_signature/mod.rs` before implementing. Correctly identified as open; **not** a refutation.

---

## 3. OQ-1 — can bean reproduce byte-identical cardano-node immutable files? (the empirical test)

### 3.1 Literal answer: **NO** — bean stores a different framing

bean's settled store (`storage/ImmutableDb.java` + `Segment.java`) is **not** the cardano-node
ImmutableDB layout:

| | cardano-node ImmutableDB | bean `ImmutableDb` |
|---|---|---|
| files | `NNNNN.chunk` / `.primary` / `.secondary` per chunk | `seg-NNNNNNNN.dat` + one `index` sidecar (`BEI2`) |
| chunk boundary | epoch/chunk-aligned (`chunkInfo`) | `SealPolicy` byte/slot limit — **not** epoch-aligned |
| per-block framing in the data file | **none** — raw `encodeDisk` block bytes back-to-back | `[u64 blockNo, u64 slotNo, u32 hashLen, hash, u32 headerLen, header, u32 bodyLen, body]` |
| index | `.primary` (u32be offsets) + `.secondary` (56-B entries) | custom `BEI2` binary sidecar, different fields |

So bean's on-disk bytes are **not** byte-identical, and bean stores **no** `.primary`/`.secondary` at
all. The stock-signer-against-bean's-directory idea (plan Option (i)) therefore requires **new**
emit code, not a rename.

### 3.2 The question that actually gates S2: can bean *reconstruct* the trio byte-exact? **CONDITIONAL-YES**

Every byte format was re-derived from the local `ouroboros-consensus` source, and the block-bytes link
was tested empirically:

- **`.chunk` = concatenation of `encodeDisk` block bytes, no framing.**
  `ImmutableDB/Impl.hs::appendBlockImpl` writes `bytes = CBOR.toLazyByteString (encodeDisk cfg blk)`
  straight into the chunk (`hPutAllCRC`). For CardanoBlock this is the bare HFC `cardanoBlock` arm
  `[eraIdx, eraBlock]` — the *same* bytes BlockFetch wraps in tag-24 on the wire.
  - **bean stores exactly this.** `BlockView.unwrapFetchedBlock` strips the block-fetch tag-24 to the
    bare `[eraIdx, eraBlock]` arm and that is what lands as `body`; bean's genesis-sync
    (`replay/ImmutableChunk.java`, used by `GenesisReplayMain`/`GenesisStakingReplayMain`/`DecodeBench`)
    **reads real cardano-node `%05d.chunk` files** and slices them into `[blockArm, block]` items —
    documented as "concatenating them reproduces the input exactly". bean already round-trips these
    bytes in production.
  - **Empirical check (this review):** the in-repo block fixture
    `node-app/src/test/resources/immutable/preview-alonzo-head.cbor` begins `82 05 85 …` =
    CBOR `array(2)` → `[blockArm=5 (Alonzo), block=array(5)]` — the bare on-disk/chunk item form, byte-for-byte
    what bean stores as `body` and what a cardano-node `.chunk` holds. **The block-bytes link holds.**
  - Residual: bean must reproduce the exact **chunk boundaries** (`chunkInfo`: era epoch lengths + the
    Byron→Shelley chunk-size change) so the right blocks land in the right chunk file.

- **`.secondary` = 56-B entries, fully derivable.** `ImmutableDB/Impl/Index/Secondary.hs`:
  `blockOffset(u64be) ‖ headerOffset(u16be) ‖ headerSize(u16be) ‖ checksum(CRC32 u32be) ‖
  headerHash(32) ‖ blockOrEBB(u64be)`. bean has every field: blockOffset from the concatenation,
  headerOffset/headerSize from its own block decode (`BlockView` already reads the header as a raw item,
  so it knows its offset+length inside the block), **checksum = standard IEEE CRC32** (`System.FS.CRC`
  = `Data.Digest.CRC32` = `java.util.zip.CRC32`) over the block bytes, headerHash it already has, and
  slot/EBB from the block — **provided the EBB tag is set for Byron epoch-boundary blocks**.

- **`.primary` = version byte `1` ‖ (nbSlots+1)×u32be secondary-offsets** with `backfill` for empty
  slots (`ImmutableDB/Impl/Index/Primary.hs`, `currentVersionNumber = 1`). Deterministic given the
  filled relative slots + the fixed `entrySize` (56). Needs the exact relative-slot layout, including
  the **EBB-occupies-relative-slot-0** convention.

**Net:** the block bytes are proven-equivalent (offline + fixture); the two **index files** and the
**Byron/EBB + chunkInfo** layout are the entire residual risk. This *sharpens* the plan, which slightly
over-weights `.chunk` framing: the `.chunk` is nearly free, the **index files are the hard, unproven
part**, and Byron EBBs are the single most likely place a first cut diverges.

### 3.3 Why it can't be fully settled here, and the exact experiment that settles it

There is **no real `.chunk/.primary/.secondary` trio in-repo** (the only immutable fixture is one bare
block CBOR), and I did not fetch a live snapshot (a mainnet immutable range is far too large; and no
box access). So the last mile is **NEEDS-BOX-TEST / needs-a-vendored-real-trio**. The settling
experiment (cheap, mostly offline, and it *is* the plan's S2 gate):

1. Obtain a real cardano-node ImmutableDB — the mainnet Mithril snapshot on the box, **or** vendor a
   **small real trio into `src/test/resources/mithril/`**: at least **one Byron chunk (with an EBB)**
   and **one Conway chunk**, plus the matching `CardanoDatabase` **digests-JSON** entries (bean's verify
   side already consumes that JSON, so the per-file SHA-256 truth is available *without* re-hashing).
2. For each chunk N: reconstruct `.chunk` (concatenate bean's stored `body`s in order), `.secondary`
   (56-B entries as §3.2), `.primary` (version + backfilled offsets); assert
   `SHA-256(reconstructed_x) == SHA-256(real NNNNN.x)` for x ∈ {chunk, primary, secondary} — **or**
   `== the digests-JSON digest`, which needs no real file bytes at all beyond the trio under test.
3. Feed the reconstructed per-file digests to the existing `MithrilMmr`/`CardanoDatabaseDigests` and
   assert the root == the aggregator's `cardano_database_merkle_root` for that beacon.

A vendored Byron+Conway trio makes steps 2–3 a **deterministic CI gate** (bean's "synthesize the gate
offline first" discipline) — retiring essentially all risk without the box; only a full-range mainnet
root confirmation is genuinely box-only. **Recommendation: make step 2 the S2 phase gate and vendor the
real trio; do not gate S2 on a live mainnet run.**

---

## 4. Open-question triage (OQ-1..8): blocking vs deferrable

| OQ | Topic | Verdict | Blocking for first mainnet `CardanoDatabase` signature? |
|---|---|---|---|
| **OQ-1** | immutable byte-exact reconstruction | **CONDITIONAL-YES**; block bytes proven, indices+EBB unproven | **BLOCKING** — it *is* S2; settle offline with a vendored Byron+Conway trio (§3.3) |
| **OQ-8** | bean σ == node `query stake-distribution` value-for-value | open | **BLOCKING** — aggregator rejects a wrong PoolID/stake at registration; gate on preprod differential (plan S3) |
| **OQ-3** | exact `POP` constant + `k2` compression | open, tiny | **BLOCKING but trivial** — one constant + a golden-vector round-trip in S1 |
| **OQ-4** | wire serialization byte-exactness (VkPoP hex-JSON, single-sig JSON, Sum6KesSig/opcert JSON) | open | **BLOCKING** — registration/signature are rejected if a field is off; pin from `messages/*.rs` goldens in S1/S4 |
| **OQ-6** | beacon-to-sign flow + how `immutable_file_number` is chosen | open | **BLOCKING for signing** (not for registration) — needed before S4 can emit a valid single-sig; pin from `runner.rs`/`certifier.rs` |
| **OQ-5** | era-reader marker / active `SupportedEra` | open | **PARTIALLY BLOCKING** — wrong era ⇒ wrong wire; but likely a single current value to pin, not new plumbing. Confirm the default-era-safe assumption before S4 |
| **OQ-2** | is `CardanoImmutableFilesFull` still actively signed? | open | **DEFERRABLE** — target `CardanoDatabase`; only matters if bean must also serve the legacy entity |
| **OQ-7** | DMQ vs HTTP for signature submission | open | **DEFERRABLE** — HTTP `POST /register-signatures` is live and is the S4 target; DMQ is a later phase |

Two additions the OQ list under-states:

- **OQ-1a (Byron/EBB) — call it out explicitly.** The Byron epoch-boundary-block handling (EBB tag in
  `.secondary`, EBB-in-relative-slot-0 in `.primary`, EBB block-byte equality) is the highest-risk
  corner of OQ-1 and deserves its own vendored fixture, because mainnet's immutable range starts in
  Byron and every chunk root depends on it.
- **OQ-8a (snapshot semantics).** `SIGNER_RETRIEVAL_OFFSET = −1` + Cardano mark/set/go means bean must
  serve the **"set" (stabilised) stake for the target epoch**, not its live σ. The plan names the right
  source (`StakeSnapshots`/`PoolDistributionSource`, "set" snapshot) but the differential must pin the
  **exact snapshot generation** — a mark/set/go off-by-one silently shifts every party's stake.

---

## 5. Does the recommended in-JVM path survive? — YES, with sharpened scope

1. **In-JVM (not sidecar, not a Rust `mithril-stm` FFM binding): survives.** The reasoning holds —
   bean already has blst (`Bls12381`), the ported STM verify math (`MithrilBls`/`Lottery`/
   `MithrilMerkle`/`MithrilMmr`, live-validated), the forging KES (`Sum6Kes`) and σ; a sidecar would
   only re-introduce the KES-shipping + σ-IPC problem the effort exists to remove. **No change.**
2. **Crypto delta is genuinely tiny: survives.** One new native op (`blst_keygen`) + a G1 generator,
   plus promoting verify→sign; rule-10 clean (every op is a blst call). The claimed closed-loop test
   (sign → bean's own `MithrilBls.verify`) is a real, oracle-free gate. **No change**, modulo pinning
   OQ-3's `POP` constant.
3. **Data path (Option ii, native digests): survives, with re-scoped S2.** Re-scope the phase around
   the finding that the block bytes are already equivalent and the **index files + Byron/EBB** are the
   work: build a `.secondary`/`.primary` synthesizer + a `chunkInfo` (era epoch lengths) chunk-boundary
   model that reads bean's `ImmutableDb`, and **gate it offline** on a vendored real Byron+Conway trio
   (§3.3) rather than a live mainnet run. Option (i) (emit whole chunk files) is worth keeping *only*
   as the same synthesizer's file-writing mode for an interop cross-check, not as a separate track.
4. **Queries from bean's own ledger: survives** — but OQ-8/OQ-8a (σ value-for-value, correct mark/set/go
   snapshot) is a hard pre-mainnet gate, correctly placed in S3.
5. **Prove on release-preprod before mainnet: survives** — and most of OQ-1/OQ-3/OQ-4 can be retired in
   **offline CI** first (goldens + the vendored-trio root match), leaving only the live register→sign→
   accept loop for preprod. This matches the repo's "synthesize the gate offline first" discipline.

**Bottom line:** no claim in the design was refuted; the two ground-truth answers are correct and
well-sourced. OQ-1's headline ("byte-identical files") is *false as stated* but the design never relies
on that — it relies on *reconstruction*, which this review finds feasible with the risk narrowed to the
two index files and Byron/EBB layout, settleable by an offline CI gate over a vendored real chunk trio.
Proceed with the in-JVM plan; make the S2 vendored-trio byte-exact gate the first thing built after S1.

---

## 6. Primary sources consulted (this pass)

- mithril @ `e5f3c86` (read directly): `digesters/{immutable_digester.rs,cardano_immutable_digester.rs}`,
  `signable_builder/cardano_database.rs`, `crypto_helper/cardano/{key_certification.rs,
  kes/signer_with_key.rs}`, `bls_multi_signature/proof_of_possession.rs`.
- ouroboros-consensus (local, rule 3):
  `Storage/ImmutableDB/Impl.hs` (`appendBlockImpl`),
  `Impl/Index/{Secondary.hs,Primary.hs}`, `Util/CRC.hs` / `Storage/FS/CRC.hs` (`Data.Digest.CRC32`).
- bean: `storage/{ImmutableDb,Segment}.java`, `node-app/.../replay/ImmutableChunk.java`,
  `network-protocols/.../blockfetch/BlockView.java`, `node-app/.../mithril/CardanoDatabaseDigests.java`;
  fixture `node-app/src/test/resources/immutable/preview-alonzo-head.cbor` (`82 05 85 …`).
</content>
</invoke>
