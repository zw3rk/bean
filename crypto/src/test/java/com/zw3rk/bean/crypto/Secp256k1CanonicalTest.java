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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.security.SecureRandom;
import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.crypto.generators.ECKeyPairGenerator;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECKeyGenerationParameters;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.junit.jupiter.api.Test;

/**
 * LOWLVL-9 / E8. {@link Secp256k1#verifyCanonical} enforces Cardano's canonical secp256k1 ECDSA
 * rules (32-byte message, 64-byte compact low-S signature). The raw {@link Secp256k1#verify} — a
 * general BouncyCastle verifier — deliberately accepts high-S and DER; those are exactly the
 * footguns a second (non-Plutus) caller of the raw method would hit. Each negative here first shows
 * the raw method ACCEPTS the non-canonical form, then asserts {@code verifyCanonical} REJECTS it.
 */
final class Secp256k1CanonicalTest {

  private static final ECDomainParameters DOMAIN;
  private static final BigInteger N;
  private static final BigInteger N_HALF;

  static {
    var spec = ECNamedCurveTable.getParameterSpec("secp256k1");
    DOMAIN = new ECDomainParameters(spec.getCurve(), spec.getG(), spec.getN(), spec.getH());
    N = DOMAIN.getN();
    N_HALF = N.shiftRight(1);
  }

  /** A fresh keypair, a 32-byte message, and a canonical low-S signature (r, sLow). */
  private record Fixture(byte[] pubKey, byte[] message, BigInteger r, BigInteger sLow) {}

  private static Fixture freshLowS() {
    var keyGen = new ECKeyPairGenerator();
    keyGen.init(new ECKeyGenerationParameters(DOMAIN, new SecureRandom()));
    var kp = keyGen.generateKeyPair();
    byte[] pubKey = ((ECPublicKeyParameters) kp.getPublic()).getQ().getEncoded(true);
    byte[] message = new byte[32];
    new SecureRandom().nextBytes(message);
    var signer = new ECDSASigner();
    signer.init(true, (ECPrivateKeyParameters) kp.getPrivate());
    BigInteger[] sig = signer.generateSignature(message);
    BigInteger r = sig[0];
    BigInteger s = sig[1];
    // Normalise to low-S (s -> N - s if high) — exactly what a real Cardano signer emits.
    BigInteger sLow = s.compareTo(N_HALF) > 0 ? N.subtract(s) : s;
    return new Fixture(pubKey, message, r, sLow);
  }

  @Test
  void canonicalLowSCompactVerifies() {
    Fixture f = freshLowS();
    byte[] compact = compact(f.r(), f.sLow());
    assertTrue(Secp256k1.verify(f.pubKey(), f.message(), compact), "raw accepts low-S compact");
    assertTrue(
        Secp256k1.verifyCanonical(f.pubKey(), f.message(), compact),
        "verifyCanonical accepts the canonical low-S compact signature");
  }

  @Test
  void rejectsHighSThatRawAccepts() {
    Fixture f = freshLowS();
    // The malleated high-S counterpart (r, N - s) is a valid ECDSA signature BouncyCastle accepts,
    // but Cardano/libsecp256k1 reject it (BIP-62 low-S).
    BigInteger sHigh = N.subtract(f.sLow());
    org.junit.jupiter.api.Assumptions.assumeTrue(sHigh.compareTo(N_HALF) > 0, "N - sLow is high-S");
    byte[] compactHigh = compact(f.r(), sHigh);
    assertTrue(
        Secp256k1.verify(f.pubKey(), f.message(), compactHigh),
        "raw verify ACCEPTS the malleable high-S signature (the footgun)");
    assertFalse(
        Secp256k1.verifyCanonical(f.pubKey(), f.message(), compactHigh),
        "verifyCanonical REJECTS the high-S signature");
  }

  @Test
  void rejectsDerThatRawAccepts() throws Exception {
    Fixture f = freshLowS();
    byte[] der = der(f.r(), f.sLow());
    assertTrue(
        Secp256k1.verify(f.pubKey(), f.message(), der),
        "raw verify ACCEPTS a DER-encoded signature (the footgun)");
    assertFalse(
        Secp256k1.verifyCanonical(f.pubKey(), f.message(), der),
        "verifyCanonical REJECTS DER — Cardano requires a 64-byte compact signature");
  }

  @Test
  void rejectsNon32ByteMessageThatRawAccepts() {
    Fixture f = freshLowS();
    byte[] compact = compact(f.r(), f.sLow());
    // BouncyCastle truncates an over-long message to the curve's bit length (leftmost 256 bits), so
    // appending a trailing zero byte yields a 33-byte message the RAW verifier still accepts.
    byte[] message33 = new byte[33];
    System.arraycopy(f.message(), 0, message33, 0, 32); // trailing byte stays 0
    assertTrue(
        Secp256k1.verify(f.pubKey(), message33, compact),
        "raw verify ACCEPTS a 33-byte message (truncated back to 32) — the footgun");
    assertFalse(
        Secp256k1.verifyCanonical(f.pubKey(), message33, compact),
        "verifyCanonical REJECTS a non-32-byte message");
  }

  /**
   * Upstream pins the ECDSA verification key to exactly {@code SECP256K1_ECDSA_PUBKEY_BYTES = 33}, so
   * the 65-byte uncompressed {@code 0x04 ‖ x ‖ y} form is non-canonical even though it denotes the
   * same point and the raw verifier decodes it happily.
   */
  @Test
  void rejectsUncompressed65ByteKeyThatRawAccepts() {
    Fixture f = freshLowS();
    byte[] compact = compact(f.r(), f.sLow());
    byte[] uncompressed = DOMAIN.getCurve().decodePoint(f.pubKey()).getEncoded(false);
    assertEquals(65, uncompressed.length, "fixture sanity: uncompressed encoding is 65 bytes");
    assertTrue(
        Secp256k1.verify(uncompressed, f.message(), compact),
        "raw verify ACCEPTS the 65-byte uncompressed key — the footgun");
    assertFalse(
        Secp256k1.verifyCanonical(uncompressed, f.message(), compact),
        "verifyCanonical REJECTS a key that is not 33-byte compressed");
  }

  @Test
  void nonVerifyingCanonicalSignatureIsFalseUnderBoth() {
    // verifyCanonical is not stricter than raw on the actual EC check — only on canonicality. A
    // genuinely non-verifying (but canonical) signature is FALSE under both.
    Fixture a = freshLowS();
    Fixture b = freshLowS();
    byte[] compactB = compact(b.r(), b.sLow());
    assertFalse(Secp256k1.verify(a.pubKey(), a.message(), compactB));
    assertFalse(Secp256k1.verifyCanonical(a.pubKey(), a.message(), compactB));
  }

  private static byte[] compact(BigInteger r, BigInteger s) {
    byte[] out = new byte[64];
    byte[] rb = unsigned(r);
    byte[] sb = unsigned(s);
    System.arraycopy(rb, 0, out, 32 - rb.length, rb.length);
    System.arraycopy(sb, 0, out, 64 - sb.length, sb.length);
    return out;
  }

  private static byte[] der(BigInteger r, BigInteger s) throws java.io.IOException {
    ASN1EncodableVector v = new ASN1EncodableVector();
    v.add(new ASN1Integer(r));
    v.add(new ASN1Integer(s));
    return new DERSequence(v).getEncoded();
  }

  /** Big-endian, minimal-length unsigned encoding (strip a BigInteger sign byte if present). */
  private static byte[] unsigned(BigInteger n) {
    byte[] b = n.toByteArray();
    if (b.length > 1 && b[0] == 0) {
      byte[] t = new byte[b.length - 1];
      System.arraycopy(b, 1, t, 0, t.length);
      return t;
    }
    return b;
  }
}
