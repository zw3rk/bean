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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * N36: an enacted update the node cannot convert is refused whole and leaves the schedule as it
 * was.
 *
 * <p>The rule: the ledger overlays an update on the parameters with no positivity check on keys
 * 40-44 ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:252} at {@code
 * a8202cd7f3}; {@code UnitInterval} admits 0). The chain therefore carries the next change in
 * either case; bean must not stop following later changes because it could not derive one set.
 */
final class Regression_n36_rejected_leios_update_does_not_freeze_later_changes {

  private static final LeiosGenesisParams FILE =
      new LeiosGenesisParams(
          1_000, 4_000, 40_000, 900, Ratio.of(3, 4), 100_000, 1_000_000, 1, 1, 4_000_000);

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  /** (-) A 0 ms announcement period fails, and a committee-size change one epoch on still lands. */
  @Test
  void aRejectedUpdateDoesNotBlockTheNextEnactment() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(FILE, 1_000, 90_112);
    assertThrows(IllegalArgumentException.class, () -> s.enact(5, List.of(hex("a1 1828 00"))));
    s.enact(6, List.of(hex("a1 182b 1901f4")));
    assertEquals(500, s.paramsFor(6).committeeSize());
    assertEquals(900, s.paramsFor(5).committeeSize());
  }

  /** (+) Valid updates still apply from their epoch and not before. */
  @Test
  void aValidUpdateChangesParamsFromItsEpoch() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(FILE, 1_000, 90_112);
    s.enact(6, List.of(hex("a1 182b 1901f4")));
    assertEquals(900, s.paramsFor(5).committeeSize());
    assertEquals(500, s.paramsFor(6).committeeSize());
  }
}
