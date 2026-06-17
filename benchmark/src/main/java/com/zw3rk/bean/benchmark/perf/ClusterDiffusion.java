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

import com.zw3rk.bean.node.perf.Cdf;
import com.zw3rk.bean.node.perf.jfr.BeanEventNames;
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
import java.util.Set;
import jdk.jfr.consumer.RecordedEvent;

/**
 * {@code bean-perf cluster} — the cross-host block-diffusion analysis, bean's answer to "what
 * fraction of the network adopted each block within Δt?" (lode/plan/live-performance-framework.md
 * §6 D10). It ingests one {@code .jfr} per node, groups the {@code bean.block.Adopted} events by
 * block hash, and — anchoring each block on its <b>earliest</b> adoption across the cluster (a
 * self-contained zero needing no slot-time, only loosely-synced clocks) — reports the per-block time
 * to reach 50% and 100% of the nodes, plus fork/slot-battle incidence.
 */
public final class ClusterDiffusion {

  private ClusterDiffusion() {}

  static final String ADOPTED = BeanEventNames.BLOCK_ADOPTED;

  /** One block's adoption times across the cluster (one {@link Instant} per node that adopted it). */
  public record BlockDiffusion(String hash, long slot, List<Instant> adoptions) {

    Instant anchor() {
      return adoptions.stream().min(Comparator.naturalOrder()).orElse(null);
    }

    /** Adoption offsets (ns from the earliest adopter), ascending. */
    List<Long> offsetsNs() {
      Instant a = anchor();
      return adoptions.stream().map(x -> Duration.between(a, x).toNanos()).sorted().toList();
    }

    /** The ns offset by which {@code fraction} of the adopters had adopted (nearest-rank). */
    long timeToFractionNs(double fraction) {
      List<Long> off = offsetsNs();
      int idx = Math.max(0, Math.min(off.size() - 1, (int) Math.ceil(fraction * off.size()) - 1));
      return off.get(idx);
    }
  }

  /** Cluster diffusion report (per-block spread, durations in nanoseconds). */
  public record Report(
      int nodes, int blocks, long forkSlots, Cdf timeToHalfNs, Cdf timeToFullNs) {

    public String toJson() {
      return String.format(
          Locale.ROOT,
          "{\"analysis\":\"cluster\",\"nodes\":%d,\"blocks\":%d,\"forkSlots\":%d,"
              + "\"timeToHalfMs\":{\"count\":%d,\"p50\":%.3f,\"p99\":%.3f,\"max\":%.3f},"
              + "\"timeToFullMs\":{\"count\":%d,\"p50\":%.3f,\"p99\":%.3f,\"max\":%.3f}}",
              nodes, blocks, forkSlots,
              timeToHalfNs.count(), ms(timeToHalfNs.p50()), ms(timeToHalfNs.p99()),
                  ms(timeToHalfNs.max()),
              timeToFullNs.count(), ms(timeToFullNs.p50()), ms(timeToFullNs.p99()),
                  ms(timeToFullNs.max()));
    }

    public String toText() {
      return String.format(
          Locale.ROOT,
          "cluster diffusion — %d node(s), %d block(s), %d fork-slot(s)%n"
              + "  time to  50%% of nodes: p50 %.1fms  p99 %.1fms  max %.1fms%n"
              + "  time to 100%% of nodes: p50 %.1fms  p99 %.1fms  max %.1fms",
              nodes, blocks, forkSlots,
              ms(timeToHalfNs.p50()), ms(timeToHalfNs.p99()), ms(timeToHalfNs.max()),
              ms(timeToFullNs.p50()), ms(timeToFullNs.p99()), ms(timeToFullNs.max()));
    }

    private static double ms(double nanos) {
      return nanos / 1_000_000.0;
    }
  }

  /** Combine per-node recordings into per-block diffusion (keyed by hash). */
  public static Map<String, BlockDiffusion> ingest(Map<String, List<RecordedEvent>> byNode) {
    Map<String, List<Instant>> adoptions = new LinkedHashMap<>();
    Map<String, Long> slotByHash = new HashMap<>();
    for (List<RecordedEvent> events : byNode.values()) {
      for (RecordedEvent e : events) {
        if (!e.getEventType().getName().equals(ADOPTED)) {
          continue;
        }
        String hash = e.getString("blockHash");
        if (hash == null) {
          continue;
        }
        adoptions.computeIfAbsent(hash, k -> new ArrayList<>()).add(e.getStartTime());
        slotByHash.put(hash, e.getLong("slot"));
      }
    }
    Map<String, BlockDiffusion> out = new LinkedHashMap<>();
    adoptions.forEach(
        (hash, times) ->
            out.put(hash, new BlockDiffusion(hash, slotByHash.getOrDefault(hash, -1L), times)));
    return out;
  }

  /** Reduce per-block diffusion to the cluster report (pure). */
  public static Report reduce(Collection<BlockDiffusion> blocks, int nodeCount) {
    List<Long> half = new ArrayList<>();
    List<Long> full = new ArrayList<>();
    Map<Long, Set<String>> hashesPerSlot = new HashMap<>();
    for (BlockDiffusion b : blocks) {
      if (b.adoptions().isEmpty()) {
        continue;
      }
      half.add(b.timeToFractionNs(0.5));
      full.add(b.timeToFractionNs(1.0));
      if (b.slot() >= 0) {
        hashesPerSlot.computeIfAbsent(b.slot(), k -> new HashSet<>()).add(b.hash());
      }
    }
    long forkSlots = hashesPerSlot.values().stream().filter(s -> s.size() > 1).count();
    return new Report(nodeCount, blocks.size(), forkSlots, Cdf.of(half), Cdf.of(full));
  }
}
