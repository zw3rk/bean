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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import jdk.jfr.consumer.RecordedEvent;

/**
 * {@code bean-perf blockprop} — the offline block-propagation analyser, bean's counterpart to IOG's
 * locli {@code BlockProp} (lode/plan/live-performance-framework.md §5;
 * lode/research/performance/iog-perf-frameworks.md). From a node's {@code bean.block.*} JFR events
 * it reconstructs each block's per-node timeline {@code Noticed → Requested → Fetched → Validated →
 * Adopted (→ Announced)} and reduces the transition latencies to {@link Cdf}s, plus basic
 * chain-quality counters (distinct slots, slot-battles).
 *
 * <p>Split into a JFR-specific {@link #ingest(List)} and a pure {@link #reduce(Collection)} so the
 * statistics are unit-testable with hand-built timelines (no recording, exact durations), while
 * {@code ingest} is exercised against a real recording. The analyser reads events <b>by name</b>
 * and never imports the event classes, so it stays decoupled from the emitting modules.
 */
public final class BlockProp {

  private BlockProp() {}

  // Event names sourced from the single-source BeanEventNames (matches the emitters' @Name), so a
  // rename there propagates here instead of silently drifting into a zero-match analysis.
  static final String NOTICED = BeanEventNames.BLOCK_NOTICED;
  static final String REQUESTED = BeanEventNames.BLOCK_REQUESTED;
  static final String FETCHED = BeanEventNames.BLOCK_FETCHED;
  static final String VALIDATED = BeanEventNames.BLOCK_VALIDATED;
  static final String ADOPTED = BeanEventNames.BLOCK_ADOPTED;
  static final String ANNOUNCED = BeanEventNames.BLOCK_ANNOUNCED;

  /** One block's lifecycle as this node observed it; a {@code null} mark means "not observed". */
  public record BlockTimeline(
      String blockHash,
      long slot,
      long blockNo,
      Instant noticed,
      Instant requested,
      Instant fetched,
      Instant validated,
      Instant adopted,
      Instant announced) {

    private static OptionalLong nanos(Instant a, Instant b) {
      return (a == null || b == null)
          ? OptionalLong.empty()
          : OptionalLong.of(Duration.between(a, b).toNanos());
    }

    OptionalLong noticedToFetched() {
      return nanos(noticed, fetched);
    }

    OptionalLong requestedToFetched() {
      return nanos(requested, fetched);
    }

    OptionalLong fetchedToAdopted() {
      return nanos(fetched, adopted);
    }

    OptionalLong noticedToAdopted() {
      return nanos(noticed, adopted);
    }
  }

  /** The reduced propagation report — CDFs over all blocks (durations in nanoseconds). */
  public record Report(
      int blocks,
      long distinctSlots,
      long slotBattles,
      Cdf noticedToFetchedNs,
      Cdf requestedToFetchedNs,
      Cdf fetchedToAdoptedNs,
      Cdf noticedToAdoptedNs) {

    /** Machine-parseable JSON (latency percentiles rendered in milliseconds). */
    public String toJson() {
      StringBuilder b = new StringBuilder(256);
      b.append("{\"analysis\":\"blockprop\",\"blocks\":").append(blocks);
      b.append(",\"distinctSlots\":").append(distinctSlots);
      b.append(",\"slotBattles\":").append(slotBattles);
      appendCdf(b, "noticedToFetched", noticedToFetchedNs);
      appendCdf(b, "requestedToFetched", requestedToFetchedNs);
      appendCdf(b, "fetchedToAdopted", fetchedToAdoptedNs);
      appendCdf(b, "noticedToAdopted", noticedToAdoptedNs);
      b.append("}");
      return b.toString();
    }

    private static void appendCdf(StringBuilder b, String name, Cdf c) {
      b.append(",\"").append(name).append("Ms\":{\"count\":").append(c.count());
      b.append(",\"p50\":").append(ms(c.p50()));
      b.append(",\"p90\":").append(ms(c.p90()));
      b.append(",\"p99\":").append(ms(c.p99()));
      b.append(",\"max\":").append(ms(c.max())).append("}");
    }

    private static String ms(double nanos) {
      return String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0);
    }

    /** Human-readable summary table. */
    public String toText() {
      return String.format(
          Locale.ROOT,
          """
          blockprop — %d block(s), %d distinct slot(s), %d slot-battle(s)
            transition           count    p50ms    p90ms    p99ms    maxms
            noticed→fetched      %5d %8.3f %8.3f %8.3f %8.3f
            requested→fetched    %5d %8.3f %8.3f %8.3f %8.3f
            fetched→adopted      %5d %8.3f %8.3f %8.3f %8.3f
            noticed→adopted      %5d %8.3f %8.3f %8.3f %8.3f\
          """,
          blocks,
          distinctSlots,
          slotBattles,
          noticedToFetchedNs.count(),
          p50ms(noticedToFetchedNs),
          p90ms(noticedToFetchedNs),
          p99ms(noticedToFetchedNs),
          maxms(noticedToFetchedNs),
          requestedToFetchedNs.count(),
          p50ms(requestedToFetchedNs),
          p90ms(requestedToFetchedNs),
          p99ms(requestedToFetchedNs),
          maxms(requestedToFetchedNs),
          fetchedToAdoptedNs.count(),
          p50ms(fetchedToAdoptedNs),
          p90ms(fetchedToAdoptedNs),
          p99ms(fetchedToAdoptedNs),
          maxms(fetchedToAdoptedNs),
          noticedToAdoptedNs.count(),
          p50ms(noticedToAdoptedNs),
          p90ms(noticedToAdoptedNs),
          p99ms(noticedToAdoptedNs),
          maxms(noticedToAdoptedNs));
    }

    private static double p50ms(Cdf c) {
      return c.p50() / 1_000_000.0;
    }

    private static double p90ms(Cdf c) {
      return c.p90() / 1_000_000.0;
    }

    private static double p99ms(Cdf c) {
      return c.p99() / 1_000_000.0;
    }

    private static double maxms(Cdf c) {
      return c.max() / 1_000_000.0;
    }
  }

  /**
   * Mutable per-block accumulator used while ingesting events; converted to a {@link
   * BlockTimeline}.
   */
  private static final class Mark {
    final String hash;
    long slot = -1;
    long blockNo = -1;
    Instant noticed;
    Instant requested;
    Instant fetched;
    Instant validated;
    Instant adopted;
    Instant announced;

    Mark(String hash) {
      this.hash = hash;
    }

    static Instant earliest(Instant cur, Instant t) {
      return cur == null || t.isBefore(cur) ? t : cur;
    }
  }

  /** Parse a stream of recorded events into per-block timelines (keyed by block hash, in order). */
  public static Map<String, BlockTimeline> ingest(List<RecordedEvent> events) {
    Map<String, Mark> marks = new LinkedHashMap<>();
    for (RecordedEvent e : events) {
      String name = e.getEventType().getName();
      if (!name.startsWith("bean.block.")) {
        continue;
      }
      String hash = JfrFields.stringOrNull(e, "blockHash");
      if (hash == null) {
        continue;
      }
      Mark m = marks.computeIfAbsent(hash, Mark::new);
      Instant t = e.getStartTime();
      switch (name) {
        case NOTICED -> {
          m.noticed = Mark.earliest(m.noticed, t);
          m.slot = JfrFields.longOr(e, "slot", -1);
          m.blockNo = JfrFields.longOr(e, "blockNo", -1);
        }
        case REQUESTED -> {
          m.requested = Mark.earliest(m.requested, t);
          if (m.slot < 0) {
            m.slot = JfrFields.longOr(e, "slot", -1);
          }
        }
        case FETCHED -> {
          m.fetched = Mark.earliest(m.fetched, t);
          if (m.slot < 0) {
            m.slot = JfrFields.longOr(e, "slot", -1);
          }
        }
        case VALIDATED -> m.validated = Mark.earliest(m.validated, t);
        case ADOPTED -> {
          m.adopted = Mark.earliest(m.adopted, t);
          m.slot = JfrFields.longOr(e, "slot", -1);
          m.blockNo = JfrFields.longOr(e, "blockNo", -1);
        }
        case ANNOUNCED -> m.announced = Mark.earliest(m.announced, t);
        default -> {
          /* unknown bean.block.* — ignore, forward-compatible */
        }
      }
    }
    Map<String, BlockTimeline> out = new LinkedHashMap<>();
    for (Mark m : marks.values()) {
      out.put(
          m.hash,
          new BlockTimeline(
              m.hash,
              m.slot,
              m.blockNo,
              m.noticed,
              m.requested,
              m.fetched,
              m.validated,
              m.adopted,
              m.announced));
    }
    return out;
  }

  /** Reduce a set of per-block timelines to a {@link Report} (pure — no JFR). */
  public static Report reduce(Collection<BlockTimeline> timelines) {
    List<Long> nToF = new ArrayList<>();
    List<Long> rToF = new ArrayList<>();
    List<Long> fToA = new ArrayList<>();
    List<Long> nToA = new ArrayList<>();
    Map<Long, Integer> adoptedPerSlot = new LinkedHashMap<>();
    java.util.Set<Long> slots = new java.util.HashSet<>();
    for (BlockTimeline t : timelines) {
      // Drop negative intervals (out-of-order / clock-step recordings) — parity with the live
      // LiveMetrics.push guard, so the offline and live percentiles can't disagree on sign.
      addIfNonNeg(nToF, t.noticedToFetched());
      addIfNonNeg(rToF, t.requestedToFetched());
      addIfNonNeg(fToA, t.fetchedToAdopted());
      addIfNonNeg(nToA, t.noticedToAdopted());
      if (t.slot() >= 0) {
        slots.add(t.slot());
        if (t.adopted() != null) {
          adoptedPerSlot.merge(t.slot(), 1, Integer::sum);
        }
      }
    }
    long slotBattles = adoptedPerSlot.values().stream().filter(n -> n > 1).count();
    return new Report(
        timelines.size(),
        slots.size(),
        slotBattles,
        Cdf.of(nToF),
        Cdf.of(rToF),
        Cdf.of(fToA),
        Cdf.of(nToA));
  }

  private static void addIfNonNeg(List<Long> out, OptionalLong v) {
    if (v.isPresent() && v.getAsLong() >= 0) {
      out.add(v.getAsLong());
    }
  }
}
