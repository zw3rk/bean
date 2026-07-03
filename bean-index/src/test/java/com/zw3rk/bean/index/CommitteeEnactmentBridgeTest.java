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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Task&nbsp;#80 (COV-R4) — the {@link CommitteeEnactmentBridge} that carries a boundary's enacted
 * committee actions from the accounting projection's sink to the committee tracker's fold of the
 * same block. Synthetic ground truth: the point→actions map behaviour is defined by construction.
 */
final class CommitteeEnactmentBridgeTest {

  private static final IndexPoint P1 = new IndexPoint(100, Fixtures.hash32(0x11));
  private static final IndexPoint P2 = new IndexPoint(200, Fixtures.hash32(0x22));

  private static GovAction noConfidence() {
    return new GovAction.NoConfidence(Optional.empty());
  }

  @Test
  void takeReturnsWhatAcceptStashedForThatPoint() {
    CommitteeEnactmentBridge bridge = new CommitteeEnactmentBridge();
    bridge.accept(P1, List.of(noConfidence()));
    assertFalse(bridge.isEmpty());

    List<GovAction> taken = bridge.take(P1);
    assertEquals(1, taken.size());
    assertInstanceOf(GovAction.NoConfidence.class, taken.get(0));
    assertTrue(bridge.isEmpty(), "take consumes the entry (so it cannot be double-applied)");
  }

  @Test
  void takeForAnUnstashedPointYieldsAnEmptyList() {
    CommitteeEnactmentBridge bridge = new CommitteeEnactmentBridge();
    bridge.accept(P1, List.of(noConfidence()));
    // A non-boundary block (never stashed) folds with no enacted actions.
    assertTrue(bridge.take(P2).isEmpty());
    // The unrelated entry is untouched.
    assertEquals(1, bridge.take(P1).size());
  }

  @Test
  void takeIsIdempotentlyEmptyAfterConsumption() {
    CommitteeEnactmentBridge bridge = new CommitteeEnactmentBridge();
    bridge.accept(P1, List.of(noConfidence()));
    assertEquals(1, bridge.take(P1).size());
    assertTrue(bridge.take(P1).isEmpty(), "a second take for the same point yields empty");
  }

  @Test
  void acceptMergesRepeatedStashesForOnePointInOrder() {
    // A single block can cross more than one epoch boundary: the sink fires once per boundary for
    // the same block point, so the bridge accumulates in order.
    CommitteeEnactmentBridge bridge = new CommitteeEnactmentBridge();
    GovAction a = new GovAction.UpdateCommittee(Optional.empty());
    GovAction b = noConfidence();
    bridge.accept(P1, List.of(a));
    bridge.accept(P1, List.of(b));

    List<GovAction> taken = bridge.take(P1);
    assertEquals(2, taken.size());
    assertInstanceOf(GovAction.UpdateCommittee.class, taken.get(0));
    assertInstanceOf(GovAction.NoConfidence.class, taken.get(1));
  }

  @Test
  void acceptAnEmptyListStillProducesAnEmptyTake() {
    CommitteeEnactmentBridge bridge = new CommitteeEnactmentBridge();
    bridge.accept(P1, List.of()); // monitor mode stashes an empty list
    assertTrue(bridge.take(P1).isEmpty());
  }
}
