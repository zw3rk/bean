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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CN160: POOLREAP reaps exactly the pools whose retirement epoch equals the epoch being entered
 * (cardano-ledger {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:172}: {@code
 * v == e}). A stale (earlier) seeded entry is not due; it stays pending and the pool stays
 * registered, exactly as the reference keeps it.
 */
final class Regression_w3j5_cn160_poolreap_due_set_is_the_entered_epoch {

  private static final byte[] POOL = filled(28, 0xE1);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static LedgerState registeredAtEpoch300(long seededRetirementEpoch) {
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0xA2)),
            List.of(),
            List.of(
                new PoolRegistration(
                    POOL,
                    filled(32, 0xEB),
                    new PoolParameters(
                        1_000L, 340L, Ratio.of(1, 50), key(0x96), List.of(key(0x77))))),
            List.of()));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    s.seedPendingRetirements(Map.of(POOL_HEX, seededRetirementEpoch));
    return s;
  }

  /** (+) An entry equal to the entered epoch is due: the pool is reaped. */
  @Test
  void anEntryEqualToTheEnteredEpochIsReaped() {
    LedgerState s = registeredAtEpoch300(301L);
    assertTrue(s.isPoolRegistered(POOL_HEX));
    s.tickEpoch(); // 300 -> 301
    assertFalse(s.isPoolRegistered(POOL_HEX));
  }

  /** (-) A stale entry (below the entered epoch) is not due; the pool stays registered. */
  @Test
  void aStaleEntryIsNotReaped() {
    LedgerState s = registeredAtEpoch300(300L);
    s.tickEpoch(); // 300 -> 301
    assertTrue(s.isPoolRegistered(POOL_HEX), "CN160: PoolReap.hs:172 reaps only v == e");
    assertTrue(s.pendingRetirements().containsKey(POOL_HEX));
  }
}
