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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.node.forge.ForgeEbAdaptive;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;
import java.util.function.Predicate;

/**
 * E35 inputs: collects what happened to the EBs WE announced and feeds {@link ForgeEbAdaptive}.
 *
 * <p>Per own EB it joins four facts, each from the place that already knows it:
 *
 * <ul>
 *   <li>the EB's size and the cap it was forged under: {@link #noteOwnEb}, called when the
 *       announcing RB is appended ({@code LeiosProducerService.announce});
 *   <li>the announcing RB's hash and slot: {@link #noteAnnounced}, called from {@code
 *       onRbAnnouncement} (a self-forged RB is observed at forge time);
 *   <li>the arrival time of every ACCEPTED peer vote on that RB, measured from the announce slot's
 *       onset: {@link #noteVote}, called from {@code onDemoVotes} (the relay store's vote
 *       observer). Arrival at this node is a proxy for arrival at a Haskell voter;
 *   <li>the tally: {@link TallyProbe}, the signed-weight fraction of the announcing RB's {@code
 *       RbContext} (the figure the 🌿 status line prints as {@code best-tally}).
 * </ul>
 *
 * <p>{@link #tick} runs from the vote pulse. It snapshots the tally the first time the vote
 * deadline has passed, and evaluates an EB only once {@code deadline + certification gap} has
 * passed too, so a read is never premature. An EB whose RB is no longer on the chain at that point
 * is orphaned and ignored (it says nothing about voters). Pending state is bounded.
 */
public final class LeiosEbAdaptiveTracker {

  private static final System.Logger LOG = System.getLogger(LeiosEbAdaptiveTracker.class.getName());

  /** Most own EBs followed at once; the oldest is dropped (counted) beyond this. */
  static final int MAX_PENDING = 64;

  /** Most vote arrivals kept per EB (a committee has far fewer seats). */
  static final int MAX_VOTES = 1024;

  /** Slots after the evaluation point before an EB still without an RB is given up. */
  static final long EXPIRE_SLOTS = 600;

  /** The tally of one announcing RB. */
  public record Tally(int signers, double fraction, double tau) {}

  /** Where the tally comes from. */
  @FunctionalInterface
  public interface TallyProbe {
    Optional<Tally> at(byte[] rbHash);
  }

  /** Slot arithmetic of the vote window, from the parameters in force at the announce slot. */
  public interface Window {
    /** The last slot a vote is in time. */
    long deadlineSlot(long announceSlot);

    /** Slots from the announcement to the earliest certifying block. */
    long certificationGap(long announceSlot);
  }

  private static final class Pending {
    final String ebKey;
    final int txs;
    final long bytes;
    final long capAtForge;
    byte[] rbHash;
    String rbKey;
    long announceSlot = -1;
    long lastSeenSlot;
    final List<Long> offsetsMs = new ArrayList<>();
    Tally atDeadline;

    Pending(String ebKey, int txs, long bytes, long capAtForge) {
      this.ebKey = ebKey;
      this.txs = txs;
      this.bytes = bytes;
      this.capAtForge = capAtForge;
    }
  }

  private final ForgeEbAdaptive controller;
  private final TallyProbe tallies;
  private final Window window;
  private final LongUnaryOperator slotStartMillis;
  private final Predicate<byte[]> onChain;
  private final LongSupplier appliedCap;
  private final Map<String, Pending> byEb = new LinkedHashMap<>();
  private long lastSummaryMillis;

  private final AtomicLong orphaned = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong expired = new AtomicLong();

  /**
   * @param slotStartMillis the wall-clock epoch milliseconds a slot starts at (the onset)
   * @param onChain whether the announcing RB is still on our chain; false = orphaned
   * @param appliedCap the tx cap the forge applies right now (0 = none)
   */
  public LeiosEbAdaptiveTracker(
      ForgeEbAdaptive controller,
      TallyProbe tallies,
      Window window,
      LongUnaryOperator slotStartMillis,
      Predicate<byte[]> onChain,
      LongSupplier appliedCap) {
    this.controller = controller;
    this.tallies = tallies;
    this.window = window;
    this.slotStartMillis = slotStartMillis;
    this.onChain = onChain;
    this.appliedCap = appliedCap;
  }

  public ForgeEbAdaptive controller() {
    return controller;
  }

  private static String key(byte[] hash) {
    return HexFormat.of().formatHex(hash);
  }

  private static String shortHex(byte[] hash) {
    String h = key(hash);
    return h.length() > 8 ? h.substring(0, 8) : h;
  }

  /** An EB of ours was appended (the announcing RB is in the chain). */
  public synchronized void noteOwnEb(byte[] ebHash, int txs, long bytes) {
    if (txs <= 0) {
      return;
    }
    byEb.put(key(ebHash), new Pending(key(ebHash), txs, bytes, appliedCap.getAsLong()));
    while (byEb.size() > MAX_PENDING) {
      var it = byEb.entrySet().iterator();
      it.next();
      it.remove();
      dropped.incrementAndGet();
    }
  }

  /** An announcing RB was observed; a no-op unless its EB is one of ours. */
  public synchronized void noteAnnounced(byte[] rbHash, long announceSlot, byte[] ebHash) {
    Pending p = byEb.get(key(ebHash));
    if (p != null && p.rbHash == null) {
      p.rbHash = rbHash.clone();
      p.rbKey = key(rbHash);
      p.announceSlot = announceSlot;
      p.lastSeenSlot = announceSlot;
    }
  }

  /** Whether {@code rbHash} announces an EB of ours that is still being followed. */
  public synchronized boolean follows(byte[] rbHash) {
    String k = key(rbHash);
    for (Pending p : byEb.values()) {
      if (k.equals(p.rbKey)) {
        return true;
      }
    }
    return false;
  }

  /** A peer vote on {@code rbHash} was ACCEPTED by the tally at {@code arrivalMillis}. */
  public synchronized void noteVote(byte[] rbHash, long arrivalMillis) {
    String k = key(rbHash);
    for (Pending p : byEb.values()) {
      if (k.equals(p.rbKey)) {
        if (p.offsetsMs.size() < MAX_VOTES) {
          p.offsetsMs.add(arrivalMillis - slotStartMillis.applyAsLong(p.announceSlot));
        }
        return;
      }
    }
  }

  /**
   * Advance to {@code nowSlot}: snapshot tallies past their deadline and evaluate the EBs whose
   * window and certification gap have both passed.
   */
  public void tick(long nowSlot) {
    List<ForgeEbAdaptive.Outcome> ready = new ArrayList<>();
    synchronized (this) {
      var it = byEb.entrySet().iterator();
      while (it.hasNext()) {
        Pending p = it.next().getValue();
        if (p.rbHash == null) {
          continue; // the announcement is not observed yet; the cap on pending bounds this
        }
        long deadline = window.deadlineSlot(p.announceSlot);
        if (nowSlot <= deadline) {
          continue;
        }
        if (p.atDeadline == null) {
          p.atDeadline = tallies.at(p.rbHash).orElse(null);
        }
        long evalSlot = deadline + window.certificationGap(p.announceSlot);
        if (nowSlot < evalSlot) {
          continue;
        }
        if (p.atDeadline == null) {
          if (nowSlot > evalSlot + EXPIRE_SLOTS) {
            it.remove();
            expired.incrementAndGet();
          }
          continue;
        }
        it.remove();
        if (!onChain.test(p.rbHash)) {
          orphaned.incrementAndGet();
          LOG.log(
              System.Logger.Level.INFO,
              "📐 eb-adaptive: ignoring orphaned rb=" + shortHex(p.rbHash) + " (not on our chain)");
          continue;
        }
        long lateAfter = controller.config().lateAfterMs();
        long[] offsets = p.offsetsMs.stream().mapToLong(Long::longValue).toArray();
        int late = (int) java.util.Arrays.stream(offsets).filter(o -> o > lateAfter).count();
        ready.add(
            new ForgeEbAdaptive.Outcome(
                shortHex(p.rbHash),
                p.txs,
                p.bytes,
                p.capAtForge,
                p.atDeadline.fraction(),
                p.atDeadline.tau(),
                p.atDeadline.signers(),
                ForgeEbAdaptive.p90(offsets),
                late));
      }
    }
    for (ForgeEbAdaptive.Outcome o : ready) {
      controller.onOutcome(o); // outside the tracker monitor: it logs and writes a file
    }
  }

  /** The 5-minute summary, when due at {@code nowMillis}; empty otherwise. */
  public synchronized Optional<String> summaryDue(long nowMillis) {
    if (nowMillis - lastSummaryMillis < controller.config().summaryMillis()) {
      return Optional.empty();
    }
    lastSummaryMillis = nowMillis;
    return Optional.of(
        controller.summaryLine()
            + " pending="
            + byEb.size()
            + " orphaned="
            + orphaned.get()
            + " expired="
            + expired.get()
            + " dropped="
            + dropped.get());
  }

  public long orphanedCount() {
    return orphaned.get();
  }

  public synchronized int pendingCount() {
    return byEb.size();
  }
}
