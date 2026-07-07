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
package com.zw3rk.bean.node.relay;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The align/render half of the tip-diffusion wavefront (TW-1 / task #173). It takes the {@link
 * TipArrival} observations scraped from EVERY relay machine's logs (one machine's {@code
 * [tip-arrival]} lines each), ALIGNS them by block hash across the fleet, and renders — per recent
 * block — the arrival time on each machine (region), the inter-machine delta relative to the FIRST
 * machine to adopt it (the diffusion "leader"), and the <b>slowest hop</b> (the largest single
 * machine-to-machine propagation gap). This is the observability that the per-machine tip
 * <em>snapshot</em> (the #157 heartbeat) cannot give: it measures how a block PROPAGATES through
 * the swarm, not just where each machine's tip sits.
 *
 * <p>Everything here is pure + deterministic (no fly/network dependency) so the align logic is unit
 * tested against synthetic multi-machine observations whose expected wavefront is known by
 * construction (Synthetic ground truth — CLAUDE.md). The collection mechanism is the existing
 * {@code scripts/relay-fly-telemetry.sh} {@code fetch_logs} pull; {@link TipWavefrontMain} is the
 * {@code --aggregate} entry point the {@code relay-tip-wavefront} make target pipes those scraped
 * lines into.
 */
public final class TipWavefront {

  private TipWavefront() {}

  /** The TSV wire tag prefixing each per-machine observation the collector streams to aggregate. */
  static final String OBS_TAG = "OBS";

  /**
   * One machine's observation of a block arrival: which machine (region) saw the {@link
   * TipArrival}.
   */
  public record Observation(String machineId, String region, TipArrival arrival) {}

  /**
   * One machine's arrival within a block's wavefront, with its delta behind the leader.
   *
   * @param machineId the reporting machine's (short) id
   * @param region the machine's fly region
   * @param timestampMillis the machine's wall-clock (epoch ms) at adoption
   * @param deltaMillis this arrival's lag behind the leader (0 for the leader; ≥0 otherwise)
   * @param via the ingest path this machine FIRST saw the block by ({@code pull} = fed directly
   *     from the upstream/anycast; {@code push}/{@code swarm-hdr}/{@code reanchor} = reached via a
   *     sibling relay). Carried through so the render can split direct/anycast-fed vs swarm-fed
   *     hops.
   */
  public record Arrival(
      String machineId, String region, long timestampMillis, long deltaMillis, String via) {}

  /**
   * The aligned diffusion wavefront of ONE block across the fleet.
   *
   * @param net short network name
   * @param blockNo the block's number
   * @param slot the block's slot
   * @param hash8 the 8-hex-char hash prefix the arrivals were aligned on
   * @param firstMillis the leader's (earliest) adoption wall-clock
   * @param arrivals leader-first, each with its delta behind the leader
   * @param spreadMillis last adoption − first adoption (how long the block took to reach the whole
   *     observed fleet)
   * @param slowestHopMillis the largest gap between two consecutive arrivals (the slowest single
   *     machine-to-machine propagation step)
   * @param slowestHopMachine the machine reached after the slowest hop ({@code -} when only one
   *     machine observed the block)
   * @param slowestHopRegion that machine's region
   */
  public record BlockWavefront(
      String net,
      long blockNo,
      long slot,
      String hash8,
      long firstMillis,
      List<Arrival> arrivals,
      long spreadMillis,
      long slowestHopMillis,
      String slowestHopMachine,
      String slowestHopRegion) {}

  // ---- align -----------------------------------------------------------------------------------

  /**
   * Align observations into per-block wavefronts, most-recent block first. Observations are grouped
   * by {@code (net, hash8)}; a machine that reports the same block twice (a re-adopt after a
   * rollback) keeps its EARLIEST adoption (the diffusion truth). Each group's arrivals are sorted
   * by time; deltas are measured from the leader (earliest), and the slowest hop is the largest gap
   * between consecutive arrivals.
   */
  public static List<BlockWavefront> align(List<Observation> observations) {
    // Group by (net, hash8), preserving first-seen order within a group deterministically.
    Map<String, List<Observation>> byBlock = new LinkedHashMap<>();
    for (Observation o : observations) {
      String key = o.arrival().net() + " " + o.arrival().hash8();
      byBlock.computeIfAbsent(key, k -> new ArrayList<>()).add(o);
    }

    List<BlockWavefront> waves = new ArrayList<>(byBlock.size());
    for (List<Observation> group : byBlock.values()) {
      waves.add(alignOne(group));
    }
    // Most-recent (highest block) first; ties broken by hash so the order is stable.
    waves.sort(
        Comparator.comparingLong(BlockWavefront::blockNo)
            .reversed()
            .thenComparing(BlockWavefront::hash8));
    return waves;
  }

  private static BlockWavefront alignOne(List<Observation> group) {
    // Dedupe per machine, keeping the earliest adoption.
    Map<String, Observation> earliestByMachine = new LinkedHashMap<>();
    for (Observation o : group) {
      earliestByMachine.merge(
          o.machineId(),
          o,
          (a, b) -> a.arrival().timestampMillis() <= b.arrival().timestampMillis() ? a : b);
    }
    List<Observation> deduped = new ArrayList<>(earliestByMachine.values());
    deduped.sort(Comparator.comparingLong(o -> o.arrival().timestampMillis()));

    TipArrival any = deduped.get(0).arrival();
    long first = any.timestampMillis();
    long last = deduped.get(deduped.size() - 1).arrival().timestampMillis();

    List<Arrival> arrivals = new ArrayList<>(deduped.size());
    long slowestHop = 0;
    String slowestMachine = "-";
    String slowestRegion = "-";
    long prev = first;
    for (int i = 0; i < deduped.size(); i++) {
      Observation o = deduped.get(i);
      long ts = o.arrival().timestampMillis();
      arrivals.add(new Arrival(o.machineId(), o.region(), ts, ts - first, o.arrival().via()));
      if (i > 0) {
        long hop = ts - prev;
        if (hop >= slowestHop) { // >= so the LAST (deepest) equal-max hop wins → the true tail
          slowestHop = hop;
          slowestMachine = o.machineId();
          slowestRegion = o.region();
        }
      }
      prev = ts;
    }

    return new BlockWavefront(
        any.net(),
        any.blockNo(),
        any.slot(),
        any.hash8(),
        first,
        List.copyOf(arrivals),
        last - first,
        slowestHop,
        slowestMachine,
        slowestRegion);
  }

  // ---- TSV wire (per-machine collector -> dev-box aggregate)
  // --------------------------------------

  /** Serialize one machine's arrival to a single {@code OBS}-tagged TSV line (id, region, line). */
  public static String toObsTsv(String machineId, String region, TipArrival arrival) {
    return String.join("\t", OBS_TAG, clean(machineId), clean(region), arrival.logLine());
  }

  /**
   * Parse an {@code OBS}-tagged TSV line back to an {@link Observation}, or {@link
   * Optional#empty()} for any non-{@code OBS}, blank, or malformed line (so fly-log banners /
   * non-arrival messages never become observations).
   */
  public static Optional<Observation> parseObservation(String line) {
    if (line == null || !line.startsWith(OBS_TAG + "\t")) {
      return Optional.empty();
    }
    String[] f = line.split("\t", 4);
    if (f.length != 4) {
      return Optional.empty();
    }
    return TipArrival.parse(f[3]).map(a -> new Observation(f[1], f[2], a));
  }

  // ---- render ----------------------------------------------------------------------------------

  /**
   * The full aggregate pipeline: parse {@code OBS} lines, align, render the recent-N wavefronts.
   */
  public static String aggregate(List<String> obsLines, int recentBlocks) {
    List<Observation> obs =
        obsLines.stream().map(TipWavefront::parseObservation).flatMap(Optional::stream).toList();
    return renderTable(align(obs), recentBlocks);
  }

  // ---- CSV wire (aggregate -> the R wavefront renderer) -----------------------------------------

  /**
   * The header of the wavefront CSV the R renderer ({@code scripts/relay-wavefront-plot.R}) reads.
   * One row per {@code (block, region-arrival)}. The renderer tolerates missing columns, so the
   * schema is forward/backward compatible — an older CSV without a trailing column still plots.
   *
   * <p>{@code forge_ms_abs} (TW-1d / #180) is the block's IDEAL forge wall-clock (epoch ms) =
   * {@link #slotAnchorMillis slot-0 anchor} + {@code slot × 1s}; it is the same for every
   * region-row of a block. The renderer draws it as the dashed "ideal frontier" reference on the
   * convergence panel — where a fully-caught-up region's tip would sit — so each region's lag is
   * visible.
   */
  public static final String CSV_HEADER =
      "net,block_no,slot,hash,region,machine,via,arrival_ms_abs,delta_ms,is_leader,"
          + "slowest_hop_ms,spread_ms,forge_ms_abs";

  // ---- expected (ideal-frontier) slot↔wall-clock map (TW-1d / #180) ----------------------------

  /** Shelley-onward slots are exactly 1&nbsp;second — the linear slot↔wall-clock step. */
  static final long SLOT_LENGTH_MS = 1000L;

  /**
   * Verified slot-0 wall-clock anchors (epoch ms) for a 1&nbsp;s-slot linear map on the nets bean
   * forges on, matching {@code FullNodeMain.networkSystemStart} / {@code
   * Regression_preprod_byron_slot_offset}:
   *
   * <ul>
   *   <li><b>preview</b> = {@code 2022-10-25T00:00:00Z} — Shelley-from-genesis, so the genesis
   *       {@code systemStart} IS slot 0.
   *   <li><b>preprod</b> = {@code 2022-06-20T00:00:00Z} — the <b>Byron-corrected</b> virtual
   *       anchor, NOT the genesis {@code systemStart} {@code 2022-06-01}. Preprod (like mainnet)
   *       has a 4-Byron-epoch / 86,400-slot prefix at 20&nbsp;s, so a naive {@code systemStart ×
   *       1s} is ~19 days off; anchoring 86,400&nbsp;s (= the prefix slots × 1s) earlier makes
   *       {@code slotAt(2022-06-21) == 86,400}, the true absolute slot for every Shelley-era slot.
   * </ul>
   *
   * <p>Other nets (leios/Musashi magic-164, unknown) have no constant here and fall back to the
   * data-derived fit in {@link #slotAnchorMillis} — robust to their own (moving) genesis + to
   * Byron.
   */
  static final Map<String, Long> SLOT0_ANCHOR_MS =
      Map.of(
          "preview", Instant.parse("2022-10-25T00:00:00Z").toEpochMilli(),
          "preprod", Instant.parse("2022-06-20T00:00:00Z").toEpochMilli());

  /** The ideal forge wall-clock (epoch ms) of a block: {@code anchor + slot × 1s}. */
  static long forgeMillis(long anchorMillis, long slot) {
    return anchorMillis + slot * SLOT_LENGTH_MS;
  }

  /**
   * The slot-0 wall-clock anchor (epoch ms) for {@code net}, used to draw the ideal-frontier
   * reference line. A verified 1&nbsp;s-slot constant when the net is known ({@link
   * #SLOT0_ANCHOR_MS}); otherwise a <b>data-derived fit</b>: the median over the net's blocks of
   * {@code (leaderArrival − slot × 1s)}, since the leader (earliest) adoption ≈ the block's forge
   * time. This self-calibrates per net with no genesis dependency — sidestepping the Byron-slot
   * gotcha and any moving testnet genesis (Synthetic ground truth — CLAUDE.md). Empty when the net
   * is unknown and no block carries a positive slot (nothing to fit).
   */
  public static OptionalLong slotAnchorMillis(String net, List<BlockWavefront> netWaves) {
    Long known = SLOT0_ANCHOR_MS.get(net);
    if (known != null) {
      return OptionalLong.of(known);
    }
    long[] fits =
        netWaves.stream()
            .filter(w -> w.slot() > 0)
            .mapToLong(w -> w.firstMillis() - w.slot() * SLOT_LENGTH_MS)
            .sorted()
            .toArray();
    if (fits.length == 0) {
      return OptionalLong.empty();
    }
    int n = fits.length;
    long median = (n % 2 == 1) ? fits[n / 2] : (fits[n / 2 - 1] + fits[n / 2]) / 2;
    return OptionalLong.of(median);
  }

  /**
   * The full CSV pipeline: parse the collected {@code OBS} lines, align by block hash across the
   * fleet, and emit the aligned wavefront as CSV — one row per {@code (block, region-arrival)},
   * most-recent block first. Grounded in the SAME {@link #align} logic the {@code --aggregate}
   * table uses; this is only a different projection of that aligned model.
   */
  public static String csv(List<String> obsLines) {
    List<Observation> obs =
        obsLines.stream().map(TipWavefront::parseObservation).flatMap(Optional::stream).toList();
    return toCsv(align(obs));
  }

  /**
   * Project already-aligned wavefronts to CSV rows. Emits the {@link #CSV_HEADER} then one row per
   * arrival: {@code delta_ms} is the region's lag behind the leader (0 = leader), {@code is_leader}
   * marks every arrival at the leader instant, and {@code slowest_hop_ms}/{@code spread_ms} are the
   * per-block diffusion stats repeated on each of the block's rows (so a per-block group-by in R is
   * trivial). Always emits the header — an empty set yields a header-only CSV (never a crash).
   */
  public static String toCsv(List<BlockWavefront> waves) {
    // The ideal-frontier anchor is PER NET (a CSV can carry preview+preprod+leios); compute each
    // net's slot-0 anchor once from all its blocks, then emit forge_ms_abs = anchor + slot×1s.
    Map<String, List<BlockWavefront>> byNet = new LinkedHashMap<>();
    for (BlockWavefront w : waves) {
      byNet.computeIfAbsent(w.net(), k -> new ArrayList<>()).add(w);
    }
    Map<String, OptionalLong> anchorByNet = new LinkedHashMap<>();
    byNet.forEach((net, ws) -> anchorByNet.put(net, slotAnchorMillis(net, ws)));

    StringBuilder sb = new StringBuilder();
    sb.append(CSV_HEADER).append('\n');
    for (BlockWavefront w : waves) {
      OptionalLong anchor = anchorByNet.getOrDefault(w.net(), OptionalLong.empty());
      // Empty (unknown net, no slot to fit) ⇒ a blank cell → R reads it as NA and simply omits the
      // reference line for that net, never crashing (schema-optional-safe).
      String forge =
          anchor.isPresent() ? Long.toString(forgeMillis(anchor.getAsLong(), w.slot())) : "";
      for (Arrival a : w.arrivals()) {
        sb.append(
            String.join(
                ",",
                csvCell(w.net()),
                Long.toString(w.blockNo()),
                Long.toString(w.slot()),
                csvCell(w.hash8()),
                csvCell(a.region()),
                csvCell(a.machineId()),
                csvCell(a.via()),
                Long.toString(a.timestampMillis()),
                Long.toString(a.deltaMillis()),
                a.deltaMillis() == 0 ? "true" : "false",
                Long.toString(w.slowestHopMillis()),
                Long.toString(w.spreadMillis()),
                forge));
        sb.append('\n');
      }
    }
    return sb.toString();
  }

  /** Strip commas/whitespace-control so a token can never break the single-line CSV row. */
  private static String csvCell(String s) {
    return clean(s).replace(',', ' ');
  }

  /**
   * Render up to {@code recentBlocks} of the (already most-recent-first) wavefronts as one screen.
   */
  public static String renderTable(List<BlockWavefront> waves, int recentBlocks) {
    StringBuilder sb = new StringBuilder();
    if (waves.isEmpty()) {
      return "🌊 tip-diffusion wavefront — no [tip-arrival] lines in the log buffer"
          + " (fleet quiet, or the emit is off)\n";
    }
    int shown = Math.min(recentBlocks, waves.size());
    sb.append(
        String.format(
            "🌊 tip-diffusion wavefront — %d block(s), showing %d most-recent%n",
            waves.size(), shown));
    for (int i = 0; i < shown; i++) {
      BlockWavefront w = waves.get(i);
      sb.append('\n');
      sb.append(
          String.format(
              "━━ %s  blk=%d slot=%d hash=%s ━━%n", w.net(), w.blockNo(), w.slot(), w.hash8()));
      sb.append(
          String.format(
              "   spread=%dms  slowest-hop=%dms → %s (%s)%n",
              w.spreadMillis(), w.slowestHopMillis(), w.slowestHopRegion(), w.slowestHopMachine()));
      for (Arrival a : w.arrivals()) {
        String delta = a.deltaMillis() == 0 ? "leader" : "+" + a.deltaMillis() + "ms";
        sb.append(
            String.format(
                "   %-4s %-14s tms=%-14d %s%n",
                a.region(), a.machineId(), a.timestampMillis(), delta));
      }
    }
    return sb.toString();
  }

  /** Strip tabs/newlines so an id/region can never break the single-line TSV wire. */
  private static String clean(String s) {
    return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
  }
}
