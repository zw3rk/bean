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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import org.junit.jupiter.api.Test;

/**
 * NDC-1 gate tooling: the preview and mainnet enacted-PV schedules are vendored, the from-genesis
 * phase-2 replay refuses to run without one, and the soak costs a block whose header advertises a
 * higher major than the enacted one at the ENACTED major.
 *
 * <p>Before this, {@code forNetwork} returned {@code null} for every network but preprod and the
 * replay silently costed under the block-header major: Babbage V2 scripts in the pre-Chang window
 * got cost-model variant B (pv9) instead of A (pv8), producing 139 false HARMFUL and 1,771 false
 * safe-direction findings on preview.
 */
final class Regression_enacted_pv_vendored_schedules {

  /** forEpoch(boundary - 1) == before, forEpoch(boundary) == after. */
  private static void step(EnactedProtocolVersion pv, long boundary, int before, int after) {
    assertEquals(before, pv.forEpoch(boundary - 1), "e" + (boundary - 1) + " enacted PV");
    assertEquals(after, pv.forEpoch(boundary), "e" + boundary + " enacted PV");
  }

  @Test
  void previewBoundariesAtEveryStep() {
    EnactedProtocolVersion pv = EnactedProtocolVersion.forNetwork("preview");
    assertNotNull(pv);
    assertEquals(6, pv.forEpoch(0), "preview starts in Alonzo PV6");
    assertEquals(6, pv.forEpoch(2));
    step(pv, 3, 6, 7); // Babbage (Vasil)
    step(pv, 22, 7, 8); // Valentine
    step(pv, 646, 8, 9); // Chang
    step(pv, 743, 9, 10);
    step(pv, 1291, 10, 11); // vanRossem
    assertEquals(11, pv.forEpoch(1341), "the last captured epoch");
  }

  @Test
  void mainnetBoundariesAtEveryStep() {
    EnactedProtocolVersion pv = EnactedProtocolVersion.forNetwork("mainnet");
    assertNotNull(pv);
    assertEquals(1, pv.forEpoch(0), "Byron");
    assertEquals(1, pv.forEpoch(207));
    step(pv, 208, 1, 2); // Shelley
    step(pv, 236, 2, 3); // Allegra
    step(pv, 251, 3, 4); // Mary
    step(pv, 290, 4, 5); // Alonzo
    step(pv, 298, 5, 6);
    step(pv, 365, 6, 7); // Babbage (Vasil)
    step(pv, 394, 7, 8); // Valentine
    step(pv, 507, 8, 9); // Chang
    step(pv, 537, 9, 10);
    step(pv, 644, 10, 11); // vanRossem
    assertEquals(11, pv.forEpoch(662), "later epochs stay at the last major");
  }

  @Test
  void forSlotUsesTheNetworkEpochSchedule() {
    EpochSchedule preview = EpochSchedule.forNetwork("preview");
    EnactedProtocolVersion pp = EnactedProtocolVersion.forNetwork("preview");
    assertEquals(10, pp.forSlot(preview.firstSlotOf(1290) + 5), "a slot in e1290");
    assertEquals(11, pp.forSlot(preview.firstSlotOf(1291)), "the first slot of e1291");
    EpochSchedule mainnet = EpochSchedule.forNetwork("mainnet");
    EnactedProtocolVersion mp = EnactedProtocolVersion.forNetwork("mainnet");
    assertEquals(10, mp.forSlot(mainnet.firstSlotOf(643) + 5), "a slot in e643");
    assertEquals(11, mp.forSlot(mainnet.firstSlotOf(644)), "the first slot of e644");
  }

  @Test
  void requireForNetworkFailsClosedWithoutASchedule() {
    assertNotNull(EnactedProtocolVersion.requireForNetwork("preview"));
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> EnactedProtocolVersion.requireForNetwork("leios"));
    assertTrue(e.getMessage().contains("'leios'"), e.getMessage());
    assertThrows(
        IllegalArgumentException.class, () -> EnactedProtocolVersion.requireForNetwork(null));
  }

  @Test
  void phase2IsRefusedForANetworkWithoutAScheduleOnBothCostSources() {
    // The EXACT-table and CHAIN-DERIVED branches both pass perEpochCostSource = true.
    String refusal = GenesisReplayMain.phase2Refusal(true, "leios", true);
    assertNotNull(refusal, "no vendored schedule => refuse");
    assertTrue(refusal.contains("'leios'") && refusal.contains("refused"), refusal);
    assertNotNull(GenesisReplayMain.phase2Refusal(true, null, true), "no --network => refuse");
    // Vendored networks, a non-phase-2 run, and the static single-model source are not refused.
    assertNull(GenesisReplayMain.phase2Refusal(true, "preview", true));
    assertNull(GenesisReplayMain.phase2Refusal(true, "mainnet", true));
    assertNull(GenesisReplayMain.phase2Refusal(true, "preprod", true));
    assertNull(GenesisReplayMain.phase2Refusal(false, "leios", true));
    assertNull(GenesisReplayMain.phase2Refusal(true, "leios", false));
  }

  @Test
  void aBlockWhoseHeaderAdvertisesAHigherMajorIsCostedAtTheEnactedMajor() {
    EpochSchedule preview = EpochSchedule.forNetwork("preview");
    EnactedProtocolVersion enacted = EnactedProtocolVersion.forNetwork("preview");
    Phase2GenesisSoak soak =
        new Phase2GenesisSoak(null, slot -> null, enacted::forSlot, null, 0, 0);

    // e371: enacted 8, header advertises 9 (the false-HARMFUL window).
    long e371 = preview.firstSlotOf(371) + 10;
    assertEquals(8, soak.protocolMajorFor(e371, 9), "header 9 ahead of enacted 8 => enacted 8");
    // e1290: enacted 10, header advertises 11 (the false safe-direction window).
    long e1290 = preview.firstSlotOf(1290) + 10;
    assertEquals(10, soak.protocolMajorFor(e1290, 11), "header 11 ahead of enacted 10 => 10");
    // header == enacted: unchanged.
    assertEquals(8, soak.protocolMajorFor(e371, 8));

    assertEquals(
        2, soak.headerDiffersFromEnactedBlocks(), "two of three blocks had header != enacted");
  }
}
