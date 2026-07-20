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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilAvk} — the produce-side AVK Merkle-root build. Pinned two ways: (1) hand-computed
 * KATs for {@code n ∈ {1,2,3}} using {@code Blake2b-256} directly (the tree structure by
 * construction), and (2) a cross-check that every single-leaf path {@link MithrilAvk} produces is
 * accepted by the <b>live-validated</b> {@link MithrilMerkle} batch verifier across a range of tree
 * shapes — tying the produce root to the consume side without an oracle. Ordering (stake asc, then
 * vk asc) and {@code signer_index} are pinned to mithril-stm's {@code
 * ClosedRegistrationEntry::cmp}.
 */
final class MithrilAvkTest {

  private static byte[] vk(int fill) {
    byte[] a = new byte[96];
    Arrays.fill(a, (byte) fill);
    return a;
  }

  private static byte[] hashLeaf(MithrilAvk.Party p) {
    return Blake2b.hash256(p.leafBytes());
  }

  private static byte[] combine(byte[] l, byte[] r) {
    byte[] both = new byte[l.length + r.length];
    System.arraycopy(l, 0, both, 0, l.length);
    System.arraycopy(r, 0, both, l.length, r.length);
    return Blake2b.hash256(both);
  }

  // ---- KATs vs Blake2b directly ---------------------------------------------

  @Test
  void singleLeafRootIsTheHashedLeaf() {
    MithrilAvk.Party p = new MithrilAvk.Party(vk(0x11), 500L);
    MithrilAvk.Avk avk = MithrilAvk.build(List.of(p));
    assertArrayEquals(hashLeaf(p), avk.root(), "n=1 root = Blake2b256(leaf)");
    assertEquals(500L, avk.totalStake());
    assertEquals(1, avk.nrLeaves());
  }

  @Test
  void twoLeafRootIsHashOfTheTwoLeafHashesInStakeOrder() {
    MithrilAvk.Party a = new MithrilAvk.Party(vk(0x22), 900L); // higher stake -> second
    MithrilAvk.Party b = new MithrilAvk.Party(vk(0x11), 100L); // lower stake  -> first
    MithrilAvk.Avk avk = MithrilAvk.build(List.of(a, b)); // deliberately out of order
    assertArrayEquals(combine(hashLeaf(b), hashLeaf(a)), avk.root(), "leaves sorted by stake asc");
    assertEquals(1000L, avk.totalStake());
    assertEquals(0, MithrilAvk.signerIndex(avk, b.vk96()), "lower-stake party is signer_index 0");
    assertEquals(1, MithrilAvk.signerIndex(avk, a.vk96()));
  }

  @Test
  void threeLeafRootMatchesTheHeapLayoutWithAbsentSiblingZero() {
    // Equal stake => tie-break by vk bytes ascending: 0x11 < 0x22 < 0x33.
    MithrilAvk.Party p0 = new MithrilAvk.Party(vk(0x11), 10L);
    MithrilAvk.Party p1 = new MithrilAvk.Party(vk(0x22), 10L);
    MithrilAvk.Party p2 = new MithrilAvk.Party(vk(0x33), 10L);
    MithrilAvk.Avk avk = MithrilAvk.build(List.of(p2, p0, p1));
    // numNodes=6, leaves at 3,4,5; node2 = B(leaf2 ‖ z); node1 = B(leaf0 ‖ leaf1); root = B(node1 ‖
    // node2).
    byte[] z = Blake2b.hash256(new byte[] {0});
    byte[] node1 = combine(hashLeaf(p0), hashLeaf(p1));
    byte[] node2 = combine(hashLeaf(p2), z);
    assertArrayEquals(combine(node1, node2), avk.root());
    assertEquals(2, MithrilAvk.signerIndex(avk, p2.vk96()), "0x33 is last in vk order");
  }

  // ---- cross-check every single-leaf path against the proven verifier -------

  @Test
  void everySingleLeafPathVerifiesAgainstMithrilMerkle() {
    for (int n : new int[] {1, 2, 3, 4, 5, 7, 8, 9}) {
      List<MithrilAvk.Party> parties = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        // Distinct stakes so the canonical order is a clean permutation.
        parties.add(new MithrilAvk.Party(vk(i + 1), (i + 1) * 1000L));
      }
      MithrilAvk.Avk avk = MithrilAvk.build(parties);
      for (int leaf = 0; leaf < n; leaf++) {
        List<byte[]> path = MithrilAvk.singleLeafPath(avk, leaf);
        boolean ok =
            MithrilMerkle.verifyBatchMembership(
                avk.root(), n, List.of(avk.ordered().get(leaf).leafBytes()), path, List.of(leaf));
        assertTrue(
            ok, "leaf " + leaf + " of a " + n + "-leaf AVK must verify against MithrilMerkle");
      }
    }
  }

  @Test
  void tamperedLeafFailsTheProvenVerifier() {
    List<MithrilAvk.Party> parties =
        List.of(
            new MithrilAvk.Party(vk(1), 1000L),
            new MithrilAvk.Party(vk(2), 2000L),
            new MithrilAvk.Party(vk(3), 3000L));
    MithrilAvk.Avk avk = MithrilAvk.build(parties);
    byte[] wrongLeaf = avk.ordered().get(0).leafBytes();
    wrongLeaf[0] ^= 0x01;
    assertTrue(
        !MithrilMerkle.verifyBatchMembership(
            avk.root(), 3, List.of(wrongLeaf), MithrilAvk.singleLeafPath(avk, 0), List.of(0)),
        "a tampered leaf must not verify under the real root");
  }
}
