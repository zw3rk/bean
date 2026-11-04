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

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ChainDb#appendCount()} (E53): only a successful public {@code addBlock} / {@code
 * addBlockTimed} counts. A fork switch (fast or fenced, guarded or not), a rollback, a refused
 * append and a fast-restart reload of the volatile fragment never do — the multi-peer producer
 * reads the count as "blocks bean forged itself", and network blocks arrive by fork switch.
 */
final class ChainDbAppendCountTest {

  private static byte[] hash(int n, int tag) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) tag;
    return h;
  }

  private static ChainDb.Block block(int n) {
    return fork(n, n - 1, 0, 0);
  }

  /** Block {@code n} (tag {@code tag}) on parent {@code prev} (tag {@code prevTag}). */
  private static ChainDb.Block fork(int n, int prev, int tag, int prevTag) {
    byte[] prevHash = prev < 0 ? new byte[0] : hash(prev, prevTag);
    byte[] header = new byte[1 + prevHash.length];
    header[0] = (byte) (n + 100);
    System.arraycopy(prevHash, 0, header, 1, prevHash.length);
    return new ChainDb.Block(
        n, 100L * n + tag, hash(n, tag), prevHash, header, new byte[] {(byte) n});
  }

  @Test
  void onlySuccessfulPublicAppendsCount(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      assertEquals(0, db.appendCount());
      for (int n = 0; n <= 3; n++) {
        assertTrue(db.addBlock(block(n)));
      }
      assertEquals(4, db.appendCount());
      assertFalse(db.addBlock(fork(9, 7, 0, 0)), "fixture: does not link");
      assertEquals(4, db.appendCount(), "a refused append does not count");
      long[] out = new long[ChainDb.TIMED_LEN];
      assertTrue(db.addBlockTimed(block(4), out));
      assertEquals(5, db.appendCount(), "the forge's timed append counts");
    }
  }

  @Test
  void forkSwitchesAndRollbacksNeverCount(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int n = 0; n <= 3; n++) {
        assertTrue(db.addBlock(block(n)));
      }
      long before = db.appendCount();
      // A pure extension adopted by fork switch (how a network block lands on our tip).
      assertTrue(db.switchToFork(hash(3, 0), List.of(block(4))));
      assertEquals(4, db.tip().orElseThrow().blockNo());
      // A real reorg: roll back to 2 and adopt 3', 4', 5'.
      assertTrue(
          db.switchToFork(
              hash(2, 0), List.of(fork(3, 2, 7, 0), fork(4, 3, 7, 7), fork(5, 4, 7, 7))));
      assertEquals(5, db.tip().orElseThrow().blockNo());
      // The guarded switch: switched, and guard-aborted.
      ChainDb.GuardedFork g =
          db.switchToForkGuarded(
              hash(5, 7), List.of(fork(6, 5, 7, 7)), false, () -> true, List::of);
      assertTrue(g.switched());
      ChainDb.GuardedFork aborted =
          db.switchToForkGuarded(
              hash(6, 7), List.of(fork(7, 6, 7, 7)), false, () -> false, List::of);
      assertTrue(aborted.guardAborted());
      // A plain rollback.
      assertTrue(db.rollbackTo(hash(4, 7)));
      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertEquals(before, db.appendCount(), "no fork switch or rollback counted");
    }
  }

  @Test
  void theFencedSwitchFromTheSettledTipDoesNotCount(@TempDir Path dir) {
    // k=2: blocks 0,1,2 settle, 3,4 stay volatile; a switch anchored at the settled tip (2) takes
    // the fenced path that clears the whole volatile fragment and re-appends internally.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2)) {
      for (int n = 0; n <= 4; n++) {
        assertTrue(db.addBlock(block(n)));
      }
      db.awaitSettled();
      long before = db.appendCount();
      assertTrue(db.switchToFork(hash(2, 0), List.of(fork(3, 2, 5, 0), fork(4, 3, 5, 5))));
      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertEquals(before, db.appendCount());
    }
  }

  @Test
  void aFastRestartReloadStartsTheCountAtZero(@TempDir Path dir) {
    Path sidecar = dir.resolve("volatile-fragment");
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")), 2, sidecar, ChainDbAppendCountTest::valid)) {
      for (int n = 0; n <= 4; n++) {
        assertTrue(db.addBlock(block(n)));
      }
      db.awaitSettled();
      assertEquals(5, db.appendCount());
    }
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")), 2, sidecar, ChainDbAppendCountTest::valid)) {
      assertEquals(4, db.tip().orElseThrow().blockNo(), "fixture: the volatile window reloaded");
      assertEquals(0, db.appendCount(), "reloaded blocks are not this run's appends");
    }
  }

  private static boolean valid(StoredBlock block, byte[] expectedParentHash) {
    int n = Byte.toUnsignedInt(block.body()[0]);
    return block.blockNo() == n
        && Arrays.equals(block.hash(), hash(n, 0))
        && Arrays.equals(
            Arrays.copyOfRange(block.header(), 1, block.header().length), expectedParentHash);
  }
}
