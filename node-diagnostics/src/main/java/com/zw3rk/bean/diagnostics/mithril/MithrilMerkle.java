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

import com.zw3rk.bean.crypto.Blake2b;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

/**
 * The Mithril AVK Merkle-tree batch-path membership verify (mithril-stm {@code
 * membership_commitment/merkle_tree/commitment.rs} {@code
 * verify_leaves_membership_from_batch_path}). The aggregate verification key commits to the
 * registered {@code (pk, stake)} parties as a Merkle tree (Blake2b-256); the aggregate signature
 * carries a compressed batch path proving its signers' leaves are in that tree.
 *
 * <p>Heap layout (node {@code i}'s children are {@code 2i+1, 2i+2}); {@code n} leaves sit at nodes
 * {@code nextPow2(n)−1 .. nextPow2(n)−1+n−1}; a leaf hash is {@code Blake2b-256(leafBytes)} where
 * leaf bytes = {@code pk(96) ‖ stake_be64(8)}; an absent right sibling is {@code Blake2b-256([0])}.
 */
public final class MithrilMerkle {

  private MithrilMerkle() {}

  /**
   * Verify that {@code leafBytes} (each {@code pk96 ‖ stake_be8}, in ascending {@code indices}
   * order) are committed under {@code root} via the batch {@code values}. {@code indices} are the
   * leaf positions [0, nrLeaves); they MUST be sorted ascending (upstream rejects otherwise).
   */
  public static boolean verifyBatchMembership(
      byte[] root,
      int nrLeaves,
      List<byte[]> leafBytes,
      List<byte[]> values,
      List<Integer> indices) {
    if (nrLeaves <= 0 || nrLeaves > (1 << 20)) {
      return false;
    }
    if (leafBytes.size() != indices.size() || indices.isEmpty()) {
      return false;
    }
    for (int i = 0; i < indices.size(); i++) {
      int idx = indices.get(i);
      if (idx < 0 || idx >= nrLeaves || (i > 0 && indices.get(i - 1) >= idx)) {
        return false; // indices must be in [0, nrLeaves) and strictly ascending (no duplicates)
      }
    }
    int nextPow2 =
        Integer.highestOneBit(nrLeaves) == nrLeaves
            ? nrLeaves
            : Integer.highestOneBit(nrLeaves) << 1;
    int nrNodes = nrLeaves + nextPow2 - 1;

    // Map leaf indices to node positions and hash the leaves.
    int[] ordered = new int[indices.size()];
    for (int i = 0; i < indices.size(); i++) {
      ordered[i] = indices.get(i) + nextPow2 - 1;
    }
    List<byte[]> leaves = new ArrayList<>(leafBytes.size());
    for (byte[] lb : leafBytes) {
      leaves.add(Blake2b.hash256(lb));
    }
    Deque<byte[]> queue = new ArrayDeque<>(values); // proof values, consumed front-to-back
    byte[] zero = Blake2b.hash256(new byte[] {0});

    // R5-S3-17: reuse the two index buffers across tree levels instead of allocating
    // Arrays.copyOf(newIndices, newCount) per level; only the live prefix [0, orderedLen) is valid.
    int orderedLen = ordered.length;
    int[] nextOrdered = new int[orderedLen];
    int idx = ordered[0];
    while (idx > 0) {
      List<byte[]> newHashes = new ArrayList<>(orderedLen);
      int newCount = 0;
      idx = parent(idx);
      int i = 0;
      while (i < orderedLen) {
        nextOrdered[newCount++] = parent(ordered[i]);
        if ((ordered[i] & 1) == 0) {
          // even node = right child: its left sibling comes from the proof values.
          if (queue.isEmpty()) {
            return false;
          }
          newHashes.add(hashNode(queue.removeFirst(), leaves.get(i)));
        } else {
          int sibling = ordered[i] + 1; // left child: right sibling
          if (i < orderedLen - 1 && ordered[i + 1] == sibling) {
            newHashes.add(hashNode(leaves.get(i), leaves.get(i + 1)));
            i++;
          } else if (sibling < nrNodes) {
            if (queue.isEmpty()) {
              return false;
            }
            newHashes.add(hashNode(leaves.get(i), queue.removeFirst()));
          } else {
            newHashes.add(hashNode(leaves.get(i), zero));
          }
        }
        i++;
      }
      leaves = newHashes;
      int[] swap = ordered;
      ordered = nextOrdered;
      nextOrdered = swap;
      orderedLen = newCount;
    }
    return queue.isEmpty() && leaves.size() == 1 && Arrays.equals(leaves.get(0), root);
  }

  private static byte[] hashNode(byte[] left, byte[] right) {
    byte[] both = new byte[left.length + right.length];
    System.arraycopy(left, 0, both, 0, left.length);
    System.arraycopy(right, 0, both, left.length, right.length);
    return Blake2b.hash256(both);
  }

  private static int parent(int i) {
    return (i - 1) >> 1;
  }
}
