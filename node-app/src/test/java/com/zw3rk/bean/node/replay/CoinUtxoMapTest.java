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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The primitive open-addressing {@link CoinUtxoMap}: basic ops + a randomized differential test.
 */
final class CoinUtxoMapTest {

  private static byte[] txid(int seed) {
    byte[] t = new byte[32];
    new Random(seed).nextBytes(t);
    return t;
  }

  @Test
  void putGetRemoveBasics() {
    CoinUtxoMap m = new CoinUtxoMap(8);
    byte[] a = txid(1);
    m.put(a, 0, 1000);
    m.put(a, 1, 2000); // same txid, different index — distinct keys
    assertEquals(2, m.size());
    assertEquals(2000, m.remove(a, 1));
    assertEquals(CoinUtxoMap.NOT_FOUND, m.remove(a, 1), "second remove is absent");
    assertEquals(1000, m.remove(a, 0));
    assertEquals(0, m.size());
    assertEquals(CoinUtxoMap.NOT_FOUND, m.remove(txid(99), 0), "unknown key absent");
  }

  @Test
  void backingIsOffHeapAndGrowsOffHeapOnResize() {
    // ADR-0022 / Stage 5: the live-coin table lives off the JVM heap, so a from-genesis sync can
    // reach tip with bounded heap. Assert the table is a non-empty off-heap segment that grows
    // (resizes) off-heap as entries are added — not on the heap.
    CoinUtxoMap m = new CoinUtxoMap(8);
    long initial = m.offHeapBytes();
    assertTrue(initial > 0, "table is backed by an off-heap segment");
    for (int i = 0; i < 5000; i++) {
      m.put(txid(i), 0, i + 1L);
    }
    assertTrue(m.offHeapBytes() > initial, "off-heap table resized off-heap as it filled");
  }

  @Test
  void scaleFillKeepsTheDataOffHeap() {
    // ADR-0010 Stage 5 / from-genesis to-tip-at-scale, SYNTHESIZED (CLAUDE.md "synthesize soaks —
    // don't default to wall-clock"): filling the live-coin table to a multi-hundred-MB size keeps
    // the data OFF the JVM heap. The old long[] backing would have grown the heap by the same
    // amount and OOM'd a small -Xmx; here the JVM heap barely moves while the off-heap segment
    // scales. (The live full-mainnet from-genesis run is the non-synthesizable residue.)
    int n = 2_000_000;
    Runtime rt = Runtime.getRuntime();
    System.gc();
    long heapBefore = rt.totalMemory() - rt.freeMemory();
    CoinUtxoMap m = new CoinUtxoMap(n);
    byte[] t = new byte[32];
    for (int i = 0; i < n; i++) {
      t[0] = (byte) i;
      t[1] = (byte) (i >>> 8);
      t[2] = (byte) (i >>> 16);
      t[3] = (byte) (i >>> 24); // distinct 32-byte ids (first 4 bytes = i, rest 0)
      m.put(t, 0, i + 1L);
    }
    assertEquals(n, m.size());
    long offHeap = m.offHeapBytes();
    assertTrue(
        offHeap > (long) n * 40, n + " entries occupy ~" + (offHeap >> 20) + " MiB off-heap");
    System.gc();
    long heapDelta = (rt.totalMemory() - rt.freeMemory()) - heapBefore;
    assertTrue(
        heapDelta < offHeap / 2,
        "JVM heap grew ~" + (heapDelta >> 20) + " MiB vs ~" + (offHeap >> 20) + " MiB off-heap");
  }

  @Test
  void updateOverwritesCoin() {
    CoinUtxoMap m = new CoinUtxoMap(8);
    byte[] a = txid(2);
    m.put(a, 0, 500);
    m.put(a, 0, 777); // update
    assertEquals(1, m.size());
    assertEquals(777, m.remove(a, 0));
  }

  @Test
  void survivesResizeWithManyEntries() {
    CoinUtxoMap m = new CoinUtxoMap(8); // tiny → forces several resizes
    int n = 5000;
    for (int i = 0; i < n; i++) {
      m.put(txid(i), i % 4, i * 7L + 1);
    }
    assertEquals(n, m.size());
    for (int i = 0; i < n; i++) {
      assertEquals(i * 7L + 1, m.remove(txid(i), i % 4), "entry " + i + " survives resize");
    }
    assertEquals(0, m.size());
  }

  @Test
  void differentialAgainstHashMapUnderHeavyChurn() {
    // Small key space + small initial capacity ⇒ many hash collisions, probe chains, backshifts,
    // and resizes — the regime that breaks a buggy open-addressing deletion. Cross-check every op
    // against a reference HashMap, then drain and confirm exact agreement.
    CoinUtxoMap map = new CoinUtxoMap(8);
    Map<String, Long> ref = new HashMap<>();
    Random rnd = new Random(42);
    byte[][] pool = new byte[64][];
    for (int i = 0; i < pool.length; i++) {
      pool[i] = txid(1000 + i);
    }
    for (int op = 0; op < 300_000; op++) {
      byte[] t = pool[rnd.nextInt(pool.length)];
      long ix = rnd.nextInt(4);
      String key = java.util.HexFormat.of().formatHex(t) + ":" + ix; // content key: hex(txid)+index
      if (rnd.nextBoolean()) {
        long coin = rnd.nextInt(1_000_000) + 1;
        map.put(t, ix, coin);
        ref.put(key, coin);
      } else {
        long got = map.remove(t, ix);
        Long exp = ref.remove(key);
        if (exp == null) {
          assertEquals(CoinUtxoMap.NOT_FOUND, got, "absent key at op " + op);
        } else {
          assertEquals(exp.longValue(), got, "coin mismatch at op " + op);
        }
      }
      if (op % 1000 == 0) {
        assertEquals(ref.size(), map.size(), "size mismatch at op " + op);
      }
    }
    // drain: every remaining reference entry must be present with the right coin
    for (Map.Entry<String, Long> e : ref.entrySet()) {
      String[] parts = e.getKey().split(":");
      byte[] t = java.util.HexFormat.of().parseHex(parts[0]);
      long ix = Long.parseLong(parts[1]);
      assertEquals(e.getValue().longValue(), map.remove(t, ix), "drain " + e.getKey());
    }
    assertEquals(0, map.size(), "map empty after draining all reference entries");
  }
}
