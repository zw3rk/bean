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
 * GL8 (G5 follow-up): only the TPraos eras have an overlay schedule. A genesis that starts at a
 * later protocol version folds its first epochs with its parameter array still in the Shelley shape
 * (the fold translates the array one era per boundary), carrying the genesis {@code d}; a
 * Babbage-or-later block there was judged against that {@code d} and, at {@code d = 1}, never
 * counted as a block made. Upstream Babbage and later have no {@code ppDG} (it is {@code minBound},
 * cardano-ledger {@code a8202cd7f3} {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs}, {@code Conway/PParams.hs:855}) and
 * their BBODY counts every block ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Bbody.hs} reuses the Alonzo rule, whose
 * overlay test reads {@code ppDG}, 0). Found by the GL-tests probe {@code ProbeOverlayLag}.
 *
 * <p>The chain: the shared genesis (Shelley shape, {@code d = 1}) folded with blocks that name
 * protocol major {@code major}; one pool makes the blocks at slots 10 and 14 of epoch 0.
 */
final class Regression_gl8_a_babbage_block_is_never_in_an_overlay_slot {

  private static final byte[] POOL = filled(28, 0xA5);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL);
  private static final long EPOCH_SLOTS = 86_400L;

  /** The blocks made in epoch 0 by a fold whose genesis has {@code d}, at {@code slots}. */
  private static Map<String, Long> blocksMade(String d, int major, long... slots) {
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
      LedgerAccountingProvider.Block block = block(identity, blockNo++, tip, slot, POOL, major);
      provider.apply(block);
      tip = block.point();
    }
    LedgerAccountingProvider.Block next =
        block(identity, blockNo, tip, EPOCH_SLOTS + 1L, null, major);
    return provider.apply(next).boundaries().getFirst().completedEpoch().blocksPerPool();
  }

  private static LedgerAccountingProvider.Block block(
      LedgerAccountingProvider.ChainIdentity identity,
      long blockNo,
      LedgerAccountingProvider.Point tip,
      long slot,
      byte[] issuer,
      int major) {
    byte[] hash = filled(32, 0x40);
    hash[0] = (byte) blockNo;
    hash[31] = (byte) slot;
    return new LedgerAccountingProvider.Block(
        identity,
        blockNo,
        Optional.ofNullable(tip),
        new LedgerAccountingProvider.Point(slot, hash),
        slot / EPOCH_SLOTS,
        major,
        0,
        issuer,
        List.of());
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** A Babbage block (major 7) under the genesis {@code d = 1} is a block made. */
  @Test
  void aBabbageBlockUnderTheGenesisDIsABlockMade() {
    assertEquals(Map.of(POOL_HEX, 2L), blocksMade("1", 7, 10L, 14L));
  }

  /** So is a Conway block (major 9). */
  @Test
  void aConwayBlockUnderTheGenesisDIsABlockMade() {
    assertEquals(Map.of(POOL_HEX, 2L), blocksMade("1", 9, 10L, 14L));
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** An Alonzo block (major 6) under {@code d = 1} is still in an overlay slot. */
  @Test
  void anAlonzoBlockUnderDOneIsNoBlockMade() {
    assertEquals(Map.of(), blocksMade("1", 6, 10L, 14L));
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
