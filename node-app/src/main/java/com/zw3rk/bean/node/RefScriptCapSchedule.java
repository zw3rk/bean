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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import com.zw3rk.bean.node.leios.EnactedParamHistory;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;

/**
 * DIJKSTRA-PP31-FROMGENESIS — Dijkstra's two governed reference-script caps <b>per epoch</b>: the
 * {@code dijkstra-genesis.json} values, overlaid with every enacted {@code ParameterChange} that
 * touches update key 34 ({@code maxRefScriptSizePerBlock}, served index 31) or 35 ({@code
 * maxRefScriptSizePerTx}, index 32). Both are {@code Word32} (cardano-ledger {@code a8202cd7f3},
 * {@code Dijkstra/PParams.hs:192-195, 661-686}).
 *
 * <p>A snapshot boot decodes both from the served Dijkstra array ({@code SnapshotLoader}). A
 * from-genesis boot has no such array: its mempool runs on the shelley-genesis scalars, so the
 * forge's per-block budget and the per-transaction admission cap fell back to Conway's constants (1
 * MiB and 200 KiB) whatever the network declared or later enacted. This schedule is that boot's
 * source, fed like {@link com.zw3rk.bean.node.leios.LeiosParamsSchedule} (the EB caps, keys
 * 40–48) from the RATIFY monitor's enacted updates, keyed by the entering epoch; the same boundary
 * rule applies (enactment happens only at an epoch boundary, so a value is in force from the first
 * slot of the entering epoch). A re-crossing replaces its epoch's entry.
 *
 * <p>Thread-safe: the follow thread enacts; the mempool reads the parameter set it is handed.
 */
public final class RefScriptCapSchedule {

  /** The two caps; {@code -1} is unset. Both are {@code Word32} on the wire. */
  public record Caps(long perBlock, long perTx) {}

  private final Caps genesis;

  /** What every enactment folds onto: the genesis caps, until {@link #seedBase}. */
  private Caps base;

  /** The epoch {@link #base} is in force for ({@code -1}: the genesis, no snapshot base). */
  private long baseEpoch = -1;

  /** Entering epoch → the enacted {@code protocol_param_update} maps, in enactment order. */
  private final TreeMap<Long, List<byte[]>> enacted = new TreeMap<>();

  /** Entering epoch → the caps in force from that epoch (derived from the above). */
  private TreeMap<Long, Caps> inForce = new TreeMap<>();

  /** Bound by {@link #mempoolSink} so {@link #discardAfter} restores the mempool's caps. */
  private LongConsumer mempoolRollback;

  /**
   * @param perBlock the genesis {@code maxRefScriptSizePerBlock}, or {@code -1} when unset
   * @param perTx the genesis {@code maxRefScriptSizePerTx}, or {@code -1} when unset
   */
  public RefScriptCapSchedule(long perBlock, long perTx) {
    this.genesis = new Caps(perBlock, perTx);
    this.base = genesis;
  }

  /** The schedule a {@code dijkstra-genesis.json} starts. */
  public static RefScriptCapSchedule of(DijkstraGenesis genesis) {
    return new RefScriptCapSchedule(
        genesis.maxRefScriptSizePerBlock(), genesis.maxRefScriptSizePerTx());
  }

  /** {@code base} with the genesis caps, before any enactment. */
  public synchronized ProtocolParams applyGenesis(ProtocolParams base) {
    return base.withRefScriptCaps(genesis.perTx(), genesis.perBlock());
  }

  /** {@code base} with the caps in force during {@code epoch}. */
  public synchronized ProtocolParams applyTo(ProtocolParams base, long epoch) {
    Map.Entry<Long, Caps> e = inForce.floorEntry(epoch);
    Caps c = e == null ? this.base : e.getValue();
    return base.withRefScriptCaps(c.perTx(), c.perBlock());
  }

  /**
   * PARAM-RESTORE: the schedule as one line for the boot log, the genesis caps first and then every
   * epoch whose entry changes them, e.g. {@code {genesis: perBlock=1,perTx=2, 24: perBlock=3,...}}.
   */
  public synchronized String describe() {
    StringBuilder out = new StringBuilder("{genesis: ").append(show(genesis));
    if (baseEpoch >= 0) {
      out.append(", snapshot@").append(baseEpoch).append(": ").append(show(base));
    }
    for (Map.Entry<Long, Caps> e : inForce.entrySet()) {
      out.append(", ").append(e.getKey()).append(": ").append(show(e.getValue()));
    }
    return out.append('}').toString();
  }

  /** The epochs with an entry of their own (an enactment that changed the caps). */
  public synchronized List<Long> changeEpochs() {
    return List.copyOf(inForce.keySet());
  }

  private static String show(Caps c) {
    return "perBlock=" + c.perBlock() + ",perTx=" + c.perTx();
  }

  /**
   * Record the {@code ParameterChange} updates enacted entering {@code epoch}; keys other than 34
   * and 35 are ignored here. An empty list clears the epoch (a re-crossing that enacts nothing).
   */
  public synchronized void enact(long epoch, List<byte[]> protocolParamUpdates) {
    // Fold into a candidate first (as LeiosParamsSchedule.enact): an update that does not decode
    // leaves the stored lists and the caps in force as they were.
    TreeMap<Long, List<byte[]>> candidate = new TreeMap<>(enacted);
    if (protocolParamUpdates.isEmpty()) {
      candidate.remove(epoch);
    } else {
      candidate.put(epoch, List.copyOf(protocolParamUpdates));
    }
    install(candidate, base, baseEpoch);
  }

  /**
   * Fold {@code candidate} over {@code newBase} (entries at or below {@code newBaseEpoch} are
   * already in it) and, only if every update decodes, make all of it the schedule's state.
   */
  private void install(TreeMap<Long, List<byte[]>> candidate, Caps newBase, long newBaseEpoch) {
    TreeMap<Long, Caps> next = new TreeMap<>();
    Caps p = newBase;
    for (Map.Entry<Long, List<byte[]>> e : candidate.entrySet()) {
      if (e.getKey() <= newBaseEpoch) {
        continue;
      }
      Caps q = p;
      for (byte[] update : e.getValue()) {
        q = applyUpdate(q, update);
      }
      if (!q.equals(p)) {
        next.put(e.getKey(), q);
        p = q;
      }
    }
    enacted.clear();
    enacted.putAll(candidate);
    inForce = next;
    base = newBase;
    baseEpoch = newBaseEpoch;
  }

  /**
   * PARAM-RESTORE: start from the caps a snapshot's array carried for {@code epoch} instead of the
   * genesis file; enactments after {@code epoch} fold onto them. A cap outside {@code -1} (unset)
   * or {@code Word32} is refused and the schedule is left as it was.
   */
  public synchronized void seedBase(long epoch, Caps snapshotCaps) {
    for (long cap : new long[] {snapshotCaps.perBlock(), snapshotCaps.perTx()}) {
      if (cap < -1 || cap > 0xFFFF_FFFFL) {
        throw new IllegalArgumentException("a reference-script cap outside -1 / Word32: " + cap);
      }
    }
    install(new TreeMap<>(enacted), snapshotCaps, epoch);
  }

  /** Whether {@link #restore} of {@code history} would succeed; changes nothing. */
  public synchronized void checkRestore(EnactedParamHistory history) {
    TreeMap<Long, Caps> scratch = new TreeMap<>();
    Caps p = base;
    for (Map.Entry<Long, List<byte[]>> e : history.entries().entrySet()) {
      if (e.getKey() <= baseEpoch) {
        continue;
      }
      for (byte[] update : e.getValue()) {
        p = applyUpdate(p, update);
      }
      scratch.put(e.getKey(), p);
    }
  }

  /** PARAM-RESTORE: replace the enacted history with a checkpoint's. Atomic, as {@link #enact}. */
  public synchronized void restore(EnactedParamHistory history) {
    install(new TreeMap<>(history.entries()), base, baseEpoch);
  }

  /** The enacted history at or below {@code epoch}: what a checkpoint settled at it may keep. */
  public synchronized EnactedParamHistory snapshotHistory(long epoch) {
    return EnactedParamHistory.of(enacted).upTo(epoch);
  }

  /**
   * PARAM-RESTORE: a rollback to a point in {@code epoch} undoes every boundary after it; drops the
   * entries above {@code epoch}. The re-crossing, if any, enacts again (replacing).
   */
  public void discardAfter(long epoch) {
    LongConsumer hook;
    synchronized (this) {
      if (enacted.isEmpty() || enacted.lastKey() <= epoch) {
        return;
      }
      install(new TreeMap<>(enacted.headMap(epoch, true)), base, baseEpoch);
      hook = this.mempoolRollback;
    }
    if (hook != null) {
      hook.accept(epoch);
    }
  }

  /**
   * The RATIFY monitor's enacted-updates sink for a from-genesis boot: the updates go to this
   * schedule, and the mempool — armed from genesis with {@code base} — takes the caps in force for
   * the entering epoch. The mempool is only touched when they change: a new parameter set forces
   * its next revalidation onto the full-rebuild path.
   */
  public BiConsumer<Long, List<byte[]>> mempoolSink(Mempool mempool, ProtocolParams base) {
    ProtocolParams[] last = {applyGenesis(base)};
    synchronized (this) {
      this.mempoolRollback =
          epoch -> {
            ProtocolParams now = applyTo(base, epoch);
            if (!now.equals(last[0])) {
              mempool.setProtocolParams(now);
              last[0] = now;
            }
          };
    }
    return (epoch, updates) -> {
      enact(epoch, updates);
      ProtocolParams now = applyTo(base, epoch);
      if (!now.equals(last[0])) {
        mempool.setProtocolParams(now);
        last[0] = now;
      }
    };
  }

  /**
   * Keys 34/35 are {@code Word32} on the wire (the class doc): a wider value is refused, like
   * {@link #seedBase}. Without this a {@code 2^64-1} reads as {@code -1} and installs the UNSET
   * sentinel, silently disabling the governed cap.
   */
  private static long readWord32Cap(CborReader r) {
    long v = r.readUInt();
    if (v < 0 || v > 0xFFFF_FFFFL) {
      throw new IllegalArgumentException(
          "a reference-script cap outside Word32: " + Long.toUnsignedString(v));
    }
    return v;
  }

  private static Caps applyUpdate(Caps c, byte[] protocolParamUpdate) {
    long perBlock = c.perBlock();
    long perTx = c.perTx();
    CborReader r = new CborReader(MemorySegment.ofArray(protocolParamUpdate));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (key == 34) {
        perBlock = readWord32Cap(r);
      } else if (key == 35) {
        perTx = readWord32Cap(r);
      } else {
        r.skipValue();
      }
    }
    return new Caps(perBlock, perTx);
  }
}
