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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-41 — phase-2 script costing must follow the ENACTED protocol version.
 *
 * <p>It used a compiled-in PV11 constant. Costing depends on it — at PV10 a V3 script is costed under
 * cost-model variant C, at PV11 under E — so a wrong value mis-costs scripts and false-rejects
 * budget-marginal ones at admission.
 *
 * <p>The correct source is the SERVED pparams array (index 12), which {@code Enact.applyHardFork}
 * maintains through enactment. Deliberately NOT the block header's {@code protocolMajor}: that is the
 * SIGNALLED version, stamped by producers to vote a fork in while the network still runs the lower
 * rules — bean's own CONS-10 note records that trusting it already produced a false positive on
 * Preview signalling PV12 over enacted PV11. This pins that the enacted value is readable and that a
 * hard-fork enactment moves it.
 */
final class Regression_ar41_enacted_protocol_major {

  /** The served pparams array as bean seeds it, forced to a known protocol version. */
  private static byte[] servedAt(long major, long minor) {
    return Enact.applyHardFork(
        com.zw3rk.bean.ledger.conway.ConwayProtocolParams.pparams(),
        new ProtocolVersion(major, minor));
  }

  @Test
  void theEnactedVersionIsReadableFromTheServedParameters() {
    byte[] served = servedAt(10, 0);
    assertEquals(
        10L,
        Enact.protocolVersionOf(served).major(),
        "the enacted major must come from the served pparams, not a constant");
    assertEquals(
        10L, PParamsScalars.decode(served).protocolMajor(), "and the scalar decode agrees");
  }

  @Test
  void aHardForkEnactmentMovesIt() {
    byte[] atTen = servedAt(10, 0);
    byte[] atEleven = Enact.applyHardFork(atTen, new ProtocolVersion(11, 0));

    assertEquals(
        11L,
        Enact.protocolVersionOf(atEleven).major(),
        "enacting a hard fork must move the version the validator costs against");
    assertNotEquals(
        Enact.protocolVersionOf(atTen).major(),
        Enact.protocolVersionOf(atEleven).major(),
        "fixture must actually change the version, or it proves nothing");
  }

  @Test
  void theCompiledDefaultIsNotSilentlyTheOnlyAnswer() {
    // The point of the finding: PV10 and the compiled-in default are DIFFERENT, so a chain at PV10
    // costed under the constant is costed wrongly.
    assertNotEquals(
        10, Phase2Validator.DEFAULT_PROTOCOL_MAJOR, "the constant is not PV10, hence the divergence");
  }
}
