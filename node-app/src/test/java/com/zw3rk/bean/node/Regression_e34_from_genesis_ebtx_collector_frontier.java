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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.EbTxStore;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E34 (darwin-2, 2026-11-05): the Leios producer's {@code eb-txs.dat} reached 54 GB of a 57 GB DB
 * and grew ~13 GiB/day; the uncertified-EB collection never removed a record.
 *
 * <p>Root cause: {@code LocalServicesStage} fed the collector the chain pruner's checkpoint floor
 * as its fold frontier. A from-genesis node (no snapshot, with an overlay) pins that floor at 0 so
 * the pruner keeps the genesis prefix the boot replay needs. The collector's frontier is {@code
 * min(settled, fold frontier)}, so it was 0 and {@code pruneUncertifiedBelow(0)} matched nothing,
 * although the boot re-fold had armed the certified set ("✓ from-genesis: CertState rebuilt …" at
 * 08:17:50Z, and never a "🧹 eb-txs: collected" line).
 */
final class Regression_e34_from_genesis_ebtx_collector_frontier {

  private static byte[] eb(int n) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) 0xE3);
    h[31] = (byte) n;
    return h;
  }

  private static List<byte[]> txs(int n) {
    return List.of(new byte[] {(byte) n, 3, 4});
  }

  /** A LiveUtxo whose only live method is {@code currentPoint}. */
  private static LiveUtxo overlayAt(AtomicReference<LedgerPoint> point) {
    return (LiveUtxo)
        Proxy.newProxyInstance(
            LiveUtxo.class.getClassLoader(),
            new Class<?>[] {LiveUtxo.class},
            (proxy, method, args) -> {
              if (method.getName().equals("currentPoint")) {
                return point.get();
              }
              throw new UnsupportedOperationException(method.getName());
            });
  }

  /** Slots 0..99, one EB each; 10, 20 and 30 certified; armed as after the boot re-fold. */
  private static EbTxStore armedStore(Path dir) {
    EbTxStore store = new EbTxStore(dir);
    for (int s = 0; s < 100; s++) {
      store.put(s, eb(s), txs(s));
    }
    for (int s : new int[] {10, 20, 30}) {
      store.markCertified(s, eb(s));
    }
    store.markCertifiedSetComplete();
    return store;
  }

  /**
   * (-) The live failure: the pruner's from-genesis floor (0) as the frontier collects nothing from
   * an armed store. This is the 74b557992 wiring, kept as the oracle for why the frontier changed.
   */
  @Test
  void thePrunerFloorAsTheFrontierCollectsNothing(@TempDir Path dir) {
    EbTxStore store = armedStore(dir);
    LongSupplier fromGenesisPruneFloor = () -> 0L; // replaysFromGenesis ⇒ 0
    long removed =
        HistoryRetention.collectUncertifiedEbTxs(
            store, () -> 90, fromGenesisPruneFloor, new AtomicBoolean());
    assertEquals(0, removed, "min(settled 90, floor 0) = 0: nothing is ever below it");
    assertEquals(100, store.size());
    store.close();
  }

  /** (+) The fix: the overlay's fold point is the frontier, so the armed store is collected. */
  @Test
  void theOverlayFoldPointBoundsTheCollection(@TempDir Path dir) {
    EbTxStore store = armedStore(dir);
    long before = store.dataFileLength();
    AtomicReference<LedgerPoint> point = new AtomicReference<>(new LedgerPoint(60, eb(60)));
    LongSupplier frontier = LocalServicesStage.ebCollectorFoldFrontier(overlayAt(point));

    long removed =
        HistoryRetention.collectUncertifiedEbTxs(store, () -> 90, frontier, new AtomicBoolean());

    assertEquals(57, removed, "slots 0..59 less the 3 certified");
    assertTrue(store.dataFileLength() < before, "the file shrinks");
    for (int s : new int[] {10, 20, 30}) {
      assertTrue(store.contains(s, eb(s)), "certified closure at " + s + " kept");
    }
    for (int s = 60; s < 100; s++) {
      assertTrue(store.contains(s, eb(s)), "at/above the fold point " + s + " kept");
    }
    assertFalse(store.contains(59, eb(59)));
    store.close();
  }

  /** (-) The settled tip still bounds it when the fold is ahead of it (rollback window). */
  @Test
  void theSettledTipBoundsAFoldAheadOfIt(@TempDir Path dir) {
    EbTxStore store = armedStore(dir);
    AtomicReference<LedgerPoint> point = new AtomicReference<>(new LedgerPoint(95, eb(95)));
    LongSupplier frontier = LocalServicesStage.ebCollectorFoldFrontier(overlayAt(point));
    assertEquals(
        37,
        HistoryRetention.collectUncertifiedEbTxs(store, () -> 40, frontier, new AtomicBoolean()),
        "slots 0..39 less the 3 certified");
    assertTrue(store.contains(40, eb(40)), "at the settled tip: kept");
    store.close();
  }

  /**
   * E34 review F7: pin the stage wiring. The stage starts the collector through {@code
   * startEbTxCollector(store, chainDb, overlay, ...)}, so the frontier the collector receives is
   * the overlay's live fold point, tracking it as it moves — never the pruner's from-genesis floor
   * (0), which would make the collector inert again.
   */
  @Test
  void theStageHandsTheCollectorTheLiveOverlayFoldPoint(@TempDir Path dir) {
    EbTxStore store = armedStore(dir);
    AtomicReference<LongSupplier> handed = new AtomicReference<>();
    AtomicReference<EbTxStore> handedStore = new AtomicReference<>();
    AtomicReference<LedgerPoint> point = new AtomicReference<>(new LedgerPoint(60, eb(60)));

    Thread started =
        LocalServicesStage.startEbTxCollector(
            store,
            null,
            overlayAt(point),
            () -> true,
            (s, chainDb, frontier, running) -> {
              handedStore.set(s);
              handed.set(frontier);
              return null;
            });

    assertNull(started);
    assertSame(store, handedStore.get(), "the collector gets the sidecar store");
    assertEquals(60L, handed.get().getAsLong(), "the overlay's fold point, not the floor 0");
    assertEquals(
        57,
        HistoryRetention.collectUncertifiedEbTxs(
            store, () -> 90, handed.get(), new AtomicBoolean()),
        "the handed frontier collects slots 0..59 less the 3 certified");
    point.set(new LedgerPoint(75, eb(75)));
    assertEquals(75L, handed.get().getAsLong(), "and it follows the overlay");
    store.close();
  }

  /**
   * (-) An overlay that has folded nothing yet collects nothing; no overlay keeps the old bound.
   */
  @Test
  void anUnfoldedOverlayCollectsNothingAndNoOverlayUsesTheSettledTip(@TempDir Path dir) {
    EbTxStore store = armedStore(dir);
    AtomicReference<LedgerPoint> point = new AtomicReference<>(null);
    LongSupplier unfolded = LocalServicesStage.ebCollectorFoldFrontier(overlayAt(point));
    assertEquals(0L, unfolded.getAsLong());
    assertEquals(
        0,
        HistoryRetention.collectUncertifiedEbTxs(store, () -> 90, unfolded, new AtomicBoolean()));
    assertEquals(Long.MAX_VALUE, LocalServicesStage.ebCollectorFoldFrontier(null).getAsLong());
    assertEquals(100, store.size());
    store.close();
  }
}
