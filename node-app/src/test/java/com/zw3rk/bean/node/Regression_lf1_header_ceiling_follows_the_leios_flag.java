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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * LF1 step 6 (gate G1): without {@code --leios} the protocol-major ceiling the header side accepts
 * is 11, so a ledger that enacts 12 gives the existing {@code ObsoleteNode} refusal on the
 * single-peer monitor (enforce), on every multi-peer validator, and at the producer-spine gate.
 * With the flag, 12 is accepted as before. Fixtures as {@link
 * Regression_k_obsolete_enacted_major_beyond_support_halts}.
 *
 * <p><b>The upstream rule.</b> ouroboros-consensus {@code envelopeCheck} refuses a header whose
 * ledger has enacted a version above the node's {@code maxpv} ({@code ObsoleteNode}), and {@code
 * maxpv} is {@code cardanoProtocolVersion}: 12 under {@code ExperimentalHardForksEnabled}, else 11
 * (cardano-node 11.0.1 {@code cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}). The era
 * windows are the same in both ledger trees ({@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:132-141} at the pin
 * {@code a8202cd7f3}, {@code :131-140} at {@code cardano-ledger-conway-1.22.1.0}).
 */
final class Regression_lf1_header_ceiling_follows_the_leios_flag {

  @AfterEach
  void restoreTheDefault() {
    Era.enableDijkstra(true);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] header(long slot, long protocolMajor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(slot)
        .writeNull()
        .writeBytes(filled(32, 0xAB))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(filled(32, 0x55))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(protocolMajor)
        .writeUInt(0)
        .writeBytes(filled(448, 0x88))
        .toByteArray();
  }

  private static PraosNonces nonces() {
    return new PraosNonces(
        new Nonce(filled(32, 0x0E)), Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
  }

  private static HeaderMonitor monitor(long enactedMajor) {
    HeaderMonitor m =
        new HeaderMonitor(
            nonces(),
            0L,
            EpochSchedule.forNetwork("preview"),
            new PoolDistribution(List.of(), 0L),
            Map.of(),
            Ratio.of(1, 20),
            HeaderMonitor.randomnessStabilisationWindow(432),
            129_600,
            62,
            (raw, eta, sigma, f, spk, mke, lead, vrf) -> true);
    m.setEnforce(true);
    m.setEnactedProtocolMajor(() -> enactedMajor);
    return m;
  }

  private static PeerHeaderValidator peerValidator(long enactedMajor) {
    // CON3-3: an explicitly supplied EMPTY snapshot map is settled and in force, so this ceiling
    // test — whose subject is the protocol-major gate, not leadership — wires no snapshot epoch
    // (-1L, the established "no snapshot in force" test idiom): the header epoch never matches,
    // leadership is skipped exactly as before, and only the major gate judges.
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            nonces(),
            0L,
            Map.of(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            HeaderMonitor.randomnessStabilisationWindow(432),
            (raw, eta, sigma, lead, vrf) -> true,
            432);
    v.setEnactedProtocolMajor(() -> enactedMajor);
    return v;
  }

  /** (−) Without the flag, a ledger that enacts 12 halts the single-peer follow (enforce). */
  @Test
  void withoutTheFlagEnacted12IsObsoleteForTheMonitor() {
    Era.enableDijkstra(false);
    HeaderMonitor m = monitor(12);
    HeaderValidationException e =
        assertThrows(HeaderValidationException.class, () -> m.check(header(100, 12)));
    assertTrue(e.getMessage().contains("ObsoleteNode"), e.getMessage());
    assertTrue(e.getMessage().contains("supported 11"), e.getMessage());
    assertEquals(1, m.obsoleteNodeCount());
  }

  /** (−) Without the flag, every multi-peer validator refuses, and the forge spine refuses 12. */
  @Test
  void withoutTheFlagEnacted12IsRefusedByPeersAndTheForgeSpine() {
    Era.enableDijkstra(false);
    assertFalse(peerValidator(12).verify(BlockHeader.decodeConway(header(100, 12))));
    assertTrue(ProducerWiring.refuseForgeForEnactedMajor(12));
  }

  /** (+) Without the flag, a Conway ledger (enacted 11) is followed exactly as before. */
  @Test
  void withoutTheFlagEnacted11IsAccepted() {
    Era.enableDijkstra(false);
    HeaderMonitor m = monitor(11);
    assertTrue(m.check(header(100, 11)));
    assertEquals(0, m.obsoleteNodeCount());
    assertTrue(peerValidator(11).verify(BlockHeader.decodeConway(header(100, 11))));
    assertFalse(ProducerWiring.refuseForgeForEnactedMajor(11));
  }

  /** (+) With the flag, the live magic-164 state (enacted 12) is accepted as before. */
  @Test
  void withTheFlagEnacted12IsAccepted() {
    Era.enableDijkstra(true);
    HeaderMonitor m = monitor(12);
    assertTrue(m.check(header(100, 12)));
    assertEquals(0, m.obsoleteNodeCount());
    assertTrue(peerValidator(12).verify(BlockHeader.decodeConway(header(100, 12))));
    assertFalse(ProducerWiring.refuseForgeForEnactedMajor(12));
  }
}
