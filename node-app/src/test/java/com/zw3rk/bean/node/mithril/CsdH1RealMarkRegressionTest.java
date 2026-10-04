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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * H1 as a committed regression (plan §8 items 9, 10). The excerpt {@code
 * bean-mark-659-excerpt.json} records what bean's OWN mark entering mainnet epoch 659 was in the
 * offline replay (a digest over all 2,673 positive pools, a sample, and the zero-stake pools bean
 * holds but upstream drops). The published CSD(658) is the committed {@code
 * csd-658-stake-distribution.json}.
 */
final class CsdH1RealMarkRegressionTest {

  private static final String ROOT_658 =
      "64cf7a69368fd8f2a0b1327d7bfe1f7db29ebffdebc2e2387671ba0e6062835b";

  @SuppressWarnings("unchecked")
  private static Map<String, Object> excerpt() throws IOException {
    try (InputStream in =
        CsdH1RealMarkRegressionTest.class.getResourceAsStream(
            "/mithril/vectors/bean-mark-659-excerpt.json")) {
      return (Map<String, Object>)
          DiagnosticsJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static String digest(Map<String, Long> byBech32) throws NoSuchAlgorithmException {
    StringBuilder sb = new StringBuilder();
    new TreeMap<>(byBech32).forEach((k, v) -> sb.append(k).append(' ').append(v).append('\n'));
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256")
                .digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void beansMarkIsThePublishedDistributionPoolForPool() throws Exception {
    Map<String, Object> ex = excerpt();
    Map<String, Long> published = MithrilTestVectors.csd658().stakeByPoolId();
    assertEquals(((Number) ex.get("pools_positive")).intValue(), published.size());
    assertEquals(
        ((Number) ex.get("total_positive_lovelace")).longValue(),
        published.values().stream().mapToLong(Long::longValue).sum());
    assertEquals(ex.get("sha256_of_sorted_lines_bech32_space_stake_newline"), digest(published));
    ((Map<String, Object>) ex.get("sample_positive"))
        .forEach(
            (pool, stake) ->
                assertEquals(((Number) stake).longValue(), published.get(pool), "pool " + pool));
  }

  @Test
  void aSingleLovelaceOfDriftIsDetected() throws Exception {
    Map<String, Long> drifted = new HashMap<>(MithrilTestVectors.csd658().stakeByPoolId());
    String pool = drifted.keySet().iterator().next();
    drifted.merge(pool, 1L, Long::sum);
    assertNotEquals(
        excerpt().get("sha256_of_sorted_lines_bech32_space_stake_newline"), digest(drifted));
  }

  /** The whole path: a ledger whose mark is that distribution (+ zero-stake pools) to the root. */
  @Test
  void ledgerMarkWithZeroStakePoolsYieldsTheCertifiedRoot() throws Exception {
    Map<String, Long> published = MithrilTestVectors.csd658().stakeByPoolId();
    @SuppressWarnings("unchecked")
    List<String> zero = (List<String>) excerpt().get("zero_stake_pools_hex");
    assertFalse(zero.isEmpty());
    Map<Credential, Long> stake = new HashMap<>();
    Map<Credential, byte[]> deleg = new HashMap<>();
    int i = 0;
    HexFormat hex = HexFormat.of();
    for (Map.Entry<String, Long> e : published.entrySet()) {
      Credential c = cred(i++);
      stake.put(c, e.getValue());
      deleg.put(c, hex.parseHex(PoolIdBech32.toPoolIdHex(e.getKey()).orElseThrow()));
    }
    for (String z : zero) {
      Credential c = cred(i++);
      stake.put(c, 0L);
      deleg.put(c, hex.parseHex(z));
      assertTrue(PoolIdBech32.toPoolIdHex(PoolIdBech32.toBech32(z)).isPresent());
      assertFalse(published.containsKey(PoolIdBech32.toBech32(z)), "zero-stake pool is published");
    }
    StakeSnapshot mark = new StakeSnapshot(stake, deleg);
    StakeSnapshot other = new StakeSnapshot(Map.of(), Map.of());
    LedgerState ls = new LedgerState();
    ls.seedSnapshots(mark, other, other, 659);

    CsdMessageBuilder builder =
        new CsdMessageBuilder(CsdStakeSource.ofLedger(LedgerReadGate.confined(() -> ls)));
    Beacon beacon = builder.beaconFor(TimePoint.withoutTip(659, 9233)).orElseThrow();
    assertEquals(new Beacon.CardanoStakeDistribution(658), beacon);
    assertEquals(
        Optional.of(ROOT_658),
        builder
            .entityParts(beacon)
            .part(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT));
  }

  private static Credential cred(int i) {
    byte[] h = new byte[28];
    h[0] = (byte) (i >> 8);
    h[1] = (byte) i;
    return Credential.keyHash(h);
  }
}
