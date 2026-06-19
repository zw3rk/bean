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

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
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
 * keys by addition in G2, so a quorum verifies with a single {@link #fastAggregateVerify}
 * (rogue-key attacks are prevented by requiring a {@link #proofOfPossession} per registered key).
 * See {@code lode/research/leios/cip-0164.md} §5 and {@code
 * lode/decisions/0020-leios-architecture.md}.
 *
 * <p><b>Two schemes live here during the migration.</b> The <b>real Leios vote scheme</b> ({@link
 * #signLeios}/{@link #verifyLeios}, {@link #genVote}, {@link #signVoteMessage}/{@link
 * #signEligibility}) is pinned to the reference ouroboros-leios {@code
 * crypto-benchmarks.rs/src/bls_vote.rs}: DST {@code "Leios"}, the <b>election id as the
 * hash-to-curve augmentation</b> ({@code sk · H_{"Leios"}(eid ‖ m)}), a non-persistent vote as the
 * pair {@code (sigma_eid, sigma_m)}, a persistent vote as {@code sigma_m} alone. It is byte-exact
 * with the reference by construction (same blst {@code hash_to_g1}; blst's {@code aug} is a literal
 * message prefix). The legacy single-sig {@link #sign}/{@link #verify}/{@link #proofOfPossession}
 * (the IETF {@code BLS_SIG_..._POP_} DST) was bean's earlier PIN-AT-BUILD guess; it remains only
 * until the vote/cert consumers migrate onto the Leios methods, then it is removed. Still
 * outstanding for full parity: the certificate's Fait-Accompli aggregation (per-signer {@code
 * hash_index} scalar transform) and the proof-of-possession over the 192-byte uncompressed public
 * key (needs a G2 uncompressed-serialize primitive). See {@code lode/research/leios/bls-vote.md}.
 */
public final class BlsVote {

  private BlsVote() {}

  /** Domain-separation tag for vote signatures (sigs in G1). PIN-AT-BUILD. */
  private static final byte[] SIG_DST =
      "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_".getBytes(StandardCharsets.US_ASCII);

  /** Domain-separation tag for proofs of possession. PIN-AT-BUILD. */
  private static final byte[] POP_DST =
      "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_".getBytes(StandardCharsets.US_ASCII);

  /**
   * The <b>real Leios domain-separation tag</b> used by the live protocol — {@code const DST:
   * &[u8;5] = b"Leios"} in ouroboros-leios {@code crypto-benchmarks.rs/src/bls_vote.rs} (the
   * reference CIP-0164 §5 vote/cert scheme). This supersedes the IETF {@link #SIG_DST}/{@link
   * #POP_DST} above (bean's earlier PIN-AT-BUILD guess), which remain only for the legacy
   * single-sig path ({@link #sign}/{@link #verify}) until the vote consumers migrate onto the
   * methods below.
   */
  private static final byte[] LEIOS_DST = "Leios".getBytes(StandardCharsets.US_ASCII);

  /** Empty bytestring — the message of a Leios eligibility signature ({@code sigma_eid}). */
  private static final byte[] EMPTY = new byte[0];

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

  /** The public key (96-byte compressed G2) for a secret key: {@code pk = sk · g2}. */
  public static byte[] publicKey(BigInteger secretKey) {
    return Bls12381.g2ScalarMul(G2_GENERATOR, reduce(secretKey));
  }

  /** Sign a message: {@code sig = sk · H(message)} in G1 (48-byte compressed). */
  public static byte[] sign(BigInteger secretKey, byte[] message) {
    byte[] h = Bls12381.g1HashToGroup(message, SIG_DST);
    return Bls12381.g1ScalarMul(h, reduce(secretKey));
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

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  /**
   * Verify a single signature against a public key and message: the pairing equality {@code
   * e(H(message), pk) == e(sig, g2)}. Returns {@code false} (never throws) on a malformed key or
   * signature, so adversarial wire input is rejected, not crashed.
   *
   * <p><b>The public key (G2) and signature (G1) are full-validated</b> before the pairing —
   * correct encoding, on-curve, in the prime-order subgroup, and not the identity ({@link
   * #validG1}/{@link #validG2}). The pairing alone would accept a small-subgroup / rogue point
   * (e.g. an identity key "verifies" an identity signature for any message), so skipping these
   * checks is a verification bypass; doing them here closes it.
   */
  public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
    try {
      byte[] pk = validG2(publicKey);
      byte[] sig = validG1(signature);
      byte[] h = Bls12381.g1HashToGroup(message, SIG_DST);
      byte[] lhs = Bls12381.millerLoop(h, pk);
      byte[] rhs = Bls12381.millerLoop(sig, G2_GENERATOR);
      return Bls12381.finalVerify(lhs, rhs);
    } catch (RuntimeException e) {
      return false;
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

  /**
   * Verify an aggregated signature over a <em>single</em> message under the aggregate of the given
   * public keys: {@code e(H(message), Σpk) == e(Σsig, g2)}. This is the committee-quorum check
   * Leios runs over a certificate's signers. Safe against rogue-key attacks only when every key
   * carried a verified {@link #proofOfPossession}. Returns {@code false} on malformed input or an
   * empty key set.
   */
  public static boolean fastAggregateVerify(
      List<byte[]> publicKeys, byte[] message, byte[] aggregateSignature) {
    if (publicKeys.isEmpty()) {
      return false;
    }
    try {
      return verify(aggregatePublicKeys(publicKeys), message, aggregateSignature);
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * Produce a proof of possession of {@code secretKey}: a signature over its own public key under a
   * distinct domain tag. Defends aggregate verification against rogue-key attacks.
   */
  public static byte[] proofOfPossession(BigInteger secretKey, byte[] publicKey) {
    byte[] h = Bls12381.g1HashToGroup(publicKey, POP_DST);
    return Bls12381.g1ScalarMul(h, reduce(secretKey));
  }

  /**
   * Verify a proof of possession for a public key. Returns {@code false} on malformed input. The
   * public key (G2) and proof (G1) are full-validated (subgroup + non-identity) before the pairing
   * — the PoP is itself the rogue-key defence, so it must not accept a rogue/small-subgroup point.
   */
  public static boolean verifyProofOfPossession(byte[] publicKey, byte[] proof) {
    try {
      byte[] pk = validG2(publicKey);
      byte[] pop = validG1(proof);
      byte[] h = Bls12381.g1HashToGroup(publicKey, POP_DST);
      byte[] lhs = Bls12381.millerLoop(h, pk);
      byte[] rhs = Bls12381.millerLoop(pop, G2_GENERATOR);
      return Bls12381.finalVerify(lhs, rhs);
    } catch (RuntimeException e) {
      return false;
    }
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
