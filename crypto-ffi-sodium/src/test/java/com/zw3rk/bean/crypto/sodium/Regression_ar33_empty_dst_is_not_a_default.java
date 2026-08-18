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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-33 — REFUTED, and pinned so it is not re-filed.
 *
 * <p>The finding says bean's {@code optBytes} collapsing an empty DST to a NULL pointer makes blst
 * substitute its ciphersuite default, diverging from a literal empty-DST hash. blst has no such
 * substitution: in {@code src/hash_to_field.c}, {@code expand_message_xmd} consumes DST only through
 * {@code for (i = 0; i < DST_len; i++) p[i] = DST[i];} followed by writing {@code DST_len} as a
 * length byte — so at {@code DST_len == 0} the pointer is never dereferenced and the output is
 * identical whether it is NULL or not.
 *
 * <p>An empty DST is a legitimate input: plutus's own BLS benchmarks pass one, and its
 * {@code hashToGroup} forwards {@code Just dst} unconditionally.
 */
final class Regression_ar33_empty_dst_is_not_a_default {

  private static final byte[] MSG = "bean-ar-33".getBytes(java.nio.charset.StandardCharsets.UTF_8);

  @Test
  void anEmptyDstHashesTheSameAsAnAbsentOne() {
    // Identical because blst never reads the pointer at length 0 — not because bean special-cases it.
    assertArrayEquals(
        Bls12381.g1HashToGroup(MSG),
        Bls12381.g1HashToGroup(MSG, new byte[0]),
        "G1: an explicitly-empty DST must hash exactly as an absent one");
    assertArrayEquals(
        Bls12381.g2HashToGroup(MSG),
        Bls12381.g2HashToGroup(MSG, new byte[0]),
        "G2: an explicitly-empty DST must hash exactly as an absent one");
  }

  @Test
  void aNonEmptyDstGenuinelySeparatesTheDomain() {
    // The other direction: if the empty case were silently mapping to some default, a real DST
    // agreeing with it would be the tell. It must not.
    byte[] withDst = Bls12381.g1HashToGroup(MSG, "BEAN-DST".getBytes());
    assertFalse(
        Arrays.equals(withDst, Bls12381.g1HashToGroup(MSG, new byte[0])),
        "a non-empty DST must produce a different point, or domain separation does nothing");
  }

}
