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
 * CON-7 — a peer branch's self-declared {@code blockNo} is verified against a positioned parent at
 * switch time, not only under the owner gate. The first header off a hash-only anchor used to carry
 * an unverified block number into fork-choice clause 1 and, with the gate off, into the store via
 * reorg adoption: a single elected slot could plant an inflated height that permanently beats every
 * honest peer chain. Every honest Praos header extends its parent by exactly one, so this refuses
 * only malformed/adversarial branches. (Single-header appends keep the owner-gated legacy posture
 * pinned by ADR-03; this test pins the branch-adoption path.)
 */
final class Regression_sec_con7_bootstrap_blockno_succession {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = 0x42;
    return h;
  }

  private static ChainDb blockStore(java.nio.file.Path dir) {
    // A freshly snapshot-booted store: empty, with the positioned snapshot tip as bootstrap
    // parent (block 1_000_000, slot 50_000_000), owner gate OFF (the production default).
    return new ChainDb(
        new ImmutableDb(dir.resolve("immutable")),
        100,
        new ChainExtension.Parent(1_000_000L, 50_000_000L, hash(0)),
        false);
  }

  private static ChainDb.Block block(long blockNo, long slot, byte[] hash, byte[] prev) {
    return new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {0x01}, new byte[] {0x02});
  }

  @Test
  void anInflatedFirstBlockOffTheSnapshotTipIsRefused(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = blockStore(dir)) {
      // Links to the snapshot tip with a later slot — but declares Long.MAX_VALUE - 1000.
      ChainDb.Block inflated = block(Long.MAX_VALUE - 1000, 50_000_001L, hash(1), hash(0));
      assertFalse(
          db.switchToFork(hash(0), List.of(inflated)),
          "an inflated blockNo off the positioned snapshot parent is refused");
      assertTrue(db.tip().isEmpty(), "nothing committed");
    }
  }

  @Test
  void theExactSuccessorStillCommitsWithTheGateOff(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = blockStore(dir)) {
      ChainDb.Block first = block(1_000_001L, 50_000_001L, hash(1), hash(0));
      ChainDb.Block second = block(1_000_002L, 50_000_002L, hash(2), hash(1));
      assertTrue(db.switchToFork(hash(0), List.of(first, second)), "exact succession commits");
      assertEquals(1_000_002L, db.tip().orElseThrow().blockNo());
    }
  }
}
