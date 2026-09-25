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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (S-FLUSH, flush half): a flush whose commit fails must publish nothing.
 *
 * <p><b>The defect.</b> {@code LsmUtxoStore.flush} prepended the new run to {@code runs} and
 * advanced {@code highestFlushedSlot} <em>before</em> {@code persistManifest()}, the step that can
 * fail (write, fsync, rename, directory fsync). A failure there left the run visible to readers
 * while the settled keys were still in the memtable as {@code Present}. {@code delete} treats a
 * memtable {@code Present} as "never flushed" and just removes it — no tombstone — so the next
 * spend of such a key on the <em>same</em> live store dropped the memtable copy and the published
 * run's copy came straight back: a spent UTxO resurrected, and the retried flush then wrote that
 * into the manifest. {@code FullNodeMain}'s overlay checkpoint loop catches the exception and keeps
 * going on the same store, so this is the live path, not a crash path.
 *
 * <p>The existing {@code flushCrashPublishesOnlyACompleteOldOrNewGeneration} closes and reopens
 * after the fault; it never spends on the same instance, which is where the damage is.
 *
 * <p><b>Also covered.</b> Two wedges on the same path: a failure after the run files exist but
 * before {@code nextRunSeq} advanced made every retry refuse to replace those files, and a failure
 * before the manifest temporary was renamed left a {@code .tmp} that made every later manifest
 * write refuse to run. Either one silently stops durable settling.
 *
 * <p><b>Seam.</b> {@link RollbackUtxoStoreSupport#runAtForTest} throws at each failure-capable step
 * of the commit — a plain in-process failure, not the crash model, because the defect is what the
 * surviving process does next.
 */
final class Regression_s_flush_failed_commit_publishes_nothing {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  /** Every step of a flush commit that can fail after the run has been built. */
  private static final List<RollbackUtxoStoreSupport.FaultPoint> COMMIT_STEPS =
      List.of(
          RollbackUtxoStoreSupport.FaultPoint.AFTER_RUN_WRITE,
          RollbackUtxoStoreSupport.FaultPoint.MANIFEST_TEMP_FSYNC,
          RollbackUtxoStoreSupport.FaultPoint.MANIFEST_PUBLISH,
          RollbackUtxoStoreSupport.FaultPoint.MANIFEST_DIRECTORY_FSYNC);

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[31] = (byte) n;
    return id;
  }

  /**
   * (−) Fail the commit, spend the key on the same store, and prove the spend holds live, after a
   * retried flush, and across a reopen — and that the store still flushes afterwards.
   */
  @Test
  void aFailedCommitPublishesNothingAndALaterSpendHolds(@TempDir Path dir) {
    // assertAll, not a loop: every commit step reports on its own, so one red step cannot hide
    // another.
    assertAll(
        COMMIT_STEPS.stream().map(step -> (Executable) () -> failTheCommitThenSpend(dir, step)));
  }

  private static void failTheCommitThenSpend(Path dir, RollbackUtxoStoreSupport.FaultPoint step)
      throws Exception {
    Path root = dir.resolve(step.name().toLowerCase());
    byte[] a = txId(1); // settled in an earlier, committed run
    byte[] k = txId(2); // the key whose flush fails, then gets spent
    byte[] c = txId(4); // written before the retry, so the retry must build a real run
    byte[] b = txId(3); // written after recovery, proves the store is still writable
    try (LsmUtxoStore store = LsmUtxoStore.create(root, BPK)) {
      store.put(a, 0, new byte[] {1}, 1);
      store.flush(1);
      store.put(k, 0, new byte[] {2}, 2);

      try (AutoCloseable hook =
          RollbackUtxoStoreSupport.runAtForTest(
              step,
              () -> {
                throw new RollbackUtxoStoreSupport.InjectedFailure(step.name());
              })) {
        assertThrows(
            RollbackUtxoStoreSupport.InjectedFailure.class, () -> store.flush(2), step.name());
      }

      // The live process carries on and spends k.
      store.delete(k, 0, 3);
      assertFalse(
          store.lookup(k, 0) instanceof UtxoLookup.Present,
          step.name() + ": a spent output must not be resurrected by the failed flush's run");

      assertEquals(1, store.runCount(), step.name() + ": the failed run must not be visible");
      assertEquals(
          1, store.highestFlushedSlot(), step.name() + ": nor may the flushed frontier move");

      // The retry must not wedge, and must not bring k back either.
      store.put(c, 0, new byte[] {4}, 3);
      store.flush(3);
      assertArrayEquals(new byte[] {4}, store.get(c, 0).orElseThrow(), step.name());
      assertFalse(store.lookup(k, 0) instanceof UtxoLookup.Present, step.name());
      assertArrayEquals(new byte[] {1}, store.get(a, 0).orElseThrow(), step.name());
      assertEquals(3, store.highestFlushedSlot(), step.name());
    }

    try (LsmUtxoStore reopened = LsmUtxoStore.open(root, BPK)) {
      assertFalse(
          reopened.lookup(k, 0) instanceof UtxoLookup.Present,
          step.name() + ": the spend must be durable, not only live");
      assertArrayEquals(new byte[] {1}, reopened.get(a, 0).orElseThrow(), step.name());
      assertArrayEquals(new byte[] {4}, reopened.get(c, 0).orElseThrow(), step.name());
      reopened.put(b, 0, new byte[] {3}, 4);
      reopened.flush(4);
    }
    try (LsmUtxoStore again = LsmUtxoStore.open(root, BPK)) {
      assertArrayEquals(new byte[] {3}, again.get(b, 0).orElseThrow(), step.name());
      assertFalse(again.lookup(k, 0) instanceof UtxoLookup.Present, step.name());
    }
  }

  /** (+) The same sequence with no fault: the spend is a tombstone live and after a reopen. */
  @Test
  void withoutAFaultTheSpendIsATombstoneLiveAndAfterReopen(@TempDir Path dir) throws Exception {
    byte[] a = txId(1);
    byte[] k = txId(2);
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      store.put(a, 0, new byte[] {1}, 1);
      store.flush(1);
      store.put(k, 0, new byte[] {2}, 2);
      store.flush(2);
      assertEquals(2, store.runCount());

      store.delete(k, 0, 3);
      assertInstanceOf(UtxoLookup.Tombstone.class, store.lookup(k, 0));
      store.flush(3);
      assertInstanceOf(UtxoLookup.Tombstone.class, store.lookup(k, 0));
    }
    try (LsmUtxoStore reopened = LsmUtxoStore.open(dir, BPK)) {
      assertInstanceOf(UtxoLookup.Tombstone.class, reopened.lookup(k, 0));
      assertArrayEquals(new byte[] {1}, reopened.get(a, 0).orElseThrow());
    }
  }
}
