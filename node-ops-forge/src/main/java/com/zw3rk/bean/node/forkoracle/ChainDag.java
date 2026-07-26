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
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * A pure, in-memory prev-hash DAG over a {@link ChainSnapshot}'s {@link ChainBlock}s — no I/O.
 * Built once via {@link #of(List)} from {@link ChainSnapshot#blocks()}; every query is bounded to
 * that fetch's window (the oracle's {@code minutes} parameter), <b>not</b> the whole chain — a hash
 * outside the window is simply unknown to this DAG, and the canonical spine stops the moment it
 * walks off the window's edge.
 *
 * <p>Immutable: the best tip and the canonical spine are computed once at construction and never
 * change, so an instance is trivially safe to share across threads.
 */
public final class ChainDag {

  /**
   * Deterministic "best tip" ordering: highest {@link ChainBlock#blockNo()} wins; ties broken by
   * the higher {@link ChainBlock#slot()}, then by the lexicographically greater hash — so two
   * equally-tall, equally-fresh siblings still resolve to one tip without relying on map iteration
   * order.
   */
  private static final Comparator<ChainBlock> BEST_TIP_ORDER =
      Comparator.comparingLong(ChainBlock::blockNo)
          .thenComparingLong(ChainBlock::slot)
          .thenComparing(ChainBlock::hash);

  private final Map<String, ChainBlock> byHash;
  private final Optional<ChainBlock> bestTip;
  private final Set<String> canonicalSpine;

  private ChainDag(
      Map<String, ChainBlock> byHash, Optional<ChainBlock> bestTip, Set<String> canonicalSpine) {
    this.byHash = byHash;
    this.bestTip = bestTip;
    this.canonicalSpine = canonicalSpine;
  }

  /**
   * Builds a DAG from a snapshot's blocks. A duplicate hash (should not happen on a well-formed
   * response) keeps the last occurrence, matching {@link
   * com.zw3rk.bean.commons.json.BoundedJson}'s last-wins-on-conflict spirit for tolerant
   * parsing of an external feed.
   */
  public static ChainDag of(List<ChainBlock> blocks) {
    Objects.requireNonNull(blocks, "blocks");
    Map<String, ChainBlock> byHash = new LinkedHashMap<>();
    for (ChainBlock b : blocks) {
      byHash.put(b.hash(), b);
    }
    Map<String, ChainBlock> frozen = Map.copyOf(byHash);
    Optional<ChainBlock> tip = frozen.values().stream().max(BEST_TIP_ORDER);
    return new ChainDag(frozen, tip, computeSpine(frozen, tip));
  }

  /** The block with hash {@code hash}, if it is within this DAG's window. */
  public Optional<ChainBlock> block(String hash) {
    return Optional.ofNullable(byHash.get(hash));
  }

  /**
   * The block with the highest {@link ChainBlock#blockNo()} in the window (see {@link
   * #BEST_TIP_ORDER} for the tie-break rule); empty iff the DAG has no blocks.
   */
  public Optional<ChainBlock> bestTip() {
    return bestTip;
  }

  /** {@code bestTip().blockNo()}, or {@code -1} if the DAG is empty. */
  public long bestBlockNo() {
    return bestTip.map(ChainBlock::blockNo).orElse(-1L);
  }

  /**
   * The set of block hashes on the canonical chain: {@link #bestTip()} walked backward via {@link
   * ChainBlock#prevHash()} until a predecessor falls outside the window. Empty iff the DAG has no
   * blocks.
   */
  public Set<String> canonicalSpine() {
    return canonicalSpine;
  }

  /** Whether {@code hash} is on {@link #canonicalSpine()}. */
  public boolean onSpine(String hash) {
    return canonicalSpine.contains(hash);
  }

  /**
   * The nearest common ancestor of {@code hashA} and {@code hashB}, found by walking each back via
   * {@link ChainBlock#prevHash()} and returning the first hash shared by both walks. Bounded to the
   * window: if the two walks never intersect before running off the window's edge, returns empty.
   * If {@code hashA} equals {@code hashB}, returns that hash.
   */
  public Optional<String> commonAncestor(String hashA, String hashB) {
    List<String> chainA = walkBack(hashA);
    Set<String> seenInA = new HashSet<>(chainA);
    for (String h : walkBack(hashB)) {
      if (seenInA.contains(h)) {
        return Optional.of(h);
      }
    }
    return Optional.empty();
  }

  /**
   * Walk {@code start} back via prevHash, stopping the moment a hash falls outside the window
   * (mirrors {@link #computeSpine} — same "bounded by the window" rule for both). Cycle-safe. A
   * {@code start} that is itself outside the window yields an empty path.
   */
  private List<String> walkBack(String start) {
    List<String> path = new ArrayList<>();
    Set<String> visited = new HashSet<>();
    String cursor = start;
    while (cursor != null && byHash.containsKey(cursor) && visited.add(cursor)) {
      path.add(cursor);
      cursor = byHash.get(cursor).prevHash();
    }
    return path;
  }

  private static Set<String> computeSpine(
      Map<String, ChainBlock> byHash, Optional<ChainBlock> tip) {
    if (tip.isEmpty()) {
      return Set.of();
    }
    LinkedHashSet<String> spine = new LinkedHashSet<>();
    String cursor = tip.get().hash();
    // Stop when the next hop falls outside the window (not in byHash) or on a repeat (cycle
    // guard — a well-formed feed never cycles, but the walk must terminate regardless).
    while (cursor != null && byHash.containsKey(cursor) && spine.add(cursor)) {
      cursor = byHash.get(cursor).prevHash();
    }
    return Set.copyOf(spine);
  }
}
