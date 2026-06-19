---
type: Research
title: "Leios BLS vote + certificate scheme (crypto-benchmarks.rs)"
---

# Leios BLS vote + certificate scheme — the real upstream reference

Transcribed from the authoritative reference **`ouroboros-leios/crypto-benchmarks.rs/src`**
(`bls_vote.rs`, `vote.rs`, `cert.rs`, `key.rs`, `sortition.rs`, `fait_accompli.rs`) — the BLS
cryptography CIP-0164 §5 and the live testnet's certificate layer will freeze on. This supersedes
bean's earlier PIN-AT-BUILD guess (the IETF `BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_` DST,
single-sig votes, `slot ‖ eb_hash` message). The public Leios testnet launches **2026-06-23**.

## Curve + DST

- **min-sig**: signatures are **G1** (48-byte compressed), public keys are **G2** (96-byte
  compressed). `blst::min_sig`.
- **Domain separation tag: `DST = b"Leios"`** (5 bytes). One DST for everything (votes, eligibility,
  PoP, cert) — the *augmentation* distinguishes uses, not the DST.

## Signing — the election id is the augmentation

`bls_vote::sign(sk, m, DST, aug)` = `sk · hash_to_g1(aug ‖ m, DST)`. blst's `aug` is **literally
prepended to the message** before hash-to-curve, so `g1HashToGroup(aug ‖ m, "Leios")` is byte-exact.

- `gen_sigma_eid(sk, eid)` = `sign(sk, EMPTY, DST, eid)` → `sigma_eid = sk · H_{"Leios"}(eid)`.
  The **eligibility / sortition** proof.
- `gen_sig(sk, eid, m)` = `sign(sk, m, DST, eid)` → `sigma_m = sk · H_{"Leios"}(eid ‖ m)`.
  The **message** signature, where `m` = the **EB hash**.
- `gen_vote(sk, eid, m)` = `(sigma_eid, sigma_m)`.

`m` (the `eb`) is the hash of the **RB header that announces the EB** (CIP-0164), not the EB body.

## Verifying

- `verify_sig(pk, eid, m, sig)` = `e(sig, g2) == e(H_{"Leios"}(eid ‖ m), pk)` (persistent vote).
- `verify_vote(pk, eid, m, (sigma_eid, sigma_m))` = `verify_sig(pk, eid, EMPTY, sigma_eid)` **and**
  `verify_sig(pk, eid, m, sigma_m)` (non-persistent).
- Inputs MUST be subgroup-checked (bean routes through `validG1`/`validG2`).

## Vote structure (`vote.rs`)

```
Vote::Persistent    { persistent: PersistentId(2B), eid: Eid(8B), eb: EbHash(32B), sigma_m: 48B }   // 90B
Vote::Nonpersistent { pool: PoolKeyhash(28B), eid: 8B, eb: 32B, sigma_eid: 48B, sigma_m: 48B }       // 164B
```

- **Persistent** voters = the top-stake pools fixed for the epoch (Fait-Accompli), identified by a
  2-byte index; they need no eligibility proof.
- **Non-persistent** voters are chosen by **VRF sortition** on `sigma_eid` (`do_voting` /
  `voter_check` in `vote.rs`, `sortition.rs`), identified by their 28-byte pool key hash.

## Proof of possession (`make_pop`/`check_pop`)

`mu1 = sign(sk, pk.serialize()[192B], DST, "PoP")`, `mu2 = sign(sk, EMPTY, DST, EMPTY)`.
`pk.serialize()` is the **192-byte uncompressed** G2 — bean's `Bls12381` only exposes the 96-byte
compressed form, so byte-exact PoP needs a new G2 uncompressed-serialize primitive (outstanding).

## Certificate — Fait-Accompli aggregation (`gen_cert_fa`/`verify_cert_fa`)

Rogue-key defence is **not** PoP-only; each signer's contribution is scaled by a per-index scalar:

- `h = SHA256( ‖ serialize(sigma_eid_i) )` over the non-persistent eligibility sigs.
- `h_i = SHA256(h ‖ i_le32)` (`hash_index`), a per-index scalar.
- `sigma_tilde_eid = Σ_i (h_i · sigma_eid_i)` (transformed aggregate, over non-persistent voters);
  `sigma_tilde_m = Σ sigma_m` (plain aggregate, all voters).
- Verify: `sigma_tilde_eid` against `Σ_i (h_i · pk_i)` over (eid, EMPTY); `sigma_tilde_m` against
  `Σ pk` over (eid, eb). Persistent voters contribute `sigma_m` only.

## Wire CDDL (CIP-0164 Appendix B) — verbatim

```cddl
leios_vote = persistent_vote / non_persistent_vote
persistent_vote =
  [ 0, election_id, persistent_voter_id, endorser_block_hash, vote_signature : leios_bls_signature ]
non_persistent_vote =
  [ 1, election_id, pool_id, eligibility_signature : leios_bls_signature,
    endorser_block_hash, vote_signature : leios_bls_signature ]

leios_certificate =
  [ election_id
  , endorser_block_hash   : hash32
  , persistent_voters     : [* persistent_voter_id]
  , nonpersistent_voters  : {* pool_id => leios_bls_signature}
  , aggregated_vote_sig   : leios_bls_signature
  ]

endorser_block = [ transaction_references : omap<hash32, uint16> ]   ; uint16 sizes, array-wrapped

leios_bls_verification_key = bytes .size 96    ; G2 compressed
leios_bls_signature        = bytes .size 48    ; G1 compressed
leios_bls_pop              = bytes .size 96    ; mu1(48) ‖ mu2(48)
```

RB **header_body** gains `? (announced_eb: hash32, announced_eb_size: uint32)` then
`? certified_eb: bool` (after `block_body_hash`); the RB **body** gains a trailing
`? eb_certificate : leios_certificate`. `endorser_block_hash` = the announcing RB header's hash.

> NB vs the **demo wire** bean currently follows: the live prototype uses a simplified vote
> `[slot, ebHash, voterId, sig]` and a bare EB map with **fixed word32** sizes + `trustNoVerify`
> cert. The CIP above is the freeze target; the demo stays throwaway.

## Non-persistent sortition (`sortition.rs`)

A non-persistent voter is eligible iff its eligibility signature wins a Poisson lottery:

- `sig_to_rational(sigma_eid)` → `p ∈ [0,1)` = `(SHA256(sigma_eid) mod D) / D`.
  **⚠ upstream bug:** `D` is `2u128 ^ 127u128`, and Rust `^` is **XOR**, not power, so `D = 2 XOR
  127 = 125` (not `2^127`) — almost certainly a typo for `2u128.pow(127)`. bean replicates it
  (denominator **125**) so its sortition decisions match the live prototype, and flags it
  (`LeiosSortition.SIG_RATIONAL_DENOM`); re-pin to `2^127` when upstream fixes it.
- `voter_check(votes, s, p)` → seats: with `x = votes·s`, return the first `i` whose Poisson CDF
  `e^{-x} Σ xⁱ/i!` reaches `p` (capped at `i>10` and at `votes`); `0` = not selected. Ported in
  `LeiosSortition` over bean's `FixedPoint` + `NonIntegral.exp` (same math as Praos leader election).
  `s` = the pool's fraction of the **non-persistent** stake (Fait-Accompli `rho`-normalised).

## bean status

- ✅ **Vote sign/verify** pinned: `BlsVote.signLeios/verifyLeios`, `genVote`, `signEligibility`,
  `signVoteMessage`, `verifyPersistentVote`, `verifyNonpersistentVote` (`BlsLeiosVoteTest`).
  Byte-exact by construction (same blst hash-to-g1, eid as the prepended augmentation).
- ⏳ **Consumers** (`LeiosVote` wire, `LeiosVoter`, `LeiosVoteCaster`, `EbCertifier`,
  `EbCertVerifier`) still on the legacy single-sig path — migrate next (CDDL step), then delete the
  IETF `sign`/`verify`/`proofOfPossession`.
- ✅ **Fait-Accompli committee split** ported: `FaCommittee.select(distribution, n)` partitions pools
  into deterministic **persistent** voters (top stake, by the `fa_test` cutoff) + **non-persistent**
  candidates (the rest, with `rho`-normalised stake fractions) — `FaCommitteeTest`. Feeds the
  persistent cert path and `LeiosSortition` for the non-persistent path.
- ✅ **Non-persistent sortition** ported: `LeiosSortition` (see the section above).
- ⏳ **Certificate FA aggregation** (`hash_index` transform) + **non-persistent cert verification**
  (registry + per-signer sortition re-check, so `EbCertVerifier` stops rejecting
  `nonpersistent_voters`) + **PoP over 192B pubkey** outstanding (the last needs a G2
  uncompressed-serialize FFM primitive).
- Election id (`eid`, 8B) derivation + the committee-key **registry** (pool→BLS key, for the
  non-persistent verification path): see `registry.rs` (still to port).
