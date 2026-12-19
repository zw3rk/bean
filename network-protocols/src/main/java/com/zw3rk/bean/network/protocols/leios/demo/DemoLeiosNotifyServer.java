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
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The <b>responder</b> (relay/server) side of the testnet <b>LeiosNotify</b> mini-protocol (mux id
 * <b>18</b>). On each {@code MsgLeiosNotificationRequestNext} from a downstream peer it yields the
 * next notification — a {@link DemoLeiosNotify.BlockAnnouncement}, {@link
 * DemoLeiosNotify.BlockOffer}, {@link DemoLeiosNotify.BlockTxsOffer} or {@link
 * DemoLeiosNotify.Votes} — from a {@link Source}, exactly mirroring IOG's {@code
 * leiosNotifyServerPeer} (await RequestNext, run the handler, yield, repeat). This is the push side
 * that lets bean diffuse the Leios layer to peers (a Leios relay).
 *
 * <p>{@link Source#next} <b>blocks</b> until there is something to announce, like IOG's blocking
 * handler. Mocked/throwaway demo wire; see {@code lode/research/leios/testnet-wire.md}.
 *
 * <p><b>Wire generation.</b> Under {@link WireGeneration#W36} (the default, what bean has always
 * served) the loop above is all there is, and the consumer's {@code Done [5]} ends it. Under {@link
 * WireGeneration#W41} (rc-2026w41) the consumer ends the protocol with {@code MsgQuit}, possibly
 * while requests are still outstanding and the source has nothing to say; see {@link #serveW41}.
 *
 * <p><b>Restart.</b> {@link #endedCleanly} says whether the last serve ended the protocol cleanly:
 * the consumer's {@code Done} under W36, or {@code MsgDone} sent after the consumer's {@code
 * MsgQuit} under W41. Only then is the protocol back in its initial state on both sides with no
 * request outstanding and the W41 reader finished, so only then may a caller start a new instance
 * on the same channel (upstream restarts a responder only after a clean termination,
 * ouroboros-network {@code 7732e7ec} {@code InboundGovernor.hs:456-470}).
 */
public final class DemoLeiosNotifyServer implements Responders.Restartable {

  private static final System.Logger LOG = System.getLogger(DemoLeiosNotifyServer.class.getName());

  /**
   * Thrown by {@link Source#next()} when the source dropped a subscriber that fell too far behind
   * the notification log. Ends this mini-protocol quietly; it is not a peer violation.
   */
  public static final class SubscriptionDroppedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public SubscriptionDroppedException() {
      super("notification subscriber fell behind the log bound and was dropped");
    }
  }

  /** Supplies the next notification to push; blocks until one is available. */
  @FunctionalInterface
  public interface Source {
    /** The next server→client notification (never {@code RequestNext}/{@code Done}). */
    DemoLeiosNotify next() throws InterruptedException;
  }

  private final MuxChannel channel;
  private final Source source;
  private final String peer;
  private final ProtocolViolationLog violations;

  /**
   * Vote-diffusion trace for the SERVE hop, and the sink its records go to.
   *
   * <p>This one probe covers every serve in the system: the producer's backhaul to the swarm, each
   * relay's fan-out to its public subscribers, and the dialled duplex links — bean-ops serves this
   * same class. Off unless a seat allow-list is configured, and the record is built only after the
   * send, so an untraced deployment pays a single boolean and a traced one never delays delivery.
   */
  private final LeiosVoteTrace trace;

  private final Consumer<String> traceSink;

  /** The tag table and termination this server speaks; {@link WireGeneration#W36} by default. */
  private final WireGeneration wire;

  /** Whether the last serve ended the protocol cleanly; see the class doc. */
  private volatile boolean endedCleanly;

  public DemoLeiosNotifyServer(MuxChannel channel, Source source) {
    this(channel, source, "?", ProtocolViolationLog.shared());
  }

  /**
   * As above, but attributing a malformed / out-of-protocol Leios message to {@code peer} through
   * {@code violations} — the peer-attributable form the essential N2N responders use ({@code
   * Responders.endOnViolation}). Prefer this on a served connection.
   */
  public DemoLeiosNotifyServer(
      MuxChannel channel, Source source, String peer, ProtocolViolationLog violations) {
    this(channel, source, peer, violations, WireGeneration.W36);
  }

  /** As above, speaking {@code wire}'s LeiosNotify. */
  public DemoLeiosNotifyServer(
      MuxChannel channel,
      Source source,
      String peer,
      ProtocolViolationLog violations,
      WireGeneration wire) {
    // Read the allow-list HERE rather than from a cached static, so the wiring itself is
    // testable: an earlier revision plumbed the trace through but left every call site on this
    // constructor passing OFF, so the probe could never emit and the property that armed it was
    // read by nothing. Parsing a short CSV per connection is free — connections are not hot.
    this(
        channel,
        source,
        peer,
        violations,
        LeiosVoteTrace.fromSystemProperty(),
        line -> LOG.log(System.Logger.Level.INFO, line),
        wire);
  }

  /** As above, with the serve-hop vote trace armed. */
  public DemoLeiosNotifyServer(
      MuxChannel channel,
      Source source,
      String peer,
      ProtocolViolationLog violations,
      LeiosVoteTrace trace,
      Consumer<String> traceSink) {
    this(channel, source, peer, violations, trace, traceSink, WireGeneration.W36);
  }

  /** As above, speaking {@code wire}'s LeiosNotify. */
  public DemoLeiosNotifyServer(
      MuxChannel channel,
      Source source,
      String peer,
      ProtocolViolationLog violations,
      LeiosVoteTrace trace,
      Consumer<String> traceSink,
      WireGeneration wire) {
    this.channel = channel;
    this.source = source;
    this.peer = peer;
    this.violations = violations;
    this.trace = trace;
    this.traceSink = traceSink;
    this.wire = java.util.Objects.requireNonNull(wire, "wire");
  }

  /** The generation this server speaks. */
  public WireGeneration wire() {
    return wire;
  }

  /** Emit one trace record per traced vote actually put on the wire, head THROUGH tail. */
  private void traceServed(DemoLeiosNotify served) {
    EbPhaseTimers phaseTimers = EbPhaseTimers.active(); // default-off EB phase timers
    if (phaseTimers != null) {
      phaseTimers.notifySent(served, peer);
    }
    if (!trace.enabled() || !(served instanceof DemoLeiosNotify.Votes votes)) {
      return;
    }
    long now = System.currentTimeMillis();
    for (String line :
        trace.recordBatch("serve", votes.votes(), LeiosVoteTrace.node(), peer, now)) {
      traceSink.accept(line);
    }
  }

  /** {@link #serve} until the protocol ends; the {@link Responders.Restartable} form. */
  @Override
  public void run() {
    serve(() -> true);
  }

  /** Whether the last {@link #serve} ended the protocol cleanly; see the class doc. */
  @Override
  public boolean endedCleanly() {
    return endedCleanly;
  }

  /**
   * Serve notifications until the peer ends the protocol ({@code Done} under W36, {@code MsgQuit}
   * answered with {@code MsgDone} under W41) or {@code running} goes false / link drops.
   */
  public void serve(BooleanSupplier running) {
    endedCleanly = false;
    try {
      switch (wire) {
        case W36 -> serveW36(running);
        // W49 keeps the W41 request/reply discipline (leiosNotify.cddl at b7e5a9447). Before it
        // was listed here a W49 peer's RequestNext went unanswered for the whole connection
        // (w49devnet run 20261204-210633: 1000 RequestNext from a cardano-node, 0 replies).
        case W41, W42, W49 -> serveW41(running);
      }
    } catch (MuxException closed) {
      // peer disconnected — nothing to serve
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (SubscriptionDroppedException lagging) {
      LOG.log(System.Logger.Level.INFO, "leios-notify subscriber dropped: {0}", peer);
    } catch (RuntimeException violation) {
      // An untrusted peer sent something this codec refuses: DemoLeiosNotify.decode throws on any
      // unknown key, and the default branch above throws on a server-only message. Attribute it to
      // the peer and END ONLY THIS mini-protocol — the Leios layer is best-effort and shares its
      // bearer with the consensus-critical ChainSync/BlockFetch (see the non-fatal supervisor in
      // RelayServer.startNonFatalResponder), so one malformed Leios message must never collapse the
      // connection.
      Responders.endOnViolation(violations, peer, "leios-notify", violation);
    } finally {
      // Release the subscription (if any) so a disconnected peer's queue leaves the broadcast set.
      if (source instanceof AutoCloseable closeable) {
        try {
          closeable.close();
        } catch (Exception ignored) {
          // best-effort cleanup
        }
      }
    }
  }

  /** The W36 loop, as it has always been: one request, one blocking {@code next()}, one reply. */
  private void serveW36(BooleanSupplier running) throws InterruptedException {
    while (running.getAsBoolean()) {
      switch (DemoLeiosNotify.decode(channel.receiveItem())) {
        case DemoLeiosNotify.RequestNext ignored -> {
          DemoLeiosNotify served = source.next();
          channel.send(served.encode());
          traceServed(served);
        }
        case DemoLeiosNotify.Done ignored -> {
          endedCleanly = true;
          return;
        }
        default ->
            throw new IllegalStateException("LeiosNotify server received a server-only message");
      }
    }
  }

  /**
   * The W41 server, upstream's {@code leiosNotifyServerPeerLookahead} (ouroboros-consensus {@code
   * 5cc95f4c}, {@code
   * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoOnlyTestNotify.hs:636-722}).
   *
   * <p>The consumer may pipeline requests and then send {@code MsgQuit} while this thread is parked
   * in {@link Source#next()} with nothing to announce, so a reader thread takes the consumer's
   * messages off the channel while this thread waits for content ({@code AwaitLookahead}, {@code
   * :694-704}). On {@code MsgQuit} the reader wakes this thread, and every request still
   * outstanding is answered with {@code MsgCanceled} instead of content ({@code responder}'s {@code
   * orElse}, {@code :650-655}); {@code MsgDone} follows the last one ({@code drain}, {@code
   * :710-722}), or comes at once when nothing is outstanding ({@code :671-673}). Content that the
   * source produced before the quit was seen is still sent: upstream's {@code orElse} commits
   * whichever is ready first, and the quitting consumer drops it ({@code :619-624}).
   *
   * <p>The consumer may send only {@code RequestNext} and {@code MsgQuit} (decoder {@code
   * :362-396}, the {@code SingIdle} rows); anything else is a violation and ends this
   * mini-protocol, as a malformed message does under W36. After {@code MsgQuit} the consumer has no
   * agency, so the reader stops reading.
   */
  private void serveW41(BooleanSupplier running) throws InterruptedException {
    W41Requests requests = new W41Requests(Thread.currentThread(), wire);
    Thread.ofVirtual()
        .name("leios-notify-w41-reader")
        // An Error ends the connection, as on every per-connection thread; the reader handles a
        // RuntimeException itself (it is the consumer's violation, or the link ending).
        .uncaughtExceptionHandler(
            PeerThreadFailures.endsConnectionOnError("leios-notify-reader", channel.mux()))
        .start(() -> requests.readFrom(channel));
    try {
      while (running.getAsBoolean()) {
        if (!requests.awaitRequest()) {
          channel.send(new DemoLeiosNotify.Done().encode(wire));
          endedCleanly = true; // the reader stopped at the quit: nothing is left to read
          return;
        }
        DemoLeiosNotify served = requests.answer(source);
        channel.send(served.encode(wire));
        traceServed(served);
      }
    } finally {
      requests.stop();
    }
  }

  /**
   * What the W41 consumer has asked for, fed by the reader thread and taken by the serving thread.
   * A counter suffices: every request is the same {@code RequestNext}.
   *
   * <p>The serving thread is woken out of {@link Source#next()} by an interrupt, the wake-up every
   * {@link Source} already honours (task #26). The interrupt is sent only while that thread is
   * inside {@code next()} ({@link #inNext}) and at most once per call ({@link #woke}), both under
   * {@link #lock}, so the serving thread can tell the reader's wake-up from a caller's interrupt
   * (the connection closing) and clears it before it touches the channel again.
   */
  private static final class W41Requests {
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final Thread server;
    private final WireGeneration wire;

    /** {@code RequestNext} received and not yet taken for an answer. */
    private long pending;

    /** {@code MsgQuit} received: the consumer's last message. */
    private boolean quit;

    /**
     * Why the reader stopped without a quit: the link ended, or the consumer broke the protocol.
     */
    private RuntimeException failure;

    /** The serving thread has returned; whatever the reader reads now is not acted on. */
    private boolean stopped;

    /** The serving thread is inside {@link Source#next()}. */
    private boolean inNext;

    /** The reader interrupted the serving thread during the current {@code next()}. */
    private boolean woke;

    W41Requests(Thread server, WireGeneration wire) {
      this.server = server;
      this.wire = wire;
    }

    /** The reader thread: the consumer's messages, until its {@code MsgQuit} or a failure. */
    void readFrom(MuxChannel channel) {
      RuntimeException failed = null;
      try {
        while (true) {
          DemoLeiosNotify message = DemoLeiosNotify.decode(channel.receiveItem(), wire);
          lock.lock();
          try {
            if (stopped) {
              return;
            }
            switch (message) {
              case DemoLeiosNotify.RequestNext ignored -> {
                pending++;
                changed.signalAll();
              }
              case DemoLeiosNotify.Quit ignored -> {
                quit = true;
                wakeServer();
                return; // StQuit: the consumer has no agency left
              }
              default ->
                  throw new IllegalStateException(
                      "LeiosNotify server received a server-only message");
            }
          } finally {
            lock.unlock();
          }
        }
      } catch (RuntimeException e) {
        failed = e;
      } finally {
        lock.lock();
        try {
          if (!quit && failure == null) {
            failure = failed != null ? failed : new MuxException("LeiosNotify W41 reader stopped");
          }
          wakeServer();
        } finally {
          lock.unlock();
        }
      }
    }

    /** Caller holds {@link #lock}. */
    private void wakeServer() {
      changed.signalAll();
      if (inNext && !woke) {
        woke = true;
        server.interrupt();
      }
    }

    /**
     * Block until there is something to do: {@code true} to answer one request, {@code false} when
     * the consumer quit and every request is answered (send {@code MsgDone}).
     *
     * @throws RuntimeException the reader's failure
     */
    boolean awaitRequest() throws InterruptedException {
      lock.lock();
      try {
        while (pending == 0 && !quit && failure == null) {
          changed.await();
        }
        if (failure != null) {
          throw failure;
        }
        return pending > 0;
      } finally {
        lock.unlock();
      }
    }

    /**
     * The answer to the oldest outstanding request: the source's next notification, or {@code
     * MsgCanceled} once the consumer quit.
     */
    DemoLeiosNotify answer(Source source) throws InterruptedException {
      lock.lock();
      try {
        pending--;
        if (quit) {
          return new DemoLeiosNotify.Canceled();
        }
        inNext = true;
      } finally {
        lock.unlock();
      }
      DemoLeiosNotify content;
      try {
        content = source.next();
      } catch (InterruptedException e) {
        if (!leaveNext()) {
          throw e; // not the reader's: the connection is closing (task #26)
        }
        return wokenAnswer();
      } catch (RuntimeException e) {
        leaveNext();
        throw e;
      }
      leaveNext();
      return content;
    }

    /**
     * Leave {@code next()}: from here on the reader no longer interrupts. Clears a wake-up that
     * landed (or would land) after {@code next()} returned, so it cannot hit the channel writes.
     * Returns whether the reader woke this call.
     */
    private boolean leaveNext() {
      boolean ours;
      lock.lock();
      try {
        inNext = false;
        ours = woke;
        woke = false;
      } finally {
        lock.unlock();
      }
      if (ours) {
        Thread.interrupted();
      }
      return ours;
    }

    /** The reader woke us: the consumer quit (cancel this request) or the reader failed. */
    private DemoLeiosNotify wokenAnswer() {
      lock.lock();
      try {
        if (failure != null) {
          throw failure;
        }
        return new DemoLeiosNotify.Canceled();
      } finally {
        lock.unlock();
      }
    }

    void stop() {
      lock.lock();
      try {
        stopped = true;
      } finally {
        lock.unlock();
      }
    }
  }
}
