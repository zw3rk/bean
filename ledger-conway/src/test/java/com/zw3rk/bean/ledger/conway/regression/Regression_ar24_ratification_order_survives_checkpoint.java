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

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-24 — the order proposals are ratified in must survive a checkpoint.
 *
 * <p>{@code GovernanceEnactment} walks {@code govState.tabledProposals().entrySet()} to build the
 * ratification list, and {@code GovState} keeps that in a {@code LinkedHashMap} — so live
 * ratification follows the order proposals were TABLED. The checkpoint did not preserve it twice
 * over: the encoder sorted by gov-action id, and the decoder read into a {@code HashMap}, so the
 * restored order was actually neither the written nor the sorted one but {@code
 * GovActionId.hashCode()} order.
 *
 * <p>With two concurrently ratifiable actions, a resumed node and a continuous node could therefore
 * enact different winners from the same chain. The existing round-trip test could not see it,
 * because record equality ignores map order — which is precisely the blind spot a round-trip test
 * has.
 */
final class Regression_ar24_ratification_order_survives_checkpoint {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A 29-byte CIP-19 reward account (type nibble 14 = key credential, network 0). */
  private static byte[] rewardAccount(int b) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) b);
    return a;
  }

  private static ProposalProcedure info(int b) {
    return new ProposalProcedure(
        1_000_000L,
        rewardAccount(b),
        new com.zw3rk.bean.ledger.conway.Governance.GovAction.InfoAction(),
        java.util.Optional.of(new Cert.Anchor("https://gov.example/a", filled(32, b))));
  }

  @Test
  void theTabledOrderIsPreservedAcrossEncodeAndDecode() {
    // Tabled DESCENDING by txId, so insertion order is deliberately the reverse of the codec's
    // canonical sort. If either side re-orders, this is what catches it.
    List<GovActionId> insertionOrder =
        List.of(
            new GovActionId(filled(32, 0xEE), 0),
            new GovActionId(filled(32, 0x99), 1),
            new GovActionId(filled(32, 0x11), 2));

    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    int b = 0x40;
    for (GovActionId id : insertionOrder) {
      tabled.put(id, info(b++));
    }
    GovState gov = GovState.restore(tabled, Map.of(), Map.of());
    assertEquals(
        insertionOrder,
        new ArrayList<>(gov.tabledProposals().keySet()),
        "precondition: the live govstate ratifies in tabling order");

    byte[] cbor = GovStateCheckpointCodec.encode(gov, VoteDelegationState.EMPTY);
    GovState restored = GovStateCheckpointCodec.decode(cbor).gov();

    List<GovActionId> restoredOrder = new ArrayList<>(restored.tabledProposals().keySet());
    assertEquals(
        insertionOrder,
        restoredOrder,
        "a resumed node must ratify in the same order as a continuous one; anything else lets the"
            + " two enact different winners from the same chain");

    // And make the test discriminating rather than accidentally-true: the canonical sort really is
    // a different order, so "preserved" is a claim with content.
    List<GovActionId> sorted = new ArrayList<>(insertionOrder);
    sorted.sort(
        (x, y) -> {
          int c = Arrays.compareUnsigned(x.txId(), y.txId());
          return c != 0 ? c : Long.compare(x.index(), y.index());
        });
    assertNotEquals(
        sorted, insertionOrder, "fixture must not be already sorted, or it proves nothing");
  }
}
