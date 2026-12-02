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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Recovery failures describe local integrity, never the validity of a peer's block. */
final class ReorgCoordinatorRollbackFailureTest {
  @Test
  void partialCompositeRollbackHaltsAndPreservesBothFailures(@TempDir Path dir) {
    IllegalArgumentException applyFailure = new IllegalArgumentException("candidate apply failed");
    IllegalStateException rollbackFailure = new IllegalStateException("cannot rewind derived state");
    boolean[] recovering = {false};
    LedgerPoint[] points = new LedgerPoint[3];
    List<BlockSink> children = new ArrayList<>();
    for (int i = 0; i < points.length; i++) {
      final int index = i;
      children.add(
          new BlockSink() {
            @Override
            public void applyBlock(LedgerPoint point, byte[] rawBlock) {
              if (index == 2 && point.hash()[0] == 1) {
                recovering[0] = true;
                throw applyFailure;
              }
              points[index] = point;
            }

            @Override
            public void rollbackTo(LedgerPoint point) {
              if (recovering[0] && index == 1) {
                throw rollbackFailure;
              }
              points[index] = point;
            }
          });
    }
    CompositeBlockSink sink = new CompositeBlockSink(children);
    List<Integer> halts = new ArrayList<>();
    NodeFatal.Halter previous = NodeFatal.arm(halts::add);
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int n = 0; n <= 2; n++) {
        ChainDb.Block block = block(n, 0, n == 0 ? new byte[0] : hash(n - 1, 0));
        db.addBlock(block);
        sink.applyBlock(point(n, 0), new byte[0]);
      }
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);
      List<ReorgCoordinator.ForkBlock> branch =
          List.of(
              new ReorgCoordinator.ForkBlock(block(2, 1, hash(1, 0)), point(2, 1), new byte[0]),
              new ReorgCoordinator.ForkBlock(block(3, 1, hash(2, 1)), point(3, 1), new byte[0]));

      RuntimeException failure =
          assertThrows(
              RuntimeException.class,
              () -> coordinator.reorgReporting(hash(1, 0), point(1, 0), branch, false));

      assertSame(applyFailure, failure);
      assertEquals(List.of(rollbackFailure), List.of(failure.getSuppressed()));
      assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
      assertArrayEquals(hash(1, 0), db.tip().orElseThrow().hash());
      assertArrayEquals(hash(1, 0), points[0].hash());
      assertArrayEquals(hash(2, 1), points[1].hash(), "failed child still holds partial branch state");
      assertArrayEquals(hash(1, 0), points[2].hash(), "composite still rewinds later children");
    } finally {
      NodeFatal.arm(previous);
    }
  }

  private static byte[] hash(int n, int variant) {
    byte[] hash = new byte[32];
    hash[0] = (byte) variant;
    hash[31] = (byte) n;
    return hash;
  }

  private static LedgerPoint point(int n, int variant) {
    return new LedgerPoint(100L * n, hash(n, variant));
  }

  private static ChainDb.Block block(int n, int variant, byte[] parent) {
    return new ChainDb.Block(
        n, 100L * n, hash(n, variant), parent, new byte[] {(byte) n}, new byte[] {(byte) n});
  }
}
