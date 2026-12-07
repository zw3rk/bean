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

import com.zw3rk.bean.network.protocols.Point;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Unified relay-fleet health probe — package C of the relay-metrics plan ({@code
 * lode/plan/relay-metrics-tracking.md} §C). It replaces the relay app's ad-hoc "one remote shell at
 * a time" probe workflow with a first-class, reusable probe: for a set of relay endpoints (per
 * network, per machine) it reports reachability, negotiated version, the served tip, the lag
 * against the fleet-leading tip, and — when supplied — the real external-peer count, then renders a
 * one-screen fleet table.
 *
 * <p>Anycast is misleading (a single dedicated IP routes to the nearest machine), so the fleet is
 * probed the correct way: each machine's own {@code localhost} ports are probed <em>on that
 * machine</em> (over a remote shell) and the per-machine results are aggregated here. The two
 * halves are:
 *
 * <ul>
 *   <li><b>probe mode</b> (run on a machine): {@code RelayFleetHealthMain [--region R] [--tip
 *       slot:hash] [--timeout S] <net>:<host>:<port>:<magic> …} probes each target and prints one
 *       {@code ROW}-prefixed TSV line per target — the wire the aggregator consumes. With {@code
 *       --table} it instead renders the table for just those rows (a handy single-machine / local
 *       view).
 *   <li><b>aggregate mode</b> (run on the dev box): {@code RelayFleetHealthMain --aggregate} reads
 *       the collected {@code ROW} lines from stdin, computes each machine's lag against the per-net
 *       leading tip, prints the fleet table, then a {@code ⑂ FORK} section ({@link #detectForks} —
 *       two or more relays on the same net reporting the <em>same</em> block number with
 *       <em>different</em> tip hashes). Non-{@code ROW} noise (login banners, blanks) is ignored.
 *       Exits {@value #FORK_EXIT_CODE} when a fork is detected, so a CI or make gate can key on
 *       it.
 * </ul>
 *
 * <p>The transport is {@link RelayHealthCheck#probe} verbatim (the same handshake + one ChainSync
 * {@code findIntersect} that a real peer or the relay-app probe performs) — this class only adds
 * the per-network fan-out, the TSV wire, the fleet-lag computation, fork detection, and the table
 * rendering. It never throws on a bad endpoint: every failure becomes an {@code UNREACHABLE} row.
 */
public class N2nPeerHealth {

  private static final System.Logger LOG = System.getLogger(N2nPeerHealth.class.getName());

  protected N2nPeerHealth() {}

  /**
   * A single relay endpoint to probe: one {@code net} served on {@code host:port} at {@code magic}.
   */
  public record Target(String net, String host, int port, long magic) {}

  /**
   * One probed endpoint's health — a row of the fleet table. {@code tipSlot}/{@code externalPeers}
   * use {@code -1} for "unknown" (unreachable, or a metric not available to the transport probe);
   * {@code lagSlots} is {@code -1} until {@link #withFleetLag} fills it in from the fleet view.
   * {@code tipHash} is the served tip's block hash (lower-case hex; {@code ""} when unreachable or
   * origin) and {@code tipBlockNo} its block number ({@code -1} when unknown) — together with
   * {@code tipSlot} these are the full {@code [slot, hash]} + blockNo the tip carries, so {@link
   * #detectForks} can tell a <b>fork</b> (same blockNo, different hash across the fleet) apart from
   * a mere lag (a lower slot/blockNo on the same branch).
   */
  public record HealthRow(
      String region,
      String net,
      boolean reachable,
      int version,
      long tipSlot,
      String tipHash,
      long tipBlockNo,
      long lagSlots,
      boolean carriesOurChain,
      int externalPeers,
      long latencyMillis,
      String detail) {

    /** A copy with the fleet-relative lag filled in (records are immutable). */
    HealthRow withLag(long lag) {
      return new HealthRow(
          region,
          net,
          reachable,
          version,
          tipSlot,
          tipHash,
          tipBlockNo,
          lag,
          carriesOurChain,
          externalPeers,
          latencyMillis,
          detail);
    }
  }

  /**
   * A detected fleet fork: two or more relays reporting the <b>same</b> {@code blockNo} on {@code
   * net} but <b>different</b> tip hashes. {@code regionsByHash} maps each distinct hash to the
   * regions serving it — one entry per branch. Never constructed for an ambiguous "one relay is
   * behind" case (that's a lag, not a fork — see {@link #detectForks}).
   */
  public record Fork(String net, long blockNo, Map<String, List<String>> regionsByHash) {

    /** Defensive copy: an immutable map of immutable region lists. */
    public Fork {
      Map<String, List<String>> copy = new LinkedHashMap<>();
      regionsByHash.forEach((hash, regions) -> copy.put(hash, List.copyOf(regions)));
      regionsByHash = Collections.unmodifiableMap(copy);
    }
  }

  private static final String ROW_TAG = "ROW";
  // ROW + 9 original payload fields + 2 appended fields (tipHash, tipBlockNo; lag is recomputed,
  // never sent). New columns are always APPENDED, never inserted, so any positional reader that
  // predates a wire addition still parses the fields it knows about.
  private static final int TSV_FIELDS = 12;

  // --- target-spec parsing ----------------------------------------------------

  /**
   * Parse a {@code <net>:<host>:<port>:<magic>} spec (e.g. {@code preview:localhost:3001:2}). IPv6
   * literals are not accepted in this compact form (they contain colons); use a hostname.
   *
   * @throws IllegalArgumentException on a malformed spec (wrong arity, non-numeric port/magic)
   */
  public static Target parseTarget(String spec) {
    String[] p = spec.split(":");
    if (p.length != 4) {
      throw new IllegalArgumentException(
          "expected <net>:<host>:<port>:<magic>, got '" + spec + "'");
    }
    try {
      return new Target(p[0], p[1], Integer.parseInt(p[2]), Long.parseLong(p[3]));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("non-numeric port/magic in '" + spec + "'", e);
    }
  }

  // --- probe (transport = RelayHealthCheck) ----------------------------------

  /**
   * Probe one endpoint against {@code ourTip} (use {@link Point#ORIGIN} when only the served tip is
   * wanted). Never throws — a failure returns an unreachable {@link HealthRow}. {@code lagSlots}
   * and {@code externalPeers} are left unknown here (the former is a fleet-relative view filled in
   * by {@link #withFleetLag}; the latter is a relay-side metric the transport probe cannot see).
   */
  public static HealthRow probe(String region, Target t, Point ourTip, Duration timeout) {
    RelayHealthCheck.Result r =
        RelayHealthCheck.probe(
            region, "", new RelayHealthCheck.Host(t.host(), t.port()), t.magic(), ourTip, timeout);
    return new HealthRow(
        region,
        t.net(),
        r.reachable(),
        r.version(),
        r.relayTipSlot(),
        r.tipHashHex(),
        r.tipBlockNo(),
        -1L,
        r.carriesOurChain(),
        -1,
        r.latencyMillis(),
        r.detail());
  }

  // --- TSV wire (per-machine probe -> dev-box aggregate) ----------------------

  /**
   * Serialize a row to a single {@code ROW}-tagged TSV line ({@code lagSlots} is not carried, it is
   * recomputed fleet-side). {@code tipHash}/{@code tipBlockNo} are APPENDED after the original 9
   * payload fields, so the column order every existing positional reader relies on is unchanged.
   */
  public static String toTsv(HealthRow r) {
    return String.join(
        "\t",
        ROW_TAG,
        r.region(),
        r.net(),
        Boolean.toString(r.reachable()),
        Integer.toString(r.version()),
        Long.toString(r.tipSlot()),
        Boolean.toString(r.carriesOurChain()),
        Integer.toString(r.externalPeers()),
        Long.toString(r.latencyMillis()),
        clean(r.detail()),
        r.tipHash() == null ? "" : r.tipHash(),
        Long.toString(r.tipBlockNo()));
  }

  /**
   * Parse a {@code ROW}-tagged TSV line back to a {@link HealthRow}; {@link Optional#empty()} for
   * any non-{@code ROW}, blank, or malformed line so login banners never become fleet rows.
   */
  public static Optional<HealthRow> parseTsv(String line) {
    if (line == null || !line.startsWith(ROW_TAG + "\t")) {
      return Optional.empty();
    }
    String[] f = line.split("\t", TSV_FIELDS);
    if (f.length != TSV_FIELDS) {
      return Optional.empty();
    }
    try {
      return Optional.of(
          new HealthRow(
              f[1],
              f[2],
              Boolean.parseBoolean(f[3]),
              Integer.parseInt(f[4]),
              Long.parseLong(f[5]),
              f[10],
              Long.parseLong(f[11]),
              -1L,
              Boolean.parseBoolean(f[6]),
              Integer.parseInt(f[7]),
              Long.parseLong(f[8]),
              f[9]));
    } catch (NumberFormatException e) {
      return Optional.empty();
    }
  }

  // --- fleet lag + rendering --------------------------------------------------

  /**
   * Fill each reachable row's {@code lagSlots} with {@code (per-net leading tip − this tip)} — a
   * self-contained "which machine trails the fleet" signal that needs no external producer tip.
   * Unreachable rows (and any with an unknown tip) keep {@code lagSlots = -1}.
   */
  public static List<HealthRow> withFleetLag(List<HealthRow> rows) {
    Map<String, Long> leadByNet =
        rows.stream()
            .filter(r -> r.reachable() && r.tipSlot() >= 0)
            .collect(
                Collectors.groupingBy(
                    HealthRow::net, Collectors.reducing(-1L, HealthRow::tipSlot, Math::max)));
    List<HealthRow> out = new ArrayList<>(rows.size());
    for (HealthRow r : rows) {
      long lead = leadByNet.getOrDefault(r.net(), -1L);
      out.add(r.reachable() && r.tipSlot() >= 0 && lead >= 0 ? r.withLag(lead - r.tipSlot()) : r);
    }
    return out;
  }

  /**
   * Render the fleet as an aligned one-screen table, sorted by {@code (net, region)}. Columns:
   * region, network, reachability, served tip, tip hash (short), lag behind the leader, external
   * peers, latency, and a one-word status ({@code OK} / {@code BEHIND} / {@code UNREACHABLE}).
   */
  public static String renderTable(List<HealthRow> rows) {
    if (rows.isEmpty()) {
      return "no relay machines responded — is the relay fleet up and reachable?\n";
    }
    List<HealthRow> sorted = new ArrayList<>(rows);
    sorted.sort(Comparator.comparing(HealthRow::net).thenComparing(HealthRow::region));

    String[] headers = {
      "REGION", "NET", "REACH", "TIP", "TIPHASH", "LAG", "PEERS", "LAT(ms)", "STATUS"
    };
    List<String[]> cells = new ArrayList<>();
    cells.add(headers);
    for (HealthRow r : sorted) {
      cells.add(
          new String[] {
            r.region(),
            r.net(),
            r.reachable() ? "yes" : "no",
            r.tipSlot() >= 0 ? Long.toString(r.tipSlot()) : "-",
            shortHash(r.tipHash()),
            r.lagSlots() >= 0 ? Long.toString(r.lagSlots()) : "-",
            r.externalPeers() >= 0 ? Integer.toString(r.externalPeers()) : "?",
            Long.toString(r.latencyMillis()),
            status(r)
          });
    }

    int cols = headers.length;
    int[] width = new int[cols];
    for (String[] row : cells) {
      for (int c = 0; c < cols; c++) {
        width[c] = Math.max(width[c], row[c].length());
      }
    }

    StringBuilder sb = new StringBuilder();
    sb.append("🛰  bean relay fleet health\n");
    appendRow(sb, cells.get(0), width);
    // A dashed rule under the header.
    String[] rule = new String[cols];
    for (int c = 0; c < cols; c++) {
      rule[c] = "-".repeat(width[c]);
    }
    appendRow(sb, rule, width);
    for (int i = 1; i < cells.size(); i++) {
      appendRow(sb, cells.get(i), width);
    }
    return sb.toString();
  }

  // --- fork detection ----------------------------------------------------------

  /**
   * Detect same-height forks across the fleet: group {@code rows} by {@code (net, tipBlockNo)}
   * (rows that are unreachable or have an unknown {@code tipBlockNo < 0} are ignored — a fork needs
   * a concrete height to compare at), and flag any group where two or more <em>distinct,
   * non-empty</em> tip hashes appear. A group with a single hash (the fleet agrees) or with rows at
   * different heights (one relay is merely behind — that's {@code lagSlots}, not a fork) never
   * produces a {@link Fork}. Pure and side-effect-free: no network I/O, unit-testable on plain
   * {@link HealthRow} fixtures.
   *
   * <p>This is deliberately narrow: it does <b>not</b> walk previous hashes to find a common
   * ancestor (that divergence walk is a later, separate CLI tool) — only "two relays report the
   * same block number with different hashes right now."
   */
  public static List<Fork> detectForks(List<HealthRow> rows) {
    // net -> blockNo -> rows reporting that height, in encounter order (stable, deterministic).
    Map<String, Map<Long, List<HealthRow>>> byNetAndHeight = new LinkedHashMap<>();
    for (HealthRow r : rows) {
      if (!r.reachable() || r.tipBlockNo() < 0) {
        continue;
      }
      byNetAndHeight
          .computeIfAbsent(r.net(), n -> new LinkedHashMap<>())
          .computeIfAbsent(r.tipBlockNo(), b -> new ArrayList<>())
          .add(r);
    }

    List<Fork> forks = new ArrayList<>();
    for (Map.Entry<String, Map<Long, List<HealthRow>>> netEntry : byNetAndHeight.entrySet()) {
      for (Map.Entry<Long, List<HealthRow>> heightEntry : netEntry.getValue().entrySet()) {
        Map<String, List<String>> regionsByHash = new LinkedHashMap<>();
        for (HealthRow r : heightEntry.getValue()) {
          if (r.tipHash() == null || r.tipHash().isEmpty()) {
            continue; // no hash to compare — can't place this row on a branch
          }
          regionsByHash.computeIfAbsent(r.tipHash(), h -> new ArrayList<>()).add(r.region());
        }
        if (regionsByHash.size() >= 2) {
          forks.add(new Fork(netEntry.getKey(), heightEntry.getKey(), regionsByHash));
        }
      }
    }
    return forks;
  }

  /**
   * Render the {@code ⑂ FORK} section: one block per detected fork naming the net, height, and
   * which regions sit on which (short) hash; or a single reassuring line when the fleet agrees
   * everywhere it was compared.
   */
  static String renderForkSection(List<Fork> forks) {
    StringBuilder sb = new StringBuilder("\n⑂ FORK\n");
    if (forks.isEmpty()) {
      sb.append("no forks: all reachable relays agree at each block height\n");
      return sb.toString();
    }
    for (Fork f : forks) {
      sb.append(f.net()).append(" @ block ").append(f.blockNo()).append(":\n");
      for (Map.Entry<String, List<String>> e : f.regionsByHash().entrySet()) {
        sb.append("  ")
            .append(shortHash(e.getKey()))
            .append(" -> ")
            .append(String.join(", ", e.getValue()))
            .append('\n');
      }
    }
    return sb.toString();
  }

  /**
   * The full pipeline for aggregate mode: parse the collected {@code ROW} lines (dropping noise),
   * fill in the fleet lag, render the table, then append the {@code ⑂ FORK} section.
   */
  public static String aggregate(List<String> lines) {
    return computeAggregation(lines).rendered();
  }

  /** Table text + the fleet-wide fork list, computed once so {@code main} needn't re-parse. */
  private record Aggregation(String rendered, List<Fork> forks) {}

  private static Aggregation computeAggregation(List<String> lines) {
    List<HealthRow> rows =
        lines.stream().map(N2nPeerHealth::parseTsv).flatMap(Optional::stream).toList();
    List<HealthRow> withLag = withFleetLag(rows);
    List<Fork> forks = detectForks(withLag);
    return new Aggregation(renderTable(withLag) + renderForkSection(forks), forks);
  }

  private static String status(HealthRow r) {
    if (!r.reachable()) {
      return "UNREACHABLE";
    }
    if (r.lagSlots() > 0) {
      return "BEHIND +" + r.lagSlots();
    }
    return "OK";
  }

  /** The first 8 hex chars of a tip hash for a compact table column, or {@code "-"} if unknown. */
  private static String shortHash(String hex) {
    if (hex == null || hex.isEmpty()) {
      return "-";
    }
    return hex.length() <= 8 ? hex : hex.substring(0, 8);
  }

  private static void appendRow(StringBuilder sb, String[] cells, int[] width) {
    for (int c = 0; c < cells.length; c++) {
      if (c > 0) {
        sb.append("  ");
      }
      sb.append(pad(cells[c], width[c]));
    }
    sb.append('\n');
  }

  private static String pad(String s, int w) {
    return s.length() >= w ? s : s + " ".repeat(w - s.length());
  }

  /** Strip tabs/newlines so a detail string can never break the single-line TSV wire. */
  private static String clean(String s) {
    return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
  }

  // --- CLI --------------------------------------------------------------------

  /**
   * Aggregate mode exits with this code when {@link #detectForks} flags ≥1 fork — a CI/make gate.
   */
  static final int FORK_EXIT_CODE = 3;

  public static void main(String[] args) throws Exception {
    if (contains(args, "--aggregate")) {
      List<String> lines = new ArrayList<>();
      try (BufferedReader in =
          new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
        for (String line = in.readLine(); line != null; line = in.readLine()) {
          lines.add(line);
        }
      }
      Aggregation agg = computeAggregation(lines);
      System.out.print(agg.rendered());
      if (!agg.forks().isEmpty()) {
        System.exit(FORK_EXIT_CODE);
      }
      return;
    }

    // probe mode
    ProbeArgs parsed;
    try {
      parsed = parseProbeArgs(args, System.getenv().getOrDefault("FLY_REGION", "-"));
    } catch (IllegalArgumentException e) {
      LOG.log(System.Logger.Level.WARNING, "bad argument: " + e.getMessage());
      parsed = new ProbeArgs("-", Point.ORIGIN, Duration.ofSeconds(10), false, List.of());
    }
    String region = parsed.region();
    Point ourTip = parsed.ourTip();
    Duration timeout = parsed.timeout();
    boolean asTable = parsed.asTable();
    List<Target> targets = parsed.targets();

    if (targets.isEmpty()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "usage: RelayFleetHealthMain [--region R] [--tip slot:hash] [--timeout S] [--table]"
              + " <net>:<host>:<port>:<magic> …");
      LOG.log(
          System.Logger.Level.WARNING,
          "       RelayFleetHealthMain --aggregate   (reads ROW lines from stdin)");
      System.exit(2);
    }

    List<HealthRow> rows = new ArrayList<>();
    for (Target t : targets) {
      rows.add(probe(region, t, ourTip, timeout));
    }
    if (asTable) {
      System.out.print(renderTable(withFleetLag(rows)));
    } else {
      for (HealthRow r : rows) {
        LOG.log(System.Logger.Level.INFO, toTsv(r));
      }
    }
  }

  /** Parsed probe-mode command line. */
  record ProbeArgs(
      String region, Point ourTip, Duration timeout, boolean asTable, List<Target> targets) {}

  /**
   * AD162: parse the probe-mode flags. A trailing flag with no value, or a malformed {@code --tip}
   * / {@code --timeout}, is an {@link IllegalArgumentException} (the caller prints usage) rather
   * than a raw ArrayIndexOutOfBounds/NumberFormat crash.
   */
  static ProbeArgs parseProbeArgs(String[] args, String defaultRegion) {
    String region = defaultRegion;
    Point ourTip = Point.ORIGIN;
    Duration timeout = Duration.ofSeconds(10);
    boolean asTable = false;
    List<Target> targets = new ArrayList<>();
    try {
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--region" -> region = valueOf(args, ++i, "--region");
          case "--timeout" ->
              timeout = Duration.ofSeconds(Long.parseLong(valueOf(args, ++i, "--timeout")));
          case "--table" -> asTable = true;
          case "--tip" -> {
            String[] tp = valueOf(args, ++i, "--tip").split(":", 2);
            if (tp.length != 2) {
              throw new IllegalArgumentException("--tip expects slot:hash");
            }
            ourTip = Point.at(Long.parseLong(tp[0]), HexFormat.of().parseHex(tp[1]));
          }
          default -> targets.add(parseTarget(args[i]));
        }
      }
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("numeric argument expected: " + e.getMessage(), e);
    }
    return new ProbeArgs(region, ourTip, timeout, asTable, targets);
  }

  private static String valueOf(String[] args, int i, String flag) {
    if (i >= args.length) {
      throw new IllegalArgumentException(flag + " needs a value");
    }
    return args[i];
  }

  private static boolean contains(String[] args, String flag) {
    for (String a : args) {
      if (a.equals(flag)) {
        return true;
      }
    }
    return false;
  }
}
