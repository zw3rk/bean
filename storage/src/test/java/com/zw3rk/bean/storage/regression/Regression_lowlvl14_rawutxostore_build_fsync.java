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
package com.zw3rk.bean.storage.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for DEEP LOWLVL-14: {@code RawUtxoStore.build} must flush its {@code utxo.dat} /
 * {@code utxo.idx} to disk (fsync) before returning, so a crash right after build cannot leave a
 * torn/unflushed store — matching the durability {@code UtxoRun.build} already provides.
 *
 * <p><b>Honest limitation.</b> Whether {@code force(true)} pushed the bytes past the OS page cache
 * to the physical medium is <i>not</i> observable in-process (only a real power loss distinguishes
 * page-cache from platter), and a force-counter/spy would need a production seam that exceeds the
 * conservative "add the missing fsync only" scope (and, for a static factory, would introduce
 * mutable static state, which this codebase does not allow). So this is the closest deterministic
 * proxy: it pins the durability <i>post-condition</i> the fsync hardens — that when {@code build}
 * returns, both
 * files are already fully written on disk (exact sizes for the fixed record layout) and re-openable
 * byte-exact. The fsync call itself is verified by parity with the reviewed {@code UtxoRun.build}
 * reference; this test guards that build never returns a short/partial store.
 */
final class Regression_lowlvl14_rawutxostore_build_fsync {

  private static final int HEADER_BYTES = 16; // magic(4) | version(4) | count(8)
  private static final int RECORD_BYTES = 52; // key(40) | offset(8) | len(4)

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[0] = (byte) (n >>> 8);
    id[31] = (byte) n;
    return id;
  }

  @Test
  void buildLeavesBothFilesCompleteOnDiskAndReopenable(@TempDir Path dir) throws Exception {
    int n = 64;
    List<RawUtxoStore.Entry> entries = new ArrayList<>(n);
    long expectedDatBytes = 0;
    for (int i = 0; i < n; i++) {
      byte[] v = new byte[1 + (i % 29)]; // varying value lengths exercise offset/len bookkeeping
      for (int j = 0; j < v.length; j++) {
        v[j] = (byte) (i * 13 + j);
      }
      expectedDatBytes += v.length;
      entries.add(new RawUtxoStore.Entry(txId(i), i % 3, v));
    }

    try (RawUtxoStore built = RawUtxoStore.build(dir, entries.iterator())) {
      assertEquals(n, built.size());
    }

    // Post-condition the fsync must preserve across a crash: on return from build, both files are
    // fully written on disk with the exact sizes implied by the fixed record layout.
    Path datPath = dir.resolve("utxo.dat");
    Path idxPath = dir.resolve("utxo.idx");
    assertEquals(expectedDatBytes, Files.size(datPath), "utxo.dat holds every value byte");
    assertEquals(
        (long) HEADER_BYTES + (long) RECORD_BYTES * n,
        Files.size(idxPath),
        "utxo.idx holds the header + one 52-byte record per entry");

    // ...and the persisted store re-opens byte-exact (no rebuild).
    try (RawUtxoStore reopened = RawUtxoStore.open(dir)) {
      assertEquals(n, reopened.size());
      for (RawUtxoStore.Entry e : entries) {
        assertArrayEquals(e.value(), reopened.get(e.txId(), e.ix()).orElseThrow());
      }
    }
  }
}
