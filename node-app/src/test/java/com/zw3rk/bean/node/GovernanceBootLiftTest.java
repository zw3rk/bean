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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.genesis.GenesisParamInputs;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WB-11: the Conway-translation version lift with the scheduled-birth exception. A scheduled
 * (configuration-triggered) boot keeps its genesis version across the epoch-0 transitions — the
 * 31-entry Conway array built from the WB-11 fixtures states 8.0 and must NOT lift — while the
 * legacy rule still lifts a sub-9 version to 9.0.
 */
final class GovernanceBootLiftTest {

  private static byte[] conwayArray8() throws Exception {
    String dir = "/genesis/wb11-major8/";
    ShelleyGenesis shelley =
        ShelleyGenesis.parse(
            new String(
                GovernanceBootLiftTest.class
                    .getResourceAsStream(dir + "genesis.shelley.json")
                    .readAllBytes(),
                StandardCharsets.UTF_8));
    GenesisPParams.Inputs in =
        GenesisParamInputs.parseConway(
            shelley,
            new String(
                GovernanceBootLiftTest.class
                    .getResourceAsStream(dir + "genesis.alonzo.json")
                    .readAllBytes(),
                StandardCharsets.UTF_8),
            new String(
                GovernanceBootLiftTest.class
                    .getResourceAsStream(dir + "genesis.conway.json")
                    .readAllBytes(),
                StandardCharsets.UTF_8));
    return GenesisPParams.toArray(GenesisPParams.buildConway(in));
  }

  @Test
  void scheduledBirthKeepsGenesisVersion() throws Exception {
    byte[] array = conwayArray8();
    assertEquals(8, Enact.protocolVersionOf(array).major());
    assertEquals(
        8,
        Enact.protocolVersionOf(GovernanceBoot.maybeLiftTranslation(array, Optional.of(Era.CONWAY)))
            .major());
  }

  @Test
  void legacyLiftStillRaisesSubNineToNine() throws Exception {
    byte[] array = conwayArray8();
    assertEquals(
        9,
        Enact.protocolVersionOf(GovernanceBoot.maybeLiftTranslation(array, Optional.empty()))
            .major());
  }

  private static ShelleyGenesis shelleyGenesis() throws Exception {
    String dir = "/genesis/wb11-major8/";
    return ShelleyGenesis.parse(
        new String(
            GovernanceBootLiftTest.class
                .getResourceAsStream(dir + "genesis.shelley.json")
                .readAllBytes(),
            StandardCharsets.UTF_8));
  }

  /**
   * WB-11 / Fable-B1: a scheduled Conway-or-later birth starts DRep tracking from genesis even
   * though its Shelley genesis major is 8 — upstream translates the epoch-0 chain into Conway with
   * a {@code def} VState (empty, tracked). Without a birth era the legacy major-only rule still
   * leaves a major-8 chain untracked, and a snapshot seed never starts tracked.
   */
  @Test
  void conwayBornMajor8StartsTracked() throws Exception {
    ShelleyGenesis shelley = shelleyGenesis();
    assertEquals(8, shelley.protocolMajor(), "fixture: the WB-11 genesis majors at 8");

    assertTrue(
        GovernanceBoot.fromGenesisGovState(null, Optional.of(shelley), Optional.of(Era.CONWAY))
            .drepActivity()
            .tracked(),
        "Conway-born major-8 tracks DRep expiries from genesis");
    assertTrue(
        GovernanceBoot.fromGenesisGovState(null, Optional.of(shelley), Optional.of(Era.DIJKSTRA))
            .drepActivity()
            .tracked(),
        "Dijkstra-born tracks DRep expiries from genesis");
    assertFalse(
        GovernanceBoot.fromGenesisGovState(null, Optional.of(shelley), Optional.empty())
            .drepActivity()
            .tracked(),
        "negative: no birth era keeps the legacy rule — major 8 stays untracked");
    assertFalse(
        GovernanceBoot.fromGenesisGovState(
                new byte[] {0x00}, Optional.of(shelley), Optional.of(Era.CONWAY))
            .drepActivity()
            .tracked(),
        "a snapshot seed never starts tracked, birth era or not");
  }

  /**
   * The legacy path stores the lift in the holder (RATIFY reads it downstream); a scheduled birth
   * only reads. A read-only lift would silently unlift the legacy path.
   */
  @Test
  void legacyLiftIsStoredAndScheduledBirthOnlyReads() throws Exception {
    java.util.concurrent.atomic.AtomicReference<byte[]> legacy =
        new java.util.concurrent.atomic.AtomicReference<>(conwayArray8());
    assertEquals(
        9,
        Enact.protocolVersionOf(GovernanceBoot.readOrLiftStored(legacy, Optional.empty())).major());
    assertEquals(9, Enact.protocolVersionOf(legacy.get()).major(), "the holder carries the lift");

    java.util.concurrent.atomic.AtomicReference<byte[]> scheduled =
        new java.util.concurrent.atomic.AtomicReference<>(conwayArray8());
    assertEquals(
        8,
        Enact.protocolVersionOf(GovernanceBoot.readOrLiftStored(scheduled, Optional.of(Era.CONWAY)))
            .major());
    assertEquals(8, Enact.protocolVersionOf(scheduled.get()).major(), "the holder is untouched");
  }

  /**
   * B1 boot wiring: Conway bindings follow the schedule-aware {@code BirthEra} verdict, never the
   * raw genesis-major probe. A supported earlier-born schedule with Alonzo/Conway siblings staged
   * builds no birth parameter state (no Conway array, no era floor); a valid Conway-scheduled
   * birth builds the Conway state through the same schedule the forge judges.
   */
  @Test
  void earlierBornScheduleWithConwaySiblingsBuildsNoConwayState(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
    java.nio.file.Path shelleyFile = stageWb11(dir);
    ShelleyGenesis shelley =
        ShelleyGenesis.parse(java.nio.file.Files.readString(shelleyFile));
    NodeConfigFile nodeConfig =
        NodeConfigFile.parse(
            "{\"TestShelleyHardForkAtEpoch\": 0, \"TestAllegraHardForkAtEpoch\": 0,"
                + " \"TestMaryHardForkAtEpoch\": 0, \"TestAlonzoHardForkAtEpoch\": 0,"
                + " \"TestBabbageHardForkAtEpoch\": 0}",
            "test");
    FromGenesisParamFollower.Built b1 =
        FromGenesisParamFollower.build(shelleyFile, shelley, nodeConfig);
    assertTrue(b1.birth().isEmpty(), "an earlier-born schedule builds no birth era");
    assertNull(b1.state(), "Conway siblings must not conjure a Conway parameter state");
    assertFalse(
        b1.birth().filter(e -> e == Era.CONWAY).isPresent(),
        "no Conway birth means no Conway parameter bind and no era floor of 9");

    // Exercise the actual LedgerStage boot helper with config.json beside shelley-genesis.json.
    java.nio.file.Files.writeString(
        dir.resolve("config.json"),
        "{\"TestShelleyHardForkAtEpoch\": 0, \"TestAllegraHardForkAtEpoch\": 0,"
            + " \"TestMaryHardForkAtEpoch\": 0, \"TestAlonzoHardForkAtEpoch\": 0,"
            + " \"TestBabbageHardForkAtEpoch\": 0}");
    BootConfigStage.BootConfig boot =
        BootConfigStage.resolve(
            new String[] {
              "--db-dir", dir.resolve("db-early").toString(),
              "--socket", dir.resolve("node-early.socket").toString(),
              "--shelley-genesis", shelleyFile.toString(),
              "--peers", "127.0.0.1:3001"
            });
    FromGenesisParamFollower.Built stageBuilt = LedgerStage.genesisParamState(boot);
    assertTrue(stageBuilt.birth().isEmpty(), "LedgerStage must preserve empty BirthEra verdict");
    assertNull(stageBuilt.state(), "LedgerStage must not build Conway state on earlier-born net");
  }

  @Test
  void conwayScheduledBirthBuildsConwayState(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
    java.nio.file.Path shelleyFile = stageWb11(dir);
    ShelleyGenesis shelley =
        ShelleyGenesis.parse(java.nio.file.Files.readString(shelleyFile));
    NodeConfigFile nodeConfig =
        NodeConfigFile.parse(
            "{\"TestShelleyHardForkAtEpoch\": 0, \"TestAllegraHardForkAtEpoch\": 0,"
                + " \"TestMaryHardForkAtEpoch\": 0, \"TestAlonzoHardForkAtEpoch\": 0,"
                + " \"TestBabbageHardForkAtEpoch\": 0, \"TestConwayHardForkAtEpoch\": 0}",
            "test");
    FromGenesisParamFollower.Built b1 =
        FromGenesisParamFollower.build(shelleyFile, shelley, nodeConfig);
    assertEquals(Optional.of(Era.CONWAY), b1.birth());
    assertNotNull(b1.state(), "a Conway-scheduled birth binds Conway parameters");
    assertEquals(
        8,
        Enact.protocolVersionOf(b1.state().servedArrayFor(0)).major(),
        "the Conway state serves the unlifted genesis translation");

    java.nio.file.Files.writeString(
        dir.resolve("config.json"),
        "{\"TestShelleyHardForkAtEpoch\": 0, \"TestAllegraHardForkAtEpoch\": 0,"
            + " \"TestMaryHardForkAtEpoch\": 0, \"TestAlonzoHardForkAtEpoch\": 0,"
            + " \"TestBabbageHardForkAtEpoch\": 0, \"TestConwayHardForkAtEpoch\": 0}");
    BootConfigStage.BootConfig boot =
        BootConfigStage.resolve(
            new String[] {
              "--db-dir", dir.resolve("db-conway").toString(),
              "--socket", dir.resolve("node-conway.socket").toString(),
              "--shelley-genesis", shelleyFile.toString(),
              "--peers", "127.0.0.1:3001"
            });
    FromGenesisParamFollower.Built stageBuilt = LedgerStage.genesisParamState(boot);
    assertEquals(Optional.of(Era.CONWAY), stageBuilt.birth());
    assertNotNull(stageBuilt.state(), "LedgerStage must build Conway state on Conway-born net");
  }

  private static java.nio.file.Path stageWb11(java.nio.file.Path dir) throws Exception {
    String prefix = "/genesis/wb11-major8/";
    java.nio.file.Files.copy(
        GovernanceBootLiftTest.class.getResourceAsStream(prefix + "genesis.shelley.json"),
        dir.resolve("shelley-genesis.json"));
    java.nio.file.Files.copy(
        GovernanceBootLiftTest.class.getResourceAsStream(prefix + "genesis.alonzo.json"),
        dir.resolve("alonzo-genesis.json"));
    java.nio.file.Files.copy(
        GovernanceBootLiftTest.class.getResourceAsStream(prefix + "genesis.conway.json"),
        dir.resolve("conway-genesis.json"));
    return dir.resolve("shelley-genesis.json");
  }
}
