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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.SlotClock;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Pins the bean-index epoch clock to the existing owner-neutral ledger clock DTO. */
final class EpochTimeSlotClockParityTest {

  private static final Instant MAINNET_START = Instant.parse("2017-09-23T21:44:51Z");
  private static final long SHELLEY_FIRST_SLOT = 4_492_800L;

  @Test
  void uniformClockPreservesTheExistingEpochTimeSurface() {
    SlotClock clock =
        new SlotClock(Instant.parse("2022-10-25T00:00:00Z").toEpochMilli(), 0L, 1_000L, 1_000L);
    EpochTime epochTime = new EpochTime(clock, epoch -> Math.multiplyExact(epoch, 86_400L));

    assertEquals(clock, epochTime.clock());
    assertEquals(Instant.parse("2022-10-25T00:00:00Z"), epochTime.systemStart());
    assertEquals(Instant.parse("2022-10-25T00:00:01Z"), epochTime.at(1L));
    assertEquals(Instant.parse("2022-10-26T00:00:00Z"), epochTime.startOf(1L));
    assertEquals(epochTime.startOf(2L), epochTime.endOf(1L));
    assertEquals(1_000L, epochTime.slotLengthMillis());
  }

  @Test
  void byronPrefixAndShelleyBoundaryRemainByteForByteTimeEquivalent() {
    SlotClock clock =
        new SlotClock(MAINNET_START.toEpochMilli(), SHELLEY_FIRST_SLOT, 20_000L, 1_000L);
    EpochTime epochTime = new EpochTime(clock, EpochSlots.forNetwork("mainnet"));

    assertEquals(
        Instant.parse("2017-09-28T21:44:51Z"),
        epochTime.at(21_600L),
        "Byron slots retain their 20-second duration");
    assertEquals(
        Instant.parse("2020-07-29T21:44:51Z"),
        epochTime.at(SHELLEY_FIRST_SLOT),
        "the Shelley boundary instant is unchanged");
    assertEquals(
        Instant.parse("2020-07-29T22:44:51Z"),
        epochTime.at(SHELLEY_FIRST_SLOT + 3_600L),
        "Shelley slots retain their one-second duration");
    assertEquals(Instant.parse("2017-09-23T21:44:51Z"), epochTime.startOf(0L));
    assertEquals(Instant.parse("2020-07-29T21:44:51Z"), epochTime.startOf(208L));
    assertEquals(Instant.parse("2020-08-03T21:44:51Z"), epochTime.startOf(209L));
  }
}
