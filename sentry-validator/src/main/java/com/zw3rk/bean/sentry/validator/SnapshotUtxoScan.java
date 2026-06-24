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
package com.zw3rk.bean.sentry.validator;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.UtxoRun;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Bootstrap the dry-run validator's off-heap UTxO from a node ledger snapshot (ADR-0023, #86): scan
 * the snapshot's UTxO-HD {@code tables} file straight into the oldest run of an {@link
 * LsmUtxoStore}, re-encoding each MemPack TxOut to its Conway CBOR ({@link
 * MemPackTxOut#toConwayTxOut}) so the store holds <em>Conway TxOut bytes</em> uniformly with the
 * blocks the validator later applies. The scan is a lazy pull iterator over the memory-mapped file
 * — only the current value is materialised — so the snapshot is never held on the heap (the
 * bounded-memory requirement, ADR-0022).
 *
 * <p>This is the side-car twin of the node's {@code RawUtxoBootstrap}: the same MemPack→Conway
 * re-encode and the same TxIn key parse, kept here because {@code storage} (the LSM) and {@code
 * ledger-conway} (MemPack) are independent modules with no common lower home (so the glue lives in
 * each consumer; ADR-0023 §dependency direction). The {@code FileChannel.map} is a
 * restricted-method <em>warning</em>, identical to {@code SnapshotLoader.forEachUtxo} — not an FFM
 * downcall — so it carries no native-access grant (ADR-0008).
 */
public final class SnapshotUtxoScan {

  private SnapshotUtxoScan() {}

  /**
   * Build a fresh {@link LsmUtxoStore} at {@code lsmDir} from the snapshot {@code tablesFile},
   * re-encoding each MemPack TxOut to Conway CBOR for {@code networkId} (0 testnet / 1 mainnet).
   * {@code baseSlot} is the snapshot's chain slot (the oldest run's settled upper bound).
   */
  public static LsmUtxoStore bootstrap(Path tablesFile, int networkId, Path lsmDir, long baseSlot)
      throws IOException {
    if (!Files.isRegularFile(tablesFile)) {
      throw new NoSuchFileException("no snapshot UTxO tables file at " + tablesFile);
    }
    try (Arena arena = Arena.ofConfined();
        FileChannel ch = FileChannel.open(tablesFile, StandardOpenOption.READ)) {
      MemorySegment seg = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena);
      CborReader r = new CborReader(seg);
      r.readArrayHeader(); // array(1) wrapping the map
      long n = r.readMapHeader();
      boolean indef = n < 0;
      // Lazy iterator: bootstrap() pulls one (key, value) at a time, so only the current value is
      // materialised — the mmap'd `tables` stays the backing store until each value is copied into
      // a
      // run. hasNext() is cached so a definite map never reads a break and an indefinite map
      // consumes
      // exactly one break per element (mirrors RawUtxoBootstrap).
      Iterator<UtxoRun.Entry> entries =
          new Iterator<>() {
            private long i = 0;
            private Boolean has;

            @Override
            public boolean hasNext() {
              if (has == null) {
                has = indef ? !r.tryReadBreak() : i < n;
              }
              return has;
            }

            @Override
            public UtxoRun.Entry next() {
              if (!hasNext()) {
                throw new NoSuchElementException();
              }
              byte[] key = r.readByteString().toArray(ValueLayout.JAVA_BYTE); // MemPack TxIn
              MemorySegment value = r.readByteString(); // MemPack TxOut (mmap slice)
              i++;
              has = null;
              return UtxoRun.Entry.of(
                  txIdOf(key), ixOf(key), MemPackTxOut.toConwayTxOut(value, networkId));
            }
          };
      return LsmUtxoStore.bootstrap(lsmDir, BloomFilter.DEFAULT_BITS_PER_KEY, entries, baseSlot);
    }
  }

  // A MemPack TxIn key is the 32-byte tx id followed by the big-endian TxIx (mirrors
  // RawUtxoBootstrap
  // / SnapshotUtxo).

  private static byte[] txIdOf(byte[] key) {
    return Arrays.copyOf(key, 32);
  }

  private static long ixOf(byte[] key) {
    long ix = 0;
    for (int b = 32; b < key.length; b++) {
      ix = (ix << 8) | (key[b] & 0xFF);
    }
    return ix;
  }
}
