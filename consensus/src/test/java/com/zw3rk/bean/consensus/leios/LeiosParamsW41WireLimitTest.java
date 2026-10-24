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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 step 8): under rc-2026w41 a {@code maxEndorserBlockReferencesSize} above the LeiosFetch
 * wire ceiling of 600,000 bytes is refused where the parameter is learned.
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c} (rc-2026w41): {@code guardLeiosWireLimit}
 * ({@code
 * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:876-899})
 * fails hard when {@code maxEndorserBlockReferencesSize > maxLeiosEbBytesSize}, and {@code
 * maxLeiosEbBytesSize = 600 * 1000} ({@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestFetch.hs:217-218}); equality is
 * accepted ({@code paramLimit <= wireLimit}). The cardano-ledger trees the remediation pins hold
 * the parameter without a bound ({@code a8202cd7f3} {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:221, 350}, {@code Word32}) or do not
 * have it ({@code cardano-ledger-conway-1.22.1.0}). The w36 generation keeps today's behaviour.
 */
final class LeiosParamsW41WireLimitTest {

  private static final long ONE_SECOND_MS = 1_000;

  private static LeiosParams params(LeiosPrototype generation, long maxReferencesSize) {
    return LeiosParams.fromDijkstraGenesis(
        generation,
        /* announcementPeriodMs= */ 1000,
        /* votePeriodMs= */ 4000,
        /* diffusionPeriodMs= */ 40_000,
        /* committeeSize= */ 500,
        /* quorumNum= */ 3,
        /* quorumDen= */ 4,
        maxReferencesSize,
        /* maxEndorserBlockTxsSize= */ 12_000_000,
        /* sizeRb= */ 90_112,
        ONE_SECOND_MS);
  }

  @Test
  @DisplayName("(-) W41: maxEndorserBlockReferencesSize 600,001 is refused (guardLeiosWireLimit)")
  void w41RefusesAParameterAboveTheWireCeiling() {
    IllegalArgumentException refused =
        assertThrows(IllegalArgumentException.class, () -> params(LeiosPrototype.W42, 600_001));
    assertTrue(refused.getMessage().contains("600001"), refused.getMessage());
    assertTrue(refused.getMessage().contains("600000"), refused.getMessage());
  }

  @Test
  @DisplayName("(+) W41: maxEndorserBlockReferencesSize 600,000 is accepted")
  void w41AcceptsTheWireCeilingItself() {
    assertEquals(600_000, params(LeiosPrototype.W42, 600_000).sizeEb());
    assertEquals(100_000, params(LeiosPrototype.W42, 100_000).sizeEb());
  }

  @Test
  @DisplayName("(=) Below W42: 600,001 is read as before")
  void earlierGenerationsAreUnchanged() {
    assertEquals(600_001, params(LeiosPrototype.NONE, 600_001).sizeEb());
    assertEquals(600_001, params(LeiosPrototype.NONE, 600_001).sizeEb());
    assertEquals(
        params(LeiosPrototype.NONE, 600_001),
        LeiosParams.fromDijkstraGenesis(
            1000, 4000, 40_000, 500, 3, 4, 600_001, 12_000_000, 90_112, ONE_SECOND_MS));
  }
}
