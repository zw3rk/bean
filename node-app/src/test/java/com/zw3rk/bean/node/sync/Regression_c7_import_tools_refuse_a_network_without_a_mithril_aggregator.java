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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C7, the owner's ruling for blocks Mithril has not certified (2026-10-14, "Stop at the certified
 * tip"): on a network without a Mithril aggregator (magic 164, a devnet) there is no certified
 * digest list, so both import tools import nothing. They refuse at once, before a store is opened
 * or anything is fetched, and say why and what to use instead.
 *
 * <p>The rule the certified list stands for is the Haskell node's full validation of every block it
 * writes to its immutable DB ({@code Shelley/Rules/Utxow.hs:377-434}, {@code Utxo.hs:468-526} at
 * the pin cardano-ledger {@code a8202cd7f3}; {@code :375-432}, {@code :466-524} at the relays'
 * cardano-ledger-conway-1.22.1.0); without the list the import tools have nothing that stands for
 * it.
 */
final class Regression_c7_import_tools_refuse_a_network_without_a_mithril_aggregator {

  private static void saysWhyAndWhatInstead(IllegalArgumentException refused, String network) {
    String m = refused.getMessage();
    assertTrue(m.contains(network), "names the network: " + m);
    assertTrue(m.contains("no Mithril aggregator"), "says why: " + m);
    assertTrue(m.contains("import nothing"), "says what it does: " + m);
    assertTrue(m.contains("Run the node itself"), "says what to use instead: " + m);
  }

  @Test
  void thePeerToolRefusesMagic164AndADevnetBeforeOpeningAStore(@TempDir Path dir) {
    for (String magic : new String[] {"164", "42"}) {
      Path db = dir.resolve("m" + magic + ".db");
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  FromGenesisSyncMain.Options.parse(
                      new String[] {"--magic", magic, "--db", db.toString()}));
      saysWhyAndWhatInstead(refused, "magic " + magic);
      assertThrows(
          IllegalArgumentException.class,
          () -> FromGenesisSyncMain.main(new String[] {"--magic", magic, "--db", db.toString()}));
      assertFalse(Files.exists(db), "no store is created");
    }
  }

  @Test
  void theChunkToolRefusesANetworkWithoutAnAggregatorBeforeOpeningAStore(@TempDir Path dir) {
    for (String network : new String[] {"leios", "devnet"}) {
      Path db = dir.resolve(network + ".db");
      String[] args = {"--dir", dir.toString(), "--network", network, "--db", db.toString()};
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class, () -> TurboChunkSyncMain.Options.parse(args));
      saysWhyAndWhatInstead(refused, "'" + network + "'");
      assertThrows(IllegalArgumentException.class, () -> TurboChunkSyncMain.main(args));
      assertFalse(Files.exists(db), "no store is created");
    }
  }

  @Test
  void theNetworksWithAnAggregatorAreTaken(@TempDir Path dir) {
    for (String magic : new String[] {"764824073", "1", "2"}) {
      assertDoesNotThrow(() -> FromGenesisSyncMain.Options.parse(new String[] {"--magic", magic}));
    }
    for (String network : new String[] {"mainnet", "preprod", "preview"}) {
      assertDoesNotThrow(
          () ->
              TurboChunkSyncMain.Options.parse(
                  new String[] {"--dir", dir.toString(), "--network", network}));
    }
  }
}
