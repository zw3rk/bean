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

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosurePuller;
import com.zw3rk.bean.node.MetricsCsvPath;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Per-announced-EB <b>vote accounting</b> — the {@code ForgeAdoptionLedger} pattern applied to
 * committee votes (owner standard: our pools vote on EVERY announced EB; every miss must be
 * RCA-able individually). Each announcing RB observed gets exactly one final CSV row in {@code
 * vote-ledger-<network>.csv} that either records the cast vote (closure acquisition path + seats
 * signed) or a precisely classified miss:
 *
 * <ul>
 *   <li>{@code CATCHUP_EXPIRED} — the announcement was first observed with its vote window already
 *       past (catch-up/replay). Correctly not voted; <b>not votable</b>, so it never dilutes the
 *       headline metric {@code votable EBs voted / votable EBs} (goal: 100%).
 *   <li>{@code CHAIN_MOVED_PAST} — the chain tip moved past the announcer before the vote gates
 *       aligned (the service labels {@code tip-not-announcer} / {@code window-missed-tip-moved}).
 *       Upstream {@code LeiosVoting.hs} makes tip-equality the deliberate current voting rule and
 *       enumerates {@code ChainTipDoesNotAnnounce} ("chain has moved past") as a LEGITIMATE
 *       non-vote — so this is protocol-prescribed, <b>not votable</b> (excluded from the
 *       denominator exactly like {@code CATCHUP_EXPIRED}), never an actionable miss.
 *   <li>{@code LATE_ANNOUNCE} — the announcement was first observed in its deadline slot itself
 *       ({@code seenSlot == announce+7} on the live parameters) and the service labelled the
 *       non-vote {@code window-missed}. Upstream {@code LeiosVoting.hs} measures the deadline as
 *       the instant {@code onset(announce) + 3·key40 + key41} (rc-2026w44: from the protocol
 *       parameters; 3 s + 4 s live) and refuses a vote when {@code now > deadline} ({@code
 *       TooLate}, ouroboros-consensus {@code 2416493b} lines 321, 377); a block first seen inside
 *       the deadline slot is past that instant whenever the deadline falls on its onset, so the
 *       non-vote is spec-prescribed. Seen the slot before ({@code seenSlot == deadline-1}) it is
 *       still a genuine {@code OTHER}. <b>Not votable</b>, like {@code CATCHUP_EXPIRED}.
 *   <li>{@code NO_CLOSURE_LADDER_EXHAUSTED} — every throwaway-connection rung failed (the puller
 *       gave up).
 *   <li>{@code NO_CLOSURE_TIMEOUT} — the closure never arrived by window close + the salvage
 *       grace (acquisition still pending or never offered).
 *   <li>{@code TOO_LATE_CLOSURE} — the closure DID arrive, but after the vote deadline (its
 *       acquisition path + slot pinpoint the latency).
 *   <li>{@code OTHER} — the closure was held in-window yet no vote was cast, and the service
 *       sweep's per-gate label (no-local-seat / window-missed, in the detail column) names a
 *       gate that is NOT the spec's moved-past rule — a genuinely actionable miss.
 *   <li>{@code UNKNOWN_RB} — peers voted for an RB bean never saw announce (a follow gap). A
 *       sighting is first held in a short grace buffer ({@link #UNKNOWN_RB_GRACE_SLOTS}) because
 *       a peer vote can RACE bean's own announcement observation by seconds (5/11 audited rows
 *       were such phantoms — bean voted the same RB moments later): an announcement (or our own
 *       cast) arriving inside the grace cancels the sighting and annotates the real row {@code
 *       vote-preceded-announce}; only survivors become permanent {@code UNKNOWN_RB} rows.
 *   <li>{@code SHUTDOWN} — the producer stopped mid-window (not votable: the window was
 *       truncated).
 *   <li>{@code EQUIVOCATION} — reserved: bean has no equivocation-detection event yet, so this is
 *       never emitted today; same-announce-slot collisions are surfaced via the detail column.
 * </ul>
 *
 * <p><b>Finalization.</b> A row is finalized when its vote window closes ({@code announce+8} on
 * the respin net) — never earlier, because a late closure still inside the window flips it to
 * voted. A row whose closure has not arrived is additionally held for {@link
 * #LATE_CLOSURE_GRACE_SLOTS} (the throwaway ladder's salvage rungs land ~30–40 s after the
 * announce) so a late closure is attributed as {@code TOO_LATE_CLOSURE} with its path instead of
 * an ambiguous timeout. Finalization is driven by {@link #onSlot} off the vote pulse.
 *
 * <p><b>Bounded state.</b> Pending rows are capped at {@link #MAX_PENDING}; an evicted row is
 * still <em>written</em> (self-labelled {@code evicted-pending-overflow}) so every announced EB
 * keeps its row. The unknown-RB grace buffer ({@link #MAX_UNKNOWN_PENDING}) and dedup set are
 * likewise bounded (an evicted sighting finalizes immediately, self-labelled). Mutable state is confined behind one
 * monitor ({@code lock}) — event rates are the RB announcement rate (~seconds apart), so a single
 * lock is simpler and safely cheap.
 *
 * <p>Wiring: {@link LeiosProducerService#setVoteAccounting} (announcements, casts, unknown-RB,
 * pulse, sweep labels), the {@link LeiosClosurePuller.AcquisitionListener} seam (closure paths;
 * this class implements it), and the {@code EbTxSlotObserver} chain ({@link #onClosureLanded} —
 * path-less landings from the CIP wire / targeted CertRB fetch / self-forged mirrors).
 */
public final class LeiosVoteLedger
    implements LeiosVoteAccounting, LeiosClosurePuller.AcquisitionListener {

  private static final System.Logger LOG = System.getLogger(LeiosVoteLedger.class.getName());

  static final String VOTE_LEDGER_CSV_PROPERTY = "bean.leios.vote.ledger.csv";
  static final String VOTE_LEDGER_CSV_BASE = "vote-ledger.csv";

  static final String CSV_HEADER =
      "ts_iso,announce_slot,rb_hash,eb_hash,seen_slot,in_window,closure_path,closure_at_slot,"
          + "votable,voted,seats_signed,miss_reason,detail\n";

  /** Pending-row cap — the backstop bound; windows close in seconds, so this is generous. */
  static final int MAX_PENDING = 1024;

  /**
   * How long past window close an unresolved no-closure row is held before it finalizes as {@code
   * NO_CLOSURE_TIMEOUT}: long enough for the puller's last salvage rung (defer 2 s + rung +30 s +
   * bounded pull ≈ announce+42 s at 1 s slots) to land and be attributed {@code
   * TOO_LATE_CLOSURE}/{@code LADDER_n} instead.
   */
  static final long LATE_CLOSURE_GRACE_SLOTS = 40;

  /** Bound on the unknown-RB dedup set (evict-oldest; a re-seen RB may write a second row). */
  static final int MAX_UNKNOWN_RB = 1024;

  /**
   * How long an unknown-RB sighting is buffered awaiting the announcement it may have raced
   * ahead of (votes propagate over a different wire than headers, so a peer vote arriving 1–2
   * slots before our announcement observation is NORMAL, not a follow gap). Survivors only.
   */
  static final long UNKNOWN_RB_GRACE_SLOTS = 3;

  /** Bound on the unknown-RB grace buffer; overflow finalizes the eldest sighting immediately. */
  static final int MAX_UNKNOWN_PENDING = 256;

  /**
   * Bound on the finalized-RB memory ({@link #finalizedRb}) — same evict-oldest idiom as {@link
   * #unknownRbSeen}.
   */
  static final int MAX_FINALIZED_RB = 4096;

  /** Slot-valued "not known" sentinel (slots are non-negative on every live net). */
  private static final long UNSET = Long.MIN_VALUE;

  private static final HexFormat HEX = HexFormat.of();

  /** The per-row miss classification (empty on a voted row). See the class doc for semantics. */
  enum MissReason {
    CATCHUP_EXPIRED,
    CHAIN_MOVED_PAST,
    LATE_ANNOUNCE, // first seen in its deadline slot: TooLate upstream (spec-excluded)
    CLOSURE_INVALID, // ENFORCE refused the window before the seat gate ever ran (correct, not a
    // miss)
    NO_CLOSURE_LADDER_EXHAUSTED,
    NO_CLOSURE_TIMEOUT,
    TOO_LATE_CLOSURE,
    EQUIVOCATION, // reserved — never emitted (no equivocation-detection event exists yet)
    UNKNOWN_RB,
    SHUTDOWN,
    OTHER
  }

  /** One announced EB's accumulating state until its window closes. Guarded by {@code lock}. */
  private static final class Row {
    final String tsIso;
    final long announceSlot;
    final String rbHex;
    final String ebHex;
    long seenSlot; // UNSET until the first pulse when observed pre-first-slot
    boolean seenApprox; // seenSlot was stamped at the first pulse, not at observation
    boolean closureHeld;
    long closureAtSlot = UNSET; // best-effort acquisition slot (the pulse's last known slot)
    String closurePath; // OFFER / STANDING / LADDER_n; null until attributed
    boolean ladderExhausted;
    boolean voted;
    int seats;
    String svcReason; // the service sweep's per-gate label (detail context)
    String collisionNote; // another RB announced at the same slot (fork/equivocation signal)
    boolean votePrecededAnnounce; // a peer vote was sighted BEFORE this announcement (the race)
    long retroLateSlots = UNSET; // this announcement landed AFTER its UNKNOWN_RB row was written
    String tallyNote; // the sweep's network tally at deadline passage (NO_CLOSURE detail)
    String closureCheckNote; // the vote-time closure check's rendered outcome (onClosureCheck)

    Row(String tsIso, long announceSlot, String rbHex, String ebHex, long seenSlot) {
      this.tsIso = tsIso;
      this.announceSlot = announceSlot;
      this.rbHex = rbHex;
      this.ebHex = ebHex;
      this.seenSlot = seenSlot;
    }
  }

  private final LeiosParams params;

  /**
   * The last slot a vote for an EB is in time, by (announce slot, EB hash): the producer's governed
   * window ({@link LeiosProducerService#voteDeadlineSlot(long, byte[])}) once wired, so a row
   * closes exactly when the vote gate's window does. Until then the boot parameters' governed
   * window.
   */
  private volatile DeadlineSource deadlineSource;

  /** The vote-deadline slot of an announced EB ({@code ebHash} may be {@code null}). */
  @FunctionalInterface
  public interface DeadlineSource {
    long deadlineSlot(long announceSlot, byte[] ebHash);
  }

  private final Path csvPath;
  private final Consumer<String> rowSink;
  private final Clock clock;

  /** The single monitor guarding every mutable field below (see the class doc). */
  private final Object lock = new Object();

  /** rbHex → pending row; insertion-ordered so eviction drops the oldest announcement. */
  private final LinkedHashMap<String, Row> pendingByRb = new LinkedHashMap<>();

  /** announceSlot → rbHex — closure events arrive keyed by the announce slot (DemoPoint). */
  private final Map<Long, String> rbBySlot = new HashMap<>();

  /**
   * Unknown-RB rows already written: rbHex → the sighting slot the row recorded (bounded dedup).
   * The slot is retained — not just membership — so a LATER announcement for the same RB can
   * say how many slots late it was, which is exactly the {@link #UNKNOWN_RB_GRACE_SLOTS} value
   * that would have cancelled the phantom. See {@link #retroResolved}.
   */
  private final LinkedHashMap<String, Long> unknownRbSeen = new LinkedHashMap<>();

  /**
   * rbHex → sighting slot ({@code UNSET} until a pulse stamps it) of a peer vote for an RB not
   * yet seen announced, held for {@link #UNKNOWN_RB_GRACE_SLOTS} before it becomes a row —
   * cancelled if the announcement (or our own cast) lands inside the grace (the phantom race).
   */
  private final LinkedHashMap<String, Long> pendingUnknownRb = new LinkedHashMap<>();

  /**
   * rbHex of every RB whose row has already finalized (bounded, evict-oldest). A peer vote sighted
   * for one of these after the fact is a re-delivery over a different wire, not a follow gap — 28
   * of 35 audited {@code UNKNOWN_RB} rows in a live session were exactly this: bean had already
   * voted the RB minutes earlier.
   */
  private final LinkedHashSet<String> finalizedRb = new LinkedHashSet<>();

  /** Late votes for an already-finalized RB, suppressed rather than ledgered as a follow gap. */
  private long lateVotesForFinalizedRb;

  private long lastKnownSlot = UNSET;

  // Finalized-row counters — the summary line + the headline metric.
  private long votableCount;
  private long votedCount;
  private final EnumMap<MissReason, Long> missCounts = new EnumMap<>(MissReason.class);

  /** Events that could not be attributed to a pending row (visible on the summary line). */
  private long unattributedVotes;

  private long unattributedClosures;

  // Vote-time closure check evidence (onClosureCheck) — counts every check RECORDED against a
  // row, independent of MissReason.CLOSURE_INVALID (which only appears when ENFORCE actually
  // withheld a vote; MONITOR's checks land on otherwise normally-voted rows).
  private long closureChecksRecorded;

  private long closureChecksWouldRefuse;

  /**
   * <b>Retro-resolution</b> — announcements that arrived for an RB already written off as {@code
   * UNKNOWN_RB}. Each one proves that row was not a follow gap at all but pure ingest lag, and its
   * lateness (observation slot − sighting slot) is the grace that WOULD have cancelled it: the
   * max is therefore the answer to "what grace value would have sufficed". Measurement only — the
   * row is already on disk and is never rewritten.
   */
  private long retroResolved;

  private long retroLateSlotsTotal;
  private long retroLateSlotsMax;

  /** Production: append to the network-scoped {@code vote-ledger-<network>.csv}. */
  public LeiosVoteLedger(String network, LeiosParams params) {
    this(params, null, Clock.systemUTC(), network);
  }

  /** Test/DI seam: rows go straight to {@code rowSink} (no header/file I/O), fixed clock. */
  public LeiosVoteLedger(LeiosParams params, Consumer<String> rowSink, Clock clock) {
    this(params, rowSink, clock, null);
  }

  private LeiosVoteLedger(
      LeiosParams params, Consumer<String> rowSink, Clock clock, String network) {
    this.params = params;
    this.deadlineSource = (announceSlot, ebHash) -> params.voteDeadlineSlot(announceSlot);
    this.csvPath =
        MetricsCsvPath.fromProperty(VOTE_LEDGER_CSV_PROPERTY, network, VOTE_LEDGER_CSV_BASE);
    this.rowSink = rowSink != null ? rowSink : this::appendToFile;
    this.clock = clock;
  }

  /** Follow the producer's vote window ({@code null} restores the boot parameters' window). */
  public void setDeadlineSource(DeadlineSource source) {
    this.deadlineSource =
        source != null ? source : (announceSlot, ebHash) -> params.voteDeadlineSlot(announceSlot);
  }

  /** The deadline slot of {@code row}: the window the vote gate judges it by. */
  private long deadlineOf(Row row) {
    byte[] eb;
    try {
      eb = HEX.parseHex(row.ebHex);
    } catch (IllegalArgumentException notHex) {
      eb = null;
    }
    return deadlineSource.deadlineSlot(row.announceSlot, eb);
  }

  // -------------------------------------------------------------------------------------------
  // LeiosVoteAccounting — the producer-service events
  // -------------------------------------------------------------------------------------------

  @Override
  public void onAnnouncement(byte[] rbHash, byte[] ebHash, long announceSlot) {
    synchronized (lock) {
      String rbHex = HEX.formatHex(rbHash);
      if (pendingByRb.containsKey(rbHex)) {
        return; // idempotent re-delivery of the same announcing RB
      }
      Row row = new Row(nowIso(), announceSlot, rbHex, HEX.formatHex(ebHash), lastKnownSlot);
      if (pendingUnknownRb.remove(rbHex) != null) {
        // A peer vote for this RB raced our announcement observation — reconcile: cancel the
        // buffered sighting (no phantom UNKNOWN_RB row) and annotate the REAL row instead.
        row.votePrecededAnnounce = true;
      }
      // Retro-resolution: the grace already expired and an UNKNOWN_RB row was written — this
      // announcement proves it was ingest lag, not a follow gap. The row stays as written (it is
      // already on disk); what we take is the measurement.
      Long sighted = unknownRbSeen.get(rbHex);
      if (sighted != null) {
        retroResolved++;
        row.votePrecededAnnounce = true;
        if (sighted != UNSET && lastKnownSlot != UNSET) {
          long late = lastKnownSlot - sighted;
          row.retroLateSlots = late;
          retroLateSlotsTotal += late;
          retroLateSlotsMax = Math.max(retroLateSlotsMax, late);
        }
      }
      String prior = rbBySlot.putIfAbsent(announceSlot, rbHex);
      if (prior != null) {
        // Two RBs announcing at the same slot — a fork/equivocation signal worth surfacing.
        // Closure events (slot-keyed) stay attributed to the FIRST; this row says why its
        // closure columns may be blind.
        row.collisionNote = "same-announce-slot-as=" + prior.substring(0, 12);
      }
      pendingByRb.put(rbHex, row);
      while (pendingByRb.size() > MAX_PENDING) {
        evictEldest();
      }
    }
  }

  @Override
  public void onVoteCast(byte[] rbHash, int seat) {
    synchronized (lock) {
      String rbHex = HEX.formatHex(rbHash);
      // Our own cast proves the RB is no follow gap — cancel a matching buffered sighting
      // (defensive: the announcement intake normally reconciles first).
      pendingUnknownRb.remove(rbHex);
      Row row = pendingByRb.get(rbHex);
      if (row == null) {
        unattributedVotes++; // cast for an RB the ledger never saw announced — surfaced in summary
        return;
      }
      row.voted = true;
      row.seats++;
    }
  }

  @Override
  public void onUnknownRbVote(byte[] rbHash) {
    synchronized (lock) {
      String rbHex = HEX.formatHex(rbHash);
      if (unknownRbSeen.containsKey(rbHex) || pendingByRb.containsKey(rbHex)) {
        return; // already ledgered, or the announcement IS known here — not a follow gap
      }
      if (finalizedRb.contains(rbHex)) {
        // The RB already got its final row (voted, or a classified miss) — a peer vote arriving
        // now is a late/re-delivered wire event, not evidence bean never saw the RB announce.
        lateVotesForFinalizedRb++;
        return;
      }
      // Buffer, don't write: the announcement this vote raced may land within the grace (the
      // phantom-race fix — 5/11 audited UNKNOWN_RB rows had bean voting the same RB seconds
      // later). onSlot finalizes the survivors.
      pendingUnknownRb.putIfAbsent(rbHex, lastKnownSlot);
      while (pendingUnknownRb.size() > MAX_UNKNOWN_PENDING) {
        Iterator<Map.Entry<String, Long>> it = pendingUnknownRb.entrySet().iterator();
        Map.Entry<String, Long> eldest = it.next();
        it.remove();
        writeUnknownRbRow(eldest.getKey(), eldest.getValue(), "grace-evicted-overflow");
      }
    }
  }

  /**
   * Write the permanent follow-gap row for a grace-surviving (or evicted/flushed) unknown-RB
   * sighting; deduped via {@code unknownRbSeen}. Callers hold {@code lock}.
   */
  private void writeUnknownRbRow(String rbHex, long seenSlot, String extraDetail) {
    if (unknownRbSeen.putIfAbsent(rbHex, seenSlot) != null) {
      return; // already ledgered this follow gap
    }
    while (unknownRbSeen.size() > MAX_UNKNOWN_RB) {
      Iterator<Map.Entry<String, Long>> it = unknownRbSeen.entrySet().iterator();
      it.next();
      it.remove();
    }
    bump(MissReason.UNKNOWN_RB);
    String detail = "peer vote for RB never seen announced (follow gap)";
    if (extraDetail != null) {
      detail = detail + ";" + extraDetail;
    }
    writeRow(
        csvRow(
            nowIso(),
            "",
            rbHex,
            "",
            slotText(seenSlot),
            "false",
            "NONE",
            "",
            false,
            false,
            0,
            MissReason.UNKNOWN_RB.name(),
            detail));
  }

  @Override
  public void onMissClassified(byte[] rbHash, String serviceReason) {
    synchronized (lock) {
      Row row = pendingByRb.get(HEX.formatHex(rbHash));
      if (row != null && row.svcReason == null) {
        row.svcReason = serviceReason;
      }
    }
  }

  @Override
  public void onTallyAtDeadline(byte[] rbHash, double fraction, int signers) {
    synchronized (lock) {
      Row row = pendingByRb.get(HEX.formatHex(rbHash));
      if (row != null && row.tallyNote == null) {
        // Locale.ROOT: the note lands in a CSV column — a locale decimal comma would corrupt it.
        row.tallyNote =
            String.format(
                java.util.Locale.ROOT, "tally@deadline=%.1f%%/%d-signers", fraction * 100.0,
                signers);
      }
    }
  }

  @Override
  public void onClosureCheck(
      byte[] rbHash,
      LeiosVoteClosureCheck.Status status,
      boolean enforced,
      String reason,
      long micros) {
    synchronized (lock) {
      Row row = pendingByRb.get(HEX.formatHex(rbHash));
      if (row == null || row.closureCheckNote != null) {
        return; // no pending row (already finalized, or an as-yet-unseen announcement), or the
        // check already recorded once — LeiosProducerService.closureCheckOnce fires this at most
        // once per RB, but stay defensive rather than trust the caller.
      }
      row.closureCheckNote = closureCheckNote(status, enforced, reason, micros);
      closureChecksRecorded++;
      if (status != LeiosVoteClosureCheck.Status.VALID) {
        closureChecksWouldRefuse++;
      }
    }
  }

  @Override
  public void onSlot(long now) {
    synchronized (lock) {
      if (lastKnownSlot == UNSET || now > lastKnownSlot) {
        lastKnownSlot = now;
      }
      long slot = lastKnownSlot;
      Iterator<Map.Entry<String, Row>> it = pendingByRb.entrySet().iterator();
      while (it.hasNext()) {
        Row row = it.next().getValue();
        if (row.seenSlot == UNSET) {
          // Observed before the first pulse tick — stamp the first known slot (an upper bound).
          row.seenSlot = slot;
          row.seenApprox = true;
        }
        long deadline = deadlineOf(row);
        long closeSlot = deadline + 1;
        if (slot < closeSlot) {
          continue; // window still open — NEVER finalize early (a late closure can flip it)
        }
        // Resolved = nothing more to learn: a vote landed, the closure's fate is known, or the
        // window was already expired at observation. An unresolved no-closure row waits out the
        // salvage grace so a late ladder rung is attributed instead of an ambiguous timeout.
        boolean resolved =
            row.voted || row.closureHeld || row.ladderExhausted || row.seenSlot > deadline;
        if (resolved || slot >= closeSlot + LATE_CLOSURE_GRACE_SLOTS) {
          it.remove();
          rbBySlot.remove(row.announceSlot, row.rbHex);
          finalizeRow(row, deadline, null);
        }
      }
      // Unknown-RB grace: stamp pre-pulse sightings, finalize the survivors (still unannounced
      // after the grace — a genuine follow gap, not a vote/announce race).
      Iterator<Map.Entry<String, Long>> uit = pendingUnknownRb.entrySet().iterator();
      while (uit.hasNext()) {
        Map.Entry<String, Long> sighting = uit.next();
        long seen = sighting.getValue();
        if (seen == UNSET) {
          sighting.setValue(slot); // sighted before the first pulse — stamp now (upper bound)
          continue;
        }
        if (slot >= seen + UNKNOWN_RB_GRACE_SLOTS) {
          uit.remove();
          writeUnknownRbRow(sighting.getKey(), seen, null);
        }
      }
    }
  }

  @Override
  public void onShutdown() {
    synchronized (lock) {
      Iterator<Map.Entry<String, Row>> it = pendingByRb.entrySet().iterator();
      while (it.hasNext()) {
        Row row = it.next().getValue();
        it.remove();
        rbBySlot.remove(row.announceSlot, row.rbHex);
        long deadline = deadlineOf(row);
        boolean windowClosed = lastKnownSlot != UNSET && lastKnownSlot > deadline;
        if (row.voted || windowClosed) {
          finalizeRow(row, deadline, "shutdown-flush");
        } else {
          // Stopped mid-window: the row never had its full chance — accounted, but NOT votable
          // (a truncated window must not count against the 100% goal as a vote-path failure).
          bump(MissReason.SHUTDOWN);
          rememberFinalized(row.rbHex);
          writeRow(rowCsv(row, deadline, false, MissReason.SHUTDOWN, "shutdown-mid-window"));
        }
      }
      // Flush in-grace unknown-RB sightings: no announcement can reconcile them now, so account
      // each (marked — a phantom is possible when the grace was truncated).
      Iterator<Map.Entry<String, Long>> uit = pendingUnknownRb.entrySet().iterator();
      while (uit.hasNext()) {
        Map.Entry<String, Long> sighting = uit.next();
        uit.remove();
        writeUnknownRbRow(sighting.getKey(), sighting.getValue(), "shutdown-flush-in-grace");
      }
    }
  }

  @Override
  public String summaryLine() {
    synchronized (lock) {
      String rate =
          votableCount == 0
              ? "n/a"
              : String.format("%.1f%%", 100.0 * votedCount / votableCount);
      // voted / SPEC-votable: the spec-excluded block (catchup / moved-past / shutdown) is the
      // set of protocol-prescribed or truncated non-votes OUTSIDE the denominator; the misses
      // block is the actionable set that counts against the 100% goal.
      StringBuilder sb =
          new StringBuilder(
              String.format(
                  "🗳 vote-ledger: votable=%d voted=%d (%s) | spec-excluded: catchup=%d"
                      + " moved-past=%d shutdown=%d late-announce=%d"
                      + " | misses: no-closure-exhausted=%d"
                      + " no-closure-timeout=%d too-late-closure=%d other=%d unknown-rb=%d"
                      + " | pending=%d",
                  votableCount,
                  votedCount,
                  rate,
                  count(MissReason.CATCHUP_EXPIRED),
                  count(MissReason.CHAIN_MOVED_PAST),
                  count(MissReason.SHUTDOWN),
                  count(MissReason.LATE_ANNOUNCE),
                  count(MissReason.NO_CLOSURE_LADDER_EXHAUSTED),
                  count(MissReason.NO_CLOSURE_TIMEOUT),
                  count(MissReason.TOO_LATE_CLOSURE),
                  count(MissReason.OTHER),
                  count(MissReason.UNKNOWN_RB),
                  pendingByRb.size()));
      if (unattributedVotes > 0 || unattributedClosures > 0) {
        sb.append(" | unattributed: votes=")
            .append(unattributedVotes)
            .append(" closures=")
            .append(unattributedClosures);
      }
      if (closureChecksRecorded > 0) {
        sb.append(" | closure-check: checked=")
            .append(closureChecksRecorded)
            .append(" would-refuse=")
            .append(closureChecksWouldRefuse);
      }
      if (lateVotesForFinalizedRb > 0) {
        sb.append(" | late-votes-finalized=").append(lateVotesForFinalizedRb);
      }
      if (retroResolved > 0) {
        // How much of unknown-rb is pure ingest lag, and what grace would have sufficed. Rides the
        // existing per-minute summary — never its own line (this log is already multi-gigabyte).
        sb.append(" | retro-resolved-unknown-rb: n=")
            .append(retroResolved)
            .append(" late-slots avg=")
            .append(
                String.format(
                    java.util.Locale.ROOT, "%.1f", (double) retroLateSlotsTotal / retroResolved))
            .append(" max=")
            .append(retroLateSlotsMax);
      }
      return sb.toString();
    }
  }

  // -------------------------------------------------------------------------------------------
  // Closure acquisition events (LeiosClosurePuller.AcquisitionListener + the store observer)
  // -------------------------------------------------------------------------------------------

  @Override
  public void closureAcquired(DemoPoint point, String path) {
    closureEvent(point.slot(), path);
  }

  @Override
  public void ladderExhausted(DemoPoint point) {
    synchronized (lock) {
      Row row = rowForSlot(point.slot());
      if (row != null) {
        row.ladderExhausted = true;
      }
    }
  }

  /**
   * A closure landed at the store's populate point without a path attribution (the CIP-wire fetch
   * sink, the WP9 targeted CertRB fetch, or a self-forged mirror) — wire this into the {@code
   * EbTxSlotObserver} chain so closure timing is recorded for every path.
   */
  public void onClosureLanded(long announceSlot) {
    closureEvent(announceSlot, null);
  }

  private void closureEvent(long announceSlot, String path) {
    synchronized (lock) {
      Row row = rowForSlot(announceSlot);
      if (row == null) {
        // No pending row: a follower-only slot, a self-forged mirror landing before its RB
        // announcement is observed, or a row already finalized. Counted for the summary.
        unattributedClosures++;
        return;
      }
      if (!row.closureHeld) {
        row.closureHeld = true;
        row.closureAtSlot = lastKnownSlot;
      }
      if (row.closurePath == null && path != null) {
        row.closurePath = path;
      }
    }
  }

  /** Pending rows (observability + the bounded-memory test). */
  public int pendingCount() {
    synchronized (lock) {
      return pendingByRb.size();
    }
  }

  // -------------------------------------------------------------------------------------------
  // Finalization
  // -------------------------------------------------------------------------------------------

  /** Classify + write one row; callers hold {@code lock} and have already unlinked the row. */
  private void finalizeRow(Row row, long deadline, String extraDetail) {
    boolean inWindow = row.seenSlot != UNSET && row.seenSlot <= deadline;
    MissReason reason;
    boolean votable;
    if (row.voted) {
      reason = null;
      votable = true;
    } else if (!inWindow) {
      reason = MissReason.CATCHUP_EXPIRED;
      votable = false;
    } else if (row.closureHeld && row.closureAtSlot != UNSET && row.closureAtSlot > deadline) {
      reason = MissReason.TOO_LATE_CLOSURE;
      votable = true;
    } else if (!row.closureHeld && isChainMovedPast(row.svcReason)) {
      // The tip never announced (or moved past before closure+tip aligned) AND the closure never
      // showed up — the moved-past spec-exclusion takes priority over the closure-missing
      // classification below: this window was never actionable regardless of the closure's fate.
      reason = MissReason.CHAIN_MOVED_PAST;
      votable = false;
    } else if (!row.closureHeld && row.ladderExhausted) {
      reason = MissReason.NO_CLOSURE_LADDER_EXHAUSTED;
      votable = true;
    } else if (!row.closureHeld) {
      reason = MissReason.NO_CLOSURE_TIMEOUT;
      votable = true;
    } else if ("closure-invalid".equals(row.svcReason)) {
      // ENFORCE refused this window before the seat gate ever ran (see
      // LeiosProducerService#tryVoteRespin): this bean correctly declined to help certify an EB
      // whose closure failed phase-1. Excluded from the votable denominator like the other
      // protocol/gate-prescribed non-votes above — refusing was correct, not a miss to chase.
      reason = MissReason.CLOSURE_INVALID;
      votable = false;
    } else if (isChainMovedPast(row.svcReason)) {
      // Closure held in-window, no vote, and the service's gate label says the chain tip moved
      // past the announcer before the gates aligned. Tip-equality is the DELIBERATE upstream
      // voting rule (LeiosVoting.hs), and "chain has moved past" (ChainTipDoesNotAnnounce) is a
      // legitimate enumerated non-vote — a spec-prescribed outcome, excluded from the votable
      // denominator exactly like CATCHUP_EXPIRED.
      reason = MissReason.CHAIN_MOVED_PAST;
      votable = false;
    } else if (row.seenSlot == deadline && "window-missed".equals(row.svcReason)) {
      // First seen in the deadline slot itself: upstream's deadline is the instant onset+7 s and
      // a vote after it is TooLate (LeiosVoting.hs:332,374), so this is a spec non-vote, not an
      // actionable miss. Narrow on purpose: only the generic window-missed label, only seen ==
      // deadline; no-local-seat or an earlier sighting stay OTHER.
      reason = MissReason.LATE_ANNOUNCE;
      votable = false;
    } else {
      // Closure held in-window, window passed, no vote — the blocker was a NON-closure gate;
      // the service sweep's label (svcReason, in detail) names it for the RCA.
      reason = MissReason.OTHER;
      votable = true;
    }
    if (votable) {
      votableCount++;
      if (row.voted) {
        votedCount++;
      }
    }
    if (reason != null) {
      bump(reason);
    }
    rememberFinalized(row.rbHex);
    writeRow(rowCsv(row, deadline, votable, reason, extraDetail));
  }

  /** Evict the oldest pending row (cap overflow) — written immediately, self-labelled. */
  private void evictEldest() {
    Iterator<Map.Entry<String, Row>> it = pendingByRb.entrySet().iterator();
    Row row = it.next().getValue();
    it.remove();
    rbBySlot.remove(row.announceSlot, row.rbHex);
    long deadline = deadlineOf(row);
    boolean windowClosed = lastKnownSlot != UNSET && lastKnownSlot > deadline;
    if (row.voted || windowClosed) {
      finalizeRow(row, deadline, "evicted-pending-overflow");
    } else {
      // Window still open at eviction: accounted (every EB keeps its row) but not votable —
      // the ledger, not the vote path, gave up on it.
      bump(MissReason.OTHER);
      rememberFinalized(row.rbHex);
      writeRow(rowCsv(row, deadline, false, MissReason.OTHER, "evicted-pending-overflow"));
    }
  }

  /** Render one row to CSV; commas are excluded from every free-text part by construction. */
  private static String rowCsv(
      Row row, long deadline, boolean votable, MissReason reason, String extraDetail) {
    boolean inWindow = row.seenSlot != UNSET && row.seenSlot <= deadline;
    List<String> detail = new ArrayList<>(4);
    if (row.svcReason != null) {
      detail.add("svc=" + row.svcReason);
    }
    if (row.collisionNote != null) {
      detail.add(row.collisionNote);
    }
    if (row.seenApprox) {
      detail.add("seen-slot~first-pulse");
    }
    if (row.votePrecededAnnounce) {
      detail.add("vote-preceded-announce"); // a peer vote was sighted before this announcement
    }
    if (row.retroLateSlots != UNSET) {
      // The peer vote's UNKNOWN_RB row was ALREADY written when this announcement landed: that row
      // is pure ingest lag, and this is the grace that would have cancelled it.
      detail.add("retro-resolved-unknown-rb-after=" + row.retroLateSlots + "slots");
    }
    if (row.voted && !row.closureHeld) {
      detail.add("closure-unobserved-by-ledger"); // e.g. a self-forged EB mirrored pre-announce
    }
    if (row.tallyNote != null
        && (reason == MissReason.NO_CLOSURE_LADDER_EXHAUSTED
            || reason == MissReason.NO_CLOSURE_TIMEOUT)) {
      // A NO_CLOSURE row self-documents the network's state: everyone near 0% at the deadline
      // ⇒ a network-wide diffusion failure, not a bean-local fetch failure.
      detail.add(row.tallyNote);
    }
    if (row.closureCheckNote != null) {
      detail.add(row.closureCheckNote);
    }
    if (extraDetail != null) {
      detail.add(extraDetail);
    }
    return csvRow(
        row.tsIso,
        Long.toString(row.announceSlot),
        row.rbHex,
        row.ebHex,
        slotText(row.seenSlot),
        Boolean.toString(inWindow),
        row.closurePath != null ? row.closurePath : "NONE",
        slotText(row.closureAtSlot),
        votable,
        row.voted,
        row.seats,
        reason == null ? "" : reason.name(),
        String.join(";", detail));
  }

  static String csvRow(
      String tsIso,
      String announceSlot,
      String rbHex,
      String ebHex,
      String seenSlot,
      String inWindow,
      String closurePath,
      String closureAtSlot,
      boolean votable,
      boolean voted,
      int seats,
      String missReason,
      String detail) {
    return String.join(
            ",",
            tsIso,
            announceSlot,
            rbHex,
            ebHex,
            seenSlot,
            inWindow,
            closurePath,
            closureAtSlot,
            Boolean.toString(votable),
            Boolean.toString(voted),
            Integer.toString(seats),
            missReason,
            detail)
        + "\n";
  }

  // -------------------------------------------------------------------------------------------
  // Small helpers
  // -------------------------------------------------------------------------------------------

  /**
   * Whether the service's gate label names the spec's moved-past rule: the tip was never the
   * announcer in-window, or it moved on before closure+tip aligned ({@code
   * window-missed-tip-moved}). Any other/absent label stays an actionable {@code OTHER}.
   */
  private static boolean isChainMovedPast(String svcReason) {
    return "tip-not-announcer".equals(svcReason) || "window-missed-tip-moved".equals(svcReason);
  }

  /**
   * Render a vote-time closure-check outcome for the detail column: {@code
   * closure-check=ok}, {@code closure-check=would-refuse(reason)|<ms>ms} (MONITOR, INVALID),
   * {@code closure-check=refused(reason)|<ms>ms} (ENFORCE, INVALID), or {@code
   * closure-check=unavailable(reason)|<ms>ms}. {@code reason} is sanitized first — see {@link
   * #sanitizeFreeText} — since it can carry ledger-derived text (e.g. a Gate B {@code
   * ValidationException} message) this class did not write.
   */
  private static String closureCheckNote(
      LeiosVoteClosureCheck.Status status, boolean enforced, String reason, long micros) {
    String head =
        switch (status) {
          case VALID -> "ok";
          case INVALID ->
              (enforced ? "refused(" : "would-refuse(") + sanitizeFreeText(reason) + ")";
          case UNAVAILABLE -> "unavailable(" + sanitizeFreeText(reason) + ")";
        };
    return String.format(java.util.Locale.ROOT, "closure-check=%s|%.1fms", head, micros / 1_000.0);
  }

  /**
   * Sanitize free text bound for a field of the (unescaped) CSV row: no commas — they would shift
   * every later column — no newlines, and capped so one runaway message cannot dominate the row.
   */
  private static String sanitizeFreeText(String s) {
    if (s == null || s.isEmpty()) {
      return "";
    }
    String cleaned = s.replace(',', ';').replace('\n', ' ').replace('\r', ' ');
    return cleaned.length() > 100 ? cleaned.substring(0, 100) : cleaned;
  }

  private Row rowForSlot(long announceSlot) {
    String rbHex = rbBySlot.get(announceSlot);
    return rbHex == null ? null : pendingByRb.get(rbHex);
  }

  private void bump(MissReason reason) {
    missCounts.merge(reason, 1L, Long::sum);
  }

  /**
   * Remember that {@code rbHex}'s row has finalized (bounded, evict-oldest) so a later peer-vote
   * sighting for it is recognized as a re-delivery, not ledgered as a phantom {@code UNKNOWN_RB}
   * follow gap. Callers hold {@code lock}.
   */
  private void rememberFinalized(String rbHex) {
    finalizedRb.add(rbHex);
    while (finalizedRb.size() > MAX_FINALIZED_RB) {
      Iterator<String> it = finalizedRb.iterator();
      it.next();
      it.remove();
    }
  }

  private long count(MissReason reason) {
    return missCounts.getOrDefault(reason, 0L);
  }

  private static String slotText(long slot) {
    return slot == UNSET ? "" : Long.toString(slot);
  }

  private String nowIso() {
    return Instant.now(clock).truncatedTo(ChronoUnit.SECONDS).toString();
  }

  private void writeRow(String row) {
    rowSink.accept(row);
  }

  private void appendToFile(String row) {
    try {
      if (!Files.exists(csvPath) || Files.size(csvPath) == 0) {
        Files.writeString(csvPath, CSV_HEADER, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      }
      Files.writeString(csvPath, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      LOG.log(System.Logger.Level.WARNING, "vote-ledger csv: append failed: " + e);
    }
  }
}
