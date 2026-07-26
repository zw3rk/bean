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
package com.zw3rk.bean.diagnostics.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilBlsVerifier} — the min-sig BLS verify + the lottery eval. Verification is exercised
 * self-containedly: a min-sig BLS signature is {@code sig = sk·H(msg)} in G1 with {@code pk =
 * sk·g2_generator} in G2, all computable with {@link Bls12381} scalar-mul + hash-to-curve, so we
 * sign and verify a real BLS12-381 signature without an external fixture. (The empty-DST detail is
 * fixed from upstream source; that it matches the Mithril aggregator is proven later by the
 * end-to-end real-certificate verify.)
 */
final class MithrilBlsVerifierTest {

  private static final byte[] EMPTY_DST = new byte[0];

  private record KeyPair(byte[] pk96, BigInteger sk) {}

  private static KeyPair keyPair(long skValue) {
    BigInteger sk = BigInteger.valueOf(skValue);
    byte[] pkPoint = Bls12381.g2ScalarMul(Bls12381.g2Generator(), sk);
    return new KeyPair(Bls12381.g2Compress(pkPoint), sk);
  }

  /** Min-sig sign: sigma = sk · H(msg) in G1 → 48-byte compressed. */
  private static byte[] sign(BigInteger sk, byte[] msg) {
    byte[] hPoint = Bls12381.g1HashToGroup(msg, EMPTY_DST);
    return Bls12381.g1Compress(Bls12381.g1ScalarMul(hPoint, sk));
  }

  @Test
  void verifiesAGenuineSignature() {
    KeyPair kp = keyPair(0x1234_5678_9abcL);
    byte[] msg = "mithril stm message".getBytes(StandardCharsets.UTF_8);
    byte[] sig = sign(kp.sk(), msg);
    assertTrue(MithrilBlsVerifier.verify(sig, kp.pk96(), msg), "genuine signature must verify");
  }

  @Test
  void rejectsWrongMessage() {
    KeyPair kp = keyPair(0x1234_5678_9abcL);
    byte[] sig = sign(kp.sk(), "message A".getBytes(StandardCharsets.UTF_8));
    assertFalse(
        MithrilBlsVerifier.verify(
            sig, kp.pk96(), "message B".getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void rejectsWrongKey() {
    byte[] msg = "shared message".getBytes(StandardCharsets.UTF_8);
    byte[] sig = sign(keyPair(111).sk(), msg);
    assertFalse(
        MithrilBlsVerifier.verify(sig, keyPair(222).pk96(), msg),
        "signature under a different key");
  }

  @Test
  void rejectsTamperedSignature() {
    KeyPair kp = keyPair(0x99L);
    byte[] msg = "tamper me".getBytes(StandardCharsets.UTF_8);
    byte[] sig = sign(kp.sk(), msg);
    byte[] bad = sig.clone();
    bad[20] ^= 0x01;
    assertFalse(
        MithrilBlsVerifier.verify(bad, kp.pk96(), msg), "a tampered signature must not verify");
  }

  @Test
  void verifiesAggregateOfManySignatures() {
    byte[] msg = "aggregate-message".getBytes(StandardCharsets.UTF_8);
    List<byte[]> vks = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      KeyPair kp = keyPair(1000 + i);
      vks.add(kp.pk96());
      sigs.add(sign(kp.sk(), msg));
    }
    assertTrue(
        MithrilBlsVerifier.verifyAggregate(msg, vks, sigs),
        "an aggregate of genuine sigs verifies");
  }

  @Test
  void aggregateRejectsAMemberSignedByTheWrongKey() {
    byte[] msg = "aggregate-message".getBytes(StandardCharsets.UTF_8);
    List<byte[]> vks = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      KeyPair kp = keyPair(2000 + i);
      vks.add(kp.pk96());
      sigs.add(sign(kp.sk(), msg));
    }
    // Replace one signature with one made by a key NOT in vks → the aggregate must not verify.
    sigs.set(2, sign(keyPair(999_999).sk(), msg));
    assertFalse(MithrilBlsVerifier.verifyAggregate(msg, vks, sigs));
  }

  @Test
  void verifiesSinglePairAggregate() {
    byte[] msg = "single-aggregate".getBytes(StandardCharsets.UTF_8);
    KeyPair kp = keyPair(42);
    assertTrue(
        MithrilBlsVerifier.verifyAggregate(msg, List.of(kp.pk96()), List.of(sign(kp.sk(), msg))),
        "a one-member aggregate is the plain single verify");
  }

  @Test
  void evaluateDenseMappingLayoutAndSensitivity() {
    KeyPair kp = keyPair(7);
    byte[] msg = "ev message".getBytes(StandardCharsets.UTF_8);
    byte[] sig = sign(kp.sk(), msg);

    byte[] ev = MithrilBlsVerifier.evaluateDenseMapping(sig, msg, 5L);
    assertEquals(64, ev.length, "ev is a 64-byte (512-bit) value");

    // Independent reconstruction of the documented layout: Blake2b-512("map" ‖ msg ‖ le64(5) ‖
    // sig).
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    b.writeBytes(new byte[] {'m', 'a', 'p'});
    b.writeBytes(msg);
    b.writeBytes(new byte[] {5, 0, 0, 0, 0, 0, 0, 0}); // u64 little-endian
    b.writeBytes(sig);
    assertArrayEquals(
        Blake2b.hash512(b.toByteArray()), ev, "ev layout = map ‖ msg ‖ le64(index) ‖ sig");

    assertFalse(
        Arrays.equals(ev, MithrilBlsVerifier.evaluateDenseMapping(sig, msg, 6L)),
        "a different index must give a different ev");
  }
}
