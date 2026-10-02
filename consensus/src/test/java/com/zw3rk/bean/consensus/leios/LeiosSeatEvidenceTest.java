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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS93 own-bit design: a seat is provable only when every network-adopted certificate that verified
 * under this committee separates it from every other seat (its atom), or when the bits cover its
 * whole atom.
 */
final class LeiosSeatEvidenceTest {

  private static List<byte[]> keys(int n) {
    List<byte[]> k = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      byte[] key = new byte[96];
      key[0] = (byte) (i + 1);
      k.add(key);
    }
    return k;
  }

  @Test
  void noEvidenceProvesNothing() {
    LeiosSeatEvidence e = LeiosSeatEvidence.none(keys(4));
    assertEquals(Set.of(), e.provable(Set.of(0, 1, 2, 3)));
    assertEquals(0, e.certificateCount());
  }

  @Test
  void oneCertificateProvesOnlyItsWholeSignerSet() {
    LeiosSeatEvidence e = LeiosSeatEvidence.none(keys(5)).with(List.of(0, 1, 2));
    // {0,1,2} is one atom: the aggregate cannot tell its members apart.
    assertEquals(Set.of(0, 1, 2), e.provable(Set.of(0, 1, 2)));
    assertEquals(Set.of(), e.provable(Set.of(0, 1)), "a part of an atom is not provable");
    assertEquals(Set.of(0, 1, 2), e.provable(Set.of(0, 1, 2, 3)), "3 is uncovered");
  }

  @Test
  void distinctSigningPatternsPinSingleSeats() {
    LeiosSeatEvidence e =
        LeiosSeatEvidence.none(keys(5)).with(List.of(0, 1, 2)).with(List.of(1, 2, 3));
    // atoms: {0} (first only), {1,2} (both), {3} (second only), {4} uncovered
    assertEquals(Set.of(0), e.provable(Set.of(0)));
    assertEquals(Set.of(3), e.provable(Set.of(3)));
    assertEquals(Set.of(0, 3), e.provable(Set.of(0, 1, 3)), "1 without 2 is not provable");
    assertEquals(Set.of(0, 1, 2, 3), e.provable(Set.of(0, 1, 2, 3, 4)));
    assertEquals(2, e.certificateCount());
  }

  @Test
  void aSeatWhoseKeyIsSharedIsNeverProvable() {
    List<byte[]> k = keys(3);
    k.set(2, k.get(0).clone()); // seats 0 and 2 hold the same key
    LeiosSeatEvidence e =
        LeiosSeatEvidence.none(k).with(List.of(0)).with(List.of(1)).with(List.of(2));
    assertEquals(Set.of(1), e.provable(Set.of(0, 1, 2)));
  }

  @Test
  void evidenceDescribesOnlyTheCommitteeItWasBuiltOver() {
    List<byte[]> k = keys(3);
    LeiosSeatEvidence e = LeiosSeatEvidence.none(k);
    assertTrue(e.describes(keys(3)));
    assertFalse(e.describes(keys(4)), "a different size");
    List<byte[]> swapped = keys(3);
    byte[] t = swapped.get(0);
    swapped.set(0, swapped.get(1));
    swapped.set(1, t);
    assertFalse(e.describes(swapped), "a different seat order");
  }

  @Test
  void outOfRangeSignersAreIgnoredAndOutOfRangeBitsAreNotProvable() {
    LeiosSeatEvidence e = LeiosSeatEvidence.none(keys(3)).with(List.of(0, 7));
    assertEquals(Set.of(0), e.provable(Set.of(0, 7)));
  }
}
