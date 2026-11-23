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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * GL5 (G5): a block in an overlay slot is not a block made. The fold counted every block that names
 * an issuer, so under {@code d > 0} the genesis delegates' overlay blocks counted as pool blocks,
 * and under mainnet's {@code d = 1} the first Shelley epochs had blocks made at all.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: BBODY counts the block with {@code incrBlocks
 * block firstSlot (pp ^. ppDG) blocksMade} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:249}), which leaves {@code
 * blocksMade} alone when {@code isOverlaySlot firstSlot d slot} ({@code
 * Shelley/BlockBody/Internal.hs:303-312}); {@code isOverlaySlot firstSlotNo dval slot = step s <
 * step (s + 1)} with {@code step x = ceiling (x * d)} and {@code s = slot - firstSlotNo} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:125-130}). At {@code d = 1} every slot is an
 * overlay slot, at {@code d = 4/5} every slot but those 4 modulo 5, at {@code d = 0} none.
 *
 * <p>The chain: the shared genesis of {@link LedgerAccountingGenesisSeedCodecTest} (Shelley from
 * epoch 0, epochs of 86 400 slots) with its {@code decentralisationParam} set per test; one pool id
 * makes the blocks at slots 10 and 14 of epoch 0, and the first block of epoch 1 reports the blocks
 * made in epoch 0.
 */
final class Regression_gl5_an_overlay_slot_block_is_no_block_made {

  private static final byte[] POOL = filled(28, 0xA5);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL);
  private static final long EPOCH_SLOTS = 86_400L;

  /** The blocks made in epoch 0 by a fold whose genesis has {@code d}, at {@code slots}. */
  private static Map<String, Long> blocksMade(String d, long... slots) {
    LedgerAccountingProvider.EpochSchedule schedule =
        new LedgerAccountingProvider.EpochSchedule(0L, 0L, EPOCH_SLOTS, EPOCH_SLOTS);
    LedgerAccountingProvider.GenesisInputs shared =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
    String shelley =
        shared
            .shelleyJson()
            .replace("\"decentralisationParam\": 1,", "\"decentralisationParam\": " + d + ",");
    if (!"1".equals(d)) {
      assertNotEquals(shared.shelleyJson(), shelley, "d was set");
    }
    LedgerAccountingProvider.GenesisInputs inputs =
        new LedgerAccountingProvider.GenesisInputs(
            shared.byronJson(), shelley, shared.alonzoJson(), shared.conwayJson(), schedule);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(
            identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(8), inputs);
    LedgerAccountingProvider.Point tip = null;
    long blockNo = 0L;
    for (long slot : slots) {
      LedgerAccountingProvider.Block block = block(identity, blockNo++, tip, slot, POOL);
      provider.apply(block);
      tip = block.point();
    }
    LedgerAccountingProvider.Block next = block(identity, blockNo, tip, EPOCH_SLOTS + 1L, null);
    return provider.apply(next).boundaries().getFirst().completedEpoch().blocksPerPool();
  }

  private static LedgerAccountingProvider.Block block(
      LedgerAccountingProvider.ChainIdentity identity,
      long blockNo,
      LedgerAccountingProvider.Point tip,
      long slot,
      byte[] issuer) {
    byte[] hash = filled(32, 0x40);
    hash[0] = (byte) blockNo;
    hash[31] = (byte) slot;
    return new LedgerAccountingProvider.Block(
        identity,
        blockNo,
        Optional.ofNullable(tip),
        new LedgerAccountingProvider.Point(slot, hash),
        slot / EPOCH_SLOTS,
        2,
        0,
        issuer,
        List.of());
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** At {@code d = 1} every slot is an overlay slot: no block is made. */
  @Test
  void atDOneNoBlockIsMade() {
    assertEquals(Map.of(), blocksMade("1", 10L, 14L));
  }

  /** At {@code d = 4/5} slot 10 is an overlay slot and slot 14 is not: one block is made. */
  @Test
  void atDFourFifthsOnlyTheBlockOutsideTheOverlaySlotsIsMade() {
    assertEquals(Map.of(POOL_HEX, 1L), blocksMade("0.8", 10L, 14L));
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** At {@code d = 0} no slot is an overlay slot: every block is made. */
  @Test
  void atDZeroEveryBlockIsMade() {
    assertEquals(Map.of(POOL_HEX, 2L), blocksMade("0", 10L, 14L));
  }

  /** At {@code d = 4/5} the slots 4 modulo 5 are blocks made, one per block. */
  @Test
  void atDFourFifthsEveryBlockOutsideTheOverlaySlotsIsMade() {
    assertEquals(Map.of(POOL_HEX, 3L), blocksMade("0.8", 4L, 9L, 14L));
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
