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

import com.zw3rk.bean.ledger.conway.AdmissionMode;
import com.zw3rk.bean.ledger.conway.TxObserver;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** {@link MempoolObservers#chain} runs every member in order, skipping nulls, isolating failures. */
final class MempoolObserversTest {

  private static TxObserver.Observation observation() {
    return new TxObserver.Observation(
        new byte[] {0x01},
        Optional.of(new byte[] {0x02}),
        TxObserver.Verdict.ACCEPTED,
        AdmissionMode.STRICT,
        "",
        Optional.empty());
  }

  @Test
  void chainRunsMembersInOrder() {
    List<String> calls = new ArrayList<>();
    TxObserver chained =
        MempoolObservers.chain(obs -> calls.add("first"), obs -> calls.add("second"));
    chained.observed(observation());
    assertEquals(List.of("first", "second"), calls);
  }

  @Test
  void chainSkipsNullsAndEmptyChainIsNoOp() {
    List<String> calls = new ArrayList<>();
    MempoolObservers.chain(null, obs -> calls.add("only"), null).observed(observation());
    assertEquals(List.of("only"), calls);
    // No members, no observation fields touched, no throw.
    MempoolObservers.chain().observed(observation());
    MempoolObservers.chain(java.util.Collections.singletonList(null)).observed(observation());
  }

  @Test
  void chainIsolatesFailures() {
    List<String> calls = new ArrayList<>();
    TxObserver chained =
        MempoolObservers.chain(
            obs -> {
              throw new IllegalStateException("boom");
            },
            obs -> calls.add("second"));
    chained.observed(observation());
    assertEquals(List.of("second"), calls, "a throwing member must not stop the rest");
  }
}
