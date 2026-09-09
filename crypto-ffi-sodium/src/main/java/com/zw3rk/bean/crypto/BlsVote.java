/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.crypto;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * The <b>BLS signature scheme</b> Ouroboros Leios (CIP-0164) uses for committee votes and
 * aggregated certificates — composed <em>over</em> the blst-backed {@link Bls12381} primitives
 * (G1/G2 ops, hash-to-curve, the optimal-ate pairing). This is the rule-10-sanctioned pattern: we
 * never roll our own primitive, only orchestrate a vetted one, exactly as {@link Sum6Kes} composes
 * over Ed25519 and {@link SchnorrBip340} over BouncyCastle EC.
 *
 * <p><b>Variant — min-sig.</b> Signatures live in <b>G1</b> (48-byte compressed) and public keys in
 * <b>G2</b> (96-byte compressed); the message is hashed to G1. This keeps the certificate's
 * aggregated signature small (48 bytes) — the size that matters when many votes aggregate — at the
 * cost of a larger per-pool registered key. Verification checks the pairing equality {@code e(H(m),
 * pk) == e(sig, g2)} via {@link Bls12381#finalVerify}.
 *
 * <p>Aggregation is the homomorphism that makes Leios certificates compact: a set of signatures
 * over the <em>same</em> message aggregates by point addition in G1, and the corresponding public
 * keys by addition in G2, so a quorum verifies with a single {@link #fastAggregateVerifyLeios}
 * (rogue-key attacks are prevented by requiring a {@link #makeLeiosPop proof of possession} per
 * registered key). See {@code lode/research/leios/cip-0164.md} §5 and {@code
 * lode/decisions/0020-leios-architecture.md}.
 *
 * <p>The whole scheme is pinned byte-exact to the reference ouroboros-leios {@code
 * crypto-benchmarks.rs/src/bls_vote.rs}: DST {@code "Leios"}, the <b>election id as the
 * hash-to-curve augmentation</b> ({@code sk · H_{"Leios"}(eid ‖ m)}), a non-persistent vote as the
 * pair {@code (sigma_eid, sigma_m)}, a persistent vote as {@code sigma_m} alone. It is byte-exact
 * with the reference by construction (same blst {@code hash_to_g1}; blst's {@code aug} is a literal
 * message prefix):
 *
 * <ul>
 *   <li>votes — {@link #signLeios}/{@link #verifyLeios}, {@link #genVote}, {@link
 *       #signVoteMessage}/{@link #signEligibility};
 *   <li>certificate Fait-Accompli aggregation — {@link #genCertFa}/{@link #verifyCertFa} (the
 *       per-signer {@code hash_index} scalar transform), with {@link #fastAggregateVerifyLeios} the
 *       persistent-only ({@code *_fa_pure}) case;
 *   <li>proof of possession over the 192-byte uncompressed key — {@link #makeLeiosPop}/{@link
 *       #verifyLeiosPop}.
 * </ul>
 *
 * See {@code lode/research/leios/bls-vote.md}. (An earlier IETF single-sig placeholder was removed
 * once every consumer moved onto these methods.)
 */
public final class BlsVote {

  private BlsVote() {}

  /**
   * The <b>Leios domain-separation tag</b> used by the live protocol — {@code const DST: &[u8;5] =
   * b"Leios"} in ouroboros-leios {@code crypto-benchmarks.rs/src/bls_vote.rs} (the reference
   * CIP-0164 §5 vote/cert scheme). The whole scheme — votes, aggregation, and proof of possession —
   * signs under this single tag, distinguishing roles by the augmentation (the election id, or
   * {@code "PoP"}), not by separate DSTs.
   */
  private static final byte[] LEIOS_DST = "Leios".getBytes(StandardCharsets.US_ASCII);

  /** Empty bytestring — the message of a Leios eligibility signature ({@code sigma_eid}). */
  private static final byte[] EMPTY = new byte[0];

  /** Augmentation for the first proof-of-possession signature ({@code make_pop}). */
  private static final byte[] POP_AUG = "PoP".getBytes(StandardCharsets.US_ASCII);

  /** Compressed G2 generator (96 bytes) — the base point public keys are derived from. */
  private static final byte[] G2_GENERATOR = Bls12381.g2Generator();

  /** Order of the prime-order subgroups (scalar field). */
  private static final BigInteger R =
      new BigInteger("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001", 16);

  /** Compressed G1 signature size (bytes). */
  public static final int SIGNATURE_SIZE = 48;

  /** Compressed G2 public-key size (bytes). */
  public static final int PUBLIC_KEY_SIZE = 96;

  /**
   * Derive a non-zero scalar secret key from a seed (Blake2b-256 of the seed, reduced mod the group
   * order). A convenience for tests + deterministic devnet keys; the production key generation must
   * follow the pinned IETF KeyGen. PIN-AT-BUILD.
   */
  public static BigInteger secretKeyFromSeed(byte[] seed) {
    BigInteger sk = new BigInteger(1, Blake2b.hash256(seed)).mod(R);
    return sk.signum() == 0 ? BigInteger.ONE : sk;
  }

  /**
   * Derive a production BLS secret scalar with the IETF {@code KeyGen} operation.
   *
   * <p>This delegates directly to blst's pinned HKDF-SHA256 implementation; it does not reimplement
   * the primitive. The returned positive integer is the canonical big-endian scalar emitted by
   * {@link Bls12381#blstKeygen}. See {@code lode/research/mithril/bean-native-signer.md}.
   */
  public static BigInteger secretKeyFromIetfKeygen(byte[] ikm) {
    return new BigInteger(1, Bls12381.blstKeygen(ikm));
  }

  /** The public key (96-byte compressed G2) for a secret key: {@code pk = sk · g2}. */
  public static byte[] publicKey(BigInteger secretKey) {
    return Bls12381.g2ScalarMul(G2_GENERATOR, reduce(secretKey));
  }

  // ---- Leios vote scheme (CIP-0164 §5; ouroboros-leios crypto-benchmarks.rs/src/bls_vote.rs) ----
  //
  // A vote signs under DST "Leios" with the election id (eid) as the hash-to-curve AUGMENTATION:
  //   sign(sk, eid, m) = sk · H_{"Leios"}(eid ‖ m)
  // blst's `aug` argument is literally prepended to the message before hash-to-curve, so passing
  // (eid ‖ m) to g1HashToGroup yields the identical preimage — i.e. byte-exact with the reference's
  // `sk.sign(m, DST, eid)`. A non-persistent vote is the pair (sigma_eid, sigma_m):
  //   sigma_eid = sign(sk, eid, "")        — the eligibility/sortition proof (gen_sigma_eid)
  //   sigma_m   = sign(sk, eid, eb_hash)   — the message signature (gen_sig)
  // A persistent committee member casts sigma_m alone. eb_hash is the hash of the RB header that
  // announces the EB (CIP-0164), not the EB body. Sigs are 48-byte G1 (min-sig); keys 96-byte G2.

  /**
   * The core Leios signature {@code sigma = sk · H_{"Leios"}(aug ‖ message)} (48-byte G1) — the
   * reference {@code bls_vote::sign(m, DST, aug=eid)}. {@code aug} is the election id (or {@code
   * "PoP"}); {@code message} is the EB hash (or empty for an eligibility signature).
   */
  public static byte[] signLeios(BigInteger secretKey, byte[] aug, byte[] message) {
    byte[] h = Bls12381.g1HashToGroup(concat(aug, message), LEIOS_DST);
    return Bls12381.g1ScalarMul(h, reduce(secretKey));
  }

  /**
   * Verify a Leios signature — the pairing equality {@code e(sig, g2) == e(H_{"Leios"}(aug ‖
   * message), pk)}. The public key (G2) and signature (G1) are full-validated (encoding, on-curve,
   * prime-order subgroup, non-identity) via {@link #validG1}/{@link #validG2} before the pairing,
   * so a rogue/small-subgroup point cannot bypass it. Returns {@code false} (never throws) on
   * malformed input.
   */
  public static boolean verifyLeios(
      byte[] publicKey, byte[] aug, byte[] message, byte[] signature) {
    try {
      byte[] pk = validG2(publicKey);
      byte[] sig = validG1(signature);
      byte[] h = Bls12381.g1HashToGroup(concat(aug, message), LEIOS_DST);
      byte[] lhs = Bls12381.millerLoop(h, pk);
      byte[] rhs = Bls12381.millerLoop(sig, G2_GENERATOR);
      return Bls12381.finalVerify(lhs, rhs);
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * The eligibility / sortition signature {@code sigma_eid = sign(sk, eid, "")} (reference {@code
   * gen_sigma_eid}) — a non-persistent voter's proof it is on the committee for election {@code
   * eid}.
   */
  public static byte[] signEligibility(BigInteger secretKey, byte[] eid) {
    return signLeios(secretKey, eid, EMPTY);
  }

  /**
   * A vote's message signature {@code sigma_m = sign(sk, eid, eb_hash)} (reference {@code gen_sig})
   * — this is the whole signature of a <b>persistent</b> vote, and the second half of a
   * non-persistent one.
   */
  public static byte[] signVoteMessage(BigInteger secretKey, byte[] eid, byte[] ebHash) {
    return signLeios(secretKey, eid, ebHash);
  }

  /**
   * A full <b>non-persistent</b> vote {@code (sigma_eid, sigma_m)} (reference {@code gen_vote}).
   * Returns {@code {sigma_eid, sigma_m}}.
   */
  public static byte[][] genVote(BigInteger secretKey, byte[] eid, byte[] ebHash) {
    return new byte[][] {signEligibility(secretKey, eid), signVoteMessage(secretKey, eid, ebHash)};
  }

  /**
   * Verify a <b>persistent</b> vote: {@code sigma_m} over election {@code eid} and {@code ebHash}.
   */
  public static boolean verifyPersistentVote(
      byte[] publicKey, byte[] eid, byte[] ebHash, byte[] sigmaM) {
    return verifyLeios(publicKey, eid, ebHash, sigmaM);
  }

  /**
   * Verify a <b>non-persistent</b> vote (reference {@code verify_vote}): the eligibility signature
   * {@code sigma_eid} over {@code (eid, "")} AND the message signature {@code sigma_m} over {@code
   * (eid, ebHash)} — both must hold.
   */
  public static boolean verifyNonpersistentVote(
      byte[] publicKey, byte[] eid, byte[] ebHash, byte[] sigmaEid, byte[] sigmaM) {
    return verifyLeios(publicKey, eid, EMPTY, sigmaEid)
        && verifyLeios(publicKey, eid, ebHash, sigmaM);
  }

  // ---- Demo-wire prototype vote scheme (the LIVE Leios testnet, not the CIP) --------------------
  //
  // The deployed magic-164 prototype (intersectmbo/ouroboros-consensus@leios-prototype) signs
  // committee votes with cardano-base's `BLS12381MinSigDSIGN` under the IETF "POP" ciphersuite as
  // the
  // DST and NO augmentation — `signDSIGN minSigPoPDST point sk` with
  //   minSigPoPDST = BLS12381SignContext (Just "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_")
  // Nothing
  // (LeiosDemoTypes.hs). This is a DIFFERENT scheme from the CIP-0164 end state above (DST "Leios",
  // election-id augmentation) — the prototype is throwaway and trust-no-verify on the cert layer.
  // The vote key is NOT a registered key: the prototype DERIVES each pool's signing key from its
  // pool id (cold-key hash) — `rawDeserialiseSignKeyDSIGN(blake2b224(coldVKey)[28] <> 0x00000000)`,
  // i.e. the 32 BE bytes reduced mod the group order (Shelley/Ledger/Ledger.hs getLeiosCommittee,
  // flagged "FIXME: REMOVE THIS"). See lode/research/leios/testnet-wire.md §CONFIRMED.

  /**
   * The prototype's vote DST — the IETF min-sig POP ciphersuite (NOT the CIP {@code "Leios"} DST).
   */
  private static final byte[] DEMO_VOTE_DST =
      "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_".getBytes(StandardCharsets.US_ASCII);

  /**
   * Derive a pool's <b>demo-wire</b> BLS voting secret key from its pool id (cold-key hash),
   * matching the prototype's {@code rawDeserialiseSignKeyDSIGN(poolId ‖ 0x00…)}: the 28-byte (or
   * shorter) pool id is zero-padded on the right to 32 bytes, read as a <b>big-endian</b> integer,
   * and reduced <b>mod the group order</b> ({@code blst_scalar_from_be_bytes}). The zero scalar is
   * rejected, as in cardano-base. <b>NOTE</b> this key is derived from <em>public</em> data (the
   * pool id) — it is the prototype's deliberate demo hack ({@code FIXME: REMOVE THIS}), not a
   * secret; the CIP end state uses a real registered key.
   */
  public static BigInteger demoVoteSecretKeyFromPoolId(byte[] poolId) {
    if (poolId.length > 32) {
      throw new IllegalArgumentException("pool id must be ≤ 32 bytes, got " + poolId.length);
    }
    byte[] seed = new byte[32];
    System.arraycopy(poolId, 0, seed, 0, poolId.length); // high-order bytes; rest zero-padded
    BigInteger sk = new BigInteger(1, seed).mod(R);
    if (sk.signum() == 0) {
      throw new IllegalArgumentException("derived demo vote key is the zero scalar");
    }
    return sk;
  }

  /**
   * Sign a <b>demo-wire</b> committee vote: {@code sk · H_DST(message)} in G1 (48-byte compressed)
   * under {@link #DEMO_VOTE_DST}, no augmentation — the prototype's {@code signDSIGN minSigPoPDST}.
   * {@code message} is the signable representation of the vote's point, {@code CBOR(slot) ‖
   * CBOR_bytes(ebHash)} (built by the caller).
   */
  public static byte[] signDemoVote(BigInteger secretKey, byte[] message) {
    return signUnderDst(secretKey, message, DEMO_VOTE_DST);
  }

  /** {@code signDSIGN dst message sk} — {@code sk · H_dst(message)} in G1, 48 bytes compressed. */
  private static byte[] signUnderDst(BigInteger secretKey, byte[] message, byte[] dst) {
    byte[] h = Bls12381.g1HashToGroup(message, dst);
    return Bls12381.g1ScalarMul(h, reduce(secretKey));
  }

  /**
   * Verify a <b>demo-wire</b> committee vote — the pairing {@code e(sig, g2) == e(H_DST(message),
   * pk)} under {@link #DEMO_VOTE_DST} (the prototype's {@code verifyDSIGN minSigPoPDST}). The key
   * (G2) and signature (G1) are subgroup- + identity-validated first. Returns {@code false} (never
   * throws) on malformed input.
   */
  public static boolean verifyDemoVote(byte[] publicKey, byte[] message, byte[] signature) {
    return verifyUnderDst(publicKey, message, signature, DEMO_VOTE_DST);
  }

  /**
   * {@code verifyDSIGN dst vk message sig} — the pairing check; false (never throws) on garbage.
   */
  private static boolean verifyUnderDst(
      byte[] publicKey, byte[] message, byte[] signature, byte[] dst) {
    try {
      byte[] pk = validG2(publicKey);
      byte[] sig = validG1(signature);
      byte[] h = Bls12381.g1HashToGroup(message, dst);
      return Bls12381.finalVerify(
          Bls12381.millerLoop(h, pk), Bls12381.millerLoop(sig, G2_GENERATOR));
    } catch (RuntimeException e) {
      return false;
    }
  }

  // ---- Registered-key proof of possession (cardano-base DSIGNAggregatable) ----------------------
  //
  // Distinct from `makeLeiosPop`/`verifyLeiosPop` below, which implement the CIP-0164 reference
  // `make_pop`/`check_pop` (the 96-byte `mu1 ‖ mu2` pair under the "Leios" DST). What travels
  // on-chain in `pool_params.leios_key` — and what `mkLeiosCommittee` verifies before it will key a
  // committee seat — is cardano-base's single 48-byte compressed-G1 proof:
  //
  //   createPossessionProofDSIGN ctx sk = signDSIGN ctx (rawEncodeFixedSized vk) sk
  //   verifyPossessionProofDSIGN ctx vk pop = verifyDSIGN ctx vk (rawEncodeFixedSized vk) pop
  //
  // with `rawEncodeFixedSized vk` the 96-byte COMPRESSED G2 key. Only `ctx` — the
  // domain-separation tag — is in motion; see `PopDst` below.
  //
  //   PRE-#695  ctx = minSigPoPDST = "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"
  //             cardano-base 9c6078d9c39c542abcb5912d0d7c222b7ba8a03d,
  //             `cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:541-552`,
  //             the pin named by ouroboros-consensus 6dc84b8fe's cabal.project. THE DEFAULT.
  //   POST-#695 ctx = popDST      = "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"
  //             cardano-base PR 695 head de557081c7c53ffbeb333078e56fac99d64832d9,
  //             `.../BLS12381/Internal.hs:255-259` (popDST) and `:578-586`
  //             (createPossessionProofDSIGN / verifyPossessionProofDSIGN now hash under it).
  //             #695 IS STILL OPEN — the head may move before the release is cut.
  //
  // The *signing* DST is unchanged in bytes across #695 (`signatureDST`, Internal.hs:247-251, is
  // byte-identical to the old minSigPoPDST), so votes and certificate signatures are unaffected;
  // only PoPs break. That is why DEMO_VOTE_DST stays exactly where it is.

  /** The registered-key proof-of-possession size (bytes): one compressed G1 point. */
  public static final int POSSESSION_PROOF_SIZE = SIGNATURE_SIZE;

  /**
   * The domain-separation tag a <b>proof of possession</b> is created and verified under.
   *
   * <p>cardano-base <a href="https://github.com/IntersectMBO/cardano-base/pull/695">#695</a> is a
   * domain-separation fix, not a cosmetic one: the pre-#695 code created and verified PoPs under
   * the <em>signing</em> ciphersuite DST (the removed {@code minSigPoPDST}), where
   * draft-irtf-cfrg-bls-signature-06 §4.2.3 mandates a distinct PoP ciphersuite. Every proof made
   * under one tag fails verification under the other, in both directions — there is no overlap
   * window.
   *
   * <p><b>#695 is still OPEN.</b> Flipping the tag changes the bytes bean puts on chain, so the
   * choice is a flag whose default is <em>today's</em> behaviour ({@link #SIGNING_SUITE}). The flip
   * at the respin is a one-line configuration change: {@code -Dcardano.bean.leios.pop.dst=pop}.
   * Flipping early would make bean register proofs the <em>current</em> network rejects, and judge
   * the current network's proofs invalid — the exact failure the flag exists to avoid.
   */
  public enum PopDst {
    /**
     * Pre-#695 (and today's magic-164): the min-sig <em>signing</em> ciphersuite DST, reused for
     * PoPs. cardano-base {@code 9c6078d9…} {@code Internal.hs} {@code minSigPoPDST}. Byte-identical
     * to {@link BlsVote#DEMO_VOTE_DST}, which is why {@code possessionProof} was originally just
     * {@code signDemoVote(sk, pk)}.
     */
    SIGNING_SUITE("BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"),

    /**
     * Post-#695: the dedicated PoP ciphersuite of draft-irtf-cfrg-bls-signature-06 §4.2.3. Leios is
     * the min-sig variant (signatures in G1, keys in G2), so upstream's {@code popDST} resolves to
     * the {@code G1} spelling — cardano-base {@code de557081…} {@code Internal.hs:255-259}.
     */
    POP_SUITE("BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_");

    private final byte[] dst;

    PopDst(String tag) {
      this.dst = tag.getBytes(StandardCharsets.US_ASCII);
    }

    /** The tag's ASCII bytes, as passed to hash-to-curve. <b>Returns a copy.</b> */
    public byte[] tag() {
      return dst.clone();
    }
  }

  /**
   * The system property selecting the PoP domain-separation tag: {@code sig} (default, pre-#695) or
   * {@code pop} (post-#695). Anything else is a hard error rather than a silent fallback — a typo
   * here decides whether our registrations are accepted, and the failure is otherwise invisible
   * until a seat sits keyless on chain.
   */
  public static final String POP_DST_PROPERTY = "cardano.bean.leios.pop.dst";

  /**
   * The PoP tag the no-argument {@link #possessionProof(BigInteger)} / {@link
   * #verifyPossessionProof(byte[], byte[])} use. Read once at class initialisation from {@link
   * #POP_DST_PROPERTY}; defaults to {@link PopDst#SIGNING_SUITE}, i.e. the behaviour bean ships
   * with today.
   */
  private static final PopDst ACTIVE_POP_DST = resolvePopDst(System.getProperty(POP_DST_PROPERTY));

  /**
   * Parse the {@link #POP_DST_PROPERTY} value; {@code null}/empty selects the current default.
   *
   * <p>Public because the generation-driven resolution lives one module up ({@code
   * com.zw3rk.bean.consensus.leios.LeiosPopDst} — this module cannot see the Leios prototype
   * generation, and should not): the operator override is parsed here, the generation default is
   * chosen there.
   */
  public static PopDst resolvePopDst(String value) {
    if (value == null || value.isBlank()) {
      return PopDst.SIGNING_SUITE;
    }
    return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
      case "sig", "signing", "bls_sig" -> PopDst.SIGNING_SUITE;
      case "pop", "bls_pop" -> PopDst.POP_SUITE;
      default ->
          throw new IllegalArgumentException(
              "-D"
                  + POP_DST_PROPERTY
                  + " must be \"sig\" (pre-cardano-base#695, the default) or \"pop\""
                  + " (post-#695), but was \""
                  + value
                  + "\"");
    };
  }

  /** The PoP domain-separation tag this JVM creates and verifies proofs of possession under. */
  public static PopDst activePopDst() {
    return ACTIVE_POP_DST;
  }

  /**
   * The <b>registered-key</b> proof of possession for {@code secretKey} under the {@linkplain
   * #activePopDst() active} PoP tag: {@code sk · H_DST(pk96)} in G1, 48 bytes compressed, where
   * {@code pk96} is this key's own compressed G2 public key. This is cardano-base's {@code
   * createPossessionProofDSIGN}, i.e. the exact value a pool registers (pre-#6048 as {@code
   * pool_params.leios_key.leios_possessionproof}, post-#6048 as the tag-19 certificate's third
   * field).
   *
   * <p>NOT {@link #makeLeiosPop}, which is the 96-byte CIP-0164 {@code mu1 ‖ mu2} form.
   */
  public static byte[] possessionProof(BigInteger secretKey) {
    return possessionProof(secretKey, ACTIVE_POP_DST);
  }

  /**
   * The registered-key proof of possession for {@code secretKey} under an explicit PoP tag — the
   * seam that lets both arms of the #695 flip be tested against fixed vectors without touching
   * global state.
   */
  public static byte[] possessionProof(BigInteger secretKey, PopDst dst) {
    return signUnderDst(secretKey, publicKey(secretKey), dst.dst);
  }

  /**
   * Verify a <b>registered-key</b> proof of possession under the {@linkplain #activePopDst()
   * active} PoP tag — cardano-base's {@code verifyPossessionProofDSIGN}: the 48-byte G1 {@code
   * proof} must be a signature by {@code publicKey}'s secret over {@code publicKey}'s own 96
   * compressed bytes. Returns {@code false} (never throws) on malformed input, so one bad
   * registration cannot take a committee down — the upstream {@code mkLeiosCommittee} contract,
   * which drops such a seat to keyless.
   */
  public static boolean verifyPossessionProof(byte[] publicKey, byte[] proof) {
    return verifyPossessionProof(publicKey, proof, ACTIVE_POP_DST);
  }

  /** Verify a registered-key proof of possession under an explicit PoP tag. */
  public static boolean verifyPossessionProof(byte[] publicKey, byte[] proof, PopDst dst) {
    if (publicKey == null
        || proof == null
        || publicKey.length != PUBLIC_KEY_SIZE
        || proof.length != POSSESSION_PROOF_SIZE) {
      return false;
    }
    return verifyUnderDst(publicKey, publicKey, proof, dst.dst);
  }

  /**
   * Verify a certificate's aggregated message signature {@code Σ sigma_m} under the aggregate of
   * the signers' public keys over {@code (eid, message)} — the reference {@code
   * verify_cert_fa_pure} ({@code Σpk}, eid, m). The quorum check for the CDDL certificate's {@code
   * aggregated_vote_sig} (a plain G1 aggregate). Returns {@code false} on malformed input or an
   * empty key set.
   */
  public static boolean fastAggregateVerifyLeios(
      List<byte[]> publicKeys, byte[] eid, byte[] message, byte[] aggregateSignature) {
    if (publicKeys.isEmpty()) {
      return false;
    }
    try {
      return verifyLeios(aggregatePublicKeys(publicKeys), eid, message, aggregateSignature);
    } catch (RuntimeException e) {
      return false;
    }
  }

  // ---- Fait-Accompli certificate aggregation (reference gen_cert_fa / verify_cert_fa) -----------
  //
  // A certificate over a mixed committee carries TWO logical signatures, but only one on the wire:
  //   sigma_tilde_m   = Σ sigma_m_i           — plain G1 sum over ALL signers' message sigs
  //                                             (= the CDDL `aggregated_vote_sig`, stored).
  //   sigma_tilde_eid = Σ (h_i · sigma_eid_i) — rogue-key-hardened sum over the NON-persistent
  //                                             voters' eligibility sigs; NOT stored — the verifier
  //                                             rebuilds it from the per-pool sigma_eids in the
  // cert.
  // The per-signer scalar h_i = hashIndex(i, hashSigs(sigma_eids)) binds each contribution to the
  // exact multiset of eligibility sigs, so an attacker cannot substitute a rogue (key, sig) pair.
  // The non-persistent voters MUST be processed in the same canonical order on both sides (the
  // EbCertifier/EbCertVerifier sort by pool_id, matching the CDDL map's canonical key order).

  /**
   * {@code h = SHA256(‖ serialize(sigma_eid_i))} over the non-persistent eligibility signatures, in
   * the given order (reference {@code hash_sigs(sigma_eids, &[])}). Each signature is hashed in its
   * <b>96-byte uncompressed</b> form ({@link Bls12381#g1Serialize}), the form blst-rust's {@code
   * Signature::serialize()} produces — not the 48-byte compressed wire bytes.
   */
  public static byte[] hashSigs(List<byte[]> sigmaEids) {
    MessageDigest sha = newSha256();
    for (byte[] sig : sigmaEids) {
      sha.update(Bls12381.g1Serialize(validG1(sig)));
    }
    return sha.digest();
  }

  /**
   * The per-signer scalar {@code h_i = SHA256(h ‖ i_le4)} (reference {@code hash_index}). The index
   * is 4 bytes <b>little-endian</b> ({@code i32::to_ne_bytes} on x86_64/aarch64). The 32 SHA-256
   * bytes are blst's scalar, read <b>little-endian</b> by {@code blst_p{1,2}_mult}; we return its
   * integer value reduced {@code mod r} so {@code g{1,2}ScalarMul} (255-bit) yields {@code
   * point·h_i} (identical to blst's 256-bit mult for order-{@code r} points).
   */
  public static BigInteger hashIndexScalar(int i, byte[] h) {
    byte[] msg = new byte[h.length + 4];
    System.arraycopy(h, 0, msg, 0, h.length);
    msg[h.length] = (byte) i; // little-endian i32
    msg[h.length + 1] = (byte) (i >>> 8);
    msg[h.length + 2] = (byte) (i >>> 16);
    msg[h.length + 3] = (byte) (i >>> 24);
    byte[] out = newSha256().digest(msg);
    // blst reads the 32 bytes little-endian; reverse to big-endian for BigInteger, then reduce.
    byte[] be = new byte[out.length];
    for (int k = 0; k < out.length; k++) {
      be[k] = out[out.length - 1 - k];
    }
    return new BigInteger(1, be).mod(R);
  }

  /**
   * Build a Fait-Accompli certificate's two aggregate signatures (reference {@code gen_cert_fa}):
   * {@code {sigma_tilde_eid, sigma_tilde_m}}. {@code sigmaEids} are the non-persistent voters'
   * eligibility sigs (in canonical order); {@code sigmaMs} are <b>all</b> signers' message sigs.
   * Only {@code sigma_tilde_m} (index 1) goes on the wire; {@code sigma_tilde_eid} (index 0) is
   * returned for testing/symmetry — the verifier recomputes it. Both input lists must be non-empty.
   */
  public static byte[][] genCertFa(List<byte[]> sigmaEids, List<byte[]> sigmaMs) {
    byte[] h = hashSigs(sigmaEids);
    byte[] sigmaTildeEid = transformedSumG1(sigmaEids, h);
    byte[] sigmaTildeM = aggregateSignatures(sigmaMs);
    return new byte[][] {sigmaTildeEid, sigmaTildeM};
  }

  /**
   * Verify a Fait-Accompli certificate (reference {@code verify_cert_fa}). Both pairings must hold:
   *
   * <ol>
   *   <li><b>eligibility:</b> the recomputed {@code sigma_tilde_eid = Σ h_i·sigma_eid_i} verifies
   *       over {@code (eid, "")} under {@code pk1 = Σ h_i·pk_i} (the non-persistent voters' keys,
   *       scalar-transformed);
   *   <li><b>message:</b> {@code sigma_tilde_m} verifies over {@code (eid, eb)} under {@code Σ pk}
   *       (every signer's key, plain).
   * </ol>
   *
   * @param allPublicKeys every signer's key (persistent + non-persistent), in any order
   * @param nonPersistentKeys the non-persistent voters' keys, in the SAME canonical order as {@code
   *     nonPersistentSigmaEids}
   * @param nonPersistentSigmaEids the non-persistent voters' eligibility sigs, canonical order
   * @param eid the election id (the signatures' augmentation)
   * @param ebHash the endorser-block hash the certificate certifies
   * @param sigmaTildeM the wire {@code aggregated_vote_sig}
   * @return {@code false} (never throws) on any malformed point or empty key set
   */
  public static boolean verifyCertFa(
      List<byte[]> allPublicKeys,
      List<byte[]> nonPersistentKeys,
      List<byte[]> nonPersistentSigmaEids,
      byte[] eid,
      byte[] ebHash,
      byte[] sigmaTildeM) {
    if (allPublicKeys.isEmpty()
        || nonPersistentKeys.isEmpty()
        || nonPersistentKeys.size() != nonPersistentSigmaEids.size()) {
      return false;
    }
    try {
      byte[] h = hashSigs(nonPersistentSigmaEids);
      byte[] sigmaTildeEid = transformedSumG1(nonPersistentSigmaEids, h);
      byte[] pk1 = transformedSumG2(nonPersistentKeys, h);
      byte[] pk = aggregatePublicKeys(allPublicKeys);
      return verifyLeios(pk1, eid, EMPTY, sigmaTildeEid)
          && verifyLeios(pk, eid, ebHash, sigmaTildeM);
    } catch (RuntimeException e) {
      return false;
    }
  }

  // ---- Proof of possession (reference make_pop / check_pop) -------------------------------------

  /**
   * The Leios proof of possession {@code mu1 ‖ mu2} (96 bytes; reference {@code make_pop}): {@code
   * mu1 = sign(sk, pk.serialize()[192B], aug="PoP")} binds the key to itself, {@code mu2 = sign(sk,
   * "", aug="")} proves knowledge of {@code sk}. {@code publicKey} is the 96-byte compressed G2
   * key; it is serialized to its 192-byte uncompressed form ({@link Bls12381#g2Serialize}) as the
   * {@code mu1} message, exactly as blst-rust's {@code PublicKey::serialize()}.
   */
  public static byte[] makeLeiosPop(BigInteger secretKey, byte[] publicKey) {
    byte[] mu1 = signLeios(secretKey, POP_AUG, Bls12381.g2Serialize(publicKey));
    byte[] mu2 = signLeios(secretKey, EMPTY, EMPTY);
    return concat(mu1, mu2);
  }

  /**
   * Verify a Leios proof of possession (reference {@code check_pop}): both {@code mu1} (over the
   * 192-byte serialized key, aug {@code "PoP"}) and {@code mu2} (over empty, aug empty) must verify
   * under {@code publicKey}. Returns {@code false} (never throws) on malformed input.
   *
   * <p>The null/length guard is the same shape as {@link #verifyPossessionProof}'s. It used to read
   * {@code pop.length} outside the {@code try}, so a null proof threw {@link NullPointerException}
   * out of a method whose whole contract is "never throws" — the one sibling in this class that did.
   * Registration data reaches it from the chain (via {@code LeiosVotingKey}), where a decode that
   * yields no proof is a rejected registration, not a crashed caller.
   */
  public static boolean verifyLeiosPop(byte[] publicKey, byte[] pop) {
    if (publicKey == null
        || pop == null
        || publicKey.length != PUBLIC_KEY_SIZE
        || pop.length != 2 * SIGNATURE_SIZE) {
      return false;
    }
    try {
      byte[] mu1 = new byte[SIGNATURE_SIZE];
      byte[] mu2 = new byte[SIGNATURE_SIZE];
      System.arraycopy(pop, 0, mu1, 0, SIGNATURE_SIZE);
      System.arraycopy(pop, SIGNATURE_SIZE, mu2, 0, SIGNATURE_SIZE);
      return verifyLeios(publicKey, POP_AUG, Bls12381.g2Serialize(publicKey), mu1)
          && verifyLeios(publicKey, EMPTY, EMPTY, mu2);
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  /** {@code Σ hashIndex(i,h) · points[i]} in G1 — each point validated (subgroup) before use. */
  private static byte[] transformedSumG1(List<byte[]> points, byte[] h) {
    byte[] acc = null;
    for (int i = 0; i < points.size(); i++) {
      byte[] term = Bls12381.g1ScalarMul(validG1(points.get(i)), hashIndexScalar(i, h));
      acc = (acc == null) ? term : Bls12381.g1Add(acc, term);
    }
    return acc;
  }

  /** {@code Σ hashIndex(i,h) · points[i]} in G2 — each point validated (subgroup) before use. */
  private static byte[] transformedSumG2(List<byte[]> points, byte[] h) {
    byte[] acc = null;
    for (int i = 0; i < points.size(); i++) {
      byte[] term = Bls12381.g2ScalarMul(validG2(points.get(i)), hashIndexScalar(i, h));
      acc = (acc == null) ? term : Bls12381.g2Add(acc, term);
    }
    return acc;
  }

  private static MessageDigest newSha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e); // JDK guarantees it
    }
  }

  /** Aggregate signatures (same message) by point addition in G1. The list must be non-empty. */
  public static byte[] aggregateSignatures(List<byte[]> signatures) {
    return foldG1(signatures, "signatures");
  }

  /** Aggregate public keys by point addition in G2. The list must be non-empty. */
  public static byte[] aggregatePublicKeys(List<byte[]> publicKeys) {
    return foldG2(publicKeys, "public keys");
  }

  // ---- internals ------------------------------------------------------------

  private static BigInteger reduce(BigInteger sk) {
    BigInteger m = sk.mod(R);
    if (m.signum() == 0) {
      throw new IllegalArgumentException("secret key reduces to zero mod the group order");
    }
    return m;
  }

  /**
   * CBOR/ZCash compressed-point encoding: bit 6 (0x40) of the first byte flags the point at
   * infinity.
   */
  private static final int INFINITY_FLAG = 0x40;

  /**
   * Validate an attacker-supplied compressed G1 point and return its canonical bytes: correct
   * length, canonical encoding, on-curve, in the prime-order subgroup, and not the identity. {@link
   * Bls12381#g1Uncompress} performs the encoding/on-curve/subgroup checks (throwing otherwise); the
   * identity (which <em>is</em> in the subgroup) is rejected explicitly so a rogue identity element
   * cannot be smuggled into a pairing.
   */
  private static byte[] validG1(byte[] point) {
    if (point.length != SIGNATURE_SIZE) {
      throw new IllegalArgumentException("G1 point must be " + SIGNATURE_SIZE + " bytes");
    }
    if ((point[0] & INFINITY_FLAG) != 0) {
      throw new IllegalArgumentException("G1 point is the identity (point at infinity)");
    }
    return Bls12381.g1Uncompress(point); // on-curve + prime-order subgroup, else throws
  }

  /**
   * Validate an attacker-supplied compressed G2 point and return its canonical bytes; see {@link
   * #validG1}.
   */
  private static byte[] validG2(byte[] point) {
    if (point.length != PUBLIC_KEY_SIZE) {
      throw new IllegalArgumentException("G2 point must be " + PUBLIC_KEY_SIZE + " bytes");
    }
    if ((point[0] & INFINITY_FLAG) != 0) {
      throw new IllegalArgumentException("G2 point is the identity (point at infinity)");
    }
    return Bls12381.g2Uncompress(point); // on-curve + prime-order subgroup, else throws
  }

  // Aggregation validates every input point (subgroup + non-identity) before adding it, so an
  // off-subgroup or identity component cannot be folded into an aggregate signature / public key.
  private static byte[] foldG1(List<byte[]> points, String what) {
    if (points.isEmpty()) {
      throw new IllegalArgumentException("cannot aggregate an empty set of " + what);
    }
    byte[] acc = validG1(points.get(0));
    for (int i = 1; i < points.size(); i++) {
      acc = Bls12381.g1Add(acc, validG1(points.get(i)));
    }
    return acc;
  }

  private static byte[] foldG2(List<byte[]> points, String what) {
    if (points.isEmpty()) {
      throw new IllegalArgumentException("cannot aggregate an empty set of " + what);
    }
    byte[] acc = validG2(points.get(0));
    for (int i = 1; i < points.size(); i++) {
      acc = Bls12381.g2Add(acc, validG2(points.get(i)));
    }
    return acc;
  }
}
