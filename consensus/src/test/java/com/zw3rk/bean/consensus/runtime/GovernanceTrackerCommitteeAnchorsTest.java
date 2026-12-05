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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
 * DEBUG-EPOCHSTATE live assembly: the tracker retains every committee resignation anchor
 * (canonical {@code 82 url hash} form) that the VState committee map re-emits, folded off the
 * chain exactly like the provider fold's gate-2 map. Positive: an anchored resignation stores
 * the canonical bytes in both framings; the seed keeps them; a reorg and a boundary prune undo
 * them exactly. Negative: an anchorless resignation and an authorization store nothing; the
 * accessor returns copies; a TRUST resume without anchors marks the map unknown.
 */
final class GovernanceTrackerCommitteeAnchorsTest {

  private static final byte[] COLD = filled(28, 0xC0);
  private static final byte[] HOT = filled(28, 0xC1);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(byte[] hash) {
    return Credential.keyHash(hash);
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  private static byte[] anchorItem() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeText("https:")
        .writeBytes(filled(32, 0xD1))
        .toByteArray();
  }

  private static byte[] concat(byte[]... parts) {
    int n = 0;
    for (byte[] p : parts) {
      n += p.length;
    }
    byte[] out = new byte[n];
    int at = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, at, p.length);
      at += p.length;
    }
    return out;
  }

  /** A tx body carrying one tag-15 resignation with the raw anchor item (or none for null). */
  private static byte[] resign(byte[] cold, byte[] anchorItemOrNull) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(15);
    credential(w, cold);
    if (anchorItemOrNull == null) {
      w.writeNull();
    } else {
      w.writeEncoded(anchorItemOrNull);
    }
    return w.toByteArray();
  }

  private static byte[] authorize(byte[] cold, byte[] hot) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(14);
    credential(w, cold);
    credential(w, hot);
    return w.toByteArray();
  }

  private static byte[] headerFirstAnchor() {
    return concat(
        new byte[] {(byte) 0x9F, (byte) 0xFF},
        new CborWriter().writeText("https:").toByteArray(),
        new CborWriter().writeBytes(filled(32, 0xD1)).toByteArray());
  }

  /** (+) An anchored resignation stores the canonical bytes, in both framings identically. */
  @Test
  void anAnchoredResignationStoresTheCanonicalBytes() {
    GovernanceTracker definite = new GovernanceTracker();
    definite.applyTxBody(resign(COLD, anchorItem()));
    definite.commitCheckpoint(point(10));

    GovernanceTracker headerFirst = new GovernanceTracker();
    headerFirst.applyTxBody(resign(COLD, headerFirstAnchor()));
    headerFirst.commitCheckpoint(point(10));

    assertArrayEquals(
        anchorItem(),
        definite.committeeResignationAnchors().get(key(COLD)),
        "definite anchor retained canonically");
    assertArrayEquals(
        definite.committeeResignationAnchors().get(key(COLD)),
        headerFirst.committeeResignationAnchors().get(key(COLD)),
        "header-first anchor canonicalises to the same bytes");
  }

  /** (-) An anchorless resignation and an authorization store nothing. */
  @Test
  void anchorlessResignationAndAuthorisationStoreNothing() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(resign(COLD, anchorItem()));
    t.commitCheckpoint(point(10));
    assertTrue(t.committeeResignationAnchors().containsKey(key(COLD)));

    t.applyTxBody(resign(COLD, null));
    t.commitCheckpoint(point(20));
    assertFalse(
        t.committeeResignationAnchors().containsKey(key(COLD)),
        "an anchorless resignation clears the entry");

    t.applyTxBody(resign(COLD, anchorItem()));
    t.commitCheckpoint(point(30));
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(40));
    assertFalse(
        t.committeeResignationAnchors().containsKey(key(COLD)),
        "an authorization clears the entry");
  }

  /** (+) A reorg of an anchored resignation restores the prior bytes. */
  @Test
  void aReorgOfTheAnchoredResignationRestoresThePriorBytes() {
    GovernanceTracker t = new GovernanceTracker();
    t.seedCommitteeResignationAnchors(Map.of(key(COLD), anchorItem()));
    t.commitCheckpoint(point(10));
    t.applyTxBody(authorize(COLD, HOT));
    t.commitCheckpoint(point(20));

    t.rollbackTo(point(10));

    assertArrayEquals(
        anchorItem(), t.committeeResignationAnchors().get(key(COLD)), "the anchor comes back");
  }

  /** (-) A reorg of a first anchored resignation removes the entry. */
  @Test
  void aReorgOfTheFirstAnchoredResignationRemovesTheEntry() {
    GovernanceTracker t = new GovernanceTracker();
    t.commitCheckpoint(point(10));
    t.applyTxBody(resign(COLD, anchorItem()));
    t.commitCheckpoint(point(20));

    t.rollbackTo(point(10));

    assertEquals(Map.of(), t.committeeResignationAnchors(), "absent, not anchored");
  }

  /** (+) The boundary prune drops the anchor with the entry, and a reorg restores both. */
  @Test
  void theBoundaryPruneDropsTheAnchorAndAReorgRestoresIt() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(resign(COLD, anchorItem()));
    t.commitCheckpoint(point(10));
    t.commitCheckpoint(point(20)); // the boundary block, no committee certificates

    assertEquals(Set.of(key(COLD)), t.pruneCommitteeHotKeys(point(20), Set.of()));
    assertEquals(Map.of(), t.committeeResignationAnchors(), "pruned with the member");

    t.rollbackTo(point(10));
    assertArrayEquals(
        anchorItem(), t.committeeResignationAnchors().get(key(COLD)), "the anchor comes back");
  }

  /** (+) A seed keeps its anchors. */
  @Test
  void aSeedKeepsTheAnchors() {
    GovernanceTracker t = new GovernanceTracker();
    t.seedCommitteeResignationAnchors(Map.of(key(COLD), anchorItem()));
    assertArrayEquals(anchorItem(), t.committeeResignationAnchors().get(key(COLD)));
  }

  /** (-) The accessor returns copies: mutating them does not alias the fold. */
  @Test
  void theAccessorReturnsCopies() {
    GovernanceTracker t = new GovernanceTracker();
    t.seedCommitteeResignationAnchors(Map.of(key(COLD), anchorItem()));
    t.committeeResignationAnchors().get(key(COLD))[0] = 0x00;
    assertEquals(
        (byte) 0x82,
        t.committeeResignationAnchors().get(key(COLD))[0],
        "mutating the served bytes must not alias the fold");
  }

  /** (-) A TRUST resume without anchors marks the map unknown. */
  @Test
  void aResumeWithoutAnchorsMarksTheMapUnknown() {
    GovernanceTracker t = new GovernanceTracker();
    assertTrue(t.committeeAnchorsKnown(), "a fresh fold is complete");
    t.markCommitteeAnchorsUnknown();
    assertFalse(t.committeeAnchorsKnown(), "tag 8 refuses while unknown");
  }

  /** The hot-key marker still tracks the anchor map's resignations. */
  @Test
  void theHotKeyMarkerTracksAnchoredResignations() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(resign(COLD, anchorItem()));
    t.commitCheckpoint(point(10));
    assertEquals(
        Map.of(key(COLD), Optional.empty()),
        t.committeeHotAuthorizations(),
        "the resigned marker is kept alongside the anchor");
  }
}
