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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilMmr} against upstream's golden Merkle Mountain Range root ({@code
 * mithril-merkle-tree}'s {@code golden_merkle_root}). Five string leaves exercise the MMR
 * peak-bagging (5 = a 4-leaf mountain + a 1-leaf peak) and the Blake2s-256 combine — the
 * non-power-of-two case where an MMR and a balanced binary tree diverge.
 */
final class MithrilMmrTest {

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  @Test
  void goldenFiveLeafRoot() {
    List<byte[]> leaves = new ArrayList<>();
    for (String s : List.of("golden-1", "golden-2", "golden-3", "golden-4", "golden-5")) {
      leaves.add(s.getBytes(StandardCharsets.UTF_8));
    }
    assertEquals(
        "3bbced153528697ecde7345a22e50115306478353619411523e804f2323fd921",
        hex(MithrilMmr.computeRoot(leaves)));
  }

  @Test
  void singleLeafRootIsTheLeafItself() {
    // An MMR of one leaf has the leaf as its root (no combine).
    byte[] leaf = "solo".getBytes(StandardCharsets.UTF_8);
    assertEquals(hex(leaf), hex(MithrilMmr.computeRoot(List.of(leaf))));
  }
}
