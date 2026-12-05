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

import com.zw3rk.bean.consensus.HeaderValidator.HeaderPhase;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.EnumMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The header sub-check probe: a forged valid header verifies with the probe installed, every
 * sub-check is attributed to its phase, the phases sum to at most the verify wall, and the
 * verdicts are identical with the probe cleared.
 */
final class HeaderValidatorProbeTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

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
  void probeAttributesEverySubCheckWithoutChangingTheVerdict() {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    long slot = 5000;
    byte[] nonce = bytes(4, 32);
    byte[] header = forge(kes, kesVkey, coldSecret, vrf, slot, nonce);

    Map<HeaderPhase, Long> nanos = new EnumMap<>(HeaderPhase.class);
    HeaderValidator.setProbe((phase, n) -> nanos.merge(phase, n, Long::sum));
    boolean accepted;
    long wallStart = System.nanoTime();
    try {
      accepted =
          HeaderValidator.verify(header, nonce, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD);
    } finally {
      HeaderValidator.setProbe(null);
    }
    long wall = System.nanoTime() - wallStart;
    assertTrue(accepted, "a fully consistent header verifies with the probe installed");

    for (HeaderPhase phase : HeaderPhase.values()) {
      assertTrue(
          nanos.getOrDefault(phase, 0L) > 0,
          "phase " + phase + " recorded, got: " + nanos);
    }
    long sum = nanos.values().stream().mapToLong(Long::longValue).sum();
    assertTrue(
        sum <= wall,
        "sequential sub-checks sum " + sum + " ns within the verify wall " + wall + " ns");

    // Control: the same header verifies the same way with the probe cleared.
    assertTrue(
        HeaderValidator.verify(header, nonce, Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD),
        "the verdict is identical with the probe cleared");

    // A tampered header is still rejected with the probe installed (the probe changes no
    // verdict on the reject path either).
    Map<HeaderPhase, Long> rejected = new EnumMap<>(HeaderPhase.class);
    HeaderValidator.setProbe((phase, n) -> rejected.merge(phase, n, Long::sum));
    boolean tamperedAccepted;
    try {
      tamperedAccepted =
          HeaderValidator.verify(
              header, bytes(99, 32), Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD);
    } finally {
      HeaderValidator.setProbe(null);
    }
    assertEquals(false, tamperedAccepted, "a wrong-nonce header is still rejected");
    assertTrue(
        rejected.getOrDefault(HeaderPhase.DECODE, 0L) > 0, "decode ran: " + rejected);
    assertTrue(rejected.getOrDefault(HeaderPhase.LEADER, 0L) == 0, "leader never ran: " + rejected);
  }
}
