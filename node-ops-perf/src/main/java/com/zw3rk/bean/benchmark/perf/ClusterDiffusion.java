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
package com.zw3rk.bean.benchmark.perf;

import com.zw3rk.bean.observability.Cdf;
import com.zw3rk.bean.observability.jfr.BeanEventNames;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import jdk.jfr.consumer.RecordedEvent;

/**
 * {@code bean-perf cluster} — the cross-host block-diffusion analysis, bean's answer to "what
 * fraction of the network adopted each block within Δt?" (lode/plan/live-performance-framework.md
 * §6 D10). It ingests one {@code .jfr} per node, groups the {@code bean.block.Adopted} events by
 * block hash, and — anchoring each block on its <b>earliest</b> adoption across the cluster (a
 * self-contained zero needing no slot-time, only loosely-synced clocks) — reports the per-block
 * time to reach 50% and 100% of the nodes, plus fork/slot-battle incidence.
 */
public final class ClusterDiffusion {

  private ClusterDiffusion() {}

  static final String ADOPTED = BeanEventNames.BLOCK_ADOPTED;

  /**
   * One block's adoption times across the cluster (one {@link Instant} per node that adopted it).
   */
  public record BlockDiffusion(String hash, long slot, List<Instant> adoptions) {

    Instant anchor() {
      return adoptions.stream().min(Comparator.naturalOrder()).orElse(null);
    }

    /** Adoption offsets (ns from the earliest adopter), ascending. */
    List<Long> offsetsNs() {
      Instant a = anchor();
      return adoptions.stream().map(x -> Duration.between(a, x).toNanos()).sorted().toList();
    }

    /**
     * The ns offset by which {@code fraction} of the <b>cluster</b> ({@code nodeCount} nodes) had
     * adopted this block, or empty if it never reached that many nodes. Nearest-rank over the whole
     * cluster — NOT just the adopters — so a block that diffused to only a minority is correctly
     * "not reached" rather than scored as fully diffused (the diffusion metric's whole point).
     */
    OptionalLong timeToReachNs(int nodeCount, double fraction) {
      int rank = Math.max(1, (int) Math.ceil(fraction * nodeCount));
      List<Long> off = offsetsNs();
      return off.size() >= rank ? OptionalLong.of(off.get(rank - 1)) : OptionalLong.empty();
    }
  }

  /**
   * Cluster diffusion report (per-block spread, durations in nanoseconds). {@code fullyReached} is
   * how many of {@code blocks} reached 100% of the cluster — {@code fullyReached < blocks} means
   * some blocks never diffused to every node (the "reach is the ceiling" signal). The CDFs cover
   * only the blocks that reached the given fraction.
   */
  public record Report(
      int nodes,
      int blocks,
      long forkSlots,
      long fullyReached,
      Cdf timeToHalfNs,
      Cdf timeToFullNs) {

    public String toJson() {
      return String.format(
          Locale.ROOT,
          "{\"analysis\":\"cluster\",\"nodes\":%d,\"blocks\":%d,\"forkSlots\":%d,"
              + "\"fullyReached\":%d,"
              + "\"timeToHalfMs\":{\"count\":%d,\"p50\":%.3f,\"p99\":%.3f,\"max\":%.3f},"
              + "\"timeToFullMs\":{\"count\":%d,\"p50\":%.3f,\"p99\":%.3f,\"max\":%.3f}}",
          nodes,
          blocks,
          forkSlots,
          fullyReached,
          timeToHalfNs.count(),
          ms(timeToHalfNs.p50()),
          ms(timeToHalfNs.p99()),
          ms(timeToHalfNs.max()),
          timeToFullNs.count(),
          ms(timeToFullNs.p50()),
          ms(timeToFullNs.p99()),
          ms(timeToFullNs.max()));
    }

    public String toText() {
      return String.format(
          Locale.ROOT,
          "cluster diffusion — %d node(s), %d block(s), %d fork-slot(s), %d/%d reached all nodes%n"
              + "  time to  50%% of nodes: p50 %.1fms  p99 %.1fms  max %.1fms%n"
              + "  time to 100%% of nodes: p50 %.1fms  p99 %.1fms  max %.1fms",
          nodes,
          blocks,
          forkSlots,
          fullyReached,
          blocks,
          ms(timeToHalfNs.p50()),
          ms(timeToHalfNs.p99()),
          ms(timeToHalfNs.max()),
          ms(timeToFullNs.p50()),
          ms(timeToFullNs.p99()),
          ms(timeToFullNs.max()));
    }

    private static double ms(double nanos) {
      return nanos / 1_000_000.0;
    }
  }

  /**
   * Combine per-node recordings into per-block diffusion (keyed by hash). Each node contributes at
   * most ONE adoption time per block — its <b>earliest</b> — so a node that re-adopts after a reorg
   * (NodeFollower emits bean.block.Adopted again on re-application) does not inflate the adopter
   * count past the distinct-node count, which would otherwise let {@link #reduce} over-report
   * reach.
   */
  public static Map<String, BlockDiffusion> ingest(Map<String, List<RecordedEvent>> byNode) {
    // hash → (node → earliest adoption instant)
    Map<String, Map<String, Instant>> byHashNode = new LinkedHashMap<>();
    Map<String, Long> slotByHash = new HashMap<>();
    for (Map.Entry<String, List<RecordedEvent>> nodeEntry : byNode.entrySet()) {
      String node = nodeEntry.getKey();
      for (RecordedEvent e : nodeEntry.getValue()) {
        if (!e.getEventType().getName().equals(ADOPTED)) {
          continue;
        }
        String hash = JfrFields.stringOrNull(e, "blockHash");
        if (hash == null) {
          continue;
        }
        byHashNode
            .computeIfAbsent(hash, k -> new LinkedHashMap<>())
            .merge(node, e.getStartTime(), (a, b) -> a.isBefore(b) ? a : b); // earliest per node
        slotByHash.put(hash, JfrFields.longOr(e, "slot", -1));
      }
    }
    Map<String, BlockDiffusion> out = new LinkedHashMap<>();
    byHashNode.forEach(
        (hash, perNode) ->
            out.put(
                hash,
                new BlockDiffusion(
                    hash, slotByHash.getOrDefault(hash, -1L), new ArrayList<>(perNode.values()))));
    return out;
  }

  /** Reduce per-block diffusion to the cluster report (pure). */
  public static Report reduce(Collection<BlockDiffusion> blocks, int nodeCount) {
    List<Long> half = new ArrayList<>();
    List<Long> full = new ArrayList<>();
    long fullyReached = 0;
    Map<Long, Set<String>> hashesPerSlot = new HashMap<>();
    for (BlockDiffusion b : blocks) {
      if (b.adoptions().isEmpty()) {
        continue;
      }
      b.timeToReachNs(nodeCount, 0.5).ifPresent(half::add);
      OptionalLong toFull = b.timeToReachNs(nodeCount, 1.0);
      if (toFull.isPresent()) {
        full.add(toFull.getAsLong());
        fullyReached++;
      }
      if (b.slot() >= 0) {
        hashesPerSlot.computeIfAbsent(b.slot(), k -> new HashSet<>()).add(b.hash());
      }
    }
    long forkSlots = hashesPerSlot.values().stream().filter(s -> s.size() > 1).count();
    return new Report(
        nodeCount, blocks.size(), forkSlots, fullyReached, Cdf.of(half), Cdf.of(full));
  }
}
