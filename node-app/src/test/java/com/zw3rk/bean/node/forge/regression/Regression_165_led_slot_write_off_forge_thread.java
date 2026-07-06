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
package com.zw3rk.bean.node.forge.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.node.forge.BlockProducer;
import com.zw3rk.bean.node.forge.ProducerService;
import com.zw3rk.bean.node.forge.ProducerService.PoolForge;
import com.zw3rk.bean.node.forge.ProducerService.PoolProducer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for task #165 (FT2): the per-slot led-slot denominator write and the {@code total_ms}
 * anchor must not sit on the forge critical path / read late.
 *
 * <p>The block is served in the append stage (announce-first, #141), yet {@code total_ms} was
 * slot-start-anchored and sampled at the metrics-emit point — AFTER ~0.8 ms of post-work
 * bookkeeping dominated by {@code appendLedSlotCsv}, a {@code synchronized} open-append-close disk
 * write STILL on the block-producer thread (the forge-metrics/stage-detail CSVs had already moved
 * to the async drain in #141; this one was missed). So the write both stole time from the forge
 * thread every led slot and inflated {@code total_ms}, making the forge PDF's announce dot look
 * ~0.8 ms late.
 *
 * <ol>
 *   <li><b>FIX (a)</b> — {@link ProducerService#submitLedSlotRow} hands the led-slot write to the
 *       {@link ForgeTelemetrySink} drain (like the other CSVs), so the synchronized disk write
 *       leaves the forge thread; the cheap eligibility gate stays inline so non-led pools submit
 *       nothing.
 *   <li><b>FIX (b)</b> — {@link ProducerService#emitForged} anchors {@code total_ms} at the
 *       announce instant (produce() completion) passed in, not a fresh {@code Instant.now()} at the
 *       later emit point.
 * </ol>
 */
final class Regression_165_led_slot_write_off_forge_thread {

  private static final SlotClock CLOCK =
      new SlotClock(Instant.parse("2022-10-25T00:00:00Z"), Duration.ofSeconds(1));
  private static final String POOL_ID = "deadbeefcafef00d1234"; // >16 chars: truncates in the row

  /** A {@link ForgeTelemetrySink} that captures submitted tasks WITHOUT running them. */
  private static final class RecordingSink implements ForgeTelemetrySink {
    final List<Runnable> tasks = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void submit(Runnable task) {
      tasks.add(task); // deferred: never executed on the calling (forge) thread
    }
  }

  private static ForgeLoop.Forged forged(long slot) {
    return new ForgeLoop.Forged(
        4398374L,
        slot,
        new byte[] {0x4b, (byte) 0xb3, 0x1f},
        new byte[0],
        new byte[0],
        new byte[0],
        new byte[0]);
  }

  private static PoolForge ledOutcome(ForgeLoop.Forged b) {
    PoolProducer pp = new PoolProducer(null, null, POOL_ID, null, null);
    return new PoolForge(pp, Optional.of(b), 1_000_000L, BlockProducer.OutcomeReason.FORGED, true);
  }

  /**
   * (a) The led-slot write is routed through the {@link ForgeTelemetrySink} drain: with a recording
   * sink that captures-but-does-not-run, the CSV is NOT written on the calling (forge) thread — it
   * is written only once the drain runs the deferred task. This is the announce-first guarantee the
   * forge-metrics/stage-detail CSVs already had (#141), now extended to the led-slot CSV (#165).
   */
  @Test
  void ledSlotWriteIsDeferredToTheDrainNotWrittenOnTheForgeThread(@TempDir Path dir)
      throws IOException {
    Path csv = dir.resolve("led-slot-outcomes.csv");
    RecordingSink sink = new RecordingSink();

    ProducerService.submitLedSlotRow(
        sink, csv, "preview", 115230955L, ledOutcome(forged(115230955L)), "2026-07-06T00:00:00Z");

    assertEquals(1, sink.tasks.size(), "the led-slot row is submitted to the drain");
    assertFalse(
        Files.exists(csv),
        "the synchronized disk write must NOT run on the forge thread (deferred)");

    // Draining the task performs the actual write — off the forge path.
    sink.tasks.get(0).run();
    assertTrue(Files.exists(csv), "the drain runs the deferred write");
    String contents = Files.readString(csv);
    assertTrue(contents.contains("deadbeefcafef00d"), "the row carries the (truncated) pool id");
    assertTrue(contents.contains("forged"), "the row carries the outcome reason");
  }

  /**
   * (a2) The cheap eligibility gate stays inline: a non-led ({@code NOT_LED}, not eligible) outcome
   * submits nothing, so the ~19/20 pools that produce no denominator row never hand a no-op task to
   * the drain.
   */
  @Test
  void nonLedOutcomeSubmitsNothing(@TempDir Path dir) {
    Path csv = dir.resolve("led-slot-outcomes.csv");
    RecordingSink sink = new RecordingSink();
    PoolProducer pp = new PoolProducer(null, null, POOL_ID, null, null);
    PoolForge notLed =
        new PoolForge(pp, Optional.empty(), 0L, BlockProducer.OutcomeReason.NOT_LED, false);

    ProducerService.submitLedSlotRow(sink, csv, "preview", 42L, notLed, "2026-07-06T00:00:00Z");

    assertEquals(0, sink.tasks.size(), "a non-led pool submits no drain task");
    assertFalse(Files.exists(csv), "and writes nothing");
  }

  /**
   * (b) {@code total_ms} is anchored at the announce instant (produce() completion) passed to
   * {@link ProducerService#emitForged}, NOT at a fresh {@code Instant.now()} at the metrics-emit
   * point. Given a known announce instant 42 ms after the slot start, the returned delay is exactly
   * 42 ms of nanos — deterministic, and impossible with the old internal {@code Instant.now()}.
   */
  @Test
  void totalIsAnchoredAtTheAnnounceInstant() {
    ForgeLoop.Forged b = forged(115230955L);
    Instant slotStart = CLOCK.startOf(b.slot());
    Instant announce = slotStart.plusMillis(42); // block bytes ready 42 ms after slot start

    long totalNanos = ProducerService.emitForged(b, CLOCK, announce);

    assertEquals(
        Duration.between(slotStart, announce).toNanos(),
        totalNanos,
        "total is measured to the announce instant");
    assertEquals(42_000_000L, totalNanos, "42 ms expressed in nanos");
  }

  /**
   * (b2) Anchoring later — as the old code did, sampling {@code Instant.now()} only after the
   * post-work bookkeeping (the led-slot disk write etc.) — would read {@code total_ms} strictly
   * larger. This pins that the anchor is the caller-supplied announce instant: a later sample
   * yields a later total, so the ~0.8 ms bookkeeping can never silently re-inflate it.
   */
  @Test
  void alaterEmitPointWouldReadTotalLate() {
    ForgeLoop.Forged b = forged(115230955L);
    Instant slotStart = CLOCK.startOf(b.slot());
    Instant announce = slotStart.plusMillis(42);
    Instant lateEmitPoint = announce.plusNanos(800_000L); // ~0.8 ms of post-work bookkeeping later

    long atAnnounce = ProducerService.emitForged(b, CLOCK, announce);
    long atEmitPoint = ProducerService.emitForged(b, CLOCK, lateEmitPoint);

    assertTrue(
        atEmitPoint > atAnnounce,
        "the metrics-emit point reads late; the announce anchor (used by the fix) is honest");
    assertEquals(800_000L, atEmitPoint - atAnnounce, "the gap is exactly the bookkeeping delay");
  }
}
