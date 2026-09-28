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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The 7-argument {@link Mempool.ForgeValidationState} constructor is the one node-app forge tests
 * already call. Dropping it does not fail a ledger-conway test; it fails
 * {@code :node-app:compileTestJava}.
 */
class Regression_ws11_forge_state_seven_arg {

  @Test
  void sevenArgumentStateSkipsTreasuryAndDrepAndKeepsTheValidatorDefaultMajor() {
    Mempool.ForgeValidationState state =
        new Mempool.ForgeValidationState(
            Map.of(), new ProtocolParams(0, 0), null, false, null, false, -1);

    assertNull(state.treasury());
    assertNull(state.drepDelegations());
    assertEquals(Phase2Validator.DEFAULT_PROTOCOL_MAJOR, state.protocolMajor());
    assertEquals(-1, state.networkId());
  }
}
