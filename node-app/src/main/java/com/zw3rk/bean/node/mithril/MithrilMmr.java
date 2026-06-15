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
 */
public final class MithrilMmr {

  private MithrilMmr() {}

  /** A peak: its height (0 = leaf) and node bytes. */
  private record Peak(int height, byte[] node) {}

  /**
   * The MMR root (32 bytes) over the ordered leaf node-bytes.
   *
   * @param leaves the leaf node bytes, in MMR insertion order (for cardano-database: the digest hex
   *     strings ordered by immutable-file number then {@code .chunk < .primary < .secondary})
   */
  public static byte[] computeRoot(List<byte[]> leaves) {
    if (leaves.isEmpty()) {
      throw new IllegalArgumentException("MMR root of zero leaves is undefined");
    }
    // Append leaves, merging equal-height right-most peaks (the existing peak is the LEFT child).
    Deque<Peak> peaks = new ArrayDeque<>();
    for (byte[] leaf : leaves) {
      Peak cur = new Peak(0, leaf);
      while (!peaks.isEmpty() && peaks.peekLast().height() == cur.height()) {
        Peak left = peaks.removeLast();
        cur = new Peak(cur.height() + 1, Blake2s.hash256(left.node(), cur.node()));
      }
      peaks.addLast(cur);
    }
    if (peaks.size() == 1) {
      return peaks.peekFirst().node();
    }
    // Bag the peaks (left-to-right list) by folding the two right-most as merge(right, left).
    Deque<byte[]> bag = new ArrayDeque<>();
    for (Peak p : peaks) {
      bag.addLast(p.node());
    }
    while (bag.size() > 1) {
      byte[] right = bag.removeLast();
      byte[] left = bag.removeLast();
      bag.addLast(Blake2s.hash256(right, left));
    }
    return bag.removeLast();
  }
}
