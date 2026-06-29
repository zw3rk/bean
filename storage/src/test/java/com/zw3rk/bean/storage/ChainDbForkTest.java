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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stage B1: {@link ChainDb#switchToFork} — atomically replacing the volatile suffix after a common
 * ancestor with an alternative branch (the storage half of a reorg). The ChainDb stays a single
 * linear chain; competing branches live header-only outside it (Stage C). See
 * lode/plan/chain-selection-multi-peer.md §B1.
 */
final class ChainDbForkTest {

  /** A canonical block hash for height {@code n} on the main chain (variant 0). */
  private static byte[] hash(int n) {
    return hashV(n, 0);
  }

  /**
   * A fork block hash for height {@code n} on branch {@code variant} (≠ 0 ⇒ off the main chain).
   */
  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  /** A block on branch {@code variant} at height {@code n}, explicitly linking to {@code prev}. */
  private static ChainDb.Block forkBlock(int n, int variant, byte[] prev) {
    return new ChainDb.Block(
        n, 100L * n, hashV(n, variant), prev, new byte[] {(byte) (n + 200)}, new byte[] {(byte) n});
  }

  private static ChainDb open(java.nio.file.Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  @Test
  void switchesToALongerForkSharingAnAncestor(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      for (int i = 0; i <= 3; i++) {
        db.addBlock(block(i)); // main chain 0..3
      }
      // Fork off block 1: a strictly longer branch 2a,3a,4a.
      ChainDb.Block b2 = forkBlock(2, 1, hash(1));
      ChainDb.Block b3 = forkBlock(3, 1, hashV(2, 1));
      ChainDb.Block b4 = forkBlock(4, 1, hashV(3, 1));

      assertTrue(db.switchToFork(hash(1), List.of(b2, b3, b4)));

      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertTrue(java.util.Arrays.equals(hashV(4, 1), db.tip().orElseThrow().hash()));
      assertTrue(db.get(hashV(2, 1)).isPresent(), "the new branch is on the chain");
      assertTrue(db.get(hash(2)).isEmpty(), "the displaced suffix is gone");
      assertTrue(db.get(hash(1)).isPresent(), "the common prefix is retained");
    }
  }

  @Test
  void switchesToAForkAndBackAgain(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      for (int i = 0; i <= 3; i++) {
        db.addBlock(block(i));
      }
      // Switch to branch 1, then switch back to the original suffix (2,3).
      db.switchToFork(hash(1), List.of(forkBlock(2, 1, hash(1)), forkBlock(3, 1, hashV(2, 1))));
      assertTrue(java.util.Arrays.equals(hashV(3, 1), db.tip().orElseThrow().hash()));

      assertTrue(db.switchToFork(hash(1), List.of(block(2), block(3))));
      assertEquals(3, db.tip().orElseThrow().blockNo());
      assertTrue(java.util.Arrays.equals(hash(3), db.tip().orElseThrow().hash()));
      assertTrue(db.get(hashV(2, 1)).isEmpty(), "branch 1 is displaced again");
    }
  }

  @Test
  void rollsBackToTheSettledTipDroppingTheWholeVolatileFragment(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i <= 4; i++) {
        db.addBlock(block(i)); // 0,1,2 settle; recent = {3,4}
      }
      db.awaitSettled(); // quiesce so hash(2) is the durable tip (the settled-tip switch path)
      // hash(2) is the settled tip — a valid rollback target; switch to a fresh branch off it.
      assertTrue(
          db.switchToFork(
              hash(2), List.of(forkBlock(3, 2, hash(2)), forkBlock(4, 2, hashV(3, 2)))));
      assertTrue(java.util.Arrays.equals(hashV(4, 2), db.tip().orElseThrow().hash()));
      assertTrue(db.get(hash(3)).isEmpty());
    }
  }

  @Test
  void rejectsAForkPastTheSettledTip(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i <= 4; i++) {
        db.addBlock(block(i)); // 0,1,2 settle into the immutable chain
      }
      db.awaitSettled(); // hash(1) must be settled-but-not-tip for this to be a >k reorg
      // hash(1) is settled and NOT the settled tip — a >k reorg; must be refused, chain untouched.
      assertFalse(db.switchToFork(hash(1), List.of(forkBlock(2, 3, hash(1)))));
      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertTrue(db.get(hash(3)).isPresent());
      assertTrue(db.get(hash(4)).isPresent());
    }
  }

  @Test
  void rejectsAnUnknownAncestor(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      for (int i = 0; i <= 3; i++) {
        db.addBlock(block(i));
      }
      assertFalse(db.switchToFork(hashV(99, 9), List.of(forkBlock(1, 4, hashV(99, 9)))));
      assertEquals(3, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void restoresTheOriginalChainWhenTheNewBranchDoesNotLink(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      for (int i = 0; i <= 3; i++) {
        db.addBlock(block(i));
      }
      // The second fork block does not link to the first — a malformed branch. switchToFork must
      // reject it WITHOUT truncating the chain (validate the linkage before mutating anything).
      ChainDb.Block good = forkBlock(2, 1, hash(1));
      ChainDb.Block broken = forkBlock(3, 1, hashV(99, 9)); // wrong prevHash
      assertFalse(db.switchToFork(hash(1), List.of(good, broken)));

      assertEquals(3, db.tip().orElseThrow().blockNo(), "the original chain is intact");
      assertTrue(java.util.Arrays.equals(hash(3), db.tip().orElseThrow().hash()));
      assertTrue(db.get(hash(2)).isPresent());
      assertTrue(db.get(hashV(2, 1)).isEmpty(), "no fork block was admitted");
    }
  }

  @Test
  void bootstrapsAnEmptyStoreFromTheAnchor(@TempDir java.nio.file.Path dir) {
    // A fresh start from a snapshot: the store is empty and the branch extends the snapshot anchor,
    // which is NOT a stored block. switchToFork must add the initial chain (no rollback target).
    try (ChainDb db = open(dir, 100)) {
      byte[] anchor = hash(99); // the snapshot point — not a stored block
      ChainDb.Block b1 = forkBlock(1, 1, anchor);
      ChainDb.Block b2 = forkBlock(2, 1, hashV(1, 1));
      assertTrue(db.switchToFork(anchor, List.of(b1, b2)), "bootstrap from an empty store");
      assertEquals(2, db.tip().orElseThrow().blockNo());
      assertTrue(java.util.Arrays.equals(hashV(2, 1), db.tip().orElseThrow().hash()));
    }
  }

  @Test
  void rejectsAFirstForkBlockThatDoesNotLinkToTheAncestor(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      for (int i = 0; i <= 3; i++) {
        db.addBlock(block(i));
      }
      // newBlocks[0] must link to the named common ancestor.
      assertFalse(db.switchToFork(hash(1), List.of(forkBlock(2, 1, hash(0)))));
      assertEquals(3, db.tip().orElseThrow().blockNo());
    }
  }
}
