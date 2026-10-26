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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.IndefHex.h28;
import static com.zw3rk.bean.ledger.conway.IndefHex.h32;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * T106 (S4-R7-C3) — a tx body map carrying key {@code 2^32 + 19} (or {@code 2^32 + 20}) must not
 * alias to voting procedures (key 19) or proposal procedures (key 20) on the old {@code (int) key}
 * narrowing. The range-checked key reader fails the wide key closed instead, while the narrow twin
 * still decodes.
 */
final class Regression_r7_governance_key_bounds {

  private static final String ID = "82 " + h32("aa") + " 00"; // gov_action_id

  private static final String VOTER = "82 01 " + h28("11"); // DRep voter, definite

  private static final String PROCEDURE = "82 01 f6"; // voting procedure (yes, no anchor)

  private static String votesValue() {
    return "a1 " + VOTER + " a1 " + ID + " " + PROCEDURE;
  }

  private static byte[] bodyWithKey(String keyHex, String valueHex) {
    return IndefHex.hex(IndefHex.body(1, "80", "80", keyHex + " " + valueHex));
  }

  @Test
  void a2Pow32Plus19KeyDoesNotAliasToVotingProcedures() {
    Governance.TxGovernance narrow = Governance.fromTxBody(bodyWithKey("13", votesValue()));
    assertEquals(1, narrow.votes().size(), "key 19 still decodes its voting procedures");

    // T106's range-checked key reader fails closed on the wide key instead of aliasing it.
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> Governance.fromTxBody(bodyWithKey("1b0000000100000013", votesValue())),
            "key 2^32 + 19 must fail closed, never decode as key 19");
    assertTrue(
        refused.getMessage().contains("unsigned map key exceeds supported integer range"),
        "the refusal names the range bound: " + refused.getMessage());
  }

  @Test
  void fromTxBodyWithRawAgreesOnTheWideKey() {
    Governance.TxGovernanceWithRaw narrow =
        Governance.fromTxBodyWithRaw(bodyWithKey("13", votesValue()));
    assertEquals(1, narrow.gov().votes().size(), "key 19 still decodes its voting procedures");

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> Governance.fromTxBodyWithRaw(bodyWithKey("1b0000000100000013", votesValue())),
            "key 2^32 + 19 must fail closed, never decode as key 19");
    assertTrue(
        refused.getMessage().contains("unsigned map key exceeds supported integer range"),
        "the refusal names the range bound: " + refused.getMessage());
  }
}
