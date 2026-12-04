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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.junit.jupiter.api.Test;

/**
 * rc-2026w49 step: the dijkstra-genesis renames {@code refInputsCostPerMultiAssetPolicy} to {@code
 * refInputsCostPerMultiAssetByte} (cardano-ledger leios-main {@code PParams.hs:467}, still update
 * tag 55). A 24-key document with the new name is W49, with the old name W42; a document carrying
 * both is refused. The live rc-2026w49 testnet's {@code dijkstra-genesis.json} (magic 164) is the
 * oracle: it carries the new name.
 */
final class DijkstraGenesisW49ValuesTest {

  private static String w41() throws IOException {
    try (InputStream in =
        DijkstraGenesisW41ValuesTest.class.getResourceAsStream(
            "/genesis/synthetic-dijkstra-genesis-w41.json")) {
      return new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static String w49() throws IOException {
    return w41().replace("refInputsCostPerMultiAssetPolicy", "refInputsCostPerMultiAssetByte");
  }

  /** (+) The renamed document is W49 and the value is preserved. */
  @Test
  void theRenamedDocumentIsW49() throws IOException {
    DijkstraGenesis g = DijkstraGenesis.parse(w49());
    assertEquals(LeiosPrototype.W49, g.prototype());
    DijkstraGenesis.W41GenesisParams p = g.w41().orElseThrow();
    assertTrue(p.multiAssetByteKey());
    assertEquals(0L, p.refInputsCostPerMultiAsset());
  }

  /** (+) The old name still selects W42. */
  @Test
  void theOldNameStillSelectsW42() throws IOException {
    DijkstraGenesis g = DijkstraGenesis.parse(w41());
    assertEquals(LeiosPrototype.W42, g.prototype());
    assertFalse(g.w41().orElseThrow().multiAssetByteKey());
  }

  /** (−) A document carrying both the old and the new name is refused. */
  @Test
  void bothNamesAreRefused() throws IOException {
    String both =
        w49()
            .replace(
                "\"refInputsCostPerMultiAssetByte\": 0",
                "\"refInputsCostPerMultiAssetByte\": 0, \"refInputsCostPerMultiAssetPolicy\": 0");
    assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(both));
  }

  /** (+) The operator banner names the rc-2026w49 line. */
  @Test
  void theBannerNamesRc2026w49() throws IOException {
    String banner = DijkstraGenesis.parse(w49()).describe(1000, 90_112);
    assertTrue(banner.startsWith("rc-2026w49 line (w49)"), banner);
    assertFalse(banner.startsWith("rc-2026w42"), banner);
  }
}
