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

import com.zw3rk.bean.consensus.HeaderSlotBound;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CON-2 — the per-peer validator refuses a header from beyond the wall-clock ceiling before the
 * epoch tick and before any crypto: a pre-mined future chain must never enter the candidate
 * fragment (it would win selection over the real-time canonical chain) nor evolve the validator's
 * nonce. The refusal is not a peer violation (it may be our own clock that disagrees) — counted,
 * logged, never a {@code HEADER_CRYPTO} record.
 */
final class Regression_sec_con2_peer_wallclock_ceiling {

  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final long WALL_CLOCK = 10_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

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

  private static BlockHeader header(long slot) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot,
        slot,
        new byte[0],
        ISSUER_A,
        filled(64, 0x20),
        1L,
        filled(32, 0x44),
        0L,
        9L,
        0L,
        new byte[] {(byte) slot, (byte) (slot >> 8)});
  }

  private static PeerHeaderValidator validator(CountingCrypto crypto) {
    PeerHeaderValidator v =
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            Map.of(),
            -1L,
            Map.of(),
            TEN_SLOT_EPOCHS,
            2L,
            crypto,
            100);
    v.setWallClockSlot(() -> WALL_CLOCK);
    return v;
  }

  @Test
  void aPremineBeyondTheCeilingIsRefusedUnexamined() {
    CountingCrypto crypto = new CountingCrypto();
    PeerHeaderValidator v = validator(crypto);

    long future = WALL_CLOCK + HeaderSlotBound.MAX_FUTURE_SLOT_SKEW + 1;
    assertFalse(v.verify(header(future)), "a pre-mined future header is refused");
    assertEquals(0, crypto.calls, "no crypto ran for the refused header");
    assertEquals(1L, v.futureSlotCount(), "the refusal is counted");
    // The validator's nonce must not have evolved to the future header's epoch.
    assertEquals(0L, v.currentEpoch(), "no epoch evolution for a refused header");
  }

  @Test
  void aHeaderAtTheCeilingStillVerifies() {
    CountingCrypto crypto = new CountingCrypto();
    PeerHeaderValidator v = validator(crypto);

    long atCeiling = WALL_CLOCK + HeaderSlotBound.MAX_FUTURE_SLOT_SKEW;
    assertTrue(v.verify(header(atCeiling)), "a header at the ceiling still verifies");
    assertEquals(1, crypto.calls);
    assertEquals(0L, v.futureSlotCount());
  }

  @Test
  void withoutAClockTheCeilingFailsOpen() {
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
            Map.of(),
            -1L,
            Map.of(),
            TEN_SLOT_EPOCHS,
            2L,
            crypto,
            100);
    // No setWallClockSlot: today's acceptance is preserved.
    assertTrue(
        v.verify(header(WALL_CLOCK + HeaderSlotBound.MAX_FUTURE_SLOT_SKEW + 1_000)),
        "an unwired clock keeps today's acceptance");
    assertEquals(1, crypto.calls);
  }
}
