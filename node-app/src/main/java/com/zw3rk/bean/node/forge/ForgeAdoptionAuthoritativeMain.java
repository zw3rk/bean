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

import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv.Verdict;
import com.zw3rk.bean.node.forge.ForgeMetricsCsv.ForgedBlock;
import com.zw3rk.bean.node.forge.ForgeWinRateSummary.Summary;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * CLI that turns a {@code forge-metrics-<net>.csv} into the authoritative on-chain win-rate CSV
 * {@code forge-adoption-authoritative-<net>.csv} (task #152), by asking the {@link
 * ForgeAdoptionOracle} (#150) the real fate of every settled forged block. The forge report reads
 * this CSV as the <b>headline</b> win rate, replacing the proven-broken follow-back tracker.
 *
 * <p>It is idempotent (terminal verdicts are reused), rate-limit friendly (only newly-settled
 * blocks hit the network, paced by {@code --throttle-ms}), and never decides a block still inside
 * the settle window (which would risk a false ORPHANED on a not-yet-indexed hash).
 *
 * <pre>
 * Args (all optional except --network):
 *   --network &lt;preview|preprod|mainnet|leios&gt;   which oracle to use (required)
 *   --metrics  &lt;path&gt;    forge-metrics CSV       (default forge-metrics-&lt;net&gt;.csv)
 *   --out      &lt;path&gt;    authoritative CSV       (default forge-adoption-authoritative-&lt;net&gt;.csv)
 *   --outcomes &lt;path&gt;    forge-outcomes CSV      (default forge-outcomes-&lt;net&gt;.csv, for the loss split)
 *   --settle-slots N     settle window in slots  (default 1800 ≈ 30 min on a 1 s net; past Koios lag)
 *   --now-slot     N     "tip" slot for settling (default = max slot in the metrics CSV)
 *   --orphan-confirm-gap-minutes N  min wall-clock gap between the two empty Koios answers that
 *                        confirm a terminal ORPHANED (default 10; guards against indexer lag)
 *   --throttle-ms  N     pause after each oracle hit (default 250)
 *   --attempts     N     oracle retry budget       (default 3)
 *   --window       N     score only the last N forged blocks in the printed summary (0 = all;
 *                        default 0). The full verdict list is still written to the out CSV — the
 *                        window only narrows the printed headline to a RECENT rolling win rate.
 *   --dry-run            do not write the out CSV, just print the summary
 *   --verbose            print each block's verdict
 * </pre>
 */
public final class ForgeAdoptionAuthoritativeMain {

  private ForgeAdoptionAuthoritativeMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opt = parseArgs(args);
    String network = opt.get("network");
    if (network == null || network.isBlank()) {
      System.err.println(
          "usage: ForgeAdoptionAuthoritativeMain --network <preview|preprod|mainnet|leios>"
              + " [--metrics f] [--out f] [--outcomes f] [--settle-slots N] [--now-slot N]"
              + " [--orphan-confirm-gap-minutes N] [--throttle-ms N] [--attempts N] [--window N]"
              + " [--dry-run] [--verbose]");
      System.exit(2);
      return;
    }
    Path metrics = Path.of(opt.getOrDefault("metrics", "forge-metrics-" + network + ".csv"));
    Path out = Path.of(opt.getOrDefault("out", "forge-adoption-authoritative-" + network + ".csv"));
    Path outcomes = Path.of(opt.getOrDefault("outcomes", "forge-outcomes-" + network + ".csv"));
    // FORGE-2: the settle window must sit well past worst-case Koios indexer lag, or a genuinely
    // adopted block whose hash Koios has simply not indexed yet is queried too early, gets an empty
    // (ORPHANED) answer, and — before the two-strike guard below — was recorded orphaned forever.
    // 1800 slots ≈ 30 min on a 1 s net (was 120 ≈ 2 min, inside Koios lag). Overridable.
    long settleSlots = Long.parseLong(opt.getOrDefault("settle-slots", "1800"));
    // FORGE-2: a single empty Koios answer is provisional, never a terminal ORPHANED. ORPHANED
    // becomes terminal only after a SECOND empty answer at least this many minutes later (so lag,
    // which clears within minutes, cannot lock a false ORPHANED). Overridable.
    long orphanConfirmGapMinutes =
        Long.parseLong(opt.getOrDefault("orphan-confirm-gap-minutes", "10"));
    Duration orphanConfirmGap = Duration.ofMinutes(orphanConfirmGapMinutes);
    long throttleMs = Long.parseLong(opt.getOrDefault("throttle-ms", "250"));
    int attempts = Integer.parseInt(opt.getOrDefault("attempts", "3"));
    int window = Integer.parseInt(opt.getOrDefault("window", "0"));
    boolean dryRun = opt.containsKey("dry-run");
    boolean verbose = opt.containsKey("verbose");

    List<ForgedBlock> forged =
        ForgeMetricsCsv.read(metrics).stream()
            .sorted(Comparator.comparingLong(ForgedBlock::slot))
            .toList();
    if (forged.isEmpty()) {
      System.err.printf("no forged blocks in %s — nothing to do%n", metrics);
      return;
    }
    long maxSlot = forged.stream().mapToLong(ForgedBlock::slot).max().orElse(0L);
    long nowSlot = Long.parseLong(opt.getOrDefault("now-slot", Long.toString(maxSlot)));
    long settleFloor = nowSlot - settleSlots;

    Map<String, Verdict> prior = AuthoritativeVerdictCsv.readByHash(out);
    ForgeAdoptionOracle oracle =
        ForgeAdoptionOracle.forNetwork(
            network,
            ForgeAdoptionOracle.jdkTransport(ForgeAdoptionOracle.DEFAULT_TIMEOUT),
            attempts,
            ForgeAdoptionOracle.DEFAULT_BACKOFF);

    Runnable throttle =
        () -> {
          if (throttleMs > 0) {
            try {
              Thread.sleep(Duration.ofMillis(throttleMs));
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
        };

    List<Verdict> verdicts =
        ForgeAdoptionAuthoritative.refresh(
            forged,
            prior,
            slot -> slot <= settleFloor,
            oracle,
            () -> Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
            throttle,
            orphanConfirmGap);

    if (verbose) {
      for (Verdict v : verdicts) {
        System.out.printf("  %d  %s  %s  %s%n", v.blockNo(), v.hash(), v.status(), v.checkedAt());
      }
    }

    Map<String, String> lossKinds = ForgeOutcomesCsv.readLossKindByHash(outcomes);
    // The printed headline is windowed to the most recent --window forges (0 = all); the full
    // verdict list below is still cached, so the window narrows only what an operator reads.
    Summary summary = ForgeWinRateSummary.ofWindow(verdicts, window, lossKinds);
    System.out.println(summary.render(network));

    if (!dryRun) {
      AuthoritativeVerdictCsv.write(out, verdicts);
      System.err.printf(
          "forge-adoption-authoritative: wrote %d verdict(s) → %s%n", verdicts.size(), out);
    }
  }

  /** Parse {@code --key value} / {@code --flag} pairs into a map (flags map to {@code ""}). */
  private static Map<String, String> parseArgs(String[] args) {
    java.util.Map<String, String> m = new java.util.LinkedHashMap<>();
    for (int i = 0; i < args.length; i++) {
      String a = args[i];
      if (!a.startsWith("--")) {
        continue;
      }
      String key = a.substring(2);
      if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
        m.put(key, args[++i]);
      } else {
        m.put(key, "");
      }
    }
    return m;
  }
}
