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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Operational-cert signing/verification (cold key authorizing a hot KES key) and the KES-period
 * window.
 */
final class OperationalCertTest {

  private static byte[] bytes(int b, int n) {
    byte[] s = new byte[n];
    for (int i = 0; i < n; i++) {
      s[i] = (byte) (b + i);
    }
    return s;
  }

  @Test
  void signableBytesAreVkeyThenTwoBigEndianWord64s() {
    byte[] hot = bytes(0, 32);
    OperationalCert cert =
        new OperationalCert(hot, 0x0102030405060708L, 0x1112131415161718L, new byte[0]);
    byte[] signable = cert.signableBytes();
    assertEquals(48, signable.length, "32-byte vkey + two 8-byte big-endian words");
    // counter's first byte (big-endian) sits right after the 32-byte vkey
    assertEquals((byte) 0x01, signable[32]);
    assertEquals((byte) 0x11, signable[40]);
  }

  @Test
  void verifiesAColdKeyAuthorizationAndRejectsTampering() {
    byte[] coldSecret = bytes(5, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
    // a realistic hot key: a Sum6 KES verification key
    byte[] hotKesVKey = Sum6Kes.verificationKey(Sum6Kes.genKey(bytes(9, Sum6Kes.SEED_SIZE)));

    OperationalCert cert = OperationalCert.issue(coldSecret, hotKesVKey, 3, 10);
    assertTrue(cert.verify(coldVKey), "the cold key's own signature verifies");

    // Wrong cold key.
    byte[] otherCold = Ed25519.derivePublicKey(bytes(6, Ed25519.SECRET_KEY_SIZE));
    assertFalse(cert.verify(otherCold), "a different cold key must not verify");

    // Tamper each authorized field — the signature no longer covers it.
    assertFalse(
        new OperationalCert(bytes(99, 32), cert.counter(), cert.kesPeriod(), cert.coldSignature())
            .verify(coldVKey),
        "tampered hot key rejected");
    assertFalse(
        new OperationalCert(cert.hotKesVKey(), 4, cert.kesPeriod(), cert.coldSignature())
            .verify(coldVKey),
        "tampered counter rejected");
    assertFalse(
        new OperationalCert(cert.hotKesVKey(), cert.counter(), 11, cert.coldSignature())
            .verify(coldVKey),
        "tampered KES period rejected");
  }

  @Test
  void rejectsAHotKeyThatIsNotThirtyTwoBytes() {
    // A Sum6 KES verification key is a 32-byte Blake2b-256; a wrong-length hot key in a decoded
    // certificate is malformed and must be rejected at construction, not silently signed over.
    assertThrows(
        IllegalArgumentException.class,
        () -> new OperationalCert(bytes(0, 31), 0, 10, new byte[0]),
        "a 31-byte hot KES vkey is rejected");
    assertThrows(
        IllegalArgumentException.class,
        () -> new OperationalCert(bytes(0, 64), 0, 10, new byte[0]),
        "a 64-byte hot KES vkey is rejected");
  }

  @Test
  void enforcesTheKesPeriodWindow() {
    OperationalCert cert = new OperationalCert(bytes(0, 32), 0, 10, new byte[0]);
    int max = Sum6Kes.PERIODS; // 64 evolutions
    assertFalse(cert.withinWindow(9, max), "before the start period");
    assertTrue(cert.withinWindow(10, max), "the start period");
    assertTrue(cert.withinWindow(73, max), "the last period in range (10 + 64 - 1)");
    assertFalse(cert.withinWindow(74, max), "past the evolution window");
  }

  @Test
  void counterNearLongMaxValue() {
    // Verify that counter values near Long.MAX_VALUE can be passed through without issue.
    // The counter is a word64BE on the wire; the cardano-ledger spec uses all 64 bits.
    OperationalCert cert = new OperationalCert(bytes(0, 32), Long.MAX_VALUE - 1, 10, new byte[0]);
    assertEquals(Long.MAX_VALUE - 1, cert.counter());
    byte[] signable = cert.signableBytes();
    assertEquals(48, signable.length);
    // The counter's first byte (big-endian) for Long.MAX_VALUE - 1 = 0x7FFF_FFFF_FFFF_FFFE
    assertEquals((byte) 0x7F, signable[32]);
  }

  @Test
  void kesPeriodPlusMaxEvolutionsOverflow() {
    // When kesPeriod is near Long.MAX_VALUE, kesPeriod + maxEvolutions overflows long.
    // withinWindow uses Math.addExact with a fallback: overflow means the window extends
    // past the representable range, so any blockKesPeriod >= kesPeriod is in-window.
    OperationalCert cert = new OperationalCert(bytes(0, 32), 0, Long.MAX_VALUE, new byte[0]);
    // Long.MAX_VALUE + 64 overflows — the overflow path returns true for any
    // blockKesPeriod >= kesPeriod.
    assertTrue(
        cert.withinWindow(Long.MAX_VALUE, Sum6Kes.PERIODS),
        "start period is in-window when overflow is saturated");
    // A slightly lower kesPeriod works fine without overflow.
    OperationalCert cert2 = new OperationalCert(bytes(0, 32), 0, Long.MAX_VALUE - 64, new byte[0]);
    assertTrue(cert2.withinWindow(Long.MAX_VALUE - 64, Sum6Kes.PERIODS));
  }

  @Test
  void kesPeriodWithHighBitSetUsesUnsignedComparison() {
    // DEF-10: kesPeriod with high bit set (>= 2^63) is compared unsigned.
    long kesPeriod = 0x8000_0000_0000_0000L;
    OperationalCert cert = new OperationalCert(bytes(0, 32), 0, kesPeriod, new byte[0]);
    int max = Sum6Kes.PERIODS;
    assertFalse(cert.withinWindow(kesPeriod - 1, max), "before kesPeriod in unsigned space");
    assertTrue(cert.withinWindow(kesPeriod, max), "at kesPeriod");
    assertTrue(cert.withinWindow(kesPeriod + 63, max), "at end of 64-period window");
    assertFalse(cert.withinWindow(kesPeriod + 64, max), "past the window");
  }

  @Test
  void nullColdSignatureIsADiagnosableErrorNotAnNpe() {
    byte[] hot = bytes(0, 32);
    IllegalArgumentException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> new OperationalCert(hot, 1L, 2L, null),
            "L-01: a null cold signature must surface a diagnosable error, not a bare NPE");
    org.junit.jupiter.api.Assertions.assertTrue(
        e.getMessage().toLowerCase().contains("cold signature"), e.getMessage());
  }
}
