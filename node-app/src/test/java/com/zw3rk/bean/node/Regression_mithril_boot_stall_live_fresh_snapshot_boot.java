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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * mithril-boot-stall end to end, LIVE: a fresh Mithril snapshot boot with the documented relay
 * flags ({@code --peers <bootstrap> --ledger-peers 20}, multi-peer, branch ledger gate in its
 * shipped ENFORCE default) must adopt blocks and reach the tip. Before the fix it adopted nothing:
 * every peer was refused at the snapshot anchor (M3), and with the anchor positioned every first
 * branch was held as unjudgeable (C5).
 *
 * <p>Not part of {@code :node-app:test}: it dials the public network and runs for minutes. Run it
 * with {@code make mithril-boot-regression SNAPSHOT=<snapshots/preview/ledger/<slot>>
 * GENESIS=<config/preview/shelley-genesis.json>} (task {@code :node-app:mithrilBootRegression}). It
 * self-skips without both paths. Download the snapshot with {@code SnapshotMain --network preview}.
 */
final class Regression_mithril_boot_stall_live_fresh_snapshot_boot {

  private static final Pattern BEHIND =
      Pattern.compile("📶 sync: tip blk \\d+.*behind wall-clock (\\d+)s");

  @Test
  void aFreshSnapshotBootWithTheRelayFlagsAdoptsAndReachesTheTip() throws Exception {
    String snapshot = System.getProperty("bean.mithrilboot.snapshot");
    String genesis = System.getProperty("bean.mithrilboot.genesis");
    assumeTrue(snapshot != null && genesis != null, "set bean.mithrilboot.snapshot and .genesis");
    String network = System.getProperty("bean.mithrilboot.network", "preview");
    String peer =
        System.getProperty("bean.mithrilboot.peer", "preview-node.play.dev.cardano.org:3001");
    long budgetMillis = Long.getLong("bean.mithrilboot.budgetSeconds", 1_200L) * 1_000L;
    long reachedMillis = Long.getLong("bean.mithrilboot.tipWithinSeconds", 300L) * 1_000L;

    Path out = Path.of(System.getProperty("bean.mithrilboot.out", "build/mithril-boot-regression"));
    Files.createDirectories(out);
    Path db = Files.createTempDirectory(out.toAbsolutePath(), "db-");
    Path socket = Path.of("/tmp", "bean-mb-" + ProcessHandle.current().pid() + ".sock");
    List<String> cmd = new ArrayList<>();
    cmd.add(ProcessHandle.current().info().command().orElse("java"));
    cmd.add("--enable-native-access=ALL-UNNAMED");
    cmd.add("-Xmx5g");
    String sodium = System.getProperty("cardano.bean.libsodium.path");
    if (sodium != null && !sodium.isBlank()) {
      cmd.add("-Dcardano.bean.libsodium.path=" + sodium);
    }
    cmd.addAll(
        List.of(
            "-cp",
            System.getProperty("java.class.path"),
            FullNodeMain.class.getName(),
            "--network",
            network,
            "--shelley-genesis",
            genesis,
            "--snapshot",
            snapshot,
            "--db-dir",
            db.toString(),
            "--socket",
            socket.toString(),
            "--peers",
            peer,
            "--ledger-peers",
            "20",
            "--listen",
            Integer.toString(freePort()),
            "--metrics-port",
            Integer.toString(freePort())));

    Process node = new ProcessBuilder(cmd).redirectErrorStream(true).start();
    long adoptedRuns = 0;
    long hashOnly = 0;
    long held = 0;
    long reachedAt = -1;
    long started = System.currentTimeMillis();
    try (BufferedReader in =
            new BufferedReader(
                new InputStreamReader(node.getInputStream(), StandardCharsets.UTF_8));
        PrintWriter log = new PrintWriter(Files.newBufferedWriter(out.resolve("node.log")), true)) {
      String line;
      while (System.currentTimeMillis() - started < budgetMillis
          && (line = in.readLine()) != null) {
        log.println(line);
        if (line.contains("[multipeer] adopted run via")) {
          adoptedRuns++;
        } else if (line.contains("hash-only anchor refused")) {
          hashOnly++;
        } else if (line.contains("multi-peer branch NOT ledger-validated")) {
          held++;
        }
        Matcher m = BEHIND.matcher(line);
        if (adoptedRuns > 0 && m.find() && Long.parseLong(m.group(1)) * 1_000L < reachedMillis) {
          reachedAt = System.currentTimeMillis() - started;
          break;
        }
      }
    } finally {
      node.destroy();
      if (!node.waitFor(60, TimeUnit.SECONDS)) {
        node.destroyForcibly();
      }
      Files.deleteIfExists(socket);
    }
    assertEquals(0, hashOnly, "no peer refused at the snapshot anchor (M3)");
    assertEquals(0, held, "no first branch held as unjudgeable (C5)");
    assertTrue(adoptedRuns > 0, "the fresh snapshot boot adopted blocks");
    assertTrue(
        reachedAt >= 0,
        "reached the tip (a 📶 sync line within " + reachedMillis / 1000 + " s of wall-clock)");
  }

  private static int freePort() throws IOException {
    try (ServerSocket s = new ServerSocket(0)) {
      return s.getLocalPort();
    }
  }
}
