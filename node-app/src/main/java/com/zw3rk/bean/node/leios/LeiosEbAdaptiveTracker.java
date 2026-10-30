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

  /** What our chain says about the RBs after an announcing RB. */
  @FunctionalInterface
  public interface ChainProbe {
    /**
     * The slot of the first block after {@code rbHash} on our chain whose slot is at least {@code
     * minSlot}, the first RB that could carry the certificate; empty while there is none yet.
     */
    java.util.OptionalLong firstAtOrAfter(byte[] rbHash, long minSlot);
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
    double maxFraction;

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
  private final ChainProbe chain;
  private final Map<String, Long> certified =
      new LinkedHashMap<>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
          return size() > 512;
        }
      };
  private final LongSupplier appliedCap;
  private final Map<String, Pending> byEb = new LinkedHashMap<>();
  private long lastSummaryMillis;

  private final AtomicLong orphaned = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong expired = new AtomicLong();
  private final AtomicLong unknown = new AtomicLong();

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
      ChainProbe chain,
      LongSupplier appliedCap) {
    this.chain = chain;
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

  /** A VALID certificate for {@code announcerHash} was observed in the RB at {@code slot}. */
  public synchronized void noteCertified(byte[] announcerHash, long slot) {
    certified.putIfAbsent(key(announcerHash), slot);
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
   * Advance to {@code nowSlot}: snapshot tallies past their deadline and decide the EBs whose
   * window and certification gap have both passed.
   *
   * <p>The verdict is the network's (see {@link ForgeEbAdaptive}): CERTIFIED when a certificate
   * for the RB was observed in a later RB; NOT certified when the first RB that could certify it
   * (slot at least announce + gap + 1, one slot more than the bound so a strict-versus-inclusive
   * gap rule can never turn a ruled-out RB into a miss) was adopted, two slots have passed so its
   * fold has run, no certificate was seen and bean's own tally never reached tau; UNKNOWN
   * otherwise: no such RB yet (the EB stays pending until it expires), or bean's tally reached tau
   * yet no certificate formed (ambiguous: ignored, counted).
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
          if (p.atDeadline != null) {
            p.maxFraction = p.atDeadline.fraction();
          }
        }
        long gap = window.certificationGap(p.announceSlot);
        long evalSlot = deadline + gap;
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
        tallies.at(p.rbHash).ifPresent(t -> p.maxFraction = Math.max(p.maxFraction, t.fraction()));
        if (!onChain.test(p.rbHash)) {
          it.remove();
          orphaned.incrementAndGet();
          LOG.log(
              System.Logger.Level.INFO,
              "📐 eb-adaptive: ignoring orphaned rb=" + shortHex(p.rbHash) + " (not on our chain)");
          continue;
        }
        boolean isCertified = certified.containsKey(p.rbKey);
        if (!isCertified) {
          java.util.OptionalLong certifier =
              chain.firstAtOrAfter(p.rbHash, p.announceSlot + gap + 1);
          if (certifier.isEmpty() || nowSlot < certifier.getAsLong() + 2) {
            if (nowSlot > evalSlot + EXPIRE_SLOTS) {
              it.remove();
              unknown.incrementAndGet();
            }
            continue; // no RB could have certified it yet: UNKNOWN, do not count either way
          }
          if (p.maxFraction >= p.atDeadline.tau()) {
            it.remove();
            unknown.incrementAndGet();
            LOG.log(
                System.Logger.Level.INFO,
                "📐 eb-adaptive: ignoring rb="
                    + shortHex(p.rbHash)
                    + ": bean's tally reached tau but no certificate was seen (ambiguous)");
            continue;
          }
        }
        it.remove();
        long lateAfter = controller.config().lateAfterMs();
        long[] offsets = p.offsetsMs.stream().mapToLong(Long::longValue).toArray();
        int late = (int) java.util.Arrays.stream(offsets).filter(o -> o > lateAfter).count();
        ready.add(
            new ForgeEbAdaptive.Outcome(
                shortHex(p.rbHash),
                p.txs,
                p.bytes,
                p.capAtForge,
                isCertified,
                p.maxFraction,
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
            + " unknown="
            + unknown.get()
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
