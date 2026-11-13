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

import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.EnactedParamUpdate;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code ValidationStage.enactedUpdatesSink} registers with {@link Enact} exactly the keys whose
 * consumer it installs, so the "[enact] ... skipped" message names a follower only if one exists in
 * this process: keys 40-48 only with a Leios schedule, keys 34/35 only with the from-genesis
 * reference-script cap sink.
 */
final class ValidationStageFollowerRegistrationTest {

  @BeforeEach
  @AfterEach
  void clean() {
    Enact.resetFollowersForTesting();
  }

  private static String resource(String name) throws Exception {
    return Files.readString(Path.of("src/test/resources/genesis/" + name));
  }

  private static DijkstraGenesis w36() throws Exception {
    return DijkstraGenesis.parse(resource("synthetic-dijkstra-genesis-w36.json"));
  }

  private static ProtocolParams shelleyParams() throws Exception {
    return ShelleyGenesis.parse(resource("leios-164-shelley-genesis.json")).protocolParams();
  }

  private static Mempool mempool() {
    return new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
  }

  private static Set<Long> followed() {
    Set<Long> keys = new java.util.TreeSet<>();
    for (long k = 0; k <= 60; k++) {
      if (!Enact.followersOf(k).isEmpty()) {
        keys.add(k);
      }
    }
    return keys;
  }

  /** Install the sink the way ValidationStage does, on a monitor stand-in that records it. */
  private static void install(java.util.function.BiConsumer<Long, java.util.List<byte[]>> sink) {
    ValidationStage.installEnactedUpdatesSink(sink, installed -> {});
  }

  /** (-) No schedule, no caps sink: nothing is registered. */
  @Test
  void aNodeWithoutEitherConsumerRegistersNothing() {
    install(ValidationStage.enactedUpdatesSink(null, null, null, null));
    assertTrue(followed().isEmpty(), followed().toString());
  }

  /** (+) A Leios schedule on a snapshot boot registers 40-48 and not 34/35. */
  @Test
  void aLeiosScheduleRegistersKeys40To48Only() throws Exception {
    LeiosParamsSchedule leios = new LeiosParamsSchedule(w36().leios().orElseThrow(), 1000, 90_112);
    var sink =
        ValidationStage.enactedUpdatesSink(leios, RefScriptCapSchedule.of(w36()), mempool(), null);
    assertTrue(followed().isEmpty(), "building the sink installs nothing: " + followed());
    install(sink);
    assertEquals(Set.of(40L, 41L, 42L, 43L, 44L, 45L, 46L, 47L, 48L), followed());
    assertEquals(Set.of("LeiosParamsSchedule"), Enact.followersOf(45));
  }

  /** (+) The from-genesis caps sink registers 34/35 and, without a schedule, not 40-48. */
  @Test
  void theFromGenesisCapsSinkRegistersKeys34And35Only() throws Exception {
    var sink =
        ValidationStage.enactedUpdatesSink(
            null, RefScriptCapSchedule.of(w36()), mempool(), shelleyParams());
    assertTrue(followed().isEmpty(), "building the sink installs nothing: " + followed());
    install(sink);
    assertEquals(Set.of(34L, 35L), followed());
    assertEquals(Set.of("RefScriptCapSchedule"), Enact.followersOf(34));
  }

  /** (+) The followers are registered before the sink is handed to the monitor, not after. */
  @Test
  void followersAreRegisteredBeforeTheSinkIsInstalled() throws Exception {
    LeiosParamsSchedule leios = new LeiosParamsSchedule(w36().leios().orElseThrow(), 1000, 90_112);
    var sink =
        ValidationStage.enactedUpdatesSink(leios, RefScriptCapSchedule.of(w36()), mempool(), null);
    Set<Long> seenAtInstall = new java.util.TreeSet<>();
    ValidationStage.installEnactedUpdatesSink(sink, installed -> seenAtInstall.addAll(followed()));
    assertEquals(Set.of(40L, 41L, 42L, 43L, 44L, 45L, 46L, 47L, 48L), seenAtInstall);
  }

  /** (-) A sink that no monitor takes registers nothing. */
  @Test
  void aSinkNobodyInstallsRegistersNothing() throws Exception {
    LeiosParamsSchedule leios = new LeiosParamsSchedule(w36().leios().orElseThrow(), 1000, 90_112);
    ValidationStage.enactedUpdatesSink(leios, RefScriptCapSchedule.of(w36()), mempool(), null);
    ValidationStage.installEnactedUpdatesSink(null, installed -> {});
    assertTrue(followed().isEmpty(), followed().toString());
  }

  /** (+) Decorating the installed sink (the shadow tap) keeps the registration. */
  @Test
  void aDecoratedSinkStillRegistersOnInstall() throws Exception {
    LeiosParamsSchedule leios = new LeiosParamsSchedule(w36().leios().orElseThrow(), 1000, 90_112);
    var sink = ValidationStage.enactedUpdatesSink(leios, null, null, null);
    var decorated = ValidationStage.keepingRegistration((e, u) -> sink.accept(e, u), sink);
    install(decorated);
    assertEquals(Set.of(40L, 41L, 42L, 43L, 44L, 45L, 46L, 47L, 48L), followed());
  }

  /** (+) Sigma: the reward keys register only with reward parameters (none at maxSupply == 0). */
  @Test
  void sigmaRegistersRewardKeysOnlyWithRewardParams() {
    EnactedParamUpdate.registerNonRewardFollower(LedgerState.SIGMA_FOLLOWER);
    LedgerState sigma = new LedgerState();
    sigma.seedRewardParams(null); // maxSupply == 0: the rotation has no reward parameters
    assertEquals(Set.of(5L, 6L, 29L), followed());

    sigma.seedRewardParams(new RewardParams(Ratio.ZERO, Ratio.ZERO, Ratio.ZERO, 500, Ratio.ZERO));
    assertEquals(Set.of(5L, 6L, 8L, 9L, 10L, 11L, 29L, 38L), followed());
    assertEquals(Set.of(LedgerState.SIGMA_FOLLOWER), Enact.followersOf(38));
  }
}
