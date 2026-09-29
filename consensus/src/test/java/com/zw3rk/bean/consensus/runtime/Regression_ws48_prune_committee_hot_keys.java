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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS48 item 1, the tracker half: {@link GovernanceTracker#pruneCommitteeHotKeys} is upstream's
 * {@code updateCommitteeState} (cardano-ledger {@code a8202cd7f3} {@code
 * Conway/Rules/Epoch.hs:345-347,423-427}) applied at the boundary block. The block itself is
 * applied after EPOCH upstream, so what it authorized stays; a rollback below it restores what was
 * pruned; a point the tracker is already past is refused.
 */
final class Regression_ws48_prune_committee_hot_keys {

  private static final byte[] MEMBER = filled(28, 0xC1);
  private static final byte[] REMOVED = filled(28, 0xC2);
  private static final byte[] PROPOSED = filled(28, 0xC3);
  private static final byte[] HOT_MEMBER = filled(28, 0xA1);
  private static final byte[] HOT_REMOVED = filled(28, 0xA2);
  private static final byte[] HOT_PROPOSED = filled(28, 0xA3);

  @Test
  void theBoundaryKeepsMembersAndWhatItsOwnBlockAuthorized() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(MEMBER, HOT_MEMBER));
    t.applyTxBody(authorize(REMOVED, HOT_REMOVED));
    t.commitCheckpoint(point(10));
    t.applyTxBody(authorize(PROPOSED, HOT_PROPOSED)); // in the boundary block itself
    t.commitCheckpoint(point(20));

    assertEquals(
        Set.of(key(REMOVED)), t.pruneCommitteeHotKeys(point(20), Set.of(key(MEMBER))), "removed");
    assertEquals(
        keys(MEMBER, HOT_MEMBER, PROPOSED, HOT_PROPOSED),
        t.committeeHotAuthorizations(),
        "a member keeps its key; the boundary block's own authorization is applied after EPOCH");

    t.rollbackTo(point(10));
    assertEquals(
        keys(MEMBER, HOT_MEMBER, REMOVED, HOT_REMOVED),
        t.committeeHotAuthorizations(),
        "a rollback below the boundary block restores the pruned key and undoes the block");
  }

  @Test
  void noConfidenceLeavesNoKey() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(MEMBER, HOT_MEMBER));
    t.commitCheckpoint(point(10));
    t.commitCheckpoint(point(20)); // the boundary block, no committee certificates

    t.pruneCommitteeHotKeys(point(20), Set.of());
    assertEquals(Map.of(), t.committeeHotAuthorizations(), "no committee: every key goes");
  }

  @Test
  void aPointTheTrackerIsPastIsRefused() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(REMOVED, HOT_REMOVED));
    t.commitCheckpoint(point(10));
    t.commitCheckpoint(point(20));

    assertEquals(Set.of(), t.pruneCommitteeHotKeys(point(10), Set.of()), "nothing removed");
    assertEquals(
        keys(REMOVED, HOT_REMOVED),
        t.committeeHotAuthorizations(),
        "pruning out of order could not be undone precisely");
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  /** {@code transaction_body { 0: inputs, 4: [ (14, cold, hot) ] }}. */
  private static byte[] authorize(byte[] cold, byte[] hot) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(14);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(cold);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(hot);
    return w.toByteArray();
  }

  private static Credential key(byte[] hash) {
    return Credential.keyHash(hash);
  }

  private static Map<Credential, Optional<Credential>> keys(byte[]... coldHot) {
    Map<Credential, Optional<Credential>> out = new LinkedHashMap<>();
    for (int i = 0; i < coldHot.length; i += 2) {
      out.put(key(coldHot[i]), Optional.of(key(coldHot[i + 1])));
    }
    return out;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
