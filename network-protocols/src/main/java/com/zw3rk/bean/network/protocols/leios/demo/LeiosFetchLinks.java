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

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;

/**
 * Long-lived LeiosFetch channels, one per ring peer, that a closure pull may reuse instead of
 * dialling a fresh connection.
 *
 * <p><b>Why (rc-2026w44).</b> The upstream egress scheduler ({@code ON@2f1c154f}, on by default at
 * 250 Mb/s) ranks a connection by its standing and its credit: local root, partner, big-ledger
 * pool, stranger, rest ({@code PoolAllowances.rankFor}). A stranger's own bucket opens only {@code
 * esStrangerLock} = 887 s after its connection started ({@code mkEgressRule}: "a reconnection
 * starts the wait over"); until then the connection is in <em>rest</em>, served only from budget
 * the tiers above leave idle. bean dialled a fresh connection for every closure pull, so under load
 * every pull waited at the bottom. The {@link LeiosOfferIntake} links are already open to every
 * ring peer for hours, kept alive every 15 s, and LeiosNotify and keep-alive are never charged, so
 * past 887 s each one holds stranger credit. This class lets a closure pull use that connection's
 * LeiosFetch channel (mux 19).
 *
 * <p><b>Why not partner.</b> Partner needs a {@code Duplex} connection that the upstream governor
 * has held as a hot upstream peer for {@code esTenureThreshold} and that is hot from our side
 * ({@code Diffusion.hs standingOf}). An intake link handshakes {@code initiatorOnly=true} and
 * serves nothing; declaring duplex without serving would let upstream start its own ChainSync and
 * BlockFetch on the link and fail. Only the standing EB connection is duplex ({@code
 * cardano.bean.leios.eb.serveUpstream}); its on-offer pulls already run on it. Stranger with credit
 * is therefore the best tier an intake link reaches; the pool tier needs a big-ledger pool relay
 * registered at our IP, an ops matter.
 *
 * <p><b>When a link is used.</b> Only for a peer that offered the COMPLETE closure of the point
 * ({@link LeiosOfferBook#hasOfferedClosure}). Upstream throws on a request for an EB or tx it does
 * not hold, and that exception ends the whole connection, notify stream included, and restarts its
 * 887 s lock. A closure offer means the peer holds both, so the request is valid. Blind and
 * body-only pulls keep the fresh dial, whose failure costs nothing but itself.
 *
 * <p><b>Bounds.</b> One pull at a time per link; a busy link is not waited for, the pull dials
 * fresh as before. The intake's notify stream rides another mini-protocol on the same mux and its
 * own thread, so a pull never holds it up beyond sharing the TCP connection. A link whose request
 * went unanswered (reply timeout) is out of step and is not lent again until {@link #healMillis}
 * later, when any late reply is drained; one that closed is never lent again.
 *
 * <p><b>Fallback.</b> A link pull that does not complete the closure, for any reason other than the
 * caller stopping it, is followed at once by the fresh dial, so a link can only add a chance, never
 * take one away. {@code -D}{@value #REUSE_PROPERTY}{@code =false} restores the old behaviour
 * exactly: no link is registered and every pull dials fresh.
 */
public final class LeiosFetchLinks {

  private static final System.Logger LOG = System.getLogger(LeiosFetchLinks.class.getName());

  /**
   * The override (default {@code true}). {@code false} registers no link, opens no mux 19 channel
   * on an intake, and sends every closure pull over a fresh dial, as before rc-2026w44.
   */
  public static final String REUSE_PROPERTY = "cardano.bean.leios.closure.reuseLinks";

  /**
   * How long an out-of-step link rests before its late replies are drained and it is lent again.
   */
  static final long DEFAULT_HEAL_MILLIS = 30_000;

  /** Per-item wait while draining a healing link's late replies. */
  private static final long DRAIN_ITEM_NANOS = 1_000_000L;

  /** Whether {@code value} (the property) leaves reuse on: anything but {@code false}. */
  public static boolean reuseEnabled(String value) {
    return value == null || !"false".equalsIgnoreCase(value.trim());
  }

  /** {@link #reuseEnabled(String)} of the system property. */
  public static boolean reuseEnabled() {
    return reuseEnabled(System.getProperty(REUSE_PROPERTY));
  }

  /** The fresh-dial fetch a link falls back to; the same never-throw contract. */
  @FunctionalInterface
  public interface FreshFetch {
    ClosureFetchOutcome fetch(
        LeiosClosureSource source,
        DemoPoint point,
        long replyTimeoutNanos,
        Consumer<AutoCloseable> connection);
  }

  /** One registered LeiosFetch channel on a live intake connection. */
  public static final class Link {
    final LeiosClosureSource source;
    final MuxChannel fetch;
    final long connectedNanos;
    private final AtomicBoolean busy = new AtomicBoolean();

    /** Set by the holder; read by the next borrower after it wins {@link #busy}. */
    private volatile long outOfStepSinceNanos;

    private volatile boolean outOfStep;

    Link(LeiosClosureSource source, MuxChannel fetch, long connectedNanos) {
      this.source = source;
      this.fetch = fetch;
      this.connectedNanos = connectedNanos;
    }

    /** The connection's age now, in ms. */
    long ageMillis(long nowNanos) {
      return (nowNanos - connectedNanos) / 1_000_000L;
    }

    /** Whether the link is out of step (tests). */
    boolean outOfStep() {
      return outOfStep;
    }
  }

  private final ConcurrentHashMap<LeiosClosureSource, Link> bySource = new ConcurrentHashMap<>();
  private final long healMillis;
  private final LongSupplier nanoTime;
  private final AtomicLong linkPulls = new AtomicLong();
  private final AtomicLong linkHeld = new AtomicLong();
  private final AtomicLong busyMisses = new AtomicLong();
  private final AtomicLong fallbacks = new AtomicLong();
  private final AtomicLong outOfStepCount = new AtomicLong();

  /** Production links: 30 s heal, the system clock. */
  public LeiosFetchLinks() {
    this(DEFAULT_HEAL_MILLIS, System::nanoTime);
  }

  /** Explicit heal time and clock (tests). */
  LeiosFetchLinks(long healMillis, LongSupplier nanoTime) {
    this.healMillis = healMillis;
    this.nanoTime = nanoTime;
  }

  /**
   * An intake connection to {@code source} is up and its LeiosFetch channel is {@code fetch}; it
   * was dialled at {@code connectedNanos} ({@link System#nanoTime()}). Replaces an older link to
   * the same peer. Returns the handle the intake passes to {@link #unregister} when it ends.
   */
  public Link register(LeiosClosureSource source, MuxChannel fetch, long connectedNanos) {
    Link link = new Link(source, fetch, connectedNanos);
    bySource.put(source, link);
    return link;
  }

  /** The intake connection behind {@code link} ended; a newer link to the same peer is kept. */
  public void unregister(Link link) {
    if (link != null) {
      bySource.remove(link.source, link);
    }
  }

  /** The live link to {@code source}, or {@code null} (tests/ops). */
  Link linkFor(LeiosClosureSource source) {
    return bySource.get(source);
  }

  /**
   * Fetch {@code point}'s closure from {@code source}: over its long-lived link when the peer
   * offered the complete closure and the link is free and in step, else (or after a link pull that
   * fell short) over {@code fresh}. Never throws.
   */
  public ClosureFetchOutcome fetch(
      LeiosClosureSource source,
      DemoPoint point,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      Consumer<AutoCloseable> connection,
      WireGeneration wire,
      LongUnaryOperator maxEbTxsSizeAt,
      LeiosOfferBook book,
      FreshFetch fresh) {
    if (book != null && !store.hasTxs(point) && book.hasOfferedClosure(point, source)) {
      Link link = tryBorrow(source);
      if (link != null) {
        AtomicBoolean cancelled = new AtomicBoolean();
        ClosureFetchOutcome outcome =
            onLink(
                link, point, store, replyTimeoutNanos, connection, cancelled, wire, maxEbTxsSizeAt);
        if (outcome.held() || cancelled.get() || store.hasTxs(point)) {
          return outcome;
        }
        fallbacks.incrementAndGet(); // the link fell short: dial fresh, as before
        ClosurePullTimers.Pull pull = ClosurePullTimers.current();
        if (pull != null) {
          pull.fellBack(ClosurePullTimers.Conn.LINK);
        }
      }
    }
    return fresh.fetch(source, point, replyTimeoutNanos, connection);
  }

  /** Lend {@code source}'s link if it exists, is open, free, and in step (healing it if due). */
  Link tryBorrow(LeiosClosureSource source) {
    Link link = bySource.get(source);
    if (link == null || link.fetch.isClosed()) {
      return null;
    }
    if (!link.busy.compareAndSet(false, true)) {
      busyMisses.incrementAndGet();
      return null;
    }
    if (link.outOfStep) {
      if ((nanoTime.getAsLong() - link.outOfStepSinceNanos) / 1_000_000L < healMillis) {
        link.busy.set(false);
        return null;
      }
      int drained = drain(link.fetch);
      if (link.fetch.isClosed()) {
        link.busy.set(false);
        return null;
      }
      link.outOfStep = false;
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 fetch link "
              + source
              + " back in step after "
              + healMillis
              + " ms ("
              + drained
              + " late repl"
              + (drained == 1 ? "y" : "ies")
              + " drained)");
    }
    return link;
  }

  /** Read and drop every complete item already buffered on {@code fetch}. */
  private static int drain(MuxChannel fetch) {
    int drained = 0;
    while (true) {
      try {
        fetch.receiveItem(DRAIN_ITEM_NANOS);
        drained++;
      } catch (MuxException nothingLeftOrClosed) {
        return drained;
      }
    }
  }

  private ClosureFetchOutcome onLink(
      Link link,
      DemoPoint point,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      Consumer<AutoCloseable> connection,
      AtomicBoolean cancelled,
      WireGeneration wire,
      LongUnaryOperator maxEbTxsSizeAt) {
    linkPulls.incrementAndGet();
    LeiosEbFollower.PullControl control =
        new LeiosEbFollower.PullControl(() -> cancelled.get() || store.hasTxs(point));
    String label = link.source.host() + ":" + link.source.port();
    boolean inStep = false;
    ClosureFetchOutcome outcome;
    try {
      // A race that is won elsewhere "closes" this attempt: for a shared link that means stop at
      // the next request, never close the connection the intake lives on.
      connection.accept(() -> cancelled.set(true));
    } catch (RuntimeException sinkBug) {
      // best effort — the pull proceeds, it just cannot be stopped early
    }
    ClosurePullTimers.Pull pull = ClosurePullTimers.current();
    if (pull != null) {
      pull.connection(ClosurePullTimers.Conn.LINK, link.ageMillis(nanoTime.getAsLong()), 0);
    }
    try {
      outcome =
          LeiosEbFollower.fetchClosureOnChannel(
              link.fetch, label, point, store, replyTimeoutNanos, wire, maxEbTxsSizeAt, control);
      // In step only when every request was answered and the pull either finished or was told to
      // stop. Anything else (a shape we refused, a short reply) is treated as out of step, so a
      // stray late reply can never be read as the answer to the next request.
      inStep = !control.replyOwed && (outcome.held() || control.stopped);
    } catch (RuntimeException failed) {
      LeiosEbFollower.countRejected(label, failed);
      if (failed instanceof LeiosEbFollower.EbBodyRejected) {
        // WS81: a peer's body that failed its check ends that connection — here the intake's.
        link.fetch.mux().close();
      }
      outcome = ClosureFetchOutcome.FETCH_FAILED;
    } finally {
      // Count before releasing: once busy clears, another borrower may already read the state.
      if (!inStep) {
        link.outOfStepSinceNanos = nanoTime.getAsLong();
        link.outOfStep = true;
        outOfStepCount.incrementAndGet();
      }
      link.busy.set(false);
    }
    if (outcome.held()) {
      linkHeld.incrementAndGet();
    }
    if (pull != null) {
      pull.reported(outcome);
    }
    return outcome;
  }

  /** One status line (ops/tests). */
  public String status() {
    long now = nanoTime.getAsLong();
    int aged = 0;
    for (Link link : bySource.values()) {
      if (link.ageMillis(now) >= ClosurePullTimers.STRANGER_LOCK_MILLIS) {
        aged++;
      }
    }
    return "fetch-links: n="
        + bySource.size()
        + " aged="
        + aged
        + " pulls="
        + linkPulls.get()
        + " held="
        + linkHeld.get()
        + " busy="
        + busyMisses.get()
        + " fallbacks="
        + fallbacks.get()
        + " out-of-step="
        + outOfStepCount.get();
  }
}
