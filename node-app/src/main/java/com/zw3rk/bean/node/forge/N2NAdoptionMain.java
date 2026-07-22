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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.node.NetworkTarget;
import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv.Verdict;
import com.zw3rk.bean.node.forge.ForgeMetricsCsv.ForgedBlock;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain.Target;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * SHADOW CLI: the wire-native twin of {@link SentryAdoptionMain} / {@link
 * ForgeAdoptionAuthoritativeMain}. It reaches an adoption verdict for every block we forged by
 * asking live network peers over N2N ChainSync ({@link N2NAdoptionOracle}) — <b>no external
 * indexer</b> — driven through the SAME {@link ForgeAdoptionAuthoritative#refresh} merge logic
 * (idempotent terminal verdicts, settle-window guard, two-strike ORPHANED confirm) as the
 * Koios/KleioScan path.
 *
 * <p>Writes a SEPARATE CSV — {@code forge-adoption-n2n-<net>.csv} — so its verdicts can be diffed
 * against the authoritative {@code forge-adoption-authoritative-<net>.csv} over an epoch before
 * anyone wires it into the report/PDF path. Never reads or writes the authoritative CSV, and never
 * changes the existing {@code forgeAdoptionAuthoritative} task. The shadow→primary flip stays
 * owner-gated.
 *
 * <p><b>Quorum peer set (task choice: bean's follow peers + IOG upstream).</b> The default peer is
 * the canonical IOG upstream for the network ({@link NetworkTarget#resolve}); add more with
 * repeatable {@code --peer net:host:port:magic} — pass bean's live follow peers / relays to widen
 * the quorum and its independence. The producer's own address is deliberately NOT a default: a
 * stranded producer's own view calls its private fork canonical (that is the bias this oracle
 * exists to escape).
 *
 * <pre>
 * Args (all optional except --network):
 *   --network &lt;preview|preprod|mainnet|leios&gt;   which network (required)
 *   --metrics &lt;path&gt;   forge-metrics CSV        (default forge-metrics-&lt;net&gt;.csv)
 *   --out     &lt;path&gt;   n2n-shadow CSV          (default forge-adoption-n2n-&lt;net&gt;.csv)
 *   --peer net:host:port:magic   extra quorum peer (repeatable; IOG upstream is always included)
 *   --min-confirmations N  depth a peer must bury the block to vote ADOPTED (default 3)
 *   --orphan-gap        N  blocks a peer must be past the height without it to vote ORPHANED (def 3)
 *   --orphan-max-depth  N  max depth at which a not-found still counts as orphan evidence (def 2160,
 *                          = k; beyond it a possibly-windowed peer's miss is uninformative)
 *   --min-peers         N  min reachable witnesses for any non-UNKNOWN verdict (default 1)
 *   --timeout-ms        N  per-peer probe timeout (default 6000)
 *   --settle-slots      N  settle window in slots, gates whether refresh() probes at all (def 120)
 *   --now-slot          N  "tip" slot for settling (default = max slot in the metrics CSV)
 *   --orphan-confirm-gap-minutes N  min gap between two empty (ORPHANED) answers (FORGE-2, def 10)
 *   --dry-run           do not write the out CSV, just print the summary
 *   --verbose           print each block's verdict
 * </pre>
 */
public final class N2NAdoptionMain {

  private N2NAdoptionMain() {}

  public static void main(String[] args) throws Exception {
    Parsed p = parseArgs(args);
    String network = p.opt.get("network");
    if (network == null || network.isBlank()) {
      System.err.println(
          "usage: N2NAdoptionMain --network <preview|preprod|mainnet|leios> [--metrics f] [--out f]"
              + " [--peer net:host:port:magic ...] [--min-confirmations N] [--orphan-gap N]"
              + " [--min-peers N] [--timeout-ms N] [--settle-slots N] [--now-slot N]"
              + " [--orphan-confirm-gap-minutes N] [--dry-run] [--verbose]");
      System.exit(2);
      return;
    }

    Path metrics = Path.of(p.opt.getOrDefault("metrics", "forge-metrics-" + network + ".csv"));
    Path out = Path.of(p.opt.getOrDefault("out", "forge-adoption-n2n-" + network + ".csv"));
    int minConfirmations =
        Integer.parseInt(
            p.opt.getOrDefault(
                "min-confirmations",
                Integer.toString(N2NAdoptionOracle.DEFAULT_MIN_CONFIRMATIONS)));
    long orphanGap =
        Long.parseLong(
            p.opt.getOrDefault("orphan-gap", Long.toString(N2NAdoptionOracle.DEFAULT_ORPHAN_GAP)));
    long orphanMaxDepth =
        Long.parseLong(
            p.opt.getOrDefault(
                "orphan-max-depth", Long.toString(N2NAdoptionOracle.DEFAULT_ORPHAN_MAX_DEPTH)));
    int minPeers =
        Integer.parseInt(
            p.opt.getOrDefault(
                "min-peers", Integer.toString(N2NAdoptionOracle.DEFAULT_MIN_REACHABLE)));
    Duration timeout =
        Duration.ofMillis(
            Long.parseLong(
                p.opt.getOrDefault(
                    "timeout-ms", Long.toString(N2NAdoptionOracle.DEFAULT_TIMEOUT.toMillis()))));
    long settleSlots = Long.parseLong(p.opt.getOrDefault("settle-slots", "120"));
    Duration orphanConfirmGap =
        Duration.ofMinutes(Long.parseLong(p.opt.getOrDefault("orphan-confirm-gap-minutes", "10")));
    boolean dryRun = p.opt.containsKey("dry-run");
    boolean verbose = p.opt.containsKey("verbose");

    // Quorum = IOG upstream (always) + any operator-supplied --peer targets, de-duplicated.
    List<Target> peers = resolvePeers(network, p.peers);

    List<ForgedBlock> forged =
        ForgeMetricsCsv.read(metrics).stream()
            .sorted(Comparator.comparingLong(ForgedBlock::slot))
            .toList();
    if (forged.isEmpty()) {
      System.err.printf("no forged blocks in %s — nothing to do%n", metrics);
      return;
    }
    // The oracle needs [slot, hash] to build a point; map blockNo -> slot from the same CSV.
    Map<Long, Long> blockNoToSlot = new TreeMap<>();
    for (ForgedBlock b : forged) {
      blockNoToSlot.put(b.blockNo(), b.slot());
    }

    long maxSlot = forged.stream().mapToLong(ForgedBlock::slot).max().orElse(0L);
    long nowSlot = Long.parseLong(p.opt.getOrDefault("now-slot", Long.toString(maxSlot)));
    long settleFloor = nowSlot - settleSlots;

    Map<String, Verdict> prior = AuthoritativeVerdictCsv.readByHash(out);
    N2NAdoptionOracle oracle =
        new N2NAdoptionOracle(
            peers,
            blockNoToSlot,
            N2NAdoptionOracle.wireProber(timeout),
            minConfirmations,
            orphanGap,
            orphanMaxDepth,
            minPeers);

    System.err.printf(
        "n2n-adoption (%s): quorum of %d peer(s) [%s], minConf=%d orphanGap=%d minPeers=%d%n",
        network,
        peers.size(),
        String.join(", ", peers.stream().map(t -> t.host() + ":" + t.port()).toList()),
        minConfirmations,
        orphanGap,
        minPeers);

    List<Verdict> verdicts =
        ForgeAdoptionAuthoritative.refresh(
            forged,
            prior,
            slot -> slot <= settleFloor,
            oracle,
            () -> Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
            () -> {}, // no external rate-limit: peers are our own network, not a public API
            orphanConfirmGap);

    if (verbose) {
      for (Verdict v : verdicts) {
        System.out.printf("  %d  %s  %s  %s%n", v.blockNo(), v.hash(), v.status(), v.checkedAt());
      }
    }

    long adopted = verdicts.stream().filter(v -> v.status() == AdoptionStatus.ADOPTED).count();
    long orphaned = verdicts.stream().filter(v -> v.status() == AdoptionStatus.ORPHANED).count();
    long unknown = verdicts.stream().filter(v -> v.status() == AdoptionStatus.UNKNOWN).count();
    System.out.printf(
        "n2n-adoption shadow (%s): %d verdict(s) — ADOPTED=%d ORPHANED=%d UNKNOWN=%d%n",
        network, verdicts.size(), adopted, orphaned, unknown);

    if (!dryRun) {
      AuthoritativeVerdictCsv.write(out, verdicts);
      System.err.printf("n2n-adoption: wrote %d verdict(s) → %s%n", verdicts.size(), out);
    }
  }

  /**
   * The quorum peer set: the canonical IOG upstream for {@code network} (always) plus any {@code
   * --peer net:host:port:magic} targets, de-duplicated by host:port so a repeated upstream
   * collapses.
   */
  static List<Target> resolvePeers(String network, List<String> extraSpecs) {
    Map<String, Target> byEndpoint = new LinkedHashMap<>();
    NetworkTarget nt = NetworkTarget.resolve(network);
    Target upstream = new Target(network, nt.host(), nt.port(), nt.magic());
    byEndpoint.put(upstream.host() + ":" + upstream.port(), upstream);
    for (String spec : extraSpecs) {
      Target t = RelayFleetHealthMain.parseTarget(spec);
      byEndpoint.putIfAbsent(t.host() + ":" + t.port(), t);
    }
    return List.copyOf(byEndpoint.values());
  }

  /**
   * Parsed args: a {@code --key value}/{@code --flag} map plus the repeatable {@code --peer} list.
   */
  private record Parsed(Map<String, String> opt, List<String> peers) {}

  private static Parsed parseArgs(String[] args) {
    Map<String, String> m = new LinkedHashMap<>();
    List<String> peers = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      String a = args[i];
      if (!a.startsWith("--")) {
        continue;
      }
      String key = a.substring(2);
      String value = (i + 1 < args.length && !args[i + 1].startsWith("--")) ? args[++i] : "";
      if (key.equals("peer")) {
        if (!value.isBlank()) {
          peers.add(value);
        }
      } else {
        m.put(key, value);
      }
    }
    return new Parsed(m, peers);
  }
}
