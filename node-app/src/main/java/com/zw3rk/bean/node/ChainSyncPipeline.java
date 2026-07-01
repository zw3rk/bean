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

/**
 * The pipelined-ChainSync <b>window state machine</b>: the pure core that lets the multi-peer
 * follow keep several {@code MsgRequestNext} in flight at once, so a header backlog drains in ~one
 * RTT per window instead of one RTT per header.
 *
 * <p><b>Why it matters (the producer's dominant on-chain loss).</b> The live Preview producer lost
 * ~33 % of its forged blocks to <em>forge-on-stale-tip</em>: at a leader slot its adopted tip
 * lagged the network, so the block was born on a losing fork and orphaned (53/159 forges;
 * lode/plan/adoption-latency.md). The root is that {@code MultiPeerFollower} drove ChainSync
 * <em>synchronously</em> — one request per round-trip per peer — so after any stall/churn/burst it
 * drained the backlog one block per RTT and its candidate tip trailed for many RTTs. Pipelining is
 * the fix ({@code NodeFollower} already does this; this ports the proven window to the multi-peer
 * follow). See also {@code MultiPeerFollower.pipelinedReceive}.
 *
 * <p><b>The protocol subtlety this encodes (the #1 correctness risk).</b> Each pipelined request
 * gets exactly one <em>final</em> reply (RollForward / RollBackward / Done); a request that has
 * reached the peer's tip first gets an intermediate {@code AwaitReply}, with its final Roll* still
 * to come. So {@code AwaitReply} must <b>not</b> free a window slot — only a final reply does.
 * Getting that accounting wrong desynchronises the window (over- or under-requesting). Every case
 * is pinned in {@code ChainSyncPipelineTest}.
 *
 * <p>Not thread-safe: one instance is confined to a single peer's consume loop (its own virtual
 * thread), exactly like the loop's other per-peer state.
 */
public final class ChainSyncPipeline {

  /** A peer tip we have not learned yet (before the first RollForward). */
  private static final long UNKNOWN_TIP = Long.MIN_VALUE;

  /** How many requests to keep in flight (clamped ≥ 1, so the window can never stall progress). */
  private final int depth;

  /**
   * The peer's best-known tip block number, or {@link #UNKNOWN_TIP} until the first RollForward.
   */
  private long peerTip = UNKNOWN_TIP;

  /** Requests sent but not yet answered by a final reply. Never exceeds {@link #depth}. */
  private int inFlight;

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
   * The window target given the caller's current {@code received} (its highest header's block
   * number, or {@link #UNKNOWN_TIP} when no header has been adopted yet). Never request past the
   * peer's tip — a request that reaches it blocks on {@code AwaitReply}, wasting a slot — but
   * always keep at least one in flight to make progress / await the next block at the tip.
   */
  public int target(long received) {
    long distance =
        (peerTip == UNKNOWN_TIP || received == UNKNOWN_TIP) ? depth : (peerTip - received);
    return (int) Math.max(1L, Math.min((long) depth, distance));
  }

  /**
   * Fill the window: return how many {@code sendRequestNext} the caller should issue now to reach
   * {@link #target(long)}, and record them as in flight. Zero when the window is already full.
   */
  public int topUp(long received) {
    int toSend = Math.max(0, target(received) - inFlight);
    inFlight += toSend;
    return toSend;
  }

  /**
   * An {@code AwaitReply} arrived: the request reached the tip and its final Roll* is still coming,
   * so it stays in flight — do <em>not</em> free a slot.
   */
  public void onAwaitReply() {
    // Intentionally no state change: the request remains outstanding until its final reply.
  }

  /** A final reply (RollForward / RollBackward / Done) answered one request — free its slot. */
  public void onFinalReply() {
    if (inFlight > 0) {
      inFlight--;
    }
  }

  /** Refresh the peer's announced tip from a RollForward (monotonic; never regresses). */
  public void observePeerTip(long peerTipBlockNo) {
    peerTip = Math.max(peerTip, peerTipBlockNo);
  }
}
