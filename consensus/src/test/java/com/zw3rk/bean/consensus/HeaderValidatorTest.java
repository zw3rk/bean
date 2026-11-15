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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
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
      Vrf.KeyPair vrf,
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
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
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

    // Zero relative stake: leadership fails even though the crypto is sound. That is the leader
    // value's verdict below f = 1 only (checkLeaderNatValue, cardano-ledger a8202cd7f3
    // libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:389-392, :400); at f = 1 it
    // passes whatever the stake (:381-388, defect C26).
    assertFalse(
        HeaderValidator.verify(header, nonce, Ratio.ZERO, Ratio.of(1, 20), SLOTS_PER_KES_PERIOD),
        "a zero-stake issuer does not lead below f = 1");

    // An issuer that is not in the stake distribution at all: refused by the lookup, at f = 1 too,
    // where no leader value refuses (VRFKeyUnknown,
    // libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:203-206).
    assertFalse(
        HeaderValidator.verify(
            header,
            nonce,
            Ratio.ZERO,
            Ratio.ONE,
            SLOTS_PER_KES_PERIOD,
            Sum6Kes.PERIODS,
            true,
            null,
            null,
            true),
        "an issuer absent from the stake distribution is refused");

    // The opcert authorizes `kesVkey`, but the header was signed with another KES key.
    Sum6Kes.SignKey impostor = Sum6Kes.genKey(bytes(50, Sum6Kes.SEED_SIZE));
    byte[] forgedByImpostor = forge(impostor, kesVkey, coldSecret, vrf, slot, nonce);
    assertFalse(
        HeaderValidator.verify(
            forgedByImpostor, nonce, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD),
        "a KES signature from an unauthorized key is rejected");
  }

  /**
   * HC61: the five-argument overload bounds the evolution window by the genesis 62 (upstream's
   * {@code praosMaxKESEvo}), not the KES scheme's capacity 64. A header at KES period 62 is
   * KESAfterEndOCERT on every published network.
   */
  @Test
  void hc61TheShortOverloadRefusesKesPeriod62() {
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    byte[] nonce = bytes(4, 32);
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    Sum6Kes.SignKey at61 = kes;
    for (int p = 0; p < 61; p++) {
      at61 = Sum6Kes.update(at61, p);
    }
    byte[] header61 = forgeAt(at61, 61, kesVkey, coldSecret, vrf, nonce);
    Sum6Kes.SignKey at62 = Sum6Kes.update(at61, 61); // consumes at61: sign 61 first
    byte[] header62 = forgeAt(at62, 62, kesVkey, coldSecret, vrf, nonce);

    assertTrue(
        HeaderValidator.verify(header61, nonce, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD),
        "period 61 is inside the genesis window");
    assertFalse(
        HeaderValidator.verify(header62, nonce, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD),
        "period 62 is past the genesis window: KESAfterEndOCERT");
    assertTrue(
        HeaderValidator.verify(
            header62, nonce, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD, Sum6Kes.PERIODS),
        "control: the same header is otherwise valid (a 64-period bound admits it)");
  }

  /** A header at {@code kesPeriod} (opcert c0 = 0) signed by {@code key}, evolved to it. */
  private static byte[] forgeAt(
      Sum6Kes.SignKey key,
      int kesPeriod,
      byte[] certKesVkey,
      byte[] coldSecret,
      Vrf.KeyPair vrf,
      byte[] nonce) {
    long slot = kesPeriod * SLOTS_PER_KES_PERIOD + 7;
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    OperationalCert opcert = OperationalCert.issue(coldSecret, certKesVkey, 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, vrf.secretKey());
    byte[] headerBody =
        BlockForge.headerBody(
            1, slot, null, coldVkey, vrf.verificationKey(), cert, 4, bytes(0, 32), opcert, 10, 0);
    return BlockForge.forgeHeader(headerBody, key, kesPeriod);
  }

  /**
   * S6-R5-C2 — degenerate KES parameters must reject before {@code Math.floorDiv} divides by them
   * (the same guard {@code TPraosHeaderVerify.verifyKesAndOpcert} carries). A fully valid header is
   * used so only the degenerate parameter refuses.
   */
  @Test
  void degenerateKesParametersRejectWithoutDividingByZero() {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    long slot = 5000;
    byte[] nonce = bytes(4, 32);
    byte[] header = forge(kes, kesVkey, coldSecret, vrf, slot, nonce);

    assertFalse(
        HeaderValidator.verify(header, nonce, Ratio.of(1, 1), Ratio.ONE, 0, Sum6Kes.PERIODS),
        "slotsPerKesPeriod 0 must reject, not throw ArithmeticException");
    assertFalse(
        HeaderValidator.verify(
            header, nonce, Ratio.of(1, 1), Ratio.ONE, -SLOTS_PER_KES_PERIOD, Sum6Kes.PERIODS),
        "a negative slotsPerKesPeriod must reject");
    assertFalse(
        HeaderValidator.verify(header, nonce, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD, 0),
        "maxKesEvolutions 0 leaves no evolution window, so the header is refused");
  }
}
