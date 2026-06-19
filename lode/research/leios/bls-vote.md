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

Verbatim from `bls_vote.rs` (fetched 2026-06-19). There are **two** modes.

**Pure (persistent-only)** — `gen_cert_fa_pure`/`verify_cert_fa_pure`:
- gen: `sigma_tilde_m = aggregate(sigma_m_i)` — a plain G1 sum of the message sigs.
- verify: `verify(sigma_tilde_m, msg=eb, DST, aug=eid, pk=aggregate(pk_i))` — plain pubkey sum.
- ✅ This is **exactly** bean's current `BlsVote.aggregateSignatures` + `fastAggregateVerifyLeios`
  (= `verifyLeios(aggregatePublicKeys(keys), eid, eb, agg)`). The persistent-only cert path is
  already byte-exact — no change needed.

**FA (with non-persistent voters)** — `gen_cert_fa`/`verify_cert_fa`. Rogue-key defence for the
non-persistent eligibility sigs is a per-signer scalar transform:
- `h = SHA256( ‖ serialize(sigma_eid_i) )` over the non-persistent eligibility sigs, in order.
  ⚠ `Signature::serialize()` is the **96-byte UNCOMPRESSED** G1 point (not the 48-byte compressed
  wire form) — byte-exact `h` needs a G1 uncompressed-serialize primitive bean doesn't expose yet.
- `h_i = SHA256(h ‖ i_le4)` where `i_le4 = (i32 i).to_ne_bytes()` — **4** bytes, native-endian (LE
  on x86_64/aarch64; another portability wart, replicate as LE). Used as a **little-endian 256-bit
  scalar**: `blst_p{1,2}_mult(point, h_i, 256)`. (The `blst_scalar_from_bendian` in `hash_index` is
  **dead code** — the raw 32 bytes are the scalar.) bean reduces `h_i mod r` (curve order) so it
  fits `g{1,2}ScalarMul`'s 255-bit width; `point·(h_i mod r) ≡ point·h_i` for order-`r` points.
- `sigma_tilde_eid = Σ_i (h_i · sigma_eid_i)` (G1, non-persistent only);
  `sigma_tilde_m = Σ sigma_m_i` (G1, **all** signers — persistent + non-persistent, plain sum).
- Verify: recompute `h` + `sigma_tilde_eid` from the cert's per-pool `sigma_eid`s, then
  `verify(sigma_tilde_eid, msg=EMPTY, DST, aug=eid, pk1=Σ_i h_i·pk_i)` (non-persistent pks, G2
  transformed) **and** `verify(sigma_tilde_m, msg=eb, DST, aug=eid, pk=Σ pk)` (all pks, plain).
- **Cert storage:** only `sigma_tilde_m` is stored (= CDDL `aggregated_vote_sig`); the per-pool
  `sigma_eid`s live in `nonpersistent_voters{pool→sig}`, from which the verifier rebuilds
  `sigma_tilde_eid` — so the FA cert needs **no** second aggregate field on the wire. Each named
  non-persistent signer must also pass §sortition on its own `sigma_eid`.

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
- ✅ **Legacy IETF single-sig path removed.** `BlsVote.sign`/`verify`/`fastAggregateVerify`/
  `proofOfPossession`/`verifyProofOfPossession` (+ `SIG_DST`/`POP_DST`) are deleted; every consumer
  is on the Leios methods. `LeiosVotingKey` now derives its PoP via `makeLeiosPop` (the real 96-byte
  `mu1 ‖ mu2`, per the CDDL — was a 48-byte placeholder). `BlsVoteTest` was migrated to exercise the
  aggregation + identity/subgroup/rogue-key hardening on the Leios path (`signLeios` etc.).
- ✅ **Fait-Accompli committee split** ported: `FaCommittee.select(distribution, n)` partitions pools
  into deterministic **persistent** voters (top stake, by the `fa_test` cutoff) + **non-persistent**
  candidates (the rest, with `rho`-normalised stake fractions) — `FaCommitteeTest`. Feeds the
  persistent cert path and `LeiosSortition` for the non-persistent path.
- ✅ **Non-persistent sortition** ported: `LeiosSortition` (see the section above).
- ✅ **Certificate FA aggregation** ported byte-exact: `BlsVote.genCertFa`/`verifyCertFa` +
  `hashSigs`/`hashIndexScalar` (the per-signer `hash_index` scalar transform), over the new
  `Bls12381.g1Serialize`/`g2Serialize` (96B/192B uncompressed) FFM primitives — `BlsCertFaTest`.
  The persistent-only (pure) path was already byte-identical (`aggregateSignatures` +
  `fastAggregateVerifyLeios` = `*_fa_pure`).
- ✅ **PoP over 192B pubkey** done: `BlsVote.makeLeiosPop`/`verifyLeiosPop` (`mu1 ‖ mu2`, 96B),
  unblocked by `g2Serialize`.
- ✅ **Committee-key registry** ported: `LeiosRegistry.make(entries, voters)` (mirrors
  `registry.rs::Registry::make` — runs `FaCommittee`, stores `fa.rho` as the non-persistent stake,
  maps pool→key/stake/`persistent_voter_id`).
- ✅ **Mixed-committee cert verification** done: `EbCertVerifier.verifyFa(registry, cert, …)` — the
  CIP-0164 §5 / `cert.rs::verify_cert` path. Resolves persistent + non-persistent signer keys from
  the registry, gates each non-persistent signer on `LeiosSortition.isEligible`, recomputes
  `sigma_tilde_eid` and calls `verifyCertFa` (or `fastAggregateVerifyLeios` when persistent-only).
  The legacy `verify(committee, …)` persistent-only path is unchanged (still rejects
  non-persistent). `EbCertVerifierFaTest` covers the round trip + eid/eb/sortition/registration/
  quorum rejections. **Decision taken:** kept both — `LeiosCommittee` for the simple path,
  `LeiosRegistry`+`FaCommittee` for the full FA path; a later unification can subsume the former.
- ✅ **Mixed-committee cert production** done: `FaEbCertifier` (registry-based) admits both
  persistent and non-persistent `LeiosVote`s (each non-persistent vote gated on sortition +
  signature), and aggregates accepted votes into a `LeiosCertificate` (`sigma_tilde_m` = plain sum
  of all `sigma_m`, per-pool `sigma_eid`s carried). `FaEbCertifierTest` proves the `gen_cert` →
  `verify_cert` round trip (a self-produced cert passes `verifyFa`) + the quorum/target/equivocation/
  sortition rejections. `EbCertifier` (the persistent-only, `LeiosCommittee`-based collector) is
  unchanged.
- **Remaining** (not gating): the demo-wire casters (`LeiosVoteCaster`, `LeiosVoter`) already sign
  via the Leios methods; wiring them to a real `LeiosRegistry`/`FaEbCertifier` flow waits on the live
  testnet's frozen vote wire (the current prototype wire is throwaway). Also pending upstream: the
  `eid` (8B) derivation and the seat-based quorum weight rule (`weigh_*`) — bean uses a stake-based
  quorum proxy meanwhile.
- **Quorum** uses a stake-based proxy pending the frozen seat-weight rule (`verify_cert` itself
  doesn't enforce quorum; `weigh_persistent`/`weigh_nonpersistent` are a separate consensus calc).
- Election id (`eid`, 8B) derivation is the only remaining un-ported reference bit.
