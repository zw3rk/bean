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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S3a fix B: batch durability of {@link TxRangeRootStoreFile} for the off-box tool. Appends are not
 * durable one by one; {@link TxRangeRootStoreFile#commit()} makes a whole batch durable. The node's
 * per-append path and its open policy are unchanged (pinned below).
 */
final class TxRangeRootStoreFileBatchTest {

  private static final int MAGIC = 764824073;
  private static final long LEN = TxRangeRootStore.BLOCK_RANGE_LENGTH;

  /** The same deterministic history for every store: 20 windows, every 4th window empty. */
  private static final int WINDOWS = 20;

  private static byte[] rootOf(int window) {
    byte[] r = new byte[window % 5 == 0 ? TxRangeRootStore.RAW_SINGLE_LEAF_SIZE : 32];
    Arrays.fill(r, (byte) (window + 1));
    return r;
  }

  private static void applyWindow(TxRangeRootStoreFile s, int w) throws IOException {
    if (w % 4 == 3) {
      s.appendEmpty(w * LEN);
    } else {
      s.append(w * LEN, rootOf(w));
    }
  }

  private static void applyFrom(TxRangeRootStoreFile s, int fromWindow, int toExclusive)
      throws IOException {
    for (int w = fromWindow; w < toExclusive; w++) {
      applyWindow(s, w);
    }
  }

  private static byte[] read(Path dir, String name) throws IOException {
    return Files.readAllBytes(dir.resolve(name));
  }

  private static void assertSameFiles(Path expected, Path actual, String why) throws IOException {
    assertArrayEquals(read(expected, "ctx-ranges.bin"), read(actual, "ctx-ranges.bin"), why);
    assertArrayEquals(read(expected, "ctx-ranges.ckpt"), read(actual, "ctx-ranges.ckpt"), why);
  }

  /** The sequential per-append store: the reference every batched build must equal. */
  private static Path reference(Path dir) throws IOException {
    Path ref = dir.resolve("reference");
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.open(ref, MAGIC)) {
      applyFrom(s, 0, WINDOWS);
    }
    return ref;
  }

  @Test
  void aBatchedBuildIsByteIdenticalToTheSequentialPerAppendBuild(@TempDir Path dir)
      throws IOException {
    Path ref = reference(dir);
    Path batched = dir.resolve("batched");
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.openBatched(batched, MAGIC)) {
      applyFrom(s, 0, 7);
      s.commit();
      applyFrom(s, 7, 13);
      s.commit();
      applyFrom(s, 13, WINDOWS);
      s.commit();
    }
    assertSameFiles(ref, batched, "ctx-ranges.bin/.ckpt must equal the per-append build");
  }

  @Test
  void aCommittedBatchedStoreOpensWithTheNodesOwnOpen(@TempDir Path dir) throws IOException {
    Path batched = dir.resolve("batched");
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.openBatched(batched, MAGIC)) {
      applyFrom(s, 0, WINDOWS);
      s.commit();
    }
    try (TxRangeRootStoreFile ref = TxRangeRootStoreFile.open(reference(dir), MAGIC);
        TxRangeRootStoreFile s = TxRangeRootStoreFile.open(batched, MAGIC)) {
      assertEquals(ref.settledEnd(), s.settledEnd());
      assertEquals(ref.peaks().size(), s.peaks().size());
      assertArrayEquals(ref.rootWithTail(List.of()), s.rootWithTail(List.of()));
    }
  }

  @Test
  void nothingIsDurableBeforeCommitAndAReopenRollsTheBatchBack(@TempDir Path dir)
      throws IOException {
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.openBatched(dir, MAGIC)) {
      applyFrom(s, 0, 6);
      s.commit();
      applyFrom(s, 6, 12); // never committed: the "kill"
      assertEquals(12 * LEN, s.settledEnd(), "in memory the batch is visible");
    }
    long before = Files.size(dir.resolve("ctx-ranges.bin"));
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.openBatched(dir, MAGIC)) {
      assertEquals(6 * LEN, s.settledEnd(), "reopens at the last commit");
      assertTrue(Files.size(dir.resolve("ctx-ranges.bin")) < before, "the tail was truncated");
      applyFrom(s, 6, WINDOWS);
      s.commit();
    }
    assertSameFiles(reference(dir), dir, "the resumed build equals the unbroken one");
  }

  @Test
  void theNodesOpenStillRefusesAMultiRecordUncommittedTail(@TempDir Path dir) throws IOException {
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.openBatched(dir, MAGIC)) {
      applyFrom(s, 0, 2);
      s.commit();
      applyFrom(s, 2, 12); // many records past the checkpoint
    }
    assertThrows(
        IOException.class,
        () -> TxRangeRootStoreFile.open(dir, MAGIC).close(),
        "the per-append open policy (at most one record) is unchanged");
  }

  @Test
  void commitOnAPerAppendStoreAndWithNothingPendingIsANoOp(@TempDir Path dir) throws IOException {
    Path ref = dir.resolve("ref");
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.open(ref, MAGIC)) {
      applyFrom(s, 0, 4);
      byte[] ckpt = read(ref, "ctx-ranges.ckpt");
      s.commit();
      assertArrayEquals(ckpt, read(ref, "ctx-ranges.ckpt"));
    }
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.openBatched(dir.resolve("b"), MAGIC)) {
      s.commit();
      s.commit();
    }
  }

  // ---- fault injection: a kill at EVERY write/force/rename step -------------------------------

  /** Thrown by the injector to model the process dying at a step. */
  private static final class Killed extends IOException {
    Killed(String step, int n) {
      super("killed at step " + n + " (" + step + ")");
    }
  }

  /** Counts every step; kills at {@code killAt} (1-based; 0 = never). Tracks the forced length. */
  private static class Injector implements TxRangeRootStoreFile.Faults {
    final int killAt;
    int steps;
    final List<String> names = new ArrayList<>();

    Injector(int killAt) {
      this.killAt = killAt;
    }

    @Override
    public void at(String step) throws IOException {
      steps++;
      names.add(step);
      if (steps == killAt) {
        throw new Killed(step, steps);
      }
    }
  }

  /** The build script: three batches, a commit after each (what the runner does per chunk). */
  private static void script(TxRangeRootStoreFile s) throws IOException {
    applyFrom(s, 0, 7);
    s.commit();
    applyFrom(s, 7, 13);
    s.commit();
    applyFrom(s, 13, WINDOWS);
    s.commit();
  }

  @Test
  void aKillAtAnyStepReopensAtALastCommitAndTheResumedRunProducesTheSameFiles(@TempDir Path dir)
      throws IOException {
    Path ref = reference(dir);
    Injector dry = new Injector(0);
    try (TxRangeRootStoreFile s =
        TxRangeRootStoreFile.openBatched(dir.resolve("dry"), MAGIC, dry)) {
      script(s);
    }
    int total = dry.steps;
    // data.write per record, plus per commit: data.force, ckpt.write/force/rename/dirsync, done.
    assertTrue(total > 20, "the injector must see every step, saw " + dry.names);
    assertTrue(
        dry.names.containsAll(
            List.of(
                "data.write",
                "data.force",
                "ckpt.write",
                "ckpt.force",
                "ckpt.rename",
                "ckpt.dirsync",
                "commit.done")),
        dry.names.toString());

    // Each commit is exactly: data force, then the checkpoint's write/force/rename/dir sync. The
    // record bytes are durable before any checkpoint can cover them.
    String commitSeq = "data.force,ckpt.write,ckpt.force,ckpt.rename,ckpt.dirsync,commit.done";
    String joined = String.join(",", dry.names);
    assertEquals(3, joined.split(commitSeq, -1).length - 1, "three commits in order: " + joined);

    for (int killAt = 1; killAt <= total; killAt++) {
      for (boolean powerLoss : new boolean[] {false, true}) {
        Path d = dir.resolve("k" + killAt + (powerLoss ? "p" : ""));
        long[] lastForced = {0};
        // The data file's length at the last completed force: what a power cut would keep.
        Injector inj =
            new Injector(killAt) {
              @Override
              public void at(String step) throws IOException {
                if (step.equals("ckpt.write")) {
                  lastForced[0] = sizeOf(d); // data.force has just completed
                }
                super.at(step);
              }
            };
        TxRangeRootStoreFile victim = TxRangeRootStoreFile.openBatched(d, MAGIC, inj);
        lastForced[0] = sizeOf(d); // the header written at creation is durable
        try {
          script(victim);
        } catch (Killed expected) {
          // the process dies here: the channel is simply abandoned
        }
        abandon(victim);
        if (powerLoss) {
          try (FileChannel ch =
              FileChannel.open(d.resolve("ctx-ranges.bin"), StandardOpenOption.WRITE)) {
            ch.truncate(Math.min(ch.size(), lastForced[0]));
          }
        }
        try (TxRangeRootStoreFile r = TxRangeRootStoreFile.openBatched(d, MAGIC)) {
          long at = r.settledEnd();
          assertTrue(
              at == 0 || at == 7 * LEN || at == 13 * LEN || at == WINDOWS * LEN,
              "reopens at a commit boundary (kill " + killAt + "): " + at);
          applyFrom(r, (int) (at / LEN), WINDOWS);
          r.commit();
        }
        assertSameFiles(
            ref, d, "resume after a kill at step " + killAt + " powerLoss=" + powerLoss);
      }
    }
  }

  private static long sizeOf(Path dir) {
    try {
      return Files.size(dir.resolve("ctx-ranges.bin"));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The killed process never closes anything; close only to release the descriptor. */
  private static void abandon(TxRangeRootStoreFile s) {
    try {
      s.close();
    } catch (IOException ignored) {
      // irrelevant
    }
  }
}
