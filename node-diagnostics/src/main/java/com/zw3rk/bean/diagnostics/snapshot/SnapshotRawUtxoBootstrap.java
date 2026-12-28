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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.PlutusLanguageTag;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;

/** Streaming construction of the diagnostic snapshot's raw off-heap UTxO base. */
final class SnapshotRawUtxoBootstrap {

  private SnapshotRawUtxoBootstrap() {}

  static RawUtxoStore fromTables(Path tables, int networkId, Path directory) throws IOException {
    return fromTables(tables, networkId, directory, Long.MAX_VALUE);
  }

  static RawUtxoStore fromTables(Path tables, int networkId, Path directory, long maxTablesBytes)
      throws IOException {
    if (maxTablesBytes < 1) {
      throw new IllegalArgumentException("maxTablesBytes must be positive");
    }
    try (Arena arena = Arena.ofConfined();
        FileChannel channel =
            FileChannel.open(
                tables, StandardOpenOption.READ, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      long tableBytes = channel.size();
      if (tableBytes > maxTablesBytes) {
        throw new IllegalArgumentException(
            "snapshot tables exceed maxTablesBytes=" + maxTablesBytes);
      }
      boolean compactValueV3 = SnapshotLoader.tablesEncodingV3(tables);
      MemorySegment segment = channel.map(FileChannel.MapMode.READ_ONLY, 0, tableBytes, arena);
      CborReader reader = new CborReader(segment);
      if (reader.readArrayHeader() != 1) {
        throw new IllegalArgumentException("snapshot tables must be array(1)");
      }
      long entriesCount = reader.readMapHeader();
      boolean indefinite = entriesCount < 0;
      Iterator<RawUtxoStore.Entry> entries =
          new Iterator<>() {
            private long index;
            private Boolean available;

            @Override
            public boolean hasNext() {
              if (available == null) {
                available = indefinite ? !reader.tryReadBreak() : index < entriesCount;
              }
              return available;
            }

            @Override
            public RawUtxoStore.Entry next() {
              if (!hasNext()) {
                throw new NoSuchElementException();
              }
              byte[] key = CborSegments.bytes(reader.readByteString());
              MemorySegment value = reader.readByteString();
              if (key.length < 33 || key.length > 40) {
                throw new IllegalArgumentException("invalid MemPack TxIn length: " + key.length);
              }
              index++;
              available = null;
              return new RawUtxoStore.Entry(
                  Arrays.copyOf(key, 32),
                  outputIndex(key),
                  MemPackTxOut.toConwayTxOut(
                      value, networkId, PlutusLanguageTag.SnapshotEra.DIJKSTRA, compactValueV3));
            }
          };
      return RawUtxoStore.build(directory, entries);
    }
  }

  private static long outputIndex(byte[] key) {
    long index = 0;
    for (int offset = 32; offset < key.length; offset++) {
      index = Math.addExact(Math.multiplyExact(index, 256), key[offset] & 0xff);
    }
    return index;
  }
}
