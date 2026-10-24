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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Slot→epoch conversion for the per-network epoch schedules driving the governance trigger. */
final class EpochScheduleTest {

  @Test
  void preprodMatchesTheRealE293Snapshot() {
    EpochSchedule preprod = EpochSchedule.forNetwork("preprod");
    // The PreProd e293 snapshot's chain point is slot 125082980 in epoch 293 — the anchor that
    // validates the Byron (4 epochs, slots 0..86399) + Shelley (from slot 86400 = epoch 4, 432000)
    // schedule. This exact correspondence is the basis for the trigger's self-check.
    assertEquals(293, preprod.epochOf(125_082_980L), "snapshot slot maps to nesEL");
    assertTrue(preprod.agreesWith(125_082_980L, 293), "schedule agrees with the snapshot");
    assertFalse(preprod.agreesWith(125_082_980L, 294), "a wrong nesEL is rejected");
  }

  @Test
  void preprodEpochBoundaries() {
    EpochSchedule preprod = EpochSchedule.forNetwork("preprod");
    // Byron prefix: 21600-slot epochs.
    assertEquals(0, preprod.epochOf(0));
    assertEquals(0, preprod.epochOf(21_599));
    assertEquals(1, preprod.epochOf(21_600));
    assertEquals(3, preprod.epochOf(86_399), "last Byron slot");
    // Shelley onward: slot 86400 starts epoch 4; 432000-slot epochs.
    assertEquals(4, preprod.epochOf(86_400), "first Shelley slot");
    assertEquals(4, preprod.epochOf(86_400 + 432_000 - 1), "last slot of epoch 4");
    assertEquals(5, preprod.epochOf(86_400 + 432_000), "first slot of epoch 5");
    // Epoch 293 starts at 86400 + 289*432000 = 124934400; the 293→294 boundary is 125366400.
    assertEquals(293, preprod.epochOf(124_934_400L), "first slot of epoch 293");
    assertEquals(293, preprod.epochOf(125_366_399L), "last slot of epoch 293");
    assertEquals(294, preprod.epochOf(125_366_400L), "first slot of epoch 294 — the fork boundary");
  }

  @Test
  void previewHasNoByronPrefix() {
    EpochSchedule preview = EpochSchedule.forNetwork("preview");
    assertEquals(0, preview.epochOf(0));
    assertEquals(0, preview.epochOf(86_399));
    assertEquals(1, preview.epochOf(86_400), "Preview uses 86400-slot epochs from genesis");
  }

  @Test
  void leiosTestnetIsAFromGenesisSchedule() {
    // The named "leios" case stays so a genesis-absent forNetwork("leios") does not throw (the B3
    // drop crashed unconditional callers with "unknown network: leios"). Its length is the current
    // Musashi shelley genesis, epochLength 21600, the same number as
    // ForecastHorizon.EraParams.LEIOS.
    // 86400 was the pre-respin table: slot 21600 is epoch 1 here and was epoch 0 on that table.
    // A boot that loaded a genesis must use fromGenesis. The 2026-10-18 respin kept 21600.
    EpochSchedule leios = EpochSchedule.forNetwork("leios");
    assertEquals(EpochSchedule.fromGenesis(21_600), leios, "leios ≡ fromGenesis(21600)");
    assertFalse(leios.hasByronPrefix(), "no Byron prefix (Praos from genesis)");
    assertEquals(0, leios.epochOf(0));
    assertEquals(0, leios.epochOf(21_599));
    assertEquals(1, leios.epochOf(21_600), "21600-slot epochs from genesis");
    assertEquals(3, leios.epochOf(86_399));
    assertEquals(4, leios.epochOf(86_400), "86400 is four epochs here, not one");
  }

  @Test
  void mainnetShelleyAnchor() {
    EpochSchedule mainnet = EpochSchedule.forNetwork("mainnet");
    // Mainnet Shelley began at absolute slot 4492800 = epoch 208.
    assertEquals(207, mainnet.epochOf(4_492_799L), "last Byron slot");
    assertEquals(208, mainnet.epochOf(4_492_800L), "first Shelley slot");
    assertEquals(209, mainnet.epochOf(4_492_800L + 432_000), "first slot of epoch 209");
  }

  @Test
  void nonAlignedTransitionAnchorsOnTheShelleyStartEpoch() {
    // CON28-1 (+): the first Shelley slot (100000) is NOT on a Byron boundary
    // (100000 / 21600 = 4), while the transition declares the first Shelley epoch 5. Deriving the
    // epoch from the slot alone (4 + (slot - 100000) / 432000) would map every Shelley+ slot one
    // epoch too low; the schedule must anchor on shelleyFirstEpoch instead.
    EpochSchedule schedule = EpochSchedule.fromTransition(21_600, 100_000, 5, 432_000);
    assertEquals(4, schedule.epochOf(99_999), "last Byron slot stays in Byron epoch 4");
    assertEquals(5, schedule.epochOf(100_000), "first Shelley slot is epoch 5, not 4");
    assertEquals(5, schedule.epochOf(100_000 + 432_000 - 1), "last slot of epoch 5");
    assertEquals(6, schedule.epochOf(100_000 + 432_000), "first slot of epoch 6");
    assertEquals(100_000, schedule.firstSlotOf(5), "epoch 5 starts at the Shelley anchor slot");
    assertEquals(
        100_000 + 432_000, schedule.firstSlotOf(6), "later epochs step by shelleyEpochLength");
    assertEquals(4 * 21_600L, schedule.firstSlotOf(4), "Byron epochs still use the Byron length");
  }

  @Test
  void nonAlignedTransitionRejectsTheSlotDerivedEpoch() {
    // CON28-1 (-): the slot-derived epoch (shelleyFirstSlot / byronSlotsPerEpoch = 4) must not
    // leak back in through either direction of the mapping.
    EpochSchedule schedule = EpochSchedule.fromTransition(21_600, 100_000, 5, 432_000);
    assertFalse(
        schedule.epochOf(100_000) == 100_000 / 21_600,
        "epochOf must not reduce to shelleyFirstSlot / byronSlotsPerEpoch");
    assertFalse(
        schedule.firstSlotOf(5) == 5 * 21_600L,
        "firstSlotOf must not reduce to epoch * byronSlotsPerEpoch past the transition");
  }

  @Test
  void threeArgConstructorKeepsTheAlignedDerivation() {
    // CON28-1 (+): the backward-compatible 3-arg constructor derives the first Shelley epoch as
    // shelleyFirstSlot / byronSlotsPerEpoch, reproducing the aligned preprod anchors.
    EpochSchedule derived = new EpochSchedule(21_600, 86_400, 432_000);
    assertEquals(EpochSchedule.forNetwork("preprod"), derived);
    assertEquals(4, derived.epochOf(86_400));
    assertEquals(
        EpochSchedule.fromTransition(21_600, 86_400, 4, 432_000),
        derived,
        "fromTransition with the derived epoch matches the 3-arg constructor");
  }

  @Test
  void fromGenesisRejectsANonPositiveEpochLength() {
    // C-MED-02: epochLength comes straight from shelley-genesis.json — untrusted config. A
    // malformed epochLength: 0 must fail fast at construction with a named cause, not surface as
    // an ArithmeticException (divide by zero) on the follow/forge thread inside epochOf.
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> EpochSchedule.fromGenesis(0));
    assertTrue(e.getMessage().contains("epochLength"), e.getMessage());
    assertThrows(IllegalArgumentException.class, () -> EpochSchedule.fromGenesis(-86_400));
  }
}
