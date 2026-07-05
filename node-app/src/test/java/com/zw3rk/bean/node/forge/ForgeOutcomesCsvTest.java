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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** TDD for {@link ForgeOutcomesCsv#lossKindByHash} — reading the loss split from forge-outcomes. */
final class ForgeOutcomesCsvTest {

  private static final String H1 =
      "aaaa000000000000000000000000000000000000000000000000000000000001";
  private static final String H2 =
      "bbbb000000000000000000000000000000000000000000000000000000000002";
  private static final String H3 =
      "cccc000000000000000000000000000000000000000000000000000000000003";

  @Test
  void mapsHashToLossKindByColumnName() {
    Map<String, String> m =
        ForgeOutcomesCsv.lossKindByHash(
            List.of(
                "block,hash,outcome,slot_gap,loss_kind",
                "5000," + H1 + ",landed,0,landed",
                "5001," + H2 + ",slot_battle,0,vrf",
                "5002," + H3 + ",height_battle,8,propagation"));
    assertEquals("vrf", m.get(H2));
    assertEquals("propagation", m.get(H3));
    assertEquals("landed", m.get(H1));
  }

  @Test
  void skipsRowsWithNoLossKindAndNormalizesHash() {
    Map<String, String> m =
        ForgeOutcomesCsv.lossKindByHash(
            List.of(
                "block,hash,outcome,slot_gap,loss_kind",
                "5001,0x" + H2.toUpperCase(java.util.Locale.ROOT) + ",slot_battle,0,vrf",
                "5003," + H1 + ",unknown,,")); // blank loss_kind → not mapped
    assertEquals("vrf", m.get(H2), "0x-prefixed uppercase hash normalizes to bare lowercase key");
    assertFalse(m.containsKey(H1), "a row with no loss_kind is not mapped");
  }

  @Test
  void absentColumnOrEmptyInputYieldsEmptyMap() {
    assertTrue(ForgeOutcomesCsv.lossKindByHash(List.of()).isEmpty());
    // Missing the loss_kind column entirely (a legacy pre-loss_kind outcomes CSV).
    assertTrue(
        ForgeOutcomesCsv.lossKindByHash(List.of("block,hash,outcome", "5000," + H1 + ",landed"))
            .isEmpty());
  }
}
