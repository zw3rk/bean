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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * T2.2 — {@link LeiosStakeLoader}: build a Fait-Accompli {@link LeiosRegistry} from the active
 * pool-stake map (as the ledger/leader-election layer holds it) binding each pool's registered BLS
 * voting key. Asserts the registry reflects the stake-ordered persistent/non-persistent split and
 * that quorum thresholds compute over the loaded stake.
 */
final class LeiosStakeLoaderTest {

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) n;
    b[1] = (byte) (n >> 8);
    return b;
  }

  /** A deterministic BLS voting public key for pool {@code n}. */
  private static byte[] key(int n) {
    return BlsVote.publicKey(BigInteger.valueOf(1000 + n));
  }

  @Test
  void buildsRegistryWithStakeOrderedSplit() {
    // Two large pools dominate the stake → they become persistent (top-stake, deterministic);
    // the small ones are non-persistent sortition candidates.
    List<LeiosStakeLoader.PoolEntry> entries = new ArrayList<>();
    entries.add(new LeiosStakeLoader.PoolEntry(pool(0), 1_000_000, key(0)));
    entries.add(new LeiosStakeLoader.PoolEntry(pool(1), 900_000, key(1)));
    entries.add(new LeiosStakeLoader.PoolEntry(pool(2), 10, key(2)));
    entries.add(new LeiosStakeLoader.PoolEntry(pool(3), 5, key(3)));

    LeiosRegistry registry = LeiosStakeLoader.load(entries, 4);

    assertEquals(1_900_015, registry.totalStake(), "total stake = sum of pool stakes");
    assertTrue(registry.persistentCount() >= 1, "the top-stake pool(s) are persistent");
    // The persistent voters resolve to the right keys, in descending-stake voter_id order.
    assertArrayEquals(
        key(0), registry.persistentKey(0).orElseThrow(), "persistent voter 0 = the largest pool");
    // Every loaded pool's key + stake is registered.
    for (LeiosStakeLoader.PoolEntry e : entries) {
      assertArrayEquals(e.blsPublicKey(), registry.key(e.poolId()).orElseThrow());
      assertEquals(e.stake(), registry.stake(e.poolId()).orElseThrow());
    }
  }

  @Test
  void mapAndKeyFunctionConvenienceSkipsPoolsWithoutAVotingKey() {
    Map<byte[], Long> stakes = new LinkedHashMap<>();
    stakes.put(pool(0), 100L);
    stakes.put(pool(1), 50L); // pool(1) has NO registered voting key → excluded from the committee
    stakes.put(pool(2), 25L);

    LeiosRegistry registry =
        LeiosStakeLoader.load(
            stakes,
            poolId -> poolId[0] == 1 ? Optional.empty() : Optional.of(key(poolId[0])),
            4);

    // pool(1) is excluded (no BLS key) → it cannot vote; its stake is not in the committee total.
    assertEquals(125, registry.totalStake(), "only key-bearing pools enter the committee");
    assertTrue(registry.key(pool(1)).isEmpty(), "the keyless pool is not registered");
    assertTrue(registry.key(pool(0)).isPresent());
    assertTrue(registry.key(pool(2)).isPresent());
  }

  @Test
  void rejectsAWrongLengthVotingKey() {
    List<LeiosStakeLoader.PoolEntry> bad =
        List.of(new LeiosStakeLoader.PoolEntry(pool(0), 100, new byte[10]));
    assertThrows(IllegalArgumentException.class, () -> LeiosStakeLoader.load(bad, 2));
  }

  @Test
  void emptyDistributionYieldsAnEmptyCommittee() {
    LeiosRegistry registry = LeiosStakeLoader.load(List.of(), 4);
    assertEquals(0, registry.totalStake());
    assertEquals(0, registry.persistentCount());
  }
}
