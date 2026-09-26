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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Boot regression for <b>KGP-RESIDUE</b> and <b>K-OBSOLETE</b>: drives the real snapshot boot
 * ({@link FullNodeMain#run}) to the follow seam and reads back what the composition root wired. It
 * lives in {@code bootHarnessTest} (its own JVM) through the {@code *Regression_k_fparam_*}
 * include, like every boot-driving class.
 *
 * <ul>
 *   <li>KGP-RESIDUE: the snapshot path's reward {@code 1/f} was a compiled 20 while the validators
 *       and the forge read the genesis f — a third copy of f.
 *   <li>K-OBSOLETE: the header monitor must read the ENACTED protocol major (the served pparams)
 *       for its ObsoleteNode check; unwired, the accept side could never halt.
 * </ul>
 */
final class Regression_k_fparam_kgp_residue_boot_wiring {

  private static final class StopBoot extends RuntimeException {}

  private static Path genesisWithF(Path dir, String f) throws Exception {
    String json;
    try (InputStream in =
        Regression_k_fparam_kgp_residue_boot_wiring.class.getResourceAsStream(
            "/genesis/preview-shelley-genesis.json")) {
      assertNotNull(in, "preview genesis fixture");
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    String from = "\"activeSlotsCoeff\": 0.05";
    int at = json.indexOf(from);
    if (at < 0 || json.indexOf(from, at + 1) >= 0) {
      throw new IllegalStateException("fixture must contain exactly one " + from);
    }
    Path file = dir.resolve("shelley-genesis.json");
    Files.writeString(file, json.replace(from, "\"activeSlotsCoeff\": " + f));
    return file;
  }

  private static BootProbe bootPreviewSnapshot(Path dir, String f) throws Exception {
    Path snap = SnapshotBootFixture.writeSnapshotDir(dir);
    String[] args = {
      "--network",
      "preview",
      "--shelley-genesis",
      genesisWithF(dir, f).toString(),
      "--db-dir",
      dir.toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--snapshot",
      snap.toString(),
      "--insecure-snapshot",
      "--peers",
      "127.0.0.1:3001",
    };
    BootProbe[] box = new BootProbe[1];
    BootHooks hook =
        probe -> {
          box[0] = probe;
          throw new StopBoot();
        };
    assertThrows(StopBoot.class, () -> FullNodeMain.run(args, hook));
    assertNotNull(box[0], "the hook must observe a BootProbe before run() unwinds");
    return box[0];
  }

  /**
   * (−) The live ledger tracker rewards with the genesis f: 1/f = 10 at f = 0.1. Red before the
   * fix: {@code expected: <10> but was: <20>}.
   */
  @Test
  void theSnapshotLedgerTrackerRewardsWithTheGenesisF(@TempDir Path dir) throws Exception {
    BootProbe probe = bootPreviewSnapshot(dir, "0.1");
    assertNotNull(probe.ledgerStateTracker(), "the snapshot boot wires the ledger tracker");
    assertEquals(10L, probe.ledgerStateTracker().slotCoeffInverse());
  }

  /** (+) Preview's own f = 0.05 still gives 20: a public network's rewards are unchanged. */
  @Test
  void previewsOwnFStillGivesTwenty(@TempDir Path dir) throws Exception {
    BootProbe probe = bootPreviewSnapshot(dir, "0.05");
    assertNotNull(probe.ledgerStateTracker());
    assertEquals(20L, probe.ledgerStateTracker().slotCoeffInverse());
  }

  /**
   * (−) K-OBSOLETE: the header monitor reads the snapshot's enacted protocol major for its
   * ObsoleteNode check. Red before the fix: the check did not exist (unwired reads -1), and a
   * supported enacted major must of course not trip it.
   */
  @Test
  void theHeaderMonitorReadsTheEnactedMajor(@TempDir Path dir) throws Exception {
    HeaderMonitor monitor = bootPreviewSnapshot(dir, "0.05").headerMonitor();
    assertNotNull(monitor, "the snapshot boot wires the Praos header monitor");
    long enacted = monitor.enactedProtocolMajor();
    assertTrue(
        enacted >= 9 && enacted <= HeaderMonitor.MAX_SUPPORTED_PROTOCOL_MAJOR,
        "the served enacted major is wired and supported, got " + enacted);
  }
}
