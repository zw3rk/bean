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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.DijkstraW41Parameters;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Boot installs the proto-devnet's entries 46–53 when {@link LeiosPrototype#arm} accepts W42. That
 * arm does not need {@link LeiosPrototype#ALLOW_INCOMPLETE_W42}. A W36 boot stores nothing and does
 * not widen update keys 49–56.
 */
final class W42ParameterEntriesBootHarnessTest {

  private static final HexFormat HEX = HexFormat.of();

  @TempDir Path dir;

  @BeforeEach
  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.PROPERTY);
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  /** (+) A 24-key boot arms W42 with the property unset and stores entries 46–53. */
  @Test
  void aW42BootWithoutTheOptInStoresTheProtoDevnetEntries() throws Exception {
    assertFalse(LeiosPrototype.incompleteW42Allowed());
    BootConfigStage.resolve(args(true, "synthetic-dijkstra-genesis-w41.json"));
    assertSame(LeiosPrototype.W42, LeiosPrototype.active());
    assertTrue(PParamUpdateGrammar.widerUpdateKeys());
    StringBuilder sb = new StringBuilder();
    for (byte[] entry : DijkstraW41Parameters.initialEntries()) {
      sb.append(HEX.formatHex(entry)).append(' ');
    }
    assertEquals("00 d81e820101 00 00 80 d81e820001 00 00", sb.toString().trim());
  }

  @Test
  void anArmedW42BootStoresTheProtoDevnetEntries() throws Exception {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    BootConfigStage.resolve(args(true, "synthetic-dijkstra-genesis-w41.json"));
    assertSame(LeiosPrototype.W42, LeiosPrototype.active());
    assertTrue(PParamUpdateGrammar.widerUpdateKeys());
    StringBuilder sb = new StringBuilder();
    for (byte[] entry : DijkstraW41Parameters.initialEntries()) {
      sb.append(HEX.formatHex(entry)).append(' ');
    }
    assertEquals("00 d81e820101 00 00 80 d81e820001 00 00", sb.toString().trim());
  }

  @Test
  void aW36BootDoesNotWidenTheKeySet() throws Exception {
    BootConfigStage.resolve(args(true, "synthetic-dijkstra-genesis-w36.json"));
    assertSame(LeiosPrototype.W36, LeiosPrototype.active());
    assertFalse(PParamUpdateGrammar.widerUpdateKeys());
    assertEquals(List.of(), DijkstraW41Parameters.initialEntries());
  }

  private String[] args(boolean leios, String dijkstraGenesis) throws IOException {
    Path genesis = copy("/genesis/leios-164-shelley-genesis.json", "shelley-genesis.json");
    copy("/genesis/" + dijkstraGenesis, "dijkstra-genesis.json");
    List<String> a =
        new ArrayList<>(
            List.of(
                "--network",
                "leios",
                "--db-dir",
                dir.resolve("db").toString(),
                "--socket",
                dir.resolve("node.socket").toString(),
                "--shelley-genesis",
                genesis.toString(),
                "--peers",
                "127.0.0.1:3001"));
    if (leios) {
      a.add("--leios");
    }
    return a.toArray(String[]::new);
  }

  private Path copy(String resource, String name) throws IOException {
    Path target = dir.resolve(name);
    try (InputStream in = W42ParameterEntriesBootHarnessTest.class.getResourceAsStream(resource)) {
      Files.write(target, in.readAllBytes());
    }
    return target;
  }
}
