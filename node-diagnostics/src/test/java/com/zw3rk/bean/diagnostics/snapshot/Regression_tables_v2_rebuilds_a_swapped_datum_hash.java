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
package com.zw3rk.bean.diagnostics.snapshot;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS14 bumped the Mithril-tables raw-base token from {@code tables} to {@code tables-v2} because
 * tag-3 {@code DataHash32} is four little-endian words. A warm boot that still matches {@code
 * tables} reopens the byte-swapped store and the fixed decoder never runs.
 */
final class Regression_tables_v2_rebuilds_a_swapped_datum_hash {

  /** Pre-WS14 manifest token. */
  private static final String PRE_FIX_SOURCE_KIND = "tables";

  /** Swapped hash the preview soak counted. Word-reversing it is the WS14 decoder. */
  private static final byte[] SWAPPED =
      HexFormat.of().parseHex("c343bf03e418399204eeb28eb4f64e4bb9d1d82073d1bebaec446fe886d09aff");

  @Test
  void anOldTablesTokenIsRebuiltAndTheDatumHashIsUnswapped(@TempDir Path root) throws Exception {
    assertEquals("tables-v2", SnapshotGeneration.SOURCE_KIND_TABLES);
    assertNotEquals(PRE_FIX_SOURCE_KIND, SnapshotGeneration.SOURCE_KIND_TABLES);
    byte[] corrected = wordReverse(SWAPPED);
    byte[] txId = new byte[32];
    txId[0] = 3;
    Path tables = Files.write(root.resolve("tables"), new byte[] {9});
    Path cache = root.resolve("utxo");
    LedgerPoint point = new LedgerPoint(123724741L, new byte[32]);

    AtomicInteger builds = new AtomicInteger();
    SnapshotGeneration.Opened stale =
        SnapshotGeneration.openOrBuild(
            cache,
            tables,
            /* auxiliaryFile= */ null,
            PRE_FIX_SOURCE_KIND,
            0,
            point,
            hashFactory(builds, txId, SWAPPED),
            true,
            ignored -> {});
    try (RawUtxoStore store = stale.store()) {
      assertArrayEquals(SWAPPED, store.get(txId, 0).orElseThrow());
    }
    assertFalse(stale.reused());
    assertEquals(1, builds.get());

    SnapshotGeneration.Opened rebuilt =
        SnapshotGeneration.openOrBuild(
            cache,
            tables,
            /* auxiliaryFile= */ null,
            SnapshotGeneration.SOURCE_KIND_TABLES,
            0,
            point,
            hashFactory(builds, txId, corrected),
            true,
            ignored -> {});
    assertFalse(rebuilt.reused(), "source kind tables must not satisfy tables-v2");
    assertEquals(2, builds.get(), "the fixed reader must run");
    try (RawUtxoStore store = rebuilt.store()) {
      assertArrayEquals(corrected, store.get(txId, 0).orElseThrow());
    }
  }

  /**
   * WB-27: the tables generation identity is stable. The key for a tables source is exactly the
   * tables digest (no auxiliary input), so generations published before the auxiliary key existed
   * still match — a key change here would force every snapshot-seeded node to rebuild its raw
   * base and refold. The golden pins the full key format; update it deliberately if the key ever
   * changes on purpose.
   */
  @Test
  void tablesGenerationIdentityIsStableAcrossBoots(@TempDir Path root) throws Exception {
    byte[] value = wordReverse(SWAPPED);
    byte[] txId = new byte[32];
    txId[0] = 7;
    Path tables = Files.write(root.resolve("tables"), new byte[] {9});
    Path cache = root.resolve("utxo");
    LedgerPoint point = new LedgerPoint(123724741L, new byte[32]);

    AtomicInteger builds = new AtomicInteger();
    String identity;
    SnapshotGeneration.Opened first =
        SnapshotGeneration.openOrBuild(
            cache,
            tables,
            /* auxiliaryFile= */ null,
            SnapshotGeneration.SOURCE_KIND_TABLES,
            0,
            point,
            hashFactory(builds, txId, value),
            true,
            ignored -> {});
    assertFalse(first.reused(), "a fresh cache builds");
    identity = first.identity();
    first.store().close();
    assertEquals(
        "485734e343d835518e43cc5d007b2b3b08ca585336c637a2703bbfc6e696acb7",
        identity,
        "the tables key format is pinned: a change here rebuilds every snapshot-seeded base");
    SnapshotGeneration.Opened second =
        SnapshotGeneration.openOrBuild(
            cache,
            tables,
            /* auxiliaryFile= */ null,
            SnapshotGeneration.SOURCE_KIND_TABLES,
            0,
            point,
            hashFactory(builds, txId, value),
            true,
            ignored -> {});
    assertTrue(second.reused(), "the same tables bytes reuse the published generation");
    assertEquals(identity, second.identity());
    second.store().close();
    assertEquals(1, builds.get(), "one build across both boots");
  }

  /**
   * Copy of the real preview store WS6 wrote (no manifest, legacy {@code utxo.idx} pair). Strictly
   * opt-in: set the environment variable {@code WS18B_REAL_STORE_DIR} to a directory holding {@code
   * work/utxo/utxo.{idx,dat}} and {@code ancillary/ledger/123724741/tables}. There is no default
   * location. The originals are only read.
   */
  @Test
  void aCopiedPreviewStoreIsRebuiltAndTheTag3HashMatchesTheDecoder(@TempDir Path root)
      throws Exception {
    String dataDir = System.getenv("WS18B_REAL_STORE_DIR");
    Assumptions.assumeTrue(
        dataDir != null && !dataDir.isBlank(),
        "opt-in: set WS18B_REAL_STORE_DIR to the preview real-store data directory");
    Path original = Path.of(dataDir, "work", "utxo");
    Path tables = Path.of(dataDir, "ancillary", "ledger", "123724741", "tables");
    Assumptions.assumeTrue(Files.isRegularFile(original.resolve("utxo.idx")));
    Assumptions.assumeTrue(Files.isRegularFile(tables));

    Path copy = root.resolve("utxo");
    Files.createDirectories(copy);
    Files.copy(
        original.resolve("utxo.idx"), copy.resolve("utxo.idx"), StandardCopyOption.COPY_ATTRIBUTES);
    Files.copy(
        original.resolve("utxo.dat"), copy.resolve("utxo.dat"), StandardCopyOption.COPY_ATTRIBUTES);
    assertTrue(Files.isRegularFile(original.resolve("utxo.idx")), "the original store stays");

    byte[] corrected = wordReverse(SWAPPED);
    AtomicReference<byte[]> txId = new AtomicReference<>();
    AtomicReference<Long> ix = new AtomicReference<>();
    try (RawUtxoStore stale = RawUtxoStore.open(copy)) {
      stale.forEach(
          (id, index, value) -> {
            if (txId.get() == null && indexOf(value, SWAPPED) >= 0) {
              txId.set(id.clone());
              ix.set(index);
              throw new Found();
            }
          });
    } catch (Found ignored) {
      // first swapped tag-3 output is enough
    }
    assertTrue(txId.get() != null, "the copied store still holds the swapped hash");

    AtomicInteger builds = new AtomicInteger();
    LedgerPoint point = new LedgerPoint(123724741L, new byte[32]);
    try (SnapshotUtxoStores.Stores stores =
        SnapshotUtxoStores.build(
            root.resolve("db"),
            copy,
            tables,
            0,
            null,
            point,
            point,
            new SnapshotUtxoStores.RawBaseFactory() {
              @Override
              public RawUtxoStore fromTables(Path tablesFile, int networkId, Path dir)
                  throws IOException {
                builds.incrementAndGet();
                return SnapshotRawUtxoBootstrap.fromTables(tablesFile, networkId, dir);
              }

              @Override
              public RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path dir) {
                throw new AssertionError("preview proof is tables-backed");
              }
            },
            ignored -> {})) {
      assertEquals(1, builds.get(), "a legacy pair has no tables-v2 manifest, so it is rebuilt");
      assertFalse(Files.isRegularFile(copy.resolve("utxo.idx")), "the legacy pair is discarded");
      byte[] value = stores.rawUtxo().get(txId.get(), ix.get()).orElseThrow();
      assertTrue(indexOf(value, corrected) >= 0, "rebuilt output carries the big-endian hash");
      assertTrue(indexOf(value, SWAPPED) < 0, "the swapped hash is gone from that output");
    }
    assertTrue(Files.isRegularFile(original.resolve("utxo.idx")), "original utxo.idx untouched");
    assertEquals(538554813L, Files.size(original.resolve("utxo.dat")));
  }

  private static SnapshotUtxoStores.RawBaseFactory hashFactory(
      AtomicInteger builds, byte[] txId, byte[] value) {
    return new SnapshotUtxoStores.RawBaseFactory() {
      @Override
      public RawUtxoStore fromTables(Path tablesFile, int networkId, Path dir) throws IOException {
        builds.incrementAndGet();
        return RawUtxoStore.build(dir, List.of(new RawUtxoStore.Entry(txId, 0, value)).iterator());
      }

      @Override
      public RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path dir) {
        throw new AssertionError("tables-backed test must not use genesis");
      }
    };
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  static byte[] wordReverse(byte[] hash) {
    byte[] out = new byte[hash.length];
    for (int word = 0; word < hash.length / 8; word++) {
      for (int b = 0; b < 8; b++) {
        out[word * 8 + b] = hash[word * 8 + (7 - b)];
      }
    }
    return out;
  }

  private static final class Found extends RuntimeException {
    @Override
    public synchronized Throwable fillInStackTrace() {
      return this;
    }
  }
}
