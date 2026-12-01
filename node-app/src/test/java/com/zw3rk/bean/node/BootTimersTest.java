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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * {@link BootTimers} (large-genesis boot phases, {@code -Dcardano.bean.boot.timers}): off unless
 * the flag is exactly {@code true}, and off means the body runs with no line; on, one phase runs
 * the body, returns its value, and emits one line carrying the token, wall time, GC delta and heap
 * figures; a throwing body still emits (marked failed) and the exception propagates.
 */
final class BootTimersTest {

  /** A clock with scripted readings, so the line's figures are exact. */
  private static final class FakeClock implements BootTimers.Clock {
    final AtomicLong wall = new AtomicLong(1_000_000_000L);
    final AtomicLong cpu = new AtomicLong(500_000_000L);
    final AtomicLong alloc = new AtomicLong(100 << 20);
    final AtomicLong gc = new AtomicLong(120L);
    final AtomicLong heap = new AtomicLong(400 << 20);
    final AtomicLong committed = new AtomicLong(800 << 20);
    final AtomicLong peak = new AtomicLong(900 << 20);

    @Override
    public long wallNanos() {
      return wall.get();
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
    public long heapPeakBytes() {
      return peak.get();
    }

    @Override
    public long heapUsedBytes() {
      return heap.get();
    }

    @Override
    public long heapCommittedBytes() {
      return committed.get();
    }
  }

  @Test
  void offRunsBodyAndEmitsNothing() throws Exception {
    List<String> lines = new ArrayList<>();
    BootTimers timers = BootTimers.disabledForTest(lines::add);
    String result = timers.phase("boot.utxo-seed", () -> "seeded");
    assertEquals("seeded", result);
    assertTrue(lines.isEmpty(), "disabled timers emit nothing, got " + lines);
  }

  @Test
  void offRunnableRunsBodyAndEmitsNothing() {
    List<String> lines = new ArrayList<>();
    BootTimers timers = BootTimers.disabledForTest(lines::add);
    boolean[] ran = {false};
    timers.runPhase("boot.pparams", () -> ran[0] = true);
    assertTrue(ran[0]);
    assertTrue(lines.isEmpty(), "disabled timers emit nothing, got " + lines);
  }

  @Test
  void staticOffInstanceIsDisabled() throws Exception {
    assertFalse(BootTimers.OFF.enabled());
    String result = BootTimers.OFF.phase("boot.eta", () -> "nonce");
    assertEquals("nonce", result);
  }

  @Test
  void onEmitsOneLineWithTokenWallGcAndHeap() throws Exception {
    List<String> lines = new ArrayList<>();
    FakeClock clock = new FakeClock();
    AtomicLong rss = new AtomicLong(600L << 20);
    BootTimers timers = BootTimers.enabledForTest(clock, lines::add, rss::get);
    String result =
        timers.phase(
            "boot.tracker-seed",
            () -> {
              clock.wall.addAndGet(2_500_000_000L);
              clock.gc.addAndGet(250L);
              clock.heap.addAndGet(100L << 20);
              rss.addAndGet(50L << 20);
              return "tracker";
            });
    assertEquals("tracker", result);
    assertEquals(1, lines.size(), "one phase emits exactly one line, got " + lines);
    String line = lines.get(0);
    assertTrue(line.startsWith("[boot-timers] boot.tracker-seed"), "token first: " + line);
    assertTrue(line.contains("wall=2.500s"), "wall delta: " + line);
    assertTrue(line.contains("gc=+250ms"), "gc delta: " + line);
    assertTrue(line.contains("heap=400->500MB"), "heap before/after: " + line);
    assertTrue(line.contains("rss=600->650MB"), "rss before/after: " + line);
    assertTrue(line.contains("peak=900MB"), "heap peak: " + line);
    assertFalse(line.contains("failed="), "success carries no failure marker: " + line);
  }

  @Test
  void throwingBodyEmitsFailedLineAndPropagates() {
    List<String> lines = new ArrayList<>();
    FakeClock clock = new FakeClock();
    BootTimers timers = BootTimers.enabledForTest(clock, lines::add, () -> 600L << 20);
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () ->
                timers.phase(
                    "boot.stake-dist",
                    () -> {
                      throw new IllegalStateException("no sigma");
                    }));
    assertEquals("no sigma", thrown.getMessage());
    assertEquals(1, lines.size(), "a throwing phase still emits its line, got " + lines);
    assertTrue(
        lines.get(0).contains("failed=IllegalStateException"),
        "failure marker names the exception: " + lines.get(0));
  }

  @Test
  void throwingRunnableEmitsFailedLineAndPropagates() {
    List<String> lines = new ArrayList<>();
    FakeClock clock = new FakeClock();
    BootTimers timers = BootTimers.enabledForTest(clock, lines::add, () -> 600L << 20);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            timers.runPhase(
                "boot.producer-arm",
                () -> {
                  throw new IllegalArgumentException("bad keys");
                }));
    assertEquals(1, lines.size(), "a throwing phase still emits its line, got " + lines);
    assertTrue(lines.get(0).contains("failed=IllegalArgumentException"), lines.get(0));
  }

  @Test
  void failingSinkNeverBreaksThePhase() throws Exception {
    FakeClock clock = new FakeClock();
    BootTimers timers =
        BootTimers.enabledForTest(
            clock,
            line -> {
              throw new IllegalStateException("sink down");
            },
            () -> 600L << 20);
    assertEquals("ok", timers.phase("boot.genesis-read", () -> "ok"));
  }

  @Test
  void failingRssReaderPrintsUnknown() throws Exception {
    List<String> lines = new ArrayList<>();
    FakeClock clock = new FakeClock();
    BootTimers timers =
        BootTimers.enabledForTest(
            clock,
            lines::add,
            () -> {
              throw new IllegalStateException("no procfs");
            });
    timers.runPhase("boot.lsm", () -> {});
    assertEquals(1, lines.size());
    assertTrue(lines.get(0).contains("rss=n/a->n/aMB"), "unreadable RSS prints unknown: "
        + lines.get(0));
  }

  @Test
  void unknownClocksOmitCpuAndAlloc() throws Exception {
    List<String> lines = new ArrayList<>();
    FakeClock clock = new FakeClock();
    clock.cpu.set(-1);
    clock.alloc.set(-1);
    clock.heap.set(-1);
    BootTimers timers = BootTimers.enabledForTest(clock, lines::add, () -> -1L);
    timers.runPhase("boot.eta", () -> {});
    assertEquals(1, lines.size());
    String line = lines.get(0);
    assertTrue(line.contains("wall="), "wall always present: " + line);
    assertFalse(line.contains("cpu="), "unknown CPU omitted: " + line);
    assertFalse(line.contains("alloc="), "unknown allocation omitted: " + line);
    assertTrue(line.contains("heap=n/a->n/aMB"), "unknown heap prints unknown: " + line);
  }

  @Test
  void globalIsDisabledWithoutTheProperty() throws Exception {
    // The property is unset in the test JVM, so the process timers are OFF: the body runs, no
    // line is emitted anywhere, and no clock is consulted. Uses only the constructor seam, never
    // the cached global, so no test can arm or disarm another.
    BootTimers timers = BootTimers.fromSystemProperty();
    assertSame(BootTimers.OFF, timers);
    assertEquals("ok", timers.phase("boot.genesis-read", () -> "ok"));
  }
}
