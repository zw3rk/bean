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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.era.Era;
import org.junit.jupiter.api.Test;

/**
 * The consensus-protocol an era runs under (the genesis-sync research digest §3): Byron =
 * Permissive BFT, Shelley→Alonzo = TPraos, Babbage onward = Praos. This mapping is the dispatch
 * seam for the header validators (M8.2): bean implements Praos today; TPraos and OBFT are deferred.
 */
final class ConsensusProtocolTest {

  @Test
  void byronIsObft() {
    assertEquals(ConsensusProtocol.BYRON_OBFT, ConsensusProtocol.forEra(Era.BYRON));
  }

  @Test
  void shelleyThroughAlonzoAreTPraos() {
    assertEquals(ConsensusProtocol.TPRAOS, ConsensusProtocol.forEra(Era.SHELLEY));
    assertEquals(ConsensusProtocol.TPRAOS, ConsensusProtocol.forEra(Era.ALLEGRA));
    assertEquals(ConsensusProtocol.TPRAOS, ConsensusProtocol.forEra(Era.MARY));
    assertEquals(ConsensusProtocol.TPRAOS, ConsensusProtocol.forEra(Era.ALONZO));
  }

  @Test
  void babbageOnwardArePraos() {
    assertEquals(ConsensusProtocol.PRAOS, ConsensusProtocol.forEra(Era.BABBAGE));
    assertEquals(ConsensusProtocol.PRAOS, ConsensusProtocol.forEra(Era.CONWAY));
    assertEquals(ConsensusProtocol.PRAOS, ConsensusProtocol.forEra(Era.DIJKSTRA));
  }

  @Test
  void theTpraosToPraosBoundaryIsTheAlonzoBabbageFork() {
    // Vasil (Alonzo→Babbage) is where TPraos becomes Praos — the consensus discontinuity.
    assertEquals(ConsensusProtocol.TPRAOS, ConsensusProtocol.forEra(Era.ALONZO));
    assertEquals(ConsensusProtocol.PRAOS, ConsensusProtocol.forEra(Era.BABBAGE));
  }

  @Test
  void onlyPraosIsImplementedToday() {
    assertTrue(ConsensusProtocol.PRAOS.implemented(), "bean's HeaderValidator is Praos");
    assertFalse(ConsensusProtocol.TPRAOS.implemented(), "TPraos validator deferred (M8.2)");
    assertFalse(ConsensusProtocol.BYRON_OBFT.implemented(), "OBFT validator deferred (M8.2)");
  }

  @Test
  void everyEraMapsToAProtocol() {
    for (Era era : Era.values()) {
      assertNotNull(ConsensusProtocol.forEra(era), era.displayName());
    }
  }
}
