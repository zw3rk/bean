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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.node.localclient.RawUtxoBootstrap;
import com.zw3rk.bean.node.localclient.RawUtxoEntryView;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Cross-checks the off-heap UTxO (Stage 3/4) against the trusted heap loader on a <b>real Mithril
 * snapshot</b>: {@link RawUtxoBootstrap} re-encodes every MemPack TxOut to Conway bytes through
 * {@code RawUtxoStore}, and {@link RawUtxoEntryView} decodes them back to {@link UtxoEntry}; that
 * round-trip must agree, entry for entry, with {@link SnapshotLoader#loadUtxo} (which decodes the
 * MemPack TxOut to a {@code UtxoEntry} directly). Any divergence here is exactly the kind the M6a
 * gate forbids. Gated on a snapshot being present (skipped in CI; produced by {@code make
 * snapshot}); point it with {@code -Dsnapshot.tvar=/path/to/tables/tvar}.
 */
final class OffHeapUtxoCrossCheckIT {

  /** How many entries to cross-check (the snapshot has millions; a sample spans all TxOut tags). */
  private static final int SAMPLE = Integer.getInteger("offheap.crosscheck.sample", 100_000);

  @Test
  @Timeout(600)
  void offHeapStoreMatchesHeapLoaderEntryForEntry(@TempDir Path tmp) throws Exception {
    Path tables = findTablesFile();
    Assumptions.assumeTrue(tables != null, "no snapshot tables file present (run `make snapshot`)");

    // The trusted oracle: the heap UTxO decoded straight from MemPack.
    Map<Transaction.Input, UtxoEntry> heap = SnapshotLoader.loadUtxo(tables);

    // The off-heap store built from the same file, viewed as UtxoEntry on demand.
    try (RawUtxoStore store =
        RawUtxoBootstrap.fromTables(tables, /* testnet */ 0, tmp.resolve("u"))) {
      assertEquals(heap.size(), store.size(), "entry count must match the heap loader");

      var view = new RawUtxoEntryView(store);
      int checked = 0;
      for (Map.Entry<Transaction.Input, UtxoEntry> e : heap.entrySet()) {
        if (checked++ >= SAMPLE) {
          break;
        }
        UtxoEntry expected = e.getValue();
        UtxoEntry got = view.get(e.getKey());
        assertNotNull(got, "off-heap store is missing a heap entry");
        assertEquals(expected.coin(), got.coin(), "coin diverged");
        assertEquals(expected.paymentCredential(), got.paymentCredential(), "credential diverged");
        assertEquals(expected.assets(), got.assets(), "multi-asset value diverged");
      }
      System.out.printf(
          "[OffHeapUtxoCrossCheckIT] %d / %d entries match the heap loader%n",
          Math.min(checked, heap.size()), heap.size());
    }
  }

  /**
   * Locate the snapshot UTxO file: {@code -Dsnapshot.tables}, else the largest {@code tables} or
   * {@code tvar} file under {@code db/} (the UTxO table dwarfs {@code meta}/{@code state}, so the
   * largest match is the right snapshot's UTxO across layout variants).
   */
  private static Path findTablesFile() throws Exception {
    String override = System.getProperty("snapshot.tables", System.getProperty("snapshot.tvar"));
    if (override != null) {
      Path p = Path.of(override);
      return Files.isRegularFile(p) ? p : null;
    }
    Path best = null;
    long bestSize = -1;
    for (Path root : new Path[] {Path.of("db"), Path.of("..", "db"), Path.of("..", "..", "db")}) {
      if (!Files.isDirectory(root)) {
        continue;
      }
      try (var walk = Files.walk(root, 8)) {
        for (Path p : (Iterable<Path>) walk::iterator) {
          String name = p.getFileName().toString();
          if ((name.equals("tables") || name.equals("tvar")) && Files.isRegularFile(p)) {
            long size = Files.size(p);
            if (size > bestSize) {
              bestSize = size;
              best = p;
            }
          }
        }
      }
    }
    return best;
  }
}
