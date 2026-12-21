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
package com.zw3rk.bean.crypto.sodium;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Objects;

/**
 * The blst-backed implementation of the Leios BLS vote scheme — {@link BlsVote.Backend}, composed
 * <em>over</em> the {@link Bls12381} primitives (G1/G2 ops, hash-to-curve, the optimal-ate
 * pairing). This is the rule-10-sanctioned pattern: we never roll our own primitive, only
 * orchestrate a vetted one, exactly as {@code Sum6Kes} composes over Ed25519.
 *
 * <p>This type is the whole of the scheme's curve arithmetic. Its pure-JVM half — sizes, the {@code
 * PopDst} tag selection, the seed/pool-id scalar derivations, the Fait-Accompli index scalar —
 * lives in {@link BlsVote} in {@code :crypto}, so the ledger and consensus modules can name the
 * scheme with no native library present. Before that split the entire class lived here under
 * package {@code com.zw3rk.bean.crypto}, split-packaging the native leaf with {@code :crypto} and
 * hiding a native-reaching type from the ADR-0008 consumer manifest (ADR-0037 ADR8-DEV-1).
 *
 * <p>Registered as a {@link java.util.ServiceLoader} provider ({@code
 * META-INF/services/com.zw3rk.bean.crypto.BlsVote$Backend}), so putting this module on the
 * classpath is enough to arm the facade; the composition root may also install it explicitly
 * ({@code NativeCrypto.installLibsodiumBls()}), which pre-empts discovery.
 *
 * <p>See {@code lode/research/leios/bls-vote.md}.
 */
public final class SodiumBlsVote implements BlsVote.Backend {

  /** Public no-arg constructor: required by {@link java.util.ServiceLoader}. */
  public SodiumBlsVote() {}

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

  /** Order of the prime-order subgroups (scalar field) — the one copy lives in {@link BlsVote}. */
  private static final BigInteger R = BlsVote.GROUP_ORDER;

  private static final int SIGNATURE_SIZE = BlsVote.SIGNATURE_SIZE;
  private static final int PUBLIC_KEY_SIZE = BlsVote.PUBLIC_KEY_SIZE;
  private static final int POSSESSION_PROOF_SIZE = BlsVote.POSSESSION_PROOF_SIZE;

  /**
   * The prototype's vote DST — the IETF min-sig POP ciphersuite (NOT the CIP {@code "Leios"} DST).
   * The deployed magic-164 prototype signs committee votes with cardano-base's {@code
   * BLS12381MinSigDSIGN} under this DST and NO augmentation; see {@code
   * lode/research/leios/testnet-wire.md §CONFIRMED}.
   */
  private static final byte[] DEMO_VOTE_DST =
      "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_".getBytes(StandardCharsets.US_ASCII);

  @Override
  public BigInteger secretKeyFromIetfKeygen(byte[] ikm) {
    return new BigInteger(1, Bls12381.blstKeygen(ikm));
  }

  @Override
  public byte[] publicKey(BigInteger secretKey) {
    return Bls12381.g2ScalarMul(G2_GENERATOR, reduce(secretKey));
  }

  @Override
  public byte[] compressG2PublicKey(byte[] uncompressed) {
    Objects.requireNonNull(uncompressed, "uncompressed");
    if (uncompressed.length != BlsVote.UNCOMPRESSED_PUBLIC_KEY_SIZE) {
      throw new IllegalArgumentException(
          "uncompressed G2 public key must be "
              + BlsVote.UNCOMPRESSED_PUBLIC_KEY_SIZE
              + " bytes, got "
              + uncompressed.length);
    }
    // g2CompressSerialized deserializes x ‖ y, checks the subgroup, and returns the
    // compressed point.
    return Bls12381.g2CompressSerialized(uncompressed.clone());
  }

  @Override
  public byte[] serializeG2PublicKey(byte[] compressed) {
    Objects.requireNonNull(compressed, "compressed");
    if (compressed.length != BlsVote.PUBLIC_KEY_SIZE) {
      throw new IllegalArgumentException(
          "compressed G2 public key must be "
              + BlsVote.PUBLIC_KEY_SIZE
              + " bytes, got "
              + compressed.length);
    }
    return Bls12381.g2Serialize(compressed.clone());
  }

  // ---- Leios vote scheme (CIP-0164 §5; ouroboros-leios crypto-benchmarks.rs/src/bls_vote.rs) ----
  //
  // A vote signs under DST "Leios" with the election id (eid) as the hash-to-curve AUGMENTATION:
  //   sign(sk, eid, m) = sk · H_{"Leios"}(eid ‖ m)
  // blst's `aug` argument is literally prepended to the message before hash-to-curve, so passing
  // (eid ‖ m) to g1HashToGroup yields the identical preimage — i.e. byte-exact with the reference's
  // `sk.sign(m, DST, eid)`.

  @Override
  public byte[] signLeios(BigInteger secretKey, byte[] aug, byte[] message) {
    Objects.requireNonNull(aug, "aug");
    Objects.requireNonNull(message, "message");
    byte[] h = Bls12381.g1HashToGroup(message, LEIOS_DST, aug);
    return Bls12381.g1ScalarMul(h, reduce(secretKey));
  }

  /**
   * The pairing equality {@code e(sig, g2) == e(H_{"Leios"}(aug ‖ message), pk)}. The public key
   * (G2) and signature (G1) are full-validated (encoding, on-curve, prime-order subgroup,
   * non-identity) via {@code Bls12381.checkedG1Affine}/{@code Bls12381.checkedG2Affine} inside the
   * fused pairing check before the pairing, so a rogue/small-subgroup point cannot bypass it.
   * Returns {@code false} (never throws) on malformed input.
   */
  @Override
  public boolean verifyLeios(byte[] publicKey, byte[] aug, byte[] message, byte[] signature) {
    if (publicKey == null || aug == null || message == null || signature == null) {
      return false;
    }
    try {
      return Bls12381.verifyPairingUnderDst(
          publicKey, message, LEIOS_DST, aug, signature, G2_GENERATOR);
    } catch (RuntimeException e) {
      return false;
    }
  }

  @Override
  public byte[] signDemoVote(BigInteger secretKey, byte[] message) {
    return signUnderDst(secretKey, message, DEMO_VOTE_DST);
  }

  @Override
  public boolean isSignaturePoint(byte[] signature) {
    return Bls12381.g1IsSubgroupPoint(signature);
  }

  @Override
  public boolean verifyDemoVote(byte[] publicKey, byte[] message, byte[] signature) {
    return verifyUnderDst(publicKey, message, signature, DEMO_VOTE_DST);
  }

  /**
   * L-VFLOOD: {@link #verifyDemoVote} split at its final exponentiation. {@code verifyUnderDst}
   * checks {@code finalVerify(ML(H(m), pk), ML(sig, g2))}, i.e. {@code FE(ML(H(m), pk)) ==
   * FE(ML(sig, g2))}; here the right side is computed once per signature and each key's left side
   * once per keyring (lazily), so comparing one signature against every key is one pairing plus
   * cheap GT equality tests. The point validation is the same {@code
   * Bls12381.checkedG1Affine}/{@code Bls12381.checkedG2Affine} (via {@code
   * Bls12381.finalExpMillerLoopValidG1}/{@code Bls12381.finalExpMillerLoopValidG2}), and a key that
   * fails it verifies nothing — as {@code verifyUnderDst} returns {@code false}.
   *
   * <p><b>INVARIANT the split depends on</b> (L-VFLOOD crypto review, 2026-09-25): {@code
   * finalExp}/{@code fp12Equal} are applied ONLY to Miller-loop outputs over points that passed
   * {@code Bls12381.checkedG1Affine}/{@code Bls12381.checkedG2Affine} (and the hash-to-G1 output),
   * NEVER to caller-supplied bytes. The equivalence with {@code finalVerify} does NOT hold for
   * arbitrary Fp12 input — {@code finalVerify(0, 0)} is false while {@code fp12Equal(finalExp(0),
   * finalExp(0))} is true — and {@code checkedG1Affine} is load-bearing on both paths: without it a
   * cofactor-malleated {@code sig + T1}, or identity points, pair like genuine ones. A {@code pk +
   * T2} key does not (the ate Miller loop is not bilinear off G2), so {@code checkedG2Affine} is
   * defence in depth here, as it is in {@code verifyUnderDst}; it becomes attacker-facing if
   * committee keys ever come from on-chain registration. Keep both guards. {@code
   * DemoVoteKeyringDifferentialTest.subgroupGuardIsLoadBearingOnBothPaths} fails when {@code
   * checkedG1Affine} is dropped; no verdict-level test can observe {@code checkedG2Affine} alone.
   */
  @Override
  public BlsVote.DemoVoteKeyring demoVoteKeyring(List<byte[]> publicKeys, byte[] message) {
    List<byte[]> keys = List.copyOf(publicKeys);
    byte[] h = Bls12381.g1HashToGroup(message, DEMO_VOTE_DST);
    byte[][] keyGt = new byte[keys.size()][];
    boolean[] keyDone = new boolean[keys.size()];
    return signature -> {
      byte[] sigGt;
      try {
        sigGt = Bls12381.finalExpMillerLoopValidG1(signature, G2_GENERATOR);
      } catch (RuntimeException notAPoint) {
        return java.util.Optional.empty(); // no key verifies an invalid signature point
      }
      return java.util.Optional.of(
          index -> {
            if (!keyDone[index]) {
              keyDone[index] = true;
              try {
                keyGt[index] = Bls12381.finalExpMillerLoopValidG2(h, keys.get(index));
              } catch (RuntimeException badKey) {
                keyGt[index] = null; // a malformed key verifies nothing
              }
            }
            // Both sides are canonical finalExp outputs, so byte equality is GT equality
            // (Bls12381.fp12Equal is kept as a public method for other callers).
            return keyGt[index] != null && java.util.Arrays.equals(sigGt, keyGt[index]);
          });
    };
  }

  /** {@code signDSIGN dst message sk} — {@code sk · H_dst(message)} in G1, 48 bytes compressed. */
  private static byte[] signUnderDst(BigInteger secretKey, byte[] message, byte[] dst) {
    byte[] h = Bls12381.g1HashToGroup(message, dst);
    return Bls12381.g1ScalarMul(h, reduce(secretKey));
  }

  /**
   * {@code verifyDSIGN dst vk message sig} — the pairing check; false (never throws) on garbage.
   */
  private static boolean verifyUnderDst(
      byte[] publicKey, byte[] message, byte[] signature, byte[] dst) {
    try {
      return Bls12381.verifyPairingUnderDst(publicKey, message, dst, signature, G2_GENERATOR);
    } catch (RuntimeException e) {
      return false;
    }
  }

  // ---- Registered-key proof of possession (cardano-base DSIGNAggregatable) ----------------------
  //
  //   createPossessionProofDSIGN ctx sk = signDSIGN ctx (rawEncodeFixedSized vk) sk
  //   verifyPossessionProofDSIGN ctx vk pop = verifyDSIGN ctx vk (rawEncodeFixedSized vk) pop
  //
  // with `rawEncodeFixedSized vk` the 96-byte COMPRESSED G2 key. Only `ctx` — the
  // domain-separation tag — is in motion; BlsVote.PopDst carries the cardano-base#695 flip.

  @Override
  public byte[] possessionProof(BigInteger secretKey, BlsVote.PopDst dst) {
    return signUnderDst(secretKey, publicKey(secretKey), dst.tag());
  }

  @Override
  public boolean verifyPossessionProof(byte[] publicKey, byte[] proof, BlsVote.PopDst dst) {
    if (publicKey == null
        || proof == null
        || publicKey.length != PUBLIC_KEY_SIZE
        || proof.length != POSSESSION_PROOF_SIZE) {
      return false;
    }
    return verifyUnderDst(publicKey, publicKey, proof, dst.tag());
  }

  // ---- W49 uncompressed keys and proofs (cardano-ledger #6290) ------------------------------
  //
  // Upstream's PoP message is the COMPRESSED key (`verKeyToCompressedByteString`), independently
  // of the wire encoding (`Internal.hs`): so creation signs the 96-byte compressed key and
  // serializes the signature uncompressed, and verification compresses both inputs (fully
  // validating: on-curve, non-infinity, subgroup) before running the unchanged compressed
  // pairing path. The key hash (`hashVerKeyDSIGN`) is over the 192 uncompressed bytes.

  @Override
  public byte[] publicKeyUncompressed(BigInteger secretKey) {
    return Bls12381.g2Serialize(publicKey(secretKey));
  }

  @Override
  public byte[] possessionProofUncompressed(BigInteger secretKey, BlsVote.PopDst dst) {
    return Bls12381.g1Serialize(signUnderDst(secretKey, publicKey(secretKey), dst.tag()));
  }

  @Override
  public byte[] canonicalBlsPublicKeyW49(byte[] key) {
    // g2UnserializeUnchecked decodes then re-serializes: the output is the point's canonical
    // encoding whatever non-canonical-but-decodable form the input used. Throws
    // IllegalArgumentException on undecodable input (wrong curve, infinity, bad encoding).
    return Bls12381.g2UnserializeUnchecked(key.clone());
  }

  @Override
  public byte[] compressedBlsPublicKeyW49(byte[] key) {
    // g2CompressUnserialized decodes (on-curve, non-infinity) AND subgroup-checks, then
    // compresses: the seat key is exactly what the vote path verifies. Throws
    // IllegalArgumentException on undecodable input.
    return Bls12381.g2CompressUnserialized(key.clone());
  }

  @Override
  public boolean verifyPossessionProofUncompressed(byte[] key, byte[] proof, BlsVote.PopDst dst) {
    if (key == null
        || proof == null
        || key.length != BlsVote.PUBLIC_KEY_SIZE_W49
        || proof.length != BlsVote.POSSESSION_PROOF_SIZE_W49) {
      return false;
    }
    try {
      byte[] compressedKey = Bls12381.g2CompressUnserialized(key);
      byte[] compressedProof = Bls12381.g1CompressUnserialized(proof);
      return verifyUnderDst(compressedKey, compressedKey, compressedProof, dst.tag());
    } catch (RuntimeException malformed) {
      return false;
    }
  }

  @Override
  public byte[] serializeG1Point(byte[] compressed) {
    Objects.requireNonNull(compressed, "compressed");
    if (compressed.length != BlsVote.SIGNATURE_SIZE) {
      throw new IllegalArgumentException(
          "G1 point must be " + BlsVote.SIGNATURE_SIZE + " bytes, got " + compressed.length);
    }
    return Bls12381.g1Serialize(compressed.clone());
  }

  @Override
  public byte[] compressG1Point(byte[] uncompressed) {
    Objects.requireNonNull(uncompressed, "uncompressed");
    if (uncompressed.length != BlsVote.UNCOMPRESSED_POSSESSION_PROOF_SIZE) {
      throw new IllegalArgumentException(
          "uncompressed G1 point must be "
              + BlsVote.UNCOMPRESSED_POSSESSION_PROOF_SIZE
              + " bytes, got "
              + uncompressed.length);
    }
    return Bls12381.g1CompressSerialized(uncompressed.clone());
  }

  @Override
  public boolean verifyUncompressedPossessionProof(
      byte[] compressedPublicKey, byte[] uncompressedProof, BlsVote.PopDst dst) {
    if (compressedPublicKey == null
        || uncompressedProof == null
        || compressedPublicKey.length != PUBLIC_KEY_SIZE
        || uncompressedProof.length != BlsVote.UNCOMPRESSED_POSSESSION_PROOF_SIZE) {
      return false;
    }
    // The message is the compressed key (cardano-base verKeyToCompressedByteString); the 96-byte
    // proof deserializes to one compressed point first — rejecting a non-point, the point at
    // infinity, and an off-subgroup point exactly where upstream's decode refuses them.
    final byte[] proof;
    try {
      proof = Bls12381.g1CompressSerialized(uncompressedProof.clone());
    } catch (IllegalArgumentException notAPoint) {
      return false;
    }
    return verifyPossessionProof(compressedPublicKey, proof, dst);
  }

  @Override
  public boolean fastAggregateVerifyLeios(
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
  //   sigma_tilde_m   = Σ sigma_m_i           — plain G1 sum over ALL signers' message sigs
  //   sigma_tilde_eid = Σ (h_i · sigma_eid_i) — rogue-key-hardened sum over the NON-persistent
  //                                             voters' eligibility sigs; rebuilt by the verifier.
  // The per-signer scalar h_i = hashIndex(i, hashSigs(sigma_eids)) binds each contribution to the
  // exact multiset of eligibility sigs, so an attacker cannot substitute a rogue (key, sig) pair.

  /**
   * {@code h = SHA256(‖ serialize(sigma_eid_i))} in the given order (reference {@code
   * hash_sigs(sigma_eids, &[])}). Each signature is hashed in its <b>96-byte uncompressed</b> form
   * ({@link Bls12381#g1Serialize}), the form blst-rust's {@code Signature::serialize()} produces —
   * not the 48-byte compressed wire bytes.
   */
  @Override
  public byte[] hashSigs(List<byte[]> sigmaEids) {
    MessageDigest sha = newSha256();
    Bls12381.hashValidatedG1Sigs(sigmaEids, sha);
    return sha.digest();
  }

  @Override
  public byte[][] genCertFa(List<byte[]> sigmaEids, List<byte[]> sigmaMs) {
    // T130: one fused pass — each non-persistent signature is uncompressed + subgroup-checked
    // once for the hash AND the sum, not once each.
    Bls12381.HashedSum eid =
        Bls12381.hashAndTransformedSumValidG1(
            sigmaEids, newSha256(), h -> scalarsFor(sigmaEids.size(), h));
    byte[] sigmaTildeM = aggregateSignatures(sigmaMs);
    // T131: refuse an identity aggregate — a certificate must never embed the point at infinity.
    if (eid.sum() == null || sigmaTildeM == null) {
      throw new IllegalStateException("genCertFa: an aggregate cancelled to the identity point");
    }
    return new byte[][] {eid.sum(), sigmaTildeM};
  }

  @Override
  public boolean verifyCertFa(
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
      // T130: one fused pass, as in genCertFa; the G2 leg reuses the same hash-derived scalars.
      Bls12381.HashedSum hashed =
          Bls12381.hashAndTransformedSumValidG1(
              nonPersistentSigmaEids, newSha256(), h -> scalarsFor(nonPersistentKeys.size(), h));
      if (hashed.sum() == null) {
        return false; // T131: the eligibility aggregate is the point at infinity
      }
      byte[] pk1 =
          transformedSumG2(nonPersistentKeys, scalarsFor(nonPersistentKeys.size(), hashed.hash()));
      byte[] pk = aggregatePublicKeys(allPublicKeys);
      // T131: a null aggregate (identity-cancelled keys) verifies nothing.
      if (pk1 == null || pk == null) {
        return false;
      }
      return verifyLeios(pk1, eid, EMPTY, hashed.sum())
          && verifyLeios(pk, eid, ebHash, sigmaTildeM);
    } catch (RuntimeException e) {
      return false;
    }
  }

  // ---- Proof of possession (reference make_pop / check_pop) -------------------------------------

  /**
   * {@code mu1 = sign(sk, pk.serialize()[192B], aug="PoP")} binds the key to itself, {@code mu2 =
   * sign(sk, "", aug="")} proves knowledge of {@code sk}. {@code publicKey} is the 96-byte
   * compressed G2 key; it is serialized to its 192-byte uncompressed form ({@link
   * Bls12381#g2Serialize}) as the {@code mu1} message, exactly as blst-rust's {@code
   * PublicKey::serialize()}.
   */
  @Override
  public byte[] makeLeiosPop(BigInteger secretKey, byte[] publicKey) {
    byte[] mu1 = signLeios(secretKey, POP_AUG, Bls12381.g2Serialize(publicKey));
    byte[] mu2 = signLeios(secretKey, EMPTY, EMPTY);
    return concat(mu1, mu2);
  }

  /**
   * Both {@code mu1} (over the 192-byte serialized key, aug {@code "PoP"}) and {@code mu2} (over
   * empty, aug empty) must verify under {@code publicKey}. Returns {@code false} (never throws) on
   * malformed input: registration data reaches it from the chain, where a decode that yields no
   * proof is a rejected registration, not a crashed caller.
   */
  @Override
  public boolean verifyLeiosPop(byte[] publicKey, byte[] pop) {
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

  @Override
  public boolean isPublicKeyPoint(byte[] publicKey) {
    return Bls12381.g2IsSubgroupPoint(publicKey);
  }

  /**
   * Validating G1 MSM routed through the single-arena {@code transformedSumValidG1} (M-1): every
   * point is uncompressed + subgroup-checked and refused at the identity in the same pass that
   * consumes it — never the unchecked Plutus {@code Bls12381.g1MultiScalarMul}, whose decode
   * skips subgroup checks and writes decoded points into the affine caches. Returns {@code null}
   * when the sum cancels to the identity (see {@link com.zw3rk.bean.crypto.BlsVote}).
   */
  @Override
  public byte[] g1MultiScalarMul(BigInteger[] scalars, byte[][] points) {
    Objects.requireNonNull(scalars, "scalars");
    Objects.requireNonNull(points, "points");
    if (scalars.length != points.length) {
      throw new IllegalArgumentException("G1 multi-scalar multiplication needs equal counts");
    }
    return transformedSumG1(java.util.Arrays.asList(points), scalars);
  }

  /** Validating G2 MSM; see {@link #g1MultiScalarMul}. */
  @Override
  public byte[] g2MultiScalarMul(BigInteger[] scalars, byte[][] points) {
    Objects.requireNonNull(scalars, "scalars");
    Objects.requireNonNull(points, "points");
    if (scalars.length != points.length) {
      throw new IllegalArgumentException("G2 multi-scalar multiplication needs equal counts");
    }
    return transformedSumG2(java.util.Arrays.asList(points), scalars);
  }

  /**
   * Aggregate signatures (same message) by point addition in G1. The list must be non-empty.
   * Returns {@code null} when the inputs cancel to the identity point (CRY33-1).
   */
  @Override
  public byte[] aggregateSignatures(List<byte[]> signatures) {
    return foldG1(signatures, "signatures");
  }

  /**
   * Aggregate public keys by point addition in G2. The list must be non-empty. Returns {@code null}
   * when the inputs cancel to the identity point (CRY33-1).
   */
  @Override
  public byte[] aggregatePublicKeys(List<byte[]> publicKeys) {
    return foldG2(publicKeys, "public keys");
  }

  // ---- internals ------------------------------------------------------------

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  /** {@code h = hashSigs} scalars, one per signer, in canonical order. */
  private static BigInteger[] scalarsFor(int count, byte[] h) {
    BigInteger[] scalars = new BigInteger[count];
    for (int i = 0; i < scalars.length; i++) {
      scalars[i] = BlsVote.hashIndexScalar(i, h);
    }
    return scalars;
  }

  /** {@code Σ scalars[i] · points[i]} in G1 — each point validated (subgroup) before use. */
  private static byte[] transformedSumG1(List<byte[]> points, BigInteger[] scalars) {
    return Bls12381.transformedSumValidG1(points, scalars);
  }

  /** {@code Σ scalars[i] · points[i]} in G2 — each point validated (subgroup) before use. */
  private static byte[] transformedSumG2(List<byte[]> points, BigInteger[] scalars) {
    return Bls12381.transformedSumValidG2(points, scalars);
  }

  private static MessageDigest newSha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e); // JDK guarantees it
    }
  }

  private static BigInteger reduce(BigInteger sk) {
    BigInteger m = sk.mod(R);
    if (m.signum() == 0) {
      throw new IllegalArgumentException("secret key reduces to zero mod the group order");
    }
    return m;
  }

  // Aggregation validates every input point (subgroup + non-identity) before adding it, so an
  // off-subgroup or identity component cannot be folded into an aggregate signature / public key.
  // CRY33-1: valid non-identity inputs can still cancel to the identity point; upstream
  // cardano-crypto-class answers Nothing then (blsAggregate), so report it as null rather than
  // returning the compressed infinity — a certificate must never embed the point at infinity.
  private static byte[] foldG1(List<byte[]> points, String what) {
    if (points.isEmpty()) {
      throw new IllegalArgumentException("cannot aggregate an empty set of " + what);
    }
    return Bls12381.foldValidG1(points);
  }

  private static byte[] foldG2(List<byte[]> points, String what) {
    if (points.isEmpty()) {
      throw new IllegalArgumentException("cannot aggregate an empty set of " + what);
    }
    return Bls12381.foldValidG2(points);
  }
}
