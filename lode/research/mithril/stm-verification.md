---
type: Research
title: "Mithril STM certificate verification — spec for Tier 2"
---

# Mithril STM certificate verification — spec for Tier 2

Source-grounded spec for verifying a Mithril certificate's STM multi-signature
(ADR-0013 Tier 2). Feeds [../../plan/mithril-in-node-verification.md](../../plan/mithril-in-node-verification.md).
Grounded in current upstream `IntersectMBO/mithril` (`mithril-stm/src`,
`mithril-common/src/entities`), fetched 2026-06-15.

## Scheme: concatenation (BLS + Merkle)

`mithril-stm` is now modular over a proof system; the **deployed** scheme is
**`concatenation`** (`mithril-stm/src/proof_system/concatenation/`) — the classic
paper (IACR 2021/916, fig. 6) BLS + Merkle multi-signature. `halo2_snark` /
`ivc_halo2_snark` are future, `future_snark`-feature-gated; ignore them.

## Certificate structure (real pre-release-preview example, vendored)

`src/test/resources/mithril/real-preview-certificate.json`. Fields:

- `protocol_message.message_parts` — the signed parts (see below).
- `signed_message` — `hex(SHA-256(…))` of the parts; what the multi-sig signs.
- `aggregate_verification_key` (AVK) — hex-of-JSON
  `{"mt_commitment":{"root":[32 bytes],"nr_leaves":N,"hasher":null},"total_stake":T}`.
- `multi_signature` — hex of the serialized concatenation `StmAggrSig` (~1127 B in
  the example).
- `metadata.parameters` — `{k, m, phi_f}` (example: k=5, m=100, phi_f=0.7);
  `metadata.signers` — the registered (pk, stake) parties.
- `epoch`, `hash`, `previous_hash` — chain linkage; `genesis_signature` — present
  (non-empty) only on the chain-root (genesis) certificate.

## DONE (increment 1) — `signed_message` = `ProtocolMessage.computeHash()`

Upstream `ProtocolMessage::compute_hash` (`mithril-common/.../protocol_message.rs`):
`hex(SHA-256(Σ key.to_string() ‖ value))`, the parts iterated in
`BTreeMap<ProtocolMessagePartKey>` order = the enum's **declaration** order (NOT
alphabetical, NOT JSON-insertion order). The part keys, in that order:
`snapshot_digest, cardano_transactions_merkle_root,
cardano_blocks_transactions_merkle_root, next_aggregate_verification_key,
next_protocol_parameters, current_epoch, latest_block_number,
cardano_blocks_transactions_block_number_offset, cardano_stake_distribution_epoch,
cardano_stake_distribution_merkle_root, cardano_database_merkle_root,
next_aggregate_verification_key_snark`.

bean: `ProtocolMessage` (Java `EnumMap`, ordinal = declaration order) + `computeHash`
+ `MithrilCertificate.parse`. **Verified against the real cert**:
`computeHash(protocol_message) == signed_message` (`MithrilCertificateTest`).

The two parts that matter for Tier 2: `next_aggregate_verification_key` (this
epoch's signature authorizes the NEXT epoch's AVK — the chain link) and
`cardano_database_merkle_root` (binds the certified snapshot).

## DONE (increment 2) — the precision-critical primitives

- **Lottery** (`Lottery`, `#11a`): `is_lottery_won` ported faithfully (the exact
  `num-integer` Taylor-over-rationals backend, NOT naive f64) over bean's `Ratio`
  (+ `Ratio.fromDouble`/`negate`/`abs`). Validated against an independent trivial
  impl over 2000 seeded cases + the breaks-early test (ports mithril-stm's own
  `eligibility.rs` proptests).
- **BLS single-sig verify + eval** (`MithrilBls`, `#11b`): min-sig BLS (sig =
  48-byte G1, vkey = 96-byte G2, msg → G1, **empty DST**), pairing equality
  `e(H(msg),pk) == e(sig,g2gen)` over bean's `Bls12381`; `ev = Blake2b-512("map" ‖
  msg ‖ index_le64 ‖ sig)`. Self-contained sign/verify test (min-sig sign =
  `sk·H(msg)` via scalar-mul) + tamper negatives + ev layout/sensitivity.

## REMAINING — Merkle (#11c) + aggregate/codec (#11d) + chain (#12)

Precise spec confirmed from source (ready to port):

- **`concatenate_with_message(msg)` = `msg ‖ root`** (the BLS-signed message is the
  `signed_message` bytes followed by the AVK Merkle root — NOT root+nr_leaves).
- **Merkle leaf** = `Blake2b-256(leaf.as_bytes_for_merkle_tree())` (confirm the
  RegParty byte layout in `merkle_tree/leaf.rs` — pk96 ‖ stake_le?).
- **Batch-path verify** (`MerkleTreeBatchCommitment::verify_leaves_membership_from_batch_path`):
  indices must be sorted; leaves placed at `i + nextPow2(nr_leaves) − 1`; walk up
  with `parent(i)=(i−1)/2`, `sibling`; at each node combine `Blake2b256(left ‖
  right)` drawing the missing side from `proof.values` (even idx → value‖leaf; odd
  idx → leaf‖next-batch-leaf, or leaf‖value, or `leaf ‖ Blake2b256([0])` padding
  when the sibling is beyond `nr_nodes = nr_leaves + nextPow2 − 1`); accept iff the
  single remaining hash == root. `D = Blake2b-256` (MithrilMembershipDigest).

### Aggregate verify (paper fig. 6; `proof_system/concatenation/proof.rs`)
`StmAggrSig::verify(msg, params, avk)`: for the set of single signatures, (a)
each single sig's winning indices are eligible and `< m`; (b) each single BLS sig
verifies over `msg`; (c) each signer's `(pk, stake)` leaf is in the AVK via a
Merkle **batch** path; (d) ≥ `k` distinct winning indices across all sigs; (e) a
batched BLS pairing check over all sigs. `msg` is the `signed_message` bytes.

### Lottery eligibility (`concatenation/eligibility.rs`) — PRECISION-CRITICAL
`is_lottery_won(phi_f, ev, stake, total_stake)` where `ev` is a 512-bit value
(`[u8;64]`, the single-sig's eval at an index): win iff `p < 1 − (1−phi_f)^w`,
`p = ev / 2^512`, `w = stake/total_stake`. Upstream does **NOT** use naive f64 — it
compares via a **`num-rational` BigInt Taylor series with a bounded error term**
(`taylor_comparison`), or a 117-bit MPFR float. A Java port must replicate the
rational Taylor comparison (BigInteger rationals) to be byte-exact at the boundary;
an f64 approximation would accept/reject differently near the threshold → wrong
verify result. `phi_f == 1.0` ⇒ always won.

### AVK / Merkle commitment (`membership_commitment/merkle_tree/`)
AVK = a Merkle commitment over the sorted registered `(pk, stake)` leaves
(`root`, `nr_leaves`) + `total_stake`. The aggregate sig carries a **batch path**
proving its signers' leaves are committed. Hash = Blake2b (the `MithrilMembershipDigest`,
U32 = Blake2b-256). Need the exact leaf encoding + batch-path verify format.

### BLS multi-signature (`signature_scheme/bls_multi_signature/`)
blst over BLS12-381. Need to confirm from source: the variant (min-pk: pk in G1,
sig in G2, `hash_to_g2`) vs the reverse, the **hash-to-curve DST**, the
proof-of-possession check on registration keys, and the serialization (compressed
point lengths). All map onto bean's existing `Bls12381` (`g1/g2Uncompress`,
`g2HashToGroup`, `millerLoop`, `finalVerify`, aggregate adds) — no new crypto module.

### `ev` derivation
The single-sig eval value `ev` per index (the lottery input): confirm exactly what
is hashed (msg ‖ index ‖ sig?) and with which digest, from `single_signature.rs`.

### Multi-signature serialization
`StmAggrSig` (de)serialization layout (the hex `multi_signature`): the list of
single sigs (each: BLS sig + winning indices + signer reg info) + the Merkle batch
path. Need `codec.rs` / the `Serialize` impls for the exact byte layout.

### Certificate chain (#12; `mithril-common` certificate verifier)
Verify cert N: (1) its `multi_signature` verifies over `signed_message` against its
AVK (above); (2) its AVK equals the `next_aggregate_verification_key` part that the
PREVIOUS (already-verified) cert's message committed to — walk back via
`previous_hash`; (3) the chain root is a **genesis** cert whose `genesis_signature`
verifies its AVK against the pinned `genesis.vkey` (a BLS key; confirm the genesis
signing scheme). Then bind the certified `cardano_database_merkle_root` /
beacon to the loaded ledger snapshot.

## Implementation notes
- Crypto primitive already present: `Bls12381` (blst FFM) + Blake2b (`crypto`) +
  SHA-256 (JDK). No new native dep.
- The lottery's rational Taylor comparison is the subtle correctness risk — port it
  faithfully and test against upstream `is_lottery_won` vectors.
- Anchor every step to vendored real data + any upstream `mithril-stm` test vectors;
  a verify that falsely accepts is worse than none.
- Effort: ~2–3 weeks (the research doc's Tier-2 estimate stands).
