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
  void hc77SignRefusesAPeriodOutsideTheKeysRange() {
    // HC77: the Ed25519 leaf never read the period, so sign(64) returned a signature that no
    // verifier accepts instead of failing loudly.
    Sum6Kes.SignKey key = Sum6Kes.genKey(seed(9));
    byte[] msg = {1, 2, 3};
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> Sum6Kes.sign(key, Sum6Kes.PERIODS, msg));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> Sum6Kes.sign(key, -1, msg));
    byte[] vk = Sum6Kes.verificationKey(key);
    assertTrue(Sum6Kes.verify(vk, 0, msg, Sum6Kes.sign(key, 0, msg)), "control: period 0 signs");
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

  @Test
  void serializesAndDeserializesTheSigningKey() {
    Sum6Kes.SignKey key = Sum6Kes.genKey(seed(3));
    byte[] serialized = Sum6Kes.serialize(key);
    assertEquals(608, serialized.length, "cardano-base Sum6 signing key is 608 bytes");
    assertEquals(Sum6Kes.SIGNING_KEY_SIZE, serialized.length);

    Sum6Kes.SignKey loaded = Sum6Kes.deserialize(serialized);
    byte[] verKey = Sum6Kes.verificationKey(key);
    assertArrayEquals(
        verKey, Sum6Kes.verificationKey(loaded), "the loaded key has the same verification key");

    // The loaded key is structurally identical: it signs the same bytes at every period, including
    // after crossing into the right subtree (period >= 32), which regenerates from the stored seed.
    byte[] msg = "interop".getBytes();
    for (int period : new int[] {0, 1, 31, 32, 63}) {
      // update() consumes (wipes) the key it evolves, so each iteration starts from a fresh key
      // (the original from the same seed, the loaded one re-read from the serialized bytes).
      Sum6Kes.SignKey a = Sum6Kes.genKey(seed(3));
      Sum6Kes.SignKey b = Sum6Kes.deserialize(serialized);
      for (int p = 0; p < period; p++) {
        a = Sum6Kes.update(a, p);
        b = Sum6Kes.update(b, p);
      }
      assertArrayEquals(
          Sum6Kes.sign(a, period, msg),
          Sum6Kes.sign(b, period, msg),
          "original and loaded keys sign identically at period " + period);
      assertTrue(
          Sum6Kes.verify(verKey, period, msg, Sum6Kes.sign(b, period, msg)),
          "the loaded key's signature verifies at period " + period);
    }
  }

  @Test
  void evolutionWipesTheSpentKeyForForwardSecurity() {
    // Forward security: once evolved past a period, the spent key's material is zeroized in place,
    // so the (now-consumed) old key reference can no longer produce a valid signature for it.
    Sum6Kes.SignKey k0 = Sum6Kes.genKey(seed(7));
    byte[] verKey = Sum6Kes.verificationKey(k0);
    byte[] msg = "forward".getBytes();

    byte[] sigAtZero = Sum6Kes.sign(k0, 0, msg); // valid while k0 is still at period 0
    assertTrue(Sum6Kes.verify(verKey, 0, msg, sigAtZero));

    Sum6Kes.update(k0, 0); // evolve 0 -> 1; this consumes k0, wiping its period-0 leaf in place
    // k0 is spent: signing period 0 with it now uses zeroized material and must not verify.
    assertFalse(Sum6Kes.verify(verKey, 0, msg, Sum6Kes.sign(k0, 0, msg)));
  }

  @Test
  void deserializeRejectsAWrongSize() {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> Sum6Kes.deserialize(new byte[100]));
  }

  @Test
  void verifyRejectsWrongSizeSignature() {
    byte[] verKey = Sum6Kes.verificationKey(Sum6Kes.genKey(seed(7)));
    byte[] message = "test".getBytes();
    // 447-byte signature (one byte short of the 448-byte Sum6)
    byte[] badSig = new byte[447];
    assertFalse(Sum6Kes.verify(verKey, 0, message, badSig));
  }

  @Test
  void verifyRejectsOutOfRangePeriod() {
    byte[] verKey = Sum6Kes.verificationKey(Sum6Kes.genKey(seed(7)));
    byte[] message = "test".getBytes();
    byte[] sig = new byte[Sum6Kes.SIGNATURE_SIZE];
    assertFalse(Sum6Kes.verify(verKey, -1, message, sig));
    assertFalse(Sum6Kes.verify(verKey, 64, message, sig));
  }

  @Test
  void signWithMismatchedPeriodProducesInvalidSignature() {
    Sum6Kes.SignKey key = Sum6Kes.genKey(seed(7));
    byte[] verKey = Sum6Kes.verificationKey(key);
    byte[] message = "test".getBytes();

    // Sign at period 0, but verify at period 1 — should fail.
    byte[] sig0 = Sum6Kes.sign(key, 0, message);
    assertTrue(Sum6Kes.verify(verKey, 0, message, sig0));
    assertFalse(Sum6Kes.verify(verKey, 1, message, sig0));

    // Evolve to period 1, then sign at period 1 — verify at period 0 should fail.
    key = Sum6Kes.update(key, 0);
    byte[] sig1 = Sum6Kes.sign(key, 1, message);
    assertTrue(Sum6Kes.verify(verKey, 1, message, sig1));
    assertFalse(Sum6Kes.verify(verKey, 0, message, sig1));
  }

  /** AD188: verify never throws on null inputs (the documented Ed25519-sibling convention). */
  @Test
  void ad188_verifyIsFalseOnNullArguments() {
    byte[] vk = new byte[Sum6Kes.VERIFICATION_KEY_SIZE];
    byte[] sig = new byte[Sum6Kes.SIGNATURE_SIZE];
    assertFalse(Sum6Kes.verify(null, 0, new byte[1], sig));
    assertFalse(Sum6Kes.verify(vk, 0, new byte[1], null));
    assertFalse(Sum6Kes.verify(vk, 0, null, sig));
    assertFalse(Sum6Kes.verify(vk, 0, new byte[1], sig)); // (+) well-sized garbage: plain false
  }
}
