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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * LF1 step 1: {@code --leios} (env {@code BEAN_LEIOS=1}) is the one switch that turns on the
 * Dijkstra era and the Leios prototype (owner ruling 2026-10-14: "Dijkstra era and Leios
 * together"). Without it, a switch that only acts with the prototype on stops the boot and names
 * itself and the flag; with it, the prototype is refused on a public Cardano network unless a
 * dev/test override is set.
 *
 * <p><b>The upstream rule.</b> The stock node has the same switch: cardano-node {@code 11.0.1}
 * {@code cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185} sets the highest protocol
 * version the node supports to 12 only when {@code ExperimentalHardForksEnabled} is true, else 11.
 * The era windows it gates are the ledger's: {@code ConwayEra} 9..11 and {@code DijkstraEra}
 * 12..12, identical in both trees ({@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:132-141} at the pin
 * {@code a8202cd7f3}, {@code :131-140} at {@code cardano-ledger-conway-1.22.1.0}). The magic-164
 * network config sets {@code ExperimentalHardForksEnabled: true}; mainnet, PreProd and Preview do
 * not.
 */
final class Regression_lf1_leios_flag_guards_the_prototype {

  private static IllegalArgumentException refused(String... args) {
    return assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(args),
        "must stop the boot: " + String.join(" ", args));
  }

  /** (−) Every CLI sub-switch that asks for Leios behaviour, given without the flag. */
  @Test
  void aLeiosSubSwitchWithoutTheFlagStopsTheBootAndNamesItself() {
    List<List<String>> cases =
        List.of(
            List.of("--leios-wire", "demo"),
            List.of("--leios-wire", "cip"),
            List.of("--leios-produce"),
            List.of("--leios-header-mode", "v2"),
            List.of("--leios-header-mode", "auto"),
            List.of("--leios-header-v2"),
            // An above-ceiling major is still a Leios sub-switch; 12 itself is released
            // flaglessly since 12.0.0 (#6822) — see flaglessProtocolMajor12IsReleased.
            List.of("--protocol-major", "13"));
    for (List<String> sub : cases) {
      String[] args =
          Stream.concat(Stream.of("--network", "leios"), sub.stream()).toArray(String[]::new);
      String message = refused(args).getMessage();
      assertTrue(message.contains(sub.get(0)), "the refusal names the switch: " + message);
      assertTrue(message.contains("--leios "), "the refusal names the flag: " + message);
    }
  }

  /** (−) Every Leios-only system property, given without the flag. */
  @Test
  void aLeiosPropertyWithoutTheFlagStopsTheBootAndNamesItself() {
    for (String property :
        List.of(
            "cardano.bean.leios.prototype",
            "cardano.bean.leios.eb.enforce",
            "cardano.bean.leios.cert.enforce",
            "cardano.bean.leios.cert.structural.enforce",
            "cardano.bean.leios.vote.validate")) {
      String previous = System.getProperty(property);
      System.setProperty(property, property.endsWith("prototype") ? "w42" : "true");
      try {
        String message = refused("--network", "leios").getMessage();
        assertTrue(message.contains("-D" + property), "the refusal names it: " + message);
        assertTrue(message.contains("--leios "), "the refusal names the flag: " + message);
      } finally {
        if (previous == null) {
          System.clearProperty(property);
        } else {
          System.setProperty(property, previous);
        }
      }
    }
  }

  /** (+) With the flag, every sub-switch is admitted and means what it meant before. */
  @Test
  void theFlagAdmitsItsSubSwitches() {
    NodeConfig cfg =
        assertDoesNotThrow(
            () ->
                NodeConfig.parse(
                    new String[] {
                      "--network",
                      "leios",
                      "--leios",
                      "--leios-wire",
                      "demo",
                      "--leios-produce",
                      "--leios-header-mode",
                      "v2",
                      "--protocol-major",
                      "12"
                    }));
    assertEquals(NodeConfig.LeiosWire.DEMO, cfg.leiosWire());
    assertTrue(cfg.leiosProduce());
    assertEquals(12, cfg.producerProtocolMajor());
  }

  /** (−) The flag on a public Cardano network magic stops the boot. */
  @Test
  void theFlagOnAPublicNetworkStopsTheBoot() {
    for (String[] args :
        List.of(
            new String[] {"--network", "mainnet", "--leios"},
            new String[] {"--network", "preprod", "--leios"},
            new String[] {"--network", "preview", "--leios"},
            new String[] {"--network", "leios", "--target", "relay:3001:764824073", "--leios"},
            new String[] {"--target", "relay:3001:1", "--leios"},
            new String[] {"--target", "relay:3001:2", "--leios"})) {
      String message = refused(args).getMessage();
      assertTrue(message.contains("public"), "the refusal says why: " + message);
      assertTrue(message.contains("--leios"), "the refusal names the flag: " + message);
    }
  }

  /**
   * (+) Released 12.0.0 (cardano-node #6822): PV12 is no longer behind the flag, so a flagless
   * {@code --protocol-major 12} boots and carries major 12 (boot then arms the V12_0 era rules
   * flaglessly); only an above-ceiling major remains a refused Leios sub-switch.
   */
  @Test
  void flaglessProtocolMajor12IsReleased() {
    NodeConfig cfg =
        assertDoesNotThrow(
            () -> NodeConfig.parse(new String[] {"--network", "leios", "--protocol-major", "12"}));
    assertFalse(cfg.leios(), "the flag itself is still off");
    assertEquals(12, cfg.producerProtocolMajor());
    NodeConfig mainnet =
        assertDoesNotThrow(
            () -> NodeConfig.parse(new String[] {"--network", "mainnet", "--protocol-major", "12"}));
    assertEquals(12, mainnet.producerProtocolMajor());
  }

  /** (+) The flag on the Leios network or a private devnet magic boots. */
  @Test
  void theFlagOnALeiosOrDevnetMagicIsAdmitted() {
    assertDoesNotThrow(() -> NodeConfig.parse(new String[] {"--network", "leios", "--leios"}));
    assertDoesNotThrow(
        () -> NodeConfig.parse(new String[] {"--target", "127.0.0.1:3001:42", "--leios"}));
  }

  /**
   * (+) Neighbours that must keep booting without the flag: the switch values that ask for no Leios
   * behaviour ({@code --leios-wire none}, the flag-off wire every boot harness and K-KPARAM test
   * passes, and a Conway {@code --protocol-major}), and a plain public-network boot.
   */
  @Test
  void switchValuesThatAskForNoLeiosBehaviourStillBootWithoutTheFlag() {
    assertEquals(
        NodeConfig.LeiosWire.NONE,
        NodeConfig.parse(new String[] {"--network", "mainnet", "--leios-wire", "none"})
            .leiosWire());
    assertEquals(
        11,
        NodeConfig.parse(new String[] {"--network", "preview", "--protocol-major", "11"})
            .producerProtocolMajor());
    assertDoesNotThrow(() -> NodeConfig.parse(new String[] {"--network", "mainnet"}));
  }

  /** The flag is carried in the configuration, default off, and the banner line says which. */
  @Test
  void theFlagIsCarriedAndAnnounced() {
    assertFalse(NodeConfig.parse(new String[] {"--network", "leios"}).leios(), "default off");
    assertTrue(NodeConfig.parse(new String[] {"--network", "leios", "--leios"}).leios());
    assertTrue(NodeConfig.leiosBanner(true).contains("Leios prototype: ON"));
    assertTrue(NodeConfig.leiosBanner(false).contains("Leios prototype: off"));
  }

  /** (+) The dev/test override admits a public magic; without it the same magic is refused. */
  @Test
  void theDevOverrideAdmitsAPublicMagic() {
    assertDoesNotThrow(() -> NodeConfig.refuseLeiosOnPublicNetwork(764_824_073L, true));
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.refuseLeiosOnPublicNetwork(764_824_073L, false));
    assertDoesNotThrow(() -> NodeConfig.refuseLeiosOnPublicNetwork(164L, false));
  }
}
