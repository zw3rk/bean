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
package com.zw3rk.bean.sentry.forktracker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.forktracker.BlockDag.Branch;
import com.zw3rk.bean.sentry.forktracker.BlockDag.ForkResolution;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class BlockDagTest {

  private static byte[] h(int b) {
    byte[] out = new byte[32];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static String hex(int b) {
    return String.format("%02x", b).repeat(32);
  }

  @Test
  void secondChildOfAParentIsAFork() {
    BlockDag dag = new BlockDag("preview");
    byte[] parent = h(0x01);
    assertTrue(dag.addHeader(h(0x0A), parent, 100, 10).isEmpty(), "first child: no fork yet");

    Optional<ForkEvent> fork = dag.addHeader(h(0x0B), parent, 100, 10);
    assertTrue(fork.isPresent(), "a second distinct child of the same parent is a fork");
    assertEquals("preview", fork.get().network());
    assertEquals("fork_created", fork.get().kind());
    assertEquals("01".repeat(32), fork.get().anchorHash());
    assertEquals(2, fork.get().related().size());

    assertTrue(dag.addHeader(h(0x0C), parent, 100, 10).isEmpty(), "the fork is reported once");
  }

  @Test
  void duplicateSightingsAndGenesisDoNotFork() {
    BlockDag dag = new BlockDag("preview");
    byte[] parent = h(0x01);
    dag.addHeader(h(0x0A), parent, 100, 10);
    assertTrue(
        dag.addHeader(h(0x0A), parent, 100, 10).isEmpty(),
        "re-sighting the same block is not a fork");

    // Two genesis successors (empty parent) are not a fork.
    BlockDag genesis = new BlockDag("preview");
    genesis.addHeader(h(0x0A), new byte[0], 1, 0);
    assertTrue(genesis.addHeader(h(0x0B), new byte[0], 1, 0).isEmpty());
  }

  // ── winner/loser resolution (design §C.2) ──────────────────────────────────────────────────────

  @Test
  void unresolvedBelowSettleDepth() {
    // anchor 0x01 → two children A,B. A extends by one more block; B stops. With settle depth 3 the
    // winning lead (1) is still below K, so the fork is UNRESOLVED.
    BlockDag dag = new BlockDag("preview");
    byte[] anchor = h(0x01);
    dag.addHeader(h(0x0A), anchor, 100, 10); // branch A tip-1
    dag.addHeader(h(0x0B), anchor, 100, 10); // branch B tip
    dag.addHeader(h(0x1A), h(0x0A), 101, 11); // branch A tip-2 (lead = 1)

    List<ForkResolution> res = dag.resolveForks(3);
    assertEquals(1, res.size());
    assertFalse(res.get(0).resolved(), "lead of 1 < K(3) → unresolved");
  }

  @Test
  void resolvedWhenWinnerExtendsPastSettleDepth() {
    // Same anchor; branch A keeps extending to a lead of 3 (>= K). A wins, B loses.
    BlockDag dag = new BlockDag("preview");
    byte[] anchor = h(0x01);
    dag.addHeader(h(0x0A), anchor, 100, 10); // A1
    dag.addHeader(h(0x0B), anchor, 100, 10); // B1 (loser tip)
    dag.addHeader(h(0x1A), h(0x0A), 101, 11); // A2
    dag.addHeader(h(0x2A), h(0x1A), 102, 12); // A3
    dag.addHeader(h(0x3A), h(0x2A), 103, 13); // A4 — A's chain is 4 long, B's 1; lead = 3 == K

    List<ForkResolution> res = dag.resolveForks(3);
    assertEquals(1, res.size());
    ForkResolution fr = res.get(0);
    assertTrue(fr.resolved(), "winner leads by K(3) → resolved");
    assertEquals(hex(0x01), fr.anchorHash());

    Branch winner = fr.winner().orElseThrow();
    assertEquals(hex(0x3A), winner.tipHash(), "the furthest-ahead tip wins");
    assertEquals(4, winner.lengthBlocks());
    assertEquals(1, fr.losers().size());
    assertEquals(hex(0x0B), fr.losers().get(0).tipHash());
    // The loser branch's blocks are the orphaned set.
    assertEquals(List.of(hex(0x0B)), fr.losers().get(0).blockHashes());
  }

  @Test
  void rollbackCorroboratesAndShortensTheSettleGate() {
    // Branch A leads by only 1 block — below K=2, so it would normally be UNRESOLVED. But a
    // RollBackward off branch B's tip is direct evidence B lost, which corroborates and resolves
    // the fork in A's favour even though the lead has not reached K.
    BlockDag dag = new BlockDag("preview");
    byte[] anchor = h(0x01);
    dag.addHeader(h(0x0A), anchor, 100, 10); // A1
    dag.addHeader(h(0x0B), anchor, 100, 10); // B tip (loser)
    dag.addHeader(h(0x1A), h(0x0A), 101, 11); // A2 — A leads by 1
    // A peer rolled back off B's tip (0x0B).
    dag.recordRollback(hex(0x0B));

    List<ForkResolution> res = dag.resolveForks(2);
    assertEquals(1, res.size());
    ForkResolution fr = res.get(0);
    assertTrue(fr.resolved(), "lead 1 < K(2) but a rollback off B corroborates → resolved");
    assertEquals(hex(0x1A), fr.winner().orElseThrow().tipHash());
    assertEquals(hex(0x0B), fr.losers().get(0).tipHash());
  }

  @Test
  void zeroLeadRollbackAloneDoesNotResolve() {
    // A single sparse-vantage rollback off one competing tip, with NO DAG-depth lead, must NOT
    // resolve the fork — we lack depth evidence that the other branch actually extended.
    BlockDag dag = new BlockDag("preview");
    byte[] anchor = h(0x01);
    dag.addHeader(h(0x0A), anchor, 100, 10);
    dag.addHeader(h(0x0B), anchor, 100, 10);
    dag.recordRollback(hex(0x0B));

    List<ForkResolution> res = dag.resolveForks(2);
    assertEquals(1, res.size());
    assertFalse(res.get(0).resolved(), "zero lead + lone rollback → still undecided");
  }

  @Test
  void winnerBranchHashesAreTheFullDescendantChain() {
    BlockDag dag = new BlockDag("preview");
    byte[] anchor = h(0x01);
    dag.addHeader(h(0x0A), anchor, 100, 10);
    dag.addHeader(h(0x0B), anchor, 100, 10);
    dag.addHeader(h(0x1A), h(0x0A), 101, 11);
    dag.addHeader(h(0x2A), h(0x1A), 102, 12);

    ForkResolution fr = dag.resolveForks(2).get(0);
    Branch winner = fr.winner().orElseThrow();
    assertEquals(List.of(hex(0x0A), hex(0x1A), hex(0x2A)), winner.blockHashes());
  }

  @Test
  void canonicalChainFollowsTheLongerBranchAndOmitsTheLoser() {
    BlockDag dag = new BlockDag("preview");
    // root 01 → 02 ; fork at 02: loser 09 (block_no 3) vs winner 03 → 04 (block_no 4).
    dag.addHeader(h(0x01), h(0x00), 1, 1); // prevHash 00 is unobserved ⇒ 01 is the root
    dag.addHeader(h(0x02), h(0x01), 2, 2);
    dag.addHeader(h(0x09), h(0x02), 3, 3); // loser tip
    dag.addHeader(h(0x03), h(0x02), 3, 3); // winner branch start
    dag.addHeader(h(0x04), h(0x03), 4, 4); // winner tip (furthest ahead)

    List<String> chain = dag.canonicalChain().stream().map(BlockDag.Node::hash).toList();
    assertEquals(List.of(hex(0x01), hex(0x02), hex(0x03), hex(0x04)), chain);
    assertFalse(
        chain.contains(hex(0x09)), "the shorter (loser) branch is not on the canonical chain");
  }

  @Test
  void rolledBackTipIsExcludedFromTheCanonicalChain() {
    // Two competing branches both reach block_no 4: A (…→04) and B (…→06). 04 sorts first by hash,
    // so WITHOUT a rollback the canonical tip is 04. A peer rewinds off 04 ⇒ it lost ⇒ the live tip
    // 06 wins instead, demonstrating the rolled-back tip is excluded.
    BlockDag dag = new BlockDag("preview");
    dag.addHeader(h(0x01), h(0x00), 1, 1);
    dag.addHeader(h(0x02), h(0x01), 2, 2);
    dag.addHeader(h(0x03), h(0x02), 3, 3); // branch A
    dag.addHeader(h(0x04), h(0x03), 4, 4); // branch A tip (block_no 4)
    dag.addHeader(h(0x05), h(0x02), 3, 3); // branch B
    dag.addHeader(h(0x06), h(0x05), 4, 4); // branch B tip (block_no 4)
    dag.recordRollback(hex(0x04)); // a peer rewound off A's tip ⇒ A lost

    List<String> chain = dag.canonicalChain().stream().map(BlockDag.Node::hash).toList();
    assertEquals(hex(0x06), chain.get(chain.size() - 1), "the live (non-rolled-back) tip wins");
    assertEquals(List.of(hex(0x01), hex(0x02), hex(0x05), hex(0x06)), chain);
    assertFalse(chain.contains(hex(0x04)), "the rolled-back tip is excluded");
  }

  @Test
  void canonicalChainIsEmptyWithNoHeaders() {
    assertTrue(new BlockDag("preview").canonicalChain().isEmpty());
  }

  // ── window pruning (bounds the DAG as the append-only feed grows without limit) #52
  // ─────────────

  @Test
  void maxSlotReportsTheGreatestObservedSlot() {
    BlockDag dag = new BlockDag("preview");
    assertEquals(Long.MIN_VALUE, dag.maxSlot(), "empty DAG has no max slot");
    dag.addHeader(h(0x0A), h(0x00), 100, 10);
    dag.addHeader(h(0x0B), h(0x0A), 205, 11);
    dag.addHeader(h(0x0C), h(0x0A), 150, 11);
    assertEquals(205, dag.maxSlot());
  }

  @Test
  void pruneBelowDropsAncientBlocksButKeepsRecentForkAnchors() {
    // An ancient linear prefix (slots 1..3) then a recent fork at slot 100 (anchor) with two
    // children at 101. Pruning below 100 must drop the ancient prefix yet KEEP the fork anchor +
    // both children (an in-window block's direct parent is retained), so the fork still resolves.
    BlockDag dag = new BlockDag("preview");
    dag.addHeader(h(0x01), h(0x00), 1, 1);
    dag.addHeader(h(0x02), h(0x01), 2, 2);
    dag.addHeader(h(0x03), h(0x02), 3, 3); // ancient tip (anchor of the recent fork)
    dag.addHeader(h(0x0A), h(0x03), 100, 4); // recent: anchor 0x03 gains competing children
    dag.addHeader(h(0x0B), h(0x03), 100, 4);
    dag.addHeader(h(0x1A), h(0x0A), 101, 5); // branch A extends
    dag.addHeader(h(0x2A), h(0x1A), 102, 6);

    assertEquals(7, dag.size());
    dag.pruneBelow(100); // keep slot ≥ 100 plus their direct parents (the anchor 0x03 at slot 3)

    // 0x01, 0x02 are gone; 0x03 (anchor, slot 3) is retained as the parent of in-window children.
    assertEquals(5, dag.size(), "ancient 0x01/0x02 pruned; anchor + recent kept");

    // The recent fork still resolves with the winner spanning the kept in-window blocks.
    List<ForkResolution> res = dag.resolveForks(2);
    assertEquals(1, res.size());
    ForkResolution fr = res.get(0);
    assertTrue(fr.resolved(), "the recent fork is intact after pruning and resolves");
    assertEquals(hex(0x03), fr.anchorHash(), "the anchor one block below the floor is preserved");
    assertEquals(hex(0x2A), fr.winner().orElseThrow().tipHash());
    assertEquals(hex(0x0B), fr.losers().get(0).tipHash());
  }

  @Test
  void pruneBelowForgetsRolledBackTipsThatAgedOut() {
    BlockDag dag = new BlockDag("preview");
    dag.addHeader(h(0x0A), h(0x00), 5, 1); // ancient tip
    dag.addHeader(h(0x0B), h(0x00), 200, 1); // recent, unrelated
    dag.recordRollback(hex(0x0A)); // a rollback off the ancient tip

    dag.pruneBelow(100); // 0x0A (slot 5) ages out
    assertEquals(1, dag.size());
    // The ancient rolled-back tip is forgotten (it can no longer corroborate any live fork), so the
    // rolledBackTips set stays bounded to the window.
    assertTrue(dag.resolveForks(2).isEmpty(), "no forks remain");
  }
}
