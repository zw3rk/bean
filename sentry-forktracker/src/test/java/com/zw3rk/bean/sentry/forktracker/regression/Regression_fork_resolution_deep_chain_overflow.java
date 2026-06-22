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
package com.zw3rk.bean.sentry.forktracker.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.forktracker.BlockDag;
import com.zw3rk.bean.sentry.forktracker.BlockDag.ForkResolution;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression: {@link BlockDag#resolveForks} must not overflow the JVM stack — nor degrade to O(L²)
 * — on a long descendant chain.
 *
 * <p>The original {@code deepestReachableBlockNo} recursed over the whole descendant subtree, and
 * was re-invoked at every step of the winner walk ({@code longestDescendantChain}) with no
 * memoization. A fork child's descendant chain on a live network runs to thousands of blocks — the
 * fork-tracker rebuilds the DAG from the <em>whole</em> event feed with no pruning — so on a real
 * feed the recursion overflowed the stack and the walk ran in O(L²). This is reachable with
 * ordinary (non-adversarial) input: a long linear chain of sequential headers.
 *
 * <p>(Note: {@code childrenOf} is structurally a <em>forest</em> — {@code addHeader} dedups by the
 * block's own hash and only ever links a parent to a brand-new child, so each block has exactly one
 * parent and a prev-hash cycle cannot form. The bug is depth, not cycles.)
 *
 * <p>Fix: iterative + memoized reach computation. This test fails (stack overflow) against the
 * pre-fix code and passes after.
 */
final class Regression_fork_resolution_deep_chain_overflow {

  /**
   * A distinct 32-byte hash for an int id (the {@code h(int)} in BlockDagTest only spans 0..255).
   */
  private static byte[] hash(int id) {
    byte[] out = new byte[32];
    out[0] = (byte) (id >>> 24);
    out[1] = (byte) (id >>> 16);
    out[2] = (byte) (id >>> 8);
    out[3] = (byte) id;
    return out;
  }

  private static String hex(int id) {
    return java.util.HexFormat.of().formatHex(hash(id));
  }

  /**
   * Anchor 0 forks into a one-block loser (id 1) and a {@code DEPTH}-block winner chain (ids 2…). A
   * recursive {@code deepestReachableBlockNo} blows the stack well before this depth; the iterative
   * one resolves and picks the deep chain. 50k comfortably exceeds the default ~10–20k frame limit
   * and, pre-fix, also makes the O(L²) walk catastrophic — the @Timeout guards both.
   */
  @Test
  @Timeout(30)
  void deepLinearChainResolvesWithoutStackOverflow() {
    final int depth = 50_000;
    BlockDag dag = new BlockDag("preview");
    byte[] anchor = hash(0);
    dag.addHeader(hash(1), anchor, 100, 10); // loser tip (block_no 10)

    // Winner chain: id 2 (block_no 11) … id depth+1, each extending the previous.
    byte[] prev = anchor;
    long blockNo = 11;
    for (int id = 2; id <= depth + 1; id++) {
      dag.addHeader(hash(id), prev, 100L + (id - 1), blockNo++);
      prev = hash(id);
    }

    List<ForkResolution> res = dag.resolveForks(3);
    assertEquals(1, res.size(), "one fork at the anchor");
    ForkResolution fr = res.get(0);
    assertTrue(fr.resolved(), "a 50k-block lead is far past K → resolved");
    assertEquals(hex(depth + 1), fr.winner().orElseThrow().tipHash(), "the deep chain wins");
    assertEquals(depth, fr.winner().orElseThrow().lengthBlocks(), "winner spans the whole chain");
    assertEquals(1, fr.losers().size());
    assertEquals(hex(1), fr.losers().get(0).tipHash());
  }

  /**
   * A branch that itself sub-forks: the winner walk must descend the sub-branch whose subtree
   * reaches the highest block_no, not merely the first child. This locks in that the memoized reach
   * still drives the same depth-greedy choice after the iterative rewrite.
   */
  @Test
  @Timeout(30)
  void subForkPicksTheDeeperSubBranch() {
    BlockDag dag = new BlockDag("preview");
    byte[] anchor = hash(0);
    dag.addHeader(hash(1), anchor, 100, 10); // branch A root
    dag.addHeader(hash(2), anchor, 100, 10); // branch B (short loser)

    // Branch A sub-forks at id 1: a shallow sub-branch (id 3, stops) and a deep one (ids 4→5→6).
    dag.addHeader(hash(3), hash(1), 101, 11); // shallow sub-branch tip (block_no 11)
    dag.addHeader(hash(4), hash(1), 101, 11); // deep sub-branch
    dag.addHeader(hash(5), hash(4), 102, 12);
    dag.addHeader(hash(6), hash(5), 103, 13); // deep sub-branch tip (block_no 13)

    ForkResolution fr = dag.resolveForks(2).get(0);
    assertTrue(fr.resolved(), "A leads B by ≥ K");
    assertEquals(
        hex(6), fr.winner().orElseThrow().tipHash(), "walk descends the deeper sub-branch");
    assertEquals(
        List.of(hex(1), hex(4), hex(5), hex(6)),
        fr.winner().orElseThrow().blockHashes(),
        "winner path follows the deepest descendants");
  }
}
