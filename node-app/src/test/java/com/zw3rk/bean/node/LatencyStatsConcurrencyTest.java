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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class LatencyStatsConcurrencyTest {
  @Test
  @Timeout(20)
  void registrationCanRaceBothReportersWithoutLosingLifetimeSamples() throws Exception {
    LatencyStats stats = new LatencyStats();
    CountDownLatch start = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(6);
    try {
      var tasks = new ArrayList<Future<?>>();
      for (int writer = 0; writer < 4; writer++) {
        tasks.add(
            executor.submit(
                () -> {
                  start.await();
                  for (int i = 0; i < 500; i++) {
                    stats.record("forge." + i, 10, i);
                  }
                  return null;
                }));
      }
      tasks.add(
          executor.submit(
              () -> {
                start.await();
                for (int i = 0; i < 500; i++) {
                  stats.drainAndFormat();
                }
                return null;
              }));
      tasks.add(
          executor.submit(
              () -> {
                start.await();
                for (int i = 0; i < 500; i++) {
                  stats.formatLifetime("forge.");
                }
                return null;
              }));
      start.countDown();
      for (Future<?> task : tasks) {
        task.get(15, TimeUnit.SECONDS);
      }
      String lifetime = stats.formatLifetime("forge.");
      assertEquals(500, lifetime.split("  ").length);
      for (int i = 0; i < 500; i++) {
        assertTrue(lifetime.contains("forge." + i + " n=4 min=10 avg=10 max=10ms"));
      }
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void accumulatorIsPublishedBeforeItsName() throws Exception {
    LatencyStats stats = new LatencyStats();
    var metricsField = LatencyStats.class.getDeclaredField("metrics");
    metricsField.setAccessible(true);
    Map<?, ?> metrics = (Map<?, ?>) metricsField.get(stats);
    var orderField = LatencyStats.class.getDeclaredField("order");
    orderField.setAccessible(true);
    orderField.set(
        stats,
        new CopyOnWriteArrayList<String>() {
          @Override
          public boolean addIfAbsent(String name) {
            assertTrue(metrics.containsKey(name), "reporters must see the accumulator first");
            return super.addIfAbsent(name);
          }
        });
    stats.record("forge.new", 10, 1);
    assertTrue(stats.formatLifetime("forge.").contains("forge.new n=1"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void reportersTolerateANameWithoutAnAccumulator() throws Exception {
    LatencyStats stats = new LatencyStats();
    var field = LatencyStats.class.getDeclaredField("order");
    field.setAccessible(true);
    ((CopyOnWriteArrayList<String>) field.get(stats)).add("forge.missing");
    assertEquals("", stats.drainAndFormat());
    assertEquals("", stats.formatLifetime("forge."));
    stats.record("forge.present", 7, 1);
    assertTrue(stats.drainAndFormat().contains("forge.present n=1"));
    assertTrue(stats.formatLifetime("forge.").contains("forge.present n=1"));
  }
}
