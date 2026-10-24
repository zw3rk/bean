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
 * NDC-4 (committee), step B: the tracker keeps a resigned member as a MARKER ({@code
 * Optional.empty()}), not as an absence. GOVCERT answers {@code
 * ConwayCommitteeHasPreviouslyResigned} for a resigned cold credential and {@code
 * ConwayCommitteeIsUnknown} for one that never authorised (cardano-ledger {@code a8202cd7f3} {@code
 * Conway/Rules/GovCert.hs:188-207}), and upstream keeps the entry until the epoch boundary prunes
 * it ({@code Rules/Epoch.hs:345-347}). Every other consumer reads an empty entry as "no hot
 * credential", as it read an absent one before.
 */
final class GovernanceTrackerCommitteeResignedTest {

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

  private static Map<Credential, Optional<Credential>> entries(GovernanceTracker t) {
    return t.committeeHotAuthorizations();
  }

  /** (+) A resignation leaves the marker: the key is present and its value is empty. */
  @Test
  void aResignationLeavesTheResignedMarker() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(10));
    t.applyTxBody(resign(COLD));
    t.commitCheckpoint(point(20));

    assertTrue(entries(t).containsKey(key(COLD)), "resigned is an entry, not an absence");
    assertEquals(Optional.empty(), entries(t).get(key(COLD)));
  }

  /** (-) A cold credential that never authorised is absent: GOVCERT calls it unknown. */
  @Test
  void aCredentialThatNeverAuthorisedIsAbsent() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(10));
    assertFalse(entries(t).containsKey(key(HOT2)));
  }

  /** A resignation with no authorisation before it is still an entry (upstream's Map.insert). */
  @Test
  void aResignationWithNoPriorAuthorisationIsStillAnEntry() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(resign(COLD));
    t.commitCheckpoint(point(10));
    assertEquals(Map.of(key(COLD), Optional.empty()), entries(t));
  }

  /** A later authorisation overwrites the marker (the fold only sees accepted certificates). */
  @Test
  void aLaterAuthorisationRebindsTheMarker() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(resign(COLD));
    t.commitCheckpoint(point(10));
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(20));
    assertEquals(Map.of(key(COLD), Optional.of(key(HOT))), entries(t));
  }

  /** (+) The undo is three-state: a reorg of the resignation brings the hot credential back. */
  @Test
  void aReorgOfTheResignationRestoresTheHotCredential() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(10));
    t.applyTxBody(resign(COLD));
    t.commitCheckpoint(point(20));

    t.rollbackTo(point(10));

    assertEquals(Map.of(key(COLD), Optional.of(key(HOT))), entries(t));
  }

  /** (+) ...and a reorg of an authorisation that followed a resignation restores the MARKER. */
  @Test
  void aReorgOfTheAuthorisationAfterAResignationRestoresTheMarker() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(10));
    t.applyTxBody(resign(COLD));
    t.commitCheckpoint(point(20));
    t.applyTxBody(authorize(COLD, HOT2));
    t.commitCheckpoint(point(30));

    t.rollbackTo(point(20));

    assertEquals(Map.of(key(COLD), Optional.empty()), entries(t), "resigned again, not absent");
  }

  /** (-) A reorg of a first resignation removes the entry: before it the credential was unknown. */
  @Test
  void aReorgOfTheFirstResignationRemovesTheEntry() {
    GovernanceTracker t = new GovernanceTracker();
    t.commitCheckpoint(point(10));
    t.applyTxBody(resign(COLD));
    t.commitCheckpoint(point(20));

    t.rollbackTo(point(10));

    assertEquals(Map.of(), entries(t), "absent, not resigned");
  }

  /** A seed (the snapshot's VState) keeps its resigned entries. */
  @Test
  void aSeedKeepsTheResignedMarker() {
    GovernanceTracker t = new GovernanceTracker();
    t.seedCommitteeHotAuthorizations(
        Map.of(key(COLD), Optional.empty(), key(HOT2), Optional.of(key(HOT))));
    assertEquals(Optional.empty(), entries(t).get(key(COLD)));
    assertEquals(Optional.of(key(HOT)), entries(t).get(key(HOT2)));
  }

  /** The boundary prune drops a resigned non-member like any other entry, and undoes it exactly. */
  @Test
  void theBoundaryPrunesAResignedNonMemberAndAReorgRestoresTheMarker() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(resign(COLD));
    t.commitCheckpoint(point(10));
    t.commitCheckpoint(point(20)); // the boundary block, no committee certificates

    assertEquals(Set.of(key(COLD)), t.pruneCommitteeHotKeys(point(20), Set.of()));
    assertEquals(Map.of(), entries(t));

    t.rollbackTo(point(10));
    assertEquals(Map.of(key(COLD), Optional.empty()), entries(t), "the marker comes back");
  }

  /** A resigned MEMBER survives the prune (EPOCH keeps what the enacted committee names). */
  @Test
  void theBoundaryKeepsAResignedMember() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(resign(COLD));
    t.commitCheckpoint(point(10));
    t.commitCheckpoint(point(20));

    assertEquals(Set.of(), t.pruneCommitteeHotKeys(point(20), Set.of(key(COLD))));
    assertEquals(Map.of(key(COLD), Optional.empty()), entries(t));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
