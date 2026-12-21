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
package com.zw3rk.bean.consensus.peras;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Wave P2: {@link PerasWeightSnapshot} against the upstream {@code Weight.hs} doctest vectors
 * ({@code mkPerasWeightSnapshot} duplicate-sum, {@code prunePerasWeightSnapshot} slot vectors,
 * {@code weightBoostOfPoint/Fragment}) plus Bean's fingerprint/immutability contract.
 */
final class PerasWeightSnapshotTest {

  private static byte[] hash(String label) {
    byte[] h = new byte[32];
    for (int i = 0; i < label.length() && i < 32; i++) {
      h[i] = (byte) label.charAt(i);
    }
    h[31] = (byte) label.length();
    return h;
  }

  private static PerasBoostedBlock.Point pt(long slot, String label) {
    return new PerasBoostedBlock.Point(slot, hash(label));
  }

  /** The upstream doctest input: [(2,"foo",2), (Origin,3), (3,"bar",2), (2,"foo",2)]. */
  private static PerasWeightSnapshot doctestSnapshot() {
    PerasWeightSnapshot snap = PerasWeightSnapshot.EMPTY;
    snap = snap.add(pt(2, "foo"), 2);
    snap = snap.addBoosted(PerasBoostedBlock.origin(), 3);
    snap = snap.add(pt(3, "bar"), 2);
    snap = snap.add(pt(2, "foo"), 2); // duplicate point sums (Map.insertWith (<>))
    return snap;
  }

  @Test
  void emptySnapshotHasNoWeight() {
    assertTrue(PerasWeightSnapshot.EMPTY.isEmpty());
    assertEquals(0L, PerasWeightSnapshot.EMPTY.weightOf(pt(2, "foo")));
    assertEquals(0L, PerasWeightSnapshot.EMPTY.weightOf(PerasBoostedBlock.origin()));
    assertEquals(0, PerasWeightSnapshot.EMPTY.size());
  }

  @Test
  void duplicatePointsSumAndOriginIsDistinct() {
    PerasWeightSnapshot snap = doctestSnapshot();
    assertFalse(snap.isEmpty());
    assertEquals(4L, snap.weightOf(pt(2, "foo")), "2 + 2 on the same point (upstream doctest)");
    assertEquals(2L, snap.weightOf(pt(3, "bar")));
    assertEquals(3L, snap.weightOf(PerasBoostedBlock.origin()));
    assertEquals(0L, snap.weightOf(pt(2, "baz")), "unknown point reads mempty/0");
    assertEquals(
        0L, snap.weightOf(pt(9, "foo")), "same hash at a different slot is a different point");
  }

  @Test
  void pruneDropsStrictlyOlderSlotsAndOrigin() {
    PerasWeightSnapshot snap = doctestSnapshot();
    // Upstream: prune (SlotNo 2) -> [(2,foo,4),(3,bar,2)] (Origin dropped, slot 2 kept).
    PerasWeightSnapshot at2 = snap.pruneStrictlyBefore(2);
    assertEquals(
        4L, at2.weightOf(pt(2, "foo")), "a point AT the bound survives (strictly-older drops)");
    assertEquals(2L, at2.weightOf(pt(3, "bar")));
    assertEquals(
        0L, at2.weightOf(PerasBoostedBlock.origin()), "Origin prunes with any settled tip");
    assertEquals(2, at2.size());
    // Upstream: prune (SlotNo 3) -> [(3,bar,2)].
    PerasWeightSnapshot at3 = snap.pruneStrictlyBefore(3);
    assertEquals(0L, at3.weightOf(pt(2, "foo")));
    assertEquals(2L, at3.weightOf(pt(3, "bar")));
    assertEquals(1, at3.size());
    // Pruning past everything empties the snapshot; the original is untouched (immutability).
    assertTrue(snap.pruneStrictlyBefore(100).isEmpty());
    assertEquals(4L, snap.weightOf(pt(2, "foo")), "prune returns a new snapshot; original intact");
  }

  @Test
  void fragmentBoostSumsPointsExcludingAnchorSide() {
    PerasWeightSnapshot snap = doctestSnapshot();
    // Upstream frag0 = [foo@2, bar@3] -> boost 6; keeping only bar -> 2.
    assertEquals(6L, snap.totalBoostOnFragment(List.of(pt(2, "foo"), pt(3, "bar"))));
    assertEquals(2L, snap.totalBoostOnFragment(List.of(pt(3, "bar"))));
    assertEquals(4L, snap.totalBoostOnFragment(List.of(pt(2, "foo"), pt(4, "baz"))));
    assertEquals(0L, PerasWeightSnapshot.EMPTY.totalBoostOnFragment(List.of(pt(2, "foo"))));
  }

  @Test
  void fingerprintIsContentAddressedAndChangeSensitive() {
    PerasWeightSnapshot snap = doctestSnapshot();
    // Same content built in a different insertion order fingerprints identically.
    PerasWeightSnapshot reordered =
        PerasWeightSnapshot.EMPTY.add(pt(3, "bar"), 2).addBoosted(PerasBoostedBlock.origin(), 3);
    reordered = reordered.add(pt(2, "foo"), 4);
    assertEquals(snap, reordered);
    assertEquals(
        snap.fingerprint(), reordered.fingerprint(), "content hash ignores insertion order");
    assertEquals(PerasWeightSnapshot.EMPTY.fingerprint(), PerasWeightSnapshot.EMPTY.fingerprint());
    assertNotEquals(PerasWeightSnapshot.EMPTY.fingerprint(), snap.fingerprint());
    assertNotEquals(
        snap.fingerprint(), snap.add(pt(9, "new"), 1).fingerprint(), "add bumps fingerprint");
    assertNotEquals(
        snap.fingerprint(), snap.pruneStrictlyBefore(3).fingerprint(), "prune bumps fingerprint");
    assertEquals(snap, snap.add(pt(2, "foo"), 0), "adding zero real weight is a no-op");
    assertNotEquals(
        snap.fingerprint(),
        snap.add(pt(2, "foo"), 1).fingerprint(),
        "real weight bumps fingerprint");
  }

  @Test
  void addIsImmutableAndOfAccumulatesDuplicates() {
    PerasWeightSnapshot base = PerasWeightSnapshot.EMPTY.add(pt(2, "foo"), 2);
    PerasWeightSnapshot grown = base.add(pt(2, "foo"), 3);
    assertEquals(2L, base.weightOf(pt(2, "foo")), "add never mutates the receiver");
    assertEquals(5L, grown.weightOf(pt(2, "foo")));
    PerasWeightSnapshot viaOf = PerasWeightSnapshot.of(Map.of(pt(2, "foo"), 2L, pt(3, "bar"), 2L));
    assertEquals(2L, viaOf.weightOf(pt(2, "foo")));
    assertEquals(
        Map.of(pt(2, "foo"), 2L, pt(3, "bar"), 2L), viaOf.toMap(), "sorted point projection");
  }

  @Test
  void addZeroWeightOnNewPointIsPureNoOp() {
    PerasWeightSnapshot snap = PerasWeightSnapshot.EMPTY.add(pt(5, "new"), 0L);
    assertTrue(snap.isEmpty(), "add(new, 0) must not flip isEmpty");
    assertEquals(0, snap.size());
    assertEquals(PerasWeightSnapshot.EMPTY, snap);
    assertEquals(PerasWeightSnapshot.EMPTY.fingerprint(), snap.fingerprint());
    assertTrue(PerasWeightSnapshot.EMPTY.addBoosted(PerasBoostedBlock.origin(), 0L).isEmpty());
  }

  @Test
  void negativeWeightIsRejectedAndOverflowSaturates() {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> PerasWeightSnapshot.EMPTY.add(pt(1, "x"), -1L));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class,
        () -> PerasWeightSnapshot.EMPTY.addBoosted(PerasBoostedBlock.origin(), -5L));
    PerasWeightSnapshot snap =
        PerasWeightSnapshot.EMPTY.add(pt(1, "x"), Long.MAX_VALUE).add(pt(1, "x"), 1L);
    assertEquals(Long.MAX_VALUE, snap.weightOf(pt(1, "x")), "duplicate sum saturates, never wraps");
    PerasWeightSnapshot origin =
        PerasWeightSnapshot.EMPTY
            .addBoosted(PerasBoostedBlock.origin(), Long.MAX_VALUE)
            .addBoosted(PerasBoostedBlock.origin(), 7L);
    assertEquals(Long.MAX_VALUE, origin.weightOf(PerasBoostedBlock.origin()));
    assertEquals(
        Long.MAX_VALUE,
        snap.totalBoostOnFragment(java.util.List.of(pt(1, "x"), pt(1, "x"))),
        "fragment sum saturates");
  }

  @Test
  void hashLengthIsEnforced() {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> PerasWeightSnapshot.EMPTY.add(1L, new byte[31], 1L));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> PerasWeightSnapshot.EMPTY.add(1L, new byte[31], 0L));
  }
}
