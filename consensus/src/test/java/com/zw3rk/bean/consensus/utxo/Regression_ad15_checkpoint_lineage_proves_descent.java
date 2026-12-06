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
package com.zw3rk.bean.consensus.utxo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AD15: the overlay checkpoint carries a lineage sidecar (the points of the chain it was folded
 * over) so a restart can PROVE that the chain-store tip is an ancestor of an ahead checkpoint. The
 * sidecar is a separate file, so the {@code [1, point]} checkpoint envelope is unchanged (an older
 * build ignores it; a checkpoint from an older build has none and is simply unproven).
 */
class Regression_ad15_checkpoint_lineage_proves_descent {
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final LedgerPoint ORIGIN = new LedgerPoint(0, new byte[32]);

  private static LedgerPoint pt(long slot, int fill) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) fill);
    return new LedgerPoint(slot, h);
  }

  /** One boot of the production stack: LSM view plus the multi-fork sink over the same dir. */
  private static final class Boot implements AutoCloseable {
    final LsmUtxoStore overlay;
    final SnapshotUtxoLsm lsm;
    final MultiForkUtxoSink sink;

    Boot(Path dir) throws Exception {
      Path overlayDir = dir.resolve("overlay");
      overlay =
          Files.isDirectory(overlayDir)
              ? LsmUtxoStore.open(overlayDir, BPK)
              : LsmUtxoStore.create(overlayDir, BPK);
      lsm = new SnapshotUtxoLsm(null, 0, null, overlay, ORIGIN, 2160, 500, dir.resolve("point"));
      LedgerPoint base = lsm.currentPoint();
      sink =
          new MultiForkUtxoSink(new MultiForkUtxo(lsm.settledBacking(), "main"), "main", lsm, base);
    }

    void apply(long slot, int fill) {
      sink.applyForwardDiff(pt(slot, fill), Map.of());
    }

    @Override
    public void close() throws Exception {
      overlay.close();
    }
  }

  /** (+) AD15: a persisted chain's every point is in the recovered lineage; wrong hashes are not. */
  @Test
  void persistedLineageProvesDescentAndRejectsOtherHashes(@TempDir Path dir) throws Exception {
    try (Boot b = new Boot(dir)) {
      for (long s = 10; s <= 60; s += 10) {
        b.apply(s, (int) s);
      }
      b.sink.persist();
    }
    try (Boot b = new Boot(dir)) {
      assertEquals(pt(60, 60), b.lsm.currentPoint());
      assertTrue(b.lsm.checkpointLineageContains(pt(30, 30)), "an ancestor on the chain");
      assertTrue(b.lsm.checkpointLineageContains(pt(60, 60)), "the checkpoint itself");
      // (-) same slot, different hash: a fork that diverged below the tip
      assertFalse(b.lsm.checkpointLineageContains(pt(30, 99)));
      // (-) a slot the chain never had a block at
      assertFalse(b.lsm.checkpointLineageContains(pt(35, 35)));
      // a realign to an ancestor keeps exactly the ancestors through it
      assertTrue(b.lsm.realignTo(pt(30, 30)));
      assertTrue(b.lsm.checkpointLineageContains(pt(30, 30)));
      assertFalse(b.lsm.checkpointLineageContains(pt(60, 60)));
    }
  }

  /** (-) AD15: after a rollback and a fork, only the surviving chain is in the lineage. */
  @Test
  void rolledBackBlocksAreNotInTheLineage(@TempDir Path dir) throws Exception {
    try (Boot b = new Boot(dir)) {
      for (long s = 10; s <= 60; s += 10) {
        b.apply(s, (int) s);
      }
      b.sink.rollbackTo(pt(40, 40));
      b.apply(50, 77); // the fork's block at slot 50
      b.sink.persist();
    }
    try (Boot b = new Boot(dir)) {
      assertTrue(b.lsm.checkpointLineageContains(pt(40, 40)));
      assertTrue(b.lsm.checkpointLineageContains(pt(50, 77)));
      assertFalse(b.lsm.checkpointLineageContains(pt(50, 50)), "the abandoned fork's block");
      assertFalse(b.lsm.checkpointLineageContains(pt(60, 60)), "the abandoned fork's tip");
    }
  }

  /** (-) AD15: a legacy checkpoint (no sidecar), or a torn/stale sidecar, is unproven. */
  @Test
  void legacyMissingCorruptOrStaleLineageIsUnproven(@TempDir Path dir) throws Exception {
    Path sidecar = dir.resolve("point.lineage");
    Path saved = dir.resolve("saved");
    try (Boot b = new Boot(dir)) {
      b.apply(10, 10);
      b.apply(20, 20);
      b.sink.persist();
    }
    Files.copy(sidecar, saved); // lineage ending at slot 20
    try (Boot b = new Boot(dir)) {
      assertTrue(b.lsm.checkpointLineageContains(pt(10, 10)));
      b.apply(30, 30);
      b.sink.persist(); // checkpoint now at 30; sidecar ends at 30 and keeps slot 10
    }
    try (Boot b = new Boot(dir)) {
      assertTrue(b.lsm.checkpointLineageContains(pt(10, 10)), "lineage survives a re-boot");
      assertTrue(b.lsm.checkpointLineageContains(pt(30, 30)));
    }
    // stale sidecar: it ends at slot 20 but the checkpoint is at 30
    Files.copy(saved, sidecar, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    try (Boot b = new Boot(dir)) {
      assertFalse(b.lsm.checkpointLineageContains(pt(10, 10)), "mismatched sidecar is ignored");
      assertEquals(pt(30, 30), b.lsm.currentPoint(), "the checkpoint itself still resumes");
    }
    // corrupt sidecar
    Files.write(sidecar, new byte[] {(byte) 0xFF, 0x01, 0x02});
    try (Boot b = new Boot(dir)) {
      assertFalse(b.lsm.checkpointLineageContains(pt(10, 10)));
      assertEquals(pt(30, 30), b.lsm.currentPoint());
    }
    // legacy: no sidecar at all (a checkpoint written by an older build)
    Files.delete(sidecar);
    try (Boot b = new Boot(dir)) {
      assertFalse(b.lsm.checkpointLineageContains(pt(10, 10)));
      assertFalse(b.lsm.checkpointLineageContains(pt(30, 30)));
      assertEquals(List.of(), b.lsm.recoveredLineage());
    }
  }

  /** Format compat: the checkpoint envelope is byte-identical to the pre-AD15 {@code [1, point]}. */
  @Test
  void checkpointEnvelopeIsUnchangedForOlderReaders(@TempDir Path dir) throws Exception {
    try (Boot b = new Boot(dir)) {
      b.apply(10, 10);
      b.sink.persist();
    }
    byte[] bytes = Files.readAllBytes(dir.resolve("point"));
    // 0x82 array(2), 0x01 version, 0x82 array(2), 0x0a slot 10, 0x58 0x20 + 32-byte hash
    assertEquals(1 + 1 + 1 + 1 + 2 + 32, bytes.length);
    assertEquals((byte) 0x82, bytes[0]);
    assertEquals((byte) 0x01, bytes[1]);
  }
}
