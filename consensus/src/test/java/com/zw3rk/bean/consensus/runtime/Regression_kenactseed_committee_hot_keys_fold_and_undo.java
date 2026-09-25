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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression <b>K-ENACTSEED</b> (the committee half): the tracker must fold the constitutional
 * committee's hot-key lifecycle off the chain, and undo it precisely on a reorg.
 *
 * <p>A committee vote is cast under the member's <b>hot</b> credential, so {@code
 * GovernanceEnactment.committeeVotes} counts a member only when it has one. A snapshot boot reads
 * those authorizations out of the snapshot's {@code VState}; a from-genesis boot has no snapshot,
 * and before K-ENACTSEED nothing on the live path decoded {@code auth_committee_hot} (tag 14) or
 * {@code resign_committee_cold} (tag 15) at all. Every genesis committee member was therefore
 * permanently "no hot credential", the committee could never accept, and no committee-gated action
 * could ratify — which is upstream of the deposit that then never came back.
 *
 * <p>The undo half matters for the same reason every other delta here does: the enacted-deposit
 * return runs inside the boundary's undo frame, so a reorg that unwinds an authorization must
 * unwind the ratification it enabled.
 */
final class Regression_kenactseed_committee_hot_keys_fold_and_undo {

  private static final byte[] COLD = filled(28, 0xC0);
  private static final byte[] HOT = filled(28, 0xC1);
  private static final byte[] HOT2 = filled(28, 0xC2);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  /** {@code transaction_body { 0: inputs, 4: [ (14, cold, hot) ] }}. */
  private static byte[] authorize(byte[] cold, byte[] hot) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(14);
    credential(w, cold);
    credential(w, hot);
    return w.toByteArray();
  }

  /** {@code transaction_body { 0: inputs, 4: [ (15, cold, nil) ] }}. */
  private static byte[] resign(byte[] cold) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(15);
    credential(w, cold);
    return w.writeNull().toByteArray();
  }

  private static Optional<Credential> hotOf(GovernanceTracker t, byte[] cold) {
    Map<Credential, Optional<Credential>> auths = t.committeeHotAuthorizations();
    return auths.getOrDefault(Credential.keyHash(cold), Optional.empty());
  }

  /** (+) An {@code auth_committee_hot} binds the hot credential the tally then counts. */
  @Test
  void anAuthorizationBindsTheHotCredential() {
    GovernanceTracker t = new GovernanceTracker();
    assertTrue(hotOf(t, COLD).isEmpty(), "nothing is authorized before the fold");

    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(10));

    assertEquals(
        Optional.of(Credential.keyHash(HOT)),
        hotOf(t, COLD),
        "the fold is the ONLY source of this on a from-genesis boot");
  }

  /** A later authorization rebinds; a resignation removes. Both are plain chain history. */
  @Test
  void rebindingAndResigningFollowTheChain() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(10));
    t.applyTxBody(authorize(COLD, HOT2));
    t.commitCheckpoint(point(20));
    assertEquals(Optional.of(Credential.keyHash(HOT2)), hotOf(t, COLD), "rebound to the new key");

    t.applyTxBody(resign(COLD));
    t.commitCheckpoint(point(30));
    assertTrue(hotOf(t, COLD).isEmpty(), "a resigned cold credential has no hot key");
  }

  /**
   * (−) A reorg below the authorization must undo it. The deposit return that an enabled committee
   * makes possible happens inside the boundary's undo frame, so leaving the authorization behind
   * would let a rolled-back ratification stay ratified.
   */
  @Test
  void aReorgUndoesTheAuthorizationItFolded() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(10));
    t.applyTxBody(authorize(COLD, HOT2));
    t.commitCheckpoint(point(20));

    t.rollbackTo(point(10));

    assertEquals(
        Optional.of(Credential.keyHash(HOT)),
        hotOf(t, COLD),
        "the rebind at slot 20 is undone — back to the value at the rollback target, not empty"
            + " and not the newer key");
  }

  /** And a rollback past the first authorization removes it outright. */
  @Test
  void aReorgPastTheFirstAuthorizationRemovesIt() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(10));
    t.applyTxBody(authorize(COLD, HOT2));
    t.commitCheckpoint(point(20));

    t.rollbackTo(point(5));

    assertTrue(
        hotOf(t, COLD).isEmpty(),
        "below the whole retained range the seed (empty, from genesis) is restored");
  }
}
