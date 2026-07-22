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
import com.zw3rk.bean.node.forkoracle.SentryChainClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * SHADOW CLI (Phase 3 consumer C): mirrors {@link ForgeAdoptionAuthoritativeMain}'s shape, but
 * sources its verdicts from the sentry fleet's passive fork oracle ({@link SentryAdoptionOracle},
 * {@code GET /v1/chain}) instead of Koios/KleioScan, driven through the SAME {@link
 * ForgeAdoptionAuthoritative#refresh} merge logic (idempotent terminal verdicts, settle-window
 * guard, two-strike ORPHANED confirm). Writes to a SEPARATE CSV — {@code
 * forge-adoption-sentry-<net>.csv} — so its verdicts can be diffed against the authoritative {@code
 * forge-adoption-authoritative-<net>.csv} over an epoch before anyone wires it into the report/PDF
 * path. Never reads or writes the authoritative CSV, and never changes the existing
 * Koios/KleioScan-backed {@code forgeAdoptionAuthoritative} task.
 *
 * <pre>
 * Args (all optional except --network):
 *   --network &lt;preview|preprod|mainnet|leios&gt;   which network to query (required)
 *   --metrics  &lt;path&gt;    forge-metrics CSV       (default forge-metrics-&lt;net&gt;.csv)
 *   --out      &lt;path&gt;    sentry-shadow CSV       (default forge-adoption-sentry-&lt;net&gt;.csv)
 *   --minutes  N         /v1/chain fetch window   (default 360 — the client's max reach)
 *   --settle-slots N     settle window in slots, gates whether refresh() asks the oracle at all
 *                        (default 120 — the sentry window is a real-time view, not subject to the
 *                        Koios-indexer-lag the authoritative path guards against)
 *   --now-slot     N     "tip" slot for settling  (default = max slot in the metrics CSV)
 *   --orphan-confirm-gap-minutes N  min wall-clock gap between two empty (ORPHANED) answers that
 *                        confirm a terminal ORPHANED (default 10; same two-strike guard as the
 *                        Koios/KleioScan path — FORGE-2)
 *   --dry-run            do not write the out CSV, just print the summary
 *   --verbose            print each block's verdict
 * </pre>
 */
public final class SentryAdoptionMain {

  private SentryAdoptionMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opt = parseArgs(args);
    String network = opt.get("network");
    if (network == null || network.isBlank()) {
      System.err.println(
          "usage: SentryAdoptionMain --network <preview|preprod|mainnet|leios> [--metrics f]"
              + " [--out f] [--minutes N] [--settle-slots N] [--now-slot N]"
              + " [--orphan-confirm-gap-minutes N] [--dry-run] [--verbose]");
      System.exit(2);
      return;
    }
    Path metrics = Path.of(opt.getOrDefault("metrics", "forge-metrics-" + network + ".csv"));
    Path out = Path.of(opt.getOrDefault("out", "forge-adoption-sentry-" + network + ".csv"));
    int minutes =
        Integer.parseInt(
            opt.getOrDefault("minutes", Integer.toString(SentryAdoptionOracle.DEFAULT_MINUTES)));
    long settleSlots = Long.parseLong(opt.getOrDefault("settle-slots", "120"));
    long orphanConfirmGapMinutes =
        Long.parseLong(opt.getOrDefault("orphan-confirm-gap-minutes", "10"));
    Duration orphanConfirmGap = Duration.ofMinutes(orphanConfirmGapMinutes);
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
    SentryAdoptionOracle oracle =
        new SentryAdoptionOracle(network, SentryChainClient.defaults(), minutes);

    List<Verdict> verdicts =
        ForgeAdoptionAuthoritative.refresh(
            forged,
            prior,
            slot -> slot <= settleFloor,
            oracle,
            () -> Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
            () -> {}, // no per-call throttle: the oracle fetches /v1/chain ONCE total, not per
                      // block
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
        "sentry-adoption shadow (%s): %d verdict(s) — ADOPTED=%d ORPHANED=%d UNKNOWN=%d%n",
        network, verdicts.size(), adopted, orphaned, unknown);

    if (!dryRun) {
      AuthoritativeVerdictCsv.write(out, verdicts);
      System.err.printf("sentry-adoption: wrote %d verdict(s) → %s%n", verdicts.size(), out);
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
