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

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Default-off timing of the peer sync's units (owner decision 2026-11-22: instrument, then hedge
 * stragglers). Turned on by {@code -Dcardano.bean.sync.unitTimers=<file>}; off, every method
 * returns at once. Writes tab-separated rows, one per event:
 *
 * <pre>
 *   F unix_ms seq peer latency_ms blocks bytes outcome attempt      one BlockFetch attempt of a unit
 *   S unix_ms seq wait_ms hol_ms fetch_ms queued_ms header_ms holder holder_age_ms attempts ready_later hedge_on
 *                                                                  one store wait of 1 s or more
 *   H unix_ms seq copy holder_age_ms median_ms holder era epoch blocks bytes
 *                                                                 one overdue-hedge copy issued
 *   U unix_ms seq era epoch blocks first_slot                    one unit defined by the header stream
 * </pre>
 *
 * <p>The H row carries the hedge copy's unit metadata: {@code era}/{@code epoch} name the chain era
 * of the unit's first header, {@code blocks} is the unit's block count (known when the copy is
 * issued), and {@code bytes} is the unit's completed fetch bytes if any attempt has finished one
 * ({@code -1} while every attempt is still in flight — the usual overdue case, since the hedge
 * fires exactly because no attempt has finished). The duplicate copy's own bytes land on its F row,
 * so the hedge cost joins H to F by {@code seq}; the U row gives every unit's era/epoch/size even
 * when it is never hedged.
 *
 * {@code outcome} is {@code ok}, {@code short}, {@code deadline} or {@code error}. A store wait is
 * split by cause, judged on every wake of the store: {@code hol} the head unit is being fetched
 * while later units are ready (head-of-line), {@code fetch} it is being fetched and nothing later
 * is ready, {@code queued} it waits in the unit queue for a free worker (after a failure, or not
 * yet taken), {@code header} no unit for it exists yet (the header stream is behind). {@code
 * holder} is the peer of the newest attempt on the head unit and {@code holder_age_ms} how long
 * that attempt had run when the wait ended.
 *
 * <p>Thread-safe: fetch workers and the store call it concurrently; rows are written under the
 * writer's lock and flushed per row (a few rows per second at most).
 */
final class SyncUnitTimers {

  static final String PROPERTY = "cardano.bean.sync.unitTimers";

  /** A store wait shorter than this is counted in the totals but not written as a row. */
  static final long EPISODE_ROW_NANOS = 1_000_000_000L;

  /** The cause of a store wait at one wake. */
  enum Cause {
    HOL,
    FETCH,
    QUEUED,
    HEADER
  }

  private record Attempt(String peer, long startNanos, int number) {}

  /** The header stream's metadata for a unit: era/epoch of its first header and its size. */
  private record UnitMeta(String era, long epoch, int blocks) {}

  /**
   * The cardanoBlock union arm (what {@code EraHeaderPoint.eraArm} stamps) to its era name.
   * Byron splits into EBB=0/main=1; the segwit eras map one arm each. Unknown arms keep their
   * number so a future era never silently joins a past one.
   */
  static String eraName(int eraArm) {
    return switch (eraArm) {
      case 0, 1 -> "Byron";
      case 2 -> "Shelley";
      case 3 -> "Allegra";
      case 4 -> "Mary";
      case 5 -> "Alonzo";
      case 6 -> "Babbage";
      case 7 -> "Conway";
      default -> "arm" + eraArm;
    };
  }

  private final BufferedWriter out; // null: off
  private final ConcurrentHashMap<Long, Attempt> current = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Integer> attempts = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, UnitMeta> units = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Long> unitBytes = new ConcurrentHashMap<>();
  private final AtomicLong[] waitNanos = new AtomicLong[Cause.values().length];
  private final AtomicLong storeNanos = new AtomicLong();
  private final AtomicLong fetches = new AtomicLong();
  private final AtomicLong failedFetches = new AtomicLong();

  SyncUnitTimers(Path file) {
    for (int i = 0; i < waitNanos.length; i++) {
      waitNanos[i] = new AtomicLong();
    }
    if (file == null) {
      out = null;
      return;
    }
    try {
      out =
          Files.newBufferedWriter(
              file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("the unit timers could not open " + file, e);
    }
  }

  static SyncUnitTimers fromProperty() {
    String file = System.getProperty(PROPERTY);
    return new SyncUnitTimers(file == null || file.isBlank() ? null : Path.of(file));
  }

  boolean enabled() {
    return out != null;
  }

  /** A worker starts fetching unit {@code seq} from {@code peer}. */
  void fetchStart(long seq, String peer) {
    if (out == null) {
      return;
    }
    int n = attempts.merge(seq, 1, Integer::sum);
    current.put(seq, new Attempt(peer, System.nanoTime(), n));
  }

  /** The attempt on {@code seq} ended after {@code nanos}; {@code outcome} as in the class doc. */
  void fetchEnd(long seq, String peer, long nanos, int blocks, long bytes, String outcome) {
    if (out == null) {
      return;
    }
    Attempt a = current.get(seq);
    int number = a != null ? a.number() : 0;
    if (a != null && a.peer().equals(peer)) {
      current.remove(seq, a);
    }
    fetches.incrementAndGet();
    if (!"ok".equals(outcome)) {
      failedFetches.incrementAndGet();
    } else if (units.containsKey(seq)) {
      // Only the still-unstored unit keeps its byte count: a stale hedge loser's late ok must
      // not re-add an entry the store already evicted (seqs never repeat, so absence means
      // this unit drained while the duplicate was still in flight).
      unitBytes.put(seq, bytes);
    }
    row(
        "F\t"
            + System.currentTimeMillis()
            + "\t"
            + seq
            + "\t"
            + peer
            + "\t"
            + nanos / 1_000_000
            + "\t"
            + blocks
            + "\t"
            + bytes
            + "\t"
            + outcome
            + "\t"
            + number);
  }

  /**
   * The header stream defined unit {@code seq}: its first header's era/epoch, block count and
   * first slot. Written once per unit so every row type joins to era/epoch/size by {@code seq}.
   */
  void unitDefined(long seq, String era, long epoch, int blocks, long firstSlot) {
    if (out == null) {
      return;
    }
    units.put(seq, new UnitMeta(era, epoch, blocks));
    row(
        "U\t"
            + System.currentTimeMillis()
            + "\t"
            + seq
            + "\t"
            + era
            + "\t"
            + epoch
            + "\t"
            + blocks
            + "\t"
            + firstSlot);
  }

  /** The store issued overdue-hedge copy {@code copy} of head unit {@code seq}. */
  void hedged(long seq, int copy, long medianNanos) {
    if (out == null) {
      return;
    }
    Attempt a = current.get(seq);
    UnitMeta m = units.get(seq);
    Long bytes = unitBytes.get(seq);
    long now = System.nanoTime();
    row(
        "H\t"
            + System.currentTimeMillis()
            + "\t"
            + seq
            + "\t"
            + copy
            + "\t"
            + (a != null ? (now - a.startNanos()) / 1_000_000 : -1)
            + "\t"
            + medianNanos / 1_000_000
            + "\t"
            + (a != null ? a.peer() : "-")
            + "\t"
            + (m != null ? m.era() : "-")
            + "\t"
            + (m != null ? m.epoch() : -1)
            + "\t"
            + (m != null ? m.blocks() : -1)
            + "\t"
            + (bytes != null ? bytes : -1));
  }

  /** The store waited {@code nanos} for its head unit for this cause (one wake's worth). */
  void storeWait(Cause cause, long nanos) {
    if (out == null) {
      return;
    }
    waitNanos[cause.ordinal()].addAndGet(nanos);
  }

  /** The store spent {@code nanos} validating and storing a batch. */
  void storeBusy(long nanos) {
    if (out == null) {
      return;
    }
    storeNanos.addAndGet(nanos);
  }

  /**
   * The store's wait for head unit {@code headSeq} ended and {@code drained} units starting there
   * left the reorder buffer; {@code byCause} are this wait's nanos per {@link Cause}. Writes a row
   * for a wait of {@link #EPISODE_ROW_NANOS} or more.
   */
  void waitEnded(long headSeq, int drained, long[] byCause, int readyLater, boolean hedgeOn) {
    if (out == null) {
      return;
    }
    long total = 0;
    for (long n : byCause) {
      total += n;
    }
    Attempt a = current.get(headSeq);
    // The drained units are stored from here on: no later hedge can name them, so every
    // drained follower's metadata and byte count leave the maps with the head (the drain takes
    // up to 16 units per episode, not just the head).
    for (long s = headSeq; s < headSeq + drained; s++) {
      attempts.remove(s);
      units.remove(s);
      unitBytes.remove(s);
    }
    if (total < EPISODE_ROW_NANOS) {
      return;
    }
    long now = System.nanoTime();
    row(
        "S\t"
            + System.currentTimeMillis()
            + "\t"
            + headSeq
            + "\t"
            + total / 1_000_000
            + "\t"
            + byCause[Cause.HOL.ordinal()] / 1_000_000
            + "\t"
            + byCause[Cause.FETCH.ordinal()] / 1_000_000
            + "\t"
            + byCause[Cause.QUEUED.ordinal()] / 1_000_000
            + "\t"
            + byCause[Cause.HEADER.ordinal()] / 1_000_000
            + "\t"
            + (a != null ? a.peer() : "-")
            + "\t"
            + (a != null ? (now - a.startNanos()) / 1_000_000 : -1)
            + "\t"
            + (a != null ? a.number() : 0)
            + "\t"
            + readyLater
            + "\t"
            + (hedgeOn ? 1 : 0));
  }

  /**
   * The cause of the store's wait for its head unit, from the pipeline state at one wake. Pure.
   *
   * @param headAssigned the head unit has been handed to a worker and not yet deposited
   * @param headFetching a worker's attempt on the head unit is running now
   * @param readyLater units after the head are in the reorder buffer
   */
  static Cause causeOf(boolean headAssigned, boolean headFetching, int readyLater) {
    if (!headAssigned) {
      return Cause.HEADER;
    }
    if (!headFetching) {
      return Cause.QUEUED;
    }
    return readyLater > 0 ? Cause.HOL : Cause.FETCH;
  }

  /** Whether an attempt on {@code seq} is running now. */
  boolean fetching(long seq) {
    return out != null && current.containsKey(seq);
  }

  /** One summary line of the totals so far (for the sync monitor). */
  String summary() {
    return String.format(
        "[unit-timers] store busy %ds | waited hol=%ds fetch=%ds queued=%ds header=%ds | fetches"
            + " %d (%d failed)",
        storeNanos.get() / 1_000_000_000L,
        waitNanos[Cause.HOL.ordinal()].get() / 1_000_000_000L,
        waitNanos[Cause.FETCH.ordinal()].get() / 1_000_000_000L,
        waitNanos[Cause.QUEUED.ordinal()].get() / 1_000_000_000L,
        waitNanos[Cause.HEADER.ordinal()].get() / 1_000_000_000L,
        fetches.get(),
        failedFetches.get());
  }

  private void row(String line) {
    synchronized (out) {
      try {
        out.write(line);
        out.newLine();
        out.flush();
      } catch (IOException e) {
        throw new UncheckedIOException("the unit timers could not write", e);
      }
    }
  }
}
