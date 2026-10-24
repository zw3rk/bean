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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.FEE;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.utxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.validator;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import org.junit.jupiter.api.Test;

/**
 * LF4, rc-2026w41 step 7b: a hierarchy's value conservation binds only on the phase-2-valid arm.
 *
 * <p>The rule, cardano-ledger {@code 505fa722}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs:369-387}: both {@code
 * ValueNotConservedUTxO} and {@code ValueNotConservedInLegacyMode} sit inside {@code when (tx ^.
 * isPhase2ValidTxL == Phase2Valid)}. At the Leios testnet's {@code d93c6546} ({@code :360-378}),
 * the pin {@code a8202cd7f3} ({@code :402-423}) and the relays' {@code
 * cardano-ledger-conway-1.22.1.0} ({@code :280-285}, Babbage's UTXO validation) they bind on both
 * arms, so W36 keeps refusing.
 */
final class Regression_lf4_w41_conservation_only_when_phase2_valid {

  /** A hierarchy whose parent pays out one lovelace more than it spends. */
  private static byte[] unbalanced() {
    return signed(
        body(
            inputs(PARENT_IN),
            outputs(PARENT_COIN - FEE + 1),
            fee(FEE),
            subTransactions(signed(subBody()))));
  }

  /** (−) W41: a chain-invalid hierarchy is not held to conservation. */
  @Test
  void w41DoesNotJudgeConservationOfAChainInvalidHierarchy() {
    assertDoesNotThrow(
        () ->
            validator(utxo())
                .validate(
                    DijkstraTx.decodeTransaction(unbalanced(), LeiosPrototype.W42), -1L, false));
  }

  /** (+) W41: a chain-valid hierarchy still is. */
  @Test
  void w41StillRefusesAChainValidHierarchyThatDoesNotConserve() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(utxo())
                    .validate(
                        DijkstraTx.decodeTransaction(unbalanced(), LeiosPrototype.W42), -1L, true));
    assertTrue(refused.getMessage().contains("not conserved"), refused.getMessage());
  }

  /** (+) Below W42 conservation binds on both arms, as W36 did. */
  @Test
  void belowW42StillRefusesAChainInvalidHierarchyThatDoesNotConserve() {
    for (boolean phase2Valid : new boolean[] {true, false}) {
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  validator(utxo())
                      .validate(
                          DijkstraTx.decodeTransaction(unbalanced(), LeiosPrototype.NONE),
                          -1L,
                          phase2Valid));
      assertTrue(refused.getMessage().contains("not conserved"), refused.getMessage());
    }
  }
}
