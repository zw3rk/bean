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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link RelayAuth} — the upstream-auth challenge-response. */
final class RelayAuthTest {

  private static final long MAGIC = 2L; // Preview
  private static final long NOW = 1_800_000_000L;
  private static final long EXPIRES = NOW + 3_600;

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private final byte[] coldSecret = seed(0x11);
  private final byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
  private final byte[] authSecret = seed(0x22);
  private final byte[] authVKey = Ed25519.derivePublicKey(authSecret);
  private final RelayAuthCert cert = RelayAuthCert.issue(coldSecret, authVKey, 0, MAGIC, EXPIRES);

  @Test
  void aGenuineProducerAuthenticates() {
    byte[] nonce = RelayAuth.newChallenge().nonce();
    RelayAuth.Response response = RelayAuth.sign(authSecret, cert, MAGIC, nonce);
    assertTrue(RelayAuth.verify(coldVKey, MAGIC, nonce, response, RelayAuth.Policy.at(NOW)));
  }

  @Test
  void aDifferentPoolColdKeyIsRejected() {
    byte[] nonce = RelayAuth.newChallenge().nonce();
    RelayAuth.Response response = RelayAuth.sign(authSecret, cert, MAGIC, nonce);
    byte[] otherCold = Ed25519.derivePublicKey(seed(0x99));
    assertFalse(
        RelayAuth.verify(otherCold, MAGIC, nonce, response, RelayAuth.Policy.at(NOW)),
        "not our pool's cert");
  }

  @Test
  void signingWithAKeyTheCertDidNotAuthorizeIsRejected() {
    byte[] nonce = RelayAuth.newChallenge().nonce();
    // The cert authorizes authVKey, but the challenge is signed by a DIFFERENT key.
    byte[] imposterSecret = seed(0x44);
    RelayAuth.Response forged =
        new RelayAuth.Response(
            cert, Ed25519.sign(imposterSecret, RelayAuth.challengeSignable(MAGIC, nonce)));
    assertFalse(
        RelayAuth.verify(coldVKey, MAGIC, nonce, forged, RelayAuth.Policy.at(NOW)),
        "challenge sig ≠ cert's authVKey");
  }

  @Test
  void aResponseForADifferentNonceIsRejected() {
    byte[] nonce1 = RelayAuth.newChallenge().nonce();
    byte[] nonce2 = RelayAuth.newChallenge().nonce();
    RelayAuth.Response forNonce1 = RelayAuth.sign(authSecret, cert, MAGIC, nonce1);
    assertFalse(
        RelayAuth.verify(coldVKey, MAGIC, nonce2, forNonce1, RelayAuth.Policy.at(NOW)),
        "no replay across nonces");
  }

  @Test
  void aResponseForADifferentNetworkIsRejected() {
    byte[] nonce = RelayAuth.newChallenge().nonce();
    RelayAuth.Response forPreview = RelayAuth.sign(authSecret, cert, MAGIC, nonce);
    assertFalse(
        RelayAuth.verify(coldVKey, 1L /* preprod */, nonce, forPreview, RelayAuth.Policy.at(NOW)),
        "magic bound");
  }

  @Test
  void aResponseWithAnExpiredCertIsRejected() {
    byte[] nonce = RelayAuth.newChallenge().nonce();
    RelayAuthCert expired = RelayAuthCert.issue(coldSecret, authVKey, 0, MAGIC, NOW - 1);
    RelayAuth.Response response = RelayAuth.sign(authSecret, expired, MAGIC, nonce);

    assertFalse(
        RelayAuth.verify(coldVKey, MAGIC, nonce, response, RelayAuth.Policy.at(NOW)),
        "expired cert");
  }

  @Test
  void aResponseBelowTheMinimumCounterIsRejected() {
    byte[] nonce = RelayAuth.newChallenge().nonce();
    RelayAuth.Response response = RelayAuth.sign(authSecret, cert, MAGIC, nonce);

    assertFalse(
        RelayAuth.verify(coldVKey, MAGIC, nonce, response, new RelayAuth.Policy(1, Set.of(), NOW)),
        "counter below rotation floor");
  }

  @Test
  void aResponseFromARevokedAuthKeyIsRejected() {
    byte[] nonce = RelayAuth.newChallenge().nonce();
    RelayAuth.Response response = RelayAuth.sign(authSecret, cert, MAGIC, nonce);

    assertFalse(
        RelayAuth.verify(
            coldVKey,
            MAGIC,
            nonce,
            response,
            new RelayAuth.Policy(0, Set.of(HexFormat.of().formatHex(authVKey)), NOW)),
        "revoked auth key");
  }

  @Test
  void defaultPolicyReadsConfiguredCounterFloorAndRevocations() {
    String oldMin = System.getProperty("bean.relayAuth.minCounter");
    String oldRevoked = System.getProperty("bean.relayAuth.revokedAuthVKeys");
    try {
      System.setProperty("bean.relayAuth.minCounter", "1");
      System.setProperty("bean.relayAuth.revokedAuthVKeys", HexFormat.of().formatHex(authVKey));

      RelayAuth.Policy policy = RelayAuth.Policy.defaults();

      assertFalse(policy.accepts(cert, MAGIC), "counter 0 is below the configured floor");
      RelayAuthCert higherCounter = RelayAuthCert.issue(coldSecret, authVKey, 2, MAGIC, EXPIRES);
      assertFalse(policy.accepts(higherCounter, MAGIC), "configured revocation rejects the key");
    } finally {
      restoreProperty("bean.relayAuth.minCounter", oldMin);
      restoreProperty("bean.relayAuth.revokedAuthVKeys", oldRevoked);
    }
  }

  @Test
  void aTamperedCertIsRejected() {
    byte[] nonce = RelayAuth.newChallenge().nonce();
    // A cert with a bogus cold signature (not signed by coldSecret).
    RelayAuthCert badCert =
        new RelayAuthCert(authVKey, 0, MAGIC, EXPIRES, new byte[Ed25519.SIGNATURE_SIZE]);
    RelayAuth.Response response = RelayAuth.sign(authSecret, badCert, MAGIC, nonce);
    assertFalse(
        RelayAuth.verify(coldVKey, MAGIC, nonce, response, RelayAuth.Policy.at(NOW)),
        "cert not cold-authorized");
  }

  @Test
  void challengeAndResponseCodecsRoundTrip() {
    RelayAuth.Challenge challenge = RelayAuth.newChallenge();
    assertArrayEquals(challenge.nonce(), RelayAuth.Challenge.decode(challenge.encode()).nonce());

    RelayAuth.Response response = RelayAuth.sign(authSecret, cert, MAGIC, challenge.nonce());
    RelayAuth.Response back = RelayAuth.Response.decode(response.encode());
    assertArrayEquals(response.challengeSignature(), back.challengeSignature());
    assertTrue(
        RelayAuth.verify(coldVKey, MAGIC, challenge.nonce(), back, RelayAuth.Policy.at(NOW)),
        "a decoded response verifies");
  }

  @Test
  void freshChallengesAreDistinctAndFullSize() {
    byte[] a = RelayAuth.newChallenge().nonce();
    byte[] b = RelayAuth.newChallenge().nonce();
    assertEquals(RelayAuth.NONCE_SIZE, a.length);
    assertFalse(Arrays.equals(a, b), "nonces are random per challenge");
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }
}
