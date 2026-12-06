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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.txsubmission2.TxInboundLogic;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmissionLogicVersion;
import com.zw3rk.bean.node.NodeConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which tx-submission inbound logic a node runs, and why (w44, rc-2026w44's published config). */
final class TxSubmissionLogicSelectionTest {

  @TempDir Path dir;

  /** The two keys of rc-2026w44's config.json (ouroboros-leios 12998e99 testnet/config). */
  private Path config(String body) throws Exception {
    Path p = dir.resolve("config.json");
    Files.writeString(p, body);
    return p;
  }

  @Test
  void theNodeConfigsVersionIsUsedWhenNothingOverridesIt() throws Exception {
    Path c =
        config(
            "{\"TxSubmissionLogicVersion\": \"TxSubmissionLogicV2\", \"Protocol\": \"Cardano\"}");
    var s = TxSubmissionLogicSelection.resolve(null, null, null, Optional.of(c));
    assertEquals(TxSubmissionLogicVersion.V2, s.version());
    assertTrue(s.versionSource().contains(c.toString()), s.versionSource());
    assertEquals(60.0, s.initDelaySeconds(), "upstream's defaultTxSubmissionInitDelay");
    assertTrue(s.logLine().contains("TxSubmissionLogicV2"), s.logLine());
    assertTrue(s.logLine().contains("maxNumTxIdsToRequest=10"), s.logLine());
  }

  @Test
  void anAbsentKeyIsUpstreamsDefaultV1() throws Exception {
    Path c = config("{\"Protocol\": \"Cardano\"}");
    var s = TxSubmissionLogicSelection.resolve(null, null, null, Optional.of(c));
    assertEquals(TxSubmissionLogicVersion.V1, s.version(), "POM.hs:873");
    assertTrue(s.versionSource().startsWith("upstream default"), s.versionSource());
    var none = TxSubmissionLogicSelection.resolve(null, null, null, Optional.empty());
    assertEquals(TxSubmissionLogicVersion.V1, none.version());
    assertTrue(none.versionSource().contains("no node config"), none.versionSource());
  }

  @Test
  void theCliBeatsThePropertyWhichBeatsTheConfig() throws Exception {
    Path c = config("{\"TxSubmissionLogicVersion\": \"TxSubmissionLogicV2\"}");
    var property = TxSubmissionLogicSelection.resolve(null, "v1", null, Optional.of(c));
    assertEquals(TxSubmissionLogicVersion.V1, property.version());
    assertEquals("-D" + TxSubmissionLogicSelection.LOGIC_PROPERTY, property.versionSource());
    var cli = TxSubmissionLogicSelection.resolve("TxSubmissionLogicV2", "v1", null, Optional.of(c));
    assertEquals(TxSubmissionLogicVersion.V2, cli.version());
    assertEquals("--txsub-logic", cli.versionSource());
  }

  @Test
  void theInitialDelayComesFromTheConfigUnlessOverridden() throws Exception {
    Path c =
        config(
            "{\"TxSubmissionLogicVersion\": \"TxSubmissionLogicV2\", \"TxSubmissionInitDelay\":"
                + " 5}");
    assertEquals(
        5.0,
        TxSubmissionLogicSelection.resolve(null, null, null, Optional.of(c)).initDelaySeconds());
    assertEquals(
        0.5,
        TxSubmissionLogicSelection.resolve(null, null, "0.5", Optional.of(c)).initDelaySeconds());
    assertThrows(
        IllegalArgumentException.class,
        () -> TxSubmissionLogicSelection.resolve(null, null, "-1", Optional.of(c)));
  }

  @Test
  void anUnknownVersionIsRefusedAtBoot() throws Exception {
    Path c = config("{\"TxSubmissionLogicVersion\": \"TxSubmissionLogicV3\"}");
    assertThrows(
        IllegalArgumentException.class,
        () -> TxSubmissionLogicSelection.resolve(null, null, null, Optional.of(c)));
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--txsub-logic", "v3"}));
  }

  @Test
  void aNonStringVersionRefusesBootAsUpstreamsParserDoes() throws Exception {
    for (String bad : new String[] {"2", "true", "{\"V\": 2}", "[\"TxSubmissionLogicV2\"]"}) {
      Path c = config("{\"TxSubmissionLogicVersion\": " + bad + "}");
      assertThrows(
          IllegalArgumentException.class,
          () -> TxSubmissionLogicSelection.resolve(null, null, null, Optional.of(c)),
          bad);
    }
    Path c = config("{\"TxSubmissionLogicVersion\": null}");
    assertEquals(
        TxSubmissionLogicVersion.V1,
        TxSubmissionLogicSelection.resolve(null, null, null, Optional.of(c)).version(),
        "null is absent under (.:?)");
    Path d = config("{\"TxSubmissionInitDelay\": \"60\"}");
    assertThrows(
        IllegalArgumentException.class,
        () -> TxSubmissionLogicSelection.resolve(null, null, null, Optional.of(d)));
  }

  @Test
  void relayBackhaulLabelsAreLocalRootsToo() {
    Predicate<String> roots =
        TxSubmissionLogicSelection.localRoots(
            List.of("relay-a.example:3003", "[2001:db8::1]:3003"));
    assertTrue(roots.test("out relay-a.example:3003"));
    assertTrue(roots.test("out 2001:db8::1:3003"), "the dialler drops the brackets");
  }

  @Test
  void theFlagsParse() {
    NodeConfig cfg =
        NodeConfig.parse(new String[] {"--txsub-logic", "v2", "--node-config", "/x/config.json"});
    assertEquals("v2", cfg.txSubmissionLogic());
    assertEquals(Path.of("/x/config.json"), cfg.nodeConfigFile());
    NodeConfig none = NodeConfig.parse(new String[] {});
    assertNull(none.txSubmissionLogic());
    assertNull(none.nodeConfigFile());
  }

  @Test
  void theConfigBesideTheShelleyGenesisIsFound() throws Exception {
    Path c = config("{}");
    Path genesis = dir.resolve("shelley-genesis.json");
    Files.writeString(genesis, "{}");
    assertEquals(
        Optional.of(c.toAbsolutePath()), TxSubmissionLogicSelection.nodeConfigFile(null, genesis));
    Path explicit = dir.resolve("other.json");
    assertEquals(
        Optional.of(explicit), TxSubmissionLogicSelection.nodeConfigFile(explicit, genesis));
    Files.delete(c);
    assertEquals(Optional.empty(), TxSubmissionLogicSelection.nodeConfigFile(null, genesis));
    assertEquals(Optional.empty(), TxSubmissionLogicSelection.nodeConfigFile(null, null));
  }

  @Test
  void outboundLabelsOfConfiguredRootsAreLocalRoots() {
    Predicate<String> roots = TxSubmissionLogicSelection.localRoots(List.of("Relay.Example:3001"));
    assertTrue(roots.test("out relay.example:3001"));
    assertTrue(roots.test("outbound:relay.example:3001"));
    assertFalse(roots.test("in /10.0.0.1:41234"));
    assertFalse(roots.test("out relay.example:3002"));
    assertFalse(roots.test(null));
  }

  @Test
  void installSetsTheProcessLogic() throws Exception {
    Path c = config("{\"TxSubmissionLogicVersion\": \"TxSubmissionLogicV2\"}");
    try {
      var s = TxSubmissionLogicSelection.install(null, c, null, List.of());
      assertEquals(TxSubmissionLogicVersion.V2, s.version());
      assertEquals(TxSubmissionLogicVersion.V2, TxInboundLogic.installed().version());
      assertEquals(60_000_000_000L, TxInboundLogic.installed().initDelayNanos());
    } finally {
      TxInboundLogic.install(TxInboundLogic.v1()); // other tests in this JVM expect bean's V1
    }
  }

  /** CN42 (+): a negative config TxSubmissionInitDelay boots as a zero wait, like upstream. */
  @Test
  void cn42NegativeConfigInitDelayBootsAsZero() throws Exception {
    Path c = config("{\"TxSubmissionInitDelay\": -5}");
    assertEquals(
        0.0, TxSubmissionLogicSelection.resolve(null, null, null, Optional.of(c)).initDelaySeconds());
  }

  /** CN42 (-): a non-finite config delay and a negative -D override are still refused. */
  @Test
  void cn42NonFiniteConfigDelayAndNegativeOverrideStayRefused() throws Exception {
    Path c = config("{\"TxSubmissionInitDelay\": 1e999}");
    assertThrows(
        IllegalArgumentException.class,
        () -> TxSubmissionLogicSelection.resolve(null, null, null, Optional.of(c)));
    Path ok = config("{\"TxSubmissionInitDelay\": 5}");
    assertThrows(
        IllegalArgumentException.class,
        () -> TxSubmissionLogicSelection.resolve(null, null, "-5", Optional.of(ok)));
  }
}
