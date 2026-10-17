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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.DijkstraW41Parameters;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * {@link DijkstraGenesis#w42ParameterEntries()} is the proto-devnet's entries 46–53, and a 16-key
 * document does not yield them.
 */
final class DijkstraGenesisW42ParameterEntriesTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void theProtoDevnetGenesisGivesEntries46To53() throws IOException {
    DijkstraGenesis genesis =
        DijkstraGenesis.parse(resource("/genesis/synthetic-dijkstra-genesis-w41.json"));
    StringBuilder sb = new StringBuilder();
    for (byte[] entry : DijkstraW41Parameters.arrayEntries(genesis.w42ParameterEntries())) {
      sb.append(HEX.formatHex(entry)).append(' ');
    }
    assertEquals("00 d81e820101 00 00 80 d81e820001 00 00", sb.toString().trim());
  }

  @Test
  void a16KeyGenesisHasNoW42ParameterEntries() throws IOException {
    DijkstraGenesis genesis =
        DijkstraGenesis.parse(resource("/genesis/synthetic-dijkstra-genesis-w36.json"));
    assertThrows(IllegalStateException.class, genesis::w42ParameterEntries);
  }

  private static String resource(String name) throws IOException {
    try (InputStream in = DijkstraGenesisW42ParameterEntriesTest.class.getResourceAsStream(name)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
