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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ADR-03: one exact contextual extension rule guards forward and fork adoption. */
final class Regression_adr03_contextual_chain_extension {

  private static byte[] hash(long n) {
    byte[] hash = new byte[32];
    hash[24] = (byte) (n >>> 56);
    hash[31] = (byte) n;
    return hash;
  }

  private static ChainDb.Block block(long blockNo, long slot, byte[] prevHash) {
    return new ChainDb.Block(
        blockNo, slot, hash(blockNo), prevHash, new byte[] {0x01}, new byte[] {0x02});
  }

  private static ChainExtension.Parent parent(long blockNo, long slot) {
    return new ChainExtension.Parent(blockNo, slot, hash(blockNo));
  }

  @Test
  void exactForwardAdoptionRejectsHeightGapsWithoutChangingTheTip(@TempDir java.nio.file.Path dir) {
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            100,
            parent(40, 400),
            /* enforceExactChainExtensions= */ true)) {
      ChainDb.Block exact = block(41, 401, hash(40));
      assertTrue(db.addBlock(exact), "N+1 remains live");

      byte[] tipBefore = db.tip().orElseThrow().hash();
      assertFalse(db.addBlock(block(43, 402, hash(41))), "N+2 is rejected");
      assertFalse(db.addBlock(block(41, 402, hash(41))), "repeated N is rejected");
      assertFalse(db.addBlock(block(Long.MAX_VALUE, 402, hash(41))), "inflated height is rejected");
      assertArrayEquals(tipBefore, db.tip().orElseThrow().hash(), "all rejects are pure no-ops");

      assertTrue(db.addBlock(block(42, 402, hash(41))), "the exact successor still advances");
      assertEquals(42, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void exactForkAdoptionRejectsFirstAndInternalGapsBeforeMutation(@TempDir java.nio.file.Path dir) {
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            100,
            new ChainExtension.Parent(-1, -1, new byte[0]),
            /* enforceExactChainExtensions= */ true)) {
      assertTrue(db.addBlock(block(0, 10, new byte[0])));
      assertTrue(db.addBlock(block(1, 20, hash(0))));
      assertTrue(db.addBlock(block(2, 30, hash(1))));
      byte[] originalTip = db.tip().orElseThrow().hash();

      ChainDb.Block firstGap = block(3, 31, hash(0));
      assertFalse(db.switchToFork(hash(0), List.of(firstGap)), "first fork child must be N+1");
      assertArrayEquals(originalTip, db.tip().orElseThrow().hash());

      ChainDb.Block exactFirst = block(1, 31, hash(0));
      ChainDb.Block internalGap = block(3, 32, hash(1));
      assertFalse(
          db.switchToFork(hash(0), List.of(exactFirst, internalGap)),
          "an internal branch gap is rejected before rollback");
      assertArrayEquals(originalTip, db.tip().orElseThrow().hash());

      ChainDb.Block exactSecond = block(2, 32, hash(1));
      assertTrue(
          db.switchToFork(hash(0), List.of(exactFirst, exactSecond)), "exact reorg stays live");
      assertEquals(2, db.tip().orElseThrow().blockNo());
      assertEquals(32, db.tip().orElseThrow().slotNo());
    }
  }

  @Test
  void exactBootstrapForkMustNameTheConfiguredAnchor(@TempDir java.nio.file.Path dir) {
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            100,
            parent(40, 400),
            /* enforceExactChainExtensions= */ true)) {
      assertFalse(
          db.switchToFork(hash(39), List.of(block(41, 401, hash(40)))),
          "an empty-store fork cannot substitute a different named ancestor");
      assertTrue(db.tip().isEmpty(), "the rejected fork is a pure no-op");
      assertTrue(
          db.switchToFork(hash(40), List.of(block(41, 401, hash(40)))),
          "the configured snapshot anchor remains live");
    }
  }

  @Test
  void defaultOffPreservesLegacyHeightAcceptance(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      assertTrue(db.addBlock(block(10, 100, new byte[0])));
      assertTrue(db.addBlock(block(12, 101, hash(10))), "owner gate is default-OFF");
      assertEquals(12, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void parentAtLongMaxCannotOverflowIntoAChild(@TempDir java.nio.file.Path dir) {
    byte[] maxHash = hash(Long.MAX_VALUE);
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            100,
            new ChainExtension.Parent(Long.MAX_VALUE, 400, maxHash),
            true)) {
      assertFalse(
          db.addBlock(block(Long.MIN_VALUE, 401, maxHash)),
          "Long.MAX_VALUE has no successor and cannot wrap to Long.MIN_VALUE");
      assertTrue(db.tip().isEmpty(), "overflow rejection is a pure no-op");
    }
  }

  @Test
  void strictFastRestartPublishesTheRecoveredVolatileWindowBeforeLateAnchorConfiguration(
      @TempDir java.nio.file.Path dir) {
    java.nio.file.Path immutable = dir.resolve("immutable");
    java.nio.file.Path sidecar = dir.resolve("volatile-fragment");
    ChainDb.VolatileRecoveryValidator validStoredBlock = (block, expectedParent) -> true;
    ChainExtension.Parent origin = new ChainExtension.Parent(-1, -1, new byte[0]);

    try (ChainDb first =
        new ChainDb(
            new ImmutableDb(immutable),
            100,
            sidecar,
            validStoredBlock,
            origin,
            /* enforceExactChainExtensions= */ true)) {
      assertTrue(first.addBlock(block(0, 10, new byte[0])));
      assertTrue(first.addBlock(block(1, 20, hash(0))));
    }

    try (ChainDb reopened =
        new ChainDb(
            new ImmutableDb(immutable),
            100,
            sidecar,
            validStoredBlock,
            /* enforceExactChainExtensions= */ true)) {
      assertEquals(1, reopened.tip().orElseThrow().blockNo(), "last-k recovery is already visible");
      reopened.configureBootstrapParent(origin); // production obtains this after snapshot verify
      assertTrue(reopened.addBlock(block(2, 30, hash(1))), "N+1 remains live after recovery");
      assertEquals(2, reopened.tip().orElseThrow().blockNo());
    }
  }
}
