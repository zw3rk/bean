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
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>K-OBSOLETE</b> (2026-09-21 adversarial review): {@code
 * HeaderMonitor.MAX_SUPPORTED_PROTOCOL_MAJOR} was a compiled 11 while bean forges major 12 on
 * magic-164, and nothing on the accept side halted when the chain ENACTED a major bean does not
 * support.
 *
 * <p>Upstream is ouroboros-consensus {@code envelopeCheck} ({@code
 * Shelley/Protocol/EnvelopeChecks.hs}): {@code unless (ehvProtVer <= maxpv) $ throwError $
 * ObsoleteNode ehvProtVer maxpv}, where {@code ehvProtVer} is the protocol version of the ticked
 * ledger the header extends (the enacted one, never the header's own signalled field) and {@code
 * maxpv} is the node's {@code cardanoProtocolVersion} — the same value it stamps into the headers
 * it forges. bean's analogue: the max is the top of the last forgeable era (12), and an enacted
 * major above it refuses every header in enforce mode.
 *
 * <p>The live magic-164 producer runs at enacted major 12. The (+) arms pin that 12 is accepted
 * (and that a header only signalling 13 over enacted 12 is still accepted, CONS-10); the forge side
 * of 12 is pinned by {@code Regression_a_era_forge_refuses_an_unforgeable_major} and {@code
 * ProducerWiringTest}.
 */
final class Regression_k_obsolete_enacted_major_beyond_support_halts {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway header at {@code slot} with the given signalled protocol major (fields filler). */
  private static byte[] header(long slot, long protocolMajor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // block_number
        .writeUInt(slot)
        .writeNull() // prev_hash
        .writeBytes(filled(32, 0xAB)) // issuer cold vkey
        .writeBytes(filled(32, 0x22)) // vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // vrf_cert
        .writeUInt(4) // block_body_size
        .writeBytes(filled(32, 0x55)) // block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(0) // operational_cert counter
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(protocolMajor)
        .writeUInt(0) // protocol_version
        .writeBytes(filled(448, 0x88)) // KES signature
        .toByteArray();
  }

  private static PraosNonces nonces() {
    return new PraosNonces(
        new Nonce(filled(32, 0x0E)), Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
  }

  /** A header monitor whose Praos crypto always passes, so only the envelope check can refuse. */
  private static HeaderMonitor monitor(boolean enforce, long enactedMajor) {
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
    m.setEnforce(enforce);
    m.setEnactedProtocolMajor(() -> enactedMajor);
    return m;
  }

  /**
   * A multi-peer validator whose Praos crypto always passes. CON3-3: an explicitly supplied EMPTY
   * snapshot map is settled and in force, so this ceiling test — whose subject is the obsolescence
   * gate, not leadership — wires no snapshot epoch (-1L): leadership is skipped exactly as before,
   * and only the major gate judges.
   */
  private static PeerHeaderValidator peerValidator(long enactedMajor) {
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

  /**
   * (−) The supported max is the major bean forges (12, Dijkstra's top), one value as upstream's
   * {@code MaxMajorProtVer}. Red before the fix: {@code expected: <12> but was: <11>}.
   */
  @Test
  void theSupportedMaxIsTheMajorBeanForges() {
    assertEquals(12L, HeaderMonitor.MAX_SUPPORTED_PROTOCOL_MAJOR);
    assertEquals(Era.highestForgeableProtocolMajor(), HeaderMonitor.MAX_SUPPORTED_PROTOCOL_MAJOR);
  }

  /** (+) The live magic-164 state: enacted 12, headers at 12 — accepted under enforce. */
  @Test
  void enactedMajor12IsAccepted() {
    HeaderMonitor m = monitor(true, 12);
    assertTrue(m.check(header(100, 12)), "enacted 12 is bean's own era: the header validates");
    assertEquals(0, m.obsoleteNodeCount());
    assertTrue(peerValidator(12).verify(BlockHeader.decodeConway(header(100, 12))));
  }

  /** (+) CONS-10: a header SIGNALLING 13 over enacted 12 is hard-fork voting, not obsolescence. */
  @Test
  void aSignalledMajorAboveTheMaxIsNotObsolescence() {
    HeaderMonitor m = monitor(true, 12);
    assertTrue(m.check(header(100, 13)));
    assertEquals(0, m.obsoleteNodeCount());
    assertTrue(peerValidator(12).verify(BlockHeader.decodeConway(header(100, 13))));
  }

  /** (−) Enacted 13 (beyond support): enforce refuses the header, halting the follow. */
  @Test
  void enactedMajorAboveTheMaxHaltsUnderEnforce() {
    HeaderMonitor m = monitor(true, 13);
    HeaderValidationException e =
        assertThrows(HeaderValidationException.class, () -> m.check(header(100, 12)));
    assertTrue(e.getMessage().contains("ObsoleteNode"), e.getMessage());
    assertEquals(1, m.obsoleteNodeCount());
  }

  /** (−) The multi-peer validator refuses every header once the enacted major is unsupported. */
  @Test
  void enactedMajorAboveTheMaxIsRefusedByEveryPeerValidator() {
    assertFalse(peerValidator(13).verify(BlockHeader.decodeConway(header(100, 12))));
  }

  /** Monitor mode reports the obsolescence but keeps following, like every monitor-mode check. */
  @Test
  void monitorModeCountsButDoesNotHalt() {
    HeaderMonitor m = monitor(false, 13);
    m.check(header(100, 12));
    assertEquals(1, m.obsoleteNodeCount());
  }

  /** (+) An unreadable enacted major is not evidence of a hard fork: nothing is refused. */
  @Test
  void anUnreadableEnactedMajorRefusesNothing() {
    HeaderMonitor m = monitor(true, 0);
    m.setEnactedProtocolMajor(
        () -> {
          throw new IllegalStateException("no served pparams");
        });
    assertTrue(m.check(header(100, 12)));
    assertEquals(-1L, m.enactedProtocolMajor());
    assertEquals(0, m.obsoleteNodeCount());
  }
}
