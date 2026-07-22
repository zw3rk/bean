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

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Pure, in-memory divergence analysis over a {@link ChainDag} — the core of {@code
 * NetworkForkMain}'s {@code diverge} subcommand. No I/O: every method here takes an already-built
 * {@link ChainDag} (plus the snapshot's raw {@link ChainBlock} list for {@link #analyzeAll} and
 * {@link #offSpineTips}, since {@link ChainDag} exposes hash-membership/spine queries but not full
 * enumeration) and answers WHERE two branches split and WHY, using only blocks already inside the
 * fetched window.
 *
 * <p>"Why" is deliberately header-level: {@link #analyze} classifies a {@link BattleKind} from the
 * two branches' first post-ancestor {@code slot} alone. A real tx-content diff would need a {@code
 * BlockFetch} — out of scope by design (see {@code
 * lode/plan/network-fork-visibility-and-adoption.md} Phase 3's scoping finding).
 */
public final class DivergenceAnalyzer {

  private DivergenceAnalyzer() {}

  /**
   * Deterministic ordering for {@link #offSpineTips}'s result, so {@code diverge --net} in auto
   * mode prints divergences in a stable order regardless of the oracle's block ordering — mirrors
   * {@link ChainDag}'s own best-tip tie-break (height, then slot, then hash).
   */
  private static final Comparator<ChainBlock> TIP_ORDER =
      Comparator.comparingLong(ChainBlock::blockNo)
          .thenComparingLong(ChainBlock::slot)
          .thenComparing(ChainBlock::hash);

  /**
   * Analyses the divergence between two tips: finds their common ancestor via {@link
   * ChainDag#commonAncestor(String, String)}, walks each tip back to (excluding) that ancestor to
   * build its {@link BranchInfo}, and classifies the split via each branch's first post-ancestor
   * slot.
   *
   * @return empty iff {@code hashA} and {@code hashB} share no common ancestor within {@code dag}'s
   *     window — including either hash being entirely unknown to the DAG
   */
  public static Optional<Divergence> analyze(ChainDag dag, String hashA, String hashB) {
    Objects.requireNonNull(dag, "dag");
    Objects.requireNonNull(hashA, "hashA");
    Objects.requireNonNull(hashB, "hashB");

    Optional<String> ancestorHash = dag.commonAncestor(hashA, hashB);
    if (ancestorHash.isEmpty()) {
      return Optional.empty();
    }
    // commonAncestor only ever returns a hash both walks actually visited, and a walk only visits
    // hashes present in the DAG (ChainDag#walkBack) — so this lookup always succeeds.
    ChainBlock anchor = dag.block(ancestorHash.get()).orElseThrow();

    BranchInfo branchA = branchInfo(dag, hashA, anchor.hash());
    BranchInfo branchB = branchInfo(dag, hashB, anchor.hash());
    BattleKind battle = battleKind(branchA, branchB);

    return Optional.of(
        new Divergence(anchor.hash(), anchor.blockNo(), anchor.slot(), branchA, branchB, battle));
  }

  /**
   * Auto-detects every divergence in the window: each {@link #offSpineTips} entry, analysed against
   * {@link ChainDag#bestTip()} (the canonical spine's own tip). A tip whose walk back never rejoins
   * the spine within the window (an off-spine branch rooted outside it) is silently dropped —
   * {@link #analyze} returns empty for that pair, which is not a divergence with a knowable fork
   * point.
   *
   * @return empty iff the DAG has no blocks, or every observed block sits on one spine
   */
  public static List<Divergence> analyzeAll(ChainDag dag, List<ChainBlock> blocks) {
    Objects.requireNonNull(dag, "dag");
    Objects.requireNonNull(blocks, "blocks");
    Optional<ChainBlock> spineTip = dag.bestTip();
    if (spineTip.isEmpty()) {
      return List.of();
    }
    List<Divergence> out = new ArrayList<>();
    for (ChainBlock tip : offSpineTips(dag, blocks)) {
      analyze(dag, spineTip.get().hash(), tip.hash()).ifPresent(out::add);
    }
    return List.copyOf(out);
  }

  /**
   * Every off-spine "branch tip" in {@code blocks}: a block that is (1) not on {@link
   * ChainDag#canonicalSpine()}, (2) whose {@link ChainBlock#prevHash()} resolves to a block present
   * in the window — a genuine in-window competitor, not a block dangling off the window's edge —
   * and (3) is not itself referenced as another block's {@code prevHash} — i.e. nothing in the
   * window extends it further, so it is the TIP of its off-spine branch rather than an interior
   * block (avoids reporting one divergence per block of a multi-block losing branch).
   *
   * <p>Result order is deterministic (see {@link #TIP_ORDER}), independent of {@code blocks}'
   * incoming order.
   */
  public static List<ChainBlock> offSpineTips(ChainDag dag, List<ChainBlock> blocks) {
    Objects.requireNonNull(dag, "dag");
    Objects.requireNonNull(blocks, "blocks");

    Set<String> referencedAsParent = new HashSet<>();
    for (ChainBlock b : blocks) {
      referencedAsParent.add(b.prevHash());
    }

    List<ChainBlock> tips = new ArrayList<>();
    for (ChainBlock b : blocks) {
      if (dag.onSpine(b.hash())) {
        continue;
      }
      if (dag.block(b.prevHash()).isEmpty()) {
        continue;
      }
      if (referencedAsParent.contains(b.hash())) {
        continue;
      }
      tips.add(b);
    }
    tips.sort(TIP_ORDER);
    return List.copyOf(tips);
  }

  /**
   * Walks {@code tipHash} back via {@code prevHash} to (excluding) {@code anchorHash}, summarising
   * the branch. Bounded and cycle-safe, mirroring {@link ChainDag}'s own walk: a hash outside the
   * window, or a repeat, simply stops the walk rather than throwing.
   */
  private static BranchInfo branchInfo(ChainDag dag, String tipHash, String anchorHash) {
    // Walk tip → ancestor (exclusive), collecting newest-first, then reverse into chain order
    // (the ancestor's immediate child first, the tip last) — the order poolIds/firstSlot need.
    List<ChainBlock> path = new ArrayList<>();
    Set<String> visited = new HashSet<>();
    String cursor = tipHash;
    while (cursor != null && !cursor.equals(anchorHash)) {
      Optional<ChainBlock> b = dag.block(cursor);
      if (b.isEmpty() || !visited.add(cursor)) {
        break;
      }
      path.add(b.get());
      cursor = b.get().prevHash();
    }
    Collections.reverse(path);

    long tipBlockNo = dag.block(tipHash).map(ChainBlock::blockNo).orElse(-1L);
    LinkedHashSet<String> poolIds = new LinkedHashSet<>();
    long totalBodySize = 0L;
    for (ChainBlock b : path) {
      poolIds.add(b.poolId());
      totalBodySize += b.bodySize();
    }
    long firstSlotAfterAnchor = path.isEmpty() ? -1L : path.get(0).slot();

    return new BranchInfo(
        tipHash,
        tipBlockNo,
        path.size(),
        List.copyOf(poolIds),
        totalBodySize,
        firstSlotAfterAnchor);
  }

  /**
   * {@link BattleKind#UNKNOWN} if either branch has no block after the anchor; else {@link
   * BattleKind#SLOT_BATTLE} on an equal first-post-anchor slot, else {@link
   * BattleKind#HEIGHT_RACE}.
   */
  private static BattleKind battleKind(BranchInfo a, BranchInfo b) {
    if (a.firstSlotAfterAnchor() < 0 || b.firstSlotAfterAnchor() < 0) {
      return BattleKind.UNKNOWN;
    }
    return a.firstSlotAfterAnchor() == b.firstSlotAfterAnchor()
        ? BattleKind.SLOT_BATTLE
        : BattleKind.HEIGHT_RACE;
  }
}
