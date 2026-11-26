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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.ChainDbReorgExecutor;
import com.zw3rk.bean.node.MultiPeerFollower;
import com.zw3rk.bean.node.MultiPeerGateTiming;
import com.zw3rk.bean.node.ParallelSettledReplay;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.node.SettledSinkReplay;
import com.zw3rk.bean.node.sync.SyncTimers.Phase;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link SyncTimers} (fast-sync plan W0, {@code -Dcardano.bean.sync.timers}): off unless the flag
 * is exactly {@code true}, and off means nothing is installed; on, a summary line carries marginal
 * rates per phase, the phases of a replay add up to its wall time, and a timed sink forwards every
 * call unchanged.
 */
final class SyncTimersTest {

  /** A clock the test moves by hand. Thread-safe: the decode workers read it too. */
  private static final class FakeClock implements SyncTimers.Clock {
    final AtomicLong wall = new AtomicLong();
    final AtomicLong cpu = new AtomicLong();
    final AtomicLong alloc = new AtomicLong();
    final AtomicLong gc = new AtomicLong();
    final AtomicLong heapPeak = new AtomicLong(-1);
    final AtomicLong heapUsed = new AtomicLong(-1);
    final AtomicLong heapResets = new AtomicLong();

    @Override
    public void resetHeapPeak() {
      heapResets.incrementAndGet();
    }

    @Override
    public long heapPeakBytes() {
      return heapPeak.get();
    }

    @Override
    public long heapUsedBytes() {
      return heapUsed.get();
    }

    /** Nanoseconds every wall-clock read moves the clock by itself (0: only {@link #advance}). */
    volatile long wallStep;

    void advance(double wallMillis, double cpuMillis, long bytes) {
      wall.addAndGet((long) (wallMillis * 1e6));
      cpu.addAndGet((long) (cpuMillis * 1e6));
      alloc.addAndGet(bytes);
    }

    @Override
    public long wallNanos() {
      return wall.getAndAdd(wallStep);
    }

    @Override
    public long cpuNanos() {
      return cpu.get();
    }

    @Override
    public long allocatedBytes() {
      return alloc.get();
    }

    @Override
    public long gcMillis() {
      return gc.get();
    }

    @Override
    public double load() {
      return 1.5;
    }
  }

  /** A sink that records every call and, on an apply, lets the test move the clock. */
  private static final class Recording implements BlockSink {
    final List<String> calls = new ArrayList<>();
    Runnable onApply = () -> {};
    LedgerPoint at;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      calls.add("applyBlock " + point.slot() + " " + rawBlock.length);
      at = point;
      onApply.run();
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      calls.add("applyBlock3 " + point.slot() + " " + endorserBlockTxBodies.size());
      at = point;
      onApply.run();
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
      calls.add("applyCertifiedBlock " + point.slot() + " " + certifiedClosure.size());
      at = point;
      onApply.run();
    }

    @Override
    public void applyDecoded(PreDecodedBlock pre) {
      calls.add("applyDecoded " + pre.point().slot());
      at = pre.point();
      onApply.run();
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      calls.add("rollbackTo " + point.slot());
      at = point;
    }

    @Override
    public void beginReorgBatch() {
      calls.add("beginReorgBatch");
    }

    @Override
    public void endReorgBatch() {
      calls.add("endReorgBatch");
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      calls.add("appliedPoint");
      return Optional.ofNullable(at);
    }

    @Override
    public boolean realignTo(LedgerPoint resumePoint) {
      calls.add("realignTo " + resumePoint.slot());
      return true;
    }
  }

  // ── the default ─────────────────────────────────────────────────────────────────────────────

  @Test
  void withTheFlagUnsetTheTimersAreOffAndInstallNothing() {
    String previous = System.getProperty(SyncTimers.PROPERTY);
    System.clearProperty(SyncTimers.PROPERTY);
    try {
      SyncTimers timers = SyncTimers.fromSystemProperty();
      assertSame(SyncTimers.OFF, timers, "unset: the one disabled instance");
      assertFalse(timers.enabled());

      // Nothing is put on the apply path: the sink stays the sink, the governance fold gets no
      // receiver, and the checkpoint loop's body is run as it is.
      Recording sink = new Recording();
      assertSame(sink, timers.timed(Phase.UTXO, sink));
      assertSame(sink, timers.timedApply(sink));
      assertNull(timers.governanceFold());
      int[] ran = {0};
      timers.time(Phase.CHECKPOINT_UTXO, () -> ran[0]++);
      assertEquals(1, ran[0]);
      // A replay bracket is a no-op (the disabled instance has no clock to read).
      timers.replayStarted();
      timers.replayEnded();
      assertEquals(List.of(), sink.calls);

      for (String notTrue : List.of("", "1", "yes", "on", "false")) {
        System.setProperty(SyncTimers.PROPERTY, notTrue);
        assertSame(SyncTimers.OFF, SyncTimers.fromSystemProperty(), "only 'true' arms: " + notTrue);
      }
    } finally {
      restore(previous);
    }
  }

  @Test
  void theFlagArmsLiveTimers() {
    String previous = System.getProperty(SyncTimers.PROPERTY);
    System.setProperty(SyncTimers.PROPERTY, "true");
    try {
      SyncTimers timers = SyncTimers.fromSystemProperty();
      assertNotSame(SyncTimers.OFF, timers);
      assertTrue(timers.enabled());
      Recording sink = new Recording();
      assertNotSame(sink, timers.timed(Phase.UTXO, sink));
      assertNotSame(sink, timers.timedApply(sink));
      assertNull(timers.timed(Phase.UTXO, null), "no sink stays no sink");
      assertTrue(timers.governanceFold() != null);
    } finally {
      restore(previous);
    }
  }

  private static void restore(String previous) {
    if (previous == null) {
      System.clearProperty(SyncTimers.PROPERTY);
    } else {
      System.setProperty(SyncTimers.PROPERTY, previous);
    }
  }

  // ── the summary lines ───────────────────────────────────────────────────────────────────────

  @Test
  void aLineIsTheMarginalRateOfItsOwnThousandBlocksNotARunningAverage() {
    FakeClock clock = new FakeClock();
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add);

    Recording utxo = new Recording();
    Recording sigma = new Recording();
    BlockSink core =
        timers.timedApply(
            new CompositeBlockSink(
                List.of(timers.timed(Phase.UTXO, utxo), timers.timed(Phase.SIGMA, sigma))));

    // First thousand blocks: utxo 1 ms, sigma 2 ms. Second thousand: utxo 4 ms, sigma 0.5 ms.
    utxo.onApply = () -> clock.advance(1.0, 0.5, 2048);
    sigma.onApply = () -> clock.advance(2.0, 2.0, 1024);
    for (int i = 1; i <= 1000; i++) {
      core.applyBlock(point(i), new byte[0]);
    }
    assertEquals(1, lines.size(), "one line per " + SyncTimers.SAMPLE_EVERY_BLOCKS + " blocks");
    utxo.onApply = () -> clock.advance(4.0, 3.0, 10 * 1024);
    sigma.onApply = () -> clock.advance(0.5, 0.25, 0);
    clock.gc.set(500);
    for (int i = 1001; i <= 2000; i++) {
      core.applyBlock(point(i), new byte[0]);
    }
    assertEquals(2, lines.size());

    String first = lines.get(0);
    assertTrue(first.startsWith("[sync-timers] apply blocks 1..1000 slot 1000 "), first);
    assertEquals("3.000/2.500/3.0", value(first, "apply"), first);
    assertEquals("1.000/0.500/2.0", value(first, "utxo"), first);
    assertEquals("2.000/2.000/1.0", value(first, "sigma"), first);
    assertEquals("0.000/0.000/0.0", value(first, "apply.other"), first);
    assertEquals("0.000", value(first, "gc-pause"), first);
    assertEquals("1.5", value(first, "load"), first);

    // The second line is the second thousand alone. A cumulative counter read as a rate would
    // print utxo 2.500 (the mean over both thousands), not 4.000.
    String second = lines.get(1);
    assertTrue(second.startsWith("[sync-timers] apply blocks 1001..2000 slot 2000 "), second);
    assertEquals("4.500/3.250/10.0", value(second, "apply"), second);
    assertEquals("4.000/3.000/10.0", value(second, "utxo"), second);
    assertEquals("0.500/0.250/0.0", value(second, "sigma"), second);
    assertEquals("0.500", value(second, "gc-pause"), second);
    assertNull(value(second, "governance"), "a phase that recorded nothing is not printed");
    assertNull(value(second, "read"), "no replay is open: no read or decode");
  }

  @Test
  void theGovernanceFoldIsSplitIntoItsPartsAndARemainder() {
    FakeClock clock = new FakeClock();
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add);
    GovernanceTracker.FoldTimer fold = timers.governanceFold();

    Recording governance = new Recording();
    governance.onApply =
        () -> {
          clock.advance(0.25, 0.25, 100 * 1024); // decode, before the fold's parts
          fold.mark();
          clock.advance(0.5, 0.5, 0);
          fold.lap(GovernanceTracker.FoldTimer.Part.UNDO_CAPTURE);
          clock.advance(1.0, 1.0, 0);
          fold.lap(GovernanceTracker.FoldTimer.Part.GOV_STATE_APPLY);
          clock.advance(30.0, 20.0, 40_000L * 1024);
          fold.lap(GovernanceTracker.FoldTimer.Part.VOTE_DELEGATION_APPLY);
          clock.advance(0.25, 0.25, 0); // the commit, after them
        };
    BlockSink core = timers.timedApply(timers.timed(Phase.GOVERNANCE, governance));
    for (int i = 1; i <= 1000; i++) {
      core.applyDecoded(PreDecodedBlock.reDecode(point(i), new byte[0], List.of()));
    }

    String line = lines.get(0);
    assertEquals("32.000/22.000/40100.0", value(line, "governance"), line);
    assertEquals("0.500/0.500/0.0", value(line, "gov.undo"), line);
    assertEquals("1.000/1.000/0.0", value(line, "gov.gov-state"), line);
    assertEquals("30.000/20.000/40000.0", value(line, "gov.vote-delegation"), line);
    assertEquals("0.500/0.500/100.0", value(line, "gov.rest"), line);
  }

  @Test
  void theCheckpointLoopIsShownPerAppliedBlockWithWallTimeOnly() {
    FakeClock clock = new FakeClock();
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add);
    BlockSink core = timers.timedApply(new Recording());

    timers.time(Phase.CHECKPOINT_LEDGER, () -> clock.advance(2000.0, 0, 0));
    for (int i = 1; i <= 1000; i++) {
      core.applyBlock(point(i), new byte[0]);
    }
    String line = lines.get(0);
    assertEquals("2.000", value(line, "off.checkpoint-ledger"), line);
    assertNull(value(line, "off.checkpoint-utxo"), "the loop did not run that part");

    // An exception of the body passes through and the time still counts.
    assertThrows(
        IllegalStateException.class,
        () ->
            timers.time(
                Phase.CHECKPOINT_UTXO,
                () -> {
                  clock.advance(500.0, 0, 0);
                  throw new IllegalStateException("flush failed");
                }));
    for (int i = 1001; i <= 2000; i++) {
      core.applyBlock(point(i), new byte[0]);
    }
    assertEquals("0.500", value(lines.get(1), "off.checkpoint-utxo"), lines.get(1));
  }

  @Test
  void aThreadThatCannotReportCpuTimePrintsWallTimeAlone() {
    FakeClock clock = new FakeClock();
    clock.cpu.set(-1); // what the JVM answers on a virtual thread
    clock.alloc.set(-1);
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add);
    Recording sink = new Recording();
    sink.onApply = () -> clock.wall.addAndGet(2_000_000);
    BlockSink core = timers.timedApply(sink);
    for (int i = 1; i <= 1000; i++) {
      core.applyBlock(point(i), new byte[0]);
    }
    assertEquals("2.000/-/-", value(lines.get(0), "apply"), lines.get(0));
  }

  // ── the replay bracket ──────────────────────────────────────────────────────────────────────

  @Test
  void theReplayTotalLineCarriesTheHeapPeak() {
    FakeClock clock = new FakeClock();
    clock.heapPeak.set(3L << 30); // 3 GiB summed pool peak
    clock.heapUsed.set(1L << 30);
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add);
    Recording sink = new Recording();
    BlockSink core = timers.timedApply(sink);
    timers.replayStarted();
    assertEquals(1, clock.heapResets.get(), "the peak window starts with the replay");
    core.applyBlock(point(1), new byte[0]);
    timers.replayEnded();
    String total = lines.get(lines.size() - 1);
    assertTrue(total.startsWith("[sync-timers] replay total"), total);
    assertTrue(total.contains(" heap-peak=3072MB heap-end=1024MB"), total);
    assertFalse(lines.get(0).contains("heap-peak"), "only the whole-replay line: " + lines.get(0));
  }

  @Test
  void theHeapPeakIsOmittedWhereTheJvmCannotTell() {
    FakeClock clock = new FakeClock(); // heapPeak stays -1
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add);
    BlockSink core = timers.timedApply(new Recording());
    timers.replayStarted();
    core.applyBlock(point(1), new byte[0]);
    timers.replayEnded();
    assertFalse(lines.get(lines.size() - 1).contains("heap-peak"));
  }

  @Test
  void theSystemClockReportsAPositiveHeapPeak() {
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledOnSystemClockForTest(lines::add);
    BlockSink core = timers.timedApply(new Recording());
    timers.replayStarted();
    core.applyBlock(point(1), new byte[0]);
    timers.replayEnded();
    String total = lines.get(lines.size() - 1);
    java.util.regex.Matcher m =
        java.util.regex.Pattern.compile(" heap-peak=(\\d+)MB heap-end=(\\d+)MB").matcher(total);
    assertTrue(m.find(), total);
    assertTrue(Long.parseLong(m.group(1)) > 0, "peak heap is positive: " + total);
  }

  @Test
  void theReplayPhasesAddUpToTheReplayThreadsTime() {
    FakeClock clock = new FakeClock();
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add);
    Recording sink = new Recording();
    sink.onApply = () -> clock.advance(7.0, 6.0, 4096);
    BlockSink core = timers.timedApply(sink);

    clock.advance(100.0, 100.0, 1 << 20); // boot work before the replay: not the replay's
    timers.replayStarted();
    clock.advance(3.0, 1.0, 2048); // reading the two blocks of the batch
    SyncTimers.Span span = timers.begin();
    clock.advance(10.0, 0, 0); // the replay thread waits for the pool
    List<String> decoded = new ArrayList<>();
    for (String block : List.of("a", "b")) {
      decoded.add(
          timers.decodeOnWorker(
              block,
              b -> {
                clock.advance(0, 4.0, 8192); // CPU and bytes of a worker
                return b.toUpperCase(java.util.Locale.ROOT);
              }));
    }
    timers.decodeEnded(span, 2);
    assertEquals(List.of("A", "B"), decoded, "the decode function's result is passed through");
    core.applyBlock(point(1), new byte[0]);
    core.applyBlock(point(2), new byte[0]);
    clock.advance(1.0, 1.0, 0); // the loop's tail
    timers.replayEnded();

    assertEquals(2, lines.size(), "the blocks since the last line, then the whole replay");
    String tail = lines.get(0);
    String total = lines.get(1);
    assertTrue(tail.startsWith("[sync-timers] replay blocks 1..2 slot 2 "), tail);
    assertTrue(total.startsWith("[sync-timers] replay total blocks 1..2 slot 2 "), total);
    for (String line : lines) {
      // wall: 28 ms on the replay thread = read 4 + decode 10 + apply 14, over two blocks.
      assertEquals("2.000/1.000/1.0", value(line, "read"), line);
      assertEquals("5.000/4.000/8.0", value(line, "decode"), line);
      assertEquals("7.000/6.000/4.0", value(line, "apply"), line);
    }

    // After the replay the follow goes on with plain interval lines.
    timers.replayEnded(); // no replay open: nothing printed
    assertEquals(2, lines.size());
  }

  @Test
  void bothReplayDriversFoldTheSameBlocksWithTimersOnAndPrintTheReplaySummary(@TempDir Path dir)
      throws Exception {
    LedgerPoint snapshot = point(100);
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    int blocks = 300; // more than one decode batch of the parallel driver
    byte[] prev = snapshot.hash();
    for (int n = 0; n < blocks; n++) {
      LedgerPoint p = point(101 + n);
      db.addBlock(new ChainDb.Block(n, p.slot(), p.hash(), prev, header(), conwayBlock()));
      prev = p.hash();
    }
    try {
      for (boolean parallel : List.of(true, false)) {
        Recording plain = new Recording();
        long plainFolded =
            parallel
                ? ParallelSettledReplay.rebuild(db, plain, snapshot)
                : SettledSinkReplay.rebuild(db, plain, snapshot);

        FakeClock clock = new FakeClock();
        clock.wallStep = 1_000; // every read costs a microsecond, so no phase measures as zero
        List<String> lines = new ArrayList<>();
        SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add);
        Recording timed = new Recording();
        timed.onApply = () -> clock.advance(2.0, 1.0, 1024);
        BlockSink core = timers.timedApply(timed);
        long timedFolded =
            parallel
                ? ParallelSettledReplay.rebuild(db, core, snapshot, timers)
                : SettledSinkReplay.rebuild(db, core, snapshot, timers);

        assertEquals(blocks, plainFolded);
        assertEquals(plainFolded, timedFolded, "the same count, parallel=" + parallel);
        assertEquals(plain.calls, timed.calls, "the same applies in the same order");
        assertEquals(2, lines.size(), "300 blocks: the tail line and the total, " + lines);
        String total = lines.get(1);
        assertTrue(total.startsWith("[sync-timers] replay total blocks 1..300 slot 400 "), total);
        // 2 ms per block, plus the microsecond between the two clock reads around the apply.
        assertEquals("2.001/1.000/1.0", value(total, "apply"), total);
        assertTrue(value(total, "read") != null, "what the driver spent outside apply: " + total);
        if (parallel) {
          assertTrue(value(total, "decode") != null, "the parallel driver times its decode");
        } else {
          assertNull(value(total, "decode"), "the serial driver decodes inside the sinks");
        }
      }
    } finally {
      db.close();
    }
  }

  // ── a timed sink is the sink ────────────────────────────────────────────────────────────────

  @Test
  void aTimedSinkForwardsEveryCallUnchanged() {
    FakeClock clock = new FakeClock();
    SyncTimers timers = SyncTimers.enabledForTest(clock, line -> {});
    Recording direct = new Recording();
    Recording wrapped = new Recording();
    BlockSink timed = timers.timed(Phase.SIGMA, wrapped);

    for (BlockSink sink : List.of(direct, timed)) {
      sink.beginReorgBatch();
      sink.applyBlock(point(1), new byte[3]);
      sink.applyBlock(point(2), new byte[3], List.of(new byte[1]));
      sink.applyCertifiedBlock(point(3), new byte[3], List.of(new byte[1], new byte[1]));
      sink.applyDecoded(PreDecodedBlock.reDecode(point(4), new byte[3], List.of()));
      sink.endReorgBatch();
      assertEquals(point(4), sink.appliedPoint().orElseThrow());
      sink.rollbackTo(point(2));
      assertTrue(sink.realignTo(point(1)));
    }
    // In particular the certified apply stays a certified apply, and the pre-decoded one stays
    // pre-decoded: a wrapper that fell back to the interface defaults would downgrade both.
    assertEquals(direct.calls, wrapped.calls);
  }

  @Test
  void aFailedApplyPropagatesAndIsNotCountedAsABlock() {
    FakeClock clock = new FakeClock();
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add);
    Recording sink = new Recording();
    BlockSink core = timers.timedApply(sink);

    for (int i = 1; i <= 999; i++) {
      core.applyBlock(point(i), new byte[0]);
    }
    sink.onApply =
        () -> {
          throw new IllegalStateException("refused");
        };
    assertThrows(IllegalStateException.class, () -> core.applyBlock(point(1000), new byte[0]));
    assertEquals(0, lines.size(), "999 applied blocks: no line yet");
    sink.onApply = () -> {};
    core.applyBlock(point(1000), new byte[0]);
    assertEquals(1, lines.size());
    assertTrue(lines.get(0).contains(" blocks 1..1000 "), lines.get(0));
  }

  @Test
  void aLineSinkThatFailsDoesNotFailTheBlock() {
    FakeClock clock = new FakeClock();
    int[] lines = {0};
    SyncTimers timers =
        SyncTimers.enabledForTest(
            clock,
            line -> {
              lines[0]++;
              throw new IllegalStateException("the log is gone");
            });
    Recording sink = new Recording();
    BlockSink core = timers.timedApply(sink);
    timers.replayStarted();
    for (int i = 1; i <= 2000; i++) {
      core.applyBlock(point(i), new byte[0]); // the 1,000th and 2,000th print a line: it throws
    }
    timers.replayEnded();
    assertEquals(3, lines[0], "two interval lines and the replay total were attempted");
    assertEquals(point(2000), sink.at, "and every block was applied");
  }

  // ── round 11 item 3: sampleEvery, shutdown flush, follow.handoff, gate summary ──────────

  private static void restoreSampleEvery(String previous) {
    if (previous == null) {
      System.clearProperty(SyncTimers.SAMPLE_EVERY_PROPERTY);
    } else {
      System.setProperty(SyncTimers.SAMPLE_EVERY_PROPERTY, previous);
    }
  }

  @Test
  void sampleEveryPropertyDefaultsClampsAndParses() {
    String previous = System.getProperty(SyncTimers.SAMPLE_EVERY_PROPERTY);
    try {
      System.clearProperty(SyncTimers.SAMPLE_EVERY_PROPERTY);
      assertEquals(
          SyncTimers.SAMPLE_EVERY_BLOCKS, SyncTimers.sampleEvery(), "unset means the default");
      System.setProperty(SyncTimers.SAMPLE_EVERY_PROPERTY, "1");
      assertEquals(1, SyncTimers.sampleEvery(), "1 = every block");
      System.setProperty(SyncTimers.SAMPLE_EVERY_PROPERTY, "  50  ");
      assertEquals(50, SyncTimers.sampleEvery(), "surrounding blanks are trimmed");
      System.setProperty(SyncTimers.SAMPLE_EVERY_PROPERTY, "0");
      assertEquals(1, SyncTimers.sampleEvery(), "below 1 clamps to 1");
      System.setProperty(SyncTimers.SAMPLE_EVERY_PROPERTY, "-3");
      assertEquals(1, SyncTimers.sampleEvery(), "negatives clamp to 1");
      for (String bad : List.of("", "   ", "every", "1.5")) {
        System.setProperty(SyncTimers.SAMPLE_EVERY_PROPERTY, bad);
        assertEquals(
            SyncTimers.SAMPLE_EVERY_BLOCKS, SyncTimers.sampleEvery(), "unparsable: " + bad);
      }
    } finally {
      restoreSampleEvery(previous);
    }
  }

  @Test
  void sampleEveryOnePrintsEveryBlock() {
    FakeClock clock = new FakeClock();
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add, 1);
    assertEquals(1, timers.sampleEveryBlocks());
    BlockSink core = timers.timedApply(new Recording());
    for (int i = 1; i <= 3; i++) {
      core.applyBlock(point(i), new byte[0]);
    }
    assertEquals(3, lines.size(), "sampleEvery=1 prints every block");
    assertTrue(lines.get(0).startsWith("[sync-timers] apply blocks 1..1 "), lines.get(0));
    assertTrue(lines.get(1).startsWith("[sync-timers] apply blocks 2..2 "), lines.get(1));
    assertTrue(lines.get(2).startsWith("[sync-timers] apply blocks 3..3 "), lines.get(2));
  }

  @Test
  void flushEmitsTheTrailingIntervalAndIsSilentWhenEmpty() {
    FakeClock clock = new FakeClock();
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add);
    BlockSink core = timers.timedApply(new Recording());
    for (int i = 1; i <= 3; i++) {
      core.applyBlock(point(i), new byte[0]);
    }
    assertEquals(0, lines.size(), "three blocks never reach the default boundary");
    timers.flush();
    assertEquals(1, lines.size(), "the shutdown flush emits the trailing interval");
    assertTrue(lines.get(0).startsWith("[sync-timers] apply blocks 1..3 "), lines.get(0));
    timers.flush();
    assertEquals(1, lines.size(), "a flush with no new blocks is silent");
  }

  @Test
  void handoffSpanIsRecordedPerBlock() {
    FakeClock clock = new FakeClock();
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add, 2);
    timers.recordWait(Phase.FOLLOW_HANDOFF, 3_000_000L, 2);
    assertEquals(2L, timers.recordedBlocks(Phase.FOLLOW_HANDOFF));
    BlockSink core = timers.timedApply(new Recording());
    core.applyBlock(point(1), new byte[0]);
    core.applyBlock(point(2), new byte[0]);
    assertEquals(1, lines.size());
    assertEquals("1.500/0.000/0.0", value(lines.get(0), "follow.handoff"), lines.get(0));
  }

  @Test
  void offTimersStayFree() {
    SyncTimers off = SyncTimers.OFF;
    assertNull(off.start(), "off: a span never opens");
    off.recordWait(Phase.FOLLOW_HANDOFF, 9_000_000L, 3);
    assertEquals(0L, off.recordedBlocks(Phase.FOLLOW_HANDOFF), "off: nothing is recorded");
    off.emitDiagnostic("[gate-timers] x");
    off.flush();
    // A zero handoff stamp never reaches the clock, and the helper is a no-op when off.
    MultiPeerFollower.recordHandoff(off, 0L, 3);
    assertEquals(0L, off.recordedBlocks(Phase.FOLLOW_HANDOFF));
  }

  @Test
  void recordHandoffAttributesTheWaitToTheHandoffPhase() {
    FakeClock clock = new FakeClock();
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add, 2);
    MultiPeerFollower.recordHandoff(timers, System.nanoTime() - 5_000_000L, 2);
    assertEquals(2L, timers.recordedBlocks(Phase.FOLLOW_HANDOFF));
    BlockSink core = timers.timedApply(new Recording());
    core.applyBlock(point(1), new byte[0]);
    core.applyBlock(point(2), new byte[0]);
    assertEquals(1, lines.size());
    assertTrue(
        lines.get(0).contains("follow.handoff="), "the handoff span reaches the line: " + lines);
  }

  @Test
  void gateSummaryReachesTheTimersSinkPerInterval() {
    FakeClock clock = new FakeClock();
    List<String> lines = new ArrayList<>();
    SyncTimers timers = SyncTimers.enabledForTest(clock, lines::add, 2);
    MultiPeerGateTiming timing = new MultiPeerGateTiming();
    ChainDbReorgExecutor.BranchLedgerValidator gate =
        new ChainDbReorgExecutor.BranchLedgerValidator() {
          @Override
          public ChainDbReorgExecutor.BranchLedgerValidator.Verdict validate(
              boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
            return ChainDbReorgExecutor.BranchLedgerValidator.Verdict.valid();
          }

          @Override
          public MultiPeerGateTiming gateTiming() {
            return timing;
          }
        };
    // Neither a missing gate nor disabled timers may emit.
    ChainDbReorgExecutor.maybeEmitGateSummary(timers, null);
    ChainDbReorgExecutor.maybeEmitGateSummary(SyncTimers.OFF, gate);
    assertEquals(0, lines.size());
    // One judged block is below the interval: silent.
    timing.addGateTotal(10_000_000L);
    timing.recordBlock(1L, 0, 6_000_000L, 3_000_000L);
    timing.addReconstruct(1_000_000L);
    ChainDbReorgExecutor.maybeEmitGateSummary(timers, gate);
    assertEquals(0, lines.size());
    // The second block completes the interval: gate 30/2, phase-1 18/2, phase-2 7/2,
    // reconstruct 3/2, decode-rest 30-18-7-3=2 over 2 blocks.
    timing.addGateTotal(20_000_000L);
    timing.recordBlock(2L, 0, 12_000_000L, 4_000_000L);
    timing.addReconstruct(2_000_000L);
    ChainDbReorgExecutor.maybeEmitGateSummary(timers, gate);
    assertEquals(1, lines.size());
    assertTrue(
        lines
            .get(0)
            .contains(
                "gate=15.000 phase1=9.000 phase2=3.500 reconstruct=1.500 decode-rest=1.000"),
        lines.get(0));
    // Cadence: nothing until the next full interval.
    ChainDbReorgExecutor.maybeEmitGateSummary(timers, gate);
    assertEquals(1, lines.size());
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────

  /** The value of {@code name=} in a summary line, or null when the line has no such token. */
  private static String value(String line, String name) {
    Matcher m = Pattern.compile(" " + Pattern.quote(name) + "=(\\S+)").matcher(line);
    return m.find() ? m.group(1) : null;
  }

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    for (int i = 0; i < 8; i++) {
      hash[i] = (byte) (slot >>> (8 * i));
    }
    return new LedgerPoint(slot, hash);
  }

  /** An empty Conway block: [7, [header, [], [], {}, []]]. */
  private static byte[] conwayBlock() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header())
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
