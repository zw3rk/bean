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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Keeps every conceded EB closure alive as a <b>repairable</b> fault: re-fetches it in the
 * background and, the first time one comes back, asks for a refold.
 *
 * <p><b>Why.</b> Before 2026-08-26 a body-only fold was terminal. The closure for EB {@code
 * 9db9c96f625f} was conceded at cert slot 1581015, {@code closureGapSuspension()} latched, and
 * nothing in-process ever asked for that closure again — even though the very same upstream served
 * it minutes later. bean followed and forged for a full day with a σ the network disagreed with (59
 * consecutive orphaned forges) until a human noticed and ran a from-genesis rebuild.
 *
 * <h2>One recovery, one refold</h2>
 *
 * The UTxO overlay has no value-undo ({@code SnapshotUtxoLsm.realignTo} is pointer-only), so a
 * taint cannot be surgically removed — repair means re-folding the chain with the closure present.
 * That single rebuild repairs <em>every</em> outstanding taint at once, so only the FIRST recovery
 * requests one; asking again per entry would rebuild repeatedly for no gain.
 *
 * <p>Everything here is contained: a fetcher or refold callback that throws is treated as a failed
 * attempt and the entry stays queued. Losing a fault silently is the one outcome this class exists
 * to prevent.
 */
public final class LeiosClosureRepair
    implements EbFoldingBlockSink.ClosureRepairQueue, AutoCloseable {

  private static final System.Logger LOG = System.getLogger(LeiosClosureRepair.class.getName());

  /** Default gap between background repair sweeps. */
  public static final long DEFAULT_RETRY_INTERVAL_MILLIS = 60_000;

  /** Return true only when the refold request has been durably recorded. */
  @FunctionalInterface
  public interface RefoldRequest {
    boolean refoldNeeded(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint);
  }

  /** One conceded closure, keyed by its full identity (announce slot AND announced EB hash). */
  private record Fault(long announceSlot, String ebHashHex, byte[] ebHash, LedgerPoint certPoint) {
    String key() {
      return announceSlot + ":" + ebHashHex;
    }
  }

  private final EbFoldingBlockSink.ClosureFetcher fetcher;
  private final RefoldRequest refold;
  private final long retryIntervalMillis;
  private final Map<String, Fault> pending = new ConcurrentHashMap<>();
  private final AtomicLong recovered = new AtomicLong();
  private final AtomicBoolean refoldRequested = new AtomicBoolean();
  private volatile Thread worker;
  private volatile boolean closed;

  public LeiosClosureRepair(EbFoldingBlockSink.ClosureFetcher fetcher, RefoldRequest refold) {
    this(fetcher, refold, DEFAULT_RETRY_INTERVAL_MILLIS);
  }

  public LeiosClosureRepair(
      EbFoldingBlockSink.ClosureFetcher fetcher, RefoldRequest refold, long retryIntervalMillis) {
    this.fetcher = fetcher;
    this.refold = refold;
    this.retryIntervalMillis = Math.max(1_000L, retryIntervalMillis);
  }

  @Override
  public void conceded(long announceSlot, byte[] ebHash, LedgerPoint certifyingPoint) {
    if (ebHash == null) {
      return;
    }
    byte[] copy = ebHash.clone();
    Fault fault = new Fault(announceSlot, HexFormat.of().formatHex(copy), copy, certifyingPoint);
    // The UTxO and σ sinks concede the SAME certified EB — one fault, not two.
    if (pending.putIfAbsent(fault.key(), fault) == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios closure REPAIR QUEUED: EB %s (announce slot %d) folded body-only. Retrying"
                  + " every %d ms across every closure source; the ledger stays diverged for this"
                  + " EB until a refold.",
              shortHex(copy), announceSlot, retryIntervalMillis));
    }
  }

  @Override
  public void discardAbove(long slot) {
    // AD41: a rollback unwound the body-only fold of every fault certified above {@code slot}.
    pending.values().removeIf(f -> f.certPoint() != null && f.certPoint().slot() > slot);
  }

  /**
   * Start the background sweep. Idempotent; stops with {@link #close()} or when {@code running}.
   */
  public void start(BooleanSupplier running) {
    if (worker != null || closed) {
      return;
    }
    worker =
        Thread.ofVirtual()
            .name("leios-closure-repair")
            // WS78: node-wide: an unhandled failure halts.
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .start(
                () -> {
                  while (!closed && running.getAsBoolean()) {
                    try {
                      Thread.sleep(retryIntervalMillis);
                    } catch (InterruptedException stopped) {
                      Thread.currentThread().interrupt();
                      return;
                    }
                    runOnce();
                  }
                });
  }

  /** One sweep over every outstanding fault. Never throws. */
  public void runOnce() {
    for (Fault fault : pending.values()) {
      if (closed) {
        return;
      }
      boolean got;
      try {
        got = fetcher.fetch(fault.announceSlot(), fault.ebHash(), fault.certPoint());
      } catch (RuntimeException fetcherBug) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚠️ Leios closure repair fetcher threw (entry stays queued): " + fetcherBug);
        continue;
      }
      if (!got) {
        continue;
      }
      if (!requestRefoldOnce(fault) || !pending.remove(fault.key(), fault)) {
        continue;
      }
      recovered.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios closure RECOVERED: EB %s (announce slot %d) is obtainable again. The local"
                  + " ledger still carries the body-only fold from cert block %s, so it needs a"
                  + " refold to converge.",
              shortHex(fault.ebHash()),
              fault.announceSlot(),
              fault.certPoint() == null ? "?" : shortHex(fault.certPoint().hash())));
    }
  }

  private synchronized boolean requestRefoldOnce(Fault fault) {
    // Serialize requests, but latch success only after the durable write completes.
    if (refoldRequested.get()) {
      return true;
    }
    try {
      if (refold.refoldNeeded(fault.announceSlot(), fault.ebHash(), fault.certPoint())) {
        refoldRequested.set(true);
        return true;
      }
    } catch (RuntimeException refoldBug) {
      LOG.log(
          System.Logger.Level.ERROR,
          "⚠️ Leios refold request threw (entry stays queued): " + refoldBug);
    }
    return false;
  }

  /** Faults still awaiting their closure or a durable refold request. */
  public int pending() {
    return pending.size();
  }

  /** Closures recovered with a durable refold request in place. */
  public int recovered() {
    return (int) recovered.get();
  }

  /** Whether a refold has already been asked for. */
  public boolean refoldRequested() {
    return refoldRequested.get();
  }

  /** A fragment for the periodic Leios status line; empty when there is nothing to repair. */
  public String statusLine() {
    int outstanding = pending.size();
    long done = recovered.get();
    if (outstanding == 0 && done == 0) {
      return "";
    }
    return " | closure-repair: pending="
        + outstanding
        + " recovered="
        + done
        + (refoldRequested.get() ? " REFOLD-REQUESTED" : "");
  }

  @Override
  public void close() {
    closed = true;
    Thread t = worker;
    if (t != null) {
      t.interrupt();
    }
  }

  private static String shortHex(byte[] bytes) {
    if (bytes == null) {
      return "?";
    }
    String hex = HexFormat.of().formatHex(bytes);
    return hex.length() <= 12 ? hex : hex.substring(0, 12);
  }
}
