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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.GenesisVrfReplay;
import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Item 3: the single-peer from-genesis path wires a {@link HeaderMonitor} from the same
 * from-genesis seed the multi-peer validators take (η₀, genesis Praos params, genesis epochs,
 * empty initial stake / ocert) — MONITOR by default, ENFORCE under {@code --enforce-from-genesis}
 * — so the banner reports the wired fact instead of {@code OFF (not wired — no validation)}.
 */
final class Regression_from_genesis_header_monitor {

  private static ShelleyGenesis genesis() throws Exception {
    return B4Rig.shelley();
  }

  private static Path genesisFile(Path dir) throws Exception {
    Path file = dir.resolve("shelley-genesis.json");
    Files.writeString(file, B4Rig.text("shelley-genesis.json"));
    return file;
  }

  private static PraosParams praos() {
    return new PraosParams(2160, Ratio.of(1, 20), 129_600L, 62);
  }

  private static NetworkTarget target() {
    return new NetworkTarget("localhost", 3001, 164L);
  }

  @Test
  void monitorModeIsTheDefault(@TempDir Path dir) throws Exception {
    HeaderMonitor monitor =
        SnapshotBoot.buildFromGenesisHeaderMonitor(
            genesis(), genesisFile(dir), "leios", target(), praos(), null, null, false);
    assertNotNull(monitor, "the from-genesis boot wires a header monitor");
    assertFalse(monitor.enforcing(), "MONITOR by default — divergences are logged, never rejected");
    assertEquals(0L, monitor.currentEpoch(), "seeded at the genesis epoch");
  }

  @Test
  void enforceFlagArmsEnforce(@TempDir Path dir) throws Exception {
    HeaderMonitor monitor =
        SnapshotBoot.buildFromGenesisHeaderMonitor(
            genesis(), genesisFile(dir), "leios", target(), praos(), null, null, true);
    assertNotNull(monitor, "the from-genesis boot wires a header monitor");
    assertTrue(monitor.enforcing(), "--enforce-from-genesis arms ENFORCE on the header monitor");
  }

  @Test
  void seedIsEtaZeroOverTheGenesisBytes(@TempDir Path dir) throws Exception {
    ShelleyGenesis genesis = genesis();
    Path file = genesisFile(dir);
    HeaderMonitor monitor =
        SnapshotBoot.buildFromGenesisHeaderMonitor(
            genesis, file, "leios", target(), praos(), null, null, false);
    assertNotNull(monitor);
    PraosNonces expected =
        new GenesisVrfReplay(
                TPraosVrf.initialNonce(Files.readAllBytes(file)),
                EpochSchedule.fromGenesis(genesis.epochLength()),
                genesis.securityParam(),
                genesis.activeSlotsCoeff())
            .nonces();
    assertEquals(expected, monitor.nonces(), "the monitor is seeded at η₀, not the neutral nonce");
    assertEquals(
        1L,
        monitor.epochOfSlot(genesis.epochLength()),
        "the epoch schedule is the genesis epoch length");
  }

  @Test
  void unreadableSeedStaysUnwiredInMonitorMode(@TempDir Path dir) {
    HeaderMonitor monitor;
    try {
      monitor =
          SnapshotBoot.buildFromGenesisHeaderMonitor(
              genesis(),
              dir.resolve("absent-shelley-genesis.json"),
              "leios",
              target(),
              praos(),
              null,
              null,
              false);
    } catch (Exception e) {
      throw new AssertionError("MONITOR mode must degrade to unwired, not throw", e);
    }
    assertNull(monitor, "an unreadable seed leaves the follow unwired, loudly — as before");
  }

  @Test
  void unreadableSeedFailsClosedUnderEnforce(@TempDir Path dir) throws Exception {
    assertThrows(
        IllegalStateException.class,
        () ->
            SnapshotBoot.buildFromGenesisHeaderMonitor(
                genesis(),
                dir.resolve("absent-shelley-genesis.json"),
                "leios",
                target(),
                praos(),
                null,
                null,
                true),
        "ENFORCE over an unwired monitor must fail closed (A-HIGH-14)");
  }

  @Test
  void bannerReportsTheWiredHeaderMode() {
    String monitor =
        EnforcementPosture.banner(
            true, false, 0, true, true, true,
            MultiPeerBranchLedgerGate.Mode.parse(null), null, false, false);
    assertTrue(
        monitor.contains("header   : single-peer monitor"),
        "wired MONITOR reads as monitor, not OFF:\n" + monitor);
    String enforced =
        EnforcementPosture.banner(
            true, false, 0, true, true, true,
            MultiPeerBranchLedgerGate.Mode.parse(null), null, true, true);
    assertTrue(
        enforced.contains("header   : single-peer enforce (halts)"),
        "wired ENFORCE reads as enforce (halts):\n" + enforced);
  }
}
