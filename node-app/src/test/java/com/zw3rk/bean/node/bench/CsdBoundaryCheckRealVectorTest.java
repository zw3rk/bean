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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.node.mithril.PoolIdBech32;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The H1 hook against the REAL published CSD(658) vector (2673 mainnet pools, committed under
 * {@code mithril/vectors}) and the REAL certificate root {@code 64cf7a69...}: the loader accepts
 * the file, a mark equal to it passes with that exact root, and one differing pool fails.
 */
final class CsdBoundaryCheckRealVectorTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String CERT_ROOT =
      "64cf7a69368fd8f2a0b1327d7bfe1f7db29ebffdebc2e2387671ba0e6062835b";

  @TempDir Path dir;

  private static String resource(String name) throws IOException {
    try (InputStream in = CsdBoundaryCheckRealVectorTest.class.getResourceAsStream(name)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** pool bech32 to stake, read straight from the committed vector (flat string scan). */
  private static Map<String, Long> publishedVector(String json) {
    Map<String, Long> out = new HashMap<>();
    Matcher m = Pattern.compile("\"(pool1[0-9a-z]+)\"\\s*:\\s*(\\d+)").matcher(json);
    while (m.find()) {
      out.put(m.group(1), Long.parseLong(m.group(2)));
    }
    return out;
  }

  /** A tracker whose mark is exactly {@code stakeByPoolBech32}, one credential per pool. */
  private static LedgerStateTracker trackerWithMark(Map<String, Long> stakeByPoolBech32) {
    Map<Credential, Long> stake = new HashMap<>();
    Map<Credential, byte[]> delegation = new HashMap<>();
    Map<String, byte[]> vrf = new HashMap<>();
    int i = 0;
    for (var e : stakeByPoolBech32.entrySet()) {
      byte[] cred = new byte[28];
      cred[0] = (byte) (i >> 8);
      cred[1] = (byte) i;
      cred[27] = 1;
      i++;
      Credential c = Credential.keyHash(cred);
      byte[] pool = HEX.parseHex(PoolIdBech32.toPoolIdHex(e.getKey()).orElseThrow());
      stake.put(c, e.getValue());
      delegation.put(c, pool);
      vrf.put(HEX.formatHex(pool), new byte[32]);
    }
    StakeSnapshot mark = new StakeSnapshot(stake, delegation, vrf);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    LedgerState ledger = new LedgerState();
    ledger.seedSnapshots(mark, empty, empty, 659);
    return new LedgerStateTracker(ledger);
  }

  private Path committedVector() throws IOException {
    Path f = dir.resolve("csd-658-stake-distribution.json");
    Files.writeString(f, resource("/mithril/vectors/csd-658-stake-distribution.json"));
    return f;
  }

  @Test
  void aMarkEqualToTheRealPublishedVectorPassesWithTheCertifiedRoot() throws IOException {
    Map<String, Long> published =
        publishedVector(resource("/mithril/vectors/csd-658-stake-distribution.json"));
    assertEquals(2673, published.size(), "the scan reads every pool of the real vector");
    CsdBoundaryCheck check =
        CsdBoundaryCheck.load(committedVector(), CERT_ROOT, trackerWithMark(published));

    check.onBoundary(659, 1L, null);

    assertTrue(check.asserted());
    assertFalse(check.failed(), String.valueOf(check.result()));
    assertEquals(CERT_ROOT, check.result().get("beanRoot"));
    assertEquals(2673, check.result().get("publishedPools"));
  }

  @Test
  void oneDifferingPoolOfTheRealVectorFails() throws IOException {
    Map<String, Long> published =
        new HashMap<>(
            publishedVector(resource("/mithril/vectors/csd-658-stake-distribution.json")));
    String any = published.keySet().iterator().next();
    published.merge(any, 1L, Long::sum);
    CsdBoundaryCheck check =
        CsdBoundaryCheck.load(committedVector(), CERT_ROOT, trackerWithMark(published));

    check.onBoundary(659, 1L, null);

    assertTrue(check.failed());
    assertEquals(1, check.result().get("mismatches"));
  }
}
