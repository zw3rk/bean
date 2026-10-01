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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS76 (WS74 finding F4, owner decision 2026-10-01): the Leios EB check (Gate B) judges every
 * closure transaction through {@link DijkstraLedgerValidator}, whose per-level Conway delegate was
 * never told a protocol major and so ran at the compiled-in 11. The Dijkstra era is exactly
 * protocol 12 (cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:136-140}: {@code
 * ProtVerLow DijkstraEra = 12}, {@code ProtVerHigh DijkstraEra = 12}). No rule on that path gives a
 * different verdict at 11 and 12 today (WS74 report, F4), so this pins the value rather than a
 * verdict: a future rule gated on 12 must not silently judge Dijkstra closures as Conway.
 */
final class Regression_ws76_gate_b_judges_under_twelve {

  private static DijkstraLedgerValidator gateB(ProtocolParams pparams) {
    return new DijkstraLedgerValidator(input -> Optional.empty(), pparams, 0);
  }

  /** (−) Every generation's Conway delegate judges under the Dijkstra era's major, 12. */
  @Test
  void theConwayDelegateJudgesUnderTwelve() {
    for (LeiosPrototype prototype : LeiosPrototype.values()) {
      assertEquals(12, gateB(new ProtocolParams(44, 155_381)).delegateProtocolMajor(prototype));
    }
  }

  /** (−) Also without protocol parameters (the parameter-free constructor). */
  @Test
  void withoutParametersTheDelegateStillJudgesUnderTwelve() {
    assertEquals(12, gateB(null).delegateProtocolMajor(LeiosPrototype.W36));
  }
}
