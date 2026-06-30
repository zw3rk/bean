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
 * Regression: the preprod forge/mempool/leadership wall-clock must count the Byron-prefix slots.
 *
 * <p>Preprod has 4 Byron epochs (21,600 slots each = 86,400 slots, at 20s) before Shelley, so its
 * Shelley-transition instant {@code 2022-06-21T00:00:00Z} is absolute slot <b>86,400</b> — NOT slot
 * 0. The forge loop's "current slot" comes from a single linear 1-second {@link SlotClock} anchored
 * at {@link FullNodeMain#networkSystemStart}. While that anchor was the Shelley-transition instant
 * treated as slot 0, every computed slot ran 86,400 too low; the caught-up gate ({@code netTip =
 * min(networkTip, wallClockSlot)}) then sat permanently below bean's own adopted tip and vetoed
 * <em>every</em> leader slot — preprod forged 0 blocks (observed live: tip "behind wall-clock
 * -86,396s"; the leadership {@code .ics} times skewed +24h, since slot→time inverts the same error).
 *
 * <p>Bean already models the Byron prefix correctly in {@link SlotTime#forNetwork} (preprod
 * {@code shelleyFirstSlot=86,400}) and {@code EpochSchedule} ("4 Byron epochs, Shelley from slot
 * 86,400"); this pins the forge clock to the same absolute-slot mapping. Preview has no Byron era,
 * so its anchor genuinely is slot 0 and is unaffected.
 */
final class Regression_preprod_byron_slot_offset {

  private static final Duration ONE_SECOND = Duration.ofSeconds(1);
  private static final long PREPROD_MAGIC = 1L;
  private static final long PREVIEW_MAGIC = 2L;

  /** The forge clock exactly as ProducerWiring/FullNodeMain build it from the network anchor. */
  private static SlotClock forgeClock(long magic) {
    return new SlotClock(FullNodeMain.networkSystemStart(magic).orElseThrow(), ONE_SECOND);
  }

  @Test
  void preprodShelleyTransitionIsAbsoluteSlot86400_not0() {
    // 4 Byron epochs precede Shelley → 2022-06-21T00:00:00Z is absolute slot 86,400, not 0.
    assertEquals(
        86_400L,
        forgeClock(PREPROD_MAGIC).slotAt(Instant.parse("2022-06-21T00:00:00Z")),
        "preprod forge clock must include the 86,400 Byron-prefix slots (else it skips every leader"
            + " slot and forges nothing)");
  }

  @Test
  void preprodForgeClockMatchesTheLedgerSlotTimeModel() {
    // Cross-check the begin-of-slot wall time against the canonical Byron-aware ledger mapping
    // (SlotTime), at the Shelley boundary, just after it, the EpochSchedule-verified epoch-293
    // anchor, and a recent live tip slot.
    SlotTime ledger = SlotTime.forNetwork("preprod");
    SlotClock forge = forgeClock(PREPROD_MAGIC);
    for (long slot : new long[] {86_400L, 86_401L, 125_082_980L, 127_108_466L}) {
      assertEquals(
          ledger.posixMillis(slot),
          forge.startOf(slot).toEpochMilli(),
          "forge begin-of-slot time must equal SlotTime for slot " + slot);
    }
  }

  @Test
  void previewHasNoByronPrefixAndIsUnchanged() {
    SlotClock preview = forgeClock(PREVIEW_MAGIC);
    assertEquals(0L, preview.slotAt(Instant.parse("2022-10-25T00:00:00Z")));
    assertEquals(42L, preview.slotAt(Instant.parse("2022-10-25T00:00:42Z")));
  }
}
