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
import com.zw3rk.bean.node.relay.RelayFleetHealthMain.Fork;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain.HealthRow;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain.Target;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * An ACTIVE, self-contained network-fork CLI: {@code fork-scan} polls an arbitrary set of nodes and
 * reports same-height/different-hash forks across them; {@code am-i-forked} answers the sharper
 * question a block producer's operator actually needs — is <em>our</em> producer's tip on the
 * branch the wider network holds, or is it forging ahead on a private fork (the leios-512 signature
 * — {@code lode/handoff/} / the AHEAD-on-a-private-fork RCA)?
 *
 * <p>Both subcommands are a thin CLI shell around code that already exists and is already tested:
 * the transport + TSV-free probe is {@link RelayFleetHealthMain#probe} (handshake + one ChainSync
 * {@code findIntersect}, called with {@link Point#ORIGIN} so only the peer's own served tip is
 * learned — no intersect-based lag computation is needed here), and the same-height/different-hash
 * grouping is {@link RelayFleetHealthMain#detectForks} + {@link
 * RelayFleetHealthMain#renderForkSection}. This class adds only: CLI parsing, a compact per-target
 * table, and the {@link #classifyProducer} verdict that turns a producer probe + a set of reference
 * probes into one of five plain-English answers.
 *
 * <p>Each probed target is given its own {@code region} label ({@code <tag>:<host>:<port>}, where
 * {@code <tag>} is {@code --region} or the literal role for the producer) rather than the uniform
 * {@code --region} value alone — {@link RelayFleetHealthMain.Fork#regionsByHash} names branches by
 * region, so a unique per-endpoint label is what makes the reused {@code ⑂ FORK} section actually
 * name <em>which</em> endpoint sits on which branch instead of printing the same tag twice.
 */
public final class NetworkForkMain {

  private NetworkForkMain() {}

  /** The default per-probe timeout ({@code --timeout <ms>}), matching a quick interactive scan. */
  private static final long DEFAULT_TIMEOUT_MILLIS = 4000L;

  private static final int UNKNOWN_EXIT_CODE = 1;
  private static final int USAGE_EXIT_CODE = 2;

  // --- am-i-forked verdict ------------------------------------------------------

  /**
   * The five possible answers to "is our producer on the network's branch?" — see {@link
   * #classifyProducer} for the precedence rules that decide between them.
   */
  public enum ForkStatus {
    AGREED,
    FORKED,
    AHEAD,
    BEHIND,
    UNKNOWN
  }

  /**
   * The verdict for one {@code am-i-forked} run: {@code producerBlockNo}/{@code producerHash} echo
   * the producer's own served tip (as probed, whatever its reachability), {@code networkMaxBlockNo}
   * is the highest block number seen among the reachable, hash-known reference rows ({@code -1}
   * when that set is empty), and {@code detail} is the one-line human-readable explanation rendered
   * alongside {@code status}.
   */
  public record ForkVerdict(
      ForkStatus status,
      long producerBlockNo,
      String producerHash,
      long networkMaxBlockNo,
      String detail) {}

  /**
   * Pure, unit-testable verdict function — no I/O, just {@link HealthRow} data already probed by
   * {@link #main}. Rules are evaluated in this fixed order (FORKED is checked first: a same-height
   * hash conflict against any reference is definitive and must win over every other signal,
   * including one that would otherwise look like a clean AHEAD or AGREED read):
   *
   * <ol>
   *   <li>producer unreachable / unknown tip ⇒ {@link ForkStatus#UNKNOWN}.
   *   <li>no reachable, hash-known reference row ⇒ {@link ForkStatus#UNKNOWN}.
   *   <li>any reference at the producer's height with a <b>different</b> hash ⇒ {@link
   *       ForkStatus#FORKED} — a real fork, checked before anything else.
   *   <li>else any reference at the producer's height with the <b>same</b> hash ⇒ {@link
   *       ForkStatus#AGREED} — the producer sits on a block the network also holds.
   *   <li>else the producer's height is strictly above every reference ⇒ {@link ForkStatus#AHEAD} —
   *       the leios-512 private-fork signature: forging above everything the network shows.
   *   <li>else ⇒ {@link ForkStatus#BEHIND} — merely lagging; same-branch is unconfirmed without
   *       walking ancestors (the Phase-3 {@code diverge} tool, out of scope here).
   * </ol>
   */
  public static ForkVerdict classifyProducer(HealthRow producer, List<HealthRow> network) {
    if (producer == null || !producer.reachable() || producer.tipBlockNo() < 0) {
      return new ForkVerdict(
          ForkStatus.UNKNOWN,
          producer == null ? -1L : producer.tipBlockNo(),
          producer == null ? "" : producer.tipHash(),
          -1L,
          "producer unreachable");
    }

    List<HealthRow> reference =
        network.stream()
            .filter(
                r ->
                    r.reachable()
                        && r.tipBlockNo() >= 0
                        && r.tipHash() != null
                        && !r.tipHash().isEmpty())
            .toList();
    if (reference.isEmpty()) {
      return new ForkVerdict(
          ForkStatus.UNKNOWN,
          producer.tipBlockNo(),
          producer.tipHash(),
          -1L,
          "no reachable network reference");
    }

    long networkMax = reference.stream().mapToLong(HealthRow::tipBlockNo).max().orElse(-1L);

    // Rule 3 (checked first, on purpose): a same-height, different-hash reference is a real fork —
    // definitive, regardless of what the AHEAD/AGREED signals below would otherwise say.
    for (HealthRow r : reference) {
      if (r.tipBlockNo() == producer.tipBlockNo() && !r.tipHash().equals(producer.tipHash())) {
        return new ForkVerdict(
            ForkStatus.FORKED,
            producer.tipBlockNo(),
            producer.tipHash(),
            networkMax,
            "fork at block "
                + producer.tipBlockNo()
                + ": producer holds "
                + producer.tipHash()
                + ", network ("
                + r.region()
                + ") holds "
                + r.tipHash());
      }
    }

    // Rule 4: an agreeing reference at the same height.
    boolean agreed =
        reference.stream()
            .anyMatch(
                r ->
                    r.tipBlockNo() == producer.tipBlockNo()
                        && r.tipHash().equals(producer.tipHash()));
    if (agreed) {
      return new ForkVerdict(
          ForkStatus.AGREED,
          producer.tipBlockNo(),
          producer.tipHash(),
          networkMax,
          "producer's tip (block " + producer.tipBlockNo() + ") is held by the network");
    }

    // Rule 5: strictly above every reference — the private-fork signature.
    if (producer.tipBlockNo() > networkMax) {
      return new ForkVerdict(
          ForkStatus.AHEAD,
          producer.tipBlockNo(),
          producer.tipHash(),
          networkMax,
          "⚠ producer is "
              + (producer.tipBlockNo() - networkMax)
              + " blocks above network tip — possible private fork; see the leios-512 RCA");
    }

    // Rule 6: merely behind — same-branch unconfirmed without an ancestor walk.
    return new ForkVerdict(
        ForkStatus.BEHIND,
        producer.tipBlockNo(),
        producer.tipHash(),
        networkMax,
        "producer is behind the network tip with no same-height reference to compare against;"
            + " same-branch is unconfirmed (needs a divergence walk / Phase-3 diverge)");
  }

  // --- CLI ------------------------------------------------------------------------

  public static void main(String[] args) throws Exception {
    if (args.length == 0) {
      printUsage();
      System.exit(USAGE_EXIT_CODE);
      return;
    }
    String[] rest = Arrays.copyOfRange(args, 1, args.length);
    int exit =
        switch (args[0]) {
          case "fork-scan" -> runForkScan(rest);
          case "am-i-forked" -> runAmIForked(rest);
          default -> {
            printUsage();
            yield USAGE_EXIT_CODE;
          }
        };
    System.exit(exit);
  }

  private static void printUsage() {
    System.err.println(
        "usage: NetworkForkMain fork-scan [--timeout <ms>] [--region <label>]"
            + " <net:host:port:magic> …");
    System.err.println(
        "       NetworkForkMain am-i-forked --producer <net:host:port:magic> [--timeout <ms>]"
            + " [--region <label>] <ref-target> …");
  }

  /** {@code fork-scan <target>...} — probe every target, print the table, then the fork section. */
  private static int runForkScan(String[] args) {
    Duration timeout = Duration.ofMillis(DEFAULT_TIMEOUT_MILLIS);
    String region = "scan";
    List<Target> targets = new ArrayList<>();

    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--timeout" -> timeout = Duration.ofMillis(Long.parseLong(args[++i]));
        case "--region" -> region = args[++i];
        default -> targets.add(RelayFleetHealthMain.parseTarget(args[i]));
      }
    }
    if (targets.isEmpty()) {
      System.err.println(
          "usage: fork-scan [--timeout <ms>] [--region <label>] <net:host:port:magic> …");
      return USAGE_EXIT_CODE;
    }

    List<HealthRow> rows = probeAll(region, targets, timeout);
    System.out.print(renderCompactTable(rows));
    List<Fork> forks = RelayFleetHealthMain.detectForks(rows);
    System.out.print(RelayFleetHealthMain.renderForkSection(forks));
    return forks.isEmpty() ? 0 : RelayFleetHealthMain.FORK_EXIT_CODE;
  }

  /**
   * {@code am-i-forked --producer <target> <ref-target>...} — probe the producer + references,
   * classify, print the verdict prominently followed by the evidence rows.
   */
  private static int runAmIForked(String[] args) {
    Duration timeout = Duration.ofMillis(DEFAULT_TIMEOUT_MILLIS);
    String region = "scan";
    Target producerTarget = null;
    List<Target> refTargets = new ArrayList<>();

    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--timeout" -> timeout = Duration.ofMillis(Long.parseLong(args[++i]));
        case "--region" -> region = args[++i];
        case "--producer" -> producerTarget = RelayFleetHealthMain.parseTarget(args[++i]);
        default -> refTargets.add(RelayFleetHealthMain.parseTarget(args[i]));
      }
    }
    if (producerTarget == null || refTargets.isEmpty()) {
      System.err.println(
          "usage: am-i-forked --producer <net:host:port:magic> [--timeout <ms>]"
              + " [--region <label>] <ref-target> …");
      return USAGE_EXIT_CODE;
    }

    HealthRow producerRow =
        RelayFleetHealthMain.probe(
            region + ":producer:" + producerTarget.host() + ":" + producerTarget.port(),
            producerTarget,
            Point.ORIGIN,
            timeout);
    List<HealthRow> refRows = probeAll(region, refTargets, timeout);

    ForkVerdict verdict = classifyProducer(producerRow, refRows);

    List<HealthRow> evidence = new ArrayList<>();
    evidence.add(producerRow);
    evidence.addAll(refRows);

    System.out.println(renderVerdict(verdict));
    System.out.print(renderCompactTable(evidence));

    return switch (verdict.status()) {
      case AGREED, BEHIND -> 0;
      case FORKED, AHEAD -> RelayFleetHealthMain.FORK_EXIT_CODE;
      case UNKNOWN -> UNKNOWN_EXIT_CODE;
    };
  }

  /** Probe every target, tagging each row's region {@code <region>:<host>:<port>} for identity. */
  private static List<HealthRow> probeAll(String region, List<Target> targets, Duration timeout) {
    List<HealthRow> rows = new ArrayList<>(targets.size());
    for (Target t : targets) {
      rows.add(
          RelayFleetHealthMain.probe(
              region + ":" + t.host() + ":" + t.port(), t, Point.ORIGIN, timeout));
    }
    return rows;
  }

  private static String renderVerdict(ForkVerdict v) {
    return "⑂ VERDICT: "
        + v.status()
        + " — producer tip="
        + v.producerBlockNo()
        + " ("
        + shortHash(v.producerHash())
        + ") vs network max="
        + v.networkMaxBlockNo()
        + "\n"
        + v.detail();
  }

  /**
   * A compact per-target table: endpoint (region label) · reachable · blockNo · short-hash · slot.
   */
  private static String renderCompactTable(List<HealthRow> rows) {
    String[] headers = {"ENDPOINT", "NET", "REACH", "BLOCKNO", "HASH", "SLOT"};
    List<String[]> cells = new ArrayList<>();
    cells.add(headers);
    for (HealthRow r : rows) {
      cells.add(
          new String[] {
            r.region(),
            r.net(),
            r.reachable() ? "yes" : "no",
            r.tipBlockNo() >= 0 ? Long.toString(r.tipBlockNo()) : "-",
            shortHash(r.tipHash()),
            r.tipSlot() >= 0 ? Long.toString(r.tipSlot()) : "-"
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
    for (String[] row : cells) {
      for (int c = 0; c < cols; c++) {
        if (c > 0) {
          sb.append("  ");
        }
        sb.append(pad(row[c], width[c]));
      }
      sb.append('\n');
    }
    return sb.toString();
  }

  private static String pad(String s, int w) {
    return s.length() >= w ? s : s + " ".repeat(w - s.length());
  }

  /** The first 8 hex chars of a tip hash for a compact column, or {@code "-"} if unknown. */
  private static String shortHash(String hex) {
    if (hex == null || hex.isEmpty()) {
      return "-";
    }
    return hex.length() <= 8 ? hex : hex.substring(0, 8);
  }
}
