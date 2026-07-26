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
package com.zw3rk.bean.node.forkoracle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * TDD for {@link DivergenceAnalyzer} — the pure, unit-testable core behind {@code
 * NetworkForkMain}'s {@code diverge} subcommand. Every fixture here is HAND-CRAFTED (no live-data
 * dependency), per CLAUDE.md's synthetic-ground-truth preference: {@link #analyze} and {@link
 * DivergenceAnalyzer#offSpineTips} are ordinary pure functions over a {@link ChainDag}, so the
 * expected output is trivially hand-computable — mirrors {@code ChainDagTest}'s fixture style
 * ({@code block(hash, prevHash, blockNo, slot)}, extended here with a pool id + body size since the
 * divergence analysis needs both).
 */
final class DivergenceAnalyzerTest {

  private static ChainBlock block(
      String hash, String prevHash, long blockNo, long slot, String poolId, long bodySize) {
    return new ChainBlock(hash, prevHash, slot, blockNo, poolId, 0L, 1, bodySize, "", "");
  }

  // ---------------------------------------------------------------------------------------------
  // A clean slot battle: shared anchor, two 1-block branches, same first-post-anchor slot.
  // ---------------------------------------------------------------------------------------------

  @Test
  void oneBlockBranchesWithTheSameFirstSlotIsASlotBattle() {
    ChainBlock root = block("root", "genesis", 1, 100, "poolRoot", 0L);
    ChainBlock a1 = block("a1", "root", 2, 110, "poolA", 500L);
    ChainBlock b1 = block("b1", "root", 2, 110, "poolB", 600L); // same slot as a1 — a collision
    ChainDag dag = ChainDag.of(List.of(root, a1, b1));

    Optional<Divergence> result = DivergenceAnalyzer.analyze(dag, "a1", "b1");

    assertTrue(result.isPresent());
    Divergence d = result.orElseThrow();
    assertEquals("root", d.anchorHash());
    assertEquals(1L, d.anchorBlockNo());
    assertEquals(100L, d.anchorSlot());
    assertEquals(BattleKind.SLOT_BATTLE, d.battle());

    assertEquals("a1", d.branchA().tipHash());
    assertEquals(2L, d.branchA().tipBlockNo());
    assertEquals(1, d.branchA().lengthFromAnchor());
    assertEquals(List.of("poolA"), d.branchA().poolIds());
    assertEquals(500L, d.branchA().totalBodySize());
    assertEquals(110L, d.branchA().firstSlotAfterAnchor());

    assertEquals("b1", d.branchB().tipHash());
    assertEquals(2L, d.branchB().tipBlockNo());
    assertEquals(1, d.branchB().lengthFromAnchor());
    assertEquals(List.of("poolB"), d.branchB().poolIds());
    assertEquals(600L, d.branchB().totalBodySize());
    assertEquals(110L, d.branchB().firstSlotAfterAnchor());
  }

  // ---------------------------------------------------------------------------------------------
  // A height race: different branch lengths, different first-post-anchor slots.
  // ---------------------------------------------------------------------------------------------

  @Test
  void differentLengthBranchesWithDifferentFirstSlotIsAHeightRace() {
    ChainBlock root = block("root", "genesis", 1, 100, "poolRoot", 0L);
    ChainBlock a1 = block("a1", "root", 2, 110, "poolA", 400L);
    ChainBlock b1 = block("b1", "root", 2, 111, "poolB1", 300L); // different slot than a1
    ChainBlock b2 = block("b2", "b1", 3, 130, "poolB2", 350L);
    ChainDag dag = ChainDag.of(List.of(root, a1, b1, b2));

    Divergence d = DivergenceAnalyzer.analyze(dag, "a1", "b2").orElseThrow();

    assertEquals(BattleKind.HEIGHT_RACE, d.battle());
    assertEquals(1, d.branchA().lengthFromAnchor());
    assertEquals(110L, d.branchA().firstSlotAfterAnchor());
    assertEquals(2, d.branchB().lengthFromAnchor());
    assertEquals(111L, d.branchB().firstSlotAfterAnchor());
    assertEquals(List.of("poolB1", "poolB2"), d.branchB().poolIds());
    assertEquals(650L, d.branchB().totalBodySize());
  }

  // ---------------------------------------------------------------------------------------------
  // No common ancestor within the window.
  // ---------------------------------------------------------------------------------------------

  @Test
  void disjointTipsHaveNoCommonAncestor() {
    ChainBlock a1 = block("a1", "outside-a", 1, 100, "poolA", 100L);
    ChainBlock b1 = block("b1", "outside-b", 1, 100, "poolB", 100L);
    ChainDag dag = ChainDag.of(List.of(a1, b1));

    assertEquals(Optional.empty(), DivergenceAnalyzer.analyze(dag, "a1", "b1"));
  }

  @Test
  void unknownHashesHaveNoCommonAncestor() {
    ChainBlock root = block("root", "genesis", 1, 100, "poolRoot", 0L);
    ChainDag dag = ChainDag.of(List.of(root));

    assertEquals(Optional.empty(), DivergenceAnalyzer.analyze(dag, "root", "nowhere"));
  }

  // ---------------------------------------------------------------------------------------------
  // Deeper branches: poolIds collected in chain order, totalBodySize summed, dedup on repeat pool.
  // ---------------------------------------------------------------------------------------------

  @Test
  void deeperBranchesCollectPoolIdsInOrderAndSumBodySize() {
    ChainBlock root = block("root", "genesis", 5, 500, "poolRoot", 0L);
    ChainBlock a1 = block("a1", "root", 6, 510, "p1", 100L);
    ChainBlock a2 = block("a2", "a1", 7, 520, "p2", 200L);
    ChainBlock b1 = block("b1", "root", 6, 505, "p3", 150L);
    ChainBlock b2 = block("b2", "b1", 7, 515, "p4", 250L);
    ChainBlock b3 = block("b3", "b2", 8, 525, "p3", 300L); // p3 forges again — dedup expected
    ChainDag dag = ChainDag.of(List.of(root, a1, a2, b1, b2, b3));

    Divergence d = DivergenceAnalyzer.analyze(dag, "a2", "b3").orElseThrow();

    assertEquals(2, d.branchA().lengthFromAnchor());
    assertEquals(List.of("p1", "p2"), d.branchA().poolIds());
    assertEquals(300L, d.branchA().totalBodySize());
    assertEquals(510L, d.branchA().firstSlotAfterAnchor());

    assertEquals(3, d.branchB().lengthFromAnchor());
    // p3 forged b1 AND b3 — distinct pool ids, in first-occurrence chain order.
    assertEquals(List.of("p3", "p4"), d.branchB().poolIds());
    assertEquals(700L, d.branchB().totalBodySize());
    assertEquals(505L, d.branchB().firstSlotAfterAnchor());

    assertEquals(BattleKind.HEIGHT_RACE, d.battle());
  }

  // ---------------------------------------------------------------------------------------------
  // A tip that IS the ancestor — nothing minted on that side ⇒ UNKNOWN battle.
  // ---------------------------------------------------------------------------------------------

  @Test
  void aTipEqualToTheAncestorHasZeroLengthAndUnknownBattle() {
    ChainBlock root = block("root", "genesis", 1, 100, "poolRoot", 0L);
    ChainBlock a1 = block("a1", "root", 2, 110, "poolA", 400L);
    ChainDag dag = ChainDag.of(List.of(root, a1));

    // "root" vs "a1": the common ancestor of root-and-a1 is root itself (a1's own ancestor walk
    // passes through root). So branch "root" has zero blocks after the anchor.
    Divergence d = DivergenceAnalyzer.analyze(dag, "root", "a1").orElseThrow();

    assertEquals("root", d.anchorHash());
    assertEquals(0, d.branchA().lengthFromAnchor());
    assertEquals(List.of(), d.branchA().poolIds());
    assertEquals(0L, d.branchA().totalBodySize());
    assertEquals(-1L, d.branchA().firstSlotAfterAnchor());
    assertEquals(1, d.branchB().lengthFromAnchor());
    assertEquals(BattleKind.UNKNOWN, d.battle());
  }

  // ---------------------------------------------------------------------------------------------
  // offSpineTips — the auto-mode divergence scanner's building block.
  // ---------------------------------------------------------------------------------------------

  @Test
  void offSpineTipsIsEmptyOnALinearChain() {
    ChainBlock b1 = block("h1", "h0", 1, 100, "p", 0L);
    ChainBlock b2 = block("h2", "h1", 2, 110, "p", 0L);
    ChainDag dag = ChainDag.of(List.of(b1, b2));

    assertEquals(List.of(), DivergenceAnalyzer.offSpineTips(dag, List.of(b1, b2)));
  }

  @Test
  void offSpineTipsFindsTheSingleLoserBranchTip() {
    ChainBlock root = block("root", "genesis", 1, 100, "p", 0L);
    ChainBlock winner = block("winner", "root", 2, 110, "pw", 0L);
    ChainBlock loser = block("loser", "root", 2, 105, "pl", 0L); // same blockNo, lower slot
    List<ChainBlock> all = List.of(root, winner, loser);
    ChainDag dag = ChainDag.of(all);

    assertEquals(List.of(loser), DivergenceAnalyzer.offSpineTips(dag, all));
  }

  @Test
  void offSpineTipsGroupsAMultiBlockOffSpineBranchIntoOnlyItsTip() {
    ChainBlock root = block("root", "genesis", 1, 100, "p", 0L);
    // The winning branch runs 3 blocks deep; the losing branch runs 2 — both off winner's spine
    // except "root". loser2 must be the ONLY reported tip (loser1 has a child in-window).
    ChainBlock w1 = block("w1", "root", 2, 110, "pw", 0L);
    ChainBlock w2 = block("w2", "w1", 3, 120, "pw", 0L);
    ChainBlock w3 = block("w3", "w2", 4, 130, "pw", 0L);
    ChainBlock loser1 = block("loser1", "root", 2, 111, "pl", 0L);
    ChainBlock loser2 = block("loser2", "loser1", 3, 121, "pl", 0L);
    List<ChainBlock> all = List.of(root, w1, w2, w3, loser1, loser2);
    ChainDag dag = ChainDag.of(all);

    assertEquals(List.of(loser2), DivergenceAnalyzer.offSpineTips(dag, all));
  }

  // ---------------------------------------------------------------------------------------------
  // analyzeAll — the auto-mode entry point: one Divergence per off-spine tip vs the canonical
  // spine.
  // ---------------------------------------------------------------------------------------------

  @Test
  void analyzeAllIsEmptyWhenNoForksAreInTheWindow() {
    ChainBlock b1 = block("h1", "h0", 1, 100, "p", 0L);
    ChainBlock b2 = block("h2", "h1", 2, 110, "p", 0L);
    ChainDag dag = ChainDag.of(List.of(b1, b2));

    assertEquals(List.of(), DivergenceAnalyzer.analyzeAll(dag, List.of(b1, b2)));
  }

  @Test
  void analyzeAllReportsOneDivergencePerOffSpineTip() {
    ChainBlock root = block("root", "genesis", 1, 100, "p", 0L);
    ChainBlock winner = block("winner", "root", 2, 110, "pw", 0L);
    ChainBlock loserX = block("loserX", "root", 2, 105, "px", 50L);
    ChainBlock loserY = block("loserY", "root", 2, 106, "py", 60L);
    List<ChainBlock> all = List.of(root, winner, loserX, loserY);
    ChainDag dag = ChainDag.of(all);

    List<Divergence> divergences = DivergenceAnalyzer.analyzeAll(dag, all);

    assertEquals(2, divergences.size());
    for (Divergence d : divergences) {
      assertEquals("root", d.anchorHash());
      assertEquals("winner", d.branchA().tipHash());
    }
    assertTrue(divergences.stream().anyMatch(d -> d.branchB().tipHash().equals("loserX")));
    assertTrue(divergences.stream().anyMatch(d -> d.branchB().tipHash().equals("loserY")));
  }
}
