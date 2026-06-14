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

  public ChainSyncClient(MuxChannel channel) {
    this.channel = channel;
  }

  /** Propose intersection points; returns IntersectFound or IntersectNotFound. */
  public ChainSyncMessage findIntersect(List<Point> points) {
    channel.send(ChainSync.findIntersect(points));
    ChainSyncMessage reply = channel.receive(ChainSync::decode);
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
  public ChainSyncMessage requestNext() {
    channel.send(ChainSync.requestNext());
    ChainSyncMessage message = channel.receive(ChainSync::decode);
    if (message instanceof ChainSyncMessage.AwaitReply) {
      message = channel.receive(ChainSync::decode);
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
    channel.send(ChainSync.requestNext());
  }

  /**
   * Receive the next chain-sync reply verbatim — a {@link ChainSyncMessage.RollForward}, {@link
   * ChainSyncMessage.RollBackward}, {@link ChainSyncMessage.Done}, or an intermediate {@link
   * ChainSyncMessage.AwaitReply} (the request reached the tip; its final Roll* follows on the next
   * receive). Unlike {@link #requestNext()} this does <em>not</em> transparently wait through
   * AwaitReply — the pipelined caller decides (it drains at the tip).
   */
  public ChainSyncMessage receiveNext() {
    return channel.receive(ChainSync::decode);
  }
}
