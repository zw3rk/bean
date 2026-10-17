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
package com.zw3rk.bean.diagnostics.mithril;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilMerkle} batch-path verify. Validated self-containedly by porting upstream's tree
 * build ({@code merkle_tree/tree.rs} {@code new}) and Octopus batch-path generation ({@code
 * compute_merkle_tree_batch_path}) as test scaffolding, generating valid {@code (root, leaves,
 * values, indices)} tuples that the production verify must accept — and tampered ones it must
 * reject — across leaf counts that are and are not powers of two.
 */
final class MithrilMerkleTest {

  // ---- scaffolding: faithful ports of the upstream tree build + path generation ----

  private static int nextPow2(int n) {
    return Integer.highestOneBit(n) == n ? n : Integer.highestOneBit(n) << 1;
  }

  private static byte[] node(byte[] l, byte[] r) {
    byte[] b = new byte[l.length + r.length];
    System.arraycopy(l, 0, b, 0, l.length);
    System.arraycopy(r, 0, b, l.length, r.length);
    return Blake2b.hash256(b);
  }

  /** Build the full node array (nodes[0] = root); leaves are the 104-byte (pk‖stake) blobs. */
  private static byte[][] build(List<byte[]> leaves) {
    int n = leaves.size();
    int numNodes = n + nextPow2(n) - 1;
    byte[][] nodes = new byte[numNodes][];
    byte[] z = Blake2b.hash256(new byte[] {0});
    for (int i = 0; i < n; i++) {
      nodes[numNodes - n + i] = Blake2b.hash256(leaves.get(i));
    }
    for (int i = numNodes - n - 1; i >= 0; i--) {
      byte[] left = 2 * i + 1 < numNodes ? nodes[2 * i + 1] : z;
      byte[] right = 2 * i + 2 < numNodes ? nodes[2 * i + 2] : z;
      nodes[i] = node(left, right);
    }
    return nodes;
  }

  /** Octopus batch-path generation: the proof values for a sorted set of leaf indices. */
  private static List<byte[]> batchPathValues(byte[][] nodes, int nrLeaves, List<Integer> sorted) {
    int numNodes = nodes.length;
    int np2 = nextPow2(nrLeaves);
    List<byte[]> proof = new ArrayList<>();
    int[] ordered = sorted.stream().mapToInt(i -> i + np2 - 1).toArray();
    int idx = ordered[0];
    while (idx > 0) {
      List<Integer> next = new ArrayList<>();
      idx = (idx - 1) >> 1;
      int i = 0;
      while (i < ordered.length) {
        next.add((ordered[i] - 1) >> 1);
        int sibling = (ordered[i] & 1) == 1 ? ordered[i] + 1 : ordered[i] - 1;
        if (i < ordered.length - 1 && ordered[i + 1] == sibling) {
          i++; // sibling also in the batch — no proof value
        } else if (sibling < numNodes) {
          proof.add(nodes[sibling]);
        } // else: padding (sibling beyond the tree) — verify uses Blake2b256([0])
        i++;
      }
      ordered = next.stream().mapToInt(Integer::intValue).toArray();
    }
    return proof;
  }

  private static byte[] leaf(Random rng) {
    byte[] b = new byte[104]; // pk(96) ‖ stake_be64(8)
    rng.nextBytes(b);
    return b;
  }

  // ---- tests ----

  @Test
  void verifiesGeneratedBatchPathsAcrossLeafCounts() {
    Random rng = new Random(0x3E11L);
    for (int nrLeaves = 1; nrLeaves <= 33; nrLeaves++) {
      List<byte[]> leaves = new ArrayList<>();
      for (int i = 0; i < nrLeaves; i++) {
        leaves.add(leaf(rng));
      }
      byte[][] nodes = build(leaves);
      byte[] root = nodes[0];

      // A few sorted subsets: all, the first, the last, and a random spread.
      List<List<Integer>> subsets = new ArrayList<>();
      List<Integer> all = new ArrayList<>();
      for (int i = 0; i < nrLeaves; i++) {
        all.add(i);
      }
      subsets.add(all);
      subsets.add(List.of(0));
      subsets.add(List.of(nrLeaves - 1));
      if (nrLeaves >= 4) {
        subsets.add(List.of(0, nrLeaves / 2, nrLeaves - 1));
      }

      for (List<Integer> idxs : subsets) {
        List<byte[]> subLeaves = new ArrayList<>();
        for (int i : idxs) {
          subLeaves.add(leaves.get(i));
        }
        List<byte[]> values = batchPathValues(nodes, nrLeaves, idxs);
        assertTrue(
            MithrilMerkle.verifyBatchMembership(root, nrLeaves, subLeaves, values, idxs),
            "valid batch path must verify (nrLeaves=" + nrLeaves + ", indices=" + idxs + ")");
      }
    }
  }

  @Test
  void rejectsTamperedLeaf() {
    Random rng = new Random(7);
    List<byte[]> leaves = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      leaves.add(leaf(rng));
    }
    byte[][] nodes = build(leaves);
    List<Integer> idxs = List.of(1, 4, 6);
    List<byte[]> values = batchPathValues(nodes, 8, idxs);

    List<byte[]> tampered = new ArrayList<>();
    for (int i : idxs) {
      tampered.add(leaves.get(i).clone());
    }
    tampered.get(0)[3] ^= 0x01; // flip a bit in a proven leaf

    assertFalse(
        MithrilMerkle.verifyBatchMembership(nodes[0], 8, tampered, values, idxs),
        "a tampered leaf must not verify");
  }

  @Test
  void rejectsWrongRootAndUnsortedIndices() {
    Random rng = new Random(11);
    List<byte[]> leaves = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      leaves.add(leaf(rng));
    }
    byte[][] nodes = build(leaves);
    List<Integer> idxs = List.of(0, 2, 5);
    List<byte[]> values = batchPathValues(nodes, 6, idxs);
    List<byte[]> sub = new ArrayList<>();
    for (int i : idxs) {
      sub.add(leaves.get(i));
    }

    byte[] wrongRoot = nodes[0].clone();
    wrongRoot[0] ^= 0x01;
    assertFalse(MithrilMerkle.verifyBatchMembership(wrongRoot, 6, sub, values, idxs), "wrong root");

    assertFalse(
        MithrilMerkle.verifyBatchMembership(nodes[0], 6, sub, values, List.of(5, 2, 0)),
        "unsorted indices must be rejected");
  }

  @Test
  void rejectsDuplicateOrOutOfBoundsIndicesAndTrailingProofValues() {
    Random rng = new Random(23);
    byte[] leaf0 = leaf(rng);
    byte[] leaf1 = leaf(rng);
    byte[][] nodes2 = build(List.of(leaf0, leaf1));

    // Negative index -1 in a 2-leaf tree must be rejected (must not map to root node 0).
    assertFalse(
        MithrilMerkle.verifyBatchMembership(
            Blake2b.hash256(leaf0), 2, List.of(leaf0), List.of(), List.of(-1)),
        "negative leaf index must be rejected");

    // Index >= nrLeaves must be rejected.
    assertFalse(
        MithrilMerkle.verifyBatchMembership(nodes2[0], 2, List.of(leaf0), List.of(), List.of(2)),
        "leaf index >= nrLeaves must be rejected");

    // Duplicate indices must be rejected.
    assertFalse(
        MithrilMerkle.verifyBatchMembership(
            nodes2[0], 2, List.of(leaf0, leaf0), List.of(Blake2b.hash256(leaf1)), List.of(0, 0)),
        "duplicate leaf indices must be rejected");

    // nrLeaves out of bounds (<= 0 or > 1 << 20) must be rejected.
    assertFalse(
        MithrilMerkle.verifyBatchMembership(nodes2[0], 0, List.of(leaf0), List.of(), List.of(0)));
    assertFalse(
        MithrilMerkle.verifyBatchMembership(
            nodes2[0], (1 << 20) + 1, List.of(leaf0), List.of(), List.of(0)));

    // Unconsumed trailing proof values in queue must be rejected.
    byte[][] nodes1 = build(List.of(leaf0));
    assertFalse(
        MithrilMerkle.verifyBatchMembership(
            nodes1[0], 1, List.of(leaf0), List.of(new byte[32]), List.of(0)),
        "trailing unconsumed proof values must be rejected");
  }
}
