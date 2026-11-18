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

import java.util.OptionalLong;

/**
 * The 30-second {@code 📶 sync} status line every node kind logs (mithril-boot-stall, 2026-11-18).
 *
 * <p>Before it, a relay logged no line that named its own tip or its distance from the network: the
 * {@code 📊 lat[30s] … behind wall-clock} line is producer-only (ProducerWiring), and a fresh
 * Mithril boot whose every peer was refused looked healthy except for per-peer warnings. This class
 * is the pure part: one {@link Sample} per tick, the {@link Reason} nothing was adopted, and the
 * line. {@link SyncStatusReporter} takes the samples and logs.
 */
final class SyncStatus {

  /** Behind wall-clock by less than this, a tip that did not move is quiet, not stalled. */
  static final long AT_TIP_MILLIS = 120_000L;

  private SyncStatus() {}

  /**
   * Peer counts of the multi-peer follower, or {@link #SINGLE_PEER} on the single-peer path, which
   * has one upstream and no registry.
   *
   * @param connected sessions open now
   * @param withCandidate peers whose candidate chain has at least one header
   * @param banned peers banned for this process
   */
  record Peers(int connected, int withCandidate, int banned) {
    static final Peers SINGLE_PEER = new Peers(-1, -1, -1);

    boolean singlePeer() {
      return connected < 0;
    }
  }

  /**
   * Cumulative "not adopted" evidence. Each reason reads the change between two samples.
   *
   * @param hashOnlyAnchors fragments refused for a hash-only anchor (M3)
   * @param gateHeld branches the ledger gate could not judge (held under ENFORCE)
   * @param gateInvalid branches the ledger gate judged invalid (phase-1 or phase-2)
   */
  record Counters(long hashOnlyAnchors, long gateHeld, long gateInvalid) {
    static final Counters NONE = new Counters(0, 0, 0);
  }

  /**
   * One observation.
   *
   * @param nowMillis wall-clock time of the sample
   * @param tipBlockNo our chain tip's block number, empty on an empty store
   * @param positionSlot our tip's slot, or the snapshot slot on an empty store, or empty
   * @param positionPosixMillis wall-clock time of {@code positionSlot}, empty if unknown
   * @param bestPeerBlockNo the highest candidate block number any peer offers, empty if none
   */
  record Sample(
      long nowMillis,
      OptionalLong tipBlockNo,
      OptionalLong positionSlot,
      OptionalLong positionPosixMillis,
      OptionalLong bestPeerBlockNo,
      Peers peers,
      Counters counters) {

    /** Milliseconds behind wall-clock, or empty when the slot clock is unknown. */
    OptionalLong behindMillis() {
      return positionPosixMillis.isPresent()
          ? OptionalLong.of(Math.max(0L, nowMillis - positionPosixMillis.getAsLong()))
          : OptionalLong.empty();
    }
  }

  /** Why the tip moved or did not, most specific first. */
  enum Reason {
    ADVANCING("advancing"),
    AT_TIP("at the tip (quiet)"),
    NO_PEERS("no peer connected (check --peers / --ledger-peers, DNS and outbound firewall)"),
    ALL_PEERS_BANNED("every peer is banned for this process"),
    HASH_ONLY_ANCHOR(
        "peers refused: our anchor has no block number/slot (hash-only anchor, M3); on a fresh"
            + " snapshot boot this is the mithril-boot-stall, see docs/mithril.md"),
    LEDGER_GATE_HELD(
        "branches held: the ledger gate cannot judge them (state at their ancestor not retained)"),
    LEDGER_GATE_REFUSED("branches refused: the ledger gate judged them invalid"),
    NO_CANDIDATE("peers connected, but none has offered a candidate chain yet"),
    NO_PEER_AHEAD("no peer offers a longer chain than ours"),
    SINGLE_PEER_QUIET("the single upstream delivered nothing (see the follower lines)"),
    UNKNOWN("a peer is ahead, but nothing was adopted");

    private final String text;

    Reason(String text) {
      this.text = text;
    }

    String text() {
      return text;
    }

    /** Whether this reason is healthy (INFO) rather than a reason to look (WARNING). */
    boolean healthy() {
      return this == ADVANCING || this == AT_TIP;
    }
  }

  /** The reason for the change from {@code prev} to {@code now}. */
  static Reason reason(Sample prev, Sample now) {
    if (advanced(prev, now)) {
      return Reason.ADVANCING;
    }
    Peers p = now.peers();
    Counters d = delta(prev.counters(), now.counters());
    if (!p.singlePeer() && p.connected() == 0) {
      return p.banned() > 0 ? Reason.ALL_PEERS_BANNED : Reason.NO_PEERS;
    }
    if (d.hashOnlyAnchors() > 0) {
      return Reason.HASH_ONLY_ANCHOR;
    }
    if (d.gateHeld() > 0) {
      return Reason.LEDGER_GATE_HELD;
    }
    if (d.gateInvalid() > 0) {
      return Reason.LEDGER_GATE_REFUSED;
    }
    OptionalLong behind = now.behindMillis();
    if (behind.isPresent() && behind.getAsLong() < AT_TIP_MILLIS) {
      return Reason.AT_TIP;
    }
    if (p.singlePeer()) {
      return Reason.SINGLE_PEER_QUIET;
    }
    if (p.withCandidate() == 0) {
      return Reason.NO_CANDIDATE;
    }
    long tip = now.tipBlockNo().orElse(Long.MIN_VALUE);
    if (now.bestPeerBlockNo().isEmpty() || now.bestPeerBlockNo().getAsLong() <= tip) {
      return Reason.NO_PEER_AHEAD;
    }
    return Reason.UNKNOWN;
  }

  /** Whether our tip's block number rose between the samples (or the store gained its first). */
  static boolean advanced(Sample prev, Sample now) {
    if (now.tipBlockNo().isEmpty()) {
      return false;
    }
    return prev.tipBlockNo().isEmpty()
        || now.tipBlockNo().getAsLong() > prev.tipBlockNo().getAsLong();
  }

  /** The one-line status. */
  static String line(Sample prev, Sample now, Reason reason) {
    StringBuilder b = new StringBuilder("📶 sync: tip ");
    if (now.tipBlockNo().isPresent()) {
      b.append("blk ").append(now.tipBlockNo().getAsLong());
      now.positionSlot().ifPresent(s -> b.append(" slot ").append(s));
    } else {
      b.append("none (empty store");
      now.positionSlot().ifPresent(s -> b.append(", at snapshot slot ").append(s));
      b.append(')');
    }
    OptionalLong behind = now.behindMillis();
    b.append(
        behind.isPresent()
            ? " (behind wall-clock " + behind.getAsLong() / 1000 + "s)"
            : " (wall-clock unknown)");
    b.append(" | best peer ");
    if (now.bestPeerBlockNo().isPresent()) {
      long best = now.bestPeerBlockNo().getAsLong();
      b.append("blk ").append(best);
      now.tipBlockNo().ifPresent(t -> b.append(String.format(" (%+d)", best - t)));
    } else {
      b.append(now.peers().singlePeer() ? "n/a (single-peer)" : "none");
    }
    Peers p = now.peers();
    if (p.singlePeer()) {
      b.append(" | peers single-peer");
    } else {
      b.append(" | peers connected=")
          .append(p.connected())
          .append(" candidates=")
          .append(p.withCandidate())
          .append(" banned=")
          .append(p.banned());
    }
    long seconds = Math.max(1L, (now.nowMillis() - prev.nowMillis()) / 1000);
    if (now.tipBlockNo().isPresent() && prev.tipBlockNo().isEmpty()) {
      b.append(" | first block(s) in ").append(seconds).append('s'); // the store was empty
    } else {
      long gained =
          now.tipBlockNo().isPresent()
              ? now.tipBlockNo().getAsLong() - prev.tipBlockNo().getAsLong()
              : 0;
      b.append(" | +").append(Math.max(0L, gained)).append(" blk/").append(seconds).append('s');
    }
    Counters d = delta(prev.counters(), now.counters());
    if (d.hashOnlyAnchors() + d.gateHeld() + d.gateInvalid() > 0) {
      b.append(" | not-adopted m3=")
          .append(d.hashOnlyAnchors())
          .append(" held=")
          .append(d.gateHeld())
          .append(" invalid=")
          .append(d.gateInvalid());
    }
    b.append(" | ").append(reason.healthy() ? "" : "NOT ADVANCING: ").append(reason.text());
    return b.toString();
  }

  private static Counters delta(Counters a, Counters b) {
    return new Counters(
        Math.max(0L, b.hashOnlyAnchors() - a.hashOnlyAnchors()),
        Math.max(0L, b.gateHeld() - a.gateHeld()),
        Math.max(0L, b.gateInvalid() - a.gateInvalid()));
  }
}
