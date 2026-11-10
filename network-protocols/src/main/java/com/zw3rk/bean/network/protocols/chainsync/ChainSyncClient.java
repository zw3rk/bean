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
package com.zw3rk.bean.network.protocols.chainsync;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.List;

/**
 * Initiator side of ChainSync over a {@link MuxChannel}. Drives the agency: findIntersect to
 * position our cursor, then requestNext to stream roll forward/backward updates (transparently
 * waiting through AwaitReply).
 */
public final class ChainSyncClient {

  private final MuxChannel channel;
  private final long agencyTimeoutNanos;

  /**
   * Upstream's per-state timeouts for a peer we did not configure (ZD222), or {@code null}: the
   * peer is trustable and the post-AwaitReply wait stays unbounded (BEAN-AR-20260818-16).
   */
  private final ChainSyncTimeouts peerTimeouts;

  /** Whether the last reply was an AwaitReply, i.e. the next one is {@code StMustReply}. */
  private boolean awaiting;

  /**
   * BEAN-AR-20260818-16 — how long a peer may take to send a reply it <b>already owes</b>.
   *
   * <p>Applied only where the peer has no legitimate reason to wait: the reply to a {@code
   * MsgFindIntersect}, and the first reply to a {@code MsgRequestNext}. It is deliberately NOT
   * applied to the wait that follows a {@code MsgAwaitReply} — see {@link #requestNext()} — and
   * that distinction is the whole difficulty of this finding: a blanket deadline would tear down
   * healthy peers on a quiet chain, which is a worse failure than the one being fixed.
   *
   * <p>60 s is far above any honest round trip (Preview measures ~263 ms) and far below "parked
   * forever", which was the previous bound. {@code KeepAliveClient} and {@code PeerSharingClient}
   * already bounded themselves with the same timed primitive; these two were simply never wired to
   * it.
   */
  public static final long DEFAULT_AGENCY_TIMEOUT_NANOS = 60_000_000_000L;

  public ChainSyncClient(MuxChannel channel) {
    this(channel, DEFAULT_AGENCY_TIMEOUT_NANOS);
  }

  /** As above, with an explicit owed-reply deadline (tests, and callers with tighter budgets). */
  public ChainSyncClient(MuxChannel channel, long agencyTimeoutNanos) {
    this.channel = channel;
    this.agencyTimeoutNanos = agencyTimeoutNanos;
    this.peerTimeouts = null;
  }

  private ChainSyncClient(MuxChannel channel, ChainSyncTimeouts timeouts) {
    this.channel = channel;
    this.agencyTimeoutNanos = timeouts.canAwaitNanos();
    this.peerTimeouts = timeouts;
  }

  /**
   * A client for a peer that is {@code trustable} (an operator-configured root: unbounded
   * post-AwaitReply wait, exactly the plain constructor) or not (upstream's per-state timeouts,
   * {@link ChainSyncTimeouts}: CanAwait 10 s, MustReply random 601..911 s). The timeouts are off
   * for every peer under {@code -Dcardano.bean.chainsync.timeouts=off}.
   */
  public static ChainSyncClient forPeer(MuxChannel channel, boolean trustable) {
    return forPeer(channel, trustable, ChainSyncTimeouts.upstream());
  }

  /** As above with explicit timeouts (tests). */
  public static ChainSyncClient forPeer(
      MuxChannel channel, boolean trustable, ChainSyncTimeouts timeouts) {
    return trustable || !ChainSyncTimeouts.enabled()
        ? new ChainSyncClient(channel)
        : new ChainSyncClient(channel, timeouts);
  }

  /** Propose intersection points; returns IntersectFound or IntersectNotFound. */
  public ChainSyncMessage findIntersect(List<Point> points) {
    channel.send(ChainSync.findIntersect(points));
    awaiting = false; // a fresh agency: nothing is outstanding on this channel
    // The peer owes this reply immediately: it either holds one of our points or it does not.
    ChainSyncMessage reply = receiveBounded(agencyTimeoutNanos, "intersect");
    return switch (reply) {
      case ChainSyncMessage.IntersectFound f -> f;
      case ChainSyncMessage.IntersectNotFound n -> n;
      default -> throw new ProtocolException("expected intersect reply, got " + reply);
    };
  }

  /**
   * Request the next chain update, returning a RollForward or RollBackward. Transparently waits
   * through an AwaitReply (the server has reached its tip and will push the next block when it is
   * produced).
   *
   * <p>Note: the <em>first</em> requestNext after a findIntersect always returns a RollBackward to
   * the intersection point — chain-sync positions the client's cursor that way. RollForward updates
   * follow on subsequent calls.
   */
  /** One shared {@code MsgRequestNext} encoding: the message has no payload to vary. */
  private static final byte[] REQUEST_NEXT_BYTES = ChainSync.requestNext();

  public ChainSyncMessage requestNext() {
    channel.send(REQUEST_NEXT_BYTES);
    // Owed immediately: the peer either has the next update or says it must wait (AwaitReply).
    ChainSyncMessage message = receiveBounded(agencyTimeoutNanos, "can_await");
    if (message instanceof ChainSyncMessage.AwaitReply) {
      // BEAN-AR-20260818-16: deliberately UNBOUNDED. Having sent AwaitReply the peer is at its tip
      // and owes the Roll* only once a block exists, which on a quiet chain is genuinely minutes.
      // A deadline here would disconnect honest idle peers — the common case — to bound a peer that
      // stalls at its tip, which is a chain-progress problem for peer selection to solve, not a
      // protocol-deadline one. Bounding it would trade a rare stall for routine churn.
      // ZD222 (owner, 2026-11-10): superseded for a peer that is not trustable: upstream's
      // StMustReply, a random 601..911 s, makes that a negligible false positive. Trustable
      // (configured) peers stay unbounded.
      message =
          peerTimeouts == null
              ? channel.receive(ChainSync::decode)
              : receiveBounded(peerTimeouts.mustReplyNanos(), "must_reply");
    }
    return switch (message) {
      case ChainSyncMessage.RollForward f -> f;
      case ChainSyncMessage.RollBackward b -> b;
      default ->
          throw new ProtocolException(
              "expected RollForward or RollBackward after requestNext, got " + message);
    };
  }

  // ── pipelined chain-sync ───────────────────────────────────────────────────
  // The synchronous requestNext above pays one full round-trip per header — the catch-up bottleneck
  // (~263 ms RTT/header on Preview). Pipelining sends several MsgRequestNext ahead and collects the
  // replies in order, so a window of headers costs ~one RTT instead of one per header. The
  // ChainSync
  // responder replies to pipelined requests in order (ouroboros chainSyncClientPipelined). The
  // caller drives the window: send only as many requests as there are blocks before the peer's tip
  // (so no request blocks on AwaitReply), and collect exactly one FINAL reply (RollForward /
  // RollBackward / Done) per request sent — an AwaitReply is an intermediate reply for a request
  // that
  // has reached the tip, with its final Roll* still to come.

  /**
   * Send one {@code MsgRequestNext} without waiting — pipelined; pair with {@link #receiveNext()}.
   */
  public void sendRequestNext() {
    channel.send(REQUEST_NEXT_BYTES);
  }

  /**
   * Receive the next chain-sync reply verbatim — a {@link ChainSyncMessage.RollForward}, {@link
   * ChainSyncMessage.RollBackward}, {@link ChainSyncMessage.Done}, or an intermediate {@link
   * ChainSyncMessage.AwaitReply} (the request reached the tip; its final Roll* follows on the next
   * receive). Unlike {@link #requestNext()} this does <em>not</em> transparently wait through
   * AwaitReply — the pipelined caller decides (it drains at the tip).
   */
  public ChainSyncMessage receiveNext() {
    if (peerTimeouts == null) {
      ChainSyncMessage reply = channel.receive(ChainSync::decode);
      awaiting = reply instanceof ChainSyncMessage.AwaitReply; // read by the demotion drain
      return reply;
    }
    // ZD222: a peer we did not configure gets upstream's per-state bound: CanAwait until it has
    // said AwaitReply, MustReply (random 601..911 s) after. A timeout is a MuxException, which
    // the follow loop treats as a dropped connection (close, evict, redial).
    long bound = awaiting ? peerTimeouts.mustReplyNanos() : peerTimeouts.canAwaitNanos();
    ChainSyncMessage reply = receiveBounded(bound, awaiting ? "must_reply" : "can_await");
    awaiting = reply instanceof ChainSyncMessage.AwaitReply;
    return reply;
  }

  /**
   * Receive with a deadline; a timeout is counted and logged ({@link ChainSyncTimeoutEvictions})
   * before it propagates, since the follower evicts the session on it without logging.
   */
  private ChainSyncMessage receiveBounded(long timeoutNanos, String state) {
    try {
      return channel.receive(ChainSync::decode, timeoutNanos);
    } catch (MuxException e) {
      String msg = e.getMessage();
      if (msg != null && msg.contains(" timed out after ")) {
        ChainSyncTimeoutEvictions.shared()
            .record(
                state, channel.mux() != null ? channel.mux().peerLabel() : "?", timeoutNanos);
      }
      throw e;
    }
  }

  /**
   * Whether the last reply was an {@code AwaitReply}, i.e. the peer's next reply is owed under
   * {@code MustReply} rather than {@code CanAwait} (ZD222). The demotion drain seeds from it.
   */
  public boolean awaitingReply() {
    return awaiting;
  }

  /**
   * As {@link #receiveNext()} with an explicit bound: a reply that does not arrive within {@code
   * timeoutNanos} throws a {@code MuxException}. The hot-to-warm drain uses it (ZD222 part 1).
   */
  public ChainSyncMessage receiveNext(long timeoutNanos) {
    ChainSyncMessage reply = receiveBounded(timeoutNanos, awaiting ? "must_reply" : "can_await");
    awaiting = reply instanceof ChainSyncMessage.AwaitReply;
    return reply;
  }
}
