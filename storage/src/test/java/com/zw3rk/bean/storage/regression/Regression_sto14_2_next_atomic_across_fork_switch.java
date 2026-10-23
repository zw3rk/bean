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
package com.zw3rk.bean.storage.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * STO14-2: {@link ChainDb#next} / {@link ChainDb#nextHeader} resolved {@code afterHash} to a block
 * number and then read the successor in two separate {@code synchronized} acquisitions, so a
 * concurrent {@code switchToFork} could pair a number from the old branch with the new branch's
 * block at that number. The volatile resolution is now atomic under one acquisition.
 */
final class Regression_sto14_2_next_atomic_across_fork_switch {

  private static byte[] hash(int n) {
    return hashV(n, 0);
  }

  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  private static ChainDb.Block forkBlock(int n, int variant, byte[] prev) {
    return new ChainDb.Block(
        n, 100L * n, hashV(n, variant), prev, new byte[] {(byte) (n + 200)}, new byte[] {(byte) n});
  }

  private static ChainDb open(java.nio.file.Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  @Test
  void nextAndNextHeaderSpanSettledToVolatileAndVolatileToVolatile(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i <= 4; i++) {
        db.addBlock(block(i)); // 0..2 settle, recent = {3, 4}
      }
      db.awaitSettled();

      // (+) settled -> volatile: the successor of the settled tip is the volatile front.
      Optional<ImmutableDb.StoredBlock> settledNext = db.next(hash(2));
      assertTrue(settledNext.isPresent(), "settled tip must have a volatile successor");
      assertArrayEquals(hash(3), settledNext.orElseThrow().hash());
      assertTrue(db.nextHeader(hash(2)).isPresent());
      assertArrayEquals(hash(3), db.nextHeader(hash(2)).orElseThrow().hash());

      // (+) volatile -> volatile.
      assertTrue(db.next(hash(3)).isPresent());
      assertArrayEquals(hash(4), db.next(hash(3)).orElseThrow().hash());
      assertTrue(db.nextHeader(hash(3)).isPresent());
      assertArrayEquals(hash(4), db.nextHeader(hash(3)).orElseThrow().hash());

      // (+) tip and unknown hashes have no successor.
      assertTrue(db.next(hash(4)).isEmpty());
      assertTrue(db.nextHeader(hash(4)).isEmpty());
      assertTrue(db.next(hash(99)).isEmpty());
      assertTrue(db.nextHeader(hash(99)).isEmpty());
    }
  }

  @Test
  void nextNeverPairsAnEvictedBranchNumberWithTheNewBranchSuccessor(@TempDir java.nio.file.Path dir)
      throws Exception {
    try (ChainDb db = open(dir, 100)) {
      for (int i = 0; i <= 5; i++) {
        db.addBlock(block(i)); // main chain 0..5, nothing settles (k = 100)
      }
      byte[] ancestor = hash(3);
      List<ChainDb.Block> suffixA =
          List.of(forkBlock(4, 0, ancestor), forkBlock(5, 0, hashV(4, 0)));
      // NOTE: variant 0 at heights 4..5 IS the main chain (hashV(n, 0) == hash(n)); suffixA
      // re-adopts the current suffix while suffixB is the competing fork.
      List<ChainDb.Block> suffixB =
          List.of(forkBlock(4, 1, ancestor), forkBlock(5, 1, hashV(4, 1)));
      byte[] afterHash = hash(4); // volatile on branch A only
      byte[] expectedSuccessor = hash(5); // branch A successor at height 5
      byte[] wrongSuccessor = hashV(5, 1); // branch B block at height 5

      AtomicBoolean stop = new AtomicBoolean(false);
      AtomicLong violations = new AtomicLong(0);
      AtomicBoolean sawExpected = new AtomicBoolean(false);
      AtomicBoolean sawEmpty = new AtomicBoolean(false);
      AtomicReference<String> firstViolation = new AtomicReference<>();
      Thread reader =
          new Thread(
              () -> {
                while (!stop.get()) {
                  Optional<ImmutableDb.StoredBlock> n = db.next(afterHash);
                  if (n.isPresent()) {
                    if (java.util.Arrays.equals(n.get().hash(), expectedSuccessor)) {
                      sawExpected.set(true);
                    } else {
                      violations.incrementAndGet();
                      firstViolation.compareAndSet(null, "next returned " + hex(n.get().hash()));
                    }
                  } else {
                    sawEmpty.set(true);
                  }
                  Optional<ImmutableDb.StoredHeader> h = db.nextHeader(afterHash);
                  if (h.isPresent()) {
                    if (java.util.Arrays.equals(h.get().hash(), expectedSuccessor)) {
                      sawExpected.set(true);
                    } else {
                      violations.incrementAndGet();
                      firstViolation.compareAndSet(
                          null, "nextHeader returned " + hex(h.get().hash()));
                    }
                  } else {
                    sawEmpty.set(true);
                  }
                }
              });
      reader.start();
      try {
        for (int round = 0; round < 3_000; round++) {
          assertTrue(
              db.switchToFork(ancestor, round % 2 == 0 ? suffixB : suffixA),
              "switch must succeed at round " + round);
        }
      } finally {
        stop.set(true);
      }
      reader.join();

      assertEquals(
          0,
          violations.get(),
          "cross-fork successor observed: "
              + firstViolation.get()
              + " (expected only branch-A successor "
              + hex(expectedSuccessor)
              + " or empty; branch-B block "
              + hex(wrongSuccessor)
              + " must never pair with afterHash)");
      assertTrue(sawExpected.get(), "test must observe the branch-A successor at least once");
      assertTrue(sawEmpty.get(), "test must observe the evicted (empty) state at least once");
    }
  }

  private static String hex(byte[] h) {
    StringBuilder sb = new StringBuilder(h.length * 2);
    for (byte b : h) {
      sb.append(Character.forDigit((b >> 4) & 0xF, 16));
      sb.append(Character.forDigit(b & 0xF, 16));
    }
    return sb.toString();
  }
}
