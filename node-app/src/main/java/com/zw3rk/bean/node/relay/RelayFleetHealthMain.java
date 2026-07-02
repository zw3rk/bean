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

import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.network.protocols.Point;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Unified relay-fleet health probe — package C of the relay-metrics plan ({@code
 * lode/plan/relay-metrics-tracking.md} §C). It replaces the ad-hoc {@link RelayProbeMain} "one
 * {@code fly ssh} at a time" workflow with a first-class, reusable probe: for a set of relay
 * endpoints (per network, per machine) it reports reachability, negotiated version, the served tip,
 * the lag against the fleet-leading tip, and — when supplied — the real external-peer count, then
 * renders a one-screen fleet table.
 *
 * <p>Anycast is misleading (a single dedicated IP routes to the nearest machine), so the fleet is
 * probed the correct way: each machine's own {@code localhost} ports are probed <em>on that
 * machine</em> (over {@code fly ssh}) and the per-machine results are aggregated here. The two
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
 *       leading tip, and prints the fleet table. Non-{@code ROW} noise (fly ssh banners, blanks) is
 *       ignored.
 * </ul>
 *
 * <p>The transport is {@link RelayHealthCheck#probe} verbatim (the same handshake + one ChainSync
 * {@code findIntersect} a real peer / {@link RelayProbeMain} does) — this class only adds the
 * per-network fan-out, the TSV wire, the fleet-lag computation, and the table rendering. It never
 * throws on a bad endpoint: every failure becomes an {@code UNREACHABLE} row.
 */
public final class RelayFleetHealthMain {

  private RelayFleetHealthMain() {}

  /**
   * A single relay endpoint to probe: one {@code net} served on {@code host:port} at {@code magic}.
   */
  public record Target(String net, String host, int port, long magic) {}

  /**
   * One probed endpoint's health — a row of the fleet table. {@code tipSlot}/{@code externalPeers}
   * use {@code -1} for "unknown" (unreachable, or a metric not available to the transport probe);
   * {@code lagSlots} is {@code -1} until {@link #withFleetLag} fills it in from the fleet view.
   */
  public record HealthRow(
      String region,
      String net,
      boolean reachable,
      int version,
      long tipSlot,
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
          lag,
          carriesOurChain,
          externalPeers,
          latencyMillis,
          detail);
    }
  }

  private static final String ROW_TAG = "ROW";
  private static final int TSV_FIELDS = 10; // ROW + 9 payload fields (lag is recomputed, not sent)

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
            region, "", new Relay.Host(t.host(), t.port()), t.magic(), ourTip, timeout);
    return new HealthRow(
        region,
        t.net(),
        r.reachable(),
        r.version(),
        r.relayTipSlot(),
        -1L,
        r.carriesOurChain(),
        -1,
        r.latencyMillis(),
        r.detail());
  }

  // --- TSV wire (per-machine probe -> dev-box aggregate) ----------------------

  /** Serialize a row to a single {@code ROW}-tagged TSV line ({@code lagSlots} is not carried). */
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
        clean(r.detail()));
  }

  /**
   * Parse a {@code ROW}-tagged TSV line back to a {@link HealthRow}; {@link Optional#empty()} for
   * any non-{@code ROW}, blank, or malformed line so fly-ssh banners never become fleet rows.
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
   * region, network, reachability, served tip, lag behind the leader, external peers, latency, and
   * a one-word status ({@code OK} / {@code BEHIND} / {@code UNREACHABLE}).
   */
  public static String renderTable(List<HealthRow> rows) {
    if (rows.isEmpty()) {
      return "no relay machines responded — is the fleet up? (make relay-fly-status)\n";
    }
    List<HealthRow> sorted = new ArrayList<>(rows);
    sorted.sort(Comparator.comparing(HealthRow::net).thenComparing(HealthRow::region));

    String[] headers = {"REGION", "NET", "REACH", "TIP", "LAG", "PEERS", "LAT(ms)", "STATUS"};
    List<String[]> cells = new ArrayList<>();
    cells.add(headers);
    for (HealthRow r : sorted) {
      cells.add(
          new String[] {
            r.region(),
            r.net(),
            r.reachable() ? "yes" : "no",
            r.tipSlot() >= 0 ? Long.toString(r.tipSlot()) : "-",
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

  /**
   * The full pipeline for aggregate mode: parse the collected {@code ROW} lines (dropping noise),
   * fill in the fleet lag, and render the table.
   */
  public static String aggregate(List<String> lines) {
    List<HealthRow> rows =
        lines.stream().map(RelayFleetHealthMain::parseTsv).flatMap(Optional::stream).toList();
    return renderTable(withFleetLag(rows));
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

  public static void main(String[] args) throws Exception {
    if (contains(args, "--aggregate")) {
      List<String> lines = new ArrayList<>();
      try (BufferedReader in =
          new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
        for (String line = in.readLine(); line != null; line = in.readLine()) {
          lines.add(line);
        }
      }
      System.out.print(aggregate(lines));
      return;
    }

    // probe mode
    String region = System.getenv().getOrDefault("FLY_REGION", "-");
    Point ourTip = Point.ORIGIN;
    Duration timeout = Duration.ofSeconds(10);
    boolean asTable = false;
    List<Target> targets = new ArrayList<>();

    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--region" -> region = args[++i];
        case "--timeout" -> timeout = Duration.ofSeconds(Long.parseLong(args[++i]));
        case "--table" -> asTable = true;
        case "--tip" -> {
          String[] tp = args[++i].split(":", 2);
          ourTip = Point.at(Long.parseLong(tp[0]), HexFormat.of().parseHex(tp[1]));
        }
        default -> targets.add(parseTarget(args[i]));
      }
    }

    if (targets.isEmpty()) {
      System.err.println(
          "usage: RelayFleetHealthMain [--region R] [--tip slot:hash] [--timeout S] [--table]"
              + " <net>:<host>:<port>:<magic> …");
      System.err.println("       RelayFleetHealthMain --aggregate   (reads ROW lines from stdin)");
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
        System.out.println(toTsv(r));
      }
    }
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
