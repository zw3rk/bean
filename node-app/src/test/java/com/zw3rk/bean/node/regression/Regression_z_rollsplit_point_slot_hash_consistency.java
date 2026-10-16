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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.NodeFollower;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for {@code Z-ROLLSPLIT}: {@code RollBackward} must verify the {@code (slotNo, hash)}
 * pair atomically across {@link CandidateFragment}, {@code MultiPeerFollower}, and {@link
 * NodeFollower} so a mismatched {@code Point.at(wrongSlot, validHash)} never truncates the fragment
 * or {@link ChainDb} while rewinding the validator / ledger / header monitor to {@code wrongSlot}.
 */
final class Regression_z_rollsplit_point_slot_hash_consistency {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long blockNo, long slot, byte[] prevHash, int seed) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        prevHash,
        filled(28, seed),
        filled(64, seed),
        1L,
        filled(32, seed),
        0L,
        9L,
        0L,
        new byte[] {(byte) blockNo, (byte) slot, (byte) seed});
  }

  @Test
  void candidateFragmentRollbackRejectsMismatchedSlotAndLeavesEntriesAndTipUntouched() {
    byte[] anchorHash = filled(32, 0x0A);
    ChainExtension.Parent anchor = new ChainExtension.Parent(0L, 5L, anchorHash);
    CandidateFragment fragment = new CandidateFragment(anchor, h -> true, 10, null, true);

    BlockHeader h1 = header(1L, 10L, anchorHash, 0x11);
    BlockHeader h2 = header(2L, 20L, h1.headerHash(), 0x22);
    assertTrue(fragment.extend(h1));
    assertTrue(fragment.extend(h2));
    assertEquals(2, fragment.size());
    assertEquals(20L, fragment.tip().orElseThrow().slot());

    // 1. Mismatched slot for an entry in the fragment: returns false, leaves entries and tip intact
    assertFalse(
        fragment.rollback(99L, h1.headerHash()),
        "rollback(wrongSlot, h1.hash) must return false without truncating h2");
    assertEquals(2, fragment.size());
    assertEquals(List.of(h1, h2), fragment.headers());
    assertEquals(20L, fragment.tip().orElseThrow().slot());
    assertArrayEquals(h2.headerHash(), fragment.tipHash().orElseThrow());

    // 2. Mismatched slot for a positioned anchor: returns false, leaves entries and tip intact
    assertFalse(
        fragment.rollback(99L, anchorHash),
        "rollback(wrongSlot, anchorHash) must return false without clearing entries");
    assertEquals(2, fragment.size());
    assertEquals(List.of(h1, h2), fragment.headers());
    assertEquals(20L, fragment.tip().orElseThrow().slot());

    // 3. Matching (slot, hash) for h1 succeeds and rewinds tip to h1
    assertTrue(fragment.rollback(10L, h1.headerHash()));
    assertEquals(1, fragment.size());
    assertEquals(List.of(h1), fragment.headers());
    assertEquals(10L, fragment.tip().orElseThrow().slot());

    // 4. Matching (slot, hash) for the positioned anchor succeeds and empties the fragment
    assertTrue(fragment.rollback(5L, anchorHash));
    assertTrue(fragment.isEmpty());
    assertTrue(fragment.tip().isEmpty());
  }

  @Test
  void nodeFollowerRollBackToRejectsMismatchedSlotWithoutTruncatingChainDb(@TempDir Path dir) {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      byte[] h1 = filled(32, 0x11);
      byte[] h2 = filled(32, 0x22);
      assertTrue(
          chainDb.addBlock(
              new ChainDb.Block(1, 10, h1, new byte[0], filled(4, 0x01), filled(8, 0xAA))));
      assertTrue(
          chainDb.addBlock(new ChainDb.Block(2, 20, h2, h1, filled(4, 0x02), filled(8, 0xBB))));
      assertArrayEquals(h2, chainDb.tip().orElseThrow().hash());

      // Mismatched slot (wrongSlot=99, h1 at slot 10) must be rejected without truncating h2
      assertFalse(
          NodeFollower.rollBackTo(chainDb, Point.at(99L, h1)),
          "NodeFollower.rollBackTo(chainDb, Point.at(wrongSlot, h1)) must return false");
      assertArrayEquals(
          h2,
          chainDb.tip().orElseThrow().hash(),
          "ChainDb tip must remain at h2 when Point slot mismatches h1's slot");

      // Matching (slot=10, h1) succeeds and rewinds ChainDb to h1
      assertTrue(
          NodeFollower.rollBackTo(chainDb, Point.at(10L, h1)),
          "NodeFollower.rollBackTo(chainDb, Point.at(10, h1)) must return true");
      assertArrayEquals(h1, chainDb.tip().orElseThrow().hash());
    }
  }
}
