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

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ChainDb.AdoptionObserver}, the adoption seam the node's {@code bean.block.Adopted} event
 * (and so {@code bean_blocks_adopted_total} / {@code bean_last_adopted_slot}) hangs off. It hears
 * exactly the blocks that join the chain, in chain order: a linked public append and each new block
 * of a committed fork switch. It never hears a refused append, a refused, guard-aborted or failed
 * switch, the restore of a displaced suffix, a bare rollback, or the reload of the volatile
 * fragment on open.
 */
final class ChainDbAdoptionObserverTest {

  /** What the observer heard: block number, slot, and the store tip read during the call. */
  private record Heard(long blockNo, long slotNo, long tipBlockNoDuringCall) {}

  private static final class Recorder implements ChainDb.AdoptionObserver {
    private final List<Heard> heard = new ArrayList<>();
    private ChainDb db;

    @Override
    public void adopted(long blockNo, long slotNo, byte[] hash) {
      heard.add(new Heard(blockNo, slotNo, db.tip().orElseThrow().blockNo()));
    }

    Recorder on(ChainDb chainDb) {
      this.db = chainDb;
      chainDb.adoptionObserver(this);
      return this;
    }

    List<Long> blockNos() {
      return heard.stream().map(Heard::blockNo).toList();
    }
  }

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
  void appendsAndCommittedSwitchesReportEachNewBlockInChainOrder(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      Recorder r = new Recorder().on(db);
      for (int n = 0; n <= 3; n++) {
        assertTrue(db.addBlock(block(n)));
      }
      assertTrue(db.addBlockTimed(block(4), new long[ChainDb.TIMED_LEN]));
      assertEquals(List.of(0L, 1L, 2L, 3L, 4L), r.blockNos(), "every linked append, in order");

      // A pure extension by fork switch, then a reorg off 3 that displaces 4 and adopts 4', 5'.
      assertTrue(db.switchToFork(hash(4, 0), List.of(block(5))));
      assertTrue(db.switchToFork(hash(3, 0), List.of(fork(4, 3, 7, 0), fork(5, 4, 7, 7))));
      // The guarded switch, switched.
      assertTrue(
          db.switchToForkGuarded(hash(5, 7), List.of(fork(6, 5, 7, 7)), false, () -> true, List::of)
              .switched());

      assertEquals(List.of(0L, 1L, 2L, 3L, 4L, 5L, 4L, 5L, 6L), r.blockNos());
      Heard reorgTip = r.heard.get(7);
      assertEquals(507, reorgTip.slotNo(), "the reorg reports the new branch's blocks");
      assertEquals(
          5,
          reorgTip.tipBlockNoDuringCall(),
          "on a switch the observer runs after the switched tip is published");
    }
  }

  @Test
  void refusalsAbortsAndRollbacksReportNothing(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int n = 0; n <= 3; n++) {
        assertTrue(db.addBlock(block(n)));
      }
      Recorder r = new Recorder().on(db);

      assertFalse(db.addBlock(fork(9, 7, 0, 0)), "fixture: does not link");
      assertFalse(
          db.switchToFork(hash(1, 0), List.of(fork(2, 1, 5, 0), fork(3, 1, 5, 9))),
          "fixture: a malformed branch is refused before any mutation");
      assertFalse(db.switchToFork(hash(42, 42), List.of(fork(4, 3, 5, 0))), "unknown ancestor");
      assertTrue(
          db.switchToForkGuarded(hash(3, 0), List.of(block(4)), false, () -> false, List::of)
              .guardAborted());
      assertTrue(db.rollbackTo(hash(2, 0)));
      assertEquals(2, db.tip().orElseThrow().blockNo(), "fixture: the bare rollback happened");

      assertEquals(List.of(), r.blockNos(), "nothing joined the chain");
    }
  }

  @Test
  void aFailedSwitchAndItsRestoreReportNothing(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int n = 0; n <= 3; n++) {
        assertTrue(db.addBlock(block(n)));
      }
      Recorder r = new Recorder().on(db);
      db.setMidSwitchHookForTest(
          () -> {
            throw new IllegalStateException("injected mid-switch failure");
          });

      assertFalse(
          db.switchToFork(
              hash(1, 0), List.of(fork(2, 1, 5, 0), fork(3, 2, 5, 5), fork(4, 3, 5, 5))),
          "the switch failed after its rollback");
      assertArrayEquals(hash(3, 0), db.tip().orElseThrow().hash(), "the displaced suffix is back");
      assertTrue(db.get(hash(2, 5)).isEmpty(), "no branch block stayed");
      assertEquals(List.of(), r.blockNos(), "neither the branch nor the restore was reported");

      db.setMidSwitchHookForTest(null);
      assertTrue(db.addBlock(block(4)));
      assertEquals(List.of(4L), r.blockNos(), "positive control: the next append is reported");
    }
  }

  @Test
  void reopeningAndReloadingTheVolatileFragmentReportsNothing(@TempDir Path dir) {
    Path sidecar = dir.resolve("volatile-fragment");
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            2,
            sidecar,
            ChainDbAdoptionObserverTest::valid)) {
      for (int n = 0; n <= 4; n++) {
        assertTrue(db.addBlock(block(n)));
      }
      db.awaitSettled();
    }
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            2,
            sidecar,
            ChainDbAdoptionObserverTest::valid)) {
      // Installed right after construction, exactly as FullNodeMain#openChainDb does.
      Recorder r = new Recorder().on(db);
      assertEquals(4, db.tip().orElseThrow().blockNo(), "fixture: the volatile window reloaded");
      assertEquals(List.of(), r.blockNos(), "the resumed tip is not an adoption");
      assertTrue(db.addBlock(block(5)));
      assertEquals(List.of(5L), r.blockNos(), "the first adoption after the restart is reported");
    }
  }

  @Test
  void aThrowingObserverIsCountedAndNeverChangesTheChain(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      db.adoptionObserver(
          (blockNo, slotNo, hash) -> {
            throw new IllegalStateException("observer broken");
          });
      for (int n = 0; n <= 2; n++) {
        assertTrue(db.addBlock(block(n)), "the append still links");
      }
      assertTrue(db.switchToFork(hash(2, 0), List.of(block(3))), "the switch still commits");
      assertEquals(3, db.tip().orElseThrow().blockNo());
      assertEquals(4, db.adoptionObserverFailures(), "every throw is counted (only the 1st logs)");

      db.adoptionObserver(null);
      assertEquals(0, db.adoptionObserverFailures(), "a new observer starts a fresh count");
      assertTrue(db.addBlock(block(4)));
      assertEquals(0, db.adoptionObserverFailures());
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
