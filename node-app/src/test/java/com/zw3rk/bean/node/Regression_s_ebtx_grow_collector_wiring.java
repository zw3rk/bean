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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.leios.LeiosSidecarClosures;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S-EBTX-GROW node wiring: the fold's closure resolver marks certified EBs, and the collector's
 * frontier never passes the point a restart re-folds from.
 */
final class Regression_s_ebtx_grow_collector_wiring {

  private static byte[] eb(int n) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) 0xEB);
    h[31] = (byte) n;
    return h;
  }

  private static List<byte[]> txs(int n) {
    return List.of(new byte[] {(byte) n, 7});
  }

  /**
   * (-) The live resolver marks every EB it is asked for — also when the closure is not held yet,
   * so a closure a repair delivers after a body-only concession is still kept.
   */
  @Test
  void theLiveResolverMarksEveryCertifiedLookup(@TempDir Path dir) {
    EbTxStore store = new EbTxStore(dir);
    for (int s = 1; s <= 3; s++) {
      store.put(s, eb(s), txs(s));
    }
    var resolver = LeiosSidecarClosures.live((slot, hash) -> Optional.empty(), store);
    resolver.resolve(1, eb(1)); // held on disk
    resolver.resolve(4, eb(4)); // not held anywhere yet
    store.put(4, eb(4), txs(4)); // ...the repair lands it later
    store.markCertifiedSetComplete();

    assertEquals(2, store.pruneUncertifiedBelow(100), "only the never-asked-for EBs 2 and 3");
    assertTrue(store.contains(1, eb(1)));
    assertTrue(store.contains(4, eb(4)), "asked for before it arrived: still certified");
    store.close();
  }

  /**
   * (-) Restart-resume safety: the frontier is min(settled tip, fold frontier). After a restart the
   * fold resumes from the EARLIER of the chain tip and the overlay point, so an EB above the fold
   * frontier may still be certified by a block the re-fold has yet to apply.
   */
  @Test
  void theFrontierIsTheEarlierOfTheSettledTipAndTheFoldPoint(@TempDir Path dir) {
    EbTxStore store = new EbTxStore(dir);
    for (int s = 0; s < 100; s++) {
      store.put(s, eb(s), txs(s));
    }
    store.markCertifiedSetComplete();
    AtomicBoolean announced = new AtomicBoolean();
    // The test is about the frontier, not the rewrite threshold: the second tick drops 10 of 60
    // records, under the default garbage ratio, so let any garbage trigger the rewrite.
    String ratio = "cardano.bean.ebTxs.compactGarbageRatio";
    String saved = System.getProperty(ratio);
    System.setProperty(ratio, "0.01");
    try {
      assertEquals(
          40,
          HistoryRetention.collectUncertifiedEbTxs(store, () -> 90, () -> 40, announced),
          "the fold point (40) bounds it, not the settled tip (90)");
      assertTrue(store.contains(40, eb(40)), "at the frontier: kept");
      assertEquals(
          10,
          HistoryRetention.collectUncertifiedEbTxs(
              store, () -> 50, () -> Long.MAX_VALUE, announced),
          "no overlay: the settled tip bounds it");
    } finally {
      if (saved == null) {
        System.clearProperty(ratio);
      } else {
        System.setProperty(ratio, saved);
      }
      store.close();
    }
  }

  /** (-) Unarmed (no boot re-fold yet, or a snapshot boot): the tick collects nothing. */
  @Test
  void anUnarmedStoreIsNotCollected(@TempDir Path dir) {
    EbTxStore store = new EbTxStore(dir);
    store.put(1, eb(1), txs(1));
    AtomicBoolean announced = new AtomicBoolean();
    assertEquals(0, HistoryRetention.collectUncertifiedEbTxs(store, () -> 99, () -> 99, announced));
    assertTrue(announced.get(), "the wait is logged once");
    assertTrue(store.contains(1, eb(1)));
    store.close();
  }

  /** (+) The collector thread runs under the archival default and stops. */
  @Test
  void theCollectorStartsAndStops(@TempDir Path dir) throws Exception {
    EbTxStore store = new EbTxStore(dir.resolve("eb-txs"));
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2)) {
      AtomicBoolean running = new AtomicBoolean(true);
      Thread t = HistoryRetention.startEbTxCollector(store, db, () -> Long.MAX_VALUE, running::get);
      running.set(false);
      t.interrupt();
      t.join(2_000);
      assertFalse(t.isAlive());
    }
    store.close();
  }
}
