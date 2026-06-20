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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** The CertStateTracker folds blocks into CertState and rolls back precisely (HE-B2.5). */
final class CertStateTrackerTest {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential keyCred(int b) {
    return new Credential(false, fill(28, b));
  }

  private static Certificates certs(Cert... cs) {
    return new Certificates(0, 0, false, 0, 0, List.of(cs));
  }

  private static CertStateTracker tracker() {
    return new CertStateTracker(
        CertState.EMPTY, () -> new ProtocolParams(0, 0, 2_000_000, 500_000_000), 10);
  }

  @Test
  void foldsCertificatesAndRollsBackPrecisely() {
    Credential staker = keyCred(0x01);
    byte[] poolId = fill(28, 0xAB);
    String poolHex = HexFormat.of().formatHex(poolId);

    CertStateTracker t = tracker();

    // Block at slot 100: register the stake key + a pool.
    t.foldCerts(
        certs(
            new Cert.RegStaking(staker, OptionalLong.empty()),
            new Cert.PoolRegister(poolId, new byte[32], null)));
    t.commitCheckpoint(new LedgerPoint(100, fill(32, 0x11)));
    assertTrue(t.state().isStakeRegistered(staker), "stake key registered at slot 100");
    assertTrue(t.state().isPoolRegistered(poolHex), "pool registered at slot 100");

    // Block at slot 200: deregister the stake key.
    t.foldCerts(certs(new Cert.UnRegStaking(staker, OptionalLong.empty())));
    t.commitCheckpoint(new LedgerPoint(200, fill(32, 0x22)));
    assertFalse(t.state().isStakeRegistered(staker), "stake key deregistered at slot 200");

    // Reorg back to slot 100 — the deregistration is undone; the pool registration survives.
    t.rollbackTo(new LedgerPoint(100, fill(32, 0x11)));
    assertTrue(t.state().isStakeRegistered(staker), "rollback restores the stake key");
    assertTrue(t.state().isPoolRegistered(poolHex), "the pre-rollback pool registration survives");
  }

  @Test
  void rollbackBelowAllHistoryRestoresTheSeed() {
    CertStateTracker t = tracker();
    t.foldCerts(certs(new Cert.RegStaking(keyCred(0x07), OptionalLong.empty())));
    t.commitCheckpoint(new LedgerPoint(50, fill(32, 0x33)));
    t.rollbackTo(new LedgerPoint(10, fill(32, 0x44))); // below every checkpoint → seed (EMPTY)
    assertFalse(t.state().isStakeRegistered(keyCred(0x07)), "rollback below history restores seed");
  }
}
