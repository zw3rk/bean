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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.ForgeService;
import org.junit.jupiter.api.Test;

/**
 * Regression for #104 (RCA: lode/research/consensus/forge-missed-slots.md): the producer
 * <em>silently</em> missed pool JAVA8's uncontested leader slot <b>115454646</b> on Preview — slot
 * empty on-chain, no {@code forge-metrics} row, no log. Root cause: the #101 fork-choice fix put a
 * blocking chain-adopt ({@code adoptBestNow} → {@code selectAndMaybeSwitch}, a BlockFetch under
 * {@code selectionMonitor}) on the forge thread; under 20-pool contention it stalled the loop
 * &gt;1&nbsp;s, and {@link ForgeService}'s consume-on-tick design then <em>leaped</em> {@code
 * lastSlot} forward — never evaluating leadership for the slots in the gap.
 *
 * <p>The live trace: the last block was at slot 115454645, and the loop next ran at 115454649 (the
 * network's next block by a different pool), leaping JAVA8's leader slot 115454646 (and 647, 648).
 * Pre-#104, that gap produced no observable signal at all. Now {@link ForgeService#slotsLeaped}
 * counts it, so a missed leader slot is never silent again. (The deeper fix — taking adopt off the
 * forge critical path — removes the stall that causes the leap; this pins the detection half.)
 */
final class Regression_104_forge_loop_leaped_leader_slot {

  @Test
  void leapingPastTheUncontestedLeaderSlotIsDetected() {
    long lastBlockSlot = 115_454_645L; // the block before JAVA8's leader slot
    long resumedAtSlot = 115_454_649L; // the network's next block — the loop's next tick

    long leaped = ForgeService.slotsLeaped(lastBlockSlot, resumedAtSlot);

    // Slots 115454646 (JAVA8's leader slot), 647, 648 were leaped past un-evaluated.
    assertEquals(3, leaped, "the 3-slot leap that swallowed JAVA8's leader slot is now counted");
    assertTrue(
        leaped > 0,
        "a missed leader slot is observable, not silent (pre-#104 it returned nothing)");
  }
}
