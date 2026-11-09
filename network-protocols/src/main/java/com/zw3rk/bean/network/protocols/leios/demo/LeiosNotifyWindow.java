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
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The request window of ONE LeiosNotify (mux 18) consumer connection: how many {@code
 * MsgLeiosNotificationRequestNext} are outstanding, and the rule that keeps that number at the
 * configured depth.
 *
 * <p><b>Why a window.</b> The upstream producer (ouroboros-consensus leios-prototype {@code
 * a87815094}, {@code ouroboros-consensus-diffusion/.../Ouroboros/Consensus/Network/NodeToNode.hs})
 * pushes every vote as its own {@code MsgLeiosVotes [vote]} from a broadcast subscription ({@code
 * :666}) and queues it only while the peer holds a credit, one credit per outstanding request
 * ({@code :675-676}, the FIXME "Is this dropping messages when we run out of credits?"): a vote
 * that finds no credit is dropped, never retried. A consumer that keeps ONE request outstanding
 * therefore receives at most one vote per round trip and loses the rest of every burst. The Haskell
 * client keeps {@code leiosNotifyPipelineDepth} = 100 requests outstanding ({@code :514}, {@code
 * :1679-1680}); the producer refuses a 101st with {@code ExcessiveRequests} ({@code :638-639}, the
 * check is {@code n == depth} before the increment, so 100 outstanding is legal and 101 is not).
 *
 * <p><b>The rule.</b> Before each receive the window is topped up to {@link #depth()} requests;
 * each reply received frees one slot. On a fresh connection the first receive therefore sends the
 * whole window, and every later receive sends exactly one request to replace the reply just taken.
 * Depth 1 is the pre-pipelining loop exactly — request, receive, request, receive — byte for byte
 * and in the same order.
 *
 * <p><b>Counting.</b> {@link #outstanding()} is requests sent minus replies received on this
 * connection, so it includes replies already in flight; that is an upper bound on the credits the
 * producer holds, and it never exceeds {@link #depth()} ≤ {@link #MAX_DEPTH}. A window belongs to
 * one connection: a reconnect, or a new mux, builds a new window that starts at zero. A window is
 * driven by the one thread that reads the connection's notify channel; it is not thread-safe. Under
 * {@link WireGeneration#W41} {@link LeiosNotifyConsumer#quit(MuxChannel, WireGeneration, int)} is
 * given {@link #outstanding()} so it reads every reply still owed before {@code MsgDone}.
 */
public final class LeiosNotifyWindow {

  private static final System.Logger LOG = System.getLogger(LeiosNotifyWindow.class.getName());

  /**
   * The request depth, per connection. Absent, blank, {@code true}/{@code on} or unparsable =
   * {@link #DEFAULT_DEPTH}. {@code 0}, {@code 1}, {@code false}/{@code off} or a negative number =
   * one outstanding request, the pre-pipelining loop. {@code N} in 2..100 = N outstanding. Values
   * above {@link #MAX_DEPTH} are clamped to it.
   */
  public static final String DEPTH_PROPERTY = "cardano.bean.leios.notifyPipelineDepth";

  /**
   * Upstream's {@code leiosNotifyPipelineDepth} at {@code a87815094}: the producer counts 100
   * outstanding requests as legal and throws {@code ExcessiveRequests} on the 101st. Never exceed.
   */
  public static final int MAX_DEPTH = 100;

  /**
   * The default depth, 64. It sits well inside upstream's bound, so a credit counted differently by
   * the producer (a reply in flight, a reconnect race) cannot reach {@code ExcessiveRequests},
   * which ends the connection. This depth ran on magic-164 from 2026-11-04 with 0 {@code
   * ExcessiveRequests}; no other depth was measured there.
   */
  public static final int DEFAULT_DEPTH = 64;

  private static final AtomicBoolean BOOT_LOGGED = new AtomicBoolean();

  private final int depth;
  private final LeiosNotifyPipelineStats.Link stats;
  private int outstanding;
  private long lastReturnNanos;

  /**
   * A window of {@code depth} requests; {@code stats} is this connection's counters, or {@code
   * null} for none.
   */
  LeiosNotifyWindow(int depth, LeiosNotifyPipelineStats.Link stats) {
    if (depth < 1 || depth > MAX_DEPTH) {
      throw new IllegalArgumentException(
          "LeiosNotify pipeline depth must be in 1.." + MAX_DEPTH + ": " + depth);
    }
    this.depth = depth;
    this.stats = stats;
  }

  /** One outstanding request and no counters: today's loop, for the per-batch entry points. */
  static LeiosNotifyWindow single() {
    return new LeiosNotifyWindow(1, null);
  }

  /**
   * The window for a new connection: the {@link #DEPTH_PROPERTY} depth; at depth above 1 it reports
   * into {@link LeiosNotifyPipelineStats#shared()} under {@code role:peer}. Depth 1 registers
   * nothing.
   */
  public static LeiosNotifyWindow forConnection(String role, String peer) {
    int depth = configuredDepth();
    return new LeiosNotifyWindow(
        depth, depth > 1 ? LeiosNotifyPipelineStats.shared().connect(role + ":" + peer) : null);
  }

  /** The configured depth, read from {@link #DEPTH_PROPERTY} now. */
  public static int configuredDepth() {
    return resolveDepth(System.getProperty(DEPTH_PROPERTY));
  }

  /** {@link #DEPTH_PROPERTY}'s value as a depth in 1..{@link #MAX_DEPTH}; see the property. */
  static int resolveDepth(String value) {
    if (value == null || value.isBlank()) {
      return DEFAULT_DEPTH;
    }
    String v = value.trim();
    if (v.equalsIgnoreCase("true") || v.equalsIgnoreCase("on")) {
      return DEFAULT_DEPTH;
    }
    if (v.equalsIgnoreCase("false") || v.equalsIgnoreCase("off")) {
      return 1;
    }
    if (!v.matches("[+-]?\\d+")) {
      return DEFAULT_DEPTH;
    }
    if (v.startsWith("-")) {
      return 1;
    }
    // Digits only: compare as a number of any length, so a value past int range clamps too.
    String digits = v.replaceFirst("^\\+?0*", "");
    if (digits.length() > 3) {
      return MAX_DEPTH;
    }
    int n = digits.isEmpty() ? 0 : Integer.parseInt(digits);
    return n <= 1 ? 1 : Math.min(n, MAX_DEPTH);
  }

  /**
   * Log the effective depth, once per process (boot). Returns the line, for tests and for a caller
   * that wants it in its own boot summary.
   */
  public static String logEffectiveDepthOnce() {
    String raw = System.getProperty(DEPTH_PROPERTY);
    int depth = resolveDepth(raw);
    String line =
        "🌿 LeiosNotify pipelining: "
            + DEPTH_PROPERTY
            + "="
            + (raw == null ? "<unset>" : raw)
            + " → depth "
            + depth
            + (depth == 1
                ? " (one outstanding request per peer: the pre-pipelining loop)"
                : " outstanding requests per peer (upstream max "
                    + MAX_DEPTH
                    + "); EB fetch moved off the standing receive loop");
    if (BOOT_LOGGED.compareAndSet(false, true)) {
      LOG.log(System.Logger.Level.INFO, line);
    }
    return line;
  }

  /** The configured number of outstanding requests. */
  public int depth() {
    return depth;
  }

  /** Requests sent minus replies received on this connection (in-flight replies included). */
  public int outstanding() {
    return outstanding;
  }

  /**
   * Top the window up, then receive the next item: the producer's reply to the oldest outstanding
   * request. Untimed, as {@link MuxChannel#receiveItem()} is; the callers' inactivity watchdogs
   * close the mux to end a quiet wait.
   */
  public byte[] receive(MuxChannel notify, WireGeneration wire) {
    long enter = System.nanoTime();
    if (stats != null && lastReturnNanos != 0) {
      stats.busyNanos.add(enter - lastReturnNanos);
    }
    fill(notify, wire);
    byte[] item = notify.receiveItem();
    replied();
    lastReturnNanos = System.nanoTime();
    if (stats != null) {
      stats.waitNanos.add(lastReturnNanos - enter);
    }
    return item;
  }

  /** Send requests until {@link #depth()} are outstanding. */
  void fill(MuxChannel notify, WireGeneration wire) {
    while (outstanding < depth) {
      LeiosNotifyConsumer.requestNext(notify, wire);
      outstanding++;
      if (stats != null) {
        stats.requests.increment();
      }
    }
    if (stats != null) {
      stats.outstanding.set(outstanding);
    }
  }

  /** One reply arrived: it answers the oldest outstanding request. */
  void replied() {
    if (outstanding <= 0) {
      throw new ProtocolException("LeiosNotify: a reply with no request outstanding");
    }
    outstanding--;
    if (stats != null) {
      stats.replies.increment();
      stats.outstanding.set(outstanding);
    }
  }

  /**
   * End the protocol on this connection: {@link LeiosNotifyConsumer#quit(MuxChannel,
   * WireGeneration, int)} with every request still outstanding, so under {@link WireGeneration#W41}
   * the quit reads each owed reply before {@code MsgDone}. W36 sends nothing (and the requests stay
   * outstanding until the bearer closes).
   */
  public void quit(MuxChannel notify, WireGeneration wire) {
    LeiosNotifyConsumer.quit(notify, wire, outstanding);
    if (wire.atLeast(WireGeneration.W41)) {
      outstanding = 0;
      if (stats != null) {
        stats.outstanding.set(0);
        stats.quits.increment();
      }
    }
  }

  /** Count what {@code message} carried, for the per-link status. */
  public void observe(DemoLeiosNotify message) {
    if (stats == null) {
      return;
    }
    switch (message) {
      case DemoLeiosNotify.Votes v -> {
        stats.voteMessages.increment();
        stats.votes.add(v.votes().size());
      }
      case DemoLeiosNotify.BlockOffer ignored -> stats.offers.increment();
      case DemoLeiosNotify.BlockTxsOffer ignored -> stats.offers.increment();
      case DemoLeiosNotify.BlockAnnouncement ignored -> stats.announcements.increment();
      default -> {}
    }
  }

  /** This connection's counters, or {@code null} when it keeps none. */
  LeiosNotifyPipelineStats.Link stats() {
    return stats;
  }

  /** The connection ended: its outstanding gauge drops to zero. Idempotent. */
  public void close() {
    if (stats != null) {
      stats.disconnect();
    }
  }
}
