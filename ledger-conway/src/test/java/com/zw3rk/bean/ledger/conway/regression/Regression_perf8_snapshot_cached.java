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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PERF-8 (deep review 2026-07-13): {@link Mempool#snapshot()} is called once per TxSubmission2
 * {@code RequestTxIds} round per peer; on an idle mempool that was a full {@code List.copyOf} every
 * round. The immutable snapshot is now cached and returned unchanged while the held set is stable,
 * and invalidated on <b>any</b> structural change — add, remove, drop-on-revalidate, eviction.
 *
 * <p>This pins the cache contract: the same instance is returned across unchanged rounds (the copy
 * is shared), yet a new instance appears whenever the contents change — including a {@code remove}
 * (a landed tx), which does <em>not</em> bump {@code changeVersion} (that wakes {@code awaitChange}
 * only on growth). That is the reason the cache is keyed on a dedicated content counter, not on
 * {@code changeVersion}: keying it on {@code changeVersion} would return a stale snapshot after a
 * removal.
 */
final class Regression_perf8_snapshot_cached {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The fixture's name for tx {@code n}: its id before HC29 made the id the body hash. */
  private static byte[] label(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  /** HC29: label hex -> the real id (body hash) of the tx last built under that label. */
  private static final Map<String, byte[]> REAL = new java.util.concurrent.ConcurrentHashMap<>();

  /** The real id of tx {@code n} once built, else its label (an input no tx produced). */
  private static byte[] id(int n) {
    byte[] label = label(n);
    return REAL.getOrDefault(HexFormat.of().formatHex(label), label);
  }

  private static Mempool.Tx labelled(byte[] label, Mempool.Tx held) {
    REAL.put(HexFormat.of().formatHex(label), held.transaction().txId());
    return held;
  }

  private static Transaction.Output out(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(coin));
  }

  private static Mempool.Tx tx(byte[] txId, Transaction.Input input, long coin) {
    Transaction t = new Transaction(txId, List.of(input), List.of(out(coin)), 0);
    return labelled(txId, MempoolTxs.of(t));
  }

  @Test
  void snapshotIsStableAcrossUnchangedRoundsAndInvalidatedOnAddAndRemove() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x0B), 0);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(a, UtxoEntry.ofCoin(1000));
    tip.put(b, UtxoEntry.ofCoin(1000));
    Mempool mempool = new Mempool(tip, null, -1, 1 << 20);
    assertTrue(mempool.add(tx(label(1), a, 1000)));

    List<Mempool.Tx> s1 = mempool.snapshot();
    List<Mempool.Tx> s2 = mempool.snapshot();
    assertSame(
        s1, s2, "repeated snapshot() rounds on an unchanged mempool share one immutable copy");
    assertEquals(1, s1.size());

    // Accepting a tx invalidates the cache.
    assertTrue(mempool.add(tx(label(2), b, 1000)));
    List<Mempool.Tx> s3 = mempool.snapshot();
    assertNotSame(s1, s3, "an accept invalidates the cached snapshot");
    assertEquals(2, s3.size());
    assertSame(s3, mempool.snapshot(), "stable again until the next change");

    // Removing a landed tx invalidates the cache — even though remove() does NOT bump
    // changeVersion.
    mempool.remove(List.of(id(1)));
    List<Mempool.Tx> s4 = mempool.snapshot();
    assertNotSame(s3, s4, "a remove invalidates the cached snapshot");
    assertEquals(1, s4.size(), "the fresh snapshot reflects the removal (not stale)");
  }

  @Test
  void dropOnRevalidateInvalidatesTheSnapshotCache() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(a, UtxoEntry.ofCoin(1000));
    Mempool mempool = new Mempool(live, null, -1, 1 << 20);
    assertTrue(mempool.add(tx(label(1), a, 1000)));

    List<Mempool.Tx> before = mempool.snapshot();
    assertEquals(1, before.size());

    // A block spends A on-chain; the incremental revalidate drops the now-invalid tx.
    live.remove(a);
    mempool.revalidate();

    List<Mempool.Tx> after = mempool.snapshot();
    assertNotSame(before, after, "a drop on revalidate invalidates the cached snapshot");
    assertEquals(0, after.size(), "the fresh snapshot reflects the drop");
  }
}
