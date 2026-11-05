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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.ForgeEbSizing.NetworkConfig;
import com.zw3rk.bean.node.forge.ForgeEbSizing.Resolution;
import com.zw3rk.bean.node.forge.ForgeEbSizing.Upstream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Default to the network's node config; explicit flags win, loudly. */
final class ForgeEbSizingTest {

  private static final Map<String, String> NO_PROPS = Map.of();

  /**
   * The w44 testnet config's section ({@code ouroboros-leios 12998e99
   * testnet/config/config.json:28-30}).
   */
  private static final String W44 =
      "{\"EgressBudgetMbps\": 250, \"LeiosAdaptiveEndorsements\": {\"Enabled\": true},"
          + " \"TxSubmissionLogicVersion\": \"TxSubmissionLogicV2\"}";

  /** The w43 file pinned on darwin-2 has no such key. */
  private static final String W43 = "{\"TxSubmissionLogicVersion\": \"TxSubmissionLogicV1\"}";

  /** What the darwin-2 supervisor passes (bean-ops ops/darwin-2/leios-supervisor.sh). */
  private static final Map<String, String> LIVE =
      Map.of(
          "cardano.bean.forge.ebMaxTxs", "2000",
          "cardano.bean.forge.ebClosureBytesRange", "1000000-2000000",
          "cardano.bean.forge.ebTxCountRange", "64-8500",
          "cardano.bean.forge.ebSelection", "mixed");

  private static NetworkConfig net(String json) {
    return ForgeEbSizing.parse(json, "test");
  }

  // ── reading the node config ─────────────────────────────────────────────────────────────────

  @Test
  void theW44ConfigEnablesTheControllerWithTheDefaults() {
    NetworkConfig n = net(W44);
    assertTrue(n.keyPresent());
    assertTrue(n.enabled());
    assertEquals(LeiosAdaptiveEndorsements.Config.DEFAULT, n.config());
    assertNull(n.problem());
  }

  @Test
  void disabledByConfig() {
    assertFalse(net(W43).enabled(), "absent");
    assertFalse(net(W43).keyPresent());
    assertFalse(net("{\"LeiosAdaptiveEndorsements\": {\"Enabled\": false}}").enabled());
    assertFalse(net("{\"LeiosAdaptiveEndorsements\": null}").enabled(), "null is absent");
    assertFalse(net("{\"LeiosAdaptiveEndorsements\": null}").keyPresent());
  }

  @Test
  void enabledDefaultsToTrueAndFieldsOverrideTheDefaults() {
    NetworkConfig n =
        net(
            "{\"LeiosAdaptiveEndorsements\": {\"GainP\": 3, \"Release\": 0.05, \"AliveWindow\":"
                + " 8}}");
    assertTrue(n.enabled());
    assertEquals(new LeiosAdaptiveEndorsements.Config(3, 0.1, 0.05, 0.1, 8), n.config());
  }

  @Test
  void aMalformedSectionRefusesBootLikeCardanoNode() {
    for (String section :
        new String[] {
          "true",
          "{\"Enabled\": \"yes\"}",
          "{\"Enabled\": 1}",
          "{\"GainP\": \"2\"}",
          "{\"MinScale\": true}",
          "{\"AliveWindow\": 2.5}",
          "{\"AliveWindow\": \"20\"}",
          "{\"AliveWindow\": 3000000000}"
        }) {
      IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class,
              () -> net("{\"LeiosAdaptiveEndorsements\": " + section + "}"),
              section);
      assertTrue(e.getMessage().contains("refuses"), e.getMessage());
    }
  }

  @Test
  void nullFieldsTakeTheDefaultsAndAnIntegralAliveWindowIsAccepted() {
    NetworkConfig n =
        net(
            "{\"LeiosAdaptiveEndorsements\": {\"Enabled\": null, \"GainP\": null,"
                + " \"AliveWindow\": 20.0}}");
    assertTrue(n.enabled());
    assertEquals(LeiosAdaptiveEndorsements.Config.DEFAULT, n.config());
    // Haskell accepts any Int: at or below 0 the window stays empty (alive 0, error -1).
    assertEquals(
        0, net("{\"LeiosAdaptiveEndorsements\": {\"AliveWindow\": 0}}").config().aliveWindow());
    assertEquals(
        -3, net("{\"LeiosAdaptiveEndorsements\": {\"AliveWindow\": -3}}").config().aliveWindow());
  }

  @Test
  void aDocumentBeanCannotParseReadsAsOffAndSaysWhy() {
    NetworkConfig broken = net("{not json");
    assertFalse(broken.enabled());
    assertNotNull(broken.problem());
    NetworkConfig array = net("[1, 2]");
    assertFalse(array.enabled());
    assertNotNull(array.problem());
  }

  @Test
  void aBadNodeConfigPathIsAProblemNotAnException(@TempDir Path dir) {
    NetworkConfig invalid =
        ForgeEbSizing.readNodeConfig(
            null, Map.of(ForgeEbSizing.NODE_CONFIG_PROPERTY, "bad\u0000path")::get);
    assertFalse(invalid.enabled());
    assertTrue(invalid.problem().contains("not a valid path"), invalid.problem());
    NetworkConfig missing =
        ForgeEbSizing.readNodeConfig(
            null,
            Map.of(ForgeEbSizing.NODE_CONFIG_PROPERTY, dir.resolve("nope.json").toString())::get);
    assertFalse(missing.enabled());
    assertNotNull(missing.problem(), "a named file that is not readable is a problem");
    NetworkConfig directory =
        ForgeEbSizing.readNodeConfig(
            null, Map.of(ForgeEbSizing.NODE_CONFIG_PROPERTY, dir.toString())::get);
    assertFalse(directory.enabled());
    assertNotNull(directory.problem(), "a directory is not a config file");
  }

  @Test
  void theSiblingOfTheGenesisIsRead(@TempDir Path dir) throws Exception {
    Path genesis = dir.resolve("shelley-genesis.json");
    Files.writeString(genesis, "{}");
    assertFalse(ForgeEbSizing.readNodeConfig(genesis, NO_PROPS::get).enabled(), "no config.json");
    Files.writeString(dir.resolve("config.json"), W44);
    NetworkConfig n = ForgeEbSizing.readNodeConfig(genesis, NO_PROPS::get);
    assertTrue(n.enabled());
    assertTrue(n.source().endsWith("config.json"), n.source());
    // -Dcardano.bean.nodeConfig names another file
    Path other = dir.resolve("other.json");
    Files.writeString(other, W43);
    assertFalse(
        ForgeEbSizing.readNodeConfig(
                genesis, Map.of(ForgeEbSizing.NODE_CONFIG_PROPERTY, other.toString())::get)
            .enabled());
    assertEquals(NetworkConfig.NONE, ForgeEbSizing.readNodeConfig(null, NO_PROPS::get));
  }

  // ── explicit caps ───────────────────────────────────────────────────────────────────────────

  @Test
  void theLiveSupervisorsFlagsAreExplicitCaps() {
    assertEquals(
        List.of("ebMaxTxs=2000", "ebClosureBytesRange=1000000-2000000", "ebTxCountRange=64-8500"),
        ForgeEbSizing.explicitCaps(LIVE::get),
        "ebSelection orders, it does not cap");
    assertEquals(
        List.of(), ForgeEbSizing.explicitCaps(Map.of("cardano.bean.forge.ebMaxTxs", "0")::get));
  }

  // ── resolution: the network decides by default, explicit flags win ──────────────────────────

  private static Resolution resolve(String mode, String json, Map<String, String> props) {
    return ForgeEbSizing.resolve(
        mode, net(json), ForgeEbSizing.explicitCaps(props::get), props::get);
  }

  @Test
  void withoutTheKeyTheForgeIsUnchanged() {
    Resolution r = resolve(null, W43, NO_PROPS);
    assertEquals(Upstream.OFF, r.upstream());
    assertEquals("protocol", r.sizing());
    assertFalse(r.overridesNetwork());
    Resolution caps = resolve(null, W43, LIVE);
    assertEquals(Upstream.OFF, caps.upstream());
    assertEquals("fixed-caps", caps.sizing());
  }

  @Test
  void theNetworkConfigStartsTheControllerInShadowUntilAnExplicitOptIn() {
    // Count first, then flip: bean's participation reads low, so auto never applies.
    Resolution r = resolve(null, W44, NO_PROPS);
    assertEquals(Upstream.SHADOW, r.upstream());
    assertEquals("protocol", r.sizing(), "the forge is unchanged");
    assertTrue(r.overridesNetwork(), "logged as a WARNING");
    assertTrue(r.why().contains("ebAdaptive=upstream"), r.why());
    assertEquals(r, resolve("auto", W44, NO_PROPS));
    assertTrue(r.bootLine().contains("effective=protocol upstream=shadow"), r.bootLine());
    // The opt-in applies it.
    assertEquals(Upstream.APPLY, resolve("upstream", W44, NO_PROPS).upstream());
  }

  @Test
  void explicitCapsOverrideTheNetworkAndTheControllerShadows() {
    // What darwin-2 would get on the w44 config with its current flags.
    Resolution r = resolve(null, W44, LIVE);
    assertEquals(Upstream.SHADOW, r.upstream());
    assertEquals("fixed-caps", r.sizing());
    assertTrue(r.overridesNetwork(), "logged as a WARNING");
    assertTrue(r.why().contains("OVERRIDE"), r.why());
    assertTrue(r.why().contains("ebMaxTxs=2000"), r.why());
  }

  @Test
  void anE35ModeOverridesTheNetwork() {
    for (String mode : new String[] {"apply", "shadow", "off"}) {
      Resolution r = resolve(mode, W44, NO_PROPS);
      assertEquals(Upstream.SHADOW, r.upstream(), mode);
      assertTrue(r.overridesNetwork(), mode);
    }
    assertEquals("e35-apply", resolve("apply", W44, NO_PROPS).sizing());
    Resolution quiet = resolve("apply", W43, NO_PROPS);
    assertEquals(Upstream.OFF, quiet.upstream(), "nothing to override");
    assertFalse(quiet.overridesNetwork());
  }

  @Test
  void upstreamForcesTheControllerOnAndCapsStillBind() {
    Resolution r = resolve("upstream", W43, NO_PROPS);
    assertEquals(Upstream.APPLY, r.upstream());
    assertEquals("upstream", r.sizing());
    Resolution both = resolve("UPSTREAM", W44, LIVE);
    assertEquals(Upstream.APPLY, both.upstream());
    assertEquals("upstream+caps", both.sizing());
    assertFalse(both.overridesNetwork());
  }

  @Test
  void dOverridesReachTheResolvedConstants() {
    Map<String, String> p = new HashMap<>();
    p.put(LeiosAdaptiveEndorsements.Config.OVERRIDE_PREFIX + "minScale", "0.3");
    Resolution r =
        resolve(null, "{\"LeiosAdaptiveEndorsements\": {\"GainP\": 3, \"MinScale\": 0.2}}", p);
    assertEquals(new LeiosAdaptiveEndorsements.Config(3, 0.1, 0.03, 0.3, 20), r.config());
  }
}
