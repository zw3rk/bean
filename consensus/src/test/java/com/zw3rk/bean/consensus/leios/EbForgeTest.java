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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Tests for {@link EbForge}: byte-budgeted EB packing + the RB-header announcement. */
final class EbForgeTest {

  private static byte[] h(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    return b;
  }

  private static List<EndorserBlock.TxRef> candidates() {
    return List.of(
        new EndorserBlock.TxRef(h(1), 100),
        new EndorserBlock.TxRef(h(2), 200),
        new EndorserBlock.TxRef(h(3), 300),
        new EndorserBlock.TxRef(h(4), 400));
  }

  @Test
  void packsWithinBudgetInOrderAndAnnounces() {
    EbForge.ForgeResult r = EbForge.forge(candidates(), 600, true);
    // 100 + 200 + 300 = 600 fits; the next (400) would exceed.
    assertEquals(3, r.eb().referenceCount());
    assertEquals(600, r.eb().totalTxBytes());
    assertTrue(r.rbFields().announcesEb());
    assertTrue(r.rbFields().certifiedEb());
    assertArrayEquals(r.eb().id(), r.rbFields().announcedEb().orElseThrow());
    assertEquals(r.eb().encode().length, r.rbFields().announcedEbSize());
  }

  @Test
  void fullBudgetPacksEveryCandidate() {
    EbForge.ForgeResult r = EbForge.forge(candidates(), 10_000_000L, false);
    assertEquals(4, r.eb().referenceCount());
    assertEquals(1000, r.eb().totalTxBytes());
    assertTrue(r.rbFields().announcesEb());
    assertEquals(false, r.rbFields().certifiedEb());
  }

  @Test
  void zeroBudgetYieldsAnEmptyEb() {
    EbForge.ForgeResult r = EbForge.forge(candidates(), 0, false);
    assertEquals(0, r.eb().referenceCount());
    assertEquals(0, r.eb().totalTxBytes());
  }
}
