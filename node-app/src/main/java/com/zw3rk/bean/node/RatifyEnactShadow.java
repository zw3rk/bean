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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongUnaryOperator;

/**
 * The RATIFY-enact shadow (owner decision 2026-11-02, "count, then flip"): on every epoch boundary
 * the RATIFY monitor's full enactment is recorded on a copy, compared with what the node actually
 * serves, and checked against the chain's own evidence. Nothing reads its result.
 *
 * <p><b>Why.</b> On a snapshot boot without {@code -Dcardano.bean.ratify.enact} the monitor's
 * enacted parameter array reaches the served state, the block validator and the mempool only for
 * its protocol major (WS76 F2). With the flag the whole array does ({@code GovernanceBoot}'s {@code
 * consensusParamsSink}, plus the reward parameters into σ). This shadow counts, per boundary,
 * whether the array the flag would apply agrees with the network, so the default can flip on
 * evidence.
 *
 * <p><b>What a boundary records.</b> The array the flag would apply (it is exactly the array the
 * monitor delivers to its enact consumer: {@link RatifyMonitor.ShadowBoundary#pparams}), whether
 * {@link SnapshotLoader#protocolParamsFromArray} accepts it (the flag's sink decodes it first; a
 * throw there would abandon the enactment), the positions in which it differs from the served array
 * ({@code flip_changes}: what the flip would change today), the enacted and expired ids, the
 * enacted roots, the committee, the constitution's guardrails and the treasury of the boundary's
 * freeze. Those last four are applied on every boot already; they are recorded for the offline
 * check.
 *
 * <p><b>Truth.</b> In node: the transactions of every adopted block of the epoch ({@link
 * RatifyShadowEvidence}): cost models and deposits exactly, fee coefficients, prices, size and
 * execution-unit caps one-sided. Offline: the CSV, one row per epoch with every parameter in a
 * Koios {@code epoch_params} column, the treasury and the enacted ids ({@code
 * scripts/ratify-shadow-check.py}).
 *
 * <p><b>Threads.</b> The taps run on the follow thread under the monitor's lock: they copy and
 * enqueue. A daemon worker judges. Block events are bounded ({@link #QUEUE_CAP}); a dropped block
 * keeps its epoch from counting as clean. Boundary, skip and rollback events are never dropped.
 */
final class RatifyEnactShadow implements RatifyMonitor.ShadowTap, AutoCloseable {

  private static final System.Logger LOG = System.getLogger(RatifyEnactShadow.class.getName());

  /** Kill switch: {@code -Dcardano.bean.ratify.shadow=false}. Default on. */
  static final String PROPERTY = "cardano.bean.ratify.shadow";

  /** Where the per-epoch CSV goes; default {@code <db>/ratify-enact-shadow.csv}. */
  static final String CSV_PROPERTY = "cardano.bean.ratify.shadow.csv";

  /**
   * Block events waiting for the worker, at most. Each holds a copy of the raw block (up to about
   * 90 KB on mainnet), so 256 bound the queue near 23 MB. The worker judges a mainnet block in a
   * few milliseconds; a drop leaves its epoch unresolved, never clean.
   */
  static final int QUEUE_CAP = 256;

  /** The verdict of a component, or of an epoch. */
  enum Verdict {
    AGREE,
    DISAGREE,
    UNRESOLVED,
    UNOBSERVED;

    String label() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }

  /** The per-epoch components with chain evidence, in metric order. */
  static final String[] COMPONENTS = {"cost_models", "deposits", "bounds", "decode"};

  private sealed interface Event {}

  private record BoundaryEvent(RatifyMonitor.ShadowBoundary boundary) implements Event {}

  private record SkippedEvent(long epoch, long slot) implements Event {}

  private record RolledBackEvent(long epoch) implements Event {}

  private record BlockEvent(long slot, byte[] raw) implements Event {}

  private record StopEvent() implements Event {}

  /** The open epoch: the boundary that opened it, what it computed, and its evidence so far. */
  private static final class EpochRecord {
    final RatifyMonitor.ShadowBoundary b;
    final String pparamsHash;
    final ProtocolParams shadow;
    final int shadowMajor;
    final int shadowMinor;
    final String decodeError;
    final ProtocolParams control;
    final int controlMajor;
    final List<Integer> flipChanges;
    final long droppedAtOpen;
    final RatifyShadowEvidence.Tally tally = new RatifyShadowEvidence.Tally();

    EpochRecord(
        RatifyMonitor.ShadowBoundary b,
        String pparamsHash,
        ProtocolParams shadow,
        int shadowMajor,
        int shadowMinor,
        String decodeError,
        ProtocolParams control,
        int controlMajor,
        List<Integer> flipChanges,
        long droppedAtOpen) {
      this.b = b;
      this.pparamsHash = pparamsHash;
      this.shadow = shadow;
      this.shadowMajor = shadowMajor;
      this.shadowMinor = shadowMinor;
      this.decodeError = decodeError;
      this.control = control;
      this.controlMajor = controlMajor;
      this.flipChanges = flipChanges;
      this.droppedAtOpen = droppedAtOpen;
    }
  }

  private final LongUnaryOperator epochOf;
  private final Path csv;
  private final boolean enactFlag;
  private final boolean inline;
  private final LinkedBlockingQueue<Event> queue = new LinkedBlockingQueue<>();
  private final AtomicInteger blockDepth = new AtomicInteger();
  private final AtomicLong submitted = new AtomicLong();
  private final AtomicLong handled = new AtomicLong();
  private final Thread worker;
  private volatile boolean closed;

  // Follow-thread counters.
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong tapNanos = new AtomicLong();
  private final AtomicLong boundaryTapNanos = new AtomicLong();

  // Worker counters (read by the metrics thread).
  private final AtomicLong boundaries = new AtomicLong();
  private final AtomicLong skippedBoundaries = new AtomicLong();
  private final AtomicLong rolledBackEpochs = new AtomicLong();
  private final AtomicLong decodeFailures = new AtomicLong();
  private final AtomicLong blocksJudged = new AtomicLong();
  private final AtomicLong blocksNoRecord = new AtomicLong();
  private final AtomicLong blocksNotConway = new AtomicLong();
  private final AtomicLong blocksUndecodable = new AtomicLong();
  private final AtomicLong errors = new AtomicLong();
  private final AtomicLong workerBoundaryNanos = new AtomicLong();
  private final AtomicLong workerBlockNanos = new AtomicLong();
  private final AtomicLong[] epochsByVerdict = newCounters(Verdict.values().length);
  private final AtomicLong[] componentVerdicts =
      newCounters(COMPONENTS.length * Verdict.values().length);
  // evidence: si match/mismatch/unresolved, deposits agree/disagree, bounds ok/violation/control
  private final AtomicLong[] evidence = newCounters(8);
  private final AtomicLong flipChangeEpochs = new AtomicLong();
  private final AtomicLong flipOfflineOnlyEpochs = new AtomicLong();
  private final AtomicLong flipChangesKeys = new AtomicLong(-1);
  private final AtomicLong cleanEpochs = new AtomicLong();
  private final AtomicLong lastDisagreeEpoch = new AtomicLong(-1);
  private final AtomicLong lastClosedEpoch = new AtomicLong(-1);

  // Worker-only state.
  private EpochRecord open;
  private boolean csvFailed;
  private volatile Verdict lastVerdictForTesting;

  private static MetricsSections.Registration registration;
  private static RatifyEnactShadow current;

  static boolean enabled() {
    return !"false".equalsIgnoreCase(System.getProperty(PROPERTY));
  }

  /**
   * Attach the shadow to {@code monitor}, or log why not. Never throws; returns the shadow or null.
   *
   * @param served the served parameter array (N2C {@code GetCurrentPParams}); null on a boot with
   *     no served state, where the flag changes nothing
   * @param dbDir the node's database directory, for the default CSV path; null for none
   */
  static synchronized RatifyEnactShadow attach(
      RatifyMonitor monitor,
      java.util.function.Supplier<byte[]> served,
      LongUnaryOperator epochOf,
      Path dbDir) {
    if (current != null) {
      current.close();
      current = null;
    }
    try {
      String why = null;
      if (!enabled()) {
        why = "switched off (-D" + PROPERTY + "=false)";
      } else if (monitor == null) {
        why = "no RATIFY monitor on this boot";
      } else if (epochOf == null) {
        why = "no epoch schedule";
      }
      if (why != null) {
        LOG.log(System.Logger.Level.INFO, "RATIFY-ENACT-SHADOW not armed: " + why);
        return null;
      }
      String configured = System.getProperty(CSV_PROPERTY);
      Path csv =
          configured != null && !configured.isBlank()
              ? Path.of(configured)
              : dbDir == null ? null : dbDir.resolve("ratify-enact-shadow.csv");
      boolean flag = Boolean.getBoolean("cardano.bean.ratify.enact");
      RatifyEnactShadow shadow = new RatifyEnactShadow(epochOf, csv, flag, false);
      monitor.setShadowServed(served);
      monitor.setShadowTap(shadow);
      current = shadow;
      LOG.log(
          System.Logger.Level.INFO,
          "RATIFY-ENACT-SHADOW armed: ratify.enact="
              + flag
              + " served="
              + (served == null
                  ? "none (no served state: the flag changes nothing on this boot)"
                  : "n2c")
              + " evidence=script_data_hash,deposits,bounds queue="
              + QUEUE_CAP
              + " csv="
              + (csv == null ? "off" : csv)
              + ". Shadow only: it counts, nothing reads it.");
      return shadow;
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "RATIFY-ENACT-SHADOW not armed: " + e);
      return null;
    }
  }

  /** Drop the shadow and metric section of an earlier boot in this JVM. For tests. */
  static synchronized void resetForTesting() {
    if (current != null) {
      current.close();
      current = null;
    }
    if (registration != null) {
      registration.close();
      registration = null;
    }
  }

  /**
   * @param inline judge on the calling thread (tests); otherwise a daemon worker judges
   */
  RatifyEnactShadow(LongUnaryOperator epochOf, Path csv, boolean enactFlag, boolean inline) {
    this.epochOf = epochOf;
    this.csv = csv;
    this.enactFlag = enactFlag;
    this.inline = inline;
    synchronized (RatifyEnactShadow.class) {
      if (registration != null) {
        registration.close();
      }
      registration = MetricsSections.shared().register("ratify-enact-shadow", this::prometheus);
    }
    if (inline) {
      this.worker = null;
    } else {
      this.worker = new Thread(this::run, "ratify-enact-shadow");
      this.worker.setUncaughtExceptionHandler(NodeFatal.HANDLER); // WS78: node-wide
      this.worker.setDaemon(true);
      this.worker.start();
    }
  }

  // ------------------------------------------------------------------ taps (follow thread)

  @Override
  public void boundary(RatifyMonitor.ShadowBoundary boundary) {
    long t0 = System.nanoTime();
    submit(new BoundaryEvent(boundary));
    boundaryTapNanos.addAndGet(System.nanoTime() - t0);
  }

  @Override
  public void skipped(long epoch, long slot) {
    submit(new SkippedEvent(epoch, slot));
  }

  @Override
  public void rolledBack(long epoch) {
    submit(new RolledBackEvent(epoch));
  }

  @Override
  public void block(LedgerPoint point, byte[] rawBlock) {
    long t0 = System.nanoTime();
    try {
      if (closed || rawBlock == null || rawBlock.length == 0) {
        return;
      }
      if (!inline && blockDepth.get() >= QUEUE_CAP) {
        dropped.incrementAndGet();
        return;
      }
      if (!inline) {
        blockDepth.incrementAndGet();
      }
      submit(new BlockEvent(point.slot(), rawBlock.clone()));
    } finally {
      tapNanos.addAndGet(System.nanoTime() - t0);
    }
  }

  private void submit(Event e) {
    if (closed) {
      return;
    }
    if (inline) {
      handle(e);
    } else {
      submitted.incrementAndGet();
      queue.add(e);
    }
  }

  // ------------------------------------------------------------------ worker

  private void run() {
    while (true) {
      Event e;
      try {
        e = queue.take();
      } catch (InterruptedException interrupted) {
        return;
      }
      if (e instanceof StopEvent) {
        return;
      }
      if (e instanceof BlockEvent) {
        blockDepth.decrementAndGet();
      }
      handle(e);
      handled.incrementAndGet();
    }
  }

  private void handle(Event e) {
    try {
      switch (e) {
        case BoundaryEvent be -> onBoundary(be.boundary());
        case SkippedEvent se -> onSkipped(se.epoch(), se.slot());
        case RolledBackEvent re -> onRolledBack(re.epoch());
        case BlockEvent bl -> onBlock(bl.slot(), bl.raw());
        case StopEvent stop -> {}
      }
    } catch (RuntimeException failure) {
      errors.incrementAndGet();
      LOG.log(System.Logger.Level.WARNING, "[ratify-enact-shadow] event failed: " + failure);
    }
  }

  private void onBoundary(RatifyMonitor.ShadowBoundary b) {
    long t0 = System.nanoTime();
    try {
      if (open != null) {
        if (open.b.epoch() < b.epoch()) {
          close(open);
        }
        // An open record at or above this epoch was undone by a rollback the monitor re-crosses.
        open = null;
      }
      boundaries.incrementAndGet();
      byte[] pp = b.pparams();
      String hash = pp == null ? "none" : HexFormat.of().formatHex(Blake2b.hash256(pp));
      ProtocolParams shadow = null;
      String decodeError = null;
      int major = -1;
      int minor = -1;
      try {
        if (pp == null || pp.length == 0) {
          throw new IllegalArgumentException("no parameter array");
        }
        shadow = SnapshotLoader.protocolParamsFromArray(pp);
        Governance.ProtocolVersion pv = Enact.protocolVersionOf(pp);
        major = Math.toIntExact(pv.major());
        minor = Math.toIntExact(pv.minor());
      } catch (RuntimeException unreadable) {
        decodeError = String.valueOf(unreadable.getMessage()).replace(',', ';');
        decodeFailures.incrementAndGet();
      }
      ProtocolParams control = null;
      int controlMajor = major;
      if (b.served() != null) {
        try {
          control = SnapshotLoader.protocolParamsFromArray(b.served());
          controlMajor = Math.toIntExact(Enact.protocolVersionOf(b.served()).major());
        } catch (RuntimeException unreadable) {
          control = null;
        }
      }
      List<Integer> changes = RatifyShadowPParams.differingPositions(pp, b.served());
      if (changes != null) {
        flipChangesKeys.set(changes.size());
        if (!changes.isEmpty()) {
          flipChangeEpochs.incrementAndGet();
          if (!offlineOnly(changes).isEmpty()) {
            flipOfflineOnlyEpochs.incrementAndGet();
          }
        }
      } else {
        flipChangesKeys.set(-1);
      }
      open =
          new EpochRecord(
              b,
              hash,
              shadow,
              major,
              minor,
              decodeError,
              control,
              controlMajor,
              changes,
              dropped.get());
      LOG.log(
          decodeError != null ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
          "RATIFY-ENACT-SHADOW boundary epoch="
              + b.epoch()
              + " slot="
              + b.slot()
              + " pparams="
              + shortHash(hash)
              + " pv="
              + major
              + "."
              + minor
              + " enacted="
              + b.enacted().size()
              + " expired="
              + b.expired().size()
              + " flip_changes="
              + (b.served() == null ? "n/a" : RatifyShadowPParams.names(changes))
              + " offline_only="
              + (changes == null ? "n/a" : RatifyShadowPParams.names(offlineOnly(changes)))
              + " treasury="
              + treasuryText(b.treasury())
              + " committee="
              + shortHash(committeeHash(b.committee()))
              + " constitution="
              + guardrailsText(b.guardrails())
              + " decode="
              + (decodeError == null ? "ok" : decodeError));
    } finally {
      workerBoundaryNanos.addAndGet(System.nanoTime() - t0);
    }
  }

  private void onSkipped(long epoch, long slot) {
    if (open != null) {
      if (open.b.epoch() < epoch) {
        close(open);
      }
      open = null;
    }
    skippedBoundaries.incrementAndGet();
    cleanEpochs.set(0);
    LOG.log(
        System.Logger.Level.WARNING,
        "RATIFY-ENACT-SHADOW epoch="
            + epoch
            + " SKIPPED at slot "
            + slot
            + ": the monitor did not tally this boundary, so ratify.enact would enact nothing"
            + " there; clean_epochs=0");
  }

  private void onRolledBack(long epoch) {
    if (open != null && open.b.epoch() > epoch) {
      rolledBackEpochs.incrementAndGet();
      open = null; // the re-crossing delivers the boundary again
    }
  }

  private void onBlock(long slot, byte[] raw) {
    long t0 = System.nanoTime();
    try {
      EpochRecord r = open;
      if (r == null || r.shadow == null || epochOf.applyAsLong(slot) != r.b.epoch()) {
        blocksNoRecord.incrementAndGet();
        return;
      }
      BlockView block;
      List<ConwayBlockBody.BlockTransaction> txs;
      try {
        block = BlockView.decode(raw);
        if (!block.isConway()) {
          blocksNotConway.incrementAndGet();
          return;
        }
        txs = ConwayBlockBody.decode(block.bodySegments()).transactions();
      } catch (RuntimeException undecodable) {
        blocksUndecodable.incrementAndGet();
        r.tally.undecodedBlocks++;
        return;
      }
      RatifyShadowEvidence.judge(txs, r.shadow, r.shadowMajor, r.control, r.controlMajor, r.tally);
      blocksJudged.incrementAndGet();
    } finally {
      workerBlockNanos.addAndGet(System.nanoTime() - t0);
    }
  }

  /** Close {@code r}: verdicts, counters, the epoch line and the CSV row. */
  private void close(EpochRecord r) {
    RatifyShadowEvidence.Tally t = r.tally;
    long drops = Math.max(0, dropped.get() - r.droppedAtOpen);
    Verdict costModels =
        t.siMismatch > 0
            ? Verdict.DISAGREE
            : t.siUnresolved > 0
                ? Verdict.UNRESOLVED
                : t.siMatch > 0 ? Verdict.AGREE : Verdict.UNOBSERVED;
    Verdict deposits =
        t.depDisagree > 0 ? Verdict.DISAGREE : t.depAgree > 0 ? Verdict.AGREE : Verdict.UNOBSERVED;
    Verdict bounds =
        t.boundsViolation > 0
            ? Verdict.DISAGREE
            : t.boundsOk > 0 ? Verdict.AGREE : Verdict.UNOBSERVED;
    Verdict decode = r.decodeError != null ? Verdict.DISAGREE : Verdict.UNOBSERVED;
    Verdict[] parts = {costModels, deposits, bounds, decode};
    Verdict epoch = epochVerdict(costModels, deposits, bounds, decode, drops, t.undecodedBlocks);
    for (int i = 0; i < parts.length; i++) {
      componentVerdicts[i * Verdict.values().length + parts[i].ordinal()].incrementAndGet();
    }
    epochsByVerdict[epoch.ordinal()].incrementAndGet();
    evidence[0].addAndGet(t.siMatch);
    evidence[1].addAndGet(t.siMismatch);
    evidence[2].addAndGet(t.siUnresolved);
    evidence[3].addAndGet(t.depAgree);
    evidence[4].addAndGet(t.depDisagree);
    evidence[5].addAndGet(t.boundsOk);
    evidence[6].addAndGet(t.boundsViolation);
    evidence[7].addAndGet(t.boundsControl);
    if (epoch == Verdict.DISAGREE) {
      cleanEpochs.set(0);
      lastDisagreeEpoch.set(r.b.epoch());
    } else if (epoch == Verdict.AGREE) {
      cleanEpochs.incrementAndGet();
    }
    lastClosedEpoch.set(r.b.epoch());
    lastVerdictForTesting = epoch;
    String line =
        "RATIFY-ENACT-SHADOW epoch="
            + r.b.epoch()
            + " verdict="
            + epoch.label()
            + " cost_models="
            + costModels.label()
            + "("
            + t.siMatch
            + "/"
            + t.siMismatch
            + "/"
            + t.siUnresolved
            + ") deposits="
            + deposits.label()
            + "("
            + t.depAgree
            + "/"
            + t.depDisagree
            + ") bounds="
            + bounds.label()
            + "("
            + t.boundsOk
            + "/"
            + t.boundsViolation
            + "/"
            + t.boundsControl
            + ") decode="
            + (r.decodeError == null ? "ok" : "FAILED")
            + " blocks="
            + t.blocks
            + " txs="
            + t.txs
            + " undecoded_blocks="
            + t.undecodedBlocks
            + " dropped="
            + drops
            + " flip_changes="
            + (r.b.served() == null ? "n/a" : RatifyShadowPParams.names(r.flipChanges))
            + " pparams="
            + shortHash(r.pparamsHash)
            + " clean_epochs="
            + cleanEpochs.get();
    LOG.log(
        epoch == Verdict.DISAGREE ? System.Logger.Level.WARNING : System.Logger.Level.INFO, line);
    if (epoch == Verdict.DISAGREE || costModels == Verdict.UNRESOLVED) {
      for (String example : t.examples) {
        LOG.log(
            System.Logger.Level.WARNING,
            "[ratify-enact-shadow] epoch=" + r.b.epoch() + " " + example);
      }
    }
    writeCsv(r, epoch, parts, drops);
  }

  /**
   * The epoch's verdict: any component DISAGREE disagrees; otherwise an unresolved cost model, a
   * dropped or undecodable block leaves it UNRESOLVED; otherwise it AGREES only on exact evidence
   * (cost models or deposits): bounds alone are one-sided and leave it UNOBSERVED.
   */
  static Verdict epochVerdict(
      Verdict costModels,
      Verdict deposits,
      Verdict bounds,
      Verdict decode,
      long drops,
      long undecodedBlocks) {
    if (costModels == Verdict.DISAGREE
        || deposits == Verdict.DISAGREE
        || bounds == Verdict.DISAGREE
        || decode == Verdict.DISAGREE) {
      return Verdict.DISAGREE;
    }
    if (costModels == Verdict.UNRESOLVED || drops > 0 || undecodedBlocks > 0) {
      return Verdict.UNRESOLVED;
    }
    if (costModels == Verdict.AGREE || deposits == Verdict.AGREE) {
      return Verdict.AGREE;
    }
    return Verdict.UNOBSERVED;
  }

  private static List<Integer> offlineOnly(List<Integer> changes) {
    List<Integer> out = new ArrayList<>();
    for (int p : changes) {
      if (!RatifyShadowPParams.OBSERVABLE.contains(p)) {
        out.add(p);
      }
    }
    return out;
  }

  // ------------------------------------------------------------------ hashes and text

  /**
   * Blake2b-256 of {@code [present, quorum_num, quorum_den, [[is_script, hash, term_end]...]]}, the
   * members in {@link CommitteeMembership#ORDER}; {@code none} when nothing tracks a committee.
   */
  static String committeeHash(CommitteeMembership c) {
    if (c == null) {
      return "none";
    }
    CborWriter w = new CborWriter().writeArrayHeader(4).writeBool(c.present());
    w.writeInteger(c.quorum().numerator()).writeInteger(c.quorum().denominator());
    w.writeArrayHeader(c.members().size());
    for (Map.Entry<Credential, Long> m : c.members().entrySet()) {
      w.writeArrayHeader(3)
          .writeBool(m.getKey().isScript())
          .writeBytes(m.getKey().hash())
          .writeUInt(m.getValue());
    }
    return HexFormat.of().formatHex(Blake2b.hash256(w.toByteArray()));
  }

  static String guardrailsText(RatifyMonitor.Guardrails g) {
    if (g == null) {
      return "unknown";
    }
    Optional<byte[]> script = g.script();
    return script.map(s -> HexFormat.of().formatHex(s)).orElse("none");
  }

  static String ids(List<GovActionId> ids) {
    if (ids == null || ids.isEmpty()) {
      return "";
    }
    StringBuilder s = new StringBuilder();
    for (GovActionId id : ids) {
      if (s.length() > 0) {
        s.append('|');
      }
      s.append(HexFormat.of().formatHex(id.txId())).append('#').append(id.index());
    }
    return s.toString();
  }

  private static String root(Optional<GovActionId> id) {
    return id == null || id.isEmpty() ? "" : ids(List.of(id.get()));
  }

  private static String treasuryText(long treasury) {
    return treasury == GovernanceEnactment.UNBOUNDED_TREASURY ? "unknown" : Long.toString(treasury);
  }

  private static String shortHash(String hash) {
    return hash.length() > 16 ? hash.substring(0, 16) : hash;
  }

  // ------------------------------------------------------------------ CSV

  static final String CSV_FIXED =
      "epoch,boundary_slot,verdict,clean_epochs,cost_models,deposits,bounds,decode,blocks,txs,"
          + "si_match,si_mismatch,si_unresolved,dep_agree,dep_disagree,bounds_ok,bounds_violation,"
          + "bounds_control,dropped,ratify_enact,pparams_blake2b256,flip_changes,flip_offline_only,"
          + "enacted_ids,expired_ids,treasury,committee_blake2b256,committee_members,"
          + "committee_quorum,constitution_guardrails,root_pparams,root_hard_fork,root_committee,"
          + "root_constitution";

  static String csvHeader() {
    return CSV_FIXED + "," + String.join(",", RatifyShadowPParams.COLUMNS) + ",pparams_cbor\n";
  }

  private void writeCsv(EpochRecord r, Verdict epoch, Verdict[] parts, long drops) {
    if (csv == null || csvFailed) {
      return;
    }
    try {
      RatifyMonitor.ShadowBoundary b = r.b;
      RatifyShadowEvidence.Tally t = r.tally;
      List<String> cells = new ArrayList<>();
      cells.add(Long.toString(b.epoch()));
      cells.add(Long.toString(b.slot()));
      cells.add(epoch.label());
      cells.add(Long.toString(cleanEpochs.get()));
      for (Verdict v : parts) {
        cells.add(v.label());
      }
      for (long v :
          new long[] {
            t.blocks,
            t.txs,
            t.siMatch,
            t.siMismatch,
            t.siUnresolved,
            t.depAgree,
            t.depDisagree,
            t.boundsOk,
            t.boundsViolation,
            t.boundsControl,
            drops
          }) {
        cells.add(Long.toString(v));
      }
      cells.add(Boolean.toString(enactFlag));
      cells.add(r.pparamsHash);
      cells.add(b.served() == null ? "n/a" : RatifyShadowPParams.names(r.flipChanges));
      cells.add(
          r.flipChanges == null ? "n/a" : RatifyShadowPParams.names(offlineOnly(r.flipChanges)));
      cells.add(ids(b.enacted()));
      cells.add(ids(b.expired()));
      cells.add(treasuryText(b.treasury()));
      cells.add(committeeHash(b.committee()));
      cells.add(b.committee() == null ? "" : Integer.toString(b.committee().members().size()));
      cells.add(
          b.committee() == null
              ? ""
              : b.committee().quorum().numerator() + "/" + b.committee().quorum().denominator());
      cells.add(guardrailsText(b.guardrails()));
      cells.add(b.relation() == null ? "" : root(b.relation().pparams()));
      cells.add(b.relation() == null ? "" : root(b.relation().hardFork()));
      cells.add(b.relation() == null ? "" : root(b.relation().committee()));
      cells.add(b.relation() == null ? "" : root(b.relation().constitution()));
      cells.addAll(RatifyShadowPParams.columns(b.pparams()));
      cells.add(b.pparams() == null ? "" : HexFormat.of().formatHex(b.pparams()));
      String row = String.join(",", cells) + "\n";
      Path parent = csv.toAbsolutePath().getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      boolean fresh = !Files.exists(csv) || Files.size(csv) == 0;
      Files.writeString(
          csv,
          fresh ? csvHeader() + row : row,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException | RuntimeException failure) {
      csvFailed = true;
      LOG.log(
          System.Logger.Level.WARNING, "RATIFY-ENACT-SHADOW: CSV " + csv + " disabled: " + failure);
    }
  }

  // ------------------------------------------------------------------ metrics

  String prometheus() {
    StringBuilder out = new StringBuilder(4096);
    gauge(out, "bean_ratify_enact_shadow_enabled", "1 when the RATIFY-enact shadow is armed.", 1);
    gauge(
        out,
        "bean_ratify_enact_shadow_ratify_enact",
        "1 when -Dcardano.bean.ratify.enact=true (the shadow then equals the served pparams).",
        enactFlag ? 1 : 0);
    counter(
        out,
        "bean_ratify_enact_shadow_boundaries_total",
        "Tallied boundaries the shadow recorded.",
        boundaries.get());
    counter(
        out,
        "bean_ratify_enact_shadow_skipped_boundaries_total",
        "Boundaries the monitor did not tally (missing pulser or a tally throw); each resets"
            + " clean_epochs.",
        skippedBoundaries.get());
    counter(
        out,
        "bean_ratify_enact_shadow_rolled_back_epochs_total",
        "Open epochs a rollback undid before they closed.",
        rolledBackEpochs.get());
    counter(
        out,
        "bean_ratify_enact_shadow_decode_failures_total",
        "Boundaries whose array SnapshotLoader.protocolParamsFromArray refused (the flag's sink"
            + " would fail).",
        decodeFailures.get());
    out.append("# HELP bean_ratify_enact_shadow_epochs_total Closed epochs by verdict.\n")
        .append("# TYPE bean_ratify_enact_shadow_epochs_total counter\n");
    for (Verdict v : Verdict.values()) {
      out.append("bean_ratify_enact_shadow_epochs_total{verdict=\"")
          .append(v.label())
          .append("\"} ")
          .append(epochsByVerdict[v.ordinal()].get())
          .append('\n');
    }
    out.append("# HELP bean_ratify_enact_shadow_component_epochs_total Closed epochs by component")
        .append(" verdict.\n# TYPE bean_ratify_enact_shadow_component_epochs_total counter\n");
    for (int c = 0; c < COMPONENTS.length; c++) {
      for (Verdict v : Verdict.values()) {
        out.append("bean_ratify_enact_shadow_component_epochs_total{component=\"")
            .append(COMPONENTS[c])
            .append("\",verdict=\"")
            .append(v.label())
            .append("\"} ")
            .append(componentVerdicts[c * Verdict.values().length + v.ordinal()].get())
            .append('\n');
      }
    }
    String[][] ev = {
      {"script_integrity", "match"},
      {"script_integrity", "mismatch"},
      {"script_integrity", "unresolved"},
      {"deposits", "agree"},
      {"deposits", "disagree"},
      {"bounds", "ok"},
      {"bounds", "violation"},
      {"bounds", "control"}
    };
    out.append(
            "# HELP bean_ratify_enact_shadow_evidence_total Transaction-level evidence of closed")
        .append(" epochs (mismatch, disagree and violation are disagreements; control is a probe")
        .append(" artefact the served pparams share).\n")
        .append("# TYPE bean_ratify_enact_shadow_evidence_total counter\n");
    for (int i = 0; i < ev.length; i++) {
      out.append("bean_ratify_enact_shadow_evidence_total{check=\"")
          .append(ev[i][0])
          .append("\",result=\"")
          .append(ev[i][1])
          .append("\"} ")
          .append(evidence[i].get())
          .append('\n');
    }
    gauge(
        out,
        "bean_ratify_enact_shadow_clean_epochs",
        "Consecutive closed epochs that AGREE on exact chain evidence with no drop. A disagreement"
            + " or a skipped boundary resets it; unresolved and unobserved epochs leave it.",
        cleanEpochs.get());
    gauge(
        out,
        "bean_ratify_enact_shadow_last_disagree_epoch",
        "Epoch of the newest disagreement, -1 if none this process.",
        lastDisagreeEpoch.get());
    gauge(
        out,
        "bean_ratify_enact_shadow_last_closed_epoch",
        "Newest closed epoch, -1 if none.",
        lastClosedEpoch.get());
    gauge(
        out,
        "bean_ratify_enact_shadow_flip_changes_keys",
        "Positions in which the newest boundary's array differs from the served array (what the"
            + " flip would change); -1 when there is no served array.",
        flipChangesKeys.get());
    counter(
        out,
        "bean_ratify_enact_shadow_flip_change_epochs_total",
        "Boundaries at which the flip would have changed the served array.",
        flipChangeEpochs.get());
    counter(
        out,
        "bean_ratify_enact_shadow_flip_offline_only_epochs_total",
        "Of those, boundaries changing a position only the offline check can verify.",
        flipOfflineOnlyEpochs.get());
    counter(
        out, "bean_ratify_enact_shadow_blocks_judged_total", "Blocks judged.", blocksJudged.get());
    out.append(
            "# HELP bean_ratify_enact_shadow_blocks_skipped_total Blocks not judged, by reason.\n")
        .append("# TYPE bean_ratify_enact_shadow_blocks_skipped_total counter\n")
        .append("bean_ratify_enact_shadow_blocks_skipped_total{reason=\"no_record\"} ")
        .append(blocksNoRecord.get())
        .append("\nbean_ratify_enact_shadow_blocks_skipped_total{reason=\"not_conway\"} ")
        .append(blocksNotConway.get())
        .append("\nbean_ratify_enact_shadow_blocks_skipped_total{reason=\"undecodable\"} ")
        .append(blocksUndecodable.get())
        .append('\n');
    counter(
        out,
        "bean_ratify_enact_shadow_dropped_total",
        "Blocks dropped because the queue was full; their epoch cannot count as clean.",
        dropped.get());
    counter(out, "bean_ratify_enact_shadow_errors_total", "Worker exceptions.", errors.get());
    gauge(
        out,
        "bean_ratify_enact_shadow_queue_depth",
        "Block events waiting for the worker.",
        blockDepth.get());
    counter(
        out,
        "bean_ratify_enact_shadow_tap_nanos_total",
        "Nanoseconds the FOLLOW thread spent in the block tap (copy and enqueue).",
        tapNanos.get());
    counter(
        out,
        "bean_ratify_enact_shadow_boundary_tap_nanos_total",
        "Nanoseconds the FOLLOW thread spent in the boundary tap (enqueue only; the monitor's copy"
            + " is not included).",
        boundaryTapNanos.get());
    counter(
        out,
        "bean_ratify_enact_shadow_worker_boundary_nanos_total",
        "Nanoseconds the worker spent on boundaries (hash, decode, diff, close of the previous"
            + " epoch, CSV).",
        workerBoundaryNanos.get());
    counter(
        out,
        "bean_ratify_enact_shadow_worker_block_nanos_total",
        "Nanoseconds the worker spent decoding and judging blocks.",
        workerBlockNanos.get());
    return out.toString();
  }

  private static void counter(StringBuilder out, String name, String help, long v) {
    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
    out.append("# TYPE ").append(name).append(" counter\n");
    out.append(name).append(' ').append(v).append('\n');
  }

  private static void gauge(StringBuilder out, String name, String help, long v) {
    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
    out.append("# TYPE ").append(name).append(" gauge\n");
    out.append(name).append(' ').append(v).append('\n');
  }

  private static AtomicLong[] newCounters(int n) {
    AtomicLong[] a = new AtomicLong[n];
    for (int i = 0; i < n; i++) {
      a[i] = new AtomicLong();
    }
    return a;
  }

  // ------------------------------------------------------------------ test and shutdown access

  /**
   * Judge {@code txs} as a block at {@code slot} of the open epoch (tests: a block's transactions
   * without its header). False when no open epoch takes them.
   */
  boolean judgeForTesting(long slot, List<ConwayBlockBody.BlockTransaction> txs) {
    EpochRecord r = open;
    if (r == null || r.shadow == null || epochOf.applyAsLong(slot) != r.b.epoch()) {
      return false;
    }
    RatifyShadowEvidence.judge(txs, r.shadow, r.shadowMajor, r.control, r.controlMajor, r.tally);
    return true;
  }

  /** Close the open epoch now (tests; the node closes an epoch at the next boundary). */
  void closeOpenEpochForTesting() {
    if (open != null) {
      close(open);
      open = null;
    }
  }

  /** The open epoch's boundary, or null. */
  RatifyMonitor.ShadowBoundary openBoundaryForTesting() {
    EpochRecord r = open;
    return r == null ? null : r.b;
  }

  /** The open epoch's flip changes, or null. */
  List<Integer> openFlipChangesForTesting() {
    EpochRecord r = open;
    return r == null ? null : r.flipChanges;
  }

  RatifyShadowEvidence.Tally openTallyForTesting() {
    EpochRecord r = open;
    return r == null ? null : r.tally;
  }

  Verdict lastVerdictForTesting() {
    return lastVerdictForTesting;
  }

  long cleanEpochsForTesting() {
    return cleanEpochs.get();
  }

  long droppedForTesting() {
    return dropped.get();
  }

  /** Wait until the worker has handled every event submitted so far (at most {@code ms}). */
  boolean awaitIdleForTesting(long ms) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
    while (handled.get() < submitted.get()) {
      if (System.nanoTime() > deadline) {
        return false;
      }
      Thread.sleep(2);
    }
    return true;
  }

  @Override
  public void close() {
    closed = true;
    if (worker != null) {
      queue.add(new StopEvent());
      try {
        worker.join(2_000);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
