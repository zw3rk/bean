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
package com.zw3rk.bean.node.n2n;

import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncTimeouts;

/**
 * Pure state machine for a bounded pipelined ChainSync request window.
 *
 * <p>Each request gets exactly one final reply. {@code AwaitReply} is intermediate and therefore
 * does not free a slot; RollForward and RollBackward do. One instance is confined to one follow
 * session and is not thread-safe.
 *
 * <p>HC57: {@link #onReply} is the reply-side state machine the follow loop feeds. It refuses what
 * upstream's typed ChainSync state machine cannot receive after {@code MsgRequestNext}: a reply
 * other than AwaitReply / RollForward / RollBackward (the server never sends {@code MsgDone}, and
 * an intersect reply answers only {@code MsgFindIntersect}), a second AwaitReply for one request
 * ({@code StMustReply} admits only a Roll*), and any reply with no request outstanding. Each is a
 * {@link ProtocolException}, the verdict the synchronous {@code ChainSyncClient.requestNext}
 * already gives.
 */
public final class ChainSyncPipeline {

  private static final long UNKNOWN_TIP = Long.MIN_VALUE;

  private final int depth;
  private long peerTip = UNKNOWN_TIP;
  private int inFlight;
  private boolean headAwaiting; // HC57: the oldest outstanding request already got AwaitReply

  public ChainSyncPipeline(int depth) {
    this.depth = Math.max(1, depth);
  }

  public int depth() {
    return depth;
  }

  public int inFlight() {
    return inFlight;
  }

  public long peerTip() {
    return peerTip;
  }

  /**
   * Return the target window at {@code received}. At least one request remains in flight at the tip
   * so the next block can arrive.
   */
  public int target(long received) {
    long distance =
        (peerTip == UNKNOWN_TIP || received == UNKNOWN_TIP) ? depth : peerTip - received;
    return (int) Math.max(1L, Math.min((long) depth, distance));
  }

  /** Fill the window to its current target and return the number of requests to send. */
  public int topUp(long received) {
    int toSend = Math.max(0, target(received) - inFlight);
    inFlight += toSend;
    return toSend;
  }

  /** Record an intermediate tip wait; its request remains outstanding. */
  public void onAwaitReply() {
    // Intentionally unchanged until the corresponding final reply arrives.
  }

  /**
   * HC57: account one reply to an outstanding {@code MsgRequestNext}, refusing every reply the
   * protocol does not allow here (see the class comment), and refresh the peer tip from a Roll*.
   *
   * @throws ProtocolException on an out-of-state reply
   */
  public void onReply(ChainSyncMessage reply) {
    if (inFlight == 0) {
      throw new ProtocolException(
          "chain-sync: unsolicited " + name(reply) + " with no MsgRequestNext outstanding");
    }
    switch (reply) {
      case ChainSyncMessage.AwaitReply ignored -> {
        if (headAwaiting) {
          throw new ProtocolException(
              "chain-sync: a second MsgAwaitReply for one request (StMustReply allows only a"
                  + " Roll*)");
        }
        headAwaiting = true;
        onAwaitReply();
      }
      case ChainSyncMessage.RollForward rollForward -> {
        headAwaiting = false;
        onFinalReply();
        observePeerTip(rollForward.tip().blockNo());
      }
      case ChainSyncMessage.RollBackward rollBackward -> {
        headAwaiting = false;
        onFinalReply();
        observePeerTip(rollBackward.tip().blockNo());
      }
      default ->
          throw new ProtocolException(
              "chain-sync: " + name(reply) + " is not a reply to MsgRequestNext");
    }
  }

  private static String name(ChainSyncMessage reply) {
    return "Msg" + reply.getClass().getSimpleName();
  }

  /** Record one final reply, without allowing malformed input to underflow the counter. */
  public void onFinalReply() {
    if (inFlight > 0) {
      inFlight--;
    }
  }

  /**
   * Consume every outstanding pipelined reply without issuing new requests, leaving {@link
   * #inFlight} at zero. The hot-to-warm demotion path calls this before dropping the fragment, so a
   * re-promotion's {@code findIntersect} never reads a stale {@code MsgRollForward} left over from
   * the demoted session. Mirrors {@link PipelinedFollow#receive} accounting (an {@code AwaitReply}
   * is intermediate and frees no slot) but sends nothing.
   *
   * <p>ZD222 part 1: the drain is bounded by upstream's per-state ChainSync timeouts — {@code
   * CanAwait} (10 s) for a reply the peer owes at once, {@code MustReply} (random 601..911 s) once
   * it has said {@code AwaitReply}. A demoted peer that never answers used to hold this loop, and
   * so its follow thread, forever; the timeout throws, which closes and evicts the session (the
   * path a drain failure already takes: a desynchronized channel is never reused).
   */
  public void drainInFlight(N2nFollowSession session) {
    if (!ChainSyncTimeouts.enabled()) {
      drainUnbounded(session); // -Dcardano.bean.chainsync.timeouts=off: the pre-ZD222 behaviour
      return;
    }
    drainInFlight(session, ChainSyncTimeouts.upstream());
  }

  /** As {@link #drainInFlight(N2nFollowSession)} with explicit timeouts (tests). */
  public void drainInFlight(N2nFollowSession session, ChainSyncTimeouts timeouts) {
    // Seed from the session: a drain that begins right after an AwaitReply is owed a MustReply.
    boolean awaiting = session.awaitingReply();
    while (inFlight > 0) {
      ChainSyncMessage reply =
          session.receiveNext(awaiting ? timeouts.mustReplyNanos() : timeouts.canAwaitNanos());
      awaiting = reply instanceof ChainSyncMessage.AwaitReply;
      onReply(reply); // HC57: an out-of-state reply fails the drain, which evicts the session
    }
  }

  private void drainUnbounded(N2nFollowSession session) {
    while (inFlight > 0) {
      onReply(session.receiveNext());
    }
  }

  /**
   * Observe the peer's announced tip. HC57: the latest one — a peer that rolled back now has a
   * lower tip — as upstream's pipelining decision reads {@code theirTip} from each Roll* (ChainSync
   * {@code Client.hs} {@code requestNext}/{@code handleNext} at ouroboros-consensus {@code
   * 0ce94ef21}); it used to ratchet up only.
   */
  public void observePeerTip(long peerTipBlockNo) {
    peerTip = peerTipBlockNo;
  }
}
