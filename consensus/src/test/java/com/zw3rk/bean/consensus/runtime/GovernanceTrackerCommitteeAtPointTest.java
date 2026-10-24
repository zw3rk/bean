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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * NDC-B12 and NDC-B11 on the governance tracker: the committee hot keys (with the resigned markers)
 * at an exact retained point, so a validator can read the committee at the parent state it judges
 * against; and the flag that says whether those markers are complete.
 */
final class GovernanceTrackerCommitteeAtPointTest {

  private static final byte[] COLD = filled(28, 0xC0);
  private static final byte[] HOT = filled(28, 0xC1);
  private static final byte[] HOT2 = filled(28, 0xC2);

  private static Credential key(byte[] hash) {
    return Credential.keyHash(hash);
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  private static byte[] authorize(byte[] cold, byte[] hot) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(14);
    credential(w, cold);
    credential(w, hot);
    return w.toByteArray();
  }

  private static byte[] resign(byte[] cold) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(15);
    credential(w, cold);
    return w.writeNull().toByteArray();
  }

  private static GovernanceTracker chain() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(10));
    t.applyTxBody(resign(COLD));
    t.commitCheckpoint(point(20));
    t.applyTxBody(authorize(COLD, HOT2));
    t.commitCheckpoint(point(30));
    return t;
  }

  /** (+) At the applied tip the live map answers. */
  @Test
  void theTipAnswersWithTheLiveMap() {
    GovernanceTracker t = chain();
    assertEquals(
        Optional.of(Map.of(key(COLD), Optional.of(key(HOT2)))),
        t.committeeHotAuthorizationsAt(point(30)));
  }

  /** (+) At a retained earlier point the undo deltas are put back, markers included. */
  @Test
  void aRetainedEarlierPointAnswersWithTheMapAsItWasThen() {
    GovernanceTracker t = chain();
    assertEquals(
        Optional.of(Map.of(key(COLD), Optional.empty())),
        t.committeeHotAuthorizationsAt(point(20)));
    assertEquals(
        Optional.of(Map.of(key(COLD), Optional.of(key(HOT)))),
        t.committeeHotAuthorizationsAt(point(10)));
  }

  /** The projection is read-only: the live tracker and its history are untouched. */
  @Test
  void theProjectionDoesNotConsumeHistory() {
    GovernanceTracker t = chain();
    t.committeeHotAuthorizationsAt(point(10));
    assertEquals(Map.of(key(COLD), Optional.of(key(HOT2))), t.committeeHotAuthorizations());
    t.rollbackTo(point(20));
    assertEquals(Map.of(key(COLD), Optional.empty()), t.committeeHotAuthorizations());
  }

  /** (-) A point the tracker does not retain (another fork, or never applied) has no answer. */
  @Test
  void anUnknownPointHasNoAnswer() {
    GovernanceTracker t = chain();
    assertEquals(Optional.empty(), t.committeeHotAuthorizationsAt(point(25)));
    assertEquals(
        Optional.empty(),
        t.committeeHotAuthorizationsAt(new LedgerPoint(30, filled(32, 0x99))),
        "same slot, another block");
    assertEquals(Optional.empty(), t.committeeHotAuthorizationsAt(null));
  }

  /** (+) A boundary prune is undone exactly too: the point before it still has the entry. */
  @Test
  void aPrunedEntryIsStillThereAtThePointBeforeTheBoundary() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(10));
    t.commitCheckpoint(point(20));
    assertEquals(Set.of(key(COLD)), t.pruneCommitteeHotKeys(point(20), Set.of()));

    assertEquals(Optional.of(Map.of()), t.committeeHotAuthorizationsAt(point(20)));
    assertEquals(
        Optional.of(Map.of(key(COLD), Optional.of(key(HOT)))),
        t.committeeHotAuthorizationsAt(point(10)));
  }

  // ---- NDC-B11: whether the markers are complete -----------------------------------------------

  /** The default is complete: a fresh fold or a snapshot seed has every marker. */
  @Test
  void markersAreKnownByDefaultAndAfterASeed() {
    GovernanceTracker t = new GovernanceTracker();
    assertTrue(t.committeeMarkersKnown());
    t.seedCommitteeHotAuthorizations(Map.of(key(COLD), Optional.empty()));
    assertTrue(t.committeeMarkersKnown());
  }

  /** (-) After a resume from a pre-marker sidecar they are not, and stay so across blocks. */
  @Test
  void markingThemUnknownIsStickyAcrossBlocksAndRollbacks() {
    GovernanceTracker t = new GovernanceTracker();
    t.seedCommitteeHotAuthorizations(Map.of(key(COLD), Optional.of(key(HOT))));
    t.markCommitteeMarkersUnknown();
    assertFalse(t.committeeMarkersKnown());
    t.applyTxBody(resign(COLD));
    t.commitCheckpoint(point(10));
    t.rollbackTo(point(5));
    assertFalse(t.committeeMarkersKnown(), "only a fresh fold or a snapshot boot restores them");
  }

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }
}
