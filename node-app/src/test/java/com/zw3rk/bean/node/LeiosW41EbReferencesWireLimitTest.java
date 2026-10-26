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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 step 8): under rc-2026w41 the node refuses a {@code maxEndorserBlockReferencesSize}
 * (update key 45) above 600,000: in the genesis it does not start, and an enacted update above it
 * is refused and leaves the parameters in force.
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c} (rc-2026w41): {@code guardLeiosWireLimit}
 * ({@code
 * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:876-899})
 * fails hard on {@code maxEndorserBlockReferencesSize > maxLeiosEbBytesSize}, where the parameter
 * is first learned, at start-up or on adopting the update; {@code maxLeiosEbBytesSize = 600 * 1000}
 * ({@code ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestFetch.hs:200-218}). The
 * cardano-ledger trees the remediation pins hold the parameter as an unbounded {@code Word32}
 * ({@code a8202cd7f3} {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:221, 350})
 * or not at all ({@code cardano-ledger-conway-1.22.1.0}). Upstream fails the node on an enacted
 * value; bean refuses the update, as it does every update it cannot convert (N36). The below-W42
 * (unarmed) schedule is unchanged: it carries no wire-limit cap.
 */
final class LeiosW41EbReferencesWireLimitTest {

  private static final LeiosGenesisParams FILE =
      new LeiosGenesisParams(
          1_000, 4_000, 40_000, 900, Ratio.of(3, 4), 100_000, 1_000_000, 1, 1, 4_000_000);

  /** {@code { 45: 600001 }}: a {@code protocol_param_update} setting key 45 to 0x927C1. */
  private static final byte[] REFS_600_001 = HexFormat.of().parseHex("a1182d1a000927c1");

  /** {@code { 45: 600000 }}. */
  private static final byte[] REFS_600_000 = HexFormat.of().parseHex("a1182d1a000927c0");

  /** A synthetic genesis of {@code generation} ("w41") with the parameter replaced. */
  private static String genesis(String generation, long maxReferencesSize) throws IOException {
    try (InputStream in =
        LeiosW41EbReferencesWireLimitTest.class.getResourceAsStream(
            "/genesis/synthetic-dijkstra-genesis-" + generation + ".json")) {
      String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      String key = "\"maxEndorserBlockReferencesSize\": 65536";
      assertTrue(json.contains(key), "the fixture's value is the one replaced");
      return json.replace(key, "\"maxEndorserBlockReferencesSize\": " + maxReferencesSize);
    }
  }

  private static LeiosParamsSchedule bootSchedule(LeiosPrototype prototype, String json) {
    return LeiosBootWiring.leiosScheduleFor(
        prototype, Optional.of(DijkstraGenesis.parse(json)), 1_000, 90_112);
  }

  @Test
  @DisplayName("(-) W41: an enacted maxEndorserBlockReferencesSize of 600,001 is kept out")
  void w41RefusesAnEnactedValueAboveTheWireCeiling() {
    // Owner decision 2026-10-26 (Q4): the enactment no longer throws. The schedule keeps running on
    // the last valid limits, raises an alarm and counts it (LeiosParamsScheduleKeepOldTest).
    LeiosParamsSchedule s = new LeiosParamsSchedule(FILE, 1_000, 90_112, LeiosPrototype.W42);
    s.enact(5, List.of(REFS_600_001));
    assertEquals(100_000, s.paramsFor(5).sizeEb(), "the parameters in force are kept");
    assertTrue(s.rejectedEnactmentInForce());
  }

  @Test
  @DisplayName("(+) W41: an enacted maxEndorserBlockReferencesSize of 600,000 is in force")
  void w41AcceptsTheWireCeiling() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(FILE, 1_000, 90_112, LeiosPrototype.W42);
    s.enact(5, List.of(REFS_600_000));
    assertEquals(600_000, s.paramsFor(5).sizeEb());
    assertEquals(100_000, s.paramsFor(4).sizeEb());
  }

  @Test
  @DisplayName("(=) Below W42: an enacted 600,001 is in force, as before")
  void nonLeiosScheduleIsUnchanged() {
    LeiosParamsSchedule s = new LeiosParamsSchedule(FILE, 1_000, 90_112);
    s.enact(5, List.of(REFS_600_001));
    assertEquals(600_001, s.paramsFor(5).sizeEb());
  }

  @Test
  @DisplayName("(-) W41 boot: a genesis maxEndorserBlockReferencesSize of 600,001 stops the node")
  void w41BootRefusesAGenesisValueAboveTheWireCeiling() throws IOException {
    String json = genesis("w41", 600_001);
    IllegalArgumentException refused =
        assertThrows(IllegalArgumentException.class, () -> bootSchedule(LeiosPrototype.W42, json));
    assertTrue(refused.getMessage().contains("600001"), refused.getMessage());
  }

  @Test
  @DisplayName("(+) W41 boot: a genesis value of 600,000 builds the schedule")
  void w41BootAcceptsTheWireCeiling() throws IOException {
    LeiosParamsSchedule s = bootSchedule(LeiosPrototype.W42, genesis("w41", 600_000));
    assertNotNull(s);
    assertEquals(600_000, s.paramsFor(0).sizeEb());
  }

  @Test
  @DisplayName("(=) Below W42 boot: no governed schedule is built, as before")
  void nonLeiosBootBuildsNoSchedule() throws IOException {
    assertNull(bootSchedule(LeiosPrototype.NONE, genesis("w41", 600_001)));
  }
}
