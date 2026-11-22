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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC21 F8.3 (HARDEN review 2026-11-21): a scan at a pinned point ({@code GetUTxOByAddress}, {@code
 * GetUTxOWhole}) is re-run when a fold logged new priors while it ran ({@code
 * SnapshotUtxoLsm.byAddressAt} / {@code wholeCborAt}), in a {@code while (true)}. Under a steady
 * fold (catch-up) a long scan could retry for as long as blocks kept settling. The retry is now
 * bounded: after {@code PIN_SCAN_ATTEMPTS} attempts the query fails ({@link
 * UtxoPinScanContendedException}). Review 3 (R3-2): it never holds folds off to get an answer.
 *
 * <p>Each scan attempt here lands a fold on another thread, as the node's settle would, and waits
 * up to 300 ms for it to log.
 */
final class Regression_hc21_f8_pinned_scan_retries_are_bounded {

  private static final int NET = 0;
  private static final LedgerPoint BASE = new LedgerPoint(100, hash(100));
  private static final int LATER_BLOCKS = 30;

  /** (−) By address: a fold lands in every attempt; the query fails after bounded attempts. */
  @Test
  @Timeout(60)
  void aByAddressScanUnderASteadyFoldEndsInBoundedAttempts(@TempDir Path dir) throws Exception {
    try (Fixture f = new Fixture(dir)) {
      UtxoPin pin = f.pinAfterThreeBlocks();
      byte[] want = f.wantByAddress;
      Folder folder = new Folder(f);
      f.lsm.byAddressScanHookForTest = folder::foldOneAndWait;
      assertThrows(
          UtxoPinScanContendedException.class,
          () -> pin.byAddress(addrSet(addr(0))),
          "no attempt is known to be the pin's answer");
      f.lsm.byAddressScanHookForTest = null;
      folder.finish();

      assertEquals(
          SnapshotUtxoLsm.PIN_SCAN_ATTEMPTS,
          folder.attempts.get(),
          "bounded attempts, not one per settled block");
      assertTrue(folder.folded.get() >= 1, "fixture: folds did land mid-scan");
      assertArrayEquals(want, pin.byAddress(addrSet(addr(0))), "the pin answers once quiet");
      pin.close();
    }
  }

  /** (−) The whole UTxO, the same. */
  @Test
  @Timeout(60)
  void aWholeScanUnderASteadyFoldEndsInBoundedAttempts(@TempDir Path dir) throws Exception {
    try (Fixture f = new Fixture(dir)) {
      UtxoPin pin = f.pinAfterThreeBlocks();
      byte[] want = f.wantWhole;
      Folder folder = new Folder(f);
      f.lsm.wholeScanHookForTest = folder::foldOneAndWait;
      assertThrows(UtxoPinScanContendedException.class, pin::wholeCbor);
      f.lsm.wholeScanHookForTest = null;
      folder.finish();

      assertEquals(SnapshotUtxoLsm.PIN_SCAN_ATTEMPTS, folder.attempts.get(), "bounded attempts");
      assertArrayEquals(want, pin.wholeCbor(), "the pin answers once quiet");
      pin.close();
    }
  }

  /** (+) Without a racing fold the scan answers in one attempt. */
  @Test
  @Timeout(60)
  void aQuietScanAnswersInOneAttempt(@TempDir Path dir) throws Exception {
    try (Fixture f = new Fixture(dir)) {
      UtxoPin pin = f.pinAfterThreeBlocks();
      AtomicInteger attempts = new AtomicInteger();
      f.lsm.byAddressScanHookForTest = attempts::incrementAndGet;
      assertArrayEquals(f.wantByAddress, pin.byAddress(addrSet(addr(0))));
      assertEquals(1, attempts.get());
      pin.close();
    }
  }

  /** Lands one fold per scan attempt, on its own thread, and waits up to 300 ms for it. */
  private static final class Folder {
    final Fixture f;
    final AtomicInteger attempts = new AtomicInteger();
    final AtomicInteger folded = new AtomicInteger();
    final AtomicLong next = new AtomicLong(104);
    final List<Thread> threads = new ArrayList<>();

    Folder(Fixture f) {
      this.f = f;
    }

    void foldOneAndWait() {
      attempts.incrementAndGet();
      long slot = next.getAndIncrement();
      if (slot > 103 + LATER_BLOCKS) {
        return;
      }
      Thread t =
          Thread.ofPlatform()
              .start(
                  () -> {
                    f.forks.foldThrough(slot);
                    folded.incrementAndGet();
                  });
      threads.add(t);
      try {
        t.join(300);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    void finish() throws InterruptedException {
      for (Thread t : threads) {
        t.join(10_000);
      }
    }
  }

  // ------------------------------------------------------------------ fixture

  /** The SnapshotUtxoLsmPinTest fixture: three base outputs at address 0, an LSM overlay. */
  private static final class Fixture implements AutoCloseable {
    final RawUtxoStore base;
    final LsmUtxoStore overlay;
    final SnapshotUtxoLsm lsm;
    final MultiForkUtxo forks;
    byte[] wantByAddress;
    byte[] wantWhole;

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
      wantByAddress = lsm.byAddress(addrSet(addr(0)));
      wantWhole = lsm.wholeCbor();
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
