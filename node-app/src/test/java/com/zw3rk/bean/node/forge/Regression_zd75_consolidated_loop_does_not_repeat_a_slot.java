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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.LatencyStats;
import com.zw3rk.bean.node.forge.ProducerService.PoolProducer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD75: the consolidated producer loop had no already-produced-slot guard. The non-spin boundary
 * wake floors its millisecond count, so it can land a sub-millisecond INSIDE the slot just
 * produced; the loop then re-ran the whole pass for that slot and double-counted its led-slot and
 * adoption bookkeeping. Run under the simulated clock with a wake that is early.
 */
final class Regression_zd75_consolidated_loop_does_not_repeat_a_slot {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final EpochSchedule EPOCHS = new EpochSchedule(50, 0, 0, 50);
  private static final Instant SYSTEM_START = Instant.parse("2026-01-01T00:00:00Z");
  private static final SlotClock SLOT_CLOCK = new SlotClock(SYSTEM_START, Duration.ofSeconds(1));
  private static final int POOLS = 3;

  @TempDir Path dir;

  private String savedLedSlotCsv;

  @BeforeEach
  void redirectLedSlotCsv() {
    savedLedSlotCsv = System.getProperty(ProducerService.LED_SLOT_CSV_PROPERTY);
    System.setProperty(
        ProducerService.LED_SLOT_CSV_PROPERTY, dir.resolve("led-slot.csv").toString());
  }

  @AfterEach
  void restoreLedSlotCsv() {
    if (savedLedSlotCsv == null) {
      System.clearProperty(ProducerService.LED_SLOT_CSV_PROPERTY);
    } else {
      System.setProperty(ProducerService.LED_SLOT_CSV_PROPERTY, savedLedSlotCsv);
    }
  }

  private static byte[] seedBytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static LeadershipScheduleProvider provider() {
    return provider(e -> {});
  }

  /** {@code onEta} runs on every eta lookup (i.e. every leadersAt call) and may throw. */
  private static LeadershipScheduleProvider provider(java.util.function.LongConsumer onEta) {
    Map<Long, byte[]> eta = new HashMap<>();
    eta.put(3L, seedBytes(7, 32));
    Map<Long, Ratio> sigma = new HashMap<>();
    sigma.put(3L, Ratio.of(1, 2));
    List<byte[]> keys = new ArrayList<>();
    List<LongFunction<Ratio>> sigmas = new ArrayList<>();
    for (int i = 0; i < POOLS; i++) {
      keys.add(Vrf.keypairFromSeed(seedBytes(40 + i, Vrf.SEED_SIZE)).secretKey());
      sigmas.add(sigma::get);
    }
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(
            EPOCHS,
            Ratio.of(1, 2),
            10,
            e -> {
              onEta.accept(e);
              return eta.get(e);
            },
            keys,
            sigmas);
    p.install(3, p.buildFor(3, 155).orElseThrow());
    return p;
  }

  private ForgeLoop realLoop(int n) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(seedBytes(n + 1, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = seedBytes(2, Ed25519.SECRET_KEY_SIZE);
    OperationalCert opcert = OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(kes), 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable" + n)), 2160);
    return new ForgeLoop(
        chainDb,
        Vrf.keypairFromSeed(seedBytes(3, Vrf.SEED_SIZE)),
        Ed25519.derivePublicKey(coldSecret),
        opcert,
        kes,
        SLOTS_PER_KES_PERIOD,
        10,
        0);
  }

  /** (-) with every sleep waking 0.6 ms early, each slot is still produced exactly once. */
  @Test
  void anEarlyBoundaryWakeDoesNotReRunTheSlot() throws Exception {
    LeadershipScheduleProvider schedule = provider();
    long first = 160;
    long until = 176;
    Instant start = SLOT_CLOCK.startOf(first).plusMillis(3);
    Instant end = SLOT_CLOCK.startOf(until);
    SimulatedLoopClock sim = new SimulatedLoopClock(start, (at, ms) -> -600_000L);
    Map<Long, AtomicInteger> produceCalls = new ConcurrentHashMap<>();

    List<PoolProducer> pools = new ArrayList<>();
    for (int i = 0; i < POOLS; i++) {
      BlockProducer.ForgeFn fn =
          (wallClock, nonce, sigma, f) -> {
            produceCalls
                .computeIfAbsent(SLOT_CLOCK.currentSlot(wallClock), s -> new AtomicInteger())
                .incrementAndGet();
            sim.advance(2);
            return Optional.empty();
          };
      BlockProducer producer =
          new BlockProducer(
              fn,
              wallClock -> SLOT_CLOCK.currentSlot(wallClock),
              EPOCHS,
              0L,
              Ratio.of(1, 2),
              null,
              0L,
              epoch -> Ratio.of(1, 2),
              epoch -> new byte[] {9});
      pools.add(
          new PoolProducer(producer, realLoop(i), "0" + i, new AtomicLong(), null, null));
    }

    Thread loop =
        ProducerService.runConsolidated(
            pools,
            "simnet",
            SLOT_CLOCK,
            () -> true,
            schedule,
            false,
            25L,
            new LatencyStats(),
            dir.resolve("forge-metrics.csv"),
            10,
            ConwayProtocolParams.MAX_BLOCK_BODY_SIZE,
            null,
            () -> sim.now().isBefore(end),
            null,
            sim);
    loop.join(60_000);
    if (loop.isAlive()) {
      loop.interrupt();
    }
    assertFalse(loop.isAlive(), "the simulated loop ran to its end");

    int ledSlots = 0;
    for (long slot = first + 1; slot < until - 1; slot++) {
      int elected = schedule.leadersAt(slot).orElseThrow().length;
      int calls = produceCalls.getOrDefault(slot, new AtomicInteger()).get();
      assertEquals(elected, calls, "slot " + slot + ": one pass per elected pool");
      ledSlots += elected > 0 ? 1 : 0;
    }
    assertTrue(ledSlots > 0, "the fixture schedule elects someone in the window");
  }

  /** A transient failure BEFORE the produce pass (leadersAt) must still let the slot be retried. */
  @Test
  void aPreProduceFailureIsRetriedInTheSameSlot() throws Exception {
    java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
    java.util.concurrent.atomic.AtomicReference<java.util.function.BooleanSupplier> throwNow =
        new java.util.concurrent.atomic.AtomicReference<>(() -> false);
    LeadershipScheduleProvider schedule =
        provider(
            e -> {
              if (armed.get() && throwNow.get().getAsBoolean()) {
                armed.set(false);
                throw new IllegalStateException("probe: one transient pre-produce failure");
              }
            });
    long first = 160;
    long until = 176;
    long leader = -1;
    for (long s = first + 1; s < until - 1; s++) {
      if (schedule.leadersAt(s).orElseThrow().length > 0) { leader = s; break; }
    }
    assertTrue(leader > 0, "fixture has a leader slot");
    final long L = leader;
    Instant start = SLOT_CLOCK.startOf(first).plusMillis(3);
    Instant end = SLOT_CLOCK.startOf(until);
    SimulatedLoopClock sim = new SimulatedLoopClock(start, (at, ms) -> 0L);
    throwNow.set(() -> SLOT_CLOCK.currentSlot(java.time.Clock.fixed(sim.now(), java.time.ZoneOffset.UTC)) == L);
    armed.set(true);
    Map<Long, AtomicInteger> produceCalls = new ConcurrentHashMap<>();
    List<PoolProducer> pools = new ArrayList<>();
    for (int i = 0; i < POOLS; i++) {
      BlockProducer.ForgeFn fn =
          (wallClock, nonce, sigma, f) -> {
            produceCalls
                .computeIfAbsent(SLOT_CLOCK.currentSlot(wallClock), s -> new AtomicInteger())
                .incrementAndGet();
            sim.advance(2);
            return Optional.empty();
          };
      BlockProducer producer =
          new BlockProducer(
              fn,
              wallClock -> SLOT_CLOCK.currentSlot(wallClock),
              EPOCHS,
              0L,
              Ratio.of(1, 2),
              null,
              0L,
              epoch -> Ratio.of(1, 2),
              epoch -> new byte[] {9});
      pools.add(new PoolProducer(producer, realLoop(i), "0" + i, new AtomicLong(), null, null));
    }
    Thread loop =
        ProducerService.runConsolidated(
            pools, "simnet", SLOT_CLOCK, () -> true, schedule, false, 25L, new LatencyStats(),
            dir.resolve("forge-metrics.csv"), 10, ConwayProtocolParams.MAX_BLOCK_BODY_SIZE, null,
            () -> sim.now().isBefore(end), null, sim);
    loop.join(60_000);
    if (loop.isAlive()) { loop.interrupt(); }
    assertFalse(armed.get(), "the probe failure fired");
    int elected = schedule.leadersAt(L).orElseThrow().length;
    assertEquals(elected, produceCalls.getOrDefault(L, new AtomicInteger()).get(),
        "leader slot " + L + " was retried after a pre-produce failure");
  }

  /** (+/-) the guard itself: a slot at or before the last handled one is already produced. */
  @Test
  void theGuardRecognisesAHandledSlot() {
    assertFalse(ProducerService.slotAlreadyProduced(-1, 160), "first slot");
    assertFalse(ProducerService.slotAlreadyProduced(160, 161), "next slot");
    assertTrue(ProducerService.slotAlreadyProduced(160, 160), "same slot");
    assertTrue(ProducerService.slotAlreadyProduced(161, 160), "clock went back");
  }
}
