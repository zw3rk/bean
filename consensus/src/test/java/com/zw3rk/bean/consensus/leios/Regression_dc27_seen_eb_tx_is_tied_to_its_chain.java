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

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * DC27: the work-reuse skip of {@link LeiosEbApplicator#applyEb} is tied to the chain a transaction
 * was committed on. It used to mark a hash the moment it applied it, into a hash-only set with no
 * rollback, so a transaction seen on an apply that was then discarded (never committed, or
 * abandoned by a rollback / fork switch) was skipped by a later apply on the original base — a base
 * that never received it — and silently dropped. The model state is the list of applied tx labels,
 * as in {@code LeiosEbApplicatorTest}.
 */
final class Regression_dc27_seen_eb_tx_is_tied_to_its_chain {

  private static final List<String> BASE = List.of("parent");
  private static final EndorserBlock EB_T = eb(1);

  // (-) the register's case: a discarded (never committed) apply leaves nothing behind.
  @Test
  void aDiscardedApplyDoesNotHideTheTransactionFromTheOriginalBase() {
    LeiosSeenTxSet shared = new LeiosSeenTxSet();
    List<String> discarded = apply(List.copyOf(BASE), EB_T, shared);
    assertEquals(List.of("parent", "tx1"), discarded);

    List<String> again = apply(List.copyOf(BASE), EB_T, shared);

    assertEquals(List.of("parent", "tx1"), again, "T is applied on B, not skipped");
  }

  // (-) the rollback case: apply T on B, commit, roll back to B, re-apply on B -> T is applied.
  @Test
  void aRolledBackCommitIsAppliedAgainOnTheOriginalBase() {
    LeiosSeenTxSet reuse = new LeiosSeenTxSet();
    List<String> committed = apply(BASE, EB_T, reuse);
    reuse.markAllSeen(10, EB_T); // the CertRB at slot 10 committed it
    assertEquals(List.of("parent", "tx1"), committed);

    reuse.rollbackTo(5); // a fork switch back to B (slot 5)
    List<String> reApplied = apply(BASE, EB_T, reuse);

    assertEquals(List.of("parent", "tx1"), reApplied, "T is applied again on B");
  }

  // (+) work reuse still holds on the chain that committed it: a later re-reference is skipped.
  @Test
  void aCommittedTransactionIsReusedByALaterEbOnTheSameChain() {
    LeiosSeenTxSet reuse = new LeiosSeenTxSet();
    List<String> afterFirst = apply(BASE, EB_T, reuse);
    reuse.markAllSeen(10, EB_T);
    reuse.rollbackTo(10); // a rollback to the committing block itself keeps it

    EndorserBlock later = eb(1, 2);
    List<String> afterLater =
        LeiosEbApplicator.applyEb(afterFirst, later, bytes(2), reuse, APPLIER);

    assertEquals(List.of("parent", "tx1", "tx2"), afterLater, "tx1 reused, tx2 applied");
  }

  // (+) a reference repeated within one EB is applied once (the apply no longer marks as it goes).
  @Test
  void aReferenceRepeatedWithinOneEbIsAppliedOnce() {
    List<String> after = apply(BASE, eb(1, 1), new LeiosSeenTxSet());
    assertEquals(List.of("parent", "tx1"), after);
  }

  // ------------------------------------------------------------------ fixtures

  private static final LeiosEbApplicator.TxApplier<List<String>> APPLIER =
      (state, tx) -> {
        List<String> next = new ArrayList<>(state);
        next.add(new String(tx, StandardCharsets.UTF_8));
        return List.copyOf(next);
      };

  private static List<String> apply(List<String> base, EndorserBlock eb, LeiosSeenTxSet reuse) {
    return LeiosEbApplicator.applyEb(base, eb, bytes(1), reuse, APPLIER);
  }

  private static byte[] h(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) 0xDC;
    b[1] = (byte) n;
    return b;
  }

  private static EndorserBlock eb(int... ns) {
    List<EndorserBlock.TxRef> refs = new ArrayList<>();
    for (int n : ns) {
      refs.add(new EndorserBlock.TxRef(h(n), 3));
    }
    return new EndorserBlock(refs);
  }

  private static Map<String, byte[]> bytes(int... ns) {
    Map<String, byte[]> m = new java.util.HashMap<>();
    for (int n : ns) {
      m.put(HexFormat.of().formatHex(h(n)), ("tx" + n).getBytes(StandardCharsets.UTF_8));
    }
    return m;
  }
}
