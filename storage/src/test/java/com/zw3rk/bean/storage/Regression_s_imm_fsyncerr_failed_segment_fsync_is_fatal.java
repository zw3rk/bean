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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (S-IMM-FSYNCERR): a failed segment fsync is fatal for that segment's durability — a
 * retry must never be believed, and {@code durableTip} must never advance over it.
 *
 * <p><b>The defect.</b> {@code Segment.sync} left {@code dirty = true} on a failed {@code force}
 * and {@code ChainDb.syncLoop} retried silently on the next cadence. Since Linux 4.13 an fsync
 * error is reported <em>once</em> and the dirty pages are dropped; the retry therefore succeeds on
 * discarded data, {@code dirty} clears, and {@code ImmutableDb.sync()} publishes {@code durableTip
 * = tip} for blocks that are not on disk. That is the same {@code durableTip} the UTxO-overlay
 * checkpoint is clamped to, so the node persists an overlay point above the settled blocks backing
 * it.
 *
 * <p><b>Seam.</b> {@link RollbackUtxoStoreSupport.FaultPoint#IMMUTABLE_SEGMENT_FSYNC} fires
 * immediately <em>before</em> the force, so a hook installed for one call models exactly the Linux
 * behaviour: the first fsync fails, and the second — with the hook gone — "succeeds". The assertion
 * is on {@code tipSlot()}, which reads {@code durableTip}: the over-promise itself, not prose.
 */
final class Regression_s_imm_fsyncerr_failed_segment_fsync_is_fatal {

  private static final SealPolicy POLICY = new SealPolicy(Long.MAX_VALUE, Long.MAX_VALUE, 0);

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

  @Test
  void theRetryAfterAFailedSegmentFsyncMustNotAdvanceDurableTip(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("immutable");
    ImmutableDb db = new ImmutableDb(store, POLICY);
    db.append(0, 10, hash(0), header(0), body(0), false);
    db.append(1, 20, hash(1), header(1), body(1), false);
    assertTrue(db.tipSlot().isEmpty(), "nothing is durable before the first force");

    try (AutoCloseable hook =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_FSYNC,
            () -> {
              throw new RollbackUtxoStoreSupport.InjectedFailure("fsync reported EIO");
            })) {
      assertThrows(RuntimeException.class, db::sync, "the failed force surfaces");
    }
    assertTrue(db.tipSlot().isEmpty(), "a failed force publishes no durable frontier");

    // The hook is gone: a bare retry now "succeeds" at the syscall, exactly as it does on Linux
    // after the kernel has dropped the dirty pages and cleared the error.
    StorageException retried = assertThrows(StorageException.class, db::sync, "the retry refuses");
    assertTrue(
        retried.getMessage().contains("unrecoverable fsync failure"),
        "the refusal names the unrecoverable failure, was: " + retried.getMessage());
    assertTrue(
        db.tipSlot().isEmpty(),
        "durableTip must NOT advance over pages a failed fsync may have dropped"
            + " (S-IMM-FSYNCERR)");

    // Closing surfaces the same verdict and, crucially, does not publish an index sidecar that
    // would claim every record is on disk.
    assertThrows(StorageException.class, db::close, "close refuses to certify a broken store");
    assertFalse(
        java.nio.file.Files.exists(store.resolve("index")),
        "no sidecar is published for a store whose durability failed");
  }

  /** A forced append against a poisoned segment must refuse rather than claim the block durable. */
  @Test
  void aForcedAppendAfterAFailedFsyncRefuses(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    ImmutableDb db = new ImmutableDb(store, POLICY);
    db.append(0, 10, hash(0), header(0), body(0), false);

    try (AutoCloseable hook =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_FSYNC,
            () -> {
              throw new RollbackUtxoStoreSupport.InjectedFailure("fsync reported EIO");
            })) {
      assertThrows(RuntimeException.class, db::sync);
    }

    assertThrows(
        StorageException.class,
        () -> db.append(1, 20, hash(1), header(1), body(1), true),
        "a forced append cannot re-establish a durability guarantee the segment has lost");
    assertTrue(db.tipSlot().isEmpty(), "and durableTip still names nothing");
    assertThrows(StorageException.class, db::close);
  }
}
