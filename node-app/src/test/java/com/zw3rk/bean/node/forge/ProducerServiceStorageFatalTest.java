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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.storage.StorageException;
import com.zw3rk.bean.storage.StorageFailures;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

final class ProducerServiceStorageFatalTest {
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2022-10-25T00:00:00Z"), ZoneOffset.UTC);
  private static final ForgeLoop.Forged FORGED =
      new ForgeLoop.Forged(
          0, 0, new byte[] {1}, new byte[] {2}, new byte[] {3}, new byte[] {4}, null);

  @Test
  void productionStorageFailureHaltsAndPropagates() {
    withFatalRecorder(
        halts -> {
          var failure = new StorageException("append failed");
          var pool = pool(failure, null);
          assertSame(
              failure,
              assertThrows(
                  StorageException.class,
                  () -> ProducerService.produceAllForLocalSlot(List.of(pool), CLOCK, null)));
          assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
        });
  }

  @Test
  void ordinaryProductionFailureRemainsAnExceptionOutcome() {
    withFatalRecorder(
        halts -> {
          var pool = pool(new IllegalStateException("transient forge failure"), null);
          var outcomes = ProducerService.produceAllForLocalSlot(List.of(pool), CLOCK, null);
          assertEquals(BlockProducer.OutcomeReason.EXCEPTION, outcomes.getFirst().reason());
          assertEquals(List.of(), halts);
        });
  }

  @Test
  void localAdoptionStorageFailureHaltsAndStopsThePass() {
    assertAdoptionFatal(new StorageException("ledger write failed"));
  }

  @Test
  void localAdoptionNonStorageFailureAlsoHaltsAndStopsThePass() {
    assertAdoptionFatal(new IllegalStateException("derived ledger rejected appended block"));
  }

  private static void assertAdoptionFatal(RuntimeException failure) {
    withFatalRecorder(
        halts -> {
          var pool =
              pool(
                  null,
                  forged -> {
                    throw failure;
                  });
          var outcomes = ProducerService.produceAllForLocalSlot(List.of(pool), CLOCK, null);
          var emitted = new AtomicInteger();
          var thrown =
              assertThrows(
                  RuntimeException.class,
                  () ->
                      ProducerService.emitOutcomesIsolated(
                          0, outcomes, outcome -> emitted.incrementAndGet()));
          assertSame(failure, thrown.getCause());
          assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
          assertEquals(0, emitted.get());
        });
  }

  @Test
  void telemetryFailureCannotSkipLocalAdoption() {
    withFatalRecorder(
        halts -> {
          var adopted = new AtomicInteger();
          var pool = pool(null, forged -> adopted.incrementAndGet());
          var outcomes = ProducerService.produceAllForLocalSlot(List.of(pool), CLOCK, null);
          ProducerService.emitOutcomesIsolated(
              0,
              outcomes,
              outcome -> {
                throw new IllegalStateException("telemetry failed");
              });
          assertEquals(1, adopted.get());
          assertEquals(List.of(), halts);
        });
  }

  @Test
  void bookkeepingStorageFailureHaltsAndPropagates() {
    withFatalRecorder(
        halts -> {
          var failure = new StorageException("bookkeeping store failed");
          var outcomes =
              ProducerService.produceAllForLocalSlot(List.of(pool(null, null)), CLOCK, null);
          assertSame(
              failure,
              assertThrows(
                  StorageException.class,
                  () ->
                      ProducerService.emitOutcomesIsolated(
                          0,
                          outcomes,
                          outcome -> {
                            throw failure;
                          })));
          assertEquals(List.of(NodeFatal.EXIT_CODE), halts);
        });
  }

  private static ProducerService.PoolProducer pool(
      RuntimeException productionFailure, Consumer<ForgeLoop.Forged> onForged) {
    BlockProducer producer =
        new BlockProducer(
            (clock, nonce, sigma, f) -> {
              if (productionFailure != null) {
                throw productionFailure;
              }
              return Optional.of(FORGED);
            },
            clock -> 0L,
            EpochSchedule.forNetwork("preview"),
            0L,
            Ratio.of(1, 1),
            null,
            0L,
            epoch -> Ratio.of(1, 1),
            epoch -> new byte[] {9});
    return new ProducerService.PoolProducer(producer, null, "test-pool", new AtomicLong(), onForged);
  }

  private static void withFatalRecorder(Consumer<List<Integer>> test) {
    List<Integer> halts = new ArrayList<>();
    var previousHalter = NodeFatal.arm(halts::add);
    var previousClassifier = NodeFatal.classifyNodeWide(StorageFailures::isStorageFailure);
    try {
      test.accept(halts);
    } finally {
      NodeFatal.classifyNodeWide(previousClassifier);
      NodeFatal.arm(previousHalter);
    }
  }
}
