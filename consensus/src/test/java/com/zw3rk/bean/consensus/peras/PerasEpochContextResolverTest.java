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
package com.zw3rk.bean.consensus.peras;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.HardForkBound;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * The two-epoch resolver: round ranges, curr-to-prev rollover, gap handling, unknown-epoch
 * misses that never throw, {@code HardForkBound.boundNextPerasRound} round arithmetic, the
 * {@code PoolDistribution} committee join, and the CON4-3 stress test (concurrent resolving
 * readers, refresh writers whose snapshot supplier re-enters the resolver, nested refresh).
 */
final class PerasEpochContextResolverTest {

  private static PerasEpochContextResolver.BoundedContext context(long epoch, long start, long end) {
    PerasCommittee committee =
        PerasCommittee.of(epoch, PerasP1TestSupport.epochNonce(), PerasP1TestSupport.entries(), 5);
    return new PerasEpochContextResolver.BoundedContext(
        epoch, new PerasRoundNo(start), new PerasRoundNo(end), committee);
  }

  @Test
  void resolvesCurrentThenPreviousAndMissesOutsideWindow() {
    PerasEpochContextResolver resolver =
        new PerasEpochContextResolver(context(10, 100, 200));
    assertTrue(resolver.resolve(150).isFound());
    assertEquals(10, resolver.resolve(150).resolvedContext().get().epoch());
    assertTrue(resolver.resolve(99) instanceof PerasEpochContextResolver.ResolveResult.Missing);
    assertTrue(resolver.resolve(200) instanceof PerasEpochContextResolver.ResolveResult.Missing,
        "the end bound is exclusive");

    assertTrue(resolver.advanceTo(context(11, 200, 300)));
    assertEquals(11, resolver.resolve(250).resolvedContext().get().epoch());
    assertEquals(10, resolver.resolve(150).resolvedContext().get().epoch(), "previous retained");
    assertTrue(resolver.resolve(50) instanceof PerasEpochContextResolver.ResolveResult.Missing);

    assertTrue(resolver.advanceTo(context(12, 300, 400)));
    assertTrue(resolver.resolve(150) instanceof PerasEpochContextResolver.ResolveResult.Missing,
        "epoch 10 falls out of the two-epoch window");
    assertEquals(11, resolver.resolve(250).resolvedContext().get().epoch());
    PerasRoundNo[] bounds = resolver.bounds();
    assertEquals(new PerasRoundNo(200), bounds[0]);
    assertEquals(new PerasRoundNo(400), bounds[1]);
  }

  @Test
  void gapAdvanceDropsPreviousAndStaleAdvanceIsRefused() {
    PerasEpochContextResolver resolver =
        new PerasEpochContextResolver(context(10, 100, 200));
    assertFalse(resolver.advanceTo(context(10, 100, 200)), "same epoch is not an advance");
    assertTrue(resolver.advanceTo(context(13, 300, 400)), "gap advance still moves curr");
    assertTrue(resolver.snapshot().prev().isEmpty(), "a gap cannot faithfully retain prev");
    assertTrue(resolver.resolve(150) instanceof PerasEpochContextResolver.ResolveResult.Missing);
    assertEquals(13, resolver.resolve(350).resolvedContext().get().epoch());
  }

  @Test
  void errorStateMissesEverythingAndAdvanceRecoversWithoutPrevious() {
    PerasEpochContextResolver resolver =
        new PerasEpochContextResolver(context(10, 100, 200));
    resolver.fail("boom");
    var missing = resolver.resolve(150);
    assertTrue(missing instanceof PerasEpochContextResolver.ResolveResult.Missing);
    assertTrue(((PerasEpochContextResolver.ResolveResult.Missing) missing).reason().contains("boom"));
    assertTrue(resolver.advanceTo(context(11, 200, 300)));
    assertTrue(resolver.snapshot().prev().isEmpty());
    assertEquals(11, resolver.resolve(250).resolvedContext().get().epoch());
  }

  @Test
  void emptyResolverMissesUntilFirstAdvance() {
    PerasEpochContextResolver resolver = new PerasEpochContextResolver();
    assertTrue(resolver.resolve(0) instanceof PerasEpochContextResolver.ResolveResult.Missing);
    assertEquals(new PerasRoundNo(0), resolver.bounds()[0]);
    assertEquals(new PerasRoundNo(0), resolver.bounds()[1]);
    assertTrue(resolver.refresh(() -> java.util.Optional.of(context(1, 0, 90))));
    assertTrue(resolver.resolve(89).isFound());
  }

  @Test
  void roundForSlotUsesBoundNextPerasRoundAndRoundLength() {
    HardForkBound bound = new HardForkBound(0, 1000, 5, 50);
    assertEquals(new PerasRoundNo(50), PerasEpochContextResolver.roundForSlot(1000, bound, 90));
    assertEquals(new PerasRoundNo(50), PerasEpochContextResolver.roundForSlot(1089, bound, 90));
    assertEquals(new PerasRoundNo(51), PerasEpochContextResolver.roundForSlot(1090, bound, 90));
    assertThrows(
        IllegalArgumentException.class,
        () -> PerasEpochContextResolver.roundForSlot(999, bound, 90));

    PerasEpochContextResolver.BoundedContext bounded =
        PerasEpochContextResolver.boundedContext(
            6,
            1000,
            1900,
            bound,
            90,
            PerasCommittee.of(
                6, PerasP1TestSupport.epochNonce(), PerasP1TestSupport.entries(), 5));
    assertEquals(new PerasRoundNo(50), bounded.startRoundNo());
    assertEquals(new PerasRoundNo(60), bounded.endRoundNo());
    assertTrue(bounded.contains(new PerasRoundNo(59)));
    assertFalse(bounded.contains(new PerasRoundNo(60)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PerasEpochContextResolver.BoundedContext(
                6, new PerasRoundNo(60), new PerasRoundNo(60), PerasP1TestSupport.committee()));
  }

  @Test
  void committeeFromPoolDistributionDropsKeylessPoolsAndSeedsByStake() {
    List<PoolDistribution.PoolStake> pools = new ArrayList<>();
    Map<String, byte[]> keys = new java.util.HashMap<>();
    for (int i = 0; i < 5; i++) {
      pools.add(
          new PoolDistribution.PoolStake(
              PerasP1TestSupport.poolId(i),
              new byte[32],
              1,
              1,
              PerasP1TestSupport.STAKES[i]));
      if (i != 1) {
        keys.put(
            java.util.HexFormat.of().formatHex(PerasP1TestSupport.poolId(i)),
            PerasP1TestSupport.publicKey(i));
      }
    }
    PoolDistribution distribution = new PoolDistribution(pools, 3800);
    PerasCommittee committee =
        PerasCommittee.fromPoolDistribution(
            3, Nonce.NEUTRAL, distribution, keys, 3, NonPersistentWeightMode.SPEC_MODEL);
    assertEquals(4, committee.size(), "the keyless pool takes no seat");
    assertTrue(committee.seatByPoolId(PerasP1TestSupport.poolId(1)).isEmpty());
    assertArrayEquals(
        PerasP1TestSupport.poolId(0), committee.seat(0).get().poolId(), "largest stake first");
    assertEquals(BigInteger.valueOf(3100), committee.totalStake());
  }

  /**
   * CON4-3 stress: readers resolve concurrently with writers advancing epochs through {@link
   * PerasEpochContextResolver#refresh}, whose supplier re-enters the resolver (snapshot + resolve)
   * the way a ledger-tracker read would. The resolver holds no lock, so the supplier can never
   * deadlock against it, and no resolution may throw or return a context not containing the
   * round. A nested refresh from inside a supplier must also complete.
   */
  @Test
  void concurrentResolveAndRefreshNeverDeadlocksOrThrows() throws Exception {
    PerasEpochContextResolver resolver =
        new PerasEpochContextResolver(context(0, 0, 100));
    int writerEpochs = 200;
    AtomicLong nextEpoch = new AtomicLong(1);
    AtomicBoolean nestedRefreshDone = new AtomicBoolean(false);
    ExecutorService pool = Executors.newFixedThreadPool(6);
    List<Future<?>> futures = new ArrayList<>();
    // Writers: refresh with a supplier that re-enters the resolver (the CON4-3 probe).
    for (int w = 0; w < 2; w++) {
      futures.add(
          pool.submit(
              () -> {
                for (int i = 0; i < writerEpochs / 2; i++) {
                  long epoch = nextEpoch.getAndIncrement();
                  resolver.refresh(
                      () -> {
                        // Simulate a ledger read that itself consults the resolver: if refresh
                        // held a (non-reentrant) resolver lock across the supplier, this wedges.
                        assertNotNull(resolver.snapshot());
                        assertNotNull(resolver.resolve(new PerasRoundNo(epoch * 100L)));
                        if (nestedRefreshDone.compareAndSet(false, true)) {
                          boolean nested =
                              resolver.refresh(java.util.Optional::empty);
                          assertFalse(nested);
                        }
                        return java.util.Optional.of(
                            context(epoch, epoch * 100, epoch * 100 + 100));
                      });
                }
                return null;
              }));
    }
    // Readers hammer resolve with in-window, out-of-window and far-future rounds.
    for (int r = 0; r < 4; r++) {
      futures.add(
          pool.submit(
              () -> {
                Random rng = new Random(Thread.currentThread().getId());
                for (int i = 0; i < 4000; i++) {
                  long round = rng.nextInt((writerEpochs + 5) * 100);
                  var result = resolver.resolve(round);
                  assertNotNull(result);
                  if (result instanceof PerasEpochContextResolver.ResolveResult.Found found) {
                    assertTrue(found.context().contains(new PerasRoundNo(round)));
                  }
                }
                return null;
              }));
    }
    pool.shutdown();
    assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS), "CON4-3 stress deadlocked");
    for (Future<?> future : futures) {
      future.get(5, TimeUnit.SECONDS); // propagate any assertion failure
    }
    assertTrue(nestedRefreshDone.get(), "nested refresh probes ran");
    assertEquals(
        writerEpochs,
        resolver.snapshot().curr().get().epoch(),
        "the highest supplied epoch wins the window");
  }
}
