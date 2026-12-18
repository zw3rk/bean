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
 * own thread, so a pull never holds it up beyond sharing the TCP connection.
 *
 * <p><b>Staying in step, by count.</b> Upstream's {@code MsgLeiosBlockTxs} carries no request echo
 * at {@code OC@2416493b} (the W42 tag pin), so a reply read as the answer to the wrong request is
 * judged against the wrong EB and fails the body check, which would close an honest peer's intake
 * connection. Upstream answers every valid request, in order, or drops the connection, so each link
 * counts the requests whose reply was not read ({@link LeiosEbFollower.PullControl}). A link with
 * replies owed is not lent; each later borrow first reads, without waiting, as many COMPLETE reply
 * items as are owed and drops them. The link is lent again exactly when the count reaches zero; a
 * half-received item is not complete and is not counted. A link still owed after {@link
 * #retireMillis} is logged overdue and keeps reading its owed replies off on later borrows, so it
 * is lent again once they arrive. Only a link whose count became unknown (an unexpected failure
 * mid-pull) is retired: never lent again, its intake connection left running until it reconnects.
 * One that closed is never lent again either.
 *
 * <p><b>Interrupts.</b> The pulling thread writes to the intake's socket, and on JDK 25 an
 * interrupt delivered to a virtual thread blocked in a socket write closes the socket. A link pull
 * therefore never starts on an interrupted thread, stops before every request once its thread is
 * interrupted, and the racer cancels it through {@link SharedHandle} (a flag, no interrupt).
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
   * How long a link may stay owed a reply before it is logged and counted overdue. Upstream answers
   * every valid request or drops the connection, so a reply this late means something is wrong with
   * the link; it is still not lent until the owed replies have been read.
   */
  static final long DEFAULT_RETIRE_MILLIS = 120_000;

  /** Per-item wait while reading an owed reply off a link (the borrower never waits longer). */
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

  /**
   * The cancellation handle a link pull publishes to its racer. Closing it only asks the pull to
   * stop before its next request: the connection belongs to the intake, so the racer must neither
   * close it nor interrupt the pulling thread ({@code LeiosClosureSources.Attempt#cancel}).
   */
  public static final class SharedHandle implements AutoCloseable {
    private final AtomicBoolean cancelled;

    SharedHandle(AtomicBoolean cancelled) {
      this.cancelled = cancelled;
    }

    @Override
    public void close() {
      cancelled.set(true);
    }
  }

  /** One registered LeiosFetch channel on a live intake connection. */
  public static final class Link {
    final LeiosClosureSource source;
    final MuxChannel fetch;
    final long connectedNanos;
    private final AtomicBoolean busy = new AtomicBoolean();

    /**
     * Requests sent on {@link #fetch} whose reply has not been read. Written only by the holder of
     * {@link #busy}; the volatile write before {@code busy} clears publishes it to the next one.
     */
    private volatile int owed;

    /** When {@link #owed} last went from zero to positive. */
    private volatile long owedSinceNanos;

    /** Owed past {@link #retireMillis}; cleared when the owed replies have been read. */
    private volatile boolean overdue;

    /** The owed count is unknown (an unexpected failure): never lent again on this connection. */
    private volatile boolean retired;

    Link(LeiosClosureSource source, MuxChannel fetch, long connectedNanos) {
      this.source = source;
      this.fetch = fetch;
      this.connectedNanos = connectedNanos;
    }

    /** The connection's age now, in ms. */
    long ageMillis(long nowNanos) {
      return (nowNanos - connectedNanos) / 1_000_000L;
    }

    /** Replies owed (tests). */
    int owed() {
      return owed;
    }

    /** Whether the link was retired (tests). */
    boolean retired() {
      return retired;
    }

    /** Whether the link is owed replies past the bound (tests). */
    boolean overdue() {
      return overdue;
    }
  }

  private final ConcurrentHashMap<LeiosClosureSource, Link> bySource = new ConcurrentHashMap<>();
  private final long retireMillis;
  private final LongSupplier nanoTime;
  private final AtomicLong linkPulls = new AtomicLong();
  private final AtomicLong linkHeld = new AtomicLong();
  private final AtomicLong busyMisses = new AtomicLong();
  private final AtomicLong owedMisses = new AtomicLong();
  private final AtomicLong fallbacks = new AtomicLong();
  private final AtomicLong unanswered = new AtomicLong();
  private final AtomicLong retiredCount = new AtomicLong();
  private final AtomicLong overdueCount = new AtomicLong();

  /** Production links: retire after 120 s owed, the system clock. */
  public LeiosFetchLinks() {
    this(DEFAULT_RETIRE_MILLIS, System::nanoTime);
  }

  /** Explicit retire bound and clock (tests). */
  LeiosFetchLinks(long retireMillis, LongSupplier nanoTime) {
    this.retireMillis = retireMillis;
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
    // An interrupted thread must not write to the intake's socket (see the class doc).
    if (book != null
        && !Thread.currentThread().isInterrupted()
        && !store.hasTxs(point)
        && book.hasOfferedClosure(point, source)) {
      Link link = tryBorrow(source);
      if (link != null) {
        AtomicBoolean cancelled = new AtomicBoolean();
        ClosureFetchOutcome outcome =
            onLink(
                link, point, store, replyTimeoutNanos, connection, cancelled, wire, maxEbTxsSizeAt);
        if (outcome.held()
            // BF-5: admission held the link pull back (another copy is in flight); a fresh dial
            // for the same datum would wait at the same gate, so it is not a fallback case.
            || outcome == ClosureFetchOutcome.ADMISSION_DEFERRED
            || cancelled.get()
            || Thread.currentThread().isInterrupted()
            || store.hasTxs(point)) {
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

  /**
   * Lend {@code source}'s link if it exists, is open, not retired, free, and owes no reply — after
   * reading off, without waiting, as many complete owed replies as have arrived.
   */
  Link tryBorrow(LeiosClosureSource source) {
    Link link = bySource.get(source);
    if (link == null || link.retired || link.fetch.isClosed()) {
      return null;
    }
    if (!link.busy.compareAndSet(false, true)) {
      busyMisses.incrementAndGet();
      return null;
    }
    int owed = link.owed;
    if (owed > 0) {
      int read = drain(link.fetch, owed);
      link.owed = owed - read;
      if (link.fetch.isClosed()) {
        link.busy.set(false);
        return null;
      }
      if (link.owed > 0) {
        owedMisses.incrementAndGet();
        if (!link.overdue
            && (nanoTime.getAsLong() - link.owedSinceNanos) / 1_000_000L >= retireMillis) {
          // The count is still known, so this is not permanent: later borrows keep reading the
          // owed replies off and lend the link again once none is owed.
          link.overdue = true;
          overdueCount.incrementAndGet();
          LOG.log(
              System.Logger.Level.WARNING,
              "🌿 fetch link "
                  + source
                  + " overdue: "
                  + link.owed
                  + " repl"
                  + (link.owed == 1 ? "y" : "ies")
                  + " still owed after "
                  + retireMillis
                  + " ms — closure pulls to this peer dial fresh until they arrive");
        }
        link.busy.set(false);
        return null;
      }
      link.overdue = false;
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 fetch link "
              + source
              + " back in step ("
              + read
              + " late repl"
              + (read == 1 ? "y" : "ies")
              + " read and dropped)");
    }
    return link;
  }

  /**
   * Whether {@code source}'s link could be lent now; reads owed replies off exactly as a borrow
   * does, then gives the link back (tests/ops).
   */
  boolean lendable(LeiosClosureSource source) {
    Link link = tryBorrow(source);
    if (link == null) {
      return false;
    }
    link.busy.set(false);
    return true;
  }

  /** Mark {@code n} more replies owed on {@code source}'s link (test seam for the drain). */
  void oweForTest(LeiosClosureSource source, int n) {
    Link link = bySource.get(source);
    if (link.owed == 0) {
      link.owedSinceNanos = nanoTime.getAsLong();
    }
    link.owed += n;
  }

  /**
   * Read and drop at most {@code max} COMPLETE items already buffered on {@code fetch}; an item
   * still arriving is left in place and not counted.
   */
  private static int drain(MuxChannel fetch, int max) {
    int read = 0;
    while (read < max) {
      try {
        fetch.receiveItem(DRAIN_ITEM_NANOS);
        read++;
      } catch (MuxException notYetOrClosed) {
        return read;
      }
    }
    return read;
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
    // Stop before the next request when the race was won elsewhere, the closure landed, or this
    // thread was interrupted (a write on an interrupted virtual thread closes the socket).
    LeiosEbFollower.PullControl control =
        new LeiosEbFollower.PullControl(
            () -> cancelled.get() || Thread.currentThread().isInterrupted() || store.hasTxs(point));
    String label = link.source.host() + ":" + link.source.port();
    boolean countKnown = false;
    ClosureFetchOutcome outcome;
    try {
      connection.accept(new SharedHandle(cancelled));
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
      countKnown = true;
    } catch (RuntimeException failed) {
      LeiosEbFollower.countRejected(label, failed);
      if (failed instanceof LeiosEbFollower.EbBodyRejected) {
        // WS81: a peer's body that failed its check ends that connection — here the intake's.
        // With the owed count this is the peer's own body, never a mis-paired late reply.
        link.fetch.mux().close();
      }
      outcome =
          failed instanceof ClosureCommitment.Mismatch
              ? ClosureFetchOutcome.COMMITMENT_MISMATCH
              : ClosureFetchOutcome.FETCH_FAILED;
    } finally {
      // Publish before releasing: once busy clears, the next borrower reads these.
      if (!countKnown) {
        link.retired = true; // the count is unknown after an unexpected failure: never lend again
        retiredCount.incrementAndGet();
      } else if (control.owedReplies > 0) {
        if (link.owed == 0) {
          link.owedSinceNanos = nanoTime.getAsLong();
        }
        link.owed += control.owedReplies;
        unanswered.addAndGet(control.owedReplies);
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
        + " owed-skips="
        + owedMisses.get()
        + " fallbacks="
        + fallbacks.get()
        + " unanswered="
        + unanswered.get()
        + " overdue="
        + overdueCount.get()
        + " retired="
        + retiredCount.get();
  }
}
