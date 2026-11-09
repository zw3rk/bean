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

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E34 review F5: a rewrite moves every survivor, so a 10 % garbage threshold cost ~9x write
 * amplification. The threshold is {@link EbTxStore#COMPACT_GARBAGE_RATIO_PROPERTY}, default 0.25,
 * and a value outside (0, 1) or not a number falls back to that default.
 */
final class Regression_e34_f5_garbage_ratio {

  private String saved;

  @BeforeEach
  void save() {
    saved = System.getProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY);
    System.clearProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY);
  }

  @AfterEach
  void restore() {
    if (saved == null) {
      System.clearProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY);
    } else {
      System.setProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY, saved);
    }
  }

  private static byte[] eb(int n) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) 0x35);
    h[31] = (byte) n;
    return h;
  }

  /** 40 equal-size records, slots {@code 0..39}; the first {@code uncertified} are uncertified. */
  private static EbTxStore store(Path dir, int uncertified) {
    EbTxStore store = new EbTxStore(dir);
    for (int s = 0; s < 40; s++) {
      store.put(s, eb(s), List.of(new byte[1000]));
      if (s >= uncertified) {
        store.markCertified(s, eb(s));
      }
    }
    store.markCertifiedSetComplete();
    return store;
  }

  @Test
  void theDefaultIsAQuarter() {
    assertEquals(0.25, EbTxStore.DEFAULT_COMPACT_GARBAGE_RATIO);
    assertEquals(0.25, EbTxStore.garbageRatio());
  }

  /** (-) 9 of 40 equal records is 22.5 %: below the default, nothing is rewritten. */
  @Test
  void belowTheRatioNothingIsRewritten(@TempDir Path dir) {
    EbTxStore store = store(dir, 9);
    long before = store.dataFileLength();
    assertEquals(0, store.pruneUncertifiedBelow(40));
    assertEquals(before, store.dataFileLength());
    assertEquals(40, store.size());
    store.close();
  }

  /** (+) 10 of 40 equal records is exactly 25 %: at the ratio the rewrite runs. */
  @Test
  void atTheRatioTheRewriteRuns(@TempDir Path dir) {
    EbTxStore store = store(dir, 10);
    long before = store.dataFileLength();
    assertEquals(10, store.pruneUncertifiedBelow(40));
    assertEquals(30, store.size());
    assertEquals(before * 3 / 4, store.dataFileLength());
    store.close();
  }

  /** The property moves the threshold either way. */
  @Test
  void theThresholdFollowsTheProperty(@TempDir Path dir) {
    EbTxStore store = store(dir, 9);
    System.setProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY, "0.5");
    assertEquals(0.5, EbTxStore.garbageRatio());
    assertEquals(0, store.pruneUncertifiedBelow(40), "22.5 % < 50 %");
    System.setProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY, "0.2");
    assertEquals(9, store.pruneUncertifiedBelow(40), "22.5 % >= 20 %");
    store.close();
  }

  /** (-) A bad value uses the default: 9 of 40 (22.5 %) still waits. */
  @Test
  void aBadValueUsesTheDefault(@TempDir Path dir) {
    for (String bad : new String[] {"abc", "0", "-0.5", "1", "2", "NaN", "Infinity", " "}) {
      System.setProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY, bad);
      assertEquals(0.25, EbTxStore.garbageRatio(), "value '" + bad + "'");
    }
    EbTxStore store = store(dir, 9);
    System.setProperty(EbTxStore.COMPACT_GARBAGE_RATIO_PROPERTY, "0");
    assertEquals(0, store.pruneUncertifiedBelow(40), "0 is rejected, not 'always rewrite'");
    assertEquals(40, store.size());
    store.close();
  }
}
