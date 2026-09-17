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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import org.junit.jupiter.api.Test;

/**
 * The volatile fragment's two structural invariants, asserted at the type where they now live
 * rather than inferred from {@link ChainDb}'s lock discipline.
 *
 * <ol>
 *   <li><b>The trio moves together.</b> Every mutator updates the ordered chain and both indices,
 *       so a block is resolvable by hash exactly when it is resolvable by number and exactly when
 *       the published view accounts for it.
 *   <li><b>A bulk change publishes once.</b> A fork switch is a rollback plus N appends; the
 *       published {@link VolatileFragment.View} must step straight from the pre-switch chain to the
 *       post-switch chain, because {@code ChainDb.tip()} reads it with no lock and must never be
 *       handed a chain the node never selected.
 * </ol>
 */
final class VolatileFragmentTest {

  private static byte[] hash(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static StoredBlock block(int n, int variant) {
    return new StoredBlock(
        n, 100L * n, hash(n, variant), new byte[] {(byte) n}, new byte[] {(byte) variant});
  }

  /** Every mutator leaves the deque, both indices and the published view describing one chain. */
  private static void assertCoherent(VolatileFragment fragment, int... expectedBlockNos) {
    VolatileFragment.View view = fragment.view();
    assertEquals(expectedBlockNos.length, view.size(), "view size");
    assertEquals(expectedBlockNos.length, fragment.count(), "deque size");
    assertEquals(expectedBlockNos.length == 0, view.isEmpty(), "view emptiness");
    if (expectedBlockNos.length == 0) {
      assertNull(view.front(), "front of an empty fragment");
      assertNull(view.tip(), "tip of an empty fragment");
      assertNull(fragment.liveFront(), "live front of an empty fragment");
      assertNull(fragment.liveTip(), "live tip of an empty fragment");
      return;
    }
    assertEquals(expectedBlockNos[0], view.front().blockNo(), "front");
    assertEquals(expectedBlockNos[expectedBlockNos.length - 1], view.tip().blockNo(), "tip");
    assertSame(fragment.liveFront(), view.front(), "the view's front is the live front");
    assertSame(fragment.liveTip(), view.tip(), "the view's tip is the live tip");
    for (int blockNo : expectedBlockNos) {
      StoredBlock byNumber = fragment.byNumber(blockNo);
      assertEquals(blockNo, byNumber.blockNo(), "byNumber(" + blockNo + ")");
      assertSame(byNumber, fragment.byHash(byNumber.hash()), "byHash agrees with byNumber");
    }
  }

  @Test
  void appendSettleAndRollbackKeepTheChainAndBothIndicesInStep() {
    VolatileFragment fragment = new VolatileFragment();
    assertCoherent(fragment);

    for (int n = 0; n < 5; n++) {
      fragment.append(block(n, 0));
    }
    assertCoherent(fragment, 0, 1, 2, 3, 4);

    assertTrue(fragment.removeSettledFront(block(0, 0)), "the front settles");
    assertCoherent(fragment, 1, 2, 3, 4);
    assertNull(fragment.byHash(hash(0, 0)), "a settled block leaves the by-hash index");
    assertNull(fragment.byNumber(0), "a settled block leaves the by-number index");

    assertFalse(
        fragment.removeSettledFront(block(0, 0)), "a stale settle target removes nothing (E5)");
    assertCoherent(fragment, 1, 2, 3, 4);

    assertTrue(fragment.truncateAfter(hash(2, 0)), "roll back to block 2");
    assertCoherent(fragment, 1, 2);
    assertNull(fragment.byNumber(3), "a rolled-back block leaves the by-number index");
    assertNull(fragment.byHash(hash(4, 0)), "a rolled-back block leaves the by-hash index");

    assertFalse(fragment.truncateAfter(hash(2, 0)), "rolling back to the tip changes nothing");
    assertCoherent(fragment, 1, 2);

    assertTrue(fragment.clear(), "clearing a non-empty fragment reports a change");
    assertCoherent(fragment);
    assertFalse(fragment.clear(), "clearing an empty fragment reports no change");
  }

  /** The published view is a snapshot: a reference held across a mutation keeps its own state. */
  @Test
  void aHeldViewIsNotMutatedByLaterChainChanges() {
    VolatileFragment fragment = new VolatileFragment();
    fragment.append(block(0, 0));
    fragment.append(block(1, 0));
    VolatileFragment.View held = fragment.view();

    fragment.append(block(2, 0));
    fragment.removeSettledFront(block(0, 0));

    assertEquals(2, held.size(), "the held snapshot keeps its own length");
    assertEquals(0, held.front().blockNo(), "the held snapshot keeps its own front");
    assertEquals(1, held.tip().blockNo(), "the held snapshot keeps its own tip");
    assertEquals(2, fragment.view().tip().blockNo(), "the live view moved on");
  }

  /**
   * The barrier a lock-free {@code ChainDb.tip()} depends on: a rollback-plus-re-append sequence
   * publishes the post-switch chain and nothing between. Without it the same sequence would expose
   * the ancestor and every partially-applied branch prefix as a tip in turn.
   */
  @Test
  void aBulkForkSwitchPublishesExactlyOneView() {
    VolatileFragment fragment = new VolatileFragment();
    for (int n = 0; n < 4; n++) {
      fragment.append(block(n, 0));
    }
    VolatileFragment.View before = fragment.view();
    assertEquals(3, before.tip().blockNo());

    fragment.beginBulk();
    try {
      assertTrue(fragment.truncateAfter(hash(1, 0)), "roll back to the common ancestor");
      assertSame(before, fragment.view(), "the rollback is not published mid-switch");
      assertEquals(1, fragment.liveTip().blockNo(), "the writer still sees the live chain");
      for (int n = 2; n <= 5; n++) {
        fragment.append(block(n, 1));
        assertSame(before, fragment.view(), "no branch prefix is published mid-switch");
      }
    } finally {
      fragment.endBulk();
    }

    VolatileFragment.View after = fragment.view();
    assertEquals(5, after.tip().blockNo(), "the whole switch lands in one swap");
    assertEquals(6, after.size());
    assertCoherent(fragment, 0, 1, 2, 3, 4, 5);
  }

  /** A nested bulk (a switch whose failure path restores the suffix) keeps the outer one held. */
  @Test
  void aNestedBulkDoesNotPublishEarly() {
    VolatileFragment fragment = new VolatileFragment();
    fragment.append(block(0, 0));
    VolatileFragment.View before = fragment.view();

    fragment.beginBulk();
    try {
      fragment.append(block(1, 0));
      fragment.beginBulk();
      try {
        fragment.append(block(2, 0));
      } finally {
        fragment.endBulk();
      }
      assertSame(before, fragment.view(), "the inner endBulk must not publish the outer change");
    } finally {
      fragment.endBulk();
    }
    assertEquals(2, fragment.view().tip().blockNo(), "the outer endBulk publishes once");
  }

  /** An unchanged bulk (a refused fork switch) publishes nothing at all. */
  @Test
  void aBulkThatChangesNothingPublishesNothing() {
    VolatileFragment fragment = new VolatileFragment();
    fragment.append(block(0, 0));
    VolatileFragment.View before = fragment.view();

    fragment.beginBulk();
    fragment.endBulk();

    assertSame(before, fragment.view(), "a refused switch leaves the published view untouched");
  }
}
