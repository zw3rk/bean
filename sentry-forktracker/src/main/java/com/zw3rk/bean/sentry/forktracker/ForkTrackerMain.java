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
package com.zw3rk.bean.sentry.forktracker;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Entry point for {@code bean-sentry-forktracker}. Layers an optional {@code .properties} file
 * (first arg, default {@code config/sentry-forktracker.properties}) under {@code
 * -Dsentry.<key>=<value>} overrides. Polls the ingest's event feed; {@code
 * forktracker.interval.millis=0} runs one pass and exits.
 */
public final class ForkTrackerMain {

  private ForkTrackerMain() {}

  public static void main(String[] args) throws InterruptedException {
    Path configFile = Path.of(args.length > 0 ? args[0] : "config/sentry-forktracker.properties");
    Properties props = new Properties();
    if (Files.exists(configFile)) {
      try (var in = Files.newInputStream(configFile)) {
        props.load(in);
      } catch (IOException e) {
        throw new UncheckedIOException("reading " + configFile, e);
      }
    }
    overlaySystemProperties(props);

    Path dataDir = Path.of(props.getProperty("forktracker.data.dir", "sentry-ingest-data"));
    Path outDir = Path.of(props.getProperty("forktracker.out.dir", "sentry-forks"));
    long interval = Long.parseLong(props.getProperty("forktracker.interval.millis", "5000").trim());
    // The settle-depth K (design §C.2): blocks a winning branch must lead the runner-up by before a
    // fork is resolved. Default to the security-param-flavoured DEFAULT_SETTLE_DEPTH.
    int settleDepth =
        Integer.parseInt(
            props
                .getProperty(
                    "forktracker.settle.depth", Integer.toString(ForkTracker.DEFAULT_SETTLE_DEPTH))
                .trim());

    // Optional: the enricher's block_contents.jsonl (block → tx-ids). When set, resolved forks also
    // get lost-tx-fate classification (tx_lost_fate.jsonl).
    String blockContents = props.getProperty("forktracker.block.contents", "").trim();
    Path blockContentsFile = blockContents.isEmpty() ? null : Path.of(blockContents);

    // Output/work bounds (#52, 2026-07-04 disk-full incident). windowSlots keeps only recent
    // (unsettled) forks; maxBranchHashes caps each row's block_hashes. Both default generously;
    // tune
    // down only if the box is memory/disk constrained.
    long windowSlots =
        Long.parseLong(
            props
                .getProperty(
                    "forktracker.window.slots", Long.toString(ForkTracker.DEFAULT_WINDOW_SLOTS))
                .trim());
    int maxBranchHashes =
        Integer.parseInt(
            props
                .getProperty(
                    "forktracker.branch.max.hashes",
                    Integer.toString(ForkTracker.DEFAULT_MAX_BRANCH_HASHES))
                .trim());

    ForkTracker tracker =
        new ForkTracker(
            dataDir, outDir, settleDepth, blockContentsFile, windowSlots, maxBranchHashes);
    System.err.printf(
        "🌿 bean-sentry-forktracker: data=%s out=%s interval=%dms settleDepth=%d"
            + " windowSlots=%d maxBranchHashes=%d lostTxFate=%b%n",
        dataDir,
        outDir,
        interval,
        settleDepth,
        windowSlots,
        maxBranchHashes,
        blockContentsFile != null);

    if (interval <= 0) {
      System.err.printf("found %d fork event(s); exiting (one-shot)%n", tracker.run());
      return;
    }
    AtomicBoolean running = new AtomicBoolean(true);
    Runtime.getRuntime().addShutdownHook(new Thread(() -> running.set(false)));
    while (running.get()) {
      tracker.run();
      Thread.sleep(interval);
    }
  }

  private static void overlaySystemProperties(Properties props) {
    String prefix = "sentry.";
    for (String name : System.getProperties().stringPropertyNames()) {
      if (name.startsWith(prefix) && name.length() > prefix.length()) {
        props.setProperty(name.substring(prefix.length()), System.getProperty(name));
      }
    }
  }
}
