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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-33 — REFUTED, pinned against an <b>independent</b> blst oracle.
 *
 * <p>The finding said bean's {@code optBytes} collapsing an empty DST to a NULL pointer makes blst
 * substitute its ciphersuite default, diverging from a literal empty-DST hash. blst has no such
 * substitution: {@code src/hash_to_field.c} normalises the other way — {@code hash_to_field} does
 * {@code DST_len = DST!=NULL ? DST_len : 0;} and {@code expand_message_xmd} then consumes DST only
 * as {@code for (i = 0; i < DST_len; i++) p[i] = DST[i];} followed by the {@code DST_len} length
 * byte — so at length 0 the pointer is never dereferenced and the output is identical either way.
 *
 * <p><b>Why the first version of this test was worthless.</b> It asserted only that {@code
 * g1HashToGroup(msg)} equals {@code g1HashToGroup(msg, new byte[0])}. Both overloads funnel through
 * the same {@code optBytes} NULL, so the assertion held before and after any conceivable change — it
 * could not fail. The two assertions below can:
 *
 * <ul>
 *   <li><b>Golden vectors.</b> The expected points were produced by a standalone C program linked
 *       directly against {@code libblst}, calling {@code blst_hash_to_g1}/{@code blst_hash_to_g2}
 *       with an <em>explicitly non-NULL, zero-length</em> DST pointer — the case bean's Java layer
 *       cannot express. That program also confirmed the NULL and non-NULL zero-length calls agree
 *       byte-for-byte. These constants are therefore not a self-pin of bean's own output: they are
 *       what an independent caller of blst gets for a literal empty DST, which is precisely what the
 *       finding claimed bean could not produce. They are fixed by the IETF hash-to-curve suite, so
 *       any change in bean's DST plumbing — or a blst that did substitute a default — turns this
 *       red.
 *   <li><b>Ciphersuite separation.</b> If an empty DST silently became "the ciphersuite default",
 *       the empty-DST hash would equal the hash under that default tag. It equals none of the three
 *       BLS12-381 min-sig suites (POP/NUL/AUG), nor an arbitrary tag.
 * </ul>
 *
 * <p>A second, structural reason the finding cannot bite: {@code optBytes} decides only the
 * <em>pointer</em>. The length blst is handed comes from {@code len(dst)} on the Java array, so even
 * a hypothetical {@code optBytes} that returned some default buffer would still pass {@code
 * DST_len == 0} and hash identically. Substituting a default takes changing both, which is what the
 * mutation used to red-prove these assertions did.
 *
 * <p>An empty DST is a legitimate input: plutus's {@code hashToGroup} forwards {@code Just dst}
 * unconditionally (plutus 252301cbb7) and its own BLS benchmarks pass one.
 */
final class Regression_ar33_empty_dst_is_not_a_default {

  private static final byte[] MSG = "bean-ar-33".getBytes(StandardCharsets.UTF_8);

  /**
   * {@code blst_hash_to_g1("bean-ar-33", DST=<non-NULL pointer>, DST_len=0)}, compressed — from the
   * standalone C oracle described in the class javadoc.
   */
  private static final String G1_EMPTY_DST =
      "a83e255ddb6222e24b2a71276019d86f97d710c925747e53d85e0ea4d701ad12"
          + "783d15fd78bb70e6e7953631947027ff";

  /** The same call on G2 ({@code blst_hash_to_g2}), compressed. */
  private static final String G2_EMPTY_DST =
      "984010f95a7d58acfda06fd1a7b3652c9dfab93cab36dda87e6154388fbcb06b"
          + "81c2f2631dcf8ed5acfe8b1289fab9ea01b45dc1a33d1729d8e1bd8ff41fee4b"
          + "a5b5c49922f0765768928559543eea6ca06f88462f376437c5a12728005b3bc7";

  /** The BLS12-381 min-sig ciphersuite tags — a "silent default DST" would have to be one of them. */
  private static final String[] CIPHERSUITE_DSTS = {
    "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_",
    "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_NUL_",
    "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_AUG_",
  };

  private static String hashG1(byte[] dst) {
    return HexFormat.of().formatHex(Bls12381.g1HashToGroup(MSG, dst));
  }

  @Test
  void anEmptyDstHashesToTheIndependentlyComputedEmptyDstPoint() {
    HexFormat hex = HexFormat.of();
    String why = "must match the independent blst oracle for a literal empty DST";
    // Both overloads must land on the literal empty-DST point, not on any substituted default.
    assertEquals(G1_EMPTY_DST, hashG1(new byte[0]), "G1 (explicit empty DST): " + why);
    assertEquals(
        G1_EMPTY_DST, hex.formatHex(Bls12381.g1HashToGroup(MSG)), "G1 (absent DST): " + why);
    assertEquals(
        G2_EMPTY_DST,
        hex.formatHex(Bls12381.g2HashToGroup(MSG, new byte[0])),
        "G2 (explicit empty DST): " + why);
    assertEquals(
        G2_EMPTY_DST, hex.formatHex(Bls12381.g2HashToGroup(MSG)), "G2 (absent DST): " + why);
  }

  @Test
  void anEmptyDstIsNotAnyCiphersuiteDefault() {
    String empty = hashG1(new byte[0]);
    for (String dst : CIPHERSUITE_DSTS) {
      assertNotEquals(
          hashG1(dst.getBytes(StandardCharsets.US_ASCII)),
          empty,
          "an empty DST must not hash like the " + dst + " ciphersuite default");
    }
    assertNotEquals(
        hashG1("BEAN-DST".getBytes(StandardCharsets.US_ASCII)),
        empty,
        "a non-empty DST must produce a different point, or domain separation does nothing");
  }
}
