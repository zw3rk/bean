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
package com.zw3rk.bean.network.protocols.leios.demo;

import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The <b>closure-defer probe</b> (default off): one {@code ⏱️ closure-defer} line per bare {@code
 * BlockOffer} whose closure resolves, so the bare-offer defer ({@code
 * cardano.bean.leios.closure.deferMillis}, {@link LeiosClosurePuller#DEFER_MILLIS}) can be measured
 * instead of guessed. Per EB it records the {@code BlockTxsOffer} arrival relative to the defer
 * ({@code beat}), which path won, and the wall-clock closure latency.
 *
 * <p>Switched on with {@code -D}{@value #PROPERTY}{@code =true}. Off, every hook is a volatile read
 * plus a null check — no allocation, nothing on the hot path. It changes no decision: the hooks only
 * observe entry points that already exist.
 *
 * <p>Bounded: at most {@value #MAX_TRACKED} in-flight EBs; beyond that, entries older than {@value
 * #STALE_MILLIS} ms are purged and a still-full map drops the new offer (a missed line, never a
 * missed closure).
 */
public final class ClosureDeferProbe {

  /** The switch; default false. */
  public static final String PROPERTY = "cardano.bean.leios.closure.deferProbe";

  private static final System.Logger LOG = System.getLogger(ClosureDeferProbe.class.getName());

  /** In-flight EB cap — EBs arrive at RB rate, so this is orders of magnitude of slack. */
  static final int MAX_TRACKED = 4_096;

  /** Entries older than this without a resolution are stale (a full ladder is ~34 s). */
  static final long STALE_MILLIS = 10 * 60_000L;

  private static volatile boolean enabled = Boolean.getBoolean(PROPERTY);
  private static volatile Consumer<String> sink = line -> LOG.log(System.Logger.Level.INFO, line);
  private static volatile LongSupplier clock = System::currentTimeMillis;

  private record Entry(long offerMillis, long deferMillis, long txsMillis) {
    Entry withTxs(long now) {
      return new Entry(offerMillis, deferMillis, now);
    }
  }

  private static final ConcurrentHashMap<DemoPoint, Entry> pending = new ConcurrentHashMap<>();

  private ClosureDeferProbe() {}

  /** Override the switch (tests); production reads {@link #PROPERTY} once at class load. */
  public static void setEnabled(boolean on) {
    enabled = on;
  }

  /** Override the line sink (tests). */
  public static void setSink(Consumer<String> sink) {
    ClosureDeferProbe.sink = sink;
  }

  /** Override the wall clock (tests). */
  public static void setClock(LongSupplier clock) {
    ClosureDeferProbe.clock = clock;
  }

  /** Drop all in-flight entries (tests). */
  static void reset() {
    pending.clear();
  }

  /** A bare {@code BlockOffer} arrived: the defer starts now. Keeps the first sight on re-offer. */
  public static void noteOffer(DemoPoint point, long deferMillis) {
    if (!enabled || point == null) {
      return;
    }
    long now = clock.getAsLong();
    if (pending.size() >= MAX_TRACKED) {
      purge(now);
    }
    pending.putIfAbsent(point, new Entry(now, deferMillis, -1));
  }

  /** A {@code BlockTxsOffer} arrived for a pending bare offer. Keeps the first arrival. */
  public static void noteTxsOffer(DemoPoint point) {
    if (!enabled || point == null) {
      return;
    }
    long now = clock.getAsLong();
    pending.computeIfPresent(point, (p, e) -> e.txsMillis < 0 ? e.withTxs(now) : e);
  }

  /** The closure resolved via {@code path} (the vote-ledger acquisition label). */
  public static void noteAcquired(DemoPoint point, String path) {
    if (!enabled || point == null) {
      return;
    }
    Entry e = pending.remove(point);
    if (e == null) {
      return;
    }
    emit(point, e, path, clock.getAsLong() - e.offerMillis);
  }

  /** The ladder gave up without the closure. */
  public static void noteExhausted(DemoPoint point) {
    if (!enabled || point == null) {
      return;
    }
    Entry e = pending.remove(point);
    if (e == null) {
      return;
    }
    emit(point, e, "EXHAUSTED", -1);
  }

  private static void emit(DemoPoint point, Entry e, String winner, long closureDeltaMillis) {
    String txsDelta = e.txsMillis < 0 ? "n/a" : Long.toString(e.txsMillis - e.offerMillis);
    String beat =
        e.txsMillis < 0 ? "false" : Boolean.toString(e.txsMillis - e.offerMillis <= e.deferMillis);
    String closureDelta = closureDeltaMillis < 0 ? "n/a" : Long.toString(closureDeltaMillis);
    sink.accept(
        "⏱️ closure-defer eb="
            + hex12(point)
            + " slot="
            + point.slot()
            + " txs_d_ms="
            + txsDelta
            + " defer_ms="
            + e.deferMillis
            + " beat="
            + beat
            + " winner="
            + winner
            + " closure_d_ms="
            + closureDelta);
  }

  private static void purge(long now) {
    for (Map.Entry<DemoPoint, Entry> en : pending.entrySet()) {
      if (now - en.getValue().offerMillis > STALE_MILLIS) {
        pending.remove(en.getKey(), en.getValue());
      }
    }
  }

  private static String hex12(DemoPoint point) {
    String hex = HexFormat.of().formatHex(point.ebHash());
    return hex.substring(0, Math.min(12, hex.length()));
  }
}
