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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.io.ByteArrayOutputStream;

/**
 * The BLS primitives the Mithril STM concatenation scheme uses (mithril-stm {@code
 * signature_scheme/bls_multi_signature/signature.rs}), over bean's existing {@link Bls12381} (blst
 * via FFM — no new crypto module).
 *
 * <p>Mithril uses the blst <b>min-sig</b> variant: a <b>signature is a 48-byte compressed G1</b>
 * point, a <b>verification key is a 96-byte compressed G2</b> point, and the message is
 * hash-to-curve'd into <b>G1</b> with an <b>empty domain-separation tag</b> (upstream calls blst
 * {@code verify(false, msg, &[], &[], pk, false)} — the DST argument is {@code &[]}). Verification
 * is the pairing equality {@code e(H(msg), pk) == e(sig, g2_generator)}.
 */
final class MithrilBls {

  private MithrilBls() {}

  /**
   * Mithril's hash-to-curve domain-separation tag for signatures: EMPTY (upstream passes {@code
   * &[]}).
   */
  private static final byte[] EMPTY_DST = new byte[0];

  /**
   * Verify a single BLS signature ({@code sig}, 48-byte compressed G1) over {@code msg} under the
   * verification key {@code pk} (96-byte compressed G2). Returns false on a bad signature or a
   * point that is not on the curve / not in the prime-order subgroup ({@code uncompress} enforces
   * the subgroup check, matching upstream's {@code validate(true)} / {@code sig_validate(..,
   * true)}).
   */
  static boolean verify(byte[] sig, byte[] pk, byte[] msg) {
    byte[] sigPoint;
    byte[] pkPoint;
    try {
      sigPoint = Bls12381.g1Uncompress(sig); // validates on-curve + subgroup
      pkPoint = Bls12381.g2Uncompress(pk);
    } catch (RuntimeException notOnCurve) {
      return false;
    }
    byte[] hPoint = Bls12381.g1HashToGroup(msg, EMPTY_DST);
    byte[] eHpk = Bls12381.millerLoop(hPoint, pkPoint); // e(H(msg), pk)
    byte[] eSigGen = Bls12381.millerLoop(sigPoint, Bls12381.g2Generator()); // e(sig, g2_generator)
    return Bls12381.finalVerify(eHpk, eSigGen);
  }

  // ===========================================================================
  // Produce side (Mithril STM signer) — promote the verify ops to sign.
  //
  // Every op below reuses an existing Bls12381 primitive with the SAME min_sig
  // group choice (sig ∈ G1, vk ∈ G2) and the SAME empty DST + null augmentation
  // as #verify above, so a signature produced here is accepted by #verify /
  // #verifyAggregate by construction — the closed-loop the S1 tests assert.
  // Ground truth: mithril-stm signature_scheme/bls_multi_signature/{signing_key,
  // proof_of_possession}.rs, proof_system/concatenation/signer.rs.
  // ===========================================================================

  /**
   * mithril-stm's fixed proof-of-possession domain tag ({@code POP} in {@code
   * bls_multi_signature/mod.rs}, {@code b"PoP"}); the PoP golden vector confirms these exact bytes.
   */
  private static final byte[] POP = "PoP".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

  /**
   * Interpret a 32-byte big-endian blst secret key ({@code sk.to_bytes()}, as produced by {@link
   * Bls12381#blstKeygen}) as its non-negative scalar for {@link Bls12381} scalar-mul.
   */
  private static java.math.BigInteger skScalar(byte[] sk32) {
    if (sk32 == null || sk32.length != 32) {
      throw new IllegalArgumentException("mithril BLS sk must be 32 bytes");
    }
    return new java.math.BigInteger(1, sk32);
  }

  /**
   * The min_sig BLS individual signature (mithril-stm {@code BlsSigningKey::sign}): {@code sigma =
   * sk · H_G1(msg)} in G1, 48-byte compressed. Hash-to-G1 uses the SAME empty DST + null aug as
   * {@link #verify}, so {@code verify(sign(sk, msg), verificationKey(sk), msg)} holds by
   * construction.
   */
  static byte[] sign(byte[] sk32, byte[] msg) {
    return Bls12381.g1ScalarMul(Bls12381.g1HashToGroup(msg, EMPTY_DST), skScalar(sk32));
  }

  /**
   * The min_sig BLS verification key (mithril-stm {@code BlsVerificationKey::from(&sk)}): {@code vk
   * = sk · g2_generator} in G2, 96-byte compressed — exactly the key {@link #verify} consumes.
   */
  static byte[] verificationKey(byte[] sk32) {
    return Bls12381.g2ScalarMul(Bls12381.g2Generator(), skScalar(sk32));
  }

  /**
   * The proof of possession (mithril-stm {@code BlsProofOfPossession::from(&sk)}), 96 bytes: {@code
   * k1 = sk·H_G1("PoP")} (a min_sig signature of the fixed POP tag) followed by {@code k2 =
   * compress(sk · g1_generator)} — both 48-byte compressed G1 points. The registration key material
   * on the wire is {@code verificationKey(96) ‖ proofOfPossession(96)} = 192 bytes.
   */
  static byte[] proofOfPossession(byte[] sk32) {
    byte[] k1 = sign(sk32, POP); // sk · H_G1("PoP")
    byte[] k2 = Bls12381.g1ScalarMul(Bls12381.g1Generator(), skScalar(sk32)); // sk · g1_generator
    byte[] pop = new byte[96];
    System.arraycopy(k1, 0, pop, 0, 48);
    System.arraycopy(k2, 0, pop, 48, 48);
    return pop;
  }

  /**
   * The STM concatenation single-signature builder (mithril-stm {@code
   * ConcatenationProofSigner::create_single_signature}). Signs {@code msg ‖ avkRoot} — the exact
   * {@code concatenate_with_message} preimage {@link MithrilStmVerifier} rebuilds on verify ({@code
   * msgp = signed_message ‖ avk_root}) — then runs the per-index lottery over {@code i ∈ [0, m)}
   * with the SAME {@link #evaluateDenseMapping} + {@link Lottery#isWon} the verifier applies, and
   * returns the sigma with its winning indices, or empty when the lottery is lost (mithril's {@code
   * SignatureError::LotteryLost}).
   */
  static java.util.Optional<SingleSignature> createSingleSignature(
      byte[] sk32, byte[] msg, byte[] avkRoot, long m, double phiF, long stake, long totalStake) {
    byte[] msgp = concat(msg, avkRoot);
    byte[] sigma = sign(sk32, msgp);
    java.util.List<Long> won = new java.util.ArrayList<>();
    for (long i = 0; i < m; i++) {
      if (Lottery.isWon(phiF, evaluateDenseMapping(sigma, msgp, i), stake, totalStake)) {
        won.add(i);
      }
    }
    if (won.isEmpty()) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(
        new SingleSignature(sigma, won.stream().mapToLong(Long::longValue).toArray()));
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  /**
   * A produced STM single signature (mithril-stm {@code SingleSignatureForConcatenation}): the
   * 48-byte compressed BLS {@code sigma} and the sorted lottery indices it won. Both arrays are
   * defensively copied on construction; the accessors return the internal references, so callers
   * must NOT mutate them.
   */
  record SingleSignature(byte[] sigma, long[] wonIndexes) {
    SingleSignature {
      sigma = sigma.clone();
      wonIndexes = wonIndexes.clone();
    }
  }

  /**
   * The dense-mapping eval for a lottery index (upstream {@code evaluate_dense_mapping}): {@code ev
   * = Blake2b-512("map" ‖ msg ‖ index_le64 ‖ sig)}, a 64-byte value fed to {@link Lottery#isWon}.
   * {@code sig} is the 48-byte compressed signature; {@code index} is serialized little-endian u64.
   */
  static byte[] evaluateDenseMapping(byte[] sig, byte[] msg, long index) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    buf.writeBytes("map".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    buf.writeBytes(msg);
    buf.writeBytes(leU64(index));
    buf.writeBytes(sig);
    return Blake2b.hash512(buf.toByteArray());
  }

  private static byte[] leU64(long v) {
    byte[] b = new byte[8];
    for (int i = 0; i < 8; i++) {
      b[i] = (byte) (v >>> (8 * i));
    }
    return b;
  }

  /**
   * Verify a Mithril aggregate of single signatures over {@code msg} (mithril-stm {@code
   * BlsSignature::verify_aggregate} → {@code aggregate}): combine the {@code (vk, sig)} pairs with
   * rogue-key-safe scalars {@code scalar_i = Blake2b-128(Σ sig_j ‖ be64(i))} (read little-endian as
   * a 128-bit value), {@code aggr_vk = Σ scalar_i·vk_i} (G2 MSM), {@code aggr_sig = Σ
   * scalar_i·sig_i} (G1 MSM), then verify the aggregate as a single BLS signature {@code e(H(msg),
   * aggr_vk) == e(aggr_sig, g2gen)}. A single pair (n == 1) is verified directly (no scalars),
   * matching upstream. {@code vks} are 96-byte compressed G2; {@code sigs} are 48-byte compressed
   * G1.
   */
  static boolean verifyAggregate(
      byte[] msg, java.util.List<byte[]> vks, java.util.List<byte[]> sigs) {
    int n = sigs.size();
    if (n == 0 || vks.size() != n) {
      return false;
    }
    byte[] aggrSigPoint;
    byte[] aggrVkPoint;
    try {
      if (n == 1) {
        aggrSigPoint = Bls12381.g1Uncompress(sigs.get(0));
        aggrVkPoint = Bls12381.g2Uncompress(vks.get(0));
      } else {
        ByteArrayOutputStream allSigs = new ByteArrayOutputStream();
        for (byte[] sig : sigs) {
          allSigs.writeBytes(sig);
        }
        byte[] base = allSigs.toByteArray();
        java.math.BigInteger[] scalars = new java.math.BigInteger[n];
        byte[][] sigPoints = new byte[n][];
        byte[][] vkPoints = new byte[n][];
        for (int i = 0; i < n; i++) {
          ByteArrayOutputStream pre = new ByteArrayOutputStream();
          pre.writeBytes(base);
          pre.writeBytes(beU64(i)); // index.to_be_bytes() (usize = u64)
          scalars[i] = leScalar(Blake2b.hash128(pre.toByteArray())); // 128-bit, little-endian
          sigPoints[i] = Bls12381.g1Uncompress(sigs.get(i));
          vkPoints[i] = Bls12381.g2Uncompress(vks.get(i));
        }
        aggrSigPoint = Bls12381.g1MultiScalarMul(scalars, sigPoints);
        aggrVkPoint = Bls12381.g2MultiScalarMul(scalars, vkPoints);
      }
    } catch (RuntimeException notOnCurve) {
      return false;
    }
    byte[] hPoint = Bls12381.g1HashToGroup(msg, EMPTY_DST);
    return Bls12381.finalVerify(
        Bls12381.millerLoop(hPoint, aggrVkPoint),
        Bls12381.millerLoop(aggrSigPoint, Bls12381.g2Generator()));
  }

  private static byte[] beU64(long v) {
    byte[] b = new byte[8];
    for (int i = 0; i < 8; i++) {
      b[7 - i] = (byte) (v >>> (8 * i));
    }
    return b;
  }

  /** Interpret a little-endian byte blob as a non-negative integer (blst scalar byte order). */
  private static java.math.BigInteger leScalar(byte[] le) {
    byte[] be = new byte[le.length];
    for (int i = 0; i < le.length; i++) {
      be[i] = le[le.length - 1 - i];
    }
    return new java.math.BigInteger(1, be);
  }
}
