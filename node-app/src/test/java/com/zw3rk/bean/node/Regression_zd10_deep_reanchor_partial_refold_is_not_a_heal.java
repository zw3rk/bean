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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD10: {@code SettledSinkReplay.rebuild} swallows a per-block fold failure and returns the count
 * so far, and {@link DeepReanchorRederive} had already truncated the settled runs, so a re-derive
 * that stopped short was logged as "restored on the canonical chain" and reported as a heal. The
 * only thing that tells a complete fold from a truncated one is the sink's applied point against
 * the chain store tip ({@link DeepReanchorRederive#foldShortfall}).
 */
final class Regression_zd10_deep_reanchor_partial_refold_is_not_a_heal {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) n}, new byte[] {(byte) (n + 50)});
  }

  /** A sink that reports a fixed applied point (or none). */
  private record AppliedAt(Optional<LedgerPoint> point) implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint p, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint p) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return point;
    }
  }

  private static ChainDb threeBlocks(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100);
    for (int n = 0; n <= 3; n++) {
      db.addBlock(block(n));
    }
    return db;
  }

  @Test
  void aSinkThatStoppedBelowTheChainTipIsAShortfall(@TempDir Path dir) {
    try (ChainDb db = threeBlocks(dir)) {
      Optional<String> shortfall =
          DeepReanchorRederive.foldShortfall(
              new AppliedAt(Optional.of(new LedgerPoint(200, hash(2)))), db);

      assertTrue(shortfall.isPresent(), "applied slot 200 < tip slot 300 is a partial re-derive");
      assertTrue(shortfall.get().contains("200") && shortfall.get().contains("300"), shortfall.get());
    }
  }

  @Test
  void aSinkAtTheChainTipIsAComplete(@TempDir Path dir) {
    try (ChainDb db = threeBlocks(dir)) {
      assertEquals(
          Optional.empty(),
          DeepReanchorRederive.foldShortfall(
              new AppliedAt(Optional.of(new LedgerPoint(300, hash(3)))), db));
    }
  }

  @Test
  void aSinkThatReportsNoAppliedPointCannotBeJudged(@TempDir Path dir) {
    try (ChainDb db = threeBlocks(dir)) {
      assertEquals(
          Optional.empty(),
          DeepReanchorRederive.foldShortfall(new AppliedAt(Optional.empty()), db),
          "no applied point: completeness is unknowable, so it is not reported short");
    }
  }
}
