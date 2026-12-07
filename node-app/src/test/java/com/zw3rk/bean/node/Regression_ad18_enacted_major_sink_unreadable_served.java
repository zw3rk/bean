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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * AD18: {@link GovernanceBoot#enactedMajorSink} decodes the candidate version guarded ("keep the
 * previous major rather than guess") and, since this fix, the served array too: "an unreadable
 * version changes nothing" must hold for a present-but-undecodable served blob, which used to throw
 * out of the boundary and rollback sink.
 */
final class Regression_ad18_enacted_major_sink_unreadable_served {

  private static final ProtocolVersion NEW = new ProtocolVersion(11, 0);

  private static Mempool mempool() {
    return new Mempool(new HashMap<>(), new ProtocolParams(0, 0), 0, 1 << 20);
  }

  /** (-) A garbage served array leaves the mempool major updated and does not throw. */
  @Test
  void anUndecodableServedArrayDoesNotThrowAndKeepsTheOtherMajorsUpdated() {
    Mempool mempool = mempool();
    AtomicReference<byte[]> served = new AtomicReference<>();
    var sink =
        GovernanceBoot.enactedMajorSinkInEpoch(
            null, mempool, () -> new byte[] {(byte) 0xFF, 0x01}, (e, pp) -> served.set(pp));
    byte[] enacted = Enact.applyHardFork(ConwayProtocolParams.pparams(), NEW);
    assertDoesNotThrow(() -> sink.accept(40L, enacted));
    assertEquals(11, mempool.protocolMajor(), "the mempool major follows the enacted version");
    assertNull(served.get(), "nothing is served over an array that cannot be read");
  }

  /** (+, regression) A healthy served array is still advanced to the enacted version. */
  @Test
  void aReadableServedArrayIsStillAdvanced() {
    Mempool mempool = mempool();
    AtomicReference<byte[]> served = new AtomicReference<>();
    byte[] current = ConwayProtocolParams.pparams();
    var sink =
        GovernanceBoot.enactedMajorSinkInEpoch(
            null, mempool, () -> current, (e, pp) -> served.set(pp));
    sink.accept(40L, Enact.applyHardFork(current, NEW));
    assertTrue(served.get() != null);
    assertEquals(NEW, Enact.protocolVersionOf(served.get()));
    // already at that version: nothing more to serve
    served.set(null);
    GovernanceBoot.enactedMajorSinkInEpoch(
            null, mempool, () -> Enact.applyHardFork(current, NEW), (e, pp) -> served.set(pp))
        .accept(41L, Enact.applyHardFork(current, NEW));
    assertNull(served.get());
  }

  /** (-) A null served supplier or no serve sink changes nothing and does not throw. */
  @Test
  void noServedSourceIsANoOp() {
    var sink = GovernanceBoot.enactedMajorSinkInEpoch(null, mempool(), null, null);
    assertDoesNotThrow(() -> sink.accept(40L, Enact.applyHardFork(ConwayProtocolParams.pparams(), NEW)));
  }
}
