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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
final class LeiosLedgerCertVerifierRollbackCacheTest {
  private static LeiosLedgerCertVerifier.EpochCommittee committee() {
    return new LeiosLedgerCertVerifier.EpochCommittee(
        LeiosCommittee.ofSeats(List.of(), 0, 0), List.of(), 3, 4);
  }

  private static boolean warm(LeiosLedgerCertVerifier verifier, long slot) {
    return verifier.verifyShadowIfWarm(new byte[0], new byte[32], slot).isPresent();
  }

  @Test
  void rollbackInvalidatesTargetAndLaterEpochsButPreservesEarlierEpochs() {
    AtomicInteger builds = new AtomicInteger();
    LeiosLedgerCertVerifier verifier = new LeiosLedgerCertVerifier(
        slot -> slot / 100,
        epoch -> {
          builds.incrementAndGet();
          return Optional.of(committee());
        });
    verifier.setJournal(null);
    verifier.warm(1);
    verifier.warm(2);
    verifier.warm(3);
    verifier.rollbackTo(250);
    assertTrue(warm(verifier, 150));
    assertFalse(warm(verifier, 250));
    assertFalse(warm(verifier, 350));
    verifier.warm(2);
    assertEquals(4, builds.get(), "the rollback epoch must be rebuilt");
    assertTrue(warm(verifier, 250));
    verifier.rollbackTo(-1);
    assertFalse(warm(verifier, 150));
    assertFalse(warm(verifier, 250));
  }

  @Test
  void inFlightBuildCannotRepopulateAfterRollback() throws Exception {
    CountDownLatch building = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger builds = new AtomicInteger();
    LeiosLedgerCertVerifier verifier = new LeiosLedgerCertVerifier(
        slot -> slot / 100,
        epoch -> {
          if (builds.incrementAndGet() == 1) {
            building.countDown();
            try {
              if (!release.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("build was not released");
              }
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new AssertionError(interrupted);
            }
          }
          return Optional.of(committee());
        });
    verifier.setJournal(null);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var build = executor.submit(() -> verifier.warm(2));
      try {
        assertTrue(building.await(5, TimeUnit.SECONDS));
        verifier.rollbackTo(250);
      } finally {
        release.countDown();
      }
      build.get(5, TimeUnit.SECONDS);
      assertFalse(warm(verifier, 250), "orphaned in-flight result must be discarded");
      verifier.warm(2);
      assertTrue(warm(verifier, 250));
      assertEquals(2, builds.get());
    }
  }
}
