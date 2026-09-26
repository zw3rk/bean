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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The two side defects the 2026-09-21 review lists under S-EBTX-GROW.
 *
 * <ul>
 *   <li><b>A closed store came back to life.</b> {@link EbTxStore#close()} set no flag, so a {@code
 *       put} arriving after shutdown (an EB observer still running) met a closed channel, took the
 *       closed-channel heal, reopened the file and appended — after the node had closed it.
 *   <li><b>{@code decode} trusted its counts.</b> {@code scan} bounds every count and length before
 *       it indexes a record, but the read path re-parsed them unchecked, so a record rewritten in
 *       place after the scan (with a matching CRC) drove {@code new byte[len]} with any {@code len}.
 * </ul>
 */
final class Regression_s_ebtx_grow_closed_store_and_decode_bounds {

  private static final byte[] EB = filled(32, 0xE1);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** (-) A put after close fails and writes nothing; it must not reopen the store. */
  @Test
  void aPutAfterCloseFailsInsteadOfReopeningTheStore(@TempDir Path dir) {
    EbTxStore store = new EbTxStore(dir);
    store.put(1L, EB, List.of(new byte[] {1}));
    store.close();

    assertThrows(
        StorageException.class,
        () -> store.put(2L, EB, List.of(new byte[] {2})),
        "a closed store must refuse the append, not heal itself back open");

    EbTxStore reopened = new EbTxStore(dir);
    assertTrue(reopened.contains(1L, EB), "the record written before close survives");
    assertFalse(reopened.contains(2L, EB), "nothing was appended after close");
    reopened.close();
  }

  /**
   * Rewrite the single tx's length field of the only record in place, recomputing the CRC so the
   * read path's CRC check passes. Layout: magic(4) slot(8) hashLen(4) hash(32) txCount(4) len(4)
   * tx(len) crc(4).
   */
  private static void rewriteTxLength(Path dir, int bogusLen) throws Exception {
    Path data = dir.resolve(EbTxStore.DATA_FILE);
    try (FileChannel ch = FileChannel.open(data, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      ByteBuffer all = ByteBuffer.allocate((int) ch.size());
      ch.read(all, 0);
      byte[] rec = all.array();
      int lenAt = 4 + 8 + 4 + 32 + 4;
      ByteBuffer.wrap(rec).putInt(lenAt, bogusLen);
      CRC32 crc = new CRC32();
      crc.update(rec, 4, rec.length - 4 - 4);
      ByteBuffer.wrap(rec).putInt(rec.length - 4, (int) crc.getValue());
      ch.write(ByteBuffer.wrap(rec), 0);
    }
  }

  /** (-) A negative length inside a CRC-clean record is refused as corrupt. */
  @Test
  void aNegativeTxLengthIsRefusedAsCorrupt(@TempDir Path dir) throws Exception {
    EbTxStore store = new EbTxStore(dir);
    store.put(7L, EB, List.of(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}));
    rewriteTxLength(dir, -1);
    assertThrows(StorageException.class, () -> store.get(7L, EB));
    store.close();
  }

  /** (-) A length past the end of the record is refused as corrupt. */
  @Test
  void aTxLengthPastTheRecordIsRefusedAsCorrupt(@TempDir Path dir) throws Exception {
    EbTxStore store = new EbTxStore(dir);
    store.put(7L, EB, List.of(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}));
    rewriteTxLength(dir, 1_000);
    assertThrows(StorageException.class, () -> store.get(7L, EB));
    store.close();
  }

  /** (+) An untouched record still reads back. */
  @Test
  void anIntactRecordReadsBack(@TempDir Path dir) {
    EbTxStore store = new EbTxStore(dir);
    store.put(7L, EB, List.of(new byte[] {1, 2, 3}));
    assertEquals(1, store.get(7L, EB).orElseThrow().size());
    store.close();
  }
}
