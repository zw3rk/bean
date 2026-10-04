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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * H1 as a reproducible gate (plan section 8 item 10): bean's own {@code mark} entering mainnet
 * epoch 659, produced by an OFFLINE REPLAY of public Mithril immutable chunks across the 658 to 659
 * boundary, equals the published {@code CardanoStakeDistribution(658)} pool for pool, and {@link
 * CsdMessageBuilder#rootHex} over it equals the certificate root {@code 64cf7a69...}.
 *
 * <p>The replay output is supplied through the environment variable {@code
 * BEAN_H1_SIGMA=<h1-sigma.json>} (the forked test JVM inherits it; gradle does not forward
 * arbitrary {@code -D}); without it the test is skipped. Produce it with (public Mithril data only,
 * no live system):
 *
 * <pre>{@code
 * make sigma-oracle-soak NETWORK=mainnet \
 *   SNAPSHOT=<data>/mainnet-e658-i9223/ancillary \
 *   CHUNKS=<data>/chunks-09219-09229 \
 *   OUT=<data>/out/h1-report.json SIGMA=<data>/out/h1-sigma.json
 * }</pre>
 *
 * where {@code SNAPSHOT} is the EXTRACTED ancillary directory {@code
 * <data>/mainnet-e658-i9223/ancillary} (it holds {@code ledger/199151949} and {@code
 * ancillary_manifest.json}). The two public inputs are the Mithril release-mainnet ancillary
 * archive for e658 i9223 and the immutable files 09219-09229; {@code CHUNKS} holds those immutable
 * files (the range crosses slot 199324800, the 658 to 659 boundary). Then run:
 *
 * <pre>{@code
 * BEAN_H1_SIGMA=<data>/out/h1-sigma.json \
 *   gradle :node-app:test --rerun --tests CsdMarkEpoch659CertifiedRootGateTest
 * }</pre>
 *
 * <p>The sigma dump rows are {@code rows[enteredEpoch].snapshots.mark.pools} ({@code hex(poolId) ->
 * lovelace}). Pools with zero stake are dropped, as upstream does ({@code
 * internal/cardano-node/mithril-cardano-node-chain/src/chain_observer/pallas_observer.rs:213-235}
 * at mithril {@code 3f6cb73f}).
 */
final class CsdMarkEpoch659CertifiedRootGateTest {

  private static final long ENTERED_EPOCH = 659;
  private static final String CERTIFIED_ROOT =
      "64cf7a69368fd8f2a0b1327d7bfe1f7db29ebffdebc2e2387671ba0e6062835b";

  @Test
  @DisplayName("H1: replayed bean mark entering 659 == CSD(658) and its root == 64cf7a69...")
  void replayedMarkEqualsPublishedCsdAndRootMatchesCertificate() throws IOException {
    String prop = System.getenv("BEAN_H1_SIGMA");
    Assumptions.assumeTrue(
        prop != null && !prop.isBlank(),
        "no BEAN_H1_SIGMA=<h1-sigma.json>; see the class javadoc for the offline replay recipe");

    Map<String, Long> beanHex = markEntering(Path.of(prop), ENTERED_EPOCH);
    Map<String, Long> published = new HashMap<>();
    MithrilTestVectors.csd658()
        .stakeByPoolId()
        .forEach((bech32, stake) -> published.put(poolHex(bech32), stake));

    List<String> mismatches = new java.util.ArrayList<>();
    Map<String, Long> all = new TreeMap<>(beanHex);
    published.keySet().forEach(k -> all.putIfAbsent(k, null));
    for (String pool : all.keySet()) {
      if (!java.util.Objects.equals(beanHex.get(pool), published.get(pool))) {
        mismatches.add(pool + ": bean=" + beanHex.get(pool) + " published=" + published.get(pool));
      }
    }
    assertTrue(
        mismatches.isEmpty(),
        "H1 RED: "
            + mismatches.size()
            + " pool(s) differ:\n"
            + String.join("\n", mismatches.subList(0, Math.min(20, mismatches.size()))));
    assertEquals(CERTIFIED_ROOT, CsdMessageBuilder.rootHex(beanHex));
  }

  /** Reads the {@code --sigma-out} dump: positive mark stake of the row entering {@code epoch}. */
  static Map<String, Long> markEntering(Path sigma, long epoch) throws IOException {
    Object root = DiagnosticsJson.parse(Files.readString(sigma));
    for (Object row : (List<?>) ((Map<?, ?>) root).get("rows")) {
      Map<?, ?> r = (Map<?, ?>) row;
      if (((Number) r.get("enteredEpoch")).longValue() != epoch) {
        continue;
      }
      Map<?, ?> pools =
          (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) r.get("snapshots")).get("mark")).get("pools");
      Map<String, Long> out = new HashMap<>();
      pools.forEach(
          (k, v) -> {
            long stake = ((Number) v).longValue();
            if (stake > 0) {
              out.put((String) k, stake);
            }
          });
      return out;
    }
    throw new AssertionError("no row with enteredEpoch=" + epoch + " in " + sigma);
  }

  private static String poolHex(String bech32) {
    return PoolIdBech32.toPoolIdHex(bech32)
        .orElseThrow(() -> new AssertionError("undecodable pool id " + bech32));
  }
}
