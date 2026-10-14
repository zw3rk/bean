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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * X25 (overlay): a block made in an overlay slot of its epoch is not counted among the blocks made,
 * the count the reward update's efficiency {@code eta} and the pools' apparent performance read.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, with the lines of {@code
 * cardano-ledger-conway-1.22.1.0} (the relays) second; the two compute the same thing, the pin
 * inside {@code incrBlocks} and the relays at its call site:
 *
 * <ul>
 *   <li>{@code incrBlocks}: an overlay block leaves {@code BlocksMade} as it is, any other adds one
 *       to its issuer ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs
 *       :294-308}; {@code :289-296}).
 *   <li>Overlay is {@code isOverlaySlot firstSlotOfTheEpoch (pp ^. ppDG) slot}, with {@code pp} the
 *       parameters of the block's epoch ({@code Shelley/Rules/Bbody.hs:239, :249}, {@code
 *       Alonzo/Rules/Bbody.hs:223}; {@code Shelley/Rules/Bbody.hs:260-261}, {@code
 *       Alonzo/Rules/Bbody.hs:254-255}): {@code ceiling (s * d) < ceiling ((s + 1) * d)} for {@code
 *       s = slot - firstSlot} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:117-130};
 *       {@code BHeaderView.hs:45-58}).
 *   <li>From Babbage on {@code d} is the constant 0 ({@code Babbage/PParams.hs:199}; {@code :198}),
 *       so no slot is an overlay slot.
 * </ul>
 *
 * <p>Fixtures: the real Preview Alonzo block {@code preview-alonzo-block-update.cbor} and the
 * Conway block {@code preview-conway-block.cbor}, each placed at a chosen slot; the reward
 * parameters are hand-built, {@code d} seeded.
 */
final class Regression_x25_overlay_blocks_are_not_blocks_made {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  @Test
  void aBlockInAnOverlaySlotIsNotABlockMade() throws IOException {
    // d = 1/2, s = 0: ceiling(0) = 0 < ceiling(1/2) = 1, an overlay slot.
    LedgerState ledger = new LedgerState();
    replay(ledger, Ratio.of(1, 2))
        .applyBlock(point(PREVIEW.firstSlotOf(1)), fixture("preview-alonzo-block-update.cbor"));
    assertEquals(Map.of(), ledger.blocksThisEpoch(), "an overlay block adds nothing");
  }

  @Test
  void underDOneEverySlotIsAnOverlaySlot() throws IOException {
    LedgerState ledger = new LedgerState();
    replay(ledger, Ratio.ONE)
        .applyBlock(
            point(PREVIEW.firstSlotOf(1) + 12_345), fixture("preview-alonzo-block-update.cbor"));
    assertEquals(Map.of(), ledger.blocksThisEpoch(), "d = 1: no block is counted");
  }

  // ---- the valid neighbours ------------------------------------------------------------------

  @Test
  void aBlockInAStakeSlotIsABlockMade() throws IOException {
    // d = 1/2, s = 1: ceiling(1/2) = 1, ceiling(1) = 1, not an overlay slot.
    LedgerState ledger = new LedgerState();
    replay(ledger, Ratio.of(1, 2))
        .applyBlock(point(PREVIEW.firstSlotOf(1) + 1), fixture("preview-alonzo-block-update.cbor"));
    assertEquals(1, ledger.blocksThisEpoch().size(), "one issuer");
    assertTrue(ledger.blocksThisEpoch().values().stream().allMatch(n -> n == 1L), "one block");
  }

  @Test
  void aBabbageOrLaterBlockIsAlwaysABlockMade() throws IOException {
    // The seeded d is 1, but a Conway block's epoch has none: d = 0.
    LedgerState ledger = new LedgerState();
    replay(ledger, Ratio.ONE)
        .applyBlock(point(PREVIEW.firstSlotOf(1)), fixture("preview-conway-block.cbor"));
    assertEquals(1, ledger.blocksThisEpoch().size(), "counted");
  }

  @Test
  void aReplayWithoutTheRewardTickCountsEveryBlockAsBefore() throws IOException {
    // No reward tick, no d tracked: the count is not read, and stays what it was.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay =
        new GenesisStakingReplay(ledger, new GovernanceTracker(), PREVIEW);
    replay.seedGenesis();
    replay.applyBlock(point(PREVIEW.firstSlotOf(1)), fixture("preview-alonzo-block-update.cbor"));
    assertEquals(1, ledger.blocksThisEpoch().size());
  }

  // ---- harness -------------------------------------------------------------------------------

  private static GenesisStakingReplay replay(LedgerState ledger, Ratio d) {
    GenesisStakingReplay replay =
        new GenesisStakingReplay(ledger, new GovernanceTracker(), PREVIEW);
    replay.seedGenesis();
    replay.enableRewards(
        20L,
        PREVIEW.shelleyEpochLength(),
        45_000_000_000_000_000L,
        new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150L, d),
        new Pots(0L, 30_000_000_000_000_000L, 0L));
    return replay;
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, new byte[32]);
  }

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in =
        Regression_x25_overlay_blocks_are_not_blocks_made.class.getResourceAsStream(
            "/block/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture /block/" + name);
      }
      return in.readAllBytes();
    }
  }
}
