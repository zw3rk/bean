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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

/**
 * CON19-2: when {@link HeaderMonitor} refuses a header in enforce mode, the refusal must unwind the
 * whole pre-check validation state — the epoch tick (BEAN-AR-20260818-09) <em>and</em> the CONS-10
 * protocol-major observation <em>and</em> the CONS-5 opcert-counter advance — because the refused
 * header is never folded. Otherwise a refused header permanently advances the issuer's counter (a
 * later honest header at the old counter reads as a replay) and the seen major.
 */
final class Regression_con19_2_enforce_refused_header_unwinds_ocert_and_protocol_major {

  private static final byte[] ISSUER = filled(32, 0xAB);

  @Test
  void refusedHeaderUnwindsOcertCounterAndProtocolMajor() {
    // The crypto check fails only for the refused slot; every other header verifies.
    Set<Long> failingSlots = ConcurrentHashMap.newKeySet();
    failingSlots.add(300L);
    HeaderMonitor monitor = monitor(counters(ISSUER, 5), failingSlots);
    monitor.setEnforce(true);

    // Baseline: an honest header at the recorded counter is accepted and observes major 9.
    assertTrue(
        monitor.check(header(100, ISSUER, 5, 9)),
        "an honest header at the recorded counter is accepted");
    assertEquals(9, monitor.maxProtocolMajorSeen());
    PraosNonces preRefusalNonces = monitor.nonces();
    long preRefusalEpoch = monitor.currentEpoch();

    // A header advancing the counter validly (m → m+1) and signalling a higher major, refused by
    // the Praos crypto check — the counter and the major were already mutated ahead of the throw.
    HeaderValidationException refused =
        assertThrows(
            HeaderValidationException.class,
            () -> monitor.check(header(300, ISSUER, 6, 10)),
            "a header failing Praos validation is refused in enforce mode");
    assertEquals(300, refused.slot());

    // The whole pre-check state is restored: the refusal pollutes nothing the next header reads.
    assertEquals(
        preRefusalEpoch, monitor.currentEpoch(), "the epoch tick of the refused header is unwound");
    assertEquals(
        preRefusalNonces, monitor.nonces(), "the nonce tick of the refused header is unwound");
    assertEquals(
        9, monitor.maxProtocolMajorSeen(), "the refused header's signalled major is unwound");
    assertEquals(
        0,
        monitor.ocertViolationCount(),
        "the refusal came from the crypto path, not the counter rule —"
            + " so a valid m+1 advance was live and must have been unwound");

    // The follow-up honest header at the pre-refusal counter is accepted — pre-fix it reads as a
    // replay against the leaked m+1 advance and throws.
    assertTrue(
        monitor.check(header(400, ISSUER, 5, 9)),
        "after the unwind the honest counter is accepted again");
    assertEquals(9, monitor.maxProtocolMajorSeen());
  }

  @Test
  void passedHeaderAdvancesOcertAndAReplayIsRejected() {
    HeaderMonitor monitor = monitor(counters(ISSUER, 5), Set.of());
    monitor.setEnforce(true);

    assertTrue(
        monitor.check(header(100, ISSUER, 6, 9)),
        "a valid m+1 header passes under enforce and advances the counter");

    // The counter is now 6: carrying m-1 is a replayed/rotated-out KES key the network rejects.
    HeaderValidationException replay =
        assertThrows(
            HeaderValidationException.class,
            () -> monitor.check(header(200, ISSUER, 4, 9)),
            "a replayed counter below the advanced baseline is rejected in enforce mode");
    assertEquals(200, replay.slot());
  }

  /**
   * The monitor with a scripted crypto verdict: headers at {@code failingSlots} fail the Praos
   * check (as a live crypto failure would), every other header verifies — including leadership,
   * which the stub answers without consulting σ.
   */
  private static HeaderMonitor monitor(Map<String, Long> ocertCounters, Set<Long> failingSlots) {
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x0E)), // epoch
            Nonce.NEUTRAL, // evolving
            Nonce.NEUTRAL, // candidate
            Nonce.NEUTRAL, // lab
            Nonce.NEUTRAL); // lastEpochBlock
    return new HeaderMonitor(
        nonces,
        0,
        EpochSchedule.forNetwork("preview"),
        distrWith(ISSUER, 1, 100),
        ocertCounters,
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432), // Preview k = 432
        129_600,
        62,
        (raw, nonce, sigma, f, kesPeriod, maxKes, leadership, vrfHash) ->
            !failingSlots.contains(slotOf(raw)));
  }

  /**
   * Reads back the slot the scripted check is refusing. The raw header here is the bare Conway
   * {@code [header_body, kes_sig]} the monitor hands the check — decoding it again only recovers
   * the slot for scripting, never a verdict.
   */
  private static long slotOf(byte[] raw) {
    return com.zw3rk.bean.network.protocols.chainsync.BlockHeader.decodeConway(raw).slot();
  }

  private static PoolDistribution distrWith(byte[] issuerVkey, long num, long den) {
    byte[] poolId = Blake2b.hash224(issuerVkey); // poolId = Blake2b-224(cold vkey)
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(poolId, filled(32, 0x01), num, den, 1_000_000)),
        1_000_000);
  }

  /** The opcert-counter map keyed as the monitor derives it: hex(Blake2b-224(issuer cold vkey)). */
  private static Map<String, Long> counters(byte[] issuerVkey, long counter) {
    return Map.of(HexFormat.of().formatHex(Blake2b.hash224(issuerVkey)), counter);
  }

  /**
   * A Conway header [header_body, kes_sig] with the given slot, issuer, operational-cert counter
   * and protocol major version (other fields filler).
   */
  private static byte[] header(
      long slot, byte[] issuerVkey, long opcertCounter, long protocolMajor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(issuerVkey) // 3 issuer cold vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert [output, proof]
        .writeUInt(4) // 6 block_body_size
        .writeBytes(filled(32, 0x55)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(opcertCounter) // 8 operational_cert: [hot_vkey, counter, kes_period, sigma]
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(protocolMajor)
        .writeUInt(0) // 9 [protocol_version major, minor]
        .writeBytes(filled(448, 0x88)) // body_signature (KES)
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
