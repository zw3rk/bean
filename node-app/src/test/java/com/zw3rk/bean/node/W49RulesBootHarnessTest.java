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

import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.node.genesis.W49GenesisFixtures;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A W42 {@code dijkstra-genesis.json} arms the rc-2026w41 header rules; a W49 one (the same 24 keys
 * with {@code refInputsCostPerMultiAssetPolicy} renamed to {@code refInputsCostPerMultiAssetByte})
 * arms the W49 rules, so a Dijkstra header's identity hash follows the generation: whole-header
 * under W41, body-and-signature under W49.
 *
 * <p>Runs in the boot-harness JVM: {@link BootConfigStage#resolve} arms process-wide latches.
 */
final class W49RulesBootHarnessTest {

  @TempDir Path dir;

  @BeforeEach
  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.PROPERTY);
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  @Test
  @Timeout(120)
  void w42GenesisArmsTheW41HeaderRules() throws Exception {
    BootConfigStage.resolve(devnetArgs(false));
    assertEquals(LeiosPrototype.W42, LeiosPrototype.active());
    assertEquals(PraosHeaderCodec.Rules.W41, PraosHeaderCodec.rules());
  }

  @Test
  @Timeout(120)
  void w49GenesisArmsTheW49HeaderRules() throws Exception {
    BootConfigStage.resolve(devnetArgs(true));
    assertEquals(LeiosPrototype.W49, LeiosPrototype.active());
    assertEquals(PraosHeaderCodec.Rules.W49, PraosHeaderCodec.rules());
  }

  private String[] devnetArgs(boolean w49) throws IOException {
    Path shelley = copy("/genesis/leios-164-shelley-genesis.json", "shelley-genesis.json");
    String dijkstra;
    try (InputStream in =
        W49RulesBootHarnessTest.class.getResourceAsStream(
            "/genesis/synthetic-dijkstra-genesis-w41.json")) {
      if (in == null) {
        throw new IllegalStateException("missing fixture synthetic-dijkstra-genesis-w41.json");
      }
      dijkstra = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    }
    if (w49) {
      dijkstra = W49GenesisFixtures.fromW42Synthetic(dijkstra);
    }
    Path dijkstraFile = dir.resolve("dijkstra-genesis.json");
    Files.writeString(dijkstraFile, dijkstra);
    return new String[] {
      "--network",
      "leios",
      "--db-dir",
      dir.resolve("db").toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--shelley-genesis",
      shelley.toString(),
      "--peers",
      "127.0.0.1:3001",
      "--leios"
    };
  }

  private Path copy(String resource, String name) throws IOException {
    Path target = dir.resolve(name);
    try (InputStream in = W49RulesBootHarnessTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + resource);
      }
      Files.write(target, in.readAllBytes());
    }
    return target;
  }
}
