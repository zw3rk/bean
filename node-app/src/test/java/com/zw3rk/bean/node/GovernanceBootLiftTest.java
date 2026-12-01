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
}
