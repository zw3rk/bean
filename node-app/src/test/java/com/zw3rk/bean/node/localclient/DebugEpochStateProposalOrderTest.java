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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * R6/F7: tag-8's proposal gate compares MEMBERSHIP, not order. Both the snapshot and the live
 * tabled maps are insertion-ordered, and enactments/removals reorder the live set while keeping
 * its membership — refusing on a pure reorder (the old {@code List.equals}) fails a servable
 * query with "roots unreplayable". A reorder serves in snapshot order; only a membership change
 * refuses.
 */
final class DebugEpochStateProposalOrderTest {

  private static Governance.GovActionId id(int txByte, int index) {
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) txByte);
    return new Governance.GovActionId(txId, index);
  }

  @Test
  void sameMembershipDifferentOrderServes() {
    List<Governance.GovActionId> snapOrder = List.of(id(0xA0, 0), id(0xB0, 1), id(0xC0, 2));
    List<Governance.GovActionId> liveOrder = List.of(id(0xC0, 2), id(0xA0, 0), id(0xB0, 1));
    assertDoesNotThrow(
        () -> DebugEpochStateSplice.checkProposalMembership(snapOrder, liveOrder),
        "a pure reorder keeps the membership: the query serves in snapshot order");
  }

  @Test
  void identicalOrderServes() {
    List<Governance.GovActionId> order = List.of(id(0xA0, 0), id(0xB0, 1));
    assertDoesNotThrow(
        () -> DebugEpochStateSplice.checkProposalMembership(order, List.copyOf(order)),
        "identical orders serve");
  }

  @Test
  void tabledAfterSnapshotStillRefuses() {
    // A genuinely new proposal (membership grew) keeps the old refusal: its roots are
    // unreplayable from the snapshot.
    List<Governance.GovActionId> snapOrder = List.of(id(0xA0, 0), id(0xB0, 1));
    List<Governance.GovActionId> liveOrder = List.of(id(0xA0, 0), id(0xB0, 1), id(0xD0, 0));
    DebugEpochStateSplice.Unservable refused =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.checkProposalMembership(snapOrder, liveOrder),
            "a proposal tabled after the snapshot refuses");
    assertTrue(
        refused.getMessage().contains("tabled after the snapshot"),
        "the refusal names the cause: " + refused.getMessage());
  }

  @Test
  void departedProposalStillRefuses() {
    // A snapshot proposal that left the tabled set keeps the old refusal.
    List<Governance.GovActionId> snapOrder = List.of(id(0xA0, 0), id(0xB0, 1));
    List<Governance.GovActionId> liveOrder = List.of(id(0xB0, 1), id(0xD0, 0));
    DebugEpochStateSplice.Unservable refused =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.checkProposalMembership(snapOrder, liveOrder),
            "a departed snapshot proposal refuses");
    assertTrue(
        refused.getMessage().contains("left the tabled set"),
        "the refusal names the cause: " + refused.getMessage());
  }
}
