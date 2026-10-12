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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWithInput;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.list1;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBounded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.bodyPair;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.uint;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * A transaction input index is a {@code Word16} ({@code newtype TxIx = TxIx Word16}, {@code
 * BaseTypes.hs:925-928}; {@code TxIn.hs:126-131}) at every decoder version at the pin, since
 * cardano-ledger {@code f25728ecfd}. The collateral (key 13) and reference (key 18) inputs share
 * the reader. Hand-built; mirrors {@code
 * conway:transaction_input/invalid-zap-1/00078-3ecced88511071cc}.
 */
final class InputIndexBoundTest {

  private static final String W = "conway:transaction_input/invalid-zap-1/00078-3ecced88511071cc";

  private static byte[] input(long index) {
    return cat(hex("82"), h(32), uint(index));
  }

  @Test
  void anInputIndexAbove65535IsRefused() {
    assertBounded(
        bodyPair("input index 65536", W, bodyWithInput(input(65535)), bodyWithInput(input(65536))));
    assertBounded(
        bodyPair("input index 2^32", W, bodyWithInput(input(0)), bodyWithInput(input(1L << 32))));
  }

  @Test
  void theCollateralAndReferenceInputsShareTheBound() {
    assertBounded(
        bodyPair(
            "collateral input index 65536",
            W,
            bodyWith(13, list1(input(65535))),
            bodyWith(13, list1(input(65536)))));
    assertBounded(
        bodyPair(
            "reference input index 65536",
            W,
            bodyWith(18, list1(input(65535))),
            bodyWith(18, list1(input(65536)))));
  }

  @Test
  void beforeConwayTheSameBoundHolds() {
    assertDoesNotThrow(() -> ConwayTx.decodeBody(bodyWithInput(input(65535)), true));
    assertThrows(
        TxFieldRefused.class, () -> ConwayTx.decodeBody(bodyWithInput(input(65536)), true));
  }
}
