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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.HeaderSlotBound;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-01, the single-peer half — {@code HeaderMonitor.check} must refuse an
 * implausibly-far-future slot BEFORE it evolves the maintained nonce.
 *
 * <p>The multi-peer follow path was fixed in {@code CandidateFragment.extend}, but the single-peer
 * follower calls this monitor directly and does not go through a fragment, so it kept the identical
 * unbounded {@code while (currentEpoch < epoch)} loop ahead of every crypto check.
 *
 * <p>The damage here is not only the pre-authentication CPU spin the finding names. This loop
 * <em>mutates</em> the maintained nonce and this path has no undo log (unlike {@code
 * PeerHeaderValidator.verify}, which snapshots for one), so a single far-future header leaves η many
 * epochs ahead permanently, and every subsequent legitimate header is then scored against the wrong
 * epoch nonce. That is what these tests assert on: not a duration, but that the nonce and epoch are
 * <em>untouched</em>.
 *
 * <p>The refusal is deliberately not a throw and not a divergence — see the guard's comment in
 * {@code check}. A throw would let one crafted header halt the follow loop, which is a strictly
 * better outcome for the attacker than the CPU cost being fixed.
 */
final class Regression_ar20260818_01_header_monitor_far_future_slot {

  /** Preview: 86 400-slot epochs from slot 0, so epochOf(slot) == slot / 86 400. */
  private static final long EPOCH_LENGTH = 86_400L;

  @Test
  void aFarFutureSlotIsRefusedAndLeavesTheNonceAndEpochUntouched() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer));

    // Establish an authoritative reference slot: this header is folded, so lastFoldedSlot == 100.
    m.check(header(100, issuer));
    PraosNonces before = m.nonces();
    long epochBefore = m.currentEpoch();
    assertEquals(0L, epochBefore, "slot 100 is epoch 0 on an 86 400-slot schedule");

    // One slot beyond the advance bound. Deliberately not 2^62: the point is to be REFUSED, and a
    // slot that merely takes ~50 ticks pre-fix keeps this test fast while still proving the guard
    // fires. (2^62 would have made the pre-fix run effectively non-terminating rather than red.)
    long farFuture = 100 + HeaderSlotBound.MAX_SLOT_ADVANCE + 1;
    assertFalse(m.check(header(farFuture, issuer)), "an implausible slot is not validated");

    assertEquals(
        epochBefore,
        m.currentEpoch(),
        "the epoch must NOT have advanced — pre-fix this ticked to epoch "
            + (farFuture / EPOCH_LENGTH)
            + " and corrupted η for every later header");
    assertEquals(before, m.nonces(), "no part of the maintained nonce may change");
    assertEquals(1L, m.implausibleSlots(), "the refusal is counted");
  }

  @Test
  void aGapOfExactlyTheAdvanceBoundIsStillProcessed() {
    // The over-rejection direction. A refused header the network accepted is a chain split, so the
    // boundary itself must be admitted and must still evolve the nonce normally.
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer));
    m.check(header(100, issuer));

    long atBound = 100 + HeaderSlotBound.MAX_SLOT_ADVANCE;
    m.check(header(atBound, issuer));

    assertEquals(0L, m.implausibleSlots(), "a gap of exactly the bound is not a refusal");
    assertEquals(
        atBound / EPOCH_LENGTH,
        m.currentEpoch(),
        "and it is processed normally: the nonce evolved to its epoch");
  }

  @Test
  void aFreshMonitorStillAcceptsALiveScaleSlotOffItsSnapshot() {
    // With nothing folded yet there is no reference slot, so only the absolute ceiling applies. A
    // monitor starting from a snapshot receives a header at a real live slot, and refusing that would
    // break every start — this is the case a naive `slot - lastFoldedSlot` bound (lastFoldedSlot ==
    // Long.MIN_VALUE) gets wrong in one direction and an unclamped subtraction gets wrong in the
    // other.
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer));

    long liveScaleSlot = 170_000_000L; // mainnet's 2026 scale
    m.check(header(liveScaleSlot, issuer));

    assertEquals(0L, m.implausibleSlots(), "a live-scale first header must not be refused");
    assertEquals(
        liveScaleSlot / EPOCH_LENGTH, m.currentEpoch(), "it is processed and the nonce evolves");
  }

  @Test
  void aFreshMonitorRefusesASlotAboveTheAbsoluteCeiling() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer));
    PraosNonces before = m.nonces();

    assertFalse(
        m.check(header(HeaderSlotBound.MAX_HEADER_SLOT + 1, issuer)),
        "above the ceiling is refused even with no reference slot");
    assertEquals(0L, m.currentEpoch(), "the epoch must not have advanced");
    assertEquals(before, m.nonces(), "the nonce must be untouched");
    assertEquals(1L, m.implausibleSlots(), "the refusal is counted");
  }

  @Test
  void repeatedFarFutureHeadersAreCountedAndNeverEvolveTheNonce() {
    // The attack is cheap to repeat, so the guard has to hold across a flood rather than only on the
    // first header (an early version that logged unconditionally would also spam stderr per header).
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(0, distrWith(issuer));
    m.check(header(100, issuer));
    PraosNonces before = m.nonces();

    for (int i = 1; i <= 50; i++) {
      assertFalse(
          m.check(header(100 + HeaderSlotBound.MAX_SLOT_ADVANCE + i, issuer)),
          "every implausible header is refused");
    }

    assertEquals(50L, m.implausibleSlots(), "each refusal is counted");
    assertEquals(0L, m.currentEpoch(), "the epoch never advanced");
    assertEquals(before, m.nonces(), "the nonce never changed");
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway header [header_body, kes_sig] at {@code slot}; other fields filler. */
  private static byte[] header(long slot, byte[] issuerVkey) {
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
        .writeUInt(0) // 8 operational_cert [hot_vkey, counter, kes_period, sigma]
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version major, minor]
        .writeBytes(filled(448, 0x88)) // body_signature (KES)
        .toByteArray();
  }

  private static PoolDistribution distrWith(byte[] issuerVkey) {
    byte[] poolId = Blake2b.hash224(issuerVkey); // poolId = Blake2b-224(cold vkey)
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(poolId, filled(32, 0x01), 1, 100, 1_000_000)),
        1_000_000);
  }

  private static HeaderMonitor monitor(long snapshotEpoch, PoolDistribution distr) {
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x0E)), Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
    return new HeaderMonitor(
        nonces,
        snapshotEpoch,
        EpochSchedule.forNetwork("preview"),
        distr,
        Map.of(),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432),
        129_600,
        62);
  }
}
