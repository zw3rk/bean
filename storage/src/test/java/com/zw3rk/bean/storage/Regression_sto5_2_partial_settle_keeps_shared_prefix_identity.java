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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Defect STO5-2: a partial {@link MultiForkUtxo#settleTo} must keep the surviving common-prefix
 * layers shared by object identity, so {@link MultiForkUtxo#minCommonSettledSlot} still sees the
 * prefix and settlement can advance past the partial point.
 *
 * <p>Before the fix, every fork rebuilt its own {@link OverlayLayer} chain, so after settling slot
 * 1 of a shared 1..3 prefix the anchor dropped to 1 and a {@code settleTo(3)} stayed wedged at 1.
 */
final class Regression_sto5_2_partial_settle_keeps_shared_prefix_identity {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int n) {
    byte[] t = new byte[32];
    t[0] = (byte) n;
    t[1] = (byte) (n >>> 8);
    return t;
  }

  private static byte[] val(int n) {
    return new byte[] {(byte) n, (byte) (n >>> 8), (byte) (n >>> 16), (byte) (n >>> 24)};
  }

  private static UtxoKey key(int id, int ix) {
    return new UtxoKey(txId(id), ix);
  }

  /**
   * (−) After a partial settle of slot 1, the surviving shared layers 2..3 keep one identity: the
   * anchor is still 3 and settlement advances to 3 with every fork's reads intact.
   */
  @Test
  void partialSettleKeepsTheSharedPrefixSettleable(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = LsmUtxoStore.create(dir, BPK)) {
      MultiForkUtxo m = new MultiForkUtxo(s, "root");
      m.apply("root", Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 1);
      m.apply("root", Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 2);
      m.apply("root", Map.of(key(5, 0), new UtxoLookup.Present(val(500))), 3);
      m.fork("root", "A");
      m.fork("root", "B");

      assertEquals(3, m.minCommonSettledSlot(), "the shared 1..3 prefix settles to 3");
      assertEquals(1, m.settleTo(1), "the partial settle advances to 1");
      assertEquals(
          3,
          m.minCommonSettledSlot(),
          "the surviving shared layers 2..3 keep one identity across forks");
      assertEquals(3, m.settleTo(3), "settlement advances past the partial point");

      for (Object f : List.of("root", "A", "B")) {
        assertArrayEquals(val(300), m.handle(f).get(txId(3), 0).orElseThrow(), "fork " + f);
        assertArrayEquals(val(400), m.handle(f).get(txId(4), 0).orElseThrow(), "fork " + f);
        assertArrayEquals(val(500), m.handle(f).get(txId(5), 0).orElseThrow(), "fork " + f);
        assertEquals(0, m.handle(f).depth(), "fork " + f + " is fully settled");
      }
      assertArrayEquals(val(300), s.get(txId(3), 0).orElseThrow(), "settled into the backing");
    }
  }

  /**
   * (+) The control: genuinely diverged forks still clamp the safe anchor to the shared prefix, and
   * a full settle of that prefix works with per-fork reads intact.
   */
  @Test
  void divergedForksStillClampToTheSharedAnchor(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = LsmUtxoStore.create(dir, BPK)) {
      MultiForkUtxo m = new MultiForkUtxo(s, "root");
      m.apply("root", Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 1);
      m.apply("root", Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 2);
      m.fork("root", "A");
      m.fork("root", "B");
      m.apply("A", Map.of(key(6, 0), new UtxoLookup.Present(val(600))), 3);
      m.apply("B", Map.of(key(7, 0), new UtxoLookup.Present(val(700))), 3);

      assertEquals(2, m.minCommonSettledSlot(), "A and B diverge at slot 3");
      assertEquals(2, m.settleTo(10), "a settle past the divergence clamps to the anchor");

      assertTrue(m.handle("A").get(txId(6), 0).isPresent(), "A keeps its divergent layer");
      assertTrue(m.handle("B").get(txId(7), 0).isPresent(), "B keeps its divergent layer");
      assertTrue(m.handle("A").get(txId(7), 0).isEmpty(), "B's layer is not on A");
      assertTrue(m.handle("B").get(txId(6), 0).isEmpty(), "A's layer is not on B");
      assertArrayEquals(val(300), s.get(txId(3), 0).orElseThrow(), "the prefix settled");
    }
  }
}
