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

import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongPredicate;

/**
 * BF-6 / LEIOS-W51 N7: a restart must not forfeit a committee vote round.
 *
 * <p><b>The gap.</b> Bean's vote gate ({@code LeiosProducerService.tryVoteRespin}) needs two
 * in-memory facts: an announcing-RB voting context (registered only when a header or block is
 * adopted, {@code onRbAnnouncement}) and a held closure (the CIP map or the demo relay store). A
 * restart empties both. The boot replay folds the local chain through the pre-observer sink on
 * purpose (no voting contexts), the follow re-intersects at the stored tip so the announcing RB's
 * header is never re-delivered, and the durable {@code EbTxStore} is never consulted by the vote
 * gate. So an EB acquired before the restart, whose window is still open after it, produced no
 * vote. Upstream has the same hole ({@code Decision.hs:448-488}: startup seeds complete closures as
 * {@code BodyAcquired} without re-emitting {@code AcquiredEbTxs}); the audit's fix is to re-emit.
 *
 * <p><b>The fix.</b> On the first vote tick that has a {@link Source}, read back every announcing
 * RB on the local chain whose window is still open and whose closure is stored, and re-emit its
 * acquisition into the vote path exactly as a live arrival does: pin the acquisition timing, make
 * the closure held, register the voting context. Every vote gate then runs unchanged — selected tip
 * is the announcer, window, committee seat and key, the closure check, the epoch binding. A closure
 * whose bytes no longer hash to its EB (the BF-3 re-hash) is never re-emitted, whatever the store's
 * own re-hash mode, and a window already closed is never re-opened.
 *
 * <p><b>Why a re-cast is safe.</b> A vote signs only the announcing RB hash with a deterministic
 * BLS key, so a re-cast is byte-identical to the pre-restart vote: a duplicate, never an
 * equivocation. Within one process the vote stays at most once per (RB, seat): this runs once,
 * {@code onRbAnnouncement} is {@code computeIfAbsent} per RB, and the context's own-vote
 * reservation is per seat.
 *
 * <p>Default on; {@code -Dcardano.bean.leios.restartReemit=false} turns it off (the boot wiring
 * then installs no source).
 */
public final class LeiosRestartReemit {

  private static final System.Logger LOG = System.getLogger(LeiosRestartReemit.class.getName());

  /** The opt-out property; anything but {@code false} keeps the re-emission on. */
  public static final String PROPERTY = "cardano.bean.leios.restartReemit";

  /** Whether the re-emission is on: the default, unless {@link #PROPERTY} is {@code false}. */
  public static boolean enabled(String value) {
    return value == null || !"false".equalsIgnoreCase(value.trim());
  }

  /** One pre-restart closure acquisition read back from durable storage. */
  public record StoredAcquisition(
      byte[] rbHash, long announceSlot, byte[] ebHash, List<byte[]> closure) {
    public StoredAcquisition {
      Objects.requireNonNull(rbHash, "rbHash");
      Objects.requireNonNull(ebHash, "ebHash");
      Objects.requireNonNull(closure, "closure");
    }
  }

  /** The announcing RBs on the local chain with a stored closure. */
  @FunctionalInterface
  public interface Source {
    /**
     * The announcing RBs on the local chain whose closure is durably stored, newest first. The walk
     * stops at the first block whose slot {@code stillOpen} rejects: its vote window has closed,
     * and so has every older one.
     */
    List<StoredAcquisition> scan(LongPredicate stillOpen);
  }

  private final LeiosProducerService svc;
  private final Source source;
  private final AtomicBoolean ran = new AtomicBoolean();
  private final AtomicLong reemitted = new AtomicLong();
  private final AtomicLong alreadyHeld = new AtomicLong();
  private final AtomicLong windowClosed = new AtomicLong();
  private final AtomicLong rehashRefused = new AtomicLong();
  private final AtomicLong failed = new AtomicLong();

  LeiosRestartReemit(LeiosProducerService svc, Source source) {
    this.svc = Objects.requireNonNull(svc, "svc");
    this.source = Objects.requireNonNull(source, "source");
  }

  /** Acquisitions re-emitted into the vote path (including those whose closure was held). */
  public long reemitted() {
    return reemitted.get();
  }

  /** Re-emitted acquisitions whose closure was already held in memory (nothing deposited). */
  public long alreadyHeld() {
    return alreadyHeld.get();
  }

  /** Stored acquisitions skipped because their vote window had closed. */
  public long windowClosed() {
    return windowClosed.get();
  }

  /** Stored closures refused because they no longer hash to their EB. */
  public long rehashRefused() {
    return rehashRefused.get();
  }

  /** Stored acquisitions whose re-emission threw; the rest of the pass still ran. */
  public long failed() {
    return failed.get();
  }

  /** Whether the one re-emission pass has run. */
  public boolean ran() {
    return ran.get();
  }

  /** The counters, for the log and tests. */
  public String status() {
    return String.format(
        "restart-reemit: reemitted=%d already-held=%d window-closed=%d rehash-refused=%d"
            + " failed=%d",
        reemitted.get(), alreadyHeld.get(), windowClosed.get(), rehashRefused.get(), failed.get());
  }

  /**
   * Run the re-emission once, judged at slot {@code now}. Later calls are no-ops. A failing scan is
   * logged and never stops the vote tick: not re-emitting is the pre-BF-6 behaviour.
   */
  void runOnce(long now) {
    if (ran.get() || !ran.compareAndSet(false, true)) {
      return;
    }
    List<StoredAcquisition> found;
    try {
      found = source.scan(slot -> now <= svc.voteDeadlineSlot(slot, null));
    } catch (RuntimeException failed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🗳 BF-6 restart re-emit: the stored-acquisition scan failed, nothing re-emitted: "
              + failed);
      return;
    }
    for (StoredAcquisition a : found) {
      // One failing acquisition must not skip the rest: the pass never runs again.
      try {
        reemit(a, now);
      } catch (RuntimeException e) {
        failed.incrementAndGet();
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🗳 BF-6 restart re-emit of rb %s (announce slot %d) failed, skipped: %s",
                shortHex(a.rbHash()), a.announceSlot(), e));
      }
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format("🗳 BF-6 %s (scanned=%d, now %d)", status(), found.size(), now));
  }

  private void reemit(StoredAcquisition a, long now) {
    long deadline = svc.voteDeadlineSlot(a.announceSlot(), a.ebHash());
    if (now > deadline) {
      windowClosed.incrementAndGet();
      return; // TooLate: a closed window is never re-opened
    }
    if (!EbTxClosureCheck.commits(a.ebHash(), a.closure())) {
      rehashRefused.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🗳 BF-6 restart re-emit refused: the stored closure of EB %s (rb %s, announce slot"
                  + " %d) no longer hashes to its EB — no vote on it",
              shortHex(a.ebHash()), shortHex(a.rbHash()), a.announceSlot()));
      return;
    }
    if (!svc.depositStoredClosure(a.announceSlot(), a.ebHash(), a.closure())) {
      alreadyHeld.incrementAndGet();
    }
    svc.onRbAnnouncement(a.rbHash(), a.announceSlot(), a.ebHash());
    reemitted.incrementAndGet();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🗳 BF-6 restart re-emit: rb=%s eb=%s announceSlot=%d deadlineSlot=%d now=%d txs=%d —"
                + " stored closure re-acquired into the vote path",
            shortHex(a.rbHash()),
            shortHex(a.ebHash()),
            a.announceSlot(),
            deadline,
            now,
            a.closure().size()));
  }

  private static String shortHex(byte[] b) {
    String h = HexFormat.of().formatHex(b);
    return h.substring(0, Math.min(12, h.length()));
  }
}
