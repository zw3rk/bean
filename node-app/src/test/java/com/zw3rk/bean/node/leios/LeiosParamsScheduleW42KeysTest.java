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

import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import java.util.HexFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Leios schedule re-reads an enacted update with the same key set as σ. Key 49 is not a Leios
 * field, so a widened read leaves the schedule's parameters as they were.
 */
final class LeiosParamsScheduleW42KeysTest {

  private static final LeiosGenesisParams FILE =
      new LeiosGenesisParams(
          1_000, 4_000, 40_000, 900, Ratio.of(3, 4), 100_000, 1_000_000, 1, 1, 4_000_000);

  private static final byte[] KEY_49 = HexFormat.of().parseHex("a1183100");

  @BeforeEach
  @AfterEach
  void narrow() {
    PParamUpdateGrammar.useWiderUpdateKeys(false);
  }

  @Test
  void key49IsRefusedUntilTheWiderSetIsSelected() {
    assertThrows(TxPartGrammar.Refused.class, () -> LeiosParamsSchedule.applyUpdate(FILE, KEY_49));
    PParamUpdateGrammar.useWiderUpdateKeys(true);
    assertEquals(FILE, LeiosParamsSchedule.applyUpdate(FILE, KEY_49));
  }
}
