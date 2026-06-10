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
package com.zw3rk.bean.consensus;
import com.zw3rk.bean.ledger.conway.Ratio;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.crypto.Sum6Kes;
import org.junit.jupiter.api.Test;

/**
 * Header validation pairs with the forge: a forged header verifies, and tampering with any of its
 * cryptographic commitments (the VRF input, the issuer's stake, or the KES key behind the
 * signature) is rejected.
 */
final class HeaderValidatorTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /**
   * Forge a header signing with {@code signingKey}, but naming {@code certKesVkey} in the opcert.
   */
  private static byte[] forge(
      Sum6Kes.SignKey signingKey,
      byte[] certKesVkey,
      byte[] coldSecret,
      SodiumVrf.KeyPair vrf,
      long slot,
      byte[] nonce) {
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    OperationalCert opcert = OperationalCert.issue(coldSecret, certKesVkey, 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, vrf.secretKey());
    byte[] headerBody =
        BlockForge.headerBody(
            1, slot, null, coldVkey, vrf.verificationKey(), cert, 4, bytes(0, 32), opcert, 10, 0);
    return BlockForge.forgeHeader(headerBody, signingKey, 0);
  }

  @Test
  void verifiesAValidHeaderAndRejectsTampering() {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    long slot = 5000;
    byte[] nonce = bytes(4, 32);

    byte[] header = forge(kes, kesVkey, coldSecret, vrf, slot, nonce);

    // f = 1 always leads, so a fully-consistent header verifies.
    assertTrue(
        HeaderValidator.verify(header, nonce, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD),
        "a fully consistent header verifies");

    // Wrong epoch nonce: the VRF input differs, so the VRF certificate fails.
    assertFalse(
        HeaderValidator.verify(
            header, bytes(99, 32), Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD),
        "a header checked against the wrong nonce is rejected");

    // Zero relative stake: leadership fails even though the crypto is sound.
    assertFalse(
        HeaderValidator.verify(header, nonce, Ratio.ZERO, Ratio.ONE, SLOTS_PER_KES_PERIOD),
        "a zero-stake issuer does not lead");

    // The opcert authorizes `kesVkey`, but the header was signed with another KES key.
    Sum6Kes.SignKey impostor = Sum6Kes.genKey(bytes(50, Sum6Kes.SEED_SIZE));
    byte[] forgedByImpostor = forge(impostor, kesVkey, coldSecret, vrf, slot, nonce);
    assertFalse(
        HeaderValidator.verify(
            forgedByImpostor, nonce, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD),
        "a KES signature from an unauthorized key is rejected");
  }
}
