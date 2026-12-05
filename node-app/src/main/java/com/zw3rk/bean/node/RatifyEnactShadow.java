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
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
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
 * <p><b>What a boundary records.</b> The array the flag would apply ({@link
 * RatifyMonitor.ShadowBoundary#pparams}), whether {@link SnapshotLoader#protocolParamsFromArray}
 * accepts it (the flag's sink decodes it first), the positions whose VALUE differs from the served
 * array ({@code flip_changes}: what the flip changes today) and, apart, the positions that differ
 * in encoding only, the enacted and expired ids, the enacted roots, the committee, the
 * constitution's guardrails and the freeze's treasury.
 *
 * <p><b>Truth.</b> In node: the transactions of every adopted block of the epoch ({@link
 * RatifyShadowEvidence}). An epoch AGREES only when every changed position the evidence can confirm
 * exactly ({@link RatifyShadowPParams#EXACT}) was confirmed in it: each changed cost-model language
 * by a reproduced Plutus hash, each changed deposit by a declaration. Offline: the CSV and {@code
 * scripts/ratify-shadow-check.py} against Koios.
 *
 * <p><b>Threads.</b> The taps run on the follow thread under the monitor's lock: they copy and
 * enqueue, and they read the drop count there, so a drop is charged to the epoch whose block it
 * was. A daemon worker judges. Block events are bounded ({@link #QUEUE_CAP}); boundary, skip and
 * rollback events are not dropped. A diagnostic must never take the node down: any throwable but a
 * {@link VirtualMachineError} disables the shadow (logged once, metric {@code disabled 1}) and the
 * node carries on.
 */
final class RatifyEnactShadow implements RatifyMonitor.ShadowTap, AutoCloseable {

  private static final System.Logger LOG = System.getLogger(RatifyEnactShadow.class.getName());

  /** Kill switch: {@code -Dcardano.bean.ratify.shadow=false}. Default on. */
  static final String PROPERTY = "cardano.bean.ratify.shadow";

  /** Where the per-epoch CSV goes; default {@code <db>/ratify-enact-shadow.csv}. */
  static final String CSV_PROPERTY = "cardano.bean.ratify.shadow.csv";

  /**
   * Block events waiting for the worker, at most. Each holds a copy of the raw block (up to about
   * 90 KB on mainnet), so 256 bound the queue near 23 MB. A drop leaves its epoch unresolved.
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

  /**
   * {@code droppedAtSubmit}: the drop count read on the follow thread when the boundary crossed.
   */
  private record BoundaryEvent(RatifyMonitor.ShadowBoundary boundary, long droppedAtSubmit)
      implements Event {}

  private record SkippedEvent(long epoch, long slot, long droppedAtSubmit) implements Event {}

  private record RolledBackEvent(long epoch) implements Event {}

  /** A block: its raw bytes, or (tests) its decoded transactions. */
  private record BlockEvent(long slot, byte[] raw, List<ConwayBlockBody.BlockTransaction> txs)
      implements Event {}

  private record StopEvent() implements Event {}

  /** The open epoch: the boundary that opened it, what it computed, and its evidence so far. */
  private static final class EpochRecord {
    RatifyMonitor.ShadowBoundary b;
    String pparamsHash;
    ProtocolParams shadow;
    int shadowMajor;
    int shadowMinor;
    String decodeError;
    ProtocolParams control;
    int controlMajor;
    List<Integer> flipChanges;
    List<Integer> encodingOnly;

    /** Per language ordinal: its cost model differs between the shadow and the served array. */
    boolean[] changedLanguages = new boolean[RatifyShadowEvidence.LANGUAGES];

    long droppedAtOpen;
    final RatifyShadowEvidence.Tally tally = new RatifyShadowEvidence.Tally();
  }

  private final LongUnaryOperator epochOf;
  private final Path csv;
  final boolean enactFlag;
  private final boolean inline;
  private final LinkedBlockingQueue<Event> queue = new LinkedBlockingQueue<>();
  final AtomicInteger blockDepth = new AtomicInteger();
  private final AtomicLong submitted = new AtomicLong();
  private final AtomicLong handled = new AtomicLong();
  private final Thread worker;
  private volatile boolean closed;
  volatile boolean disabled;
  private volatile CountDownLatch gate;
  private volatile Runnable onBlockForTesting;

  // Follow-thread counters.
  final AtomicLong dropped = new AtomicLong();
  final AtomicLong tapNanos = new AtomicLong();
  final AtomicLong boundaryTapNanos = new AtomicLong();

  // Worker counters (read by the metrics thread).
  final AtomicLong boundaries = new AtomicLong();
  final AtomicLong skippedBoundaries = new AtomicLong();
  final AtomicLong rolledBackEpochs = new AtomicLong();
  final AtomicLong decodeFailures = new AtomicLong();
  final AtomicLong blocksJudged = new AtomicLong();
  final AtomicLong blocksNoRecord = new AtomicLong();
  final AtomicLong blocksNotConway = new AtomicLong();
  final AtomicLong blocksUndecodable = new AtomicLong();
  final AtomicLong errors = new AtomicLong();
  final AtomicLong workerBoundaryNanos = new AtomicLong();
  final AtomicLong workerBlockNanos = new AtomicLong();
  final AtomicLong[] epochsByVerdict = newCounters(Verdict.values().length);
  final AtomicLong[] componentVerdicts = newCounters(COMPONENTS.length * Verdict.values().length);
  // si match/mismatch/unresolved, deposits agree/disagree, bounds ok/violation/control/unresolved
  final AtomicLong[] evidence = newCounters(9);
  final AtomicLong flipChangeEpochs = new AtomicLong();
  final AtomicLong flipOfflineOnlyEpochs = new AtomicLong();
  final AtomicLong encodingOnlyEpochs = new AtomicLong();
  final AtomicLong uncoveredEpochs = new AtomicLong();
  final AtomicLong flipChangesKeys = new AtomicLong(-1);
  final AtomicLong cleanEpochs = new AtomicLong();
  final AtomicLong lastDisagreeEpoch = new AtomicLong(-1);
  final AtomicLong lastClosedEpoch = new AtomicLong(-1);

  // Worker-only state.
  private EpochRecord open;
  private boolean csvFailed;
  private volatile Verdict lastVerdictForTesting;
  private volatile String lastUncoveredForTesting;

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
      boolean flag = com.zw3rk.bean.ledger.conway.Enact.ratifyEnactConfigured();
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
      // The backstop only: handle() catches everything but a VirtualMachineError itself.
      this.worker.setUncaughtExceptionHandler(NodeFatal.HANDLER);
      this.worker.setDaemon(true);
      this.worker.start();
    }
  }

  // ------------------------------------------------------------------ taps (follow thread)

  @Override
  public void boundary(RatifyMonitor.ShadowBoundary boundary) {
    long t0 = System.nanoTime();
    submit(new BoundaryEvent(boundary, dropped.get()));
    boundaryTapNanos.addAndGet(System.nanoTime() - t0);
  }

  @Override
  public void skipped(long epoch, long slot) {
    submit(new SkippedEvent(epoch, slot, dropped.get()));
  }

  @Override
  public void rolledBack(long epoch) {
    submit(new RolledBackEvent(epoch));
  }

  @Override
  public void block(LedgerPoint point, byte[] rawBlock) {
    long t0 = System.nanoTime();
    try {
      if (rawBlock != null && rawBlock.length > 0) {
        submitBlock(point.slot(), rawBlock, null);
      }
    } finally {
      tapNanos.addAndGet(System.nanoTime() - t0);
    }
  }

  /** Tests: a block given by its transactions, through the same bounded path as {@link #block}. */
  void blockTransactionsForTesting(long slot, List<ConwayBlockBody.BlockTransaction> txs) {
    submitBlock(slot, null, txs);
  }

  private void submitBlock(long slot, byte[] raw, List<ConwayBlockBody.BlockTransaction> txs) {
    if (closed) {
      return;
    }
    if (!inline) {
      if (blockDepth.get() >= QUEUE_CAP) {
        dropped.incrementAndGet();
        return;
      }
      blockDepth.incrementAndGet();
    }
    submit(new BlockEvent(slot, raw == null ? null : raw.clone(), txs));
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
    while (!disabled) {
      Event e;
      try {
        CountDownLatch g = gate;
        if (g != null) {
          g.await();
        }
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
    if (disabled) {
      return;
    }
    try {
      switch (e) {
        case BoundaryEvent be -> onBoundary(be.boundary(), be.droppedAtSubmit());
        case SkippedEvent se -> onSkipped(se.epoch(), se.slot(), se.droppedAtSubmit());
        case RolledBackEvent re -> onRolledBack(re.epoch());
        case BlockEvent bl -> onBlock(bl.slot(), bl.raw(), bl.txs());
        case StopEvent stop -> {}
      }
    } catch (VirtualMachineError fatal) {
      throw fatal; // OutOfMemoryError, StackOverflowError, InternalError: the node's to handle
    } catch (RuntimeException failure) {
      errors.incrementAndGet(); // one event lost; the shadow carries on
      LOG.log(System.Logger.Level.WARNING, "[ratify-enact-shadow] event failed: " + failure);
    } catch (Throwable broken) {
      disable(broken);
    }
  }

  /** Stop judging for good, once, and keep the node running. */
  private void disable(Throwable cause) {
    if (disabled) {
      return;
    }
    disabled = true;
    closed = true;
    errors.incrementAndGet();
    queue.clear();
    blockDepth.set(0);
    LOG.log(
        System.Logger.Level.ERROR,
        "RATIFY-ENACT-SHADOW disabled: the shadow threw "
            + cause
            + "; it counts nothing more until a restart (the node itself carries on)",
        cause);
  }

  private void onBoundary(RatifyMonitor.ShadowBoundary b, long droppedAtSubmit) {
    long t0 = System.nanoTime();
    try {
      if (open != null) {
        if (open.b.epoch() < b.epoch()) {
          close(open, droppedAtSubmit);
        }
        // An open record at or above this epoch was undone by a rollback the monitor re-crosses.
        open = null;
      }
      boundaries.incrementAndGet();
      EpochRecord r = new EpochRecord();
      r.b = b;
      r.droppedAtOpen = droppedAtSubmit;
      byte[] pp = b.pparams();
      r.pparamsHash = pp == null ? "none" : HexFormat.of().formatHex(Blake2b.hash256(pp));
      r.shadowMajor = -1;
      r.shadowMinor = -1;
      try {
        if (pp == null || pp.length == 0) {
          throw new IllegalArgumentException("no parameter array");
        }
        r.shadow = SnapshotLoader.protocolParamsFromArray(pp);
        Governance.ProtocolVersion pv = Enact.protocolVersionOf(pp);
        r.shadowMajor = Math.toIntExact(pv.major());
        r.shadowMinor = Math.toIntExact(pv.minor());
      } catch (RuntimeException unreadable) {
        r.decodeError = String.valueOf(unreadable.getMessage()).replace(',', ';');
        decodeFailures.incrementAndGet();
      }
      r.controlMajor = r.shadowMajor;
      if (b.served() != null) {
        try {
          r.control = SnapshotLoader.protocolParamsFromArray(b.served());
          r.controlMajor = Math.toIntExact(Enact.protocolVersionOf(b.served()).major());
        } catch (RuntimeException unreadable) {
          r.control = null;
        }
      }
      r.flipChanges = RatifyShadowPParams.differingPositions(pp, b.served());
      r.encodingOnly = RatifyShadowPParams.encodingOnlyPositions(pp, b.served());
      if (r.shadow != null && r.control != null) {
        for (int l = 0; l < RatifyShadowEvidence.LANGUAGES; l++) {
          r.changedLanguages[l] = !sameModel(r.shadow.costModels(), r.control.costModels(), l);
        }
      }
      if (r.flipChanges != null) {
        flipChangesKeys.set(r.flipChanges.size());
        if (!r.flipChanges.isEmpty()) {
          flipChangeEpochs.incrementAndGet();
          if (!offlineOnly(r.flipChanges).isEmpty()) {
            flipOfflineOnlyEpochs.incrementAndGet();
          }
        }
      } else {
        flipChangesKeys.set(-1);
      }
      if (r.encodingOnly != null && !r.encodingOnly.isEmpty()) {
        encodingOnlyEpochs.incrementAndGet();
      }
      open = r;
      LOG.log(
          r.decodeError != null ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
          "RATIFY-ENACT-SHADOW boundary epoch="
              + b.epoch()
              + " slot="
              + b.slot()
              + " pparams="
              + shortHash(r.pparamsHash)
              + " pv="
              + r.shadowMajor
              + "."
              + r.shadowMinor
              + " enacted="
              + b.enacted().size()
              + " expired="
              + b.expired().size()
              + " flip_changes="
              + (b.served() == null ? "n/a" : RatifyShadowPParams.names(r.flipChanges))
              + " offline_only="
              + (r.flipChanges == null
                  ? "n/a"
                  : RatifyShadowPParams.names(offlineOnly(r.flipChanges)))
              + " encoding_only="
              + (b.served() == null ? "n/a" : RatifyShadowPParams.names(r.encodingOnly))
              + " treasury="
              + treasuryText(b.treasury())
              + " committee="
              + shortHash(committeeHash(b.committee()))
              + " constitution="
              + guardrailsText(b.guardrails())
              + " decode="
              + (r.decodeError == null ? "ok" : r.decodeError));
    } finally {
      workerBoundaryNanos.addAndGet(System.nanoTime() - t0);
    }
  }

  private static boolean sameModel(CostModels a, CostModels b, int language) {
    Optional<long[]> x = a == null ? Optional.empty() : a.forLanguage(language);
    Optional<long[]> y = b == null ? Optional.empty() : b.forLanguage(language);
    return x.isPresent() == y.isPresent() && (x.isEmpty() || Arrays.equals(x.get(), y.get()));
  }

  private void onSkipped(long epoch, long slot, long droppedAtSubmit) {
    if (open != null) {
      if (open.b.epoch() < epoch) {
        close(open, droppedAtSubmit);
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

  private void onBlock(long slot, byte[] raw, List<ConwayBlockBody.BlockTransaction> given) {
    long t0 = System.nanoTime();
    try {
      Runnable hook = onBlockForTesting;
      if (hook != null) {
        hook.run();
      }
      EpochRecord r = open;
      if (r == null || r.shadow == null || epochOf.applyAsLong(slot) != r.b.epoch()) {
        blocksNoRecord.incrementAndGet();
        return;
      }
      List<ConwayBlockBody.BlockTransaction> txs = given;
      if (txs == null) {
        try {
          BlockView block = BlockView.decode(raw);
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
      }
      RatifyShadowEvidence.judge(txs, r.shadow, r.shadowMajor, r.control, r.controlMajor, r.tally);
      blocksJudged.incrementAndGet();
    } finally {
      workerBlockNanos.addAndGet(System.nanoTime() - t0);
    }
  }

  /**
   * The changed positions the in-node evidence can confirm exactly that this epoch did not: each
   * changed cost-model language without a reproduced Plutus hash using it, each changed deposit
   * without a declaration. Empty when there is nothing to cover (or no served array to compare).
   */
  static List<String> uncovered(
      List<Integer> flipChanges, boolean[] changedLanguages, RatifyShadowEvidence.Tally t) {
    List<String> out = new ArrayList<>();
    if (flipChanges == null) {
      return out;
    }
    for (int p : flipChanges) {
      switch (p) {
        case RatifyShadowPParams.KEY_DEPOSIT -> {
          if (t.keyDepositAgree == 0) {
            out.add("keyDeposit");
          }
        }
        case RatifyShadowPParams.GOV_ACTION_DEPOSIT -> {
          if (t.govActionDepositAgree == 0) {
            out.add("govActionDeposit");
          }
        }
        case RatifyShadowPParams.DREP_DEPOSIT -> {
          if (t.dRepDepositAgree == 0) {
            out.add("dRepDeposit");
          }
        }
        case RatifyShadowPParams.COST_MODELS -> {
          boolean any = false;
          for (int l = 0; l < changedLanguages.length; l++) {
            if (changedLanguages[l]) {
              any = true;
              if (t.languageConfirmed[l] == 0) {
                out.add("costModels:" + WitnessSet.PlutusScript.Language.values()[l]);
              }
            }
          }
          if (!any) {
            out.add("costModels"); // the bytes differ but no language model did: not confirmable
          }
        }
        default -> {}
      }
    }
    return out;
  }

  /** Close {@code r}: verdicts, counters, the epoch line and the CSV row. */
  private void close(EpochRecord r, long droppedAtEnd) {
    RatifyShadowEvidence.Tally t = r.tally;
    long drops = Math.max(0, droppedAtEnd - r.droppedAtOpen);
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
            : t.boundsUnresolved > 0
                ? Verdict.UNRESOLVED
                : t.boundsOk > 0 ? Verdict.AGREE : Verdict.UNOBSERVED;
    Verdict decode = r.decodeError != null ? Verdict.DISAGREE : Verdict.UNOBSERVED;
    Verdict[] parts = {costModels, deposits, bounds, decode};
    List<String> uncovered = uncovered(r.flipChanges, r.changedLanguages, t);
    if (!uncovered.isEmpty()) {
      uncoveredEpochs.incrementAndGet();
    }
    Verdict epoch =
        epochVerdict(
            costModels, deposits, bounds, decode, drops, t.undecodedBlocks, uncovered.isEmpty());
    for (int i = 0; i < parts.length; i++) {
      componentVerdicts[i * Verdict.values().length + parts[i].ordinal()].incrementAndGet();
    }
    epochsByVerdict[epoch.ordinal()].incrementAndGet();
    long[] counts = {
      t.siMatch,
      t.siMismatch,
      t.siUnresolved,
      t.depAgree,
      t.depDisagree,
      t.boundsOk,
      t.boundsViolation,
      t.boundsControl,
      t.boundsUnresolved
    };
    for (int i = 0; i < counts.length; i++) {
      evidence[i].addAndGet(counts[i]);
    }
    // Strictly consecutive: only an agreeing epoch right after the last closed one extends it.
    long previous = lastClosedEpoch.get();
    boolean consecutive = previous < 0 || r.b.epoch() == previous + 1;
    if (epoch == Verdict.AGREE) {
      cleanEpochs.set(consecutive ? cleanEpochs.get() + 1 : 1);
    } else {
      cleanEpochs.set(0);
    }
    if (epoch == Verdict.DISAGREE) {
      lastDisagreeEpoch.set(r.b.epoch());
    }
    lastClosedEpoch.set(r.b.epoch());
    lastVerdictForTesting = epoch;
    lastUncoveredForTesting = String.join("|", uncovered);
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
            + "/"
            + t.boundsUnresolved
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
            + " uncovered="
            + (uncovered.isEmpty() ? "none" : String.join("|", uncovered))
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
    writeCsv(r, epoch, parts, drops, uncovered);
  }

  /**
   * The epoch's verdict: any component DISAGREE disagrees; otherwise an unresolved cost model or
   * bound, a dropped or undecodable block leaves it UNRESOLVED; otherwise it AGREES only on exact
   * evidence (cost models or deposits) that covers every changed position the in-node evidence can
   * confirm ({@code covered}); anything else is UNOBSERVED.
   */
  static Verdict epochVerdict(
      Verdict costModels,
      Verdict deposits,
      Verdict bounds,
      Verdict decode,
      long drops,
      long undecodedBlocks,
      boolean covered) {
    if (costModels == Verdict.DISAGREE
        || deposits == Verdict.DISAGREE
        || bounds == Verdict.DISAGREE
        || decode == Verdict.DISAGREE) {
      return Verdict.DISAGREE;
    }
    if (costModels == Verdict.UNRESOLVED
        || bounds == Verdict.UNRESOLVED
        || drops > 0
        || undecodedBlocks > 0) {
      return Verdict.UNRESOLVED;
    }
    if ((costModels == Verdict.AGREE || deposits == Verdict.AGREE) && covered) {
      return Verdict.AGREE;
    }
    return Verdict.UNOBSERVED;
  }

  private static List<Integer> offlineOnly(List<Integer> changes) {
    List<Integer> out = new ArrayList<>();
    for (int p : changes) {
      if (!RatifyShadowPParams.EXACT.contains(p)) {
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

  /**
   * The constitution's guardrails for the boundary log and the CSV: the script hash in hex when the
   * chain knows one, {@code "none"} when the enacted constitution names none, {@code "unknown"}
   * when it is not known — a TRUST resume from a sidecar that predates the trailing constitution
   * field, or a boot that never learned it. Unknown is a display word, never a guess: the GOV
   * guardrails rule stays unjudged. The constitution anchor is not logged: it is not carried on
   * {@link RatifyMonitor.Guardrails}, and deriving it per boundary in the tap would break the
   * tap's copy-and-enqueue budget — anchor in the log only if cheap, and it is not.
   */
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
          + "bounds_control,bounds_unresolved,dropped,ratify_enact,pparams_blake2b256,flip_changes,"
          + "flip_changes_columns,flip_offline_only,flip_encoding_only,uncovered,enacted_ids,"
          + "expired_ids,treasury,committee_blake2b256,committee_members,committee_quorum,"
          + "constitution_guardrails,root_pparams,root_hard_fork,root_committee,root_constitution";

  static String csvHeader() {
    return CSV_FIXED + "," + String.join(",", RatifyShadowPParams.COLUMNS) + ",pparams_cbor";
  }

  private void writeCsv(
      EpochRecord r, Verdict epoch, Verdict[] parts, long drops, List<String> uncovered) {
    if (csv == null || csvFailed) {
      return;
    }
    try {
      RatifyMonitor.ShadowBoundary b = r.b;
      RatifyShadowEvidence.Tally t = r.tally;
      boolean served = b.served() != null;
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
            t.boundsUnresolved,
            drops
          }) {
        cells.add(Long.toString(v));
      }
      cells.add(Boolean.toString(enactFlag));
      cells.add(r.pparamsHash);
      cells.add(served ? RatifyShadowPParams.names(r.flipChanges) : "n/a");
      cells.add(served ? RatifyShadowPParams.columnsOf(r.flipChanges) : "n/a");
      cells.add(
          r.flipChanges == null ? "n/a" : RatifyShadowPParams.names(offlineOnly(r.flipChanges)));
      cells.add(served ? RatifyShadowPParams.names(r.encodingOnly) : "n/a");
      cells.add(uncovered.isEmpty() ? "none" : String.join("|", uncovered));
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
      RatifyShadowCsv.upsert(csv, csvHeader(), b.epoch(), String.join(",", cells));
    } catch (IOException | RuntimeException failure) {
      csvFailed = true;
      LOG.log(
          System.Logger.Level.WARNING, "RATIFY-ENACT-SHADOW: CSV " + csv + " disabled: " + failure);
    }
  }

  // ------------------------------------------------------------------ metrics

  String prometheus() {
    return RatifyShadowMetrics.render(this);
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
   * Judge {@code txs} as a block at {@code slot} of the open epoch, inline (tests). False when no
   * open epoch takes them.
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
      close(open, dropped.get());
      open = null;
    }
  }

  /** Hold the worker before its next event until the returned latch is counted down (tests). */
  CountDownLatch pauseForTesting() {
    CountDownLatch g = new CountDownLatch(1);
    gate = g;
    return g;
  }

  /** Run {@code hook} at the start of every block event (tests). */
  void onBlockForTesting(Runnable hook) {
    onBlockForTesting = hook;
  }

  RatifyMonitor.ShadowBoundary openBoundaryForTesting() {
    EpochRecord r = open;
    return r == null ? null : r.b;
  }

  List<Integer> openFlipChangesForTesting() {
    EpochRecord r = open;
    return r == null ? null : r.flipChanges;
  }

  List<Integer> openEncodingOnlyForTesting() {
    EpochRecord r = open;
    return r == null ? null : r.encodingOnly;
  }

  RatifyShadowEvidence.Tally openTallyForTesting() {
    EpochRecord r = open;
    return r == null ? null : r.tally;
  }

  Verdict lastVerdictForTesting() {
    return lastVerdictForTesting;
  }

  String lastUncoveredForTesting() {
    return lastUncoveredForTesting;
  }

  long cleanEpochsForTesting() {
    return cleanEpochs.get();
  }

  long droppedForTesting() {
    return dropped.get();
  }

  boolean disabledForTesting() {
    return disabled;
  }

  boolean workerAliveForTesting() throws InterruptedException {
    if (worker == null) {
      return false;
    }
    worker.join(2_000);
    return worker.isAlive();
  }

  /** Wait until the worker has handled every event submitted so far (at most {@code ms}). */
  boolean awaitIdleForTesting(long ms) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
    while (handled.get() < submitted.get() && !disabled) {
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
    CountDownLatch g = gate;
    if (g != null) {
      g.countDown();
    }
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
