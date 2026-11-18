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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC21: the {@link SnapshotUtxoLsm} side of a {@link UtxoPin}, driven through a {@link
 * MultiForkUtxo} the way {@code MultiForkUtxoSink} drives it. (-) a store replacement mid-scan
 * makes the scan throw {@link UtxoPinInvalidatedException}, never answer from the replaced store;
 * (-) a single-peer below-frontier restore invalidates; (-) a handle over another store is not
 * pinned; (+) memory: a pin the settled frontier has passed on its own chain holds no layers, an
 * orphaned one holds exactly its own branch.
 */
final class SnapshotUtxoLsmPinTest {

  private static final int NET = 0;
  private static final LedgerPoint BASE = new LedgerPoint(100, hash(100, 0));

  @Test
  void aResetLandingMidScanMakesThePinThrowInsteadOfAnswering(@TempDir Path dir) throws Exception {
    try (Fixture f = new Fixture(dir, 1000)) {
      f.applySelected(101, 0, Map.of(key(1), present(addr(1), 5)));
      LedgerPoint p = new LedgerPoint(101, hash(101, 0));
      UtxoPin pin = f.lsm.pin(p, f.forks.handle("main")).orElseThrow();
      byte[] want = f.lsm.byAddress(addrSet(addr(0)));
      assertArrayEquals(want, pin.byAddress(addrSet(addr(0))), "exact before the reset");
      AtomicBoolean fired = new AtomicBoolean();
      f.lsm.byAddressScanHookForTest =
          () -> {
            if (fired.compareAndSet(false, true)) {
              f.lsm.reset(BASE); // the deep re-anchor's store replacement, mid-scan
            }
          };
      assertThrows(UtxoPinInvalidatedException.class, () -> pin.byAddress(addrSet(addr(0))));
      assertTrue(fired.get());
      assertThrows(UtxoPinInvalidatedException.class, () -> pin.byTxIn(txInSet(key(1))));
      assertThrows(UtxoPinInvalidatedException.class, pin::wholeCbor);
      assertEquals(0, f.lsm.pinCount());
    }
  }

  @Test
  void aBelowFrontierRestoreInvalidatesThePin(@TempDir Path dir) throws Exception {
    try (Fixture f = new Fixture(dir, 4, 2)) {
      // Single-peer path: every 2 blocks above k = 4 fold, so the frontier moves inside the run.
      List<LedgerPoint> points = new ArrayList<>();
      for (int n = 1; n <= 12; n++) {
        LedgerPoint p = new LedgerPoint(100 + n, hash(100 + n, 0));
        f.lsm.applyDiff(p, Map.of(key(10 + n), present(addr(0), n)));
        points.add(p);
      }
      UtxoPin pin = f.lsm.pin(points.get(11), f.lsm.headForTest()).orElseThrow();
      // One block below the frontier: still covered by the undo log, so the restore runs.
      LedgerPoint target = points.get((int) (f.lsm.settledFrontierSlot() - 1 - 101));
      f.lsm.rollbackTo(target); // below the frontier: the settled store is restored
      assertEquals(target, f.lsm.resumePoint(), "the below-frontier restore ran");
      assertThrows(UtxoPinInvalidatedException.class, () -> pin.byTxIn(txInSet(key(11))));
      pin.close();
    }
  }

  @Test
  void aHandleOverAnotherStoreIsNotPinned(@TempDir Path dir) throws Exception {
    try (Fixture f = new Fixture(dir, 1000);
        LsmUtxoStore other =
            LsmUtxoStore.create(dir.resolve("other"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      assertTrue(f.lsm.pin(BASE, LedgerHandle.base(other)).isEmpty());
      assertTrue(f.lsm.pin(BASE, LedgerHandle.base(f.lsm.settledBacking())).isPresent());
    }
  }

  @Test
  void aPinPassedOnItsOwnChainHoldsNoLayersAndAnOrphanedOneOnlyItsBranch(@TempDir Path dir)
      throws Exception {
    try (Fixture f = new Fixture(dir, 1000)) {
      for (int n = 1; n <= 10; n++) {
        f.applySelected(100 + n, 0, Map.of(key(n), present(addr(n % 3), n)));
      }
      UtxoPin onChain = f.lsm.pin(f.point(110, 0), f.forks.handle("main")).orElseThrow();
      LedgerHandle atF = f.forks.handle("main");
      for (int n = 11; n <= 14; n++) { // branch A: four blocks above F = 110
        f.applySelected(100 + n, 1, Map.of(key(n), present(addr(0), n)));
      }
      UtxoPin orphan = f.lsm.pin(f.point(114, 1), f.forks.handle("main")).orElseThrow();
      assertEquals(10, ((SettledUtxoPin) onChain).retainedLayers());
      assertEquals(14, ((SettledUtxoPin) orphan).retainedLayers());
      // Roll back to F and follow branch B past A's slots, then settle it all.
      f.lsm.lowerPinThresholds(f.point(110, 0));
      f.forks.replace("main", atF);
      f.lsm.adoptHandle(atF);
      for (int n = 11; n <= 20; n++) {
        f.applySelected(100 + n, 2, Map.of(key(100 + n), present(addr(1), n)));
      }
      f.forks.foldThrough(118);
      assertEquals(0, ((SettledUtxoPin) onChain).retainedLayers(), "passed on its own chain");
      assertEquals(4, ((SettledUtxoPin) orphan).retainedLayers(), "exactly branch A's blocks");
      assertTrue(orphan.logEntries() > 0);
      onChain.close();
      orphan.close();
    }
  }

  /**
   * The per-key race, made deterministic: a fold that spends a base output lands after the pin's
   * first log look missed and before its handle read reaches the settled store. The read then sees
   * the spend; the second log look finds the prior the fold logged first, so the pin still answers
   * the output.
   */
  @Test
  void aFoldLandingBetweenTheLogMissAndTheSettledReadIsCaughtByTheSecondLook(@TempDir Path dir)
      throws Exception {
    try (Fixture f = new Fixture(dir, 1000)) {
      UtxoKey baseKey = new UtxoKey(txId(1000), 0);
      for (int n = 1; n <= 3; n++) {
        f.applySelected(100 + n, 0, Map.of(key(n), present(addr(1), n)));
      }
      byte[] want = f.lsm.byTxIn(txInSet(baseKey, key(4)));
      SettledUtxoPin pin =
          (SettledUtxoPin) f.lsm.pin(f.point(103, 0), f.forks.handle("main")).orElseThrow();
      f.applySelected(104, 0, Map.of(baseKey, UtxoLookup.TOMBSTONE, key(4), present(addr(0), 4)));
      AtomicBoolean fired = new AtomicBoolean();
      pin.afterLogMissHookForTest =
          () -> {
            if (fired.compareAndSet(false, true)) {
              f.forks.foldThrough(104); // spends the base output in the settled store
            }
          };
      assertArrayEquals(want, pin.byTxIn(txInSet(baseKey, key(4))));
      assertTrue(fired.get(), "the fold landed inside the read");
      assertTrue(f.lsm.byTxIn(txInSet(baseKey)).length < want.length, "live: the output is spent");
      pin.close();
    }
  }

  /**
   * The scan race, made deterministic: a fold that spends a base output and creates one at the
   * same address lands after the pin's net was built and before the settled scan. The scan sees
   * the fold's writes; the log version moved, so the scan is re-run and answers the point.
   */
  @Test
  void aFoldLandingMidScanMakesThePinnedScanRunAgain(@TempDir Path dir) throws Exception {
    try (Fixture f = new Fixture(dir, 1000)) {
      UtxoKey baseKey = new UtxoKey(txId(1001), 0);
      for (int n = 1; n <= 3; n++) {
        f.applySelected(100 + n, 0, Map.of(key(n), present(addr(0), n)));
      }
      byte[] wantByAddress = f.lsm.byAddress(addrSet(addr(0)));
      byte[] wantWhole = f.lsm.wholeCbor();
      UtxoPin pin = f.lsm.pin(f.point(103, 0), f.forks.handle("main")).orElseThrow();
      f.applySelected(104, 0, Map.of(baseKey, UtxoLookup.TOMBSTONE, key(4), present(addr(0), 4)));
      f.applySelected(105, 0, Map.of(key(1), UtxoLookup.TOMBSTONE, key(5), present(addr(0), 5)));
      AtomicBoolean first = new AtomicBoolean();
      f.lsm.byAddressScanHookForTest =
          () -> {
            if (first.compareAndSet(false, true)) {
              f.forks.foldThrough(104);
            }
          };
      assertArrayEquals(wantByAddress, pin.byAddress(addrSet(addr(0))));
      assertTrue(first.get(), "the fold landed inside the by-address scan");
      AtomicBoolean second = new AtomicBoolean();
      f.lsm.wholeScanHookForTest =
          () -> {
            if (second.compareAndSet(false, true)) {
              f.forks.foldThrough(105);
            }
          };
      assertArrayEquals(wantWhole, pin.wholeCbor());
      assertTrue(second.get(), "the fold landed inside the whole scan");
      pin.close();
    }
  }

  // ------------------------------------------------------------------ fixture

  /** An off-heap base with three outputs at address 0, an LSM overlay, the view, one fork. */
  private static final class Fixture implements AutoCloseable {
    final RawUtxoStore base;
    final LsmUtxoStore overlay;
    final SnapshotUtxoLsm lsm;
    final MultiForkUtxo forks;

    Fixture(Path dir, int flushEvery) throws Exception {
      this(dir, 8, flushEvery);
    }

    Fixture(Path dir, int k, int flushEvery) throws Exception {
      base =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(
                      new RawUtxoStore.Entry(txId(1000), 0, txOut(addr(0), 1)),
                      new RawUtxoStore.Entry(txId(1001), 0, txOut(addr(0), 2)),
                      new RawUtxoStore.Entry(txId(1002), 0, txOut(addr(0), 3)))
                  .iterator());
      overlay = LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      lsm = new SnapshotUtxoLsm(null, NET, base, overlay, BASE, k, flushEvery, null);
      forks = new MultiForkUtxo(lsm.settledBacking(), "main");
    }

    LedgerPoint point(long slot, int branch) {
      return new LedgerPoint(slot, hash(slot, branch));
    }

    void applySelected(long slot, int branch, Map<UtxoKey, UtxoLookup> diff) {
      forks.apply("main", diff, slot);
      lsm.adoptHandle(forks.selected());
      lsm.setLivePoint(point(slot, branch));
    }

    @Override
    public void close() throws Exception {
      overlay.close();
      base.close();
    }
  }

  private static UtxoKey key(int n) {
    return new UtxoKey(txId(n), 0);
  }

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[0] = (byte) (n >>> 8);
    id[1] = (byte) n;
    id[31] = 0x5a;
    return id;
  }

  private static byte[] hash(long slot, int branch) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (slot >>> (8 * i));
    }
    h[8] = (byte) branch;
    return h;
  }

  private static byte[] addr(int n) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) (0x20 + n));
    return a;
  }

  private static byte[] txOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(1_000_000L + coin)
        .toByteArray();
  }

  private static UtxoLookup present(byte[] addr, long coin) {
    return new UtxoLookup.Present(txOut(addr, coin));
  }

  private static byte[] txInSet(UtxoKey... keys) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(keys.length);
    for (UtxoKey k : keys) {
      w.writeArrayHeader(2).writeBytes(k.txId()).writeUInt(k.ix());
    }
    return w.toByteArray();
  }

  private static byte[] addrSet(byte[] addr) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr).toByteArray();
  }
}
