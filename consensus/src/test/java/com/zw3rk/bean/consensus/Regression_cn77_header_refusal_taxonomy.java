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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.HeaderValidator.Refusal;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import org.junit.jupiter.api.Test;

/**
 * CN77 — {@link HeaderValidator#check} names the first failing Praos check as upstream's {@code
 * PraosValidationErr} constructor; the boolean {@code verify} is exactly {@code check(..).isEmpty()}.
 */
final class Regression_cn77_header_refusal_taxonomy {

  private static final long KES = 129_600;
  private static final byte[] NONCE = bytes(4, 32);
  private static final byte[] COLD = bytes(2, Ed25519.SECRET_KEY_SIZE);

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] header(
      Sum6Kes.SignKey signWith, byte[] ocertSecret, int ocertStart, int kesPeriod, long slot) {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(ocertSecret, kesVkey, 0, ocertStart);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, NONCE, vrf.secretKey());
    byte[] body =
        BlockForge.headerBody(
            1,
            slot,
            null,
            Ed25519.derivePublicKey(COLD),
            vrf.verificationKey(),
            cert,
            4,
            bytes(0, 32),
            opcert,
            10,
            0);
    return BlockForge.forgeHeader(body, signWith == null ? kes : signWith, kesPeriod);
  }

  private static java.util.Optional<HeaderValidator.HeaderRefusal> check(
      byte[] header, byte[] nonce, Ratio sigma, Ratio f, long kesLen, int maxEvo, boolean absent) {
    return HeaderValidator.check(header, nonce, sigma, f, kesLen, maxEvo, true, null, null, absent);
  }

  private static Refusal why(
      byte[] header, byte[] nonce, Ratio sigma, Ratio f, long kesLen, int maxEvo, boolean absent) {
    return check(header, nonce, sigma, f, kesLen, maxEvo, absent).orElseThrow().reason();
  }

  @Test
  void aValidHeaderHasNoRefusalAndVerifyAgrees() { // +
    byte[] h = header(null, COLD, 0, 0, 5000);
    assertTrue(check(h, NONCE, Ratio.of(1, 1), Ratio.ONE, KES, 62, false).isEmpty());
    assertTrue(HeaderValidator.verify(h, NONCE, Ratio.of(1, 1), Ratio.ONE, KES, 62, true, null, null, false));
  }

  @Test
  void eachRefusalIsNamedAfterTheUpstreamConstructor() { // -
    byte[] ok = header(null, COLD, 0, 0, 5000);
    assertEquals(
        Refusal.VRF_KEY_BAD_PROOF, why(ok, bytes(99, 32), Ratio.of(1, 1), Ratio.ONE, KES, 62, false));
    assertEquals(
        Refusal.VRF_LEADER_VALUE_TOO_BIG, why(ok, NONCE, Ratio.ZERO, Ratio.of(1, 20), KES, 62, false));
    assertEquals(Refusal.VRF_KEY_UNKNOWN, why(ok, NONCE, Ratio.ZERO, Ratio.ONE, KES, 62, true));
    assertEquals(Refusal.BAD_KES_PARAMETERS, why(ok, NONCE, Ratio.ONE, Ratio.ONE, 0, 62, false));
    assertEquals(
        Refusal.MALFORMED,
        check(new byte[] {1, 2, 3}, NONCE, Ratio.ONE, Ratio.ONE, KES, 62, false)
            .orElseThrow()
            .reason());

    // KESBeforeStartOCERT: the opcert starts at period 5, the block is in period 0.
    assertEquals(
        Refusal.KES_BEFORE_START_OCERT,
        why(header(null, COLD, 5, 0, 5000), NONCE, Ratio.ONE, Ratio.ONE, KES, 62, false));
    // KESAfterEndOCERT: block period 1 with a one-evolution window.
    assertEquals(
        Refusal.KES_AFTER_END_OCERT,
        why(header(null, COLD, 0, 0, KES + 7), NONCE, Ratio.ONE, Ratio.ONE, KES, 1, false));
    // InvalidSignatureOCERT: the opcert is signed by another cold key.
    assertEquals(
        Refusal.INVALID_SIGNATURE_OCERT,
        why(
            header(null, bytes(77, Ed25519.SECRET_KEY_SIZE), 0, 0, 5000),
            NONCE,
            Ratio.ONE,
            Ratio.ONE,
            KES,
            62,
            false));
    // InvalidKesSignatureOCERT: signed by a KES key the opcert does not name.
    Sum6Kes.SignKey impostor = Sum6Kes.genKey(bytes(50, Sum6Kes.SEED_SIZE));
    assertEquals(
        Refusal.INVALID_KES_SIGNATURE_OCERT,
        why(header(impostor, COLD, 0, 0, 5000), NONCE, Ratio.ONE, Ratio.ONE, KES, 62, false));
  }

  @Test
  void verifyIsExactlyCheckIsEmpty() { // regression CN77: the boolean contract is unchanged
    byte[] ok = header(null, COLD, 0, 0, 5000);
    for (boolean absent : new boolean[] {false, true}) {
      for (long len : new long[] {KES, 0}) {
        boolean verified =
            HeaderValidator.verify(ok, NONCE, Ratio.ONE, Ratio.ONE, len, 62, true, null, null, absent);
        assertEquals(
            verified,
            check(ok, NONCE, Ratio.ONE, Ratio.ONE, len, 62, absent).isEmpty(),
            "absent=" + absent + " len=" + len);
      }
    }
  }
}
