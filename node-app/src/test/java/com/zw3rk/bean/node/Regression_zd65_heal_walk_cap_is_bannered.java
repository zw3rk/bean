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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD65: the heal walk's {@code MAX_HEAL_BLOCKS} cap used to exit into the success-framed INFO
 * "healed N" branch while blocks below the ancestor were still unapplied. A cap exit with residue
 * must WARN (the javadoc's "bannered rather than silently ground through"); the walk itself and
 * the applied blocks are unchanged. The WARNING goes to {@code System.err} (the project idiom for
 * asserting on a log line, see {@code Regression_ws57_l2c_no_pin_logs_loudly}).
 */
final class Regression_zd65_heal_walk_cap_is_bannered {

  private static final class AppliedSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();
    LedgerPoint at = new LedgerPoint(0L, hash(0));

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
      at = point;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.of(at);
    }
  }

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static ChainDb chain(java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100);
    for (int n = 0; n <= 4; n++) {
      db.addBlock(
          new ChainDb.Block(
              n,
              100L * n,
              hash(n),
              n == 0 ? new byte[0] : hash(n - 1),
              new byte[] {(byte) n},
              new byte[] {(byte) n}));
    }
    return db;
  }

  private static String heal(ReorgCoordinator c, LedgerPoint ancestor, int cap) {
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      c.healUnappliedLocalBlocks(ancestor, cap);
    } finally {
      System.setErr(saved);
    }
    return err.toString();
  }

  @Test
  void aCapExitWithResidueWarnsInsteadOfClaimingAHeal(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = chain(dir)) {
      AppliedSink sink = new AppliedSink();
      // Sink at block 0, ancestor block 4: four blocks to heal, cap 2 leaves two.
      String log = heal(new ReorgCoordinator(db, sink), new LedgerPoint(400L, hash(4)), 2);
      assertEquals(List.of(100L, 200L), sink.applied, "the walk still applies up to the cap");
      assertTrue(log.contains("safety cap"), "cap exit with residue must WARN:\n" + log);
    }
  }

  @Test
  void aCompleteHealExactlyAtTheCapDoesNotWarn(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = chain(dir)) {
      AppliedSink sink = new AppliedSink();
      String log = heal(new ReorgCoordinator(db, sink), new LedgerPoint(400L, hash(4)), 4);
      assertEquals(List.of(100L, 200L, 300L, 400L), sink.applied);
      assertFalse(log.contains("safety cap"), "a finished heal is not a cap exit:\n" + log);
    }
  }
}
