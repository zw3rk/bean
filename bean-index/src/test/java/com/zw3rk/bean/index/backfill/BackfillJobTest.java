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
package com.zw3rk.bean.index.backfill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link BackfillJob}: run a full re-fold into a shadow, then atomically swap it in — in parallel
 * with the live system, with a queryable progress surface. Exercised with a real {@link
 * ImmutableDb} and a recording {@link BackfillTarget} that models "live" vs "shadow" so we can
 * assert the live side is never mutated until the swap, and never mutated at all on abort.
 */
final class BackfillJobTest {

  @TempDir Path dir;

  private static final ImmutableDbBackfill.BlockDecoder STUB =
      sb ->
          Optional.of(
              new IngestBlock(
                  new IndexPoint(sb.point().slot(), sb.point().hash()),
                  sb.blockNumber(),
                  List.of()));

  /**
   * A target that mirrors the ClickHouse/dir contract: shadow rows are invisible to "live" until
   * commit.
   */
  private static final class RecordingTarget implements BackfillTarget {
    final List<String> live = new CopyOnWriteArrayList<>();
    final List<String> shadow = new CopyOnWriteArrayList<>();
    volatile boolean committed;
    volatile boolean aborted;
    volatile int beginCount;

    void writeShadow(String row) {
      shadow.add(row);
    }

    @Override
    public void beginShadow() {
      beginCount++;
      shadow.clear();
    }

    @Override
    public void commit() {
      if (committed || aborted) {
        return;
      }
      live.clear();
      live.addAll(shadow); // the swap: live atomically becomes the shadow contents
      committed = true;
    }

    @Override
    public void abort() {
      aborted = true;
      shadow.clear(); // live untouched
    }
  }

  private SettledBlockReader db(String name, int n) {
    Path root = dir.resolve(name);
    try (ImmutableDb db = new ImmutableDb(root)) {
      for (int i = 0; i < n; i++) {
        db.append(i, i * 10L, uniqueHash(i), new byte[] {1}, new byte[] {2});
      }
    }
    return SettledBlockReader.open(root);
  }

  private static byte[] uniqueHash(long value) {
    byte[] hash = new byte[32];
    for (int byteIndex = 0; byteIndex < Long.BYTES; byteIndex++) {
      hash[hash.length - 1 - byteIndex] = (byte) (value >>> (byteIndex * Byte.SIZE));
    }
    return hash;
  }

  @Test
  void runFoldsEveryBlockIntoShadowThenSwapsAndReportsDone() {
    try (SettledBlockReader db = db("job-run.dat", 5)) {
      RecordingTarget target = new RecordingTarget();
      InMemoryBackfillProgressSink progress = new InMemoryBackfillProgressSink();

      BackfillJob.Result result =
          BackfillJob.run(
              new BackfillJob.Spec(
                  "protocol-version",
                  "preview",
                  db,
                  STUB,
                  null,
                  null,
                  block -> target.writeShadow("b" + block.blockNo()),
                  null,
                  target,
                  progress,
                  1,
                  false));

      assertEquals(BackfillState.DONE, result.state());
      assertEquals(5, result.blocksFolded());
      assertTrue(target.committed, "the shadow was swapped in");
      assertEquals(
          List.of("b0", "b1", "b2", "b3", "b4"), target.live, "live now holds the full re-fold");

      BackfillProgress last = progress.latest("protocol-version").orElseThrow();
      assertEquals(BackfillState.DONE, last.state());
      assertEquals(100.0, last.pct(), 1e-9, "a completed backfill reports 100%");
      assertEquals(5, last.blocksDone());
    }
  }

  @Test
  void liveIsUntouchedUntilTheSwap() {
    // While the fold runs, the target's "live" list must stay empty; only commit populates it.
    try (SettledBlockReader db = db("job-live.dat", 3)) {
      RecordingTarget target = new RecordingTarget();
      List<Integer> liveSizeDuringFold = new CopyOnWriteArrayList<>();

      BackfillJob.run(
          new BackfillJob.Spec(
              "x",
              "preview",
              db,
              STUB,
              null,
              null,
              block -> {
                target.writeShadow("b" + block.blockNo());
                liveSizeDuringFold.add(target.live.size());
              },
              null,
              target,
              null,
              1,
              false));

      assertTrue(
          liveSizeDuringFold.stream().allMatch(sz -> sz == 0),
          "live had zero rows throughout the fold: " + liveSizeDuringFold);
      assertEquals(3, target.live.size(), "live is populated only by the atomic swap");
    }
  }

  @Test
  void abortMidFoldLeavesLiveIntactAndReportsAborted() throws InterruptedException {
    try (SettledBlockReader db = db("job-abort.dat", 10_000)) {
      RecordingTarget target = new RecordingTarget();
      // Seed a pre-existing "live" set so we can prove abort does not touch it.
      target.live.add("pre-existing");
      InMemoryBackfillProgressSink progress = new InMemoryBackfillProgressSink();

      CountDownLatch folding = new CountDownLatch(1);
      AtomicBoolean released = new AtomicBoolean();

      BackfillJob.Handle handle =
          BackfillJob.start(
              new BackfillJob.Spec(
                  "abortable",
                  "preview",
                  db,
                  STUB,
                  null,
                  null,
                  block -> {
                    target.writeShadow("b" + block.blockNo());
                    folding.countDown();
                    // Hold the fold open long enough for the test to request an abort.
                    while (!released.get()) {
                      Thread.onSpinWait();
                    }
                  },
                  null,
                  target,
                  progress,
                  1,
                  false));

      assertTrue(folding.await(5, TimeUnit.SECONDS), "the fold started");
      handle.abort();
      released.set(true);
      BackfillJob.Result result = handle.await();

      assertEquals(BackfillState.ABORTED, result.state());
      assertFalse(target.committed, "an aborted job never swaps");
      assertTrue(target.aborted, "the shadow was discarded");
      assertEquals(List.of("pre-existing"), target.live, "live is exactly as it was before");
    }
  }

  @Test
  void emptyFoldAbortsRatherThanSwappingAnEmptyIndexOverLive() {
    // Safety: an empty shadow must not be swapped over a populated live table (would wipe it).
    try (SettledBlockReader db = db("job-empty.dat", 0)) {
      RecordingTarget target = new RecordingTarget();
      target.live.add("keep-me");

      BackfillJob.Result result =
          BackfillJob.run(
              new BackfillJob.Spec(
                  "empty",
                  "preview",
                  db,
                  STUB,
                  null,
                  null,
                  block -> {},
                  null,
                  target,
                  null,
                  1,
                  false));

      assertEquals(BackfillState.ABORTED, result.state());
      assertFalse(target.committed);
      assertEquals(List.of("keep-me"), target.live, "an empty backfill leaves live intact");
    }
  }

  @Test
  void emptyFoldCommitsWhenExplicitlyAllowed() {
    try (SettledBlockReader db = db("job-empty-ok.dat", 0)) {
      RecordingTarget target = new RecordingTarget();
      target.live.add("stale");

      BackfillJob.Result result =
          BackfillJob.run(
              new BackfillJob.Spec(
                  "empty-ok",
                  "preview",
                  db,
                  STUB,
                  null,
                  null,
                  block -> {},
                  null,
                  target,
                  null,
                  1,
                  true));

      assertEquals(BackfillState.DONE, result.state());
      assertTrue(target.committed);
      assertTrue(target.live.isEmpty(), "commitOnEmpty swaps the empty shadow in");
    }
  }

  @Test
  void finishHookRunsAfterFoldAndBeforeCommit() {
    try (SettledBlockReader db = db("job-finish.dat", 3)) {
      RecordingTarget target = new RecordingTarget();
      List<String> order = new CopyOnWriteArrayList<>();

      BackfillJob.run(
          new BackfillJob.Spec(
              "finish",
              "preview",
              db,
              STUB,
              null,
              null,
              block -> {
                order.add("fold-" + block.blockNo());
                target.writeShadow("b" + block.blockNo());
              },
              () -> {
                order.add("finish");
                assertFalse(target.committed, "finish runs before the swap");
                target.writeShadow("serialized");
              },
              target,
              null,
              1,
              false));

      assertEquals("finish", order.get(order.size() - 1), "finish runs after every fold");
      assertTrue(target.live.contains("serialized"), "finish output is included in the swap");
    }
  }
}
