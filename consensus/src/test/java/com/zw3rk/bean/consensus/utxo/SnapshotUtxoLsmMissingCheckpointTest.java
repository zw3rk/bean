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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Durable overlay state needs a valid checkpoint before it can be served at a ledger point. */
class SnapshotUtxoLsmMissingCheckpointTest {
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final LedgerPoint BASE_POINT = new LedgerPoint(50, new byte[32]);

  @Test
  void missingOrNonRegularCheckpointDiscardsFutureCreatesAndSpends(@TempDir Path dir)
      throws Exception {
    for (boolean directoryCheckpoint : List.of(false, true)) {
      Path root = dir.resolve(directoryCheckpoint ? "directory" : "missing");
      Path overlayDir = root.resolve("overlay");
      Path pointFile = root.resolve("overlay-point");
      byte[] baseKey = new byte[32];
      byte[] futureKey = new byte[32];
      futureKey[31] = 1;
      try (RawUtxoStore base =
          RawUtxoStore.build(
              root.resolve("base"),
              List.of(new RawUtxoStore.Entry(baseKey, 0, output())).iterator())) {
        try (var overlay = LsmUtxoStore.create(overlayDir, BPK)) {
          overlay.delete(baseKey, 0, 100);
          overlay.put(futureKey, 0, output(), 100);
          overlay.flush(100);
        }
        if (directoryCheckpoint) {
          Files.createDirectory(pointFile);
        }
        try (var reopened = LsmUtxoStore.open(overlayDir, BPK)) {
          SnapshotUtxoLsm resumed =
              new SnapshotUtxoLsm(null, 0, base, reopened, BASE_POINT, 2160, 500, pointFile);
          assertEquals(BASE_POINT.slot(), resumed.resumePoint().slot());
          assertEquals(1, querySize(resumed, baseKey), "uncheckpointed spend must be discarded");
          assertEquals(0, querySize(resumed, futureKey), "future create must not appear at base");
          assertEquals(0, reopened.runCount());
          assertEquals(-1, reopened.highestFlushedSlot());
        }
        // The discard itself must be durable, so a second boot cannot resurrect the future run.
        try (var again = LsmUtxoStore.open(overlayDir, BPK)) {
          SnapshotUtxoLsm resumed =
              new SnapshotUtxoLsm(null, 0, base, again, BASE_POINT, 2160, 500, pointFile);
          assertEquals(1, querySize(resumed, baseKey));
          assertEquals(0, querySize(resumed, futureKey));
          assertEquals(-1, again.highestFlushedSlot());
        }
      }
    }
  }

  @Test
  void missingCheckpointAlsoDiscardsAnAdvancedFrontierWithoutRuns(@TempDir Path dir)
      throws Exception {
    Path overlayDir = dir.resolve("overlay");
    try (var overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      overlay.flush(100); // An empty fold still commits a non-origin frontier.
      assertEquals(0, overlay.runCount());
    }
    try (var reopened = LsmUtxoStore.open(overlayDir, BPK)) {
      assertEquals(100, reopened.highestFlushedSlot());
      SnapshotUtxoLsm resumed =
          new SnapshotUtxoLsm(
              null, 0, null, reopened, BASE_POINT, 2160, 500, dir.resolve("missing-point"));
      assertEquals(BASE_POINT.slot(), resumed.resumePoint().slot());
      assertEquals(-1, reopened.highestFlushedSlot());
    }
  }

  @Test
  void freshEmptyPersistentOverlayNeedsNoCheckpoint(@TempDir Path dir) throws Exception {
    Path pointFile = dir.resolve("missing-parent").resolve("overlay-point");
    try (var overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm fresh =
          new SnapshotUtxoLsm(null, 0, null, overlay, BASE_POINT, 2160, 500, pointFile);
      assertEquals(BASE_POINT.slot(), fresh.resumePoint().slot());
      assertEquals(0, overlay.runCount());
      assertEquals(-1, overlay.highestFlushedSlot());
      assertFalse(Files.exists(pointFile));
    }
  }

  @Test
  void nonPersistentConstructionKeepsTheSuppliedOverlay(@TempDir Path dir) throws Exception {
    byte[] key = new byte[32];
    try (var overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      overlay.put(key, 0, output(), 100);
      overlay.flush(100);
      SnapshotUtxoLsm embedded =
          new SnapshotUtxoLsm(null, 0, null, overlay, BASE_POINT, 2160, 500, null);
      assertEquals(1, querySize(embedded, key));
      assertTrue(overlay.get(key, 0).isPresent());
    }
  }

  private static byte[] output() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(1_000_000)
        .toByteArray();
  }

  private static long querySize(SnapshotUtxoLsm utxo, byte[] key) {
    byte[] query =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(key)
            .writeUInt(0)
            .toByteArray();
    return new CborReader(MemorySegment.ofArray(utxo.byTxIn(query))).readMapHeader();
  }
}
