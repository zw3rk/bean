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
 * ZD12: {@code HeaderMonitor.check} refused a header beyond the wall-clock ceiling (CON-2) in
 * enforce mode by returning {@code false}, but the single-peer follow discards that boolean and
 * adopts the block, so the block joined the chain while its VRF output was never folded and η
 * diverged from bean's own chain. Every other enforce refusal throws "so the follow loop halts
 * before adopting"; this one now does too. Upstream disconnects a peer serving a header beyond the
 * clock skew (ouroboros-consensus {@code InFutureCheck.hs:115-168}, {@code
 * FarFutureHeaderException}); the 300-slot bound here is strictly looser.
 */
final class Regression_zd12_enforce_future_slot_header_is_refused_by_throw {

  private static final long WALL_CLOCK_SLOT = 1_000L;
  private static final long FUTURE_SKEW = HeaderSlotBound.MAX_FUTURE_SLOT_SKEW;
  private static final long FUTURE_SLOT = WALL_CLOCK_SLOT + FUTURE_SKEW + 1;

  @Test
  void enforceModeThrowsForAHeaderBeyondTheWallClockCeilingAndFoldsNothing() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(distrWith(issuer));
    m.setEnforce(true);
    m.setWallClockSlot(() -> WALL_CLOCK_SLOT);
    PraosNonces before = m.nonces();

    HeaderValidationException e =
        assertThrows(
            HeaderValidationException.class, () -> m.check(header(FUTURE_SLOT, issuer)));

    assertTrue(e.getMessage().contains("CON-2"), e.getMessage());
    assertEquals(1L, m.futureSlotCount(), "the refusal is counted");
    assertEquals(before, m.nonces(), "the nonce is untouched: nothing was folded");
    assertEquals(0L, m.currentEpoch());
  }

  @Test
  void monitorModeStillProcessesAFutureHeaderAndDoesNotThrow() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(distrWith(issuer));
    m.setWallClockSlot(() -> WALL_CLOCK_SLOT);

    m.check(header(FUTURE_SLOT, issuer)); // must not throw: the adopted chain is followed

    assertEquals(1L, m.futureSlotCount(), "it is counted");
  }

  @Test
  void enforceModeDoesNotRefuseATimelyHeaderForTheWallClockReason() {
    byte[] issuer = filled(32, 0xAB);
    HeaderMonitor m = monitor(distrWith(issuer));
    m.setEnforce(true);
    m.setWallClockSlot(() -> WALL_CLOCK_SLOT);

    try {
      m.check(header(WALL_CLOCK_SLOT + HeaderSlotBound.MAX_FUTURE_SLOT_SKEW, issuer));
    } catch (HeaderValidationException other) {
      // The filler header may fail its crypto; only the CON-2 reason would be a regression.
      assertFalse(other.getMessage().contains("CON-2"), other.getMessage());
    }

    assertEquals(0L, m.futureSlotCount(), "exactly at the ceiling is timely");
  }

  // ---- fixtures (as in Regression_ar20260818_01_header_monitor_far_future_slot) --------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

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
    byte[] poolId = Blake2b.hash224(issuerVkey);
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(poolId, filled(32, 0x01), 1, 100, 1_000_000)),
        1_000_000);
  }

  private static HeaderMonitor monitor(PoolDistribution distr) {
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x0E)), Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
    return new HeaderMonitor(
        nonces,
        0,
        EpochSchedule.forNetwork("preview"),
        distr,
        Map.of(),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432),
        129_600,
        62);
  }
}
