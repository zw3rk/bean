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

import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CoinUtxoMap.forEach reconstructs each live (txId#index -> coin) entry — the UTxO dump path (rules
 * 4/8).
 */
final class CoinUtxoMapForEachTest {

  private static byte[] filled(int v) {
    byte[] x = new byte[32];
    Arrays.fill(x, (byte) v);
    return x;
  }

  private static String key(byte[] txId, long index) {
    return HexFormat.of().formatHex(txId) + "#" + index;
  }

  @Test
  void reconstructsEveryLiveEntry() {
    CoinUtxoMap m = new CoinUtxoMap(64);
    byte[] a = filled(0xAA);
    byte[] b = filled(0xBB);
    m.put(a, 0, 1_000);
    m.put(a, 1, 2_000);
    m.put(b, 7, 3_000);

    Map<String, Long> seen = new HashMap<>();
    m.forEach((txId, index, coin) -> seen.put(key(txId, index), coin));

    assertEquals(3, seen.size());
    assertEquals(1_000L, seen.get(key(a, 0)), "txid round-trips + coin preserved");
    assertEquals(2_000L, seen.get(key(a, 1)));
    assertEquals(3_000L, seen.get(key(b, 7)));
  }

  @Test
  void skipsRemovedEntries() {
    CoinUtxoMap m = new CoinUtxoMap(64);
    byte[] a = filled(0xAA);
    m.put(a, 0, 1_000);
    m.put(a, 1, 2_000);
    m.remove(a, 0);

    Map<String, Long> seen = new HashMap<>();
    m.forEach((txId, index, coin) -> seen.put(key(txId, index), coin));
    assertEquals(Map.of(key(a, 1), 2_000L), seen, "spent output is gone");
  }
}
