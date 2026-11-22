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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC21 review 3, R3-2: F8.3 ran a pinned scan's last attempt while holding the UTxO pin registry's
 * lock, so a settle (which logs into the pins under that lock, holding the sink's monitor) waited
 * for one whole scan, and block adoption with it: the reviewer's probe measured a fold waiting
 * 1,926 ms behind a 1.5 s scan. A scan never holds that lock now; after its bounded attempts the
 * query fails ({@link UtxoPinScanContendedException}). Here a fold lands, on its own thread, in
 * every attempt of a by-address scan, and each must finish while the scan is still running.
 */
final class Regression_hc21_r3_a_pinned_scan_never_holds_a_fold {

  private static final int NET = 0;
  private static final LedgerPoint BASE = new LedgerPoint(100, hash(100));
  private static final int LATER_BLOCKS = 30;

  /** (−) Every attempt's fold finishes while the scan is still running. */
  @Test
  @Timeout(60)
  void aFoldIsNeverBlockedByARunningPinnedScan(@TempDir Path dir) throws Exception {
    try (Fixture f = new Fixture(dir)) {
      UtxoPin pin = f.pinAfterThreeBlocks();
      AtomicLong next = new AtomicLong(104);
      List<Long> foldMs = new CopyOnWriteArrayList<>();
      List<Boolean> doneWhileTheScanWaited = new ArrayList<>();
      List<Thread> folds = new ArrayList<>();
      f.lsm.byAddressScanHookForTest =
          () -> {
            long slot = next.getAndIncrement();
            Thread t =
                Thread.ofPlatform()
                    .start(
                        () -> {
                          long t0 = System.nanoTime();
                          f.forks.foldThrough(slot);
                          foldMs.add((System.nanoTime() - t0) / 1_000_000);
                        });
            folds.add(t);
            try {
              // The scan is "long": it waits here for the fold. A fold that needs a lock the scan
              // holds cannot finish before this wait ends, however fast the host; one that does not
              // finishes within it unless the host stalls a fold for 10 s.
              t.join(10_000);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            doneWhileTheScanWaited.add(!t.isAlive());
          };
      try {
        pin.byAddress(addrSet(addr(0)));
      } catch (RuntimeException gaveUp) {
        // the answer is the next test's subject; here only the folds' latency matters
      }
      f.lsm.byAddressScanHookForTest = null;
      for (Thread t : folds) {
        t.join(10_000);
      }

      assertTrue(folds.size() >= 2, "fixture: folds landed in several attempts: " + folds.size());
      assertEquals(folds.size(), foldMs.size(), "every fold finished");
      assertTrue(
          !doneWhileTheScanWaited.contains(false),
          "every fold finished while the scan was still running: "
              + doneWhileTheScanWaited
              + ", fold times (ms) "
              + foldMs);
      pin.close();
    }
  }

  /**
   * (+) R3-2's other half: overtaken by a settle in each of its {@code PIN_SCAN_ATTEMPTS} attempts,
   * the query fails ({@link UtxoPinScanContendedException}, not a storage failure) instead of
   * holding the settles off, and the pin answers once the settles stop.
   */
  @Test
  @Timeout(60)
  void aScanOvertakenByEverySettleFailsAndAnswersOnceQuiet(@TempDir Path dir) throws Exception {
    try (Fixture f = new Fixture(dir)) {
      UtxoPin pin = f.pinAfterThreeBlocks();
      byte[] want = f.lsm.byAddress(addrSet(addr(0)));
      AtomicLong next = new AtomicLong(104);
      java.util.concurrent.atomic.AtomicInteger attempts =
          new java.util.concurrent.atomic.AtomicInteger();
      f.lsm.byAddressScanHookForTest =
          () -> {
            attempts.incrementAndGet();
            f.forks.foldThrough(next.getAndIncrement()); // on the scan's thread: no lock is held
          };
      assertThrows(UtxoPinScanContendedException.class, () -> pin.byAddress(addrSet(addr(0))));
      assertEquals(SnapshotUtxoLsm.PIN_SCAN_ATTEMPTS, attempts.get());
      f.lsm.byAddressScanHookForTest = null;
      assertArrayEquals(
          f.wantAtPin, pin.byAddress(addrSet(addr(0))), "the pin's answer when quiet");
      assertTrue(want.length > 0);
      pin.close();
    }
  }

  // ------------------------------------------------------------------ fixture

  /** The SnapshotUtxoLsmPinTest fixture: three base outputs at address 0, an LSM overlay. */
  private static final class Fixture implements AutoCloseable {
    final RawUtxoStore base;
    final LsmUtxoStore overlay;
    final SnapshotUtxoLsm lsm;
    final MultiForkUtxo forks;
    byte[] wantAtPin;

    Fixture(Path dir) throws Exception {
      base =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(
                      new RawUtxoStore.Entry(txId(1000), 0, txOut(addr(0), 1)),
                      new RawUtxoStore.Entry(txId(1001), 0, txOut(addr(0), 2)),
                      new RawUtxoStore.Entry(txId(1002), 0, txOut(addr(0), 3)))
                  .iterator());
      overlay = LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      lsm = new SnapshotUtxoLsm(null, NET, base, overlay, BASE, 1000, 100_000, null);
      forks = new MultiForkUtxo(lsm.settledBacking(), "main");
    }

    /** Three blocks, the pin at the third, then {@link #LATER_BLOCKS} more blocks, unsettled. */
    UtxoPin pinAfterThreeBlocks() {
      for (int n = 1; n <= 3; n++) {
        applySelected(100 + n, Map.of(key(n), present(addr(0), n)));
      }
      wantAtPin = lsm.byAddress(addrSet(addr(0)));
      UtxoPin pin = lsm.pin(new LedgerPoint(103, hash(103)), forks.handle("main")).orElseThrow();
      for (int n = 4; n <= 3 + LATER_BLOCKS; n++) {
        applySelected(100 + n, Map.of(key(n), present(addr(0), n)));
      }
      return pin;
    }

    void applySelected(long slot, Map<UtxoKey, UtxoLookup> diff) {
      forks.apply("main", diff, slot);
      lsm.adoptHandle(forks.selected());
      lsm.setLivePoint(new LedgerPoint(slot, hash(slot)));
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

  private static byte[] hash(long slot) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (slot >>> (8 * i));
    }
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

  private static byte[] addrSet(byte[] addr) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr).toByteArray();
  }
}
