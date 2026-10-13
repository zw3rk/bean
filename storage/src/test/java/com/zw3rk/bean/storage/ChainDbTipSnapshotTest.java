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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ChainDb#tip()} reads the volatile fragment's published snapshot without taking the
 * instance monitor, so the guarantee the monitor used to provide — that a reorg is atomic to a tip
 * reader — has to come from somewhere else. It comes from the fragment's bulk barrier: a fork
 * switch (one rollback plus N re-appends) publishes exactly one view.
 *
 * <p>This is a guard, not a reproducer: the monitor-taking {@code tip()} this replaces satisfied it
 * too. What it pins down is that the replacement did not quietly give it up — a tip reader must
 * only ever see a chain the node actually selected, never a partially-applied branch. The forge
 * path picks the parent it builds on from exactly this read.
 */
final class ChainDbTipSnapshotTest {

  private static final int BRANCH_LENGTH = 128;
  private static final int SWITCHES = 20;

  private static byte[] hash(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) (n >> 8);
    h[29] = (byte) variant;
    return h;
  }

  private static ChainDb.Block block(int n, int variant, byte[] prev) {
    return new ChainDb.Block(
        n, 100L * n, hash(n, variant), prev, new byte[] {(byte) (n + variant)}, new byte[] {
          (byte) n
        });
  }

  /** A branch of {@link #BRANCH_LENGTH} blocks on {@code variant}, forking off {@code ancestor}. */
  private static List<ChainDb.Block> branch(int firstBlockNo, int variant, byte[] ancestor) {
    List<ChainDb.Block> blocks = new ArrayList<>(BRANCH_LENGTH);
    byte[] prev = ancestor;
    for (int n = firstBlockNo; n < firstBlockNo + BRANCH_LENGTH; n++) {
      ChainDb.Block b = block(n, variant, prev);
      blocks.add(b);
      prev = b.hash();
    }
    return blocks;
  }

  @Test
  void aTipReaderNeverSeesAForkSwitchHalfApplied(@TempDir java.nio.file.Path dir) throws Exception {
    // k far above anything we build, so the settler never touches the fragment and every tip the
    // reader can see comes from a switch, not a settle.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1_000_000)) {
      byte[] prev = new byte[0];
      for (int n = 0; n <= 3; n++) {
        ChainDb.Block b = block(n, 0, prev);
        assertTrue(db.addBlock(b), "main chain block " + n);
        prev = b.hash();
      }
      byte[] ancestor = hash(3, 0);
      List<ChainDb.Block> branchA = branch(4, 1, ancestor);
      List<ChainDb.Block> branchB = branch(4, 2, ancestor);

      // Every tip a switch is allowed to publish: the pre-switch chain and the two branch tips.
      Set<String> permitted =
          new HashSet<>(
              List.of(
                  hex(hash(3, 0)),
                  hex(branchA.get(BRANCH_LENGTH - 1).hash()),
                  hex(branchB.get(BRANCH_LENGTH - 1).hash())));

      Set<String> observed = ConcurrentHashMap.newKeySet();
      AtomicBoolean stop = new AtomicBoolean();
      // The writer starts only after the reader has taken a first sample, so a loaded host cannot
      // finish every switch before the reader runs (X11).
      java.util.concurrent.CountDownLatch firstSample = new java.util.concurrent.CountDownLatch(1);
      Thread reader =
          Thread.ofPlatform()
              .name("tip-reader")
              .start(
                  () -> {
                    while (!stop.get()) {
                      db.tip().map(StoredBlock::hash).map(ChainDbTipSnapshotTest::hex)
                          .ifPresent(observed::add);
                      firstSample.countDown();
                    }
                  });

      try {
        assertTrue(firstSample.await(30, TimeUnit.SECONDS), "the reader took no first sample");
        for (int round = 0; round < SWITCHES; round++) {
          assertTrue(db.switchToFork(ancestor, branchA), "switch to branch A, round " + round);
          assertTrue(db.switchToFork(ancestor, branchB), "switch to branch B, round " + round);
        }
      } finally {
        stop.set(true);
        reader.join(TimeUnit.SECONDS.toMillis(10));
      }

      assertTrue(
          observed.contains(hex(branchA.get(BRANCH_LENGTH - 1).hash()))
              || observed.contains(hex(branchB.get(BRANCH_LENGTH - 1).hash())),
          "the reader must actually have sampled during the switches; saw " + observed.size());
      observed.removeAll(permitted);
      assertTrue(
          observed.isEmpty(),
          "tip() exposed a chain the node never selected (a half-applied reorg): " + observed);
    }
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }
}
