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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * BF-1, accounting-fold twin of the node-app genesis seed: a genesis pool's voting key is
 * registered in the genesis epoch (cardano-ledger {@code 5c12db1f} {@code
 * Shelley/Transition.hs:541-543}, {@code mkStakePoolState (nes ^. nesELL)}), so it carries
 * {@code bksRegisteredIn = 0} and ages out. A pool without a key gets no stamp.
 */
final class Regression_bf1_genesis_fold_stamps_leios_keys {

  private static final HexFormat HEX = HexFormat.of();
  private static final String KEYED = "11".repeat(28);
  private static final String KEYLESS = "22".repeat(28);

  /** (+) keyed pool stamped 0; (-) keyless pool unstamped. */
  @Test
  void theGenesisFoldStampsOnlyKeyedPoolsWithTheGenesisEpoch() {
    Map<String, Object> pools = new LinkedHashMap<>();
    pools.put(KEYED, pool("33", Optional.of(blsKey())));
    pools.put(KEYLESS, pool("44", Optional.empty()));
    Map<String, Object> genesis = Map.of("staking", Map.of("pools", pools, "stake", Map.of()));

    LedgerState ledger = new LedgerState();
    LedgerAccountingGenesisStaking.seedInto(ledger, genesis, Map.of(), Map.of());

    assertTrue(ledger.currentPoolParametersOf(KEYED).orElseThrow().rawLeiosKey().isPresent());
    assertEquals(Optional.of(0L), ledger.leiosKeyStampFor(KEYED, 1));
    assertEquals(Optional.of(0L), ledger.leiosKeyStampFor(KEYED, 3));
    assertTrue(ledger.currentPoolParametersOf(KEYLESS).orElseThrow().rawLeiosKey().isEmpty());
    assertEquals(Optional.empty(), ledger.leiosKeyStampFor(KEYLESS, 1));
  }

  private static Map<String, Object> pool(String vrfByte, Optional<Map<String, Object>> blsKey) {
    Map<String, Object> pool = new LinkedHashMap<>();
    pool.put("vrf", vrfByte.repeat(32));
    pool.put("pledge", 0L);
    pool.put("cost", 0L);
    pool.put("margin", 0L);
    pool.put("rewardAccount", Map.of("credential", Map.of("keyHash", "55".repeat(28))));
    pool.put("owners", List.of());
    blsKey.ifPresent(k -> pool.put("blsKey", k));
    return pool;
  }

  /** A W49-shaped genesis {@code blsKey}: 192-byte key, 96-byte proof (shape only). */
  private static Map<String, Object> blsKey() {
    return Map.of(
        "blsPubKey", HEX.formatHex(filled(192, 0x07)),
        "blsPossessionProof", HEX.formatHex(filled(96, 0x08)));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
