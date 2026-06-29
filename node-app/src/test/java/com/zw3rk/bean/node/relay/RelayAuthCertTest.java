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
    RelayAuthCert cert = RelayAuthCert.issue(coldSecret, authVKey, 0);
    assertTrue(cert.verify(coldVKey), "the issuing cold key authorizes the relay-auth key");
    assertArrayEquals(authVKey, cert.authVKey());
    assertEquals(0, cert.counter());
  }

  @Test
  void aDifferentColdKeyDoesNotVerify() {
    RelayAuthCert cert = RelayAuthCert.issue(coldSecret, authVKey, 3);
    byte[] otherCold = Ed25519.derivePublicKey(seed(0x99));
    assertFalse(cert.verify(otherCold), "only the genuine pool cold key authorizes the cert");
  }

  @Test
  void tamperingTheCounterOrVKeyBreaksVerification() {
    RelayAuthCert cert = RelayAuthCert.issue(coldSecret, authVKey, 5);
    // Same signature, bumped counter → the signed bytes no longer match.
    assertFalse(new RelayAuthCert(authVKey, 6, cert.coldSignature()).verify(coldVKey));
    // Same signature, different authVKey.
    byte[] otherAuth = Ed25519.derivePublicKey(seed(0x33));
    assertFalse(new RelayAuthCert(otherAuth, 5, cert.coldSignature()).verify(coldVKey));
  }

  @Test
  void codecRoundTrips() {
    RelayAuthCert cert = RelayAuthCert.issue(coldSecret, authVKey, 42);
    RelayAuthCert back = RelayAuthCert.decode(cert.encode());
    assertArrayEquals(cert.authVKey(), back.authVKey());
    assertEquals(cert.counter(), back.counter());
    assertArrayEquals(cert.coldSignature(), back.coldSignature());
    assertTrue(back.verify(coldVKey), "a decoded cert still verifies");
  }

  @Test
  void isDomainSeparatedFromAnOperationalCert() {
    // Same cold key, same vkey, same counter — but a relay-auth cold-signature must NOT be a valid
    // operational-cert signature (different DOMAIN / signable layout), so the cold key signing one
    // can never be replayed as the other.
    RelayAuthCert relay = RelayAuthCert.issue(coldSecret, authVKey, 7);
    OperationalCert opcert = OperationalCert.issue(coldSecret, authVKey, 7, 0);
    assertFalse(
        Arrays.equals(relay.coldSignature(), opcert.coldSignature()),
        "the two certs sign different bytes");
    // The op-cert's cold signature does not authorize a relay-auth cert.
    assertFalse(new RelayAuthCert(authVKey, 7, opcert.coldSignature()).verify(coldVKey));
  }

  @Test
  void rejectsAWrongSizedVKey() {
    assertThrows(
        IllegalArgumentException.class, () -> new RelayAuthCert(new byte[16], 0, new byte[64]));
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
}
