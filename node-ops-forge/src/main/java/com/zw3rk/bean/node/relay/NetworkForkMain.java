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
import com.zw3rk.bean.node.forkoracle.BranchInfo;
import com.zw3rk.bean.node.forkoracle.ChainDag;
import com.zw3rk.bean.node.forkoracle.ChainSnapshot;
import com.zw3rk.bean.node.forkoracle.Divergence;
import com.zw3rk.bean.node.forkoracle.DivergenceAnalyzer;
import com.zw3rk.bean.node.forkoracle.SentryChainClient;
import com.zw3rk.bean.node.forkoracle.SentryChainException;
import com.zw3rk.bean.node.relay.N2nPeerHealth.Fork;
import com.zw3rk.bean.node.relay.N2nPeerHealth.HealthRow;
import com.zw3rk.bean.node.relay.N2nPeerHealth.Target;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * A network-fork CLI with three subcommands. Two are ACTIVE (poll live nodes over N2N, no external
 * dependency): {@code fork-scan} polls an arbitrary set of nodes and reports same-height/
 * different-hash forks across them; {@code am-i-forked} answers the sharper question a block
 * producer's operator actually needs — is <em>our</em> producer's tip on the branch the wider
 * network holds, or is it forging ahead on a private fork (the leios-512 signature — {@code
 * lode/handoff/} / the AHEAD-on-a-private-fork RCA)? The third, {@code diverge}, is PASSIVE — it
 * fetches the sentry fleet's {@code /v1/chain} fork-oracle window ({@link SentryChainClient}) and
 * answers the question {@code am-i-forked}'s BEHIND verdict explicitly defers: WHERE two competing
 * tips split from a common ancestor, and WHY (a same-slot VRF collision vs a propagation/height
 * race) — see {@link DivergenceAnalyzer#analyze}. A wire-only ancestor walk isn't possible ({@code
 * lode/plan/network-fork-visibility-and-adoption.md}'s Phase 2 scoping finding: {@code Point} has
 * no hash-only fetch), which is exactly why {@code diverge} needs the passive oracle instead.
 *
 * <p>{@code fork-scan}/{@code am-i-forked} are a thin CLI shell around code that already exists and
 * is already tested: the transport + TSV-free probe is {@link N2nPeerHealth#probe} (handshake + one
 * ChainSync {@code findIntersect}, called with {@link Point#ORIGIN} so only the peer's own served
 * tip is learned — no intersect-based lag computation is needed here), and the
 * same-height/different-hash grouping is {@link N2nPeerHealth#detectForks}. This class adds only:
 * CLI parsing, localized human-readable rendering, a compact per-target table, and the {@link
 * #classifyProducer} verdict that turns a producer probe + a set of reference probes into one of
 * five plain-English answers. {@code diverge} is likewise a thin CLI shell around {@link
 * DivergenceAnalyzer#analyze}/{@link DivergenceAnalyzer#analyzeAll} (both pure, unit-tested in
 * {@code DivergenceAnalyzerTest} without touching the network) — this class adds only: CLI parsing,
 * the {@link SentryChainClient} fetch, and human-readable rendering.
 *
 * <p>Each probed target is given its own {@code region} label ({@code <tag>:<host>:<port>}, where
 * {@code <tag>} is {@code --region} or the literal role for the producer) rather than the uniform
 * {@code --region} value alone — {@link Fork#regionsByHash} names branches by region, so a unique
 * per-endpoint label is what makes the localized {@code ⑂ FORK} section actually name
 * <em>which</em> endpoint sits on which branch instead of printing the same tag twice.
 */
public final class NetworkForkMain {

  private NetworkForkMain() {}

  /** The default per-probe timeout ({@code --timeout <ms>}), matching a quick interactive scan. */
  private static final long DEFAULT_TIMEOUT_MILLIS = 4000L;

  /** {@code diverge}'s default {@code /v1/chain} window, matching {@code fork-scan}'s quickness. */
  private static final int DEFAULT_DIVERGE_MINUTES = 30;

  private static final int UNKNOWN_EXIT_CODE = 1;
  private static final int USAGE_EXIT_CODE = 2;
  private static final int FORK_EXIT_CODE = 3;

  /**
   * {@code diverge} exits 1 on a fetch/parse failure ({@link SentryChainException}) — same code as
   * {@link #UNKNOWN_EXIT_CODE} (an unusable answer either way), named separately since the two
   * subcommands' failure conditions are unrelated.
   */
  private static final int FETCH_ERROR_EXIT_CODE = 1;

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
          case "diverge" -> runDiverge(rest);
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
    System.err.println(
        "       NetworkForkMain diverge --net <net> [--minutes <1..360>] [--a <hashA> --b <hashB>]"
            + " [--api-base <url>] [--auth <basic>]");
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
        default -> targets.add(N2nPeerHealth.parseTarget(args[i]));
      }
    }
    if (targets.isEmpty()) {
      System.err.println(
          "usage: fork-scan [--timeout <ms>] [--region <label>] <net:host:port:magic> …");
      return USAGE_EXIT_CODE;
    }

    List<HealthRow> rows = probeAll(region, targets, timeout);
    System.out.print(renderCompactTable(rows));
    List<Fork> forks = N2nPeerHealth.detectForks(rows);
    System.out.print(renderForkSection(forks));
    return forks.isEmpty() ? 0 : FORK_EXIT_CODE;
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
        case "--producer" -> producerTarget = N2nPeerHealth.parseTarget(args[++i]);
        default -> refTargets.add(N2nPeerHealth.parseTarget(args[i]));
      }
    }
    if (producerTarget == null || refTargets.isEmpty()) {
      System.err.println(
          "usage: am-i-forked --producer <net:host:port:magic> [--timeout <ms>]"
              + " [--region <label>] <ref-target> …");
      return USAGE_EXIT_CODE;
    }

    HealthRow producerRow =
        N2nPeerHealth.probe(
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
      case FORKED, AHEAD -> FORK_EXIT_CODE;
      case UNKNOWN -> UNKNOWN_EXIT_CODE;
    };
  }

  /**
   * {@code diverge --net <net> [--minutes <1..360>] [--a <hashA> --b <hashB>] [--api-base <url>]
   * [--auth <basic>]} — fetch the passive fork oracle's window and report WHERE two branches split
   * and WHY. Explicit mode ({@code --a}/{@code --b} both given) analyses that one pair; auto mode
   * (neither given) scans the whole window via {@link DivergenceAnalyzer#analyzeAll}. {@code
   * diverge} is a report, not a gate — it always exits 0 on a successful fetch, whether or not a
   * divergence was found, so it composes with a script that just wants the printed evidence.
   */
  private static int runDiverge(String[] args) {
    String net = null;
    int minutes = DEFAULT_DIVERGE_MINUTES;
    String hashA = null;
    String hashB = null;
    String apiBase = null;
    String auth = null;

    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--net" -> net = args[++i];
        case "--minutes" -> minutes = Integer.parseInt(args[++i]);
        case "--a" -> hashA = args[++i];
        case "--b" -> hashB = args[++i];
        case "--api-base" -> apiBase = args[++i];
        case "--auth" -> auth = args[++i];
        default -> {
          System.err.println("diverge: unrecognized argument '" + args[i] + "'");
          return USAGE_EXIT_CODE;
        }
      }
    }
    if (net == null || (hashA == null) != (hashB == null)) {
      System.err.println(
          "usage: diverge --net <net> [--minutes <1..360>] [--a <hashA> --b <hashB>]"
              + " [--api-base <url>] [--auth <basic>]");
      return USAGE_EXIT_CODE;
    }

    SentryChainClient client = buildChainClient(apiBase, auth);
    ChainSnapshot snapshot;
    try {
      snapshot = client.fetch(net, minutes);
    } catch (SentryChainException e) {
      System.err.println(
          "diverge: failed to fetch /v1/chain for network=" + net + ": " + e.getMessage());
      return FETCH_ERROR_EXIT_CODE;
    }
    ChainDag dag = ChainDag.of(snapshot.blocks());

    if (hashA != null) {
      Optional<Divergence> divergence = DivergenceAnalyzer.analyze(dag, hashA, hashB);
      if (divergence.isEmpty()) {
        System.out.println(
            "no common ancestor within the last "
                + minutes
                + " minutes for "
                + shortHash(hashA)
                + " vs "
                + shortHash(hashB));
        return 0;
      }
      System.out.print(renderDivergence(divergence.orElseThrow()));
      return 0;
    }

    List<Divergence> divergences = DivergenceAnalyzer.analyzeAll(dag, snapshot.blocks());
    if (divergences.isEmpty()) {
      System.out.println(
          "no forks in the last " + minutes + " minutes (all observed blocks on one spine)");
      return 0;
    }
    for (Divergence d : divergences) {
      System.out.print(renderDivergence(d));
    }
    return 0;
  }

  /**
   * Builds a {@link SentryChainClient} for {@code diverge}: {@code apiBase}/{@code auth} override
   * {@link SentryChainClient#DEFAULT_BASE_URL}/the env-or-default auth header when non-null,
   * mirroring {@link SentryChainClient#defaults()}'s own env fallback so an operator can override
   * just one of the two without losing the other's default.
   */
  private static SentryChainClient buildChainClient(String apiBase, String auth) {
    String baseUrl = apiBase != null ? apiBase : SentryChainClient.DEFAULT_BASE_URL;
    String authHeader = auth;
    if (authHeader == null) {
      String env = System.getenv(SentryChainClient.AUTH_ENV_VAR);
      authHeader = (env == null || env.isBlank()) ? SentryChainClient.DEFAULT_AUTH_HEADER : env;
    }
    return new SentryChainClient(baseUrl, authHeader, SentryChainClient.jdkTransport());
  }

  /**
   * Renders one {@link Divergence}: the fork point, then each branch (tip, length, issuing pools,
   * total body size, first post-anchor slot), then the {@link BattleKind} verdict line.
   */
  private static String renderDivergence(Divergence d) {
    StringBuilder sb = new StringBuilder();
    sb.append("⑂ fork point: block ")
        .append(d.anchorBlockNo())
        .append(" slot ")
        .append(d.anchorSlot())
        .append(" (")
        .append(shortHash(d.anchorHash()))
        .append(")\n");
    sb.append(renderBranch("A", d.branchA()));
    sb.append(renderBranch("B", d.branchB()));
    sb.append(renderBattleLine(d)).append('\n');
    return sb.toString();
  }

  private static String renderBranch(String label, BranchInfo b) {
    String pools =
        b.poolIds().stream().map(NetworkForkMain::shortHash).collect(Collectors.joining(", "));
    return "  branch "
        + label
        + ": tip "
        + shortHash(b.tipHash())
        + " (block "
        + b.tipBlockNo()
        + ") · len "
        + b.lengthFromAnchor()
        + " · pools ["
        + pools
        + "] · size "
        + b.totalBodySize()
        + "B · first slot "
        + (b.firstSlotAfterAnchor() < 0 ? "-" : Long.toString(b.firstSlotAfterAnchor()))
        + "\n";
  }

  private static String renderBattleLine(Divergence d) {
    return switch (d.battle()) {
      case SLOT_BATTLE ->
          "  ⚔ SLOT_BATTLE at slot "
              + d.branchA().firstSlotAfterAnchor()
              + ": pool "
              + shortHash(d.branchA().poolIds().get(0))
              + " vs "
              + shortHash(d.branchB().poolIds().get(0));
      case HEIGHT_RACE -> {
        int diff = d.branchA().lengthFromAnchor() - d.branchB().lengthFromAnchor();
        yield diff == 0
            ? "  → HEIGHT_RACE: branches are equal length ("
                + d.branchA().lengthFromAnchor()
                + " blocks each)"
            : diff > 0
                ? "  → HEIGHT_RACE: branch A leads by " + diff + " blocks"
                : "  → HEIGHT_RACE: branch B leads by " + (-diff) + " blocks";
      }
      case UNKNOWN -> "  ? UNKNOWN — one branch has no block after the fork point";
    };
  }

  /** Probe every target, tagging each row's region {@code <region>:<host>:<port>} for identity. */
  private static List<HealthRow> probeAll(String region, List<Target> targets, Duration timeout) {
    List<HealthRow> rows = new ArrayList<>(targets.size());
    for (Target t : targets) {
      rows.add(
          N2nPeerHealth.probe(region + ":" + t.host() + ":" + t.port(), t, Point.ORIGIN, timeout));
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
   * Renders the operator-facing fork grouping without widening {@link N2nPeerHealth}'s package
   * surface for an application-only presentation concern.
   */
  private static String renderForkSection(List<Fork> forks) {
    StringBuilder sb = new StringBuilder("\n⑂ FORK\n");
    if (forks.isEmpty()) {
      return sb.append("no forks: all reachable relays agree at each block height\n").toString();
    }
    for (Fork fork : forks) {
      sb.append(fork.net()).append(" @ block ").append(fork.blockNo()).append(":\n");
      for (Map.Entry<String, List<String>> branch : fork.regionsByHash().entrySet()) {
        sb.append("  ")
            .append(shortHash(branch.getKey()))
            .append(" -> ")
            .append(String.join(", ", branch.getValue()))
            .append('\n');
      }
    }
    return sb.toString();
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
