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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(10)
final class EbFoldingRollbackCertCacheFenceTest {
  private static final LedgerPoint ANCESTOR = new LedgerPoint(250, new byte[32]);

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void warmerCannotReadOrBuildUntilDelegateRollbackCompletes(boolean rederive) throws Exception {
    AtomicInteger builds = new AtomicInteger();
    LeiosLedgerCertVerifier verifier = verifier(builds);
    verifier.warm(1);
    verifier.warm(2);
    LeiosSeatEvidenceBook evidence = new LeiosSeatEvidenceBook();
    evidence.record(2, new byte[32], 275, new byte[32], List.of());
    verifier.setSeatEvidenceBook(evidence);
    CountDownLatch rollingBack = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    EbFoldingBlockSink sink =
        sink(
            verifier,
            () -> {
              rollingBack.countDown();
              await(release);
            });
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var rollback = executor.submit(() -> rollback(sink, rederive));
      try {
        assertTrue(rollingBack.await(5, TimeUnit.SECONDS));
        verifier.warm(2);
        verifier.warm(3);
        assertEquals(2, builds.get(), "the old ledger must not be consulted inside rollback");
        assertFalse(warm(verifier, 150), "even retained committees are fenced during rollback");
        assertFalse(warm(verifier, 250));
        assertFalse(warm(verifier, 350));
      } finally {
        release.countDown();
      }
      rollback.get(5, TimeUnit.SECONDS);
    }
    assertTrue(warm(verifier, 150), "earlier epochs survive once the fence opens");
    assertFalse(warm(verifier, 250), "the rollback epoch must be rebuilt from the new ledger");
    verifier.warm(2);
    assertEquals(3, builds.get());
    assertTrue(warm(verifier, 250));
    assertEquals(rederive ? 1 : 0, evidence.size(), "re-derive must retain canonical evidence");
  }

  @Test
  void buildStartedBeforeRollbackCannotPublishAfterDelegateReturns() throws Exception {
    CountDownLatch building = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger builds = new AtomicInteger();
    LeiosLedgerCertVerifier verifier =
        new LeiosLedgerCertVerifier(
            slot -> slot / 100,
            epoch -> {
              if (builds.incrementAndGet() == 1) {
                building.countDown();
                await(release);
              }
              return Optional.of(committee());
            });
    verifier.setJournal(null);
    EbFoldingBlockSink sink = sink(verifier, () -> {});
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var build = executor.submit(() -> verifier.warm(2));
      try {
        assertTrue(building.await(5, TimeUnit.SECONDS));
        sink.rollbackTo(ANCESTOR);
      } finally {
        release.countDown();
      }
      build.get(5, TimeUnit.SECONDS);
    }
    assertFalse(warm(verifier, 250), "the orphaned in-flight committee must be discarded");
    verifier.warm(2);
    assertTrue(warm(verifier, 250));
    assertEquals(2, builds.get());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void delegateFailurePreservesExceptionAndReleasesFence(boolean rederive) {
    AtomicInteger builds = new AtomicInteger();
    LeiosLedgerCertVerifier verifier = verifier(builds);
    verifier.warm(2);
    IllegalStateException failure = new IllegalStateException("ledger rollback failed");
    EbFoldingBlockSink sink =
        sink(
            verifier,
            () -> {
              verifier.warm(2);
              assertEquals(1, builds.get());
              throw failure;
            });
    assertSame(failure, assertThrows(IllegalStateException.class, () -> rollback(sink, rederive)));
    assertFalse(warm(verifier, 250));
    verifier.warm(2);
    assertTrue(warm(verifier, 250), "the fence must not remain stuck after a failed rollback");
    assertEquals(2, builds.get());
  }

  private static LeiosLedgerCertVerifier verifier(AtomicInteger builds) {
    LeiosLedgerCertVerifier verifier =
        new LeiosLedgerCertVerifier(
            slot -> slot / 100,
            epoch -> {
              builds.incrementAndGet();
              return Optional.of(committee());
            });
    verifier.setJournal(null);
    return verifier;
  }

  private static LeiosLedgerCertVerifier.EpochCommittee committee() {
    return new LeiosLedgerCertVerifier.EpochCommittee(
        LeiosCommittee.ofSeats(List.of(), 0, 0), List.of(), 3, 4);
  }

  private static boolean warm(LeiosLedgerCertVerifier verifier, long slot) {
    return verifier.verifyShadowIfWarm(new byte[0], new byte[32], slot).isPresent();
  }

  private static void rollback(EbFoldingBlockSink sink, boolean rederive) {
    if (rederive) {
      sink.rollbackForRederive(ANCESTOR);
    } else {
      sink.rollbackTo(ANCESTOR);
    }
  }

  private static EbFoldingBlockSink sink(LeiosLedgerCertVerifier verifier, Runnable rollback) {
    BlockSink delegate =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

          @Override
          public void rollbackTo(LedgerPoint point) {
            assertEquals(ANCESTOR, point);
            rollback.run();
          }

          @Override
          public Optional<LedgerPoint> appliedPoint() {
            return Optional.of(ANCESTOR);
          }
        };
    return new EbFoldingBlockSink(delegate, EbFoldingBlockSink.ClosureResolver.NONE, verifier);
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS), "test operation was not released");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }
}
