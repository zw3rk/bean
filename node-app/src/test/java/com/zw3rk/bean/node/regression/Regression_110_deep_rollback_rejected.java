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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #110 (RCA: the leios multi-peer 32 h tip-rollback). A from-genesis producer
 * following magic-164 over the multi-peer path adopted a RollBackward from its tip (slot 3 148 149)
 * to a point ≈117 000 slots — <em>far</em> deeper than k — below it, destructively truncating its
 * settled history and stranding it 32 h behind.
 *
 * <p>Honest Praos never rolls back more than the security parameter k (the Ouroboros common-prefix
 * bound), so a k+-deep roll is wrong-network / adversarial / a stale intersect. The committed-chain
 * store must therefore REFUSE it — leaving the settled chain byte-intact — on <em>both</em> follow
 * paths: the single-peer {@code NodeFollower} rolls the chain via {@link ChainDb#rollbackTo}, and
 * the multi-peer reorg switches it via {@link ChainDb#switchToFork}; both share this one depth
 * guard. (The multi-peer follow additionally DROPS the offending peer — see {@code
 * MultiPeerFollowerTest#deepRollbackBeyondKBansThePeerAndKeepsSettledChain}.)
 *
 * <p>Depth is the point: a rollback <em>within</em> k still succeeds, so the guard rejects only the
 * destructive deep fork, never a normal reorg. k is injected small here so the guard is exercised
 * without building a k-deep chain.
 */
final class Regression_110_deep_rollback_rejected {

  private static final int K = 2;

  /** A deterministic 32-byte hash for block {@code n} (distinct per block). */
  private static byte[] hash32(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    b[31] = (byte) 0xAB;
    return b;
  }

  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(
        n,
        100L * n,
        hash32(n),
        n == 0 ? new byte[0] : hash32(n - 1),
        new byte[] {(byte) n}, // header bytes are opaque to the store's depth guard
        new byte[] {0x02});
  }

  /** A fresh chain h0..h5 (tip = block 5) with the injected small k. */
  private static ChainDb chainOfSix(java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K);
    for (int n = 0; n <= 5; n++) {
      assertTrue(db.addBlock(block(n)), "block " + n + " links and is stored");
    }
    assertEquals(5, db.tip().orElseThrow().blockNo(), "tip is block 5 before any rollback");
    return db;
  }

  @Test
  void aRollbackDeeperThanKIsRefusedAndTheSettledChainIsIntact(@TempDir java.nio.file.Path dir) {
    ChainDb db = chainOfSix(dir);
    // block 1 is depth 4 below the tip (block 5) — deeper than k=2. The single-peer follow's
    // rollback path (NodeFollower -> rollbackTo) must refuse it rather than truncate.
    assertFalse(db.rollbackTo(hash32(1)), "a k+-deep rollback is refused (#110)");
    assertEquals(
        5, db.tip().orElseThrow().blockNo(), "the settled chain is left intact — never truncated");
  }

  @Test
  void aReorgForkedDeeperThanKIsRefusedAndTheSettledChainIsIntact(@TempDir java.nio.file.Path dir) {
    ChainDb db = chainOfSix(dir);
    // The multi-peer reorg path (switchToFork) forked at block 1 — depth 4 > k. A competing branch
    // hung off it must be refused wholesale, changing nothing.
    ChainDb.Block altAtBlock2 =
        new ChainDb.Block(2, 250, hash32(0x33), hash32(1), new byte[] {0x33}, new byte[] {0x44});
    assertFalse(db.switchToFork(hash32(1), List.of(altAtBlock2)), "a >k reorg is refused (#110)");
    assertEquals(
        5, db.tip().orElseThrow().blockNo(), "the settled chain is untouched by the refused reorg");
  }

  @Test
  void aRollbackWithinKStillSucceeds_theGuardIsDepthBasedNotABlanketRefusal(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = chainOfSix(dir);
    // block 4 is depth 1 (≤ k) — a normal reorg the guard must still allow, proving it rejects only
    // the destructive deep fork.
    assertTrue(db.rollbackTo(hash32(4)), "a rollback within k (depth 1) still succeeds");
    assertEquals(4, db.tip().orElseThrow().blockNo(), "rolled back to the shallow point");
  }
}
