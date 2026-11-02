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
package com.zw3rk.bean.node.egress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The egress budget follows the network's node config, upstream's default, or bean's override. */
final class EgressSettingsTest {

  @TempDir Path dir;

  private Path genesisWithConfig(String configJson) throws Exception {
    Path genesis = dir.resolve("shelley-genesis.json");
    Files.writeString(genesis, "{}");
    if (configJson != null) {
      Files.writeString(dir.resolve("config.json"), configJson);
    }
    return genesis;
  }

  private static EgressSettings resolve(Path genesis, Map<String, String> props) {
    return EgressSettings.resolve(genesis, props::get);
  }

  @Test
  void theBudgetComesFromTheNetworksConfig() throws Exception {
    Path g = genesisWithConfig("{\"Protocol\":\"Cardano\",\"EgressBudgetMbps\": 100}");
    EgressSettings s = resolve(g, Map.of());
    assertEquals(100.0, s.budgetMbps());
    assertTrue(s.scheduled());
    assertTrue(s.source().contains("config.json"), s.source());
    assertEquals(100e6 / 8, s.bytesPerSecond());
  }

  @Test
  void aFractionalConfigBudgetIsRead() throws Exception {
    EgressSettings s = resolve(genesisWithConfig("{\"EgressBudgetMbps\": 12.5}"), Map.of());
    assertEquals(12.5, s.budgetMbps());
  }

  @Test
  void withoutTheKeyTheUpstreamDefaultOf250Applies() throws Exception {
    // the w43 config (book.play, 2026-11-02) has no EgressBudgetMbps: a w44 node still runs 250
    EgressSettings s = resolve(genesisWithConfig("{\"Protocol\":\"Cardano\"}"), Map.of());
    assertEquals(250.0, s.budgetMbps());
    assertTrue(s.scheduled());
    assertTrue(s.source().startsWith("upstream default"), s.source());
  }

  @Test
  void withoutAConfigFileTheUpstreamDefaultApplies() throws Exception {
    assertEquals(250.0, resolve(genesisWithConfig(null), Map.of()).budgetMbps());
    assertEquals(250.0, resolve(null, Map.of()).budgetMbps());
  }

  @Test
  void aConfigBudgetOfZeroOrLessTurnsSchedulingOff() throws Exception {
    // Run.hs:1079: ncEgressBudgetMbps <= 0 -> dcEgressScheduling = Nothing
    assertFalse(resolve(genesisWithConfig("{\"EgressBudgetMbps\": 0}"), Map.of()).scheduled());
    assertFalse(resolve(genesisWithConfig("{\"EgressBudgetMbps\": -5}"), Map.of()).scheduled());
  }

  @Test
  void theOverrideBeatsTheConfig() throws Exception {
    Path g = genesisWithConfig("{\"EgressBudgetMbps\": 100}");
    EgressSettings s = resolve(g, Map.of(EgressSettings.BUDGET_PROPERTY, "40"));
    assertEquals(40.0, s.budgetMbps());
    assertTrue(s.source().contains(EgressSettings.BUDGET_PROPERTY), s.source());
  }

  @Test
  void theOverrideCanDisableTheScheduler() throws Exception {
    Path g = genesisWithConfig("{\"EgressBudgetMbps\": 100}");
    for (String off : List.of("off", "OFF", "0", "unlimited", "disabled", "none")) {
      EgressSettings s = resolve(g, Map.of(EgressSettings.BUDGET_PROPERTY, off));
      assertFalse(s.scheduled(), off);
      assertTrue(s.describe().contains("OFF"), s.describe());
    }
  }

  @Test
  void aMalformedOverrideOrConfigRefusesBoot() throws Exception {
    Path g = genesisWithConfig("{\"EgressBudgetMbps\": \"fast\"}");
    assertThrows(IllegalArgumentException.class, () -> resolve(g, Map.of()));
    Path ok = genesisWithConfig("{}");
    assertThrows(
        IllegalArgumentException.class,
        () -> resolve(ok, Map.of(EgressSettings.BUDGET_PROPERTY, "lots")));
    assertThrows(
        IllegalArgumentException.class,
        () -> resolve(ok, Map.of(EgressSettings.BUDGET_PROPERTY, "-1")));
  }

  @Test
  void withTheSchedulerOverriddenOffAMalformedConfigIsNeverRead() throws Exception {
    Path g = genesisWithConfig("{ this is not json");
    EgressSettings s = resolve(g, Map.of(EgressSettings.BUDGET_PROPERTY, "off"));
    assertFalse(s.scheduled());
    assertFalse(s.meter());
  }

  @Test
  void meterAndExpressFlags() throws Exception {
    Path g = genesisWithConfig("{}");
    EgressSettings d = resolve(g, Map.of());
    assertFalse(d.meter(), "the meter is default off");
    assertTrue(d.localRootExpress(), "local-root express is bean's default");
    Map<String, String> p = new HashMap<>();
    p.put(EgressSettings.METER_PROPERTY, "true");
    p.put(EgressSettings.METER_INTERVAL_PROPERTY, "15");
    p.put(EgressSettings.EXPRESS_PROPERTY, "false");
    EgressSettings s = resolve(g, p);
    assertTrue(s.meter());
    assertEquals(15, s.meterIntervalSeconds());
    assertFalse(s.localRootExpress());
  }

  @Test
  void localRootHostsAreParsedFromPeerSpecs() {
    assertEquals("relay.example", EgressWiring.hostOf("relay.example:3003"));
    assertEquals("192.0.2.1", EgressWiring.hostOf("192.0.2.1:3001:164"));
    assertEquals("2001:db8::1", EgressWiring.hostOf("[2001:db8::1]:3001"));
    assertEquals("bare.example", EgressWiring.hostOf("bare.example"));
    assertEquals(null, EgressWiring.hostOf(" "));
    assertTrue(EgressWiring.isIpLiteral("192.0.2.1"));
    assertFalse(EgressWiring.isIpLiteral("relay.example"));
  }
}
