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
package com.zw3rk.bean.network.mux;

import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

/**
 * Node-wide N2N egress instrumentation (default off): bytes per tier, lane and mini-protocol, the
 * queueing delay a chunk saw before its write started (at the mux's own priority gate and, when
 * egress is scheduled, at the node budget), and the budget's utilisation over an interval.
 *
 * <p>It exists to measure before and after the egress scheduler: with the scheduler off, the tier
 * is the connection's classification only (nothing is enforced) and the utilisation is what the
 * traffic <em>would</em> take of the reference budget; with it on, the same counters show what the
 * schedule did. Bytes include the 8-byte SDU header, as upstream's counters do.
 *
 * <p>Counters are cumulative {@link LongAdder}s; {@link #describe} reports the <em>marginal</em>
 * rate between two snapshots, never a cumulative counter as a rate. One meter is shared by every
 * N2N mux; a mux without one pays one volatile read per message.
 */
public final class EgressMeter {

  /** Tier places tracked: the five tiers and the unranked place last. */
  static final int TIERS = EgressTier.values().length + 1;

  static final int LANES = EgressLane.values().length;

  /**
   * Mini-protocols tracked by slot; anything else (incl. bean-local Leios 0x4C01..0x4C04) lands
   * in the last slot ("other"). Slots 16/17 are PerasCert/PerasVote (Wave P0.5 renumbering);
   * 18/19 stay demo Leios Notify/Fetch.
   */
  private static final int[] PROTOCOLS = {0, 2, 3, 4, 8, 10, 16, 17, 18, 19};

  private static final String[] PROTOCOL_NAMES = {
    "hs", "cs", "bf", "tx", "ka", "ps", "pcert16", "pvote17", "notify", "fetch", "other"
  };

  static final int PROTOCOL_SLOTS = PROTOCOLS.length + 1;

  /** Queue-wait bounds the over-counters count against, nanoseconds: 1 ms .. 10 s. */
  static final long[] WAIT_BOUNDS_NANOS = {
    1_000_000L, 10_000_000L, 100_000_000L, 1_000_000_000L, 10_000_000_000L
  };

  private static final String[] WAIT_BOUND_NAMES = {"1ms", "10ms", "100ms", "1s", "10s"};

  private final LongAdder[] bytes = adders(TIERS * LANES * PROTOCOL_SLOTS);

  /**
   * The written units, counted apart because their waits are not comparable: a whole message on the
   * mux's atomic (consensus) path waits once for all its SDUs, a chunk on its yielding path waits
   * per SDU.
   */
  static final int UNITS = 2;

  static final int MESSAGE = 0;
  static final int CHUNK = 1;

  private static final String[] UNIT_NAMES = {"msg", "sdu"};

  private final LongAdder[] chunks = adders(TIERS * LANES * UNITS);
  private final LongAdder[] gateWaitNanos = adders(TIERS * LANES * UNITS);
  private final LongAdder[] budgetWaitNanos = adders(TIERS * LANES * UNITS);
  private final LongAdder[] waitsOver = adders(TIERS * UNITS * WAIT_BOUNDS_NANOS.length);

  private static LongAdder[] adders(int n) {
    LongAdder[] a = new LongAdder[n];
    for (int i = 0; i < n; i++) {
      a[i] = new LongAdder();
    }
    return a;
  }

  /** The slot of a mini-protocol id. */
  static int protocolSlot(int protocolId) {
    for (int i = 0; i < PROTOCOLS.length; i++) {
      if (PROTOCOLS[i] == protocolId) {
        return i;
      }
    }
    return PROTOCOLS.length;
  }

  /** The place of a tier number: 0..4 for the tiers, the last for unranked or unknown. */
  static int tierSlot(int tierNumber) {
    return tierNumber >= 0 && tierNumber < TIERS - 1 ? tierNumber : TIERS - 1;
  }

  /**
   * One written unit (a whole message on the mux's atomic path, a chunk on its yielding path).
   *
   * @param tierNumber the connection's tier at the write ({@link EgressTier#number()} or {@link
   *     EgressTier#UNRANKED_NUMBER})
   * @param bytes on the wire, SDU headers included
   * @param gateWait nanoseconds waited at the mux's own priority gate
   * @param budgetWait nanoseconds waited at the node budget (0 when unscheduled)
   * @param wholeMessage a whole message written under one gate hold (else one SDU chunk)
   */
  public void record(
      int tierNumber,
      EgressLane lane,
      int protocolId,
      long bytes,
      long gateWait,
      long budgetWait,
      boolean wholeMessage) {
    int t = tierSlot(tierNumber);
    int l = lane.ordinal();
    int u = wholeMessage ? MESSAGE : CHUNK;
    this.bytes[(t * LANES + l) * PROTOCOL_SLOTS + protocolSlot(protocolId)].add(bytes);
    int tl = (t * LANES + l) * UNITS + u;
    chunks[tl].increment();
    if (gateWait > 0) {
      gateWaitNanos[tl].add(gateWait);
    }
    if (budgetWait > 0) {
      budgetWaitNanos[tl].add(budgetWait);
    }
    long wait = Math.max(0L, gateWait) + Math.max(0L, budgetWait);
    for (int i = 0; i < WAIT_BOUNDS_NANOS.length && wait > WAIT_BOUNDS_NANOS[i]; i++) {
      waitsOver[(t * UNITS + u) * WAIT_BOUNDS_NANOS.length + i].increment();
    }
  }

  /** The cumulative counters at {@code nowNanos}. */
  public Snapshot snapshot(long nowNanos) {
    return new Snapshot(
        nowNanos,
        sums(bytes),
        sums(chunks),
        sums(gateWaitNanos),
        sums(budgetWaitNanos),
        sums(waitsOver));
  }

  private static long[] sums(LongAdder[] a) {
    long[] s = new long[a.length];
    for (int i = 0; i < a.length; i++) {
      s[i] = a[i].sum();
    }
    return s;
  }

  /** Cumulative counters at an instant. */
  public record Snapshot(
      long atNanos,
      long[] bytes,
      long[] chunks,
      long[] gateWaitNanos,
      long[] budgetWaitNanos,
      long[] waitsOver) {

    /** Bytes for a tier slot, lane and protocol slot. */
    long bytes(int tier, int lane, int protocol) {
      return bytes[(tier * LANES + lane) * PROTOCOL_SLOTS + protocol];
    }

    /** All bytes. */
    public long totalBytes() {
      long s = 0;
      for (long b : bytes) {
        s += b;
      }
      return s;
    }

    /** Bytes of one tier (by {@link EgressTier#number()}), every lane and protocol. */
    public long tierBytes(int tierNumber) {
      int t = tierSlot(tierNumber);
      long s = 0;
      for (int l = 0; l < LANES; l++) {
        for (int p = 0; p < PROTOCOL_SLOTS; p++) {
          s += bytes(t, l, p);
        }
      }
      return s;
    }

    /** Bytes of one lane, every tier and protocol. */
    public long laneBytes(EgressLane lane) {
      long s = 0;
      for (int t = 0; t < TIERS; t++) {
        for (int p = 0; p < PROTOCOL_SLOTS; p++) {
          s += bytes(t, lane.ordinal(), p);
        }
      }
      return s;
    }

    /** Bytes of one mini-protocol id, every tier and lane. */
    public long protocolBytes(int protocolId) {
      int p = protocolSlot(protocolId);
      long s = 0;
      for (int t = 0; t < TIERS; t++) {
        for (int l = 0; l < LANES; l++) {
          s += bytes(t, l, p);
        }
      }
      return s;
    }
  }

  /**
   * One line for the interval between two snapshots: the marginal rate and utilisation of {@code
   * referenceBytesPerSec} (the configured budget, enforced or not), then per tier the bytes and,
   * for whole messages ({@code msg}) and SDU chunks ({@code sdu}) apart, the units written, their
   * mean queueing delay at the gate and at the budget, and how many waited over each bound; then
   * bytes per lane and per mini-protocol. Tiers, units, lanes and protocols with nothing in the
   * interval are left out.
   */
  public static String describe(Snapshot prev, Snapshot cur, double referenceBytesPerSec) {
    double secs = Math.max(1e-9, (cur.atNanos - prev.atNanos) / 1e9);
    long total = cur.totalBytes() - prev.totalBytes();
    StringBuilder sb = new StringBuilder(256);
    sb.append(
        String.format(
            Locale.ROOT,
            "egress interval=%.0fs bytes=%d rate=%.2fMb/s",
            secs,
            total,
            total * 8 / secs / 1e6));
    if (referenceBytesPerSec > 0) {
      sb.append(
          String.format(Locale.ROOT, " util=%.1f%%", 100.0 * total / secs / referenceBytesPerSec));
    }
    for (int t = 0; t < TIERS; t++) {
      long tb = 0;
      for (int l = 0; l < LANES; l++) {
        for (int p = 0; p < PROTOCOL_SLOTS; p++) {
          tb += cur.bytes(t, l, p) - prev.bytes(t, l, p);
        }
      }
      StringBuilder unitsText = new StringBuilder();
      for (int u = 0; u < UNITS; u++) {
        long ch = 0;
        long gw = 0;
        long bw = 0;
        for (int l = 0; l < LANES; l++) {
          int k = (t * LANES + l) * UNITS + u;
          ch += cur.chunks[k] - prev.chunks[k];
          gw += cur.gateWaitNanos[k] - prev.gateWaitNanos[k];
          bw += cur.budgetWaitNanos[k] - prev.budgetWaitNanos[k];
        }
        if (ch == 0) {
          continue;
        }
        unitsText
            .append(' ')
            .append(UNIT_NAMES[u])
            .append("{n=")
            .append(ch)
            .append(String.format(Locale.ROOT, " gate=%.2fms", gw / 1e6 / ch))
            .append(String.format(Locale.ROOT, " budget=%.2fms", bw / 1e6 / ch))
            .append(" over");
        for (int i = 0; i < WAIT_BOUNDS_NANOS.length; i++) {
          int k = (t * UNITS + u) * WAIT_BOUNDS_NANOS.length + i;
          unitsText
              .append(i == 0 ? "[" : ",")
              .append(WAIT_BOUND_NAMES[i])
              .append(':')
              .append(cur.waitsOver[k] - prev.waitsOver[k]);
        }
        unitsText.append("]}");
      }
      if (unitsText.length() == 0) {
        continue;
      }
      String name = t == TIERS - 1 ? "unranked" : EgressTier.ofNumber(t).label();
      sb.append(' ').append(name).append("={b=").append(tb).append(unitsText).append('}');
    }
    sb.append(" lanes={");
    boolean first = true;
    for (EgressLane lane : EgressLane.values()) {
      long lb = cur.laneBytes(lane) - prev.laneBytes(lane);
      if (lb > 0) {
        sb.append(first ? "" : ",").append(lane.name().toLowerCase(Locale.ROOT)).append(':');
        sb.append(lb);
        first = false;
      }
    }
    sb.append("} protocols={");
    first = true;
    for (int p = 0; p < PROTOCOL_SLOTS; p++) {
      long pb = 0;
      for (int t = 0; t < TIERS; t++) {
        for (int l = 0; l < LANES; l++) {
          pb += cur.bytes(t, l, p) - prev.bytes(t, l, p);
        }
      }
      if (pb > 0) {
        sb.append(first ? "" : ",").append(PROTOCOL_NAMES[p]).append(':').append(pb);
        first = false;
      }
    }
    return sb.append('}').toString();
  }
}
