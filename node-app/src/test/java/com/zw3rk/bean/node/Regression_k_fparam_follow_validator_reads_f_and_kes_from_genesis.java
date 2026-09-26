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

import com.zw3rk.bean.ledger.conway.Ratio;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Boot regression for <b>K-FPARAM</b> and <b>C-KESGEN</b> (2026-09-21 full-codebase adversarial
 * review): the follow path's Praos validator was built with compiled mainnet constants — f = 1/20,
 * a stabilisation window of {@code 80·k}, {@code slotsPerKESPeriod} 129 600 and {@code
 * maxKESEvolutions} 62 — while the forge read the genesis. All coincide on the public networks, so
 * nothing surfaced. On a genesis with f = 0.1 (the in-tree devnet), half the legitimate headers
 * fail the leader threshold under ENFORCE and the candidate nonce freezes at the wrong slot; on a
 * genesis with {@code maxKESEvolutions: 60} the op-cert window is two periods too wide.
 *
 * <p>The arm drives the <b>real</b> snapshot boot ({@link FullNodeMain#run}) to the follow seam
 * with a Preview-shaped genesis whose four Praos constants all differ from mainnet's, and reads
 * back the values the wired {@link HeaderMonitor} actually validates with. It lives in {@code
 * bootHarnessTest} (its own JVM) like every boot-driving class.
 */
final class Regression_k_fparam_follow_validator_reads_f_and_kes_from_genesis {

  private static final class StopBoot extends RuntimeException {}

  /** Preview's k — unchanged here, so the window difference is f alone. */
  private static final int PREVIEW_K = 432;

  /**
   * Preview's published genesis with f, slotsPerKESPeriod and maxKESEvolutions replaced by
   * devnet-like values. Each replacement is asserted to have happened, so a fixture drift cannot
   * turn the test vacuous.
   */
  private static Path devnetShapedGenesis(Path dir) throws Exception {
    String json;
    try (InputStream in =
        Regression_k_fparam_follow_validator_reads_f_and_kes_from_genesis.class.getResourceAsStream(
            "/genesis/preview-shelley-genesis.json")) {
      assertNotNull(in, "preview genesis fixture");
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    String patched =
        replaceOnce(
            replaceOnce(
                replaceOnce(json, "\"activeSlotsCoeff\": 0.05", "\"activeSlotsCoeff\": 0.1"),
                "\"maxKESEvolutions\": 62",
                "\"maxKESEvolutions\": 60"),
            "\"slotsPerKESPeriod\": 129600",
            "\"slotsPerKESPeriod\": 86400");
    Path file = dir.resolve("shelley-genesis.json");
    Files.writeString(file, patched);
    return file;
  }

  private static String replaceOnce(String s, String from, String to) {
    int at = s.indexOf(from);
    if (at < 0 || s.indexOf(from, at + 1) >= 0) {
      throw new IllegalStateException("fixture must contain exactly one " + from);
    }
    return s.substring(0, at) + to + s.substring(at + from.length());
  }

  private static BootProbe bootToSeam(String[] args) {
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

  private static HeaderMonitor bootDevnetShaped(Path dir) throws Exception {
    Path snap = SnapshotBootFixture.writeSnapshotDir(dir);
    String[] args = {
      "--network",
      "preview",
      "--shelley-genesis",
      devnetShapedGenesis(dir).toString(),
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
    HeaderMonitor monitor = bootToSeam(args).headerMonitor();
    assertNotNull(monitor, "the snapshot boot wires the Praos header monitor");
    return monitor;
  }

  /**
   * (−) K-FPARAM: the follow validator must check the leader threshold with the genesis f and
   * freeze the nonce at ⌈4k/f⌉. Red before the fix: {@code expected: <1/10> but was: <1/20>}.
   */
  @Test
  void theSnapshotFollowValidatorUsesTheGenesisF(@TempDir Path dir) throws Exception {
    HeaderMonitor monitor = bootDevnetShaped(dir);
    assertEquals(
        Ratio.of(1, 10),
        monitor.activeSlotCoeff(),
        "the genesis declares activeSlotsCoeff 0.1 — the leader threshold must use it, not 1/20");
    assertEquals(
        4L * PREVIEW_K * 10,
        monitor.randomnessStabilisationWindow(),
        "the stabilisation window is ⌈4k/f⌉ = 17 280 at f = 0.1, not 80·k = 34 560");
  }

  /**
   * (−) C-KESGEN: the follow validator must check op-cert windows with the genesis {@code
   * slotsPerKESPeriod} and {@code maxKESEvolutions}. Red before the fix: {@code expected: <86400>
   * but was: <129600>}.
   */
  @Test
  void theSnapshotFollowValidatorUsesTheGenesisKesBounds(@TempDir Path dir) throws Exception {
    HeaderMonitor monitor = bootDevnetShaped(dir);
    assertEquals(
        86_400L,
        monitor.slotsPerKesPeriod(),
        "the op-cert window must use the genesis slotsPerKESPeriod");
    assertEquals(
        60, monitor.maxKesEvolutions(), "the op-cert window must use the genesis maxKESEvolutions");
  }

  /**
   * (+) Preview's own genesis resolves exactly the values the compiled constants had: the fix moves
   * the source, it does not change a public network's behaviour.
   */
  @Test
  void previewsOwnGenesisResolvesThePublishedValues(@TempDir Path dir) throws Exception {
    Path snap = SnapshotBootFixture.writeSnapshotDir(dir);
    Path genesis = dir.resolve("shelley-genesis.json");
    try (InputStream in =
        Regression_k_fparam_follow_validator_reads_f_and_kes_from_genesis.class.getResourceAsStream(
            "/genesis/preview-shelley-genesis.json")) {
      assertNotNull(in, "preview genesis fixture");
      Files.write(genesis, in.readAllBytes());
    }
    String[] args = {
      "--network",
      "preview",
      "--shelley-genesis",
      genesis.toString(),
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
    HeaderMonitor monitor = bootToSeam(args).headerMonitor();
    assertNotNull(monitor, "the snapshot boot wires the Praos header monitor");
    assertEquals(Ratio.of(1, 20), monitor.activeSlotCoeff());
    assertEquals(80L * PREVIEW_K, monitor.randomnessStabilisationWindow());
    assertEquals(129_600L, monitor.slotsPerKesPeriod());
    assertEquals(62, monitor.maxKesEvolutions());
  }
}
