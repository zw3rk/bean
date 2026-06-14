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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.LongRange;

/**
 * Stage A3 / F1: the order laws of the Praos {@link ChainOrder} comparator. The Praos order is
 * deliberately <em>non-transitive</em> under the restricted VRF window (see {@link
 * ChainOrderTest#reproducesTheNonTransitivityWorkedExample}), so we pin the laws that DO hold
 * universally — irreflexivity, asymmetry, block-number dominance — plus transitivity on the
 * same-slot/same-issuer slice where the order collapses to a total order.
 */
class ChainOrderProperties {

  private final ChainOrder order = ChainOrder.conway();

  /** Small ranges so block numbers / slots / issueNos collide often, exercising the tiebreaks. */
  @Provide
  Arbitrary<SelectView> views() {
    Arbitrary<Long> small = Arbitraries.longs().between(0, 6);
    Arbitrary<byte[]> issuer =
        Arbitraries.bytes().array(byte[].class).ofSize(28); // small entropy ⇒ occasional collisions
    Arbitrary<byte[]> vrf = Arbitraries.bytes().array(byte[].class).ofSize(64);
    return Combinators.combine(small, small, issuer, small, vrf).as(SelectView::new);
  }

  @Property
  void irreflexive(@ForAll("views") SelectView x) {
    assertFalse(order.preferCandidate(x, x), "a chain is never preferred over itself");
  }

  @Property
  void asymmetric(@ForAll("views") SelectView x, @ForAll("views") SelectView y) {
    // Never prefer the candidate in both directions — that would oscillate (reorg ping-pong).
    assertFalse(
        order.preferCandidate(x, y) && order.preferCandidate(y, x),
        "preference must be asymmetric");
  }

  @Property
  void aStrictlyLongerChainAlwaysWins(
      @ForAll("views") SelectView x, @ForAll("views") SelectView y) {
    if (y.blockNo() > x.blockNo()) {
      assertTrue(order.preferCandidate(x, y), "a strictly longer candidate is always preferred");
      assertFalse(order.preferCandidate(y, x), "and we never switch back to the shorter chain");
    }
  }

  @Property
  void sameLengthOutsideWindowDifferentIssuerNeverSwitches(
      @ForAll("views") SelectView x, @ForAll @LongRange(min = 6, max = 1000) long slotGap) {
    // Equal length, different issuer, slot distance strictly beyond maxDist (5): incomparable.
    byte[] otherIssuer = x.issuer().clone();
    otherIssuer[0] ^= (byte) 0xFF; // guarantee a different issuer
    SelectView y =
        new SelectView(x.blockNo(), x.slot() + slotGap, otherIssuer, x.issueNo(), filled(64, 0x01));
    assertFalse(order.preferCandidate(x, y), "beyond the window same-length chains do not switch");
    assertFalse(order.preferCandidate(y, x));
  }

  @Property
  void transitiveOnTheSameSlotAndIssuerSlice(
      @ForAll("views") SelectView a0,
      @ForAll("views") SelectView b0,
      @ForAll("views") SelectView c0) {
    // Pin all three to a common slot+issuer: the order collapses to the total lexicographic order
    // blockNo → issueNo → (lower VRF), which must be transitive in the strict preference.
    long slot = 42;
    byte[] issuer = filled(28, 0x7E);
    SelectView a = new SelectView(a0.blockNo(), slot, issuer, a0.issueNo(), a0.tieBreakVRF());
    SelectView b = new SelectView(b0.blockNo(), slot, issuer, b0.issueNo(), b0.tieBreakVRF());
    SelectView c = new SelectView(c0.blockNo(), slot, issuer, c0.issueNo(), c0.tieBreakVRF());
    if (order.preferCandidate(a, b) && order.preferCandidate(b, c)) {
      assertTrue(order.preferCandidate(a, c), "strict preference is transitive on the total slice");
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
