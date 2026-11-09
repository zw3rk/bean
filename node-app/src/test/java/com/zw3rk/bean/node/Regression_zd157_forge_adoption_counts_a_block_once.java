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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * ZD157: on the single-peer path the same followed block reaches the tracker twice (the follower's
 * {@code onFollowed} per header and the sink's {@code applyBlock} on adoption). Each distinct block
 * must count once toward {@code competing}, or the verdict finalizes at half the designed depth
 * and the reported reorg depth doubles.
 */
final class Regression_zd157_forge_adoption_counts_a_block_once {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private final List<String> lines = new ArrayList<>();
  private final AtomicReference<byte[]> localHashAtForgedNumber = new AtomicReference<>();
  private final long[] tipSlot = {0L};

  private ForgeAdoptionTracker tracker(int finalizeBlocks) {
    return new ForgeAdoptionTracker(
        50,
        finalizeBlocks,
        lines::add,
        null,
        n -> Optional.ofNullable(localHashAtForgedNumber.get()),
        () -> tipSlot[0]);
  }

  private void follow(ForgeAdoptionTracker t, long slot, byte[] h, boolean twice) {
    tipSlot[0] = Math.max(tipSlot[0], slot);
    t.onFollowed(slot, h); // NodeFollower feed
    if (twice) {
      t.applyBlock(new LedgerPoint(slot, h), new byte[0]); // sink feed (adoption)
    }
  }

  @Test
  void aBlockFedByBothPathsCountsOnceSoTheVerdictStaysRevisable() {
    ForgeAdoptionTracker t = tracker(2);
    byte[] ours = hash(1);
    localHashAtForgedNumber.set(hash(77)); // the network replaced our block: ORPHANED
    t.onForged(500, 1000, ours);

    follow(t, 1060, hash(2), true); // one competing block, seen on both feeds
    assertTrue(lines.get(0).contains("ORPHANED (reorg depth 1)"), lines.toString());

    // Still inside the reorg window (1 < 2): a reorg flips the answer and the verdict is REVISED.
    localHashAtForgedNumber.set(ours);
    follow(t, 1070, hash(3), false);
    assertEquals(2, lines.size(), lines.toString());
    String revised = lines.get(1);
    assertTrue(revised.contains("ADOPTED") && revised.contains("[revised]"), revised);
  }

  @Test
  void distinctBlocksStillFinalizeAtTheConfiguredDepth() {
    ForgeAdoptionTracker t = tracker(2);
    byte[] ours = hash(1);
    localHashAtForgedNumber.set(hash(77));
    t.onForged(500, 1000, ours);
    follow(t, 1060, hash(2), true);
    follow(t, 1070, hash(3), true); // second DISTINCT block: finalized now
    localHashAtForgedNumber.set(ours);
    follow(t, 1080, hash(4), false);
    assertEquals(1, lines.size(), "finalized after 2 distinct blocks, no later revision");
  }
}
