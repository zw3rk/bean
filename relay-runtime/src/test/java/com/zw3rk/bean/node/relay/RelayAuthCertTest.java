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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link RelayAuthCert} — the cold-key→relay-auth-key Ed25519 authorization. */
final class RelayAuthCertTest {

  private static final long MAGIC = 2L;
  private static final long EXPIRES = 1_800_003_600L;

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private final byte[] coldSecret = seed(0x11);
  private final byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
  private final byte[] authVKey = Ed25519.derivePublicKey(seed(0x22));

  @Test
  void issuedCertVerifiesUnderTheColdKeyThatSignedIt() {
    RelayAuthCert cert = RelayAuthCert.issue(coldSecret, authVKey, 0, MAGIC, EXPIRES);
    assertTrue(cert.verify(coldVKey), "the issuing cold key authorizes the relay-auth key");
    assertArrayEquals(authVKey, cert.authVKey());
    assertEquals(0, cert.counter());
    assertEquals(MAGIC, cert.networkMagic());
    assertEquals(EXPIRES, cert.expiresAtEpochSecond());
  }

  @Test
  void certAndCredentialDefensivelyCopyConstructorInputsAndAccessorResults() {
    byte[] certVKey = authVKey.clone();
    byte[] signature = new byte[64];
    Arrays.fill(signature, (byte) 0x44);
    RelayAuthCert cert = new RelayAuthCert(certVKey, 1, MAGIC, EXPIRES, signature);
    byte[] onlineSecret = seed(0x55);
    RelayAuthCert.Credential credential = new RelayAuthCert.Credential(onlineSecret, cert);
    byte originalVKeyByte = certVKey[0];

    certVKey[0] ^= 0x7f;
    signature[0] ^= 0x7f;
    onlineSecret[0] ^= 0x7f;
    assertEquals(originalVKeyByte, cert.authVKey()[0]);
    assertEquals((byte) 0x44, cert.coldSignature()[0]);
    assertEquals((byte) 0x55, credential.authSecret()[0]);

    byte[] returnedVKey = cert.authVKey();
    byte[] returnedSignature = cert.coldSignature();
    byte[] returnedSecret = credential.authSecret();
    returnedVKey[0] ^= 0x7f;
    returnedSignature[0] ^= 0x7f;
    returnedSecret[0] ^= 0x7f;
    assertEquals(originalVKeyByte, cert.authVKey()[0]);
    assertEquals((byte) 0x44, cert.coldSignature()[0]);
    assertEquals((byte) 0x55, credential.authSecret()[0]);
  }

  @Test
  void aDifferentColdKeyDoesNotVerify() {
    RelayAuthCert cert = RelayAuthCert.issue(coldSecret, authVKey, 3, MAGIC, EXPIRES);
    byte[] otherCold = Ed25519.derivePublicKey(seed(0x99));
    assertFalse(cert.verify(otherCold), "only the genuine pool cold key authorizes the cert");
  }

  @Test
  void tamperingTheCounterVKeyNetworkOrExpiryBreaksVerification() {
    RelayAuthCert cert = RelayAuthCert.issue(coldSecret, authVKey, 5, MAGIC, EXPIRES);
    // Same signature, bumped counter → the signed bytes no longer match.
    assertFalse(
        new RelayAuthCert(authVKey, 6, MAGIC, EXPIRES, cert.coldSignature()).verify(coldVKey));
    // Same signature, different authVKey.
    byte[] otherAuth = Ed25519.derivePublicKey(seed(0x33));
    assertFalse(
        new RelayAuthCert(otherAuth, 5, MAGIC, EXPIRES, cert.coldSignature()).verify(coldVKey));
    assertFalse(
        new RelayAuthCert(authVKey, 5, MAGIC + 1, EXPIRES, cert.coldSignature()).verify(coldVKey));
    assertFalse(
        new RelayAuthCert(authVKey, 5, MAGIC, EXPIRES + 1, cert.coldSignature()).verify(coldVKey));
  }

  @Test
  void codecRoundTrips() {
    RelayAuthCert cert = RelayAuthCert.issue(coldSecret, authVKey, 42, MAGIC, EXPIRES);
    RelayAuthCert back = RelayAuthCert.decode(cert.encode());
    assertArrayEquals(cert.authVKey(), back.authVKey());
    assertEquals(cert.counter(), back.counter());
    assertEquals(cert.networkMagic(), back.networkMagic());
    assertEquals(cert.expiresAtEpochSecond(), back.expiresAtEpochSecond());
    assertArrayEquals(cert.coldSignature(), back.coldSignature());
    assertTrue(back.verify(coldVKey), "a decoded cert still verifies");
  }

  @Test
  void isDomainSeparatedFromAnOperationalCert() {
    // Same cold key, same vkey, same counter — but a relay-auth cold-signature must NOT be a valid
    // operational-cert signature (different DOMAIN / signable layout), so the cold key signing one
    // can never be replayed as the other.
    RelayAuthCert relay = RelayAuthCert.issue(coldSecret, authVKey, 7, MAGIC, EXPIRES);
    OperationalCert opcert = OperationalCert.issue(coldSecret, authVKey, 7, 0);
    assertFalse(
        Arrays.equals(relay.coldSignature(), opcert.coldSignature()),
        "the two certs sign different bytes");
    // The op-cert's cold signature does not authorize a relay-auth cert.
    assertFalse(
        new RelayAuthCert(authVKey, 7, MAGIC, EXPIRES, opcert.coldSignature()).verify(coldVKey));
  }

  @Test
  void rejectsAWrongSizedVKey() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new RelayAuthCert(new byte[16], 0, MAGIC, EXPIRES, new byte[64]));
  }

  @Test
  void decodeRejectsAWrongArity() {
    byte[] notACert =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(2)
            .toByteArray();
    assertThrows(IllegalArgumentException.class, () -> RelayAuthCert.decode(notACert));
  }

  @Test
  void decodeRejectsLegacyCertWithoutNetworkOrExpiry() {
    byte[] legacy =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(3)
            .writeBytes(authVKey)
            .writeUInt(0)
            .writeBytes(new byte[64])
            .toByteArray();
    assertThrows(IllegalArgumentException.class, () -> RelayAuthCert.decode(legacy));
  }
}
