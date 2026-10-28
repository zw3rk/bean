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
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Whole iterations of the REAL consolidated producer loop ({@link ProducerService#runConsolidated})
 * under a simulated clock ({@link SimulatedLoopClock}): a deterministic leader schedule, a body
 * pre-build lead of 400 ms (run same-thread; its compute takes no simulated time, so a 250 ms build
 * is checked only arithmetically against the trigger instant), and the assertion that the leader
 * slot is forged at its boundary, never a slot (or a pre-build sleep) late. This is the regression
 * net for the stale-now blocker: the boundary wait measured from the iteration-start instant after
 * the pre-build sleep.
 */
final class ProducerLoopSimulatedClockTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final EpochSchedule EPOCHS = new EpochSchedule(50, 0, 0, 50);
  private static final Instant SYSTEM_START = Instant.parse("2026-01-01T00:00:00Z");
  private static final SlotClock SLOT_CLOCK = new SlotClock(SYSTEM_START, Duration.ofSeconds(1));
  private static final String NETWORK = "simnet";
  private static final long PREBUILD_MS = 400L;
  private static final long PREBUILD_TAKES_MS = 250L;
  private static final long SPIN_PRE_BOUNDARY_MS = 25L;

  /** Jitter of the loop's first wake, past the boundary of its start slot. */
  private static final long START_OFFSET_MS = 3L;

  private static final int POOLS = 3;
  private static final SimulatedLoopClock.Overshoot NONE = (start, ms) -> 0L;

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

  // ---- fixture -----------------------------------------------------------------------------

  private static byte[] seedBytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static List<byte[]> vrfKeys() {
    List<byte[]> keys = new ArrayList<>();
    for (int i = 0; i < POOLS; i++) {
      keys.add(Vrf.keypairFromSeed(seedBytes(40 + i, Vrf.SEED_SIZE)).secretKey());
    }
    return keys;
  }

  /** A schedule over epoch 3 (slots 150..199) electing the {@link #POOLS} pools sparsely. */
  private static LeadershipScheduleProvider provider() {
    Map<Long, byte[]> eta = new HashMap<>();
    eta.put(3L, seedBytes(7, 32));
    Map<Long, Ratio> sigma = new HashMap<>();
    sigma.put(3L, Ratio.of(1, 2));
    List<LongFunction<Ratio>> sigmas = new ArrayList<>();
    for (int i = 0; i < POOLS; i++) {
      sigmas.add(sigma::get);
    }
    LeadershipScheduleProvider p =
        new LeadershipScheduleProvider(EPOCHS, Ratio.of(1, 2), 10, eta::get, vrfKeys(), sigmas);
    p.install(3, p.buildFor(3, 155).orElseThrow());
    return p;
  }

  private static boolean leads(LeadershipScheduleProvider p, long slot) {
    return p.leadersAt(slot).orElseThrow().length > 0;
  }

  /** A real ForgeLoop (the loop warms and inspects its KES key every iteration). */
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

  /** What a run observed, all in simulated time. */
  private record Run(
      Map<Long, Instant> forgeCalls, Map<Long, Instant> prebuildStarts, boolean leapRecorded) {
    Instant forge(long slot) {
      return present(forgeCalls.get(slot), "slot " + slot + " was forged");
    }
  }

  /** Run the loop from {@code startSlot}+3 ms until {@code untilSlot}'s boundary. */
  private Run run(
      boolean spin,
      long startSlot,
      long untilSlot,
      LongUnaryOperator passMs,
      SimulatedLoopClock.Overshoot overshoot)
      throws Exception {
    return run(spin, startSlot, untilSlot, passMs, overshoot, null);
  }

  /**
   * As above; a non-null {@code rearm} replaces the pre-builds' key/compute with its fake world.
   */
  private Run run(
      boolean spin,
      long startSlot,
      long untilSlot,
      LongUnaryOperator passMs,
      SimulatedLoopClock.Overshoot overshoot,
      RearmWorld rearm)
      throws Exception {
    LeadershipScheduleProvider schedule = provider();
    Instant start = SLOT_CLOCK.startOf(startSlot).plusMillis(START_OFFSET_MS);
    Instant end = SLOT_CLOCK.startOf(untilSlot);
    SimulatedLoopClock sim = new SimulatedLoopClock(start, overshoot);
    Map<Long, Instant> forgeCalls = new ConcurrentHashMap<>();
    Map<Long, Instant> prebuildStarts = new ConcurrentHashMap<>();

    List<PoolProducer> pools = new ArrayList<>();
    for (int i = 0; i < POOLS; i++) {
      // The "forge call": records its simulated instant, then spends the produce-pass duration.
      BlockProducer.ForgeFn fn =
          (wallClock, nonce, sigma, f) -> {
            long slot = SLOT_CLOCK.currentSlot(wallClock);
            forgeCalls.putIfAbsent(slot, wallClock.instant());
            sim.advance(passMs.applyAsLong(slot));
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
      // The pre-build runs on the loop thread (same-thread executor) and takes no simulated time;
      // its start is the instant of its first key read. PREBUILD_TAKES_MS is checked
      // arithmetically.
      ForgeBodyPrebuild prebuild =
          rearm != null
              ? rearm.newPrebuild(PREBUILD_MS)
              : new ForgeBodyPrebuild(
                  PREBUILD_MS,
                  slot -> {
                    prebuildStarts.putIfAbsent(slot, sim.now());
                    return null;
                  },
                  slot -> null,
                  null,
                  Runnable::run); // same thread: reads the clock at exactly the trigger instant
      pools.add(new PoolProducer(producer, realLoop(i), "0" + i, new AtomicLong(), null, prebuild));
    }

    Path forgeCsv = dir.resolve("forge-metrics.csv");
    Thread loop =
        ProducerService.runConsolidated(
            pools,
            NETWORK,
            SLOT_CLOCK,
            () -> true,
            schedule,
            spin,
            SPIN_PRE_BOUNDARY_MS,
            new LatencyStats(),
            forgeCsv,
            10,
            ConwayProtocolParams.MAX_BLOCK_BODY_SIZE,
            null,
            () -> sim.now().isBefore(end),
            null,
            sim);
    loop.join(60_000);
    if (loop.isAlive()) {
      loop.interrupt(); // a hung loop must not keep spinning for the rest of the JVM
    }
    assertFalse(loop.isAlive(), "the simulated loop ran to its end");

    Path health = ProducerService.loopHealthPath(forgeCsv, NETWORK);
    boolean leap = Files.exists(health) && Files.readAllLines(health).size() > 1;
    return new Run(forgeCalls, prebuildStarts, leap);
  }

  // ---- leader patterns (found in the fixed, deterministic schedule) ---------------------------

  private static long find(LongPredicate want) {
    for (long s = 160; s <= 190; s++) {
      if (want.test(s)) {
        return s;
      }
    }
    throw new AssertionError("no slot with the wanted leader pattern in the fixed schedule");
  }

  /** A leader slot whose predecessor is quiet. */
  private static long lone() {
    LeadershipScheduleProvider p = provider();
    return find(s -> leads(p, s) && !leads(p, s - 1));
  }

  /** Two consecutive leader slots {@code p}, {@code p+1}, the slot before them quiet. */
  private static long pair() {
    LeadershipScheduleProvider p = provider();
    return find(s -> leads(p, s) && leads(p, s + 1) && !leads(p, s - 1));
  }

  // ---- assertions --------------------------------------------------------------------------

  private static Instant present(Instant i, String what) {
    assertNotNull(i, what);
    return i;
  }

  private static long msBetween(Instant a, Instant b) {
    return Duration.between(a, b).toMillis();
  }

  private static void assertPrebuildAt(Run r, long slot, long toleranceMs) {
    Instant started = present(r.prebuildStarts().get(slot), "pre-build for slot " + slot);
    long lateMs = msBetween(SLOT_CLOCK.startOf(slot).minusMillis(PREBUILD_MS), started);
    // The sleep length is truncated to whole ms (sub-ms spin residue), so up to 1 ms early.
    assertTrue(
        lateMs >= -1 && lateMs <= toleranceMs,
        "pre-build for " + slot + " starts at boundary-400ms (+" + lateMs + "ms)");
    assertFalse(
        started.plusMillis(PREBUILD_TAKES_MS).isAfter(SLOT_CLOCK.startOf(slot)),
        "the 250 ms pre-build is done before the boundary");
  }

  private static void assertForgedAtBoundary(Run r, long slot, long maxLateMs) {
    Duration late = Duration.between(SLOT_CLOCK.startOf(slot), r.forge(slot));
    assertFalse(late.isNegative(), "never forged before the boundary: " + late);
    assertTrue(
        late.toNanos() < maxLateMs * 1_000_000L,
        "forged at the boundary, not a slot late: +" + late.toNanos() / 1000 + "us");
  }

  // ---- (a) a leader slot with a pre-build --------------------------------------------------

  private void lonelyLeaderIsForgedOnTime(boolean spin) throws Exception {
    long s = lone();
    Run r = run(spin, s - 2, s + 1, slot -> 5, NONE);
    assertPrebuildAt(r, s, 5);
    assertForgedAtBoundary(r, s, 20);
    assertFalse(r.leapRecorded(), "no slot leap");
  }

  @Test
  void aLeaderSlotIsForgedAtItsBoundaryInSpinMode() throws Exception {
    lonelyLeaderIsForgedOnTime(true);
  }

  @Test
  void aLeaderSlotIsForgedAtItsBoundaryInNonSpinMode() throws Exception {
    lonelyLeaderIsForgedOnTime(false);
  }

  // ---- (b) a long produce pass before a leader slot ------------------------------------------

  private void longPassBeforeLeader(boolean spin, long passMs, boolean prebuildExpected)
      throws Exception {
    long p = pair(); // p-1 is quiet; p and p+1 lead. The long pass is p's; the target is p+1.
    Run r = run(spin, p - 2, p + 2, slot -> slot == p ? passMs : 5, NONE);
    if (prebuildExpected) {
      // The pass ended at boundary(p)+600 = boundary(p+1)-400: no sleep left, starts at once.
      assertPrebuildAt(r, p + 1, 5);
    } else {
      assertFalse(
          r.prebuildStarts().containsKey(p + 1),
          "less than prebuildMs/2 left after the pass: the pre-build is skipped");
    }
    assertForgedAtBoundary(r, p, 20);
    assertForgedAtBoundary(r, p + 1, 20);
    assertFalse(r.leapRecorded(), "no slot leap");
  }

  @Test
  void aLongPassLeavingExactlyThePrebuildLeadStartsItAtOnceSpin() throws Exception {
    longPassBeforeLeader(true, 600, true);
  }

  @Test
  void aLongPassLeavingExactlyThePrebuildLeadStartsItAtOnceNonSpin() throws Exception {
    longPassBeforeLeader(false, 600, true);
  }

  @Test
  void aLongPassSkipsThePrebuildButStillForgesOnTimeSpin() throws Exception {
    longPassBeforeLeader(true, 850, false);
  }

  @Test
  void aLongPassSkipsThePrebuildButStillForgesOnTimeNonSpin() throws Exception {
    longPassBeforeLeader(false, 850, false);
  }

  // ---- (c) consecutive leader slots ----------------------------------------------------------

  private void consecutiveLeaders(boolean spin) throws Exception {
    long s = pair();
    Run r = run(spin, s - 2, s + 2, slot -> 20, NONE);
    assertPrebuildAt(r, s, 5);
    assertPrebuildAt(r, s + 1, 25);
    assertForgedAtBoundary(r, s, 20);
    assertForgedAtBoundary(r, s + 1, 20);
    assertFalse(r.leapRecorded(), "no slot leap");
  }

  @Test
  void twoConsecutiveLeadersAreBothForgedOnTheirBoundariesSpin() throws Exception {
    consecutiveLeaders(true);
  }

  @Test
  void twoConsecutiveLeadersAreBothForgedOnTheirBoundariesNonSpin() throws Exception {
    consecutiveLeaders(false);
  }

  // ---- (d) OS oversleep ----------------------------------------------------------------------

  /**
   * Oversleep {@code overMs} on the sleep that (without it) would end exactly at {@code target}.
   */
  private static SimulatedLoopClock.Overshoot oversleepEndingAt(Instant target, long overMs) {
    // Spin steps leave sub-millisecond residue, so match within 1 ms.
    return (start, ms) ->
        Math.abs(Duration.between(target, start.plusMillis(ms)).toNanos()) <= 1_000_000L
            ? overMs * 1_000_000L
            : 0L;
  }

  @Test
  void anOversleepOnThePrebuildSleepStillForgesAtTheBoundaryInSpinMode() throws Exception {
    long s = lone();
    Instant prebuildWake = SLOT_CLOCK.startOf(s).minusMillis(PREBUILD_MS);
    Run r = run(true, s - 2, s + 1, slot -> 5, oversleepEndingAt(prebuildWake, 30));
    assertPrebuildAt(r, s, 30);
    assertForgedAtBoundary(r, s, 20);
    assertFalse(r.leapRecorded(), "no slot leap");
  }

  @Test
  void anOversleepOnThePrebuildSleepStillForgesAtTheBoundaryInNonSpinMode() throws Exception {
    long s = lone();
    Instant prebuildWake = SLOT_CLOCK.startOf(s).minusMillis(PREBUILD_MS);
    Run r = run(false, s - 2, s + 1, slot -> 5, oversleepEndingAt(prebuildWake, 30));
    assertPrebuildAt(r, s, 30);
    // The boundary wait is measured from a fresh read, so the late pre-build wake costs nothing;
    // the bound is the oversleep itself.
    assertForgedAtBoundary(r, s, 30);
    assertFalse(r.leapRecorded(), "no slot leap");
  }

  @Test
  void aSmallOversleepOnTheSpinSleepIsAbsorbedByTheSpin() throws Exception {
    long s = lone();
    // The spin-mode pre-boundary sleep ends at boundary-25ms; 10 ms late is inside the spin window.
    Instant spinWake = SLOT_CLOCK.startOf(s).minusMillis(SPIN_PRE_BOUNDARY_MS);
    Run r = run(true, s - 2, s + 1, slot -> 5, oversleepEndingAt(spinWake, 10));
    assertForgedAtBoundary(r, s, 1);
    assertFalse(r.leapRecorded(), "no slot leap");
  }

  @Test
  void anOversleepOnTheBoundarySleepCostsExactlyItInNonSpinMode() throws Exception {
    long s = lone();
    Instant boundary = SLOT_CLOCK.startOf(s);
    Run r = run(false, s - 2, s + 1, slot -> 5, oversleepEndingAt(boundary, 10));
    assertForgedAtBoundary(r, s, 11);
    assertFalse(r.leapRecorded(), "no slot leap");
  }

  // ---- (e) the leap detector is wired ----------------------------------------------------------

  @Test
  void aWholeSlotOversleepIsRecordedAsALeap() throws Exception {
    long s = lone();
    Instant prebuildWake = SLOT_CLOCK.startOf(s).minusMillis(PREBUILD_MS);
    Run r = run(false, s - 2, s + 3, slot -> 5, oversleepEndingAt(prebuildWake, 1_500));
    assertTrue(r.leapRecorded(), "the leap detector fires when the loop really skips a slot");
  }

  // ---- (f) item 4a: the re-arm inside the real loop ---------------------------------------------

  /** A fake chain/mempool shared by the pools' pre-builds; counts builds per slot. */
  private static final class RearmWorld implements ForgeBodyPrebuild.RearmSignal {
    final java.util.concurrent.atomic.AtomicReference<String> tip =
        new java.util.concurrent.atomic.AtomicReference<>("A");
    final AtomicLong version = new AtomicLong();
    final Map<Long, java.util.concurrent.atomic.AtomicInteger> builds = new ConcurrentHashMap<>();
    final List<ForgeBodyPrebuild> prebuilds = new ArrayList<>();

    ForgeBodyPrebuild newPrebuild(long ms) {
      ForgeBodyPrebuild pb =
          new ForgeBodyPrebuild(
              ms,
              slot ->
                  new ForgeBodyKey(
                      slot,
                      tip.get(),
                      "7:" + tip.get(),
                      version.get(),
                      0,
                      0,
                      0,
                      0,
                      10,
                      null,
                      null,
                      0,
                      0,
                      new ForgeBodyKey.Ident(null),
                      0),
              slot -> {
                builds
                    .computeIfAbsent(slot, k -> new java.util.concurrent.atomic.AtomicInteger())
                    .incrementAndGet();
                return new ForgeBodyPrebuild.Built(
                    List.of(), List.of(), List.of(), null, tip.get());
              },
              null,
              Runnable::run);
      pb.armRearm(this);
      prebuilds.add(pb);
      return pb;
    }

    void adopt() {
      tip.set("B");
      version.incrementAndGet();
      prebuilds.forEach(ForgeBodyPrebuild::pumpRearm);
    }

    @Override
    public long version() {
      return version.get();
    }

    @Override
    public void await(long lastSeen, Duration timeout) {
      throw new AssertionError("same-thread runner: no watcher");
    }
  }

  @Test
  void withTheRearmOnABlockAdoptedAfterThePrebuildStartsRebuildsInsideTheRealLoop()
      throws Exception {
    System.setProperty(ForgeBodyPrebuild.REARM_PROPERTY, "true");
    try {
      long s = lone();
      RearmWorld world = new RearmWorld();
      java.util.concurrent.atomic.AtomicBoolean fired =
          new java.util.concurrent.atomic.AtomicBoolean();
      // The loop sleeps from the pre-build instant to the boundary; the adoption lands inside it.
      SimulatedLoopClock.Overshoot adoptDuringBoundarySleep =
          (start, ms) -> {
            if (ms >= 100 && world.builds.containsKey(s) && fired.compareAndSet(false, true)) {
              world.adopt();
            }
            return 0L;
          };

      Run r = run(false, s - 2, s + 1, slot -> 5, adoptDuringBoundarySleep, world);

      assertTrue(fired.get(), "the adoption was injected during the boundary sleep");
      assertEquals(2, world.builds.get(s).get(), "built at S-400 ms and re-armed once");
      assertForgedAtBoundary(r, s, 20);
      assertFalse(r.leapRecorded(), "no slot leap");
    } finally {
      System.clearProperty(ForgeBodyPrebuild.REARM_PROPERTY);
    }
  }
}
