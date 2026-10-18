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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-A12: a Dijkstra level's script well-formedness is judged under the plutus release of the
 * TRANSACTION's generation, the one {@code DijkstraPhase2} evaluates with ({@code
 * top.prototype()}), not under the process-wide {@link LeiosPrototype#active()}. Before, a W36-era
 * body replayed in a process armed for W41 was decoded against plutus 1.71's tables at PV 12 and
 * evaluated against 1.68's. Like {@code Regression_ws76_gate_b_judges_under_twelve}, this pins the
 * value rather than a verdict: no script's well-formedness differs between the two releases today
 * (the vendored builtin table stops at PV 11, and a Plutus Core version a release lacks is a
 * phase-2 case, not a malformed one), so a future table row must not silently split the two.
 */
final class Regression_ndc2_a12_wellformedness_reads_the_transactions_generation {

  private static DijkstraLedgerValidator gateB() {
    return new DijkstraLedgerValidator(
        input -> Optional.empty(), new ProtocolParams(44, 155_381), 0);
  }

  /** (-) Every generation's delegate judges well-formedness under that generation. */
  @Test
  void eachDelegateJudgesUnderItsTransactionsGeneration() {
    for (LeiosPrototype prototype : LeiosPrototype.values()) {
      assertEquals(prototype, gateB().delegateWellFormedGeneration(prototype), prototype.name());
    }
  }

  /** (-) The pin bites: at least one generation differs from the process-wide one. */
  @Test
  void theGenerationIsNotTheProcessWideOneForTheOthers() {
    LeiosPrototype active = LeiosPrototype.active();
    for (LeiosPrototype prototype : LeiosPrototype.values()) {
      if (prototype != active) {
        assertNotEquals(active, gateB().delegateWellFormedGeneration(prototype));
      }
    }
  }

  /** (+) A validator nobody armed (Conway, admission) still reads the process-wide generation. */
  @Test
  void anUnarmedValidatorReadsTheProcessWideGeneration() {
    LedgerValidator conway = new LedgerValidator(Map.of(), new ProtocolParams(44, 155_381), 0);
    assertEquals(LeiosPrototype.active(), conway.wellFormedGeneration());
    conway.setWellFormedGeneration(LeiosPrototype.W36);
    assertEquals(LeiosPrototype.W36, conway.wellFormedGeneration());
    conway.setWellFormedGeneration(null);
    assertEquals(LeiosPrototype.active(), conway.wellFormedGeneration());
  }
}
