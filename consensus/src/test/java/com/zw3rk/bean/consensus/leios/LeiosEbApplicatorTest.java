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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosRbFields;
import com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link LeiosEbApplicator}: applying a certified EB's transactions over an abstract ledger
 * state with work-reuse, and the dual-state base selection (TxRB vs CertRB). The model state is a
 * {@code List<String>} of applied tx labels and the applier appends — standing in for the real UTxO
 * store + Dijkstra validator the production wiring supplies.
 */
final class LeiosEbApplicatorTest {

  private static byte[] h(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    return b;
  }

  private static final LeiosEbApplicator.TxApplier<List<String>> APPLIER =
      (state, tx) -> {
        List<String> next = new ArrayList<>(state);
        next.add(new String(tx, StandardCharsets.UTF_8));
        return List.copyOf(next);
      };

  private static Map<String, byte[]> bytesByHash(int... ns) {
    Map<String, byte[]> m = new java.util.HashMap<>();
    for (int n : ns) {
      m.put(HexFormat.of().formatHex(h(n)), ("tx" + n).getBytes(StandardCharsets.UTF_8));
    }
    return m;
  }

  @Test
  void appliesEveryReferencedTransactionInOrder() {
    EndorserBlock eb =
        new EndorserBlock(
            List.of(new EndorserBlock.TxRef(h(1), 1), new EndorserBlock.TxRef(h(2), 1)));
    LeiosSeenTxSet reuse = new LeiosSeenTxSet();
    List<String> result =
        LeiosEbApplicator.applyEb(List.of(), eb, bytesByHash(1, 2), reuse, APPLIER);
    assertEquals(List.of("tx1", "tx2"), result);
    // DC27: the apply only reads the reuse set; the caller marks it once the state is committed.
    assertEquals(0, reuse.size());
    reuse.markAllSeen(1, eb);
    assertEquals(2, reuse.size());
  }

  @Test
  void skipsTransactionsAlreadyInTheReuseSet() {
    EndorserBlock eb =
        new EndorserBlock(
            List.of(new EndorserBlock.TxRef(h(1), 1), new EndorserBlock.TxRef(h(2), 1)));
    LeiosSeenTxSet reuse = new LeiosSeenTxSet();
    reuse.markSeen(1, h(1)); // tx1 was applied by an earlier committed EB
    List<String> result =
        LeiosEbApplicator.applyEb(List.of(), eb, bytesByHash(2), reuse, APPLIER);
    assertEquals(List.of("tx2"), result); // tx1 reused, not re-applied
  }

  @Test
  void missingFetchedBytesIsAnError() {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(h(1), 1)));
    assertThrows(
        IllegalStateException.class,
        () -> LeiosEbApplicator.applyEb(List.of(), eb, Map.of(), new LeiosSeenTxSet(), APPLIER));
  }

  @Test
  void dualStateSelectsByRbKind() {
    List<String> predecessor = List.of("from-rb");
    List<String> certifiedEb = List.of("from-eb");
    assertEquals(
        LeiosEbApplicator.RbKind.CERT_RB,
        LeiosEbApplicator.RbKind.of(LeiosRbFields.announcing(h(9), 10, true)));
    assertEquals(LeiosEbApplicator.RbKind.TX_RB, LeiosEbApplicator.RbKind.of(LeiosRbFields.none()));
    assertEquals(
        certifiedEb,
        LeiosEbApplicator.baseStateFor(
            LeiosEbApplicator.RbKind.CERT_RB, predecessor, certifiedEb));
    assertEquals(
        predecessor,
        LeiosEbApplicator.baseStateFor(LeiosEbApplicator.RbKind.TX_RB, predecessor, certifiedEb));
  }
}
