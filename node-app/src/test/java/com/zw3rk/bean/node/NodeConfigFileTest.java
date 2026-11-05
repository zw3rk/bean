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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmissionLogicVersion;
import com.zw3rk.bean.node.NodeConfigFile.State;
import com.zw3rk.bean.node.egress.EgressSettings;
import com.zw3rk.bean.node.forge.ForgeEbSizing;
import com.zw3rk.bean.node.relay.TxSubmissionLogicSelection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The node config is found and parsed once, and every rc-2026w44 node setting reads that one
 * document with its own refusal rule.
 */
final class NodeConfigFileTest {

  @TempDir Path dir;

  private static final UnaryOperator<String> NO_PROPS = k -> null;

  /** The rc-2026w44 testnet keys bean honours, in one document. */
  private static final String W44 =
      "{\"Protocol\": \"Cardano\", \"LeiosAdaptiveEndorsements\": {\"Enabled\": true},"
          + " \"EgressBudgetMbps\": 100, \"TxSubmissionLogicVersion\": \"TxSubmissionLogicV2\","
          + " \"TxSubmissionInitDelay\": 5}";

  private Path genesis() throws Exception {
    Path g = dir.resolve("shelley-genesis.json");
    Files.writeString(g, "{}");
    return g;
  }

  @Test
  void theCliBeatsThePropertyWhichBeatsTheSibling() throws Exception {
    Path g = genesis();
    Path sibling = dir.resolve("config.json");
    Files.writeString(sibling, "{\"k\": \"sibling\"}");
    Path prop = dir.resolve("prop.json");
    Files.writeString(prop, "{\"k\": \"prop\"}");
    Path cli = dir.resolve("cli.json");
    Files.writeString(cli, "{\"k\": \"cli\"}");
    Map<String, String> props = Map.of(NodeConfigFile.PROPERTY, prop.toString());
    assertEquals("cli", NodeConfigFile.locate(cli, props::get, g).get("k"));
    assertEquals("prop", NodeConfigFile.locate(null, props::get, g).get("k"));
    NodeConfigFile s = NodeConfigFile.locate(null, NO_PROPS, g);
    assertEquals("sibling", s.get("k"));
    assertEquals(sibling.toAbsolutePath().toString(), s.source());
  }

  @Test
  void aMissingSiblingIsAbsentButAMissingNamedFileFails() throws Exception {
    Path g = genesis();
    assertEquals(State.ABSENT, NodeConfigFile.locate(null, NO_PROPS, g).state());
    assertEquals(NodeConfigFile.NONE, NodeConfigFile.locate(null, NO_PROPS, null));
    NodeConfigFile named = NodeConfigFile.locate(dir.resolve("nope.json"), NO_PROPS, g);
    assertEquals(State.FAILED, named.state());
    assertTrue(named.problem().contains("--node-config"), named.problem());
    assertThrows(IllegalArgumentException.class, named::requireUsable);
    NodeConfigFile directory = NodeConfigFile.locate(dir, NO_PROPS, g);
    assertEquals(State.FAILED, directory.state(), "a directory is not a config file");
  }

  @Test
  void aDocumentThatIsNotAJsonObjectFails() {
    assertEquals(State.FAILED, NodeConfigFile.parse("{not json", "t").state());
    assertEquals(State.FAILED, NodeConfigFile.parse("[1, 2]", "t").state());
    assertTrue(NodeConfigFile.parse("{}", "t").loaded());
  }

  @Test
  void everySettingReadsTheOneDocument() throws Exception {
    Path cli = dir.resolve("w44.json");
    Files.writeString(cli, W44);
    // --node-config names it; no sibling exists, so every reader must have taken the named file
    NodeConfigFile doc = NodeConfigFile.locate(cli, NO_PROPS, genesis());
    assertTrue(ForgeEbSizing.fromNodeConfig(doc).enabled());
    EgressSettings egress = EgressSettings.resolve(doc, NO_PROPS);
    assertEquals(100.0, egress.budgetMbps());
    assertTrue(egress.source().contains("w44.json"), egress.source());
    TxSubmissionLogicSelection.Selection txsub =
        TxSubmissionLogicSelection.resolve(null, null, null, doc);
    assertEquals(TxSubmissionLogicVersion.V2, txsub.version());
    assertEquals(5.0, txsub.initDelaySeconds());
  }

  @Test
  void anUnusableDocumentKeepsEachReadersRule() throws Exception {
    Path g = genesis();
    Files.writeString(dir.resolve("config.json"), "{ this is not json");
    NodeConfigFile doc = NodeConfigFile.locate(null, NO_PROPS, g);
    assertEquals(State.FAILED, doc.state());
    // EB sizing: off, with the problem (a WARNING at boot)
    ForgeEbSizing.NetworkConfig eb = ForgeEbSizing.fromNodeConfig(doc);
    assertFalse(eb.enabled());
    assertTrue(eb.problem() != null);
    // egress and tx-submission refuse boot
    assertThrows(IllegalArgumentException.class, () -> EgressSettings.resolve(doc, NO_PROPS));
    assertThrows(
        IllegalArgumentException.class,
        () -> TxSubmissionLogicSelection.resolve(null, null, null, doc));
    // ... unless the egress override is set: it never consults the config
    Map<String, String> off = Map.of(EgressSettings.BUDGET_PROPERTY, "off");
    assertFalse(EgressSettings.resolve(doc, off::get).scheduled());
  }

  @Test
  void typeRulesStayPerSetting() {
    NodeConfigFile doc =
        NodeConfigFile.parse(
            "{\"EgressBudgetMbps\": \"fast\", \"TxSubmissionLogicVersion\": null}", "t");
    assertThrows(IllegalArgumentException.class, () -> EgressSettings.resolve(doc, NO_PROPS));
    assertEquals(
        TxSubmissionLogicVersion.V1,
        TxSubmissionLogicSelection.resolve(null, null, null, doc).version(),
        "null is absent under (.:?)");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TxSubmissionLogicSelection.resolve(
                null, null, null, NodeConfigFile.parse("{\"TxSubmissionInitDelay\": \"5\"}", "t")));
  }
}
