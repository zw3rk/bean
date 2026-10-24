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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * {@code dijkstra-genesis.json} is the network's own declaration of which Leios prototype
 * generation it runs, and — from {@code prototype-2026w36} — of the nine Leios protocol parameters.
 * bean did not read the file at all before this; it resolves as a sibling of {@code
 * --shelley-genesis}, the same way {@code conway-genesis.json} already does.
 *
 * <p>The w35 fixture is the live magic-164 file, verbatim (143 bytes, four ref-script parameters).
 * The w36 fixture is SYNTHETIC and deliberately so: the respin's real values are cut on the day, so
 * what is testable now is the READER and the unit conversion, not the values. Its shape is taken
 * from the required-key list of the upstream {@code FromJSON (UpgradeDijkstraPParams Identity era)}
 * instance (cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:361-379}) and from the upstream test
 * genesis at {@code ouroboros-consensus-cardano/test/tools-test/disk/config/dijkstra-genesis.json}
 * (ouroboros-consensus {@code 5ed44e5f25b3abb42425d0a6e44947d9fb6f6295}).
 */
final class DijkstraGenesisTest {

  private static String fixture(String name) throws IOException {
    try (InputStream in = DijkstraGenesisTest.class.getResourceAsStream("/genesis/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture /genesis/" + name + " not found");
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static DijkstraGenesis w35() throws IOException {
    return DijkstraGenesis.parse(fixture("leios-164-dijkstra-genesis-w35.json"));
  }

  private static DijkstraGenesis w36() throws IOException {
    return DijkstraGenesis.parse(fixture("synthetic-dijkstra-genesis-w36.json"));
  }

  // ---- the generation ------------------------------------------------------------------------

  @Test
  void theFourRefScriptDocumentIsNotALeiosGeneration() throws IOException {
    DijkstraGenesis g = w35();
    assertTrue(g.leios().isEmpty(), "the four ref-script keys declare no Leios parameters");
    assertEquals(4, g.topLevelKeys());
    assertThrows(IllegalArgumentException.class, g::prototype);
    assertTrue(
        DijkstraGenesis.recognisedPrototype(fixture("leios-164-dijkstra-genesis-w35.json"))
            .isEmpty());
  }

  @Test
  void a16KeyGenesisDeclaresNoSupportedGeneration() throws IOException {
    DijkstraGenesis g = w36();
    assertTrue(g.leios().isPresent());
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, g::prototype);
    assertTrue(e.getMessage().contains("24"), e.getMessage());
  }

  /**
   * All nine are REQUIRED keys upstream ({@code .:} not {@code .:?}), so a file carrying some but
   * not others is a corrupt config, not a w35 file. Guessing either way would silently mis-time the
   * whole vote schedule.
   */
  @Test
  void aHalfPopulatedGenesisIsRefusedByName() {
    String halfW36 =
        """
        { "maxRefScriptSizePerBlock": 1048576
        , "maxRefScriptSizePerTx": 204800
        , "refScriptCostMultiplier": 1.2
        , "refScriptCostStride": 25600
        , "leiosCommitteeSize": 500
        , "leiosVotePeriodLength": 4000
        }
        """;
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(halfW36));
    assertTrue(e.getMessage().contains("leiosAnnouncementPeriodLength"), e.getMessage());
  }

  // ---- the values ----------------------------------------------------------------------------

  @Test
  void readsTheNineLeiosParameters() throws IOException {
    DijkstraGenesis.LeiosGenesisParams p = w36().leios().orElseThrow();
    assertEquals(1000, p.announcementPeriodMs());
    assertEquals(4000, p.votePeriodMs());
    assertEquals(40_000, p.diffusionPeriodMs());
    assertEquals(500, p.committeeSize());
    assertEquals(3, p.quorumThreshold().numerator().intValueExact());
    assertEquals(4, p.quorumThreshold().denominator().intValueExact());
    assertEquals(65_536, p.maxEndorserBlockReferencesSize());
    assertEquals(12_000_000, p.maxEndorserBlockTxsSize());
    assertEquals(62_000_000, p.maxEndorserBlockExecutionUnitsMemory());
    assertEquals(20_000_000_000L, p.maxEndorserBlockExecutionUnitsSteps());
    assertEquals(1_048_576, p.maxRefScriptSizePerEndorserBlock());
  }

  /** τ is an exact rational, never a double — the quorum comparison is a fraction comparison. */
  @Test
  void theQuorumThresholdIsExact() {
    DijkstraGenesis.LeiosGenesisParams p =
        DijkstraGenesis.parse(w36Json("\"leiosQuorumStakeThreshold\": 0.6")).leios().orElseThrow();
    assertEquals(3, p.quorumThreshold().numerator().intValueExact());
    assertEquals(5, p.quorumThreshold().denominator().intValueExact());
  }

  /** The millisecond→slot conversion is the point of the whole exercise. */
  @Test
  void buildsTheLeiosParamsAgainstTheNetworkSlotLength() throws IOException {
    LeiosParams params = w36().leiosParams(/* slotLengthMs= */ 1000, /* sizeRb= */ 90_112);
    assertEquals(1, params.lHdr());
    assertEquals(4, params.lVote());
    assertEquals(40, params.lDiff());
    assertEquals(500, params.committeeSize());
    assertEquals(3, params.tauNum());
    assertEquals(4, params.tauDen());
    assertEquals(47, params.minCertificationGap(), "ceil((3*1000 + 4000 + 40000)/1000)");
    assertEquals(90_112, params.sizeRb());
    assertEquals(65_536, params.sizeEb());
    assertEquals(12_000_000, params.sizeEbTx());
  }

  @Test
  void aW35GenesisYieldsNoLeiosParams() throws IOException {
    assertThrows(IllegalStateException.class, () -> w35().leiosParams(1000, 90_112));
  }

  // ---- robustness ------------------------------------------------------------------------------

  @Test
  void anUnparsableGenesisIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse("not json"));
    assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse("[1,2,3]"));
  }

  @Test
  void unknownKeysStillParseAndACountOtherThan16Or24IsRefused() {
    DijkstraGenesis g =
        DijkstraGenesis.parse(w36Json("\"leiosQuorumStakeThreshold\": 0.75, \"somethingNew\": 7"));
    assertFalse(g.leios().isEmpty());
    assertThrows(IllegalArgumentException.class, g::prototype);
  }

  /** A w36 document with {@code quorum} substituted, for the exactness/tolerance cases. */
  private static String w36Json(String quorumEntry) {
    return """
    { "maxRefScriptSizePerBlock": 1048576
    , "maxRefScriptSizePerTx": 204800
    , "refScriptCostMultiplier": 1.2
    , "refScriptCostStride": 25600
    , "leiosAnnouncementPeriodLength": 1000
    , "leiosVotePeriodLength": 4000
    , "leiosDiffusionPeriodLength": 40000
    , "leiosCommitteeSize": 500
    , %s
    , "maxEndorserBlockReferencesSize": 65536
    , "maxEndorserBlockTxsSize": 12000000
    , "maxEndorserBlockExecutionUnits": { "memory": 62000000, "steps": 20000000000 }
    , "maxRefScriptSizePerEndorserBlock": 1048576
    }
    """
        .formatted(quorumEntry);
  }
}
