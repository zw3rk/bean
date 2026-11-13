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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.node.forge.ProducerService.PoolForge;
import com.zw3rk.bean.node.forge.ProducerService.PoolProducer;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E24: the per-slot chain gate runs before the leadership check, so when it vetoes, no pool is known
 * to have led. It must not write a led-slot row per pool (20 {@code chain_veto} rows with an empty
 * {@code eligible_led} on a slot none of them led). A pool that does lead the vetoed slot still gets
 * its row.
 */
final class Regression_e24_chain_veto_writes_rows_only_for_led_slots {

  private static final int POOLS = 20;
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

  private static List<PoolProducer> pools() {
    List<PoolProducer> out = new ArrayList<>();
    for (int i = 0; i < POOLS; i++) {
      out.add(new PoolProducer(null, null, String.format("%016x%04d", i, i), null, null));
    }
    return out;
  }

  /** How many led-slot rows the drain would be handed for these outcomes. */
  private static int rows(List<PoolForge> outcomes, Path csv) {
    List<Runnable> tasks = new ArrayList<>();
    ForgeTelemetrySink sink = tasks::add;
    for (PoolForge pf : outcomes) {
      ProducerService.submitLedSlotRow(sink, csv, "preview", 907213L, pf, "2026-11-12T12:00:13Z");
    }
    return tasks.size();
  }

  @Test
  void aChainVetoOnASlotNoPoolLedWritesNoRows(@TempDir Path dir) {
    List<PoolForge> vetoed = ProducerService.produceAll(pools(), CLOCK, () -> false);

    assertEquals(POOLS, vetoed.size());
    assertTrue(vetoed.stream().allMatch(o -> o.reason() == BlockProducer.OutcomeReason.CHAIN_VETO));
    assertEquals(0, rows(vetoed, dir.resolve("led.csv")), "no pool is known to have led");
  }

  @Test
  void theLocalSlotVariantWritesNoRowsEither(@TempDir Path dir) {
    List<PoolForge> vetoed =
        ProducerService.produceAllForLocalSlot(pools(), CLOCK, () -> false);

    assertEquals(0, rows(vetoed, dir.resolve("led.csv")));
  }

  @Test
  void aScheduledVetoWritesOneRowPerLeadingPoolOnly(@TempDir Path dir) {
    List<PoolForge> vetoed =
        ProducerService.produceScheduled(pools(), new int[] {3, 7}, CLOCK, () -> false);

    assertEquals(2, rows(vetoed, dir.resolve("led.csv")), "one row per pool that led the slot");
    assertTrue(
        vetoed.stream()
            .filter(o -> o.reason() == BlockProducer.OutcomeReason.FORGE_VETO)
            .allMatch(o -> Boolean.TRUE.equals(o.eligibleLed())));
  }

  @Test
  void aScheduledVetoOnAnUnledSlotWritesNothing(@TempDir Path dir) {
    List<PoolForge> vetoed =
        ProducerService.produceScheduled(pools(), new int[] {}, CLOCK, () -> false);

    assertEquals(0, rows(vetoed, dir.resolve("led.csv")));
    assertTrue(
        vetoed.stream().allMatch(o -> o.reason() == BlockProducer.OutcomeReason.NOT_LED));
  }

  @Test
  void aPoolThatDoesNotLeadAndHasNoSignalStillWritesNothing(@TempDir Path dir) {
    PoolProducer pp = new PoolProducer(null, null, "abcdef0123456789xx", null, null);
    PoolForge notLed =
        new PoolForge(pp, Optional.empty(), 0L, BlockProducer.OutcomeReason.NOT_LED, false);
    assertEquals(0, rows(List.of(notLed), dir.resolve("led.csv")));
  }
}
