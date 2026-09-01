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

import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

/**
 * The <b>Leios ingest latency probe</b> — a measurement-only instrument that says WHERE an
 * announcing RB's {@code [announce+3, announce+7]} vote window goes. Bean's observed vote latency
 * drifted 4 → 6 slots on magic-164; at 7 every vote is lost at once, and no existing signal
 * decomposes those slots. This does, so a proposed fix can be validated or discarded on evidence.
 *
 * <p><b>Everything here is off by default</b> and behind {@code -D} flags, so the class is safe to
 * carry on a live producer:
 *
 * <ul>
 *   <li>{@code -Dcardano.bean.leios.probe.ingest=true} — the per-RB stage breakdown, one sampled
 *       line per RB; {@code -Dcardano.bean.leios.probe.ingest.sample=N} sets the 1-in-N rate
 *       (default {@value #DEFAULT_SAMPLE}).
 *   <li>{@code -Dcardano.bean.leios.probe.unknownRb=true} — the unknown-RB sighting sample (rb
 *       hash + voter + timestamp), {@code -Dcardano.bean.leios.probe.unknownRb.sample=N} (default
 *       {@value #DEFAULT_SAMPLE}).
 * </ul>
 *
 * <p>With no probe installed every static entry point is a single {@code volatile} read followed
 * by a return — no allocation, no hashing, nothing on the hot path. That is why the entry points
 * take the raw {@link BlockHeader} rather than a hash: {@link BlockHeader#headerHash()} recomputes
 * a Blake2b-256 on every call, and it must never run when the probe is off.
 *
 * <p><b>The stages</b>, in pipeline order. Each is stamped at its FIRST observation:
 *
 * <ol>
 *   <li>{@code noticed} — the ChainSync {@code RollForward} header was decoded on the follow
 *       thread. This is NOT the instant the bytes reached the socket: any queueing between the mux
 *       read and the follow loop is charged here.
 *   <li>{@code fetched} — the block body bytes are in hand (BlockFetch returned the run).
 *   <li>{@code applied} — the announcement observer runs at block apply, immediately before the
 *       ledger fold.
 *   <li>{@code registered} — the {@code RbContext} is live in {@code byRbHash}; from here the
 *       vote gate can see the announcement at all.
 *   <li>{@code tip} — the vote pulse first saw bean's selected tip IS this RB (the respin voting
 *       rule). Quantised by the 250 ms pulse.
 *   <li>{@code clos-gate} — the vote pulse first saw the announced EB's closure held. <b>Floored
 *       at the vote-window open ({@code announce+3·L_hdr})</b>, because the gate is only evaluated
 *       inside the window: this is a LOWER BOUND on when the closure was there, never the
 *       closure's arrival time.
 *   <li>{@code voted} — the vote was cast.
 * </ol>
 *
 * <p>Absolute offsets are measured from the announcing slot's nominal start (the {@link SlotClock}
 * mapping); with no slot clock the base is the first observed stage and the line says so. Deltas
 * are wall-clock milliseconds since the previous OBSERVED stage, so a skipped stage widens the
 * next delta rather than silently shifting the zero.
 *
 * <p>Bounded and lock-simple: at most {@link #MAX_TRACKED} in-flight RBs behind one monitor (the
 * event rate is the block rate plus a 4 Hz pulse). An evicted RB that had registered an
 * announcement but never voted is reported as {@code out=no-vote}; one that never announced is
 * dropped silently.
 */
public final class LeiosIngestProbe {

  private static final System.Logger LOG = System.getLogger(LeiosIngestProbe.class.getName());

  static final String INGEST_PROPERTY = "cardano.bean.leios.probe.ingest";
  static final String INGEST_SAMPLE_PROPERTY = "cardano.bean.leios.probe.ingest.sample";
  static final String UNKNOWN_RB_PROPERTY = "cardano.bean.leios.probe.unknownRb";
  static final String UNKNOWN_RB_SAMPLE_PROPERTY = "cardano.bean.leios.probe.unknownRb.sample";

  /** 1-in-N default for both samplers — the node log is already multi-gigabyte. */
  static final int DEFAULT_SAMPLE = 20;

  /**
   * In-flight RB cap. A window closes in ~8 slots, so the 256 default is ~30 windows of slack.
   *
   * <p>It also sets how long a MISS waits to be reported: a voted RB emits immediately, but an
   * announcer that never voted is only reported when eviction pushes it out, i.e. after this many
   * newer RBs. At the observed ~8.7 RB/min that is ~30 min before the first miss appears, which is
   * why an early sample reads 100% `out=voted` and says nothing about the failures — measured
   * 2026-09-01: 18 samples, all voted, zero no-vote, while the vote ledger showed ~16 misses over
   * the same window. Lower it (`-Dcardano.bean.leios.probe.maxTracked`) to surface misses sooner;
   * the floor of 2 keeps eviction meaningful.
   */
  static final int MAX_TRACKED =
      Math.max(2, Integer.getInteger("cardano.bean.leios.probe.maxTracked", 256));

  /**
   * Body-fetch runs larger than this are not stamped. A big run is bulk catch-up, not the live
   * edge this probe measures, and stamping it would Blake2b-256 every header in the batch.
   */
  private static final int MAX_STAMPED_FETCH_RUN = 32;

  /** Wall-clock milliseconds are never 0 on a real node, so 0 is a safe "not observed". */
  private static final long UNSET = 0L;

  private static final HexFormat HEX = HexFormat.of();

  /** The installed probe, or {@code null} — the whole off-by-default gate. */
  private static volatile LeiosIngestProbe active;

  /** The pipeline stages, in the order they are emitted. */
  private enum Stage {
    NOTICED("noticed"),
    FETCHED("fetched"),
    APPLIED("applied"),
    REGISTERED("registered"),
    TIP("tip"),
    CLOSURE_GATE("clos-gate"),
    VOTED("voted");

    private final String label;

    Stage(String label) {
      this.label = label;
    }
  }

  private static final Stage[] STAGES = Stage.values();

  /** One RB's stage stamps. Guarded by {@code lock}. */
  private static final class Track {
    final long slot;
    final long[] at = new long[STAGES.length];
    boolean registered;
    boolean emitted;
    long voteSlot = UNSET;

    Track(long slot) {
      this.slot = slot;
    }
  }

  private final boolean ingest;
  private final int ingestSample;
  private final int unknownRbSample;
  private final SlotClock slotClock; // nullable — then the base is the first observed stage
  private final long slotLengthMillis;
  private final LongSupplier nowMillis;
  private final Consumer<String> sink;

  private final Object lock = new Object();
  private final LinkedHashMap<String, Track> tracks = new LinkedHashMap<>();
  private long ingestReports; // sampling counter for the breakdown line
  private long unknownRbSightings; // sampling counter AND running total for the unknown-rb line

  LeiosIngestProbe(
      boolean ingest,
      int ingestSample,
      int unknownRbSample,
      SlotClock slotClock,
      LongSupplier nowMillis,
      Consumer<String> sink) {
    this.ingest = ingest;
    this.ingestSample = Math.max(1, ingestSample);
    this.unknownRbSample = Math.max(0, unknownRbSample);
    this.slotClock = slotClock;
    long length = slotClock == null ? 1000L : slotClock.slotLength().toMillis();
    this.slotLengthMillis = length > 0 ? length : 1000L;
    this.nowMillis = nowMillis;
    this.sink = sink;
  }

  /**
   * The probe the {@code -D} flags ask for, or {@code null} when neither half is enabled — the
   * default. {@code properties} is the property lookup ({@code System::getProperty} in
   * production), injected so the wiring is testable without mutating global state.
   */
  public static LeiosIngestProbe fromProperties(SlotClock slotClock, UnaryOperator<String> props) {
    boolean ingest = Boolean.parseBoolean(props.apply(INGEST_PROPERTY));
    boolean unknownRb = Boolean.parseBoolean(props.apply(UNKNOWN_RB_PROPERTY));
    if (!ingest && !unknownRb) {
      return null;
    }
    return new LeiosIngestProbe(
        ingest,
        sampleOf(props, INGEST_SAMPLE_PROPERTY),
        unknownRb ? sampleOf(props, UNKNOWN_RB_SAMPLE_PROPERTY) : 0,
        slotClock,
        System::currentTimeMillis,
        line -> LOG.log(System.Logger.Level.INFO, line));
  }

  /** A positive 1-in-N rate from {@code key}; anything unparseable or ≤0 uses the default. */
  private static int sampleOf(UnaryOperator<String> props, String key) {
    String raw = props.apply(key);
    if (raw == null) {
      return DEFAULT_SAMPLE;
    }
    try {
      int n = Integer.parseInt(raw.trim());
      return n > 0 ? n : DEFAULT_SAMPLE;
    } catch (NumberFormatException notANumber) {
      return DEFAULT_SAMPLE;
    }
  }

  /** Install (or, with {@code null}, remove) the process-wide probe. */
  public static void install(LeiosIngestProbe probe) {
    active = probe;
  }

  /** The installed probe, or {@code null}. */
  public static LeiosIngestProbe installed() {
    return active;
  }

  /** One line describing the emitted format — logged once at wiring, never per event. */
  public String legendLine() {
    return "🔬 leios-ingest probe ARMED (measurement only): "
        + "stage=<slots-from-slot-start>sl|<ms>ms|d<ms-since-previous-observed-stage>; "
        + "noticed=ChainSync header decoded on the follow thread (NOT the socket read), "
        + "fetched=block body bytes in hand, applied=announcement observer at block apply, "
        + "registered=RbContext live in byRbHash, tip=vote pulse first saw our selected tip IS "
        + "this RB, clos-gate=vote pulse first saw the closure held — FLOORED at the vote-window "
        + "open, a LOWER BOUND and NOT the closure's arrival, voted=vote cast. n/a = never "
        + "observed. base names the zero point. slot-length="
        + slotLengthMillis
        + "ms, ingest-sample=1/"
        + ingestSample()
        + ", unknown-rb-sample=1/"
        + unknownRbSample
        + ".";
  }

  /** The 1-in-N breakdown rate, or 0 when the ingest half is off. */
  int ingestSample() {
    return ingest ? ingestSample : 0;
  }

  /** The 1-in-N unknown-RB sighting rate, or 0 when that half is off. */
  int unknownRbSample() {
    return unknownRbSample;
  }

  /** Whether the unknown-RB sampler is armed — the call-site gate, zero allocation. */
  boolean samplingUnknownRb() {
    return unknownRbSample > 0;
  }

  // -------------------------------------------------------------------------------------------
  // Static entry points. Each is a volatile read + branch when no probe is installed.
  // -------------------------------------------------------------------------------------------

  /** The follow thread decoded this ChainSync header. */
  public static void noticed(BlockHeader header) {
    LeiosIngestProbe p = active;
    if (p == null || !p.ingest || !header.isParsed()) {
      return;
    }
    p.markNoticed(header.headerHash(), header.slot());
  }

  /** The bodies for this run of headers are in hand. */
  public static void fetched(List<BlockHeader> headers) {
    LeiosIngestProbe p = active;
    if (p == null || !p.ingest || headers.size() > MAX_STAMPED_FETCH_RUN) {
      return;
    }
    for (BlockHeader header : headers) {
      if (header.isParsed()) {
        p.markFetched(header.headerHash());
      }
    }
  }

  /** This block's body is in hand (the single-block seam). */
  public static void fetched(BlockHeader header) {
    LeiosIngestProbe p = active;
    if (p == null || !p.ingest || !header.isParsed()) {
      return;
    }
    p.markFetched(header.headerHash());
  }

  /** The announcement observer is running at this block's apply. */
  public static void applied(byte[] hash, long slot) {
    LeiosIngestProbe p = active;
    if (p != null && p.ingest) {
      p.markApplied(hash, slot);
    }
  }

  /** The announcing RB's context is now live in {@code byRbHash}. */
  public static void registered(byte[] rbHash, long rbSlot) {
    LeiosIngestProbe p = active;
    if (p != null && p.ingest) {
      p.markRegistered(rbHash, rbSlot);
    }
  }

  /** The vote gate saw bean's selected tip IS this announcing RB. */
  public static void tipMatched(byte[] rbHash) {
    LeiosIngestProbe p = active;
    if (p != null && p.ingest) {
      p.markTipMatched(rbHash);
    }
  }

  /** The vote gate saw this RB's announced closure held (floored at the window open). */
  public static void closureGate(byte[] rbHash) {
    LeiosIngestProbe p = active;
    if (p != null && p.ingest) {
      p.markClosureGate(rbHash);
    }
  }

  /** A vote was cast for this RB at {@code voteSlot} — the breakdown's terminal stage. */
  public static void voted(byte[] rbHash, long voteSlot) {
    LeiosIngestProbe p = active;
    if (p != null && p.ingest) {
      p.markVoted(rbHash, voteSlot);
    }
  }

  /** Whether the unknown-RB sampler is armed. Guard the call site with this (see the class doc). */
  public static boolean samplingUnknownRbVotes() {
    LeiosIngestProbe p = active;
    return p != null && p.samplingUnknownRb();
  }

  /** A peer voted for an RB bean has not seen announced; guard with the predicate above. */
  public static void unknownRb(byte[] rbHash, int voterId, LeiosCommittee committee, long slot) {
    LeiosIngestProbe p = active;
    if (p != null) {
      p.unknownRbVote(rbHash, voterId, committee, slot);
    }
  }

  // -------------------------------------------------------------------------------------------
  // The recording surface (package-private: the unit under test)
  // -------------------------------------------------------------------------------------------

  void markNoticed(byte[] headerHash, long slot) {
    stamp(headerHash, slot, Stage.NOTICED, true);
  }

  void markFetched(byte[] headerHash) {
    stamp(headerHash, UNSET, Stage.FETCHED, false);
  }

  void markApplied(byte[] hash, long slot) {
    stamp(hash, slot, Stage.APPLIED, true);
  }

  void markRegistered(byte[] rbHash, long rbSlot) {
    synchronized (lock) {
      Track track = openTrack(HEX.formatHex(rbHash), rbSlot, true);
      track.registered = true;
      stampInto(track, Stage.REGISTERED);
    }
  }

  void markTipMatched(byte[] rbHash) {
    stamp(rbHash, UNSET, Stage.TIP, false);
  }

  void markClosureGate(byte[] rbHash) {
    stamp(rbHash, UNSET, Stage.CLOSURE_GATE, false);
  }

  void markVoted(byte[] rbHash, long voteSlot) {
    if (!ingest) {
      return;
    }
    synchronized (lock) {
      Track track = tracks.get(HEX.formatHex(rbHash));
      if (track == null || track.emitted) {
        return;
      }
      if (track.voteSlot == UNSET) {
        track.voteSlot = voteSlot;
      }
      stampInto(track, Stage.VOTED);
      report(HEX.formatHex(rbHash), track, "voted");
    }
  }

  /**
   * The unknown-RB sighting sample: {@code rb=<hash12> voter=<pool12|seat:n> t=<iso> slot=<n>}. The
   * settling measurement for the {@code unknown-rb} counter, which today prints per minute with no
   * hash on any line — so neither prior investigation could join a sighting to a real RB.
   */
  void unknownRbVote(byte[] rbHash, int voterId, LeiosCommittee committee, long slot) {
    if (unknownRbSample <= 0) {
      return;
    }
    long n;
    synchronized (lock) {
      n = ++unknownRbSightings;
    }
    if ((n - 1) % unknownRbSample != 0) {
      return;
    }
    String voter =
        committee == null
            ? null
            : committee.member(voterId).map(m -> shortHex(m.poolId())).orElse(null);
    emit(
        "🔬 leios-unknown-rb rb="
            + shortHex(rbHash)
            + " voter="
            + (voter != null ? voter : "seat:" + voterId)
            + " t="
            + Instant.ofEpochMilli(nowMillis.getAsLong())
            + " slot="
            + slot
            + " sample=1/"
            + unknownRbSample
            + " n="
            + n);
  }

  // -------------------------------------------------------------------------------------------
  // Internals
  // -------------------------------------------------------------------------------------------

  private void stamp(byte[] hash, long slot, Stage stage, boolean mayOpen) {
    if (!ingest) {
      return;
    }
    synchronized (lock) {
      Track track = openTrack(HEX.formatHex(hash), slot, mayOpen);
      if (track != null) {
        stampInto(track, stage);
      }
    }
  }

  /**
   * The track for {@code hex}, opening one when {@code mayOpen} (only the stages that carry a slot
   * may open a track — a tip/closure/vote stamp for an RB we never saw must not invent a phantom
   * with an unknown slot). Callers hold {@code lock}.
   */
  private Track openTrack(String hex, long slot, boolean mayOpen) {
    Track track = tracks.get(hex);
    if (track != null || !mayOpen) {
      return track;
    }
    track = new Track(slot);
    tracks.put(hex, track);
    while (tracks.size() > MAX_TRACKED) {
      Iterator<Map.Entry<String, Track>> it = tracks.entrySet().iterator();
      Map.Entry<String, Track> eldest = it.next();
      it.remove();
      // An announcer that never voted is the interesting eviction; a plain non-announcing RB is
      // not (the vote path never involved it) and would be pure log volume.
      if (eldest.getValue().registered && !eldest.getValue().emitted) {
        report(eldest.getKey(), eldest.getValue(), "no-vote");
      }
    }
    return track;
  }

  /** First observation wins: a re-stamp (the 4 Hz pulse re-checks its gates) is ignored. */
  private void stampInto(Track track, Stage stage) {
    if (track.at[stage.ordinal()] == UNSET) {
      track.at[stage.ordinal()] = nowMillis.getAsLong();
    }
  }

  /** Emit this track's breakdown if the sampler selects it. Callers hold {@code lock}. */
  private void report(String rbHex, Track track, String outcome) {
    track.emitted = true;
    if ((ingestReports++ % ingestSample) != 0) {
      return;
    }
    long base = baseMillis(track);
    StringBuilder sb = new StringBuilder(320);
    sb.append("🔬 leios-ingest rb=")
        .append(rbHex, 0, Math.min(12, rbHex.length()))
        .append(" slot=")
        .append(track.slot)
        .append(" out=")
        .append(outcome)
        .append(" base=")
        .append(slotClock != null ? "slot-start" : "first-stage");
    long previous = base;
    for (Stage stage : STAGES) {
      long at = track.at[stage.ordinal()];
      sb.append(' ').append(stage.label).append('=');
      if (at == UNSET) {
        sb.append("n/a");
        continue;
      }
      sb.append(slotsText(at - base))
          .append("sl|")
          .append(at - base)
          .append("ms|d")
          .append(at - previous)
          .append("ms");
      previous = at;
    }
    if (track.voteSlot != UNSET) {
      sb.append(" vote-slot=").append(track.voteSlot);
    }
    sb.append(" sample=1/").append(ingestSample);
    emit(sb.toString());
  }

  /**
   * The zero point: the announcing slot's nominal start when a {@link SlotClock} is wired (the
   * only base against which the {@code [announce+3, announce+7]} window means anything), else the
   * first observed stage — never a silent mix of the two.
   */
  private long baseMillis(Track track) {
    if (slotClock != null && track.slot >= 0) {
      return slotClock.startOf(track.slot).toEpochMilli();
    }
    for (Stage stage : STAGES) {
      if (track.at[stage.ordinal()] != UNSET) {
        return track.at[stage.ordinal()];
      }
    }
    return nowMillis.getAsLong();
  }

  /** Milliseconds as slots, to 2 dp. Locale.ROOT: a decimal comma would corrupt the field. */
  private String slotsText(long millis) {
    return String.format(Locale.ROOT, "%.2f", millis / (double) slotLengthMillis);
  }

  private static String shortHex(byte[] hash) {
    String hex = HEX.formatHex(hash);
    return hex.length() <= 12 ? hex : hex.substring(0, 12);
  }

  /** A probe must never disturb the path it observes — a formatting bug cannot kill the pulse. */
  private void emit(String line) {
    try {
      sink.accept(line);
    } catch (RuntimeException failed) {
      LOG.log(System.Logger.Level.WARNING, "🔬 leios probe emit failed (ignored): " + failed);
    }
  }
}
