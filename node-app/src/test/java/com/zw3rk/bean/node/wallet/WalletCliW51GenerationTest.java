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
package com.zw3rk.bean.node.wallet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The offline tools read the generation as the node does: the respun Musashi config (book.play
 * environments-pre/leios, 2026-12-18, vendored at {@code /genesis/musashi-w51/}) has the W49 key
 * set, and its sibling shelley-genesis (magic 164, systemStart 2026-12-18T00:00:00Z) lifts it to
 * W51A (rc-2026w51a / cardano-node 11.3.0 replaced rc-2026w51 on this genesis). {@code --prototype
 * w51} forces W51 on a W49 key set and {@code w51a} forces W51A; {@code w49} (or {@code w51})
 * against the respun genesis is refused.
 */
final class WalletCliW51GenerationTest {

  @TempDir Path dir;

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  private static String fixture(String name) throws Exception {
    try (InputStream in =
        WalletCliW51GenerationTest.class.getResourceAsStream("/genesis/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture /genesis/" + name + " not found");
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /**
   * A config directory holding the W51 dijkstra-genesis and the given shelley-genesis (or none).
   */
  private Path configDir(String name, String shelleyFixture) throws Exception {
    Path d = Files.createDirectories(dir.resolve(name));
    Files.writeString(
        d.resolve("dijkstra-genesis.json"), fixture("musashi-w51/dijkstra-genesis.json"));
    if (shelleyFixture != null) {
      Files.writeString(d.resolve("shelley-genesis.json"), fixture(shelleyFixture));
    }
    return d.resolve("dijkstra-genesis.json");
  }

  /** The respun key set alone is W49: the key set cannot tell the two generations apart. */
  @Test
  void theRespunKeySetAloneReadsW49() throws Exception {
    assertEquals(
        LeiosPrototype.W49,
        DijkstraGenesis.parse(fixture("musashi-w51/dijkstra-genesis.json")).prototype());
  }

  /** (+) With its sibling shelley-genesis (2026-12-18, magic 164) the respun config is W51A. */
  @Test
  void theRespunConfigIsW51AOnTheNetwork() throws Exception {
    Path genesis = configDir("w51", "musashi-w51/shelley-genesis.json");
    assertEquals(LeiosPrototype.W51A, DijkstraGenesis.generationOnNetwork(genesis, null));
    String[] rest =
        WalletCliMain.armGeneration(
            new String[] {"verify", "--dijkstra-genesis", genesis.toString(), "--cert-file", "x"});
    assertEquals(LeiosPrototype.W51A, LeiosPrototype.active());
    assertArrayEquals(new String[] {"verify", "--cert-file", "x"}, rest);
  }

  /** (−) The same key set beside the W49 chain's shelley-genesis (2026-12-03) stays W49. */
  @Test
  void beforeTheRespinTheKeySetStaysW49() throws Exception {
    Path genesis = configDir("w49", "musashi-w49/shelley-genesis-live-20261204.json");
    assertEquals(LeiosPrototype.W49, DijkstraGenesis.generationOnNetwork(genesis, null));
    WalletCliMain.armGeneration(new String[] {"--dijkstra-genesis", genesis.toString()});
    assertEquals(LeiosPrototype.W49, LeiosPrototype.active());
  }

  /** (−) No sibling shelley-genesis: the key-set reading (W49); an explicit file still decides. */
  @Test
  void withoutAShelleyGenesisTheKeySetDecides() throws Exception {
    Path genesis = configDir("bare", null);
    assertEquals(LeiosPrototype.W49, DijkstraGenesis.generationOnNetwork(genesis, null));
    Path shelley =
        configDir("other", "musashi-w51/shelley-genesis.json")
            .resolveSibling("shelley-genesis.json");
    assertEquals(LeiosPrototype.W51A, DijkstraGenesis.generationOnNetwork(genesis, shelley));
  }

  /** (+) --prototype w51 forces W51 on a W49 key set, and arms by name without a genesis. */
  @Test
  void prototypeW51ForcesW51() throws Exception {
    Path genesis = configDir("w49", "musashi-w49/shelley-genesis-live-20261204.json");
    WalletCliMain.armGeneration(
        new String[] {"--dijkstra-genesis", genesis.toString(), "--prototype", "w51"});
    assertEquals(LeiosPrototype.W51, LeiosPrototype.active());
    LeiosPrototype.resetForTesting();
    WalletCliMain.armGeneration(new String[] {"--prototype", "w51"});
    assertEquals(LeiosPrototype.W51, LeiosPrototype.active());
  }

  /** (+) --prototype w51a forces W51A on a W49 key set, and arms by name without a genesis. */
  @Test
  void prototypeW51aForcesW51A() throws Exception {
    Path genesis = configDir("w49", "musashi-w49/shelley-genesis-live-20261204.json");
    WalletCliMain.armGeneration(
        new String[] {"--dijkstra-genesis", genesis.toString(), "--prototype", "w51a"});
    assertEquals(LeiosPrototype.W51A, LeiosPrototype.active());
    LeiosPrototype.resetForTesting();
    WalletCliMain.armGeneration(new String[] {"--prototype", "rc-2026w51a"});
    assertEquals(LeiosPrototype.W51A, LeiosPrototype.active());
  }

  /**
   * (−) --prototype w51 against the W51A (respun) genesis is refused: it would downgrade the pin.
   */
  @Test
  void prototypeW51OnTheRespunGenesisIsRefused() throws Exception {
    Path genesis = configDir("w51", "musashi-w51/shelley-genesis.json");
    assertThrows(
        IllegalStateException.class,
        () ->
            WalletCliMain.armGeneration(
                new String[] {"--dijkstra-genesis", genesis.toString(), "--prototype", "w51"}));
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active(), "nothing was armed");
  }

  /** (−) --prototype w49 against the respun genesis is refused (the node refuses the same boot). */
  @Test
  void prototypeW49OnTheRespunGenesisIsRefused() throws Exception {
    Path genesis = configDir("w51", "musashi-w51/shelley-genesis.json");
    assertThrows(
        IllegalStateException.class,
        () ->
            WalletCliMain.armGeneration(
                new String[] {"--dijkstra-genesis", genesis.toString(), "--prototype", "w49"}));
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active(), "nothing was armed");
  }
}
