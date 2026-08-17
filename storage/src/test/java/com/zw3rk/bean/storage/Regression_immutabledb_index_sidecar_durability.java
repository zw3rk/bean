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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: {@code ImmutableDb.writeIndex} must publish the {@code index} sidecar <b>durably</b> —
 * fsync the temp file, ATOMIC_MOVE it over the live name, then fsync the containing directory — the
 * same shape {@code VolatileFragmentStore.write} and the LSM manifest already use.
 *
 * <p><b>The defect.</b> The publication was write-then-rename with no {@code channel.force} and no
 * directory fsync, so a crash could make the rename durable while the bytes it names were not. The
 * blast radius is bounded ({@link ImmutableDb} fails closed on a torn sidecar and rebuilds by a full
 * segment scan) — but on a mainnet-size store that rebuild is the slowest possible open, and the
 * fast-open contract said "persisted" when nothing had been forced.
 *
 * <p><b>Seam.</b> {@link RollbackUtxoStoreSupport.FaultPoint} is the module's existing fault
 * harness; three new points fire immediately after the temp fsync, after the publish, and after the
 * directory fsync. Firing at those positions is what pins the ordering: the tests below observe the
 * on-disk state at each point, so removing a barrier (and its point) breaks them.
 *
 * <p><b>Honest limitation.</b> Whether {@code force(true)} pushed the bytes past the OS page cache
 * onto the medium is not observable in-process — only a real power loss distinguishes them. These
 * tests pin the ordering contract the fsyncs exist to serve (complete bytes before publication, a
 * published name before the directory barrier) and the fail-closed rebuild when publication never
 * happens; the force calls themselves are verified by parity with the reviewed
 * {@code VolatileFragmentStore.write} reference.
 */
final class Regression_immutabledb_index_sidecar_durability {

  private static final String INDEX = "index";
  private static final String INDEX_TMP = "index.tmp";
  private static final int BLOCKS = 6;

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    h[30] = (byte) (b >> 8);
    return h;
  }

  private static byte[] header(int b) {
    return new byte[] {(byte) (b + 100)};
  }

  private static byte[] body(int b) {
    return new byte[] {(byte) b, (byte) (b + 1), (byte) (b + 2)};
  }

  private static ImmutableDb filled(Path store) {
    ImmutableDb db = new ImmutableDb(store);
    for (int i = 0; i < BLOCKS; i++) {
      db.append(i, 100L * i, hash(i), header(i), body(i));
    }
    return db;
  }

  private static void assertChainIntact(Path store) {
    try (ImmutableDb reopened = new ImmutableDb(store)) {
      assertEquals(BLOCKS, reopened.size(), "every appended block is still readable");
      for (int i = 0; i < BLOCKS; i++) {
        Optional<ImmutableDb.StoredBlock> got = reopened.atNumber(i);
        assertTrue(got.isPresent(), "block " + i + " recovered");
        assertArrayEquals(body(i), got.get().body(), "block " + i + " body byte-identical");
      }
    }
  }

  /** The temp file must already hold the whole sidecar, and nothing may be published yet. */
  @Test
  void theSidecarIsCompleteAndForcedBeforeItIsPublished(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    AtomicBoolean fired = new AtomicBoolean();
    AtomicBoolean publishedTooEarly = new AtomicBoolean();
    AtomicLong tempBytesAtFsync = new AtomicLong(-1);
    ImmutableDb db = filled(store);
    try (AutoCloseable hook =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_INDEX_TEMP_FSYNC,
            () -> {
              fired.set(true);
              publishedTooEarly.set(Files.exists(store.resolve(INDEX)));
              try {
                tempBytesAtFsync.set(Files.size(store.resolve(INDEX_TMP)));
              } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            })) {
      db.close();
    }
    assertTrue(fired.get(), "the temp-fsync barrier must run before publication");
    assertFalse(publishedTooEarly.get(), "no `index` may exist before its bytes are forced");
    assertEquals(
        Files.size(store.resolve(INDEX)),
        tempBytesAtFsync.get(),
        "the temp file already holds the whole sidecar when it is forced");
    assertFalse(Files.exists(store.resolve(INDEX_TMP)), "the temp file is consumed by the rename");
    assertChainIntact(store);
  }

  /** The directory barrier runs after — never before — the rename it makes durable. */
  @Test
  void theDirectoryBarrierRunsAfterThePublish(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    AtomicBoolean publishFired = new AtomicBoolean();
    AtomicBoolean indexPresentAtPublish = new AtomicBoolean();
    ImmutableDb db = filled(store);
    try (AutoCloseable hook =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_INDEX_PUBLISH,
            () -> {
              publishFired.set(true);
              indexPresentAtPublish.set(Files.exists(store.resolve(INDEX)));
            })) {
      db.close();
    }
    assertTrue(publishFired.get(), "the publish point must be reached");
    assertTrue(indexPresentAtPublish.get(), "the rename has landed by the publish point");

    Path second = dir.resolve("immutable-2");
    AtomicBoolean dirFsyncFired = new AtomicBoolean();
    AtomicBoolean indexPresentAtDirFsync = new AtomicBoolean();
    ImmutableDb db2 = filled(second);
    try (AutoCloseable hook =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_INDEX_DIRECTORY_FSYNC,
            () -> {
              dirFsyncFired.set(true);
              indexPresentAtDirFsync.set(Files.exists(second.resolve(INDEX)));
            })) {
      db2.close();
    }
    assertTrue(dirFsyncFired.get(), "the containing directory must be fsynced after the rename");
    assertTrue(indexPresentAtDirFsync.get(), "the directory barrier follows the published name");
    assertChainIntact(store);
    assertChainIntact(second);
  }

  /**
   * A fault between the temp fsync and the rename leaves NO sidecar (never a torn one) and the store
   * rebuilds the whole index by scanning its segments — fail-closed, not corrupt. The retried clean
   * close then republishes over the abandoned temp file.
   */
  @Test
  void aFaultBeforeTheRenamePublishesNothingAndTheStoreRebuildsByScan(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("immutable");
    ImmutableDb db = filled(store);
    try (AutoCloseable hook =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_INDEX_TEMP_FSYNC,
            () -> {
              throw new RollbackUtxoStoreSupport.InjectedFailure("crash before the index rename");
            })) {
      assertThrows(RuntimeException.class, db::close, "the injected fault propagates");
    }
    assertFalse(
        Files.exists(store.resolve(INDEX)),
        "a crash before the rename must leave no sidecar at all — never a torn one");
    assertTrue(Files.exists(store.resolve(INDEX_TMP)), "the unpublished temp file is left behind");
    assertChainIntact(store); // rebuilt by the bounded segment scan

    db.close(); // the hook is uninstalled: a clean close republishes over the stale temp file
    assertTrue(Files.exists(store.resolve(INDEX)), "the retried close publishes the sidecar");
    assertFalse(Files.exists(store.resolve(INDEX_TMP)), "the stale temp file is consumed");
    assertChainIntact(store);
  }
}
