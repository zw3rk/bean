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
