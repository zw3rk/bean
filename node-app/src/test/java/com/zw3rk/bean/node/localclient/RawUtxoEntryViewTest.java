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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.OverlayUtxoMap;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The off-heap validation UTxO end to end: {@link RawUtxoEntryView} decodes raw Conway TxOut bytes
 * from a {@link RawUtxoStore} to {@link UtxoEntry} on demand, and {@link OverlayUtxoMap} layers the
 * validator's mutations over it — the stack {@code FullNodeMain} hands to {@code
 * Mempool.setFullValidation} in place of a heap-materialised UTxO map.
 */
class RawUtxoEntryViewTest {

  private static byte[] fill(int len, int b) {
    byte[] a = new byte[len];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  /** A Conway ada-only TxOut {@code {0: 57-byte base address, 1: coin}} with a key payment cred. */
  private static byte[] adaTxOut(int payByte, long coin) {
    byte[] addr = new byte[57];
    addr[0] = 0x00; // testnet base address, key payment credential
    System.arraycopy(fill(28, payByte), 0, addr, 1, 28);
    System.arraycopy(fill(28, 0x55), 0, addr, 29, 28);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static RawUtxoStore build(Path dir, RawUtxoStore.Entry... entries) throws Exception {
    List<RawUtxoStore.Entry> list = new ArrayList<>(Arrays.asList(entries));
    return RawUtxoStore.build(dir, list.iterator());
  }

  @Test
  void viewDecodesEntriesOnDemand(@TempDir Path dir) throws Exception {
    try (RawUtxoStore store =
        build(
            dir,
            new RawUtxoStore.Entry(txId(1), 0, adaTxOut(0xAA, 1_000_000)),
            new RawUtxoStore.Entry(txId(2), 3, adaTxOut(0xBB, 2_500_000)))) {
      var view = new RawUtxoEntryView(store);

      assertEquals(2, view.size());
      assertFalse(view.isEmpty());

      UtxoEntry e1 = view.get(new Transaction.Input(txId(1), 0));
      assertEquals(1_000_000, e1.coin());
      assertArrayEquals(fill(28, 0xAA), e1.paymentCredential().hash());

      assertEquals(2_500_000, view.get(new Transaction.Input(txId(2), 3)).coin());
      assertTrue(view.containsKey(new Transaction.Input(txId(2), 3)));
      assertNull(view.get(new Transaction.Input(txId(2), 0)), "ix is part of the key");
      assertNull(view.get(new Transaction.Input(txId(9), 0)), "absent");
    }
  }

  @Test
  void viewIsReadOnly(@TempDir Path dir) throws Exception {
    try (RawUtxoStore store = build(dir, new RawUtxoStore.Entry(txId(1), 0, adaTxOut(0x01, 1)))) {
      var view = new RawUtxoEntryView(store);
      assertThrows(
          UnsupportedOperationException.class,
          () -> view.put(new Transaction.Input(txId(2), 0), UtxoEntry.ofCoin(5)));
      assertThrows(UnsupportedOperationException.class, view::entrySet);
    }
  }

  @Test
  void overlayOverOffHeapBaseValidatesLikeAHeapMap(@TempDir Path dir) throws Exception {
    try (RawUtxoStore store =
        build(
            dir,
            new RawUtxoStore.Entry(txId(1), 0, adaTxOut(0xAA, 1_000_000)),
            new RawUtxoStore.Entry(txId(2), 0, adaTxOut(0xBB, 2_000_000)))) {
      // The exact stack Mempool.setFullValidation builds: overlay over the off-heap base.
      var working = new OverlayUtxoMap(new RawUtxoEntryView(store));
      assertEquals(2, working.size());

      // Read a base entry (decoded through the view).
      assertEquals(1_000_000, working.get(new Transaction.Input(txId(1), 0)).coin());

      // A validator produces a new output (put) and consumes a base input (remove).
      var newOut = new Transaction.Input(txId(3), 0);
      assertNull(working.put(newOut, UtxoEntry.ofCoin(500_000)));
      assertEquals(500_000, working.get(newOut).coin());

      UtxoEntry spent = working.remove(new Transaction.Input(txId(1), 0));
      assertEquals(1_000_000, spent.coin(), "remove returns the prior (base) value");
      assertNull(working.get(new Transaction.Input(txId(1), 0)), "the base entry is now hidden");
      assertEquals(2, working.size(), "−1 base entry, +1 produced output");

      // The off-heap base is untouched by the overlay mutations.
      assertEquals(
          1_000_000, new RawUtxoEntryView(store).get(new Transaction.Input(txId(1), 0)).coin());
    }
  }
}
