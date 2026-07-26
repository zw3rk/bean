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
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link RelayAuthKeygen} — the offline relay-auth key/cert ceremony. */
final class RelayAuthKeygenTest {

  private static final long MAGIC = 2L;
  private static final long NOW = 1_800_000_000L;
  private static final long EXPIRES = NOW + 86_400L;

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private final byte[] coldSecret = seed(0x11);
  private final byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);

  @Test
  void aMintedCredentialIsAuthorizedByTheColdKeyAndUsableEndToEnd() {
    RelayAuthKeygen.Credential cred = RelayAuthKeygen.mint(coldSecret, MAGIC, 5, EXPIRES);

    assertTrue(cred.cert().verify(coldVKey), "the cold key authorized the minted relay-auth key");
    assertEquals(5, cred.cert().counter());
    assertEquals(MAGIC, cred.cert().networkMagic());
    assertEquals(EXPIRES, cred.cert().expiresAtEpochSecond());
    assertArrayEquals(
        Ed25519.derivePublicKey(cred.authSecret()),
        cred.cert().authVKey(),
        "the cert authorizes exactly the secret it was minted with");

    // The secret + cert pass the live challenge-response.
    byte[] nonce = RelayAuth.newChallenge().nonce();
    RelayAuth.Response response = RelayAuth.sign(cred.authSecret(), cred.cert(), MAGIC, nonce);
    assertTrue(RelayAuth.verify(coldVKey, MAGIC, nonce, response, RelayAuth.Policy.at(NOW)));
  }

  @Test
  void freshMintsUseDistinctRandomKeys() {
    RelayAuthKeygen.Credential a = RelayAuthKeygen.mint(coldSecret, MAGIC, 0, EXPIRES);
    RelayAuthKeygen.Credential b = RelayAuthKeygen.mint(coldSecret, MAGIC, 0, EXPIRES);
    assertFalse(
        Arrays.equals(a.authSecret(), b.authSecret()), "each mint draws a fresh random key");
  }

  @Test
  void extractsTheColdSecretFromACardanoEnvelope() {
    String seedHex = HexFormat.of().formatHex(coldSecret);
    String envelope =
        "{\n  \"type\": \"StakePoolSigningKey_ed25519\",\n"
            + "  \"description\": \"Stake Pool Operator Signing Key\",\n"
            + "  \"cborHex\": \"5820"
            + seedHex
            + "\"\n}";
    assertArrayEquals(coldSecret, RelayAuthKeygen.extractColdSecret(envelope));
  }

  @Test
  void extractsRawHexWithOrWithoutTheCborPrefixAndTrimsIt() {
    String seedHex = HexFormat.of().formatHex(coldSecret);
    assertArrayEquals(coldSecret, RelayAuthKeygen.extractColdSecret(seedHex), "raw 64-hex");
    assertArrayEquals(
        coldSecret, RelayAuthKeygen.extractColdSecret("5820" + seedHex), "raw with 5820 prefix");
    assertArrayEquals(
        coldSecret, RelayAuthKeygen.extractColdSecret("  " + seedHex + "\n"), "trimmed");
  }

  @Test
  void rejectsAWrongSizedOrExtendedColdKey() {
    // A 48-byte blob (not a 32-byte non-extended Ed25519 seed) is rejected with a clear message.
    assertThrows(
        IllegalArgumentException.class, () -> RelayAuthKeygen.extractColdSecret("ab".repeat(48)));
  }
}
