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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * CON4-3: AB/BA lock-order inversion between {@code LeiosLedgerCertVerifier.committeeFor} (holding
 * the verifier monitor while calling the committee provider, which locks {@code
 * LedgerStateTracker}) and the tracker's epoch-boundary observer (holding the tracker monitor while
 * calling back into {@code warm} → {@code committeeFor}).
 *
 * <p>Rule: the cache read and the cache store run under the verifier monitor, but the committee
 * provider is invoked outside it — so no thread ever holds the verifier monitor while acquiring the
 * tracker monitor, and the {@code verifier → tracker} edge of the deadlock is gone.
 */
final class Regression_CON4_3_committee_provider_outside_monitor {

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) 0xF0;
    b[27] = (byte) n;
    return b;
  }

  private static final List<PoolStake> POOLS =
      List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300));

  private static LeiosLedgerCertVerifier.EpochCommittee committeeOf(List<PoolStake> pools) {
    LeiosParams params =
        new LeiosParams(
            1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, 0, LeiosParams.MIN_CERTIFICATION_GAP);
    return LeiosLedgerCertVerifier.fromLedger(
            () -> 0,
            e -> Optional.of(LeiosTestStake.keyed(pools)),
            e -> params,
            LeiosPrototype.NONE)
        .apply(0)
        .orElseThrow();
  }

  /**
   * The provider — which in production locks {@code LedgerStateTracker} — must not run while the
   * calling thread holds the verifier monitor. Before the fix the whole {@code committeeFor} was
   * {@code synchronized}, so this assertion failed; after the fix the provider runs outside the
   * monitor.
   */
  @Test
  void theCommitteeProviderRunsOutsideTheVerifierMonitor() {
    LeiosLedgerCertVerifier.EpochCommittee committee = committeeOf(POOLS);
    AtomicInteger builds = new AtomicInteger();
    AtomicReference<LeiosLedgerCertVerifier> holder = new AtomicReference<>();
    LeiosLedgerCertVerifier verifier =
        new LeiosLedgerCertVerifier(
            slot -> slot,
            epoch -> {
              assertFalse(
                  Thread.holdsLock(holder.get()),
                  "CON4-3: committee provider runs holding the verifier monitor");
              builds.incrementAndGet();
              return Optional.of(committee);
            });
    holder.set(verifier);

    verifier.warm(1L);

    assertEquals(1, builds.get(), "cache miss builds once");
    // Positive control: the second read is a cache hit and never reaches the provider.
    verifier.warm(1L);
    assertEquals(1, builds.get(), "cache hit does not rebuild");
  }

  /** A provider that cannot build now stays a miss: every call retries, nothing is cached. */
  @Test
  void anEmptyProviderResultIsNotCached() {
    AtomicInteger builds = new AtomicInteger();
    AtomicReference<LeiosLedgerCertVerifier> holder = new AtomicReference<>();
    LeiosLedgerCertVerifier verifier =
        new LeiosLedgerCertVerifier(
            slot -> slot,
            epoch -> {
              assertFalse(
                  Thread.holdsLock(holder.get()),
                  "CON4-3: committee provider runs holding the verifier monitor");
              builds.incrementAndGet();
              return Optional.empty();
            });
    holder.set(verifier);

    verifier.warm(3L);
    verifier.warm(3L);

    assertEquals(2, builds.get(), "empty results are retried, not cached");
  }
}
