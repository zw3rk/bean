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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.PeerHeaderValidator.LeadershipMode;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CON-11 — a header the cheap checks already refuse must not cost full Ed25519 + KES + VRF
 * verification. The opcert-counter verdict (and issuer absence) is known before the crypto chain
 * runs; skipping it keeps the verdict, the tick-restore and the violation record identical while
 * removing the CPU factor a flood of replayed headers buys.
 */
final class Regression_sec_con11_cheap_checks_first {

  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A counting crypto chain: records every invocation, accepts. */
  private static final class CountingCrypto implements PeerHeaderValidator.HeaderCrypto {
    int calls;

    @Override
    public boolean verify(
        byte[] rawHeader,
        byte[] epochNonce,
        com.zw3rk.bean.ledger.conway.Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      calls++;
      return true;
    }
  }

  private static BlockHeader header(long slot, byte[] issuer, long opcert) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot,
        slot,
        new byte[0],
        issuer,
        filled(64, 0x20),
        1L,
        filled(32, 0x44),
        opcert,
        9L,
        0L,
        new byte[] {(byte) slot});
  }

  private static PeerHeaderValidator validator(CountingCrypto crypto, Map<String, Long> counters) {
    return new PeerHeaderValidator(
        new PraosNonces(
            new Nonce(filled(32, 0x01)),
            new Nonce(filled(32, 0x02)),
            new Nonce(filled(32, 0x03)),
            new Nonce(filled(32, 0x04)),
            new Nonce(filled(32, 0x05))),
        0L,
        counters,
        -1L,
        Map.of(),
        TEN_SLOT_EPOCHS,
        2L,
        crypto,
        100);
  }

  @Test
  void anOpcertCounterRejectSkipsTheCryptoChain() {
    CountingCrypto crypto = new CountingCrypto();
    // The pool is at counter 5; this header replays counter 3 — refused by CONS-5.
    PeerHeaderValidator v = validator(crypto, Map.of(HexFormat.of().formatHex(ISSUER_A), 5L));

    assertFalse(v.verify(header(5, ISSUER_A, 3)), "a stale opcert counter is still refused");
    assertEquals(0, crypto.calls, "the crypto chain never ran for the known reject");
  }

  @Test
  void anAdmittedHeaderStillRunsTheCryptoChain() {
    CountingCrypto crypto = new CountingCrypto();
    PeerHeaderValidator v = validator(crypto, Map.of(HexFormat.of().formatHex(ISSUER_A), 5L));

    assertTrue(v.verify(header(5, ISSUER_A, 5)), "counter == m still advances");
    assertEquals(1, crypto.calls, "an admittable header still verifies fully");
    assertTrue(v.verify(header(6, ISSUER_A, 6)), "counter == m+1 still advances");
    assertEquals(2, crypto.calls);
  }

  @Test
  void anAbsentIssuerRefusalStillFlowsThroughTheCryptoChain() {
    // Boundary pin (C26/A2): issuer absence is deliberately NOT skipped — the refusal is
    // implemented inside the crypto chain (`HeaderValidator.verify` refuses before the VRF proof
    // when told `issuerAbsent`), and the threshold must actually be asserted with sigma = 0.
    CountingCrypto crypto = new CountingCrypto();
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            new HashMap<>(),
            0L, // snapshot epoch 0 — the header below is in it, so the distribution is in force
            Map.of(
                HexFormat.of().formatHex(ISSUER_A),
                new PoolDistribution.PoolStake(ISSUER_A, new byte[32], 1, 100, 1)),
            TEN_SLOT_EPOCHS,
            2L,
            crypto,
            100,
            LeadershipMode.ENFORCE,
            com.zw3rk.bean.ledger.conway.Ratio.of(1, 20));

    assertFalse(
        v.verify(header(5, filled(28, 0xB2), 0)),
        "an issuer absent from the in-force distribution is still refused");
    assertEquals(
        1, crypto.calls, "the absent-issuer refusal flows through the crypto chain (C26/A2)");
  }

  @Test
  void aCounterSkipIsStillRefusedWithoutCrypto() {
    CountingCrypto crypto = new CountingCrypto();
    PeerHeaderValidator v = validator(crypto, Map.of(HexFormat.of().formatHex(ISSUER_A), 5L));

    assertFalse(v.verify(header(5, ISSUER_A, 7)), "counter == m+2 is still refused");
    assertEquals(0, crypto.calls, "the crypto chain never ran for the known reject");
  }
}
