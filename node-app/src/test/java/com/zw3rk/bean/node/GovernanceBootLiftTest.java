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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.genesis.GenesisParamInputs;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WB-11: the Conway-translation version lift with the scheduled-birth exception. A scheduled
 * (configuration-triggered) boot keeps its genesis version across the epoch-0 transitions — the
 * 31-entry Conway array built from the WB-11 fixtures states 8.0 and must NOT lift — while the
 * legacy rule still lifts a sub-9 version to 9.0.
 */
final class GovernanceBootLiftTest {

  private static byte[] conwayArray8() throws Exception {
    String dir = "/genesis/wb11-major8/";
    ShelleyGenesis shelley =
        ShelleyGenesis.parse(
            new String(
                GovernanceBootLiftTest.class
                    .getResourceAsStream(dir + "genesis.shelley.json")
                    .readAllBytes(),
                StandardCharsets.UTF_8));
    GenesisPParams.Inputs in =
        GenesisParamInputs.parseConway(
            shelley,
            new String(
                GovernanceBootLiftTest.class
                    .getResourceAsStream(dir + "genesis.alonzo.json")
                    .readAllBytes(),
                StandardCharsets.UTF_8),
            new String(
                GovernanceBootLiftTest.class
                    .getResourceAsStream(dir + "genesis.conway.json")
                    .readAllBytes(),
                StandardCharsets.UTF_8));
    return GenesisPParams.toArray(GenesisPParams.buildConway(in));
  }

  @Test
  void scheduledBirthKeepsGenesisVersion() throws Exception {
    byte[] array = conwayArray8();
    assertEquals(8, Enact.protocolVersionOf(array).major());
    assertEquals(
        8,
        Enact.protocolVersionOf(
                GovernanceBoot.maybeLiftTranslation(array, Optional.of(Era.CONWAY)))
            .major());
  }

  @Test
  void legacyLiftStillRaisesSubNineToNine() throws Exception {
    byte[] array = conwayArray8();
    assertEquals(
        9,
        Enact.protocolVersionOf(GovernanceBoot.maybeLiftTranslation(array, Optional.empty()))
            .major());
  }
}
