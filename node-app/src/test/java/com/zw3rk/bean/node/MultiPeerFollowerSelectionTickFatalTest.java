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

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.StorageException;
import com.zw3rk.bean.storage.StorageFailures;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class MultiPeerFollowerSelectionTickFatalTest {
  @Test
  void storageFailureInvokesFatalPolicyBeforeRetryHandling(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      MultiPeerFollower follower = follower(db);
      List<Integer> halts = new ArrayList<>();
      List<Long> errorsAtHalt = new ArrayList<>();
      NodeFatal.Halter previous =
          NodeFatal.arm(
              status -> {
                halts.add(status);
                errorsAtHalt.add(follower.selectionTickErrors());
              });
      Predicate<Throwable> previousClassifier =
          NodeFatal.classifyNodeWide(StorageFailures::isStorageFailure);
      try {
        RuntimeException failure =
            new IllegalStateException("selection failed", new StorageException("disk read failed"));
        assertTrue(
            follower.runSelectionTick(
                () -> {
                  throw failure;
                }));
        assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
        assertEquals(List.of(0L), errorsAtHalt, "fatal policy precedes retry accounting");
        assertEquals(1, follower.selectionTickCount());
      } finally {
        NodeFatal.classifyNodeWide(previousClassifier);
        NodeFatal.arm(previous);
      }
    }
  }

  @Test
  void ordinaryFailureStillRetriesAndSuccessfulTickStillRuns(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      MultiPeerFollower follower = follower(db);
      List<Integer> halts = new ArrayList<>();
      NodeFatal.Halter previous = NodeFatal.arm(halts::add);
      Predicate<Throwable> previousClassifier =
          NodeFatal.classifyNodeWide(StorageFailures::isStorageFailure);
      try {
        assertTrue(
            follower.runSelectionTick(
                () -> {
                  throw new IllegalArgumentException("transient candidate failure");
                }));
        assertFalse(follower.runSelectionTick(() -> {}));
        assertEquals(List.of(), halts);
        assertEquals(1, follower.selectionTickErrors());
        assertEquals(2, follower.selectionTickCount());
      } finally {
        NodeFatal.classifyNodeWide(previousClassifier);
        NodeFatal.arm(previous);
      }
    }
  }

  private static MultiPeerFollower follower(ChainDb db) {
    BlockSink sink =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

          @Override
          public void rollbackTo(LedgerPoint point) {}
        };
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, sink),
        new MultiPeerSelection(ChainOrder.conway()),
        () -> null,
        8,
        address -> null,
        Point.ORIGIN,
        0L,
        MultiPeerConfig.defaults());
  }
}
