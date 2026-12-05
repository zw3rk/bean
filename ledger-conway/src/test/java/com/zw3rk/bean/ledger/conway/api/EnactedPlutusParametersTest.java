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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.EnactedPlutusParameters;
import com.zw3rk.bean.ledger.conway.EnactedPlutusParameters.EraShape;
import com.zw3rk.bean.ledger.conway.HardForkPParams;
import com.zw3rk.bean.ledger.conway.Enact;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class EnactedPlutusParametersTest {

  private static final Path GENESIS = Path.of("src/test/resources/genesis-real");

  private static byte[] alonzoArray() throws Exception {
    String shelley = Files.readString(GENESIS.resolve("preview-shelley-genesis.json"));
    String alonzo = Files.readString(GENESIS.resolve("preview-alonzo-genesis.json"));
    byte[] mary =
        HardForkPParams.allegraToMary(
            HardForkPParams.shelleyToAllegra(
                LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(shelley)));
    return HardForkPParams.maryToAlonzo(
        mary, LedgerAccountingGenesisSeed.alonzoGenesisParams(alonzo));
  }

  @Test
  void previewGenesisCostsSurviveTranslationAndProjection() throws Exception {
    byte[] alonzo = alonzoArray();
    EnactedPlutusParameters fromAlonzo =
        EnactedPlutusParameters.fromPParamsArray(alonzo, EraShape.ALONZO);
    long[] genesisVector = fromAlonzo.costModels().forLanguage(CostModels.PLUTUS_V1).orElseThrow();
    assertEquals(166, genesisVector.length);
    assertArrayEquals(new long[] {197209, 0, 1}, java.util.Arrays.copyOf(genesisVector, 3));
    assertEquals(6, fromAlonzo.protocolMajor());

    byte[] babbage = HardForkPParams.alonzoToBabbage(alonzo);
    EnactedPlutusParameters fromBabbage =
        EnactedPlutusParameters.fromPParamsArray(babbage, EraShape.BABBAGE);
    assertEquals(fromAlonzo.protocolMajor(), fromBabbage.protocolMajor());
    assertEquals(fromAlonzo.costModels(), fromBabbage.costModels());
  }

  @Test
  void enactedAlonzoCostModelReplacementIsReadFromTheWinnerArray() throws Exception {
    byte[] alonzo = alonzoArray();
    CostModels replacement = new CostModels(Map.of(CostModels.PLUTUS_V1, new long[] {7, 11, 13}));
    byte[] enacted =
        Enact.applyPreConwayUpdateInShape(alonzo, Map.of(18, replacement.encodeCbor()))
            .pparamsArray();
    EnactedPlutusParameters projected =
        EnactedPlutusParameters.fromPParamsArray(enacted, EraShape.ALONZO);
    assertArrayEquals(
        new long[] {7, 11, 13},
        projected.costModels().forLanguage(CostModels.PLUTUS_V1).orElseThrow());

    byte[] babbage = HardForkPParams.alonzoToBabbage(alonzo);
    byte[] babbageWinner =
        Enact.applyPreConwayUpdateInShape(babbage, Map.of(18, replacement.encodeCbor()))
            .pparamsArray();
    EnactedPlutusParameters babbageProjected =
        EnactedPlutusParameters.fromPParamsArray(babbageWinner, EraShape.BABBAGE);
    assertArrayEquals(
        new long[] {7, 11, 13},
        babbageProjected.costModels().forLanguage(CostModels.PLUTUS_V1).orElseThrow());
  }

  @Test
  void wrongEraShapeFailsClosed() throws Exception {
    assertThrows(
        IllegalArgumentException.class,
        () -> EnactedPlutusParameters.fromPParamsArray(alonzoArray(), EraShape.BABBAGE));
  }
}
