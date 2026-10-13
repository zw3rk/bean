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
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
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
 */
public final class DemoLeiosNotifyServer {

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
        line -> LOG.log(System.Logger.Level.INFO, line));
  }

  /** As above, with the serve-hop vote trace armed. */
  public DemoLeiosNotifyServer(
      MuxChannel channel,
      Source source,
      String peer,
      ProtocolViolationLog violations,
      LeiosVoteTrace trace,
      Consumer<String> traceSink) {
    this.channel = channel;
    this.source = source;
    this.peer = peer;
    this.violations = violations;
    this.trace = trace;
    this.traceSink = traceSink;
  }

  /** Emit one trace record per traced vote actually put on the wire, head THROUGH tail. */
  private void traceServed(DemoLeiosNotify served) {
    if (!trace.enabled() || !(served instanceof DemoLeiosNotify.Votes votes)) {
      return;
    }
    long now = System.currentTimeMillis();
    for (String line :
        trace.recordBatch("serve", votes.votes(), LeiosVoteTrace.node(), peer, now)) {
      traceSink.accept(line);
    }
  }

  /**
   * Serve notifications until the peer sends {@code Done} or {@code running} goes false / link
   * drops.
   */
  public void serve(BooleanSupplier running) {
    try {
      while (running.getAsBoolean()) {
        switch (DemoLeiosNotify.decode(channel.receiveItem())) {
          case DemoLeiosNotify.RequestNext ignored -> {
            DemoLeiosNotify served = source.next();
            channel.send(served.encode());
            traceServed(served);
          }
          case DemoLeiosNotify.Done ignored -> {
            return;
          }
          default ->
              throw new IllegalStateException("LeiosNotify server received a server-only message");
        }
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
}
