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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression (review finding <b>D-ENV</b>): the structural envelope reader decided whether a
 * standalone transaction carries {@code is_valid} from the array COUNT ({@code n < 4 ||
 * readBool()}). An indefinite array reports {@code n = -1}, so {@code 9F body wits F4 aux FF} — a
 * phase-2-INVALID transaction — was reported valid, and the EB fold would apply its inputs and
 * outputs instead of its collateral.
 *
 * <p>Upstream decides by the next TOKEN, not the count: {@code AlonzoTx} and {@code DijkstraTx}
 * both decode {@code decodeRecordNamed … fst} with {@code peekTokenType >>= \case TypeBool -> …; _
 * -> pure (False, …)} and then check the count (4 with the flag, 3 without) or the break
 * (cardano-ledger {@code a8202cd7f3}, {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:
 * 536-553}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:144-161}). The reader now
 * does the same, so the definite forms read exactly as before.
 */
final class Regression_d_env_indefinite_envelope_is_valid {

  private static final String BODY = "a10080"; // {0: []} — never decoded here
  private static final String WITS = "a0";

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
  }

  @Test
  void anIndefiniteEnvelopeCarryingFalseIsInvalid() {
    assertFalse(
        StandaloneTxEnvelope.isValid(hex("9f" + BODY + WITS + "f4" + "f6" + "ff")),
        "9F body wits F4 aux FF declares is_valid = false");
  }

  @Test
  void anIndefiniteEnvelopeCarryingTrueOrNoFlagIsValid() {
    assertTrue(StandaloneTxEnvelope.isValid(hex("9f" + BODY + WITS + "f5" + "f6" + "ff")));
    assertTrue(StandaloneTxEnvelope.isValid(hex("9f" + BODY + WITS + "f6" + "ff")));
  }

  @Test
  void theDefiniteFormsReadExactlyAsBefore() {
    assertFalse(StandaloneTxEnvelope.isValid(hex("84" + BODY + WITS + "f4" + "f6")));
    assertTrue(StandaloneTxEnvelope.isValid(hex("84" + BODY + WITS + "f5" + "f6")));
    assertTrue(StandaloneTxEnvelope.isValid(hex("83" + BODY + WITS + "f6")));
    assertTrue(StandaloneTxEnvelope.isValid(hex(BODY)), "a bare body map is always valid");
  }
}
