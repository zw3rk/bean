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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.mithril.MithrilStmVerifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Builds the Mithril STM <b>aggregate verification key</b> (AVK) Merkle root over an epoch's
 * registered signer set — the produce-side counterpart to {@link MithrilMerkle} (which verifies a
 * batch path against this root on the consume side). The root binds the single signature: a signer
 * signs {@code protocolMessageHash ‖ avkRoot}, so the AVK must be built <b>exactly</b> as every
 * other signer and the aggregator build it, or the signature is over the wrong preimage.
 *
 * <h2>Source-cited construction (mithril-stm @ e5f3c86b)</h2>
 *
 * <ul>
 *   <li><b>Leaf order</b> — registered parties are held in a {@code
 *       BTreeSet<ClosedRegistrationEntry>} whose {@code Ord} is {@code
 *       stake.cmp(other.stake).then(vk.cmp(other.vk))} ({@code
 *       key_registration/closed_registration_entry.rs}), i.e. ascending stake, then ascending
 *       verification-key bytes. {@code signer_index} is the party's position in that order ({@code
 *       get_signer_index_for_registration}).
 *   <li><b>Leaf bytes</b> — {@code MerkleTreeConcatenationLeaf::to_bytes} = {@code vk(96) ‖
 *       stake.to_be_bytes()(8)} ({@code membership_commitment/merkle_tree/leaf.rs}) — the same
 *       104-byte leaf {@link MithrilStmVerifier} feeds the verifier.
 *   <li><b>Tree</b> — {@code MerkleTree::new} ({@code merkle_tree/tree.rs}): a heap array of {@code
 *       n + nextPow2(n) − 1} nodes, leaves at {@code [leafOff, leafOff+n)} where {@code leafOff =
 *       nextPow2(n) − 1}, each leaf hashed {@code Blake2b-256(leafBytes)}; internal node {@code i =
 *       Blake2b-256(child(2i+1) ‖ child(2i+2))} with an absent child filled by {@code z =
 *       Blake2b-256([0])}. The root is {@code nodes[0]}.
 * </ul>
 *
 * This mirrors {@link MithrilMerkle}'s verify-side assumptions (absent sibling {@code
 * Blake2b-256([0])}, {@code vk96 ‖ stake_be64} leaves) exactly, and is cross-checked against that
 * live-validated verifier: {@link #singleLeafPath} produces a proof {@code MithrilMerkle} accepts.
 */
final class MithrilAvk {

  private MithrilAvk() {}

  /** A registered signer's Merkle leaf inputs: its 96-byte concatenation vk and its stake. */
  record Party(byte[] vk96, long stake) {
    Party {
      if (vk96.length != 96) {
        throw new IllegalArgumentException("concatenation verification key must be 96 bytes");
      }
      if (stake < 0) {
        throw new IllegalArgumentException("stake must be non-negative");
      }
      vk96 = vk96.clone();
    }

    /** The 104-byte Merkle leaf: {@code vk(96) ‖ stake.to_be_bytes()(8)}. */
    byte[] leafBytes() {
      byte[] out = new byte[104];
      System.arraycopy(vk96, 0, out, 0, 96);
      for (int i = 0; i < 8; i++) {
        out[103 - i] = (byte) (stake >>> (8 * i));
      }
      return out;
    }
  }

  /**
   * The built AVK: the Merkle {@code root} (32 bytes), the {@code totalStake}, the leaf count, and
   * the parties in canonical (stake, vk) order — {@code ordered.get(i)} is the party at {@code
   * signer_index i}.
   */
  record Avk(byte[] root, long totalStake, int nrLeaves, List<Party> ordered, byte[][] nodes) {}

  /**
   * Canonical (stake asc, then vk asc) ordering of a signer set, matching mithril-stm's {@code
   * ClosedRegistrationEntry::cmp}.
   */
  static Comparator<Party> canonicalOrder() {
    return Comparator.<Party>comparingLong(Party::stake)
        .thenComparing(p -> p.vk96(), MithrilAvk::compareUnsigned);
  }

  /** Build the AVK over {@code parties} (any order in; sorted canonically inside). */
  static Avk build(List<Party> parties) {
    if (parties.isEmpty()) {
      throw new IllegalArgumentException("cannot build an AVK over an empty signer set");
    }
    List<Party> ordered = new ArrayList<>(parties);
    ordered.sort(canonicalOrder());

    long totalStake = 0;
    for (Party p : ordered) {
      totalStake = Math.addExact(totalStake, p.stake());
    }

    int n = ordered.size();
    int nextPow2 = nextPowerOfTwo(n);
    int numNodes = n + nextPow2 - 1;
    int leafOff = numNodes - n; // = nextPow2 - 1
    byte[][] nodes = new byte[numNodes][];
    byte[] z = Blake2b.hash256(new byte[] {0});

    for (int i = 0; i < n; i++) {
      nodes[leafOff + i] = Blake2b.hash256(ordered.get(i).leafBytes());
    }
    for (int i = leafOff - 1; i >= 0; i--) {
      byte[] left = (2 * i + 1) < numNodes ? nodes[2 * i + 1] : z;
      byte[] right = (2 * i + 2) < numNodes ? nodes[2 * i + 2] : z;
      nodes[i] = hashNode(left, right);
    }
    return new Avk(nodes[0].clone(), totalStake, n, List.copyOf(ordered), nodes);
  }

  /**
   * The {@code signer_index} of {@code ownVk96} in the canonical order — its leaf position, which
   * the single-signature carries so the aggregator can locate the signer's leaf.
   *
   * @throws IllegalArgumentException if the key is not in the ordered set
   */
  static int signerIndex(Avk avk, byte[] ownVk96) {
    List<Party> ordered = avk.ordered();
    for (int i = 0; i < ordered.size(); i++) {
      if (Arrays.equals(ordered.get(i).vk96(), ownVk96)) {
        return i;
      }
    }
    throw new IllegalArgumentException("own verification key is not in the registered signer set");
  }

  /**
   * The Merkle proof (sibling hashes, bottom-up) for a single leaf {@code i} — in the exact order
   * {@link MithrilMerkle#verifyBatchMembership} consumes them (a sibling out of range is
   * <em>omitted</em> because the verifier substitutes {@code Blake2b-256([0])} itself). Lets the
   * produce-side tree be cross-checked against the live-validated verify side.
   */
  static List<byte[]> singleLeafPath(Avk avk, int leaf) {
    byte[][] nodes = avk.nodes();
    int numNodes = nodes.length;
    int leafOff = numNodes - avk.nrLeaves();
    List<byte[]> path = new ArrayList<>();
    int node = leafOff + leaf;
    while (node > 0) {
      int sibling = (node & 1) == 0 ? node - 1 : node + 1; // even = right child, odd = left child
      if (sibling < numNodes) {
        path.add(nodes[sibling].clone());
      }
      node = (node - 1) >> 1;
    }
    return path;
  }

  private static byte[] hashNode(byte[] left, byte[] right) {
    byte[] both = new byte[left.length + right.length];
    System.arraycopy(left, 0, both, 0, left.length);
    System.arraycopy(right, 0, both, left.length, right.length);
    return Blake2b.hash256(both);
  }

  /**
   * Rust {@code usize::next_power_of_two} (smallest power of two ≥ n; {@code next_power_of_two(1) =
   * 1}).
   */
  private static int nextPowerOfTwo(int n) {
    int p = Integer.highestOneBit(n);
    return p == n ? n : p << 1;
  }

  /** Unsigned lexicographic byte comparison (blst's compressed key ordering). */
  private static int compareUnsigned(byte[] a, byte[] b) {
    int len = Math.min(a.length, b.length);
    for (int i = 0; i < len; i++) {
      int cmp = Integer.compare(a[i] & 0xFF, b[i] & 0xFF);
      if (cmp != 0) {
        return cmp;
      }
    }
    return Integer.compare(a.length, b.length);
  }
}
