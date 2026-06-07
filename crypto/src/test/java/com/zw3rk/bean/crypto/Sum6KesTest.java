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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Sum6KES sign/verify across all 64 evolving periods, plus the MMM structure invariants. */
final class Sum6KesTest {

  private static byte[] seed(int b) {
    byte[] s = new byte[Sum6Kes.SEED_SIZE];
    for (int i = 0; i < s.length; i++) {
      s[i] = (byte) (b + i);
    }
    return s;
  }

  @Test
  void hasTheStandardCryptoSizes() {
    assertEquals(64, Sum6Kes.PERIODS);
    assertEquals(448, Sum6Kes.SIGNATURE_SIZE);
    assertEquals(32, Sum6Kes.VERIFICATION_KEY_SIZE);
  }

  @Test
  void signsVerifiesAndEvolvesEveryPeriod() {
    byte[] message = "the quick brown fox".getBytes();
    Sum6Kes.SignKey key = Sum6Kes.genKey(seed(7));
    byte[] verKey = Sum6Kes.verificationKey(key);
    assertEquals(Sum6Kes.VERIFICATION_KEY_SIZE, verKey.length);

    for (int period = 0; period < Sum6Kes.PERIODS; period++) {
      byte[] signature = Sum6Kes.sign(key, period, message);
      assertEquals(Sum6Kes.SIGNATURE_SIZE, signature.length, "signature size at period " + period);
      assertTrue(
          Sum6Kes.verify(verKey, period, message, signature), "verifies at period " + period);

      // Negatives: a tampered signature, the wrong message, and the wrong period.
      byte[] tampered = signature.clone();
      tampered[0] ^= 0x01;
      assertFalse(
          Sum6Kes.verify(verKey, period, message, tampered), "tampered rejected at " + period);
      assertFalse(
          Sum6Kes.verify(verKey, period, "other".getBytes(), signature),
          "wrong msg rejected at " + period);
      int otherPeriod = period == 0 ? 1 : 0;
      assertFalse(
          Sum6Kes.verify(verKey, otherPeriod, message, signature),
          "wrong period rejected at " + period);

      if (period + 1 < Sum6Kes.PERIODS) {
        key = Sum6Kes.update(key, period);
        assertNotNull(key, "evolves to period " + (period + 1));
      } else {
        assertNull(Sum6Kes.update(key, period), "exhausted after the final period");
      }
    }
  }

  @Test
  void verificationKeyIsDeterministicAndSeedDependent() {
    assertArrayEquals(
        Sum6Kes.verificationKey(Sum6Kes.genKey(seed(1))),
        Sum6Kes.verificationKey(Sum6Kes.genKey(seed(1))),
        "same seed yields the same verification key");
    assertFalse(
        java.util.Arrays.equals(
            Sum6Kes.verificationKey(Sum6Kes.genKey(seed(1))),
            Sum6Kes.verificationKey(Sum6Kes.genKey(seed(2)))),
        "different seeds yield different verification keys");
  }

  @Test
  void rejectsAWrongSizedSeed() {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> Sum6Kes.genKey(new byte[16]));
  }
}
