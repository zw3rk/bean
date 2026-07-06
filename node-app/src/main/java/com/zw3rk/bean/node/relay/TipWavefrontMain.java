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

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The dev-box aggregator of the tip-diffusion wavefront (TW-1 / task #173). The {@code
 * relay-tip-wavefront} make target's collector ({@code scripts/relay-fly-telemetry.sh}-style {@code
 * fetch_logs}) scrapes each machine's {@code 📥 [tip-arrival]} log lines into {@code OBS}-tagged
 * TSV (one per machine observation) and pipes them here on stdin; this reads them, {@link
 * TipWavefront#align aligns} by block hash across the fleet, and renders the recent-block
 * wavefront.
 *
 * <p>Mirrors {@link RelayFleetHealthMain}'s split-collect/aggregate shape (a shell collector + a
 * pure-Java aggregate over stdin), so it reuses the same {@code fly logs -j} pull and the same
 * Gradle-{@code JavaExec} plumbing — no new infra.
 *
 * <pre>
 *   … OBS-line collector … | gradle -q :node-app:relayTipWavefront -PwavefrontArgs="--aggregate [--recent N]"
 * </pre>
 */
public final class TipWavefrontMain {

  private TipWavefrontMain() {}

  /** Default number of most-recent blocks to render — a one-screen view. */
  static final int DEFAULT_RECENT = 12;

  /**
   * The pure aggregate: parse the collected {@code OBS} lines, align, render the recent-{@code
   * recentBlocks} wavefronts. Testable without stdin.
   */
  public static String run(List<String> obsLines, int recentBlocks) {
    return TipWavefront.aggregate(obsLines, Math.max(1, recentBlocks));
  }

  /** Parse {@code [--recent N]} out of the args, defaulting to {@link #DEFAULT_RECENT}. */
  static int recentFromArgs(String[] args) {
    for (int i = 0; i < args.length - 1; i++) {
      if ("--recent".equals(args[i])) {
        try {
          return Integer.parseInt(args[i + 1]);
        } catch (NumberFormatException ignored) {
          return DEFAULT_RECENT;
        }
      }
    }
    return DEFAULT_RECENT;
  }

  public static void main(String[] args) throws Exception {
    int recent = recentFromArgs(args);
    List<String> lines = new ArrayList<>();
    try (BufferedReader in =
        new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        lines.add(line);
      }
    }
    System.out.print(run(lines, recent));
  }
}
