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
package com.zw3rk.bean.node.leios;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The per-miss <b>RCA helper</b> over the Leios vote-ledger CSV ({@code gradle
 * :node-ops-tools:voteMisses [-Pcsv=…]}): prints every <b>non-catch-up</b> miss row with its full
 * context — announce/seen slots, the announced EB, the closure acquisition path + arrival slot,
 * and the service gate detail — so each individual miss has its RCA starting point (the owner
 * standard: our pools vote on EVERY announced EB; every miss must be RCA-able individually).
 * Excluded from the actionable miss blocks: voted rows, {@code CATCHUP_EXPIRED} rows (correctly
 * unvoted catch-up replays), {@code CHAIN_MOVED_PAST} rows (the spec's {@code
 * ChainTipDoesNotAnnounce} non-vote — surfaced as a structural count instead), and {@code
 * UNKNOWN_RB} rows reconciled against a same-rb announcement row elsewhere in the ledger (the
 * phantom vote/announce race a pre-grace-fix ledger recorded permanently). The headline metric
 * {@code votable EBs voted / votable EBs} closes the report. Pure string-in/string-out core
 * ({@link #report}) so the formatting is unit-tested.
 */
public final class VoteMissReport {

  private VoteMissReport() {}

  /** The default ledger path on the leios producer (the network-scoped production default). */
  static final String DEFAULT_CSV = "vote-ledger-leios.csv";

  public static void main(String[] args) {
    Path csv = Path.of(args.length > 0 ? args[0] : DEFAULT_CSV);
    if (!Files.exists(csv)) {
      System.err.println("vote-miss report: no ledger at " + csv.toAbsolutePath());
      System.err.println(
          "usage: gradle :node-ops-tools:voteMisses [-Pcsv=path/to/vote-ledger-<net>.csv]");
      System.exit(1);
    }
    try {
      System.out.print(report(Files.readAllLines(csv)));
    } catch (IOException e) {
      System.err.println("vote-miss report: cannot read " + csv + ": " + e);
      System.exit(1);
    }
  }

  /**
   * Render the miss report for the given CSV lines (header first). Unknown/short rows are skipped
   * defensively — a truncated tail line (a crash mid-append) must never kill the report.
   */
  public static String report(List<String> csvLines) {
    if (csvLines.isEmpty()) {
      return "vote-miss report: empty ledger\n";
    }
    Map<String, Integer> col = columnIndex(csvLines.get(0));
    // Pass 1: every rb that HAS an announcement row — an UNKNOWN_RB row for such an rb is the
    // phantom vote/announce race (the announce landed moments later; the real row is the truth),
    // not a follow gap. Ledger rows append chronologically, so the announce row is the later one.
    Set<String> announcedRbs = new HashSet<>();
    for (String line : csvLines.subList(1, csvLines.size())) {
      String[] f = line.split(",", -1);
      if (f.length >= col.size() && !get(f, col, "announce_slot").isEmpty()) {
        announcedRbs.add(get(f, col, "rb_hash"));
      }
    }
    StringBuilder out = new StringBuilder();
    long votable = 0;
    long voted = 0;
    long catchup = 0;
    long movedPast = 0;
    long unknownReconciled = 0;
    int misses = 0;
    Map<String, Long> byReason = new HashMap<>();
    for (String line : csvLines.subList(1, csvLines.size())) {
      String[] f = line.split(",", -1);
      if (f.length < col.size()) {
        continue; // truncated/foreign line — skip, never fail
      }
      String reason = get(f, col, "miss_reason");
      if (Boolean.parseBoolean(get(f, col, "votable"))) {
        votable++;
      }
      if (Boolean.parseBoolean(get(f, col, "voted"))) {
        voted++;
        continue; // a voted row is the goal state, not a miss
      }
      if (reason.isEmpty()) {
        continue;
      }
      if ("CATCHUP_EXPIRED".equals(reason)) {
        catchup++; // correctly unvoted (window already past at observation) — not a miss
        continue;
      }
      if ("CHAIN_MOVED_PAST".equals(reason)) {
        movedPast++; // the spec's ChainTipDoesNotAnnounce non-vote — structural, not actionable
        continue;
      }
      if ("UNKNOWN_RB".equals(reason) && announcedRbs.contains(get(f, col, "rb_hash"))) {
        unknownReconciled++; // the announce row exists — a phantom race, not a follow gap
        continue;
      }
      misses++;
      byReason.merge(reason, 1L, Long::sum);
      out.append(String.format("── miss #%d · %s%n", misses, reason));
      out.append(String.format("   rb:      %s%n", get(f, col, "rb_hash")));
      out.append(String.format("   eb:      %s%n", get(f, col, "eb_hash")));
      out.append(
          String.format(
              "   window:  announce=%s seen=%s in-window=%s%n",
              get(f, col, "announce_slot"), get(f, col, "seen_slot"), get(f, col, "in_window")));
      out.append(
          String.format(
              "   closure: path=%s at-slot=%s%n",
              get(f, col, "closure_path"), orDash(get(f, col, "closure_at_slot"))));
      out.append(
          String.format(
              "   vote:    cast=%s seats=%s%n",
              get(f, col, "voted"), get(f, col, "seats_signed")));
      out.append(String.format("   detail:  %s%n", orDash(get(f, col, "detail"))));
      out.append(String.format("   ts:      %s%n", get(f, col, "ts_iso")));
    }
    if (misses == 0) {
      out.append("no misses — every votable EB was voted 🎯\n");
    } else {
      out.append("by reason: ");
      byReason.entrySet().stream()
          .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
          .forEach(e -> out.append(e.getKey()).append('=').append(e.getValue()).append(' '));
      out.append('\n');
    }
    if (movedPast > 0 || unknownReconciled > 0) {
      // Structural, not actionable: spec-prescribed non-votes + reconciled phantom sightings.
      out.append(
          String.format(
              "structural: moved-past=%d (spec ChainTipDoesNotAnnounce non-votes)"
                  + " · unknown-rb-reconciled=%d (vote/announce races with a later same-rb row)%n",
              movedPast, unknownReconciled));
    }
    String rate = votable == 0 ? "n/a" : String.format("%.1f%%", 100.0 * voted / votable);
    out.append(
        String.format(
            "headline: votable=%d voted=%d (%s) · catch-up-excluded=%d · moved-past-excluded=%d"
                + " · goal 100%%%n",
            votable, voted, rate, catchup, movedPast));
    return out.toString();
  }

  private static Map<String, Integer> columnIndex(String header) {
    Map<String, Integer> col = new HashMap<>();
    String[] names = header.trim().split(",", -1);
    for (int i = 0; i < names.length; i++) {
      col.put(names[i], i);
    }
    return col;
  }

  private static String get(String[] fields, Map<String, Integer> col, String name) {
    Integer i = col.get(name);
    return i == null || i >= fields.length ? "" : fields[i].trim();
  }

  private static String orDash(String s) {
    return s.isEmpty() ? "—" : s;
  }
}
