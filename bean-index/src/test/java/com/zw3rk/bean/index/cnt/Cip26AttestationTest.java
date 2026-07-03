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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.index.cnt.Cip26Attestation.Attestor;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The CIP-26 attestation digest + Ed25519 verification (the correctness crux). Two layers of
 * synthetic ground truth, no oracle / no network (rules 4/8; CLAUDE.md synthetic pattern):
 *
 * <ul>
 *   <li><b>CBOR pre-image goldens</b> — hand-verifiable bytes that lock the canonical value
 *       encodings (text/int/bytes) to {@code cborg}'s canonical form, so the ported
 *       canonicalization can't silently drift;
 *   <li><b>sign→verify round-trips</b> — a BouncyCastle Ed25519 keypair signs a property per our
 *       canonicalization; the digest verifies, and every tamper (value, signature, key) rejects.
 * </ul>
 *
 * <p>The exact multi-hash canonicalization is ported verbatim from {@code
 * offchain-metadata-tools/token-metadata-creator} ({@code attestationDigest}); a byte-exact
 * cross-check against a <em>live</em> signed registry entry is the documented deferred residue.
 */
final class Cip26AttestationTest {

  private static final HexFormat HEX = HexFormat.of();

  // ---- CBOR pre-image goldens (hand-verifiable; lock the canonicalization bytes) ---------------

  @Test
  void textValueIsCanonicalCborTextString() {
    // "BEAN" → major-3 (text), length 4 (0x64), then the UTF-8 bytes 42 45 41 4e.
    assertEquals("644245414e", HEX.formatHex(Cip26Attestation.textValue("BEAN")));
    // empty string → 0x60 (major-3, length 0).
    assertEquals("60", HEX.formatHex(Cip26Attestation.textValue("")));
  }

  @Test
  void intValueIsCanonicalCborInteger() {
    assertEquals("00", HEX.formatHex(Cip26Attestation.intValue(0))); // 0
    assertEquals("06", HEX.formatHex(Cip26Attestation.intValue(6))); // decimals=6, inline
    assertEquals("1818", HEX.formatHex(Cip26Attestation.intValue(24))); // 24 → 0x18 extension
  }

  @Test
  void bytesValueIsCanonicalCborByteString() {
    // {1,2,3} → major-2 (bytes), length 3 (0x43), then 01 02 03.
    assertEquals("43010203", HEX.formatHex(Cip26Attestation.bytesValue(new byte[] {1, 2, 3})));
    assertEquals("40", HEX.formatHex(Cip26Attestation.bytesValue(new byte[0]))); // empty
  }

  @Test
  void digestIsDeterministicAndInputSensitive() {
    String subject = "abcd1234" + "01020304";
    byte[] d1 = Cip26Attestation.digest(subject, "ticker", Cip26Attestation.textValue("BEAN"), 0);
    byte[] d2 = Cip26Attestation.digest(subject, "ticker", Cip26Attestation.textValue("BEAN"), 0);
    assertEquals(HEX.formatHex(d1), HEX.formatHex(d2), "deterministic");
    assertEquals(32, d1.length, "blake2b-256");
    // A different sequenceNumber, property, value or subject all change the digest.
    assertFalse(
        HEX.formatHex(d1)
            .equals(
                HEX.formatHex(
                    Cip26Attestation.digest(
                        subject, "ticker", Cip26Attestation.textValue("BEAN"), 1))),
        "seq-sensitive");
    assertFalse(
        HEX.formatHex(d1)
            .equals(
                HEX.formatHex(
                    Cip26Attestation.digest(
                        subject, "name", Cip26Attestation.textValue("BEAN"), 0))),
        "property-sensitive");
  }

  // ---- sign → verify round-trips ---------------------------------------------------------------

  private static byte[] seed(int fill) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    java.util.Arrays.fill(s, (byte) fill);
    return s;
  }

  @Test
  void verifiesAValidlySignedProperty() {
    byte[] sk = seed(0x11);
    byte[] pk = Ed25519.derivePublicKey(sk);
    String subject = HEX.formatHex("policyhash".getBytes(StandardCharsets.UTF_8)) + "42";
    byte[] digest =
        Cip26Attestation.digest(subject, "ticker", Cip26Attestation.textValue("BEAN"), 3);
    byte[] sig = Ed25519.sign(sk, digest);

    assertTrue(
        Cip26Attestation.verify(digest, List.of(new Attestor(pk, sig))),
        "a correctly-signed property verifies");
  }

  @Test
  void rejectsWhenValueTampered() {
    byte[] sk = seed(0x22);
    byte[] pk = Ed25519.derivePublicKey(sk);
    String subject = "aa".repeat(28) + "01";
    byte[] signedDigest =
        Cip26Attestation.digest(subject, "ticker", Cip26Attestation.textValue("BEAN"), 0);
    byte[] sig = Ed25519.sign(sk, signedDigest);

    // The attacker serves a different value; its digest no longer matches the signature.
    byte[] tamperedDigest =
        Cip26Attestation.digest(subject, "ticker", Cip26Attestation.textValue("SCAM"), 0);
    assertFalse(
        Cip26Attestation.verify(tamperedDigest, List.of(new Attestor(pk, sig))),
        "a tampered value must not verify");
  }

  @Test
  void rejectsWhenSignatureTampered() {
    byte[] sk = seed(0x33);
    byte[] pk = Ed25519.derivePublicKey(sk);
    String subject = "bb".repeat(28) + "02";
    byte[] digest = Cip26Attestation.digest(subject, "name", Cip26Attestation.textValue("Bean"), 0);
    byte[] sig = Ed25519.sign(sk, digest);
    sig[0] ^= 0x01; // flip one bit

    assertFalse(
        Cip26Attestation.verify(digest, List.of(new Attestor(pk, sig))),
        "a tampered signature must not verify");
  }

  @Test
  void rejectsUnderTheWrongKey() {
    byte[] sk = seed(0x44);
    byte[] digest = Cip26Attestation.digest("cc", "name", Cip26Attestation.textValue("Bean"), 0);
    byte[] sig = Ed25519.sign(sk, digest);
    byte[] otherPk = Ed25519.derivePublicKey(seed(0x45)); // a different key

    assertFalse(
        Cip26Attestation.verify(digest, List.of(new Attestor(otherPk, sig))),
        "verifying under the wrong public key must fail");
  }

  @Test
  void rejectsWhenNoSignaturesPresent() {
    byte[] digest = Cip26Attestation.digest("dd", "ticker", Cip26Attestation.textValue("X"), 0);
    assertFalse(Cip26Attestation.verify(digest, List.of()), "an unsigned property is not trusted");
  }

  @Test
  void rejectsWhenAnyOfManySignaturesIsInvalid() {
    byte[] skA = seed(0x51);
    byte[] skB = seed(0x52);
    String subject = "ee";
    byte[] digest = Cip26Attestation.digest(subject, "ticker", Cip26Attestation.textValue("X"), 0);
    byte[] sigA = Ed25519.sign(skA, digest);
    byte[] badB = Ed25519.sign(skB, digest);
    badB[10] ^= 0x80; // corrupt the second signature

    assertFalse(
        Cip26Attestation.verify(
            digest,
            List.of(
                new Attestor(Ed25519.derivePublicKey(skA), sigA),
                new Attestor(Ed25519.derivePublicKey(skB), badB))),
        "one bad signature in the list rejects the property");
  }
}
