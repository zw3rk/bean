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

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

final class EtaRefoldMainTest {

  @Test
  void parsesOnlyTheGenesisParametersNeededByTheSupportedFacade() {
    byte[] genesis =
        """
        {
          "epochLength": 432000,
          "securityParam": 2160,
          "activeSlotsCoeff": 0.05,
          "ignored": {"implementation": "detail"}
        }
        """
            .getBytes(StandardCharsets.UTF_8);

    EtaRefoldMain.GenesisParameters parameters = EtaRefoldMain.parseGenesis(genesis);

    assertEquals(432000, parameters.epochLength());
    assertEquals(2160, parameters.securityParameter());
    assertEquals(0.05, parameters.activeSlotCoefficient());
  }
}
