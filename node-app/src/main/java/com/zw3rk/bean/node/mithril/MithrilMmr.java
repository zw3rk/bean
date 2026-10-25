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

import com.zw3rk.bean.crypto.Blake2s;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * The Mithril Merkle Mountain Range (MMR) root — the tree behind {@code
 * cardano_database_merkle_root}. Faithful to upstream {@code mithril-merkle-tree} ({@code MKTree}
 * over {@code ckb-merkle-mountain-range} v0.6.1, {@code MergeMKTreeNode}):
 *
 * <ul>
 *   <li><b>Leaf node bytes</b> are taken verbatim — for the cardano-database tree each leaf is the
 *       ASCII/UTF-8 of an immutable file's {@code lowercase_hex(SHA-256(file bytes))} digest string
 *       (the string is <i>not</i> re-hashed at insertion; it is only hashed when combined).
 *   <li><b>Node combine</b> = {@code Blake2s256(left ‖ right)} (NOT Blake2b; left first).
 *   <li><b>Tree</b> is an MMR, not a balanced binary tree: leaves form perfect-binary "mountains"
 *       whose peaks are then <i>bagged</i> right-to-left. So the layout/padding for any
 *       non-power-of-two leaf count differs from a duplicate-last-leaf binary tree — matching the
 *       MMR is mandatory for byte-identical roots (locked by the {@code golden-1..5} test vector).
 * </ul>
 *
 * <p>Build (append-only): each leaf is a height-0 peak; whenever the two right-most peaks share a
 * height they merge into the next height (the older/left peak is the left child). At the end, if a
 * single peak remains it is the root; otherwise the peaks (left-to-right) are bagged by repeatedly
 * folding the two right-most as {@code merge(right, left)} — ckb's {@code bag_rhs_peaks}.
 *
 * <p><b>Public incremental seam (round-2 architect decision item 5, plan §8).</b> {@link #Peak} and
 * {@link #appendLeaves} / {@link #bag} are the same build-then-bag primitives {@link #computeRoot}
 * itself is built from, exposed so {@link TxRangeRootStore} (master-MMR peaks persisted across
 * restarts, continued with a volatile tail) and {@code ImmutableDigestCache}'s incremental trio
 * digester (append one newly-sealed chunk's three leaves to an already-built peak list, never
 * re-fold the whole history) share one merge/bag implementation instead of each re-deriving its own
 * copy — carried over from S0 round 4's MithrilMmr-ownership gap (no S1 workstream owned it) and
 * closed here before S1 starts, per the supervisor's own framing of that gap.
 */
public final class MithrilMmr {

  private MithrilMmr() {}

  /**
   * A peak: its height (0 = leaf) and node bytes. Public (round-2 architect decision item 5, plan
   * §8) so a caller can hold an MMR's peak list across calls — e.g. {@link TxRangeRootStore}
   * persisting it in a checkpoint, or an incremental digester appending one chunk's leaves at a
   * time — without re-building from the full leaf history on every call.
   *
   * @param height 0 for a leaf, incremented by one each time two equal-height peaks merge
   * @param node this peak's node bytes — at height 0, a raw leaf, whatever length the caller's own
   *     leaf is for the tree being built (REVIEW round-2 Low — corrected: that length is a per-tree
   *     choice, not a fixed 32-or-64 alternative). The per-range {@code MKTree} {@link
   *     TxRangeRootStore} builds over a single block range's transactions uses 64-byte ASCII
   *     tx-hash-hex leaves (the single-leaf case, round-2 item 1); the <em>master</em> MMR whose
   *     peaks {@link TxRangeRootStore} persists across restarts, and the CDB digest MMR, both
   *     always use 32-byte {@link Blake2s} digest leaves — see {@link TxRangeRootStore.Peak}'s own
   *     Javadoc for that distinction. At any height ≥ 1 a node is always exactly 32 bytes (a {@link
   *     Blake2s} digest), since every merge produces one
   */
  public record Peak(int height, byte[] node) {

    public Peak {
      if (height < 0) {
        throw new IllegalArgumentException("peak height must be non-negative: " + height);
      }
      if (node == null || node.length == 0) {
        throw new IllegalArgumentException("peak node must be non-empty");
      }
      node = node.clone(); // byte[]-copy rule: a record must not alias its caller's array
    }

    /**
     * Value equality over {@code node} via {@link java.util.Arrays#equals(byte[], byte[])} (the
     * record's default would compare it by reference, per the byte[]-copy rule).
     */
    @Override
    public boolean equals(Object o) {
      return o instanceof Peak p && height == p.height && java.util.Arrays.equals(node, p.node);
    }

    @Override
    public int hashCode() {
      return 31 * Integer.hashCode(height) + java.util.Arrays.hashCode(node);
    }

    @Override
    public String toString() {
      return "Peak[height=" + height + ", node=" + java.util.HexFormat.of().formatHex(node) + "]";
    }
  }

  /**
   * Append {@code leaves} (in MMR insertion order) onto an already-built peak list, merging
   * equal-height right-most peaks exactly as {@link #computeRoot}'s own build loop does (the
   * existing peak is always the LEFT child of a merge). Pass {@link List#of()} to start a fresh MMR
   * from nothing — {@code appendLeaves(List.of(), leaves)} then {@link #bag} reproduces {@link
   * #computeRoot(List)} exactly. The returned list is the new peak stack, left-to-right by
   * <b>strictly descending</b> height (REVIEW round-2 Low — corrected: an MMR's peaks are tallest
   * first, e.g. 3 leaves → heights {@code [1, 0]}, never ascending); it is safe to pass straight
   * back in as {@code peaks} for a later call (the incremental use this method exists for).
   *
   * @param peaks the current peak stack, left-to-right (empty for a fresh MMR)
   * @param leaves the new leaf node-bytes to append, in order
   */
  public static List<Peak> appendLeaves(List<Peak> peaks, List<byte[]> leaves) {
    // R5-S3-19: primitive peak-stack arrays — transient leaf/merged nodes never construct a Peak
    // (which clones) and merged nodes never clone a byte[]; new Peaks are built only for the
    // surviving new peaks at the end. heights[i]/nodes[i] is the stack below top.
    Peak[] origPeaks = peaks.toArray(new Peak[0]);
    int[] heights = new int[origPeaks.length + leaves.size()];
    byte[][] nodes = new byte[origPeaks.length + leaves.size()][];
    int top = 0;
    for (Peak p : origPeaks) {
      heights[top] = p.height();
      nodes[top] = p.node();
      top++;
    }
    for (byte[] leaf : leaves) {
      int height = 0;
      byte[] node = leaf;
      while (top > 0 && heights[top - 1] == height) {
        top--;
        // Release the merged peak now: its bytes are folded into the parent hash, and keeping the
        // reference would pin the whole subtree until the peaks list is replaced.
        byte[] left = nodes[top];
        nodes[top] = null;
        node = Blake2s.hash256(left, node);
        height++;
      }
      heights[top] = height;
      nodes[top] = node;
      top++;
    }
    List<Peak> out = new ArrayList<>(top);
    for (int i = 0; i < top; i++) {
      out.add(new Peak(heights[i], nodes[i]));
    }
    return List.copyOf(out);
  }

  /**
   * Bag a peak list (left-to-right, as {@link #appendLeaves} returns it) into one root: a single
   * peak is returned as-is (no merge step — this is the v2 "raw single leaf" case when {@code
   * peaks} came from exactly one leaf, {@link TxRangeRootStore} round-2 item 1); otherwise the
   * peaks are folded by repeatedly combining the two right-most as {@code merge(right, left)} —
   * ckb's {@code bag_rhs_peaks}, operands swapped from the node-merge order above.
   *
   * @throws IllegalArgumentException if {@code peaks} is empty (an MMR root of zero leaves is
   *     undefined, matching {@link #computeRoot}'s own empty-input check)
   */
  public static byte[] bag(List<Peak> peaks) {
    if (peaks.isEmpty()) {
      throw new IllegalArgumentException("cannot bag zero peaks — MMR root is undefined");
    }
    if (peaks.size() == 1) {
      return peaks.get(0).node();
    }
    Deque<byte[]> bagDeque = new ArrayDeque<>();
    for (Peak p : peaks) {
      bagDeque.addLast(p.node());
    }
    while (bagDeque.size() > 1) {
      byte[] right = bagDeque.removeLast();
      byte[] left = bagDeque.removeLast();
      bagDeque.addLast(Blake2s.hash256(right, left));
    }
    return bagDeque.removeLast();
  }

  /**
   * The MMR root (32 bytes, or — v2 single-leaf case — the raw leaf's own length) over the ordered
   * leaf node-bytes. Built from {@link #appendLeaves} + {@link #bag} (round-2 architect decision
   * item 5): {@code bag(appendLeaves(List.of(), leaves))}.
   *
   * @param leaves the leaf node bytes, in MMR insertion order (for cardano-database: the digest hex
   *     strings ordered by immutable-file number then {@code .chunk < .primary < .secondary})
   */
  public static byte[] computeRoot(List<byte[]> leaves) {
    if (leaves.isEmpty()) {
      throw new IllegalArgumentException("MMR root of zero leaves is undefined");
    }
    return bag(appendLeaves(List.of(), leaves));
  }
}
