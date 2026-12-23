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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The tag-19 key tool reads the respun Musashi config as W51A, as the node does. */
final class LeiosKeyRegistrationW51Test {

  @TempDir Path dir;

  private Path copy(String fixture, String as) throws Exception {
    try (InputStream in =
        LeiosKeyRegistrationW51Test.class.getResourceAsStream("/genesis/" + fixture)) {
      Path out = dir.resolve(as);
      Files.writeString(out, new String(in.readAllBytes(), StandardCharsets.UTF_8));
      return out;
    }
  }

  /** (+) The respun genesis with its shelley-genesis is W51A; the key set alone is W49. */
  @Test
  void theRespunConfigResolvesW51A() throws Exception {
    Path dijkstra = copy("musashi-w51/dijkstra-genesis.json", "dijkstra-genesis.json");
    Path shelley = copy("musashi-w51/shelley-genesis.json", "shelley-genesis.json");
    assertEquals(
        LeiosPrototype.W51A, LeiosKeyRegistrationMain.resolveGeneration(null, dijkstra, shelley));
    assertEquals(
        LeiosPrototype.W51A,
        LeiosKeyRegistrationMain.resolveGeneration(null, dijkstra),
        "the sibling shelley-genesis is read when none is named");
    assertEquals(
        LeiosPrototype.W51A,
        LeiosKeyRegistrationMain.resolveGeneration(LeiosPrototype.W51A, dijkstra, shelley));
  }

  /**
   * (−) --prototype w49 or w51 against the respun (W51A) config is refused; w51 forces W51 and w51a
   * forces W51A on a W49 genesis.
   */
  @Test
  void anExplicitPrototypeIsReconciled() throws Exception {
    Path dijkstra = copy("musashi-w51/dijkstra-genesis.json", "dijkstra-genesis.json");
    Path w51 = copy("musashi-w51/shelley-genesis.json", "shelley-w51.json");
    Path w49 = copy("musashi-w49/shelley-genesis-live-20261204.json", "shelley-w49.json");
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosKeyRegistrationMain.resolveGeneration(LeiosPrototype.W49, dijkstra, w51));
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosKeyRegistrationMain.resolveGeneration(LeiosPrototype.W51, dijkstra, w51),
        "w51 would downgrade the respun chain's 11.3.0 pin");
    assertEquals(
        LeiosPrototype.W49, LeiosKeyRegistrationMain.resolveGeneration(null, dijkstra, w49));
    assertEquals(
        LeiosPrototype.W51,
        LeiosKeyRegistrationMain.resolveGeneration(LeiosPrototype.W51, dijkstra, w49));
    assertEquals(
        LeiosPrototype.W51A,
        LeiosKeyRegistrationMain.resolveGeneration(LeiosPrototype.W51A, dijkstra, w49));
  }
}
