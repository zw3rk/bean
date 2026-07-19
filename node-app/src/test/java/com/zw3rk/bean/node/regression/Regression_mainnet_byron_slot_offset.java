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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.node.FullNodeMain;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * Mainnet forge/leadership wall-clock: the 1-second {@link SlotClock} anchor must count the
 * 208-epoch Byron prefix (208 × 21,600 = 4,492,800 slots at 20s) as 4,492,800 virtual 1s slots, so
 * the Shelley transition {@code 2020-07-29T21:44:51Z} (posix 1,596,059,091) is absolute slot
 * <b>4,492,800</b> — the same virtual-anchor fold preprod uses (see {@link
 * Regression_preprod_byron_slot_offset}). Anchor = 1,596,059,091 − 4,492,800 = 1,591,566,291
 * ({@code 2020-06-07T21:44:51Z}); valid for every Shelley-era slot, which is all the
 * forge/mempool/leadership loops ever evaluate.
 *
 * <p>While {@link FullNodeMain#networkSystemStart} was empty for mainnet, {@code --producer}
 * refused to start (ProducerWiring "no system start configured"), the Praos HeaderMonitor never
 * armed, and mempool validity judging fell back to tip-slot.
 *
 * <p>Golden oracle: the ZW3RK pool's real cncli leadership schedule for 2026-07 — five slots whose
 * wall-clock times are ground truth from a stock cardano-node on mainnet.
 */
final class Regression_mainnet_byron_slot_offset {

  private static final long MAINNET_MAGIC = 764_824_073L;

  /** The forge clock exactly as ProducerWiring/FullNodeMain build it from the network anchor. */
  private static SlotClock forgeClock() {
    return new SlotClock(
        FullNodeMain.networkSystemStart(MAINNET_MAGIC).orElseThrow(), Duration.ofSeconds(1));
  }

  @Test
  void mainnetShelleyTransitionIsAbsoluteSlot4492800_not0() {
    // 208 Byron epochs precede Shelley → 2020-07-29T21:44:51Z is absolute slot 4,492,800.
    assertEquals(
        4_492_800L,
        forgeClock().slotAt(Instant.parse("2020-07-29T21:44:51Z")),
        "mainnet forge clock must include the 4,492,800 Byron-prefix slots");
  }

  @Test
  void cncliLeadershipScheduleRoundTripsExactly() {
    // ZW3RK mainnet leadership schedule (cncli, 2026-07): slot ↔ wall-clock, both directions.
    long[] slots = {192_908_848L, 192_909_203L, 193_106_272L, 193_108_871L, 193_205_326L};
    String[] times = {
      "2026-07-19T15:32:19Z",
      "2026-07-19T15:38:14Z",
      "2026-07-21T22:22:43Z",
      "2026-07-21T23:06:02Z",
      "2026-07-23T01:53:37Z"
    };
    SlotClock clock = forgeClock();
    for (int i = 0; i < slots.length; i++) {
      Instant t = Instant.parse(times[i]);
      assertEquals(slots[i], clock.slotAt(t), "slotAt(" + times[i] + ")");
      assertEquals(t, clock.startOf(slots[i]), "startOf(" + slots[i] + ")");
    }
  }

  @Test
  void mainnetForgeClockMatchesTheLedgerSlotTimeModel() {
    // Cross-check against the canonical Byron-aware ledger mapping (SlotTime.forNetwork) at the
    // Shelley boundary, just after it, and two live leadership slots.
    SlotTime ledger = SlotTime.forNetwork("mainnet");
    SlotClock forge = forgeClock();
    for (long slot : new long[] {4_492_800L, 4_492_801L, 192_908_848L, 193_205_326L}) {
      assertEquals(
          ledger.posixMillis(slot),
          forge.startOf(slot).toEpochMilli(),
          "forge begin-of-slot time must equal SlotTime for slot " + slot);
    }
  }
}
