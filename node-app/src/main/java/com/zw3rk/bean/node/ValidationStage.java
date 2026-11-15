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

import static com.zw3rk.bean.node.FullNodeMain.buildRatifyMonitor;

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.node.FullNodeMain.GovernanceWiring;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;

/**
 * Boot stage 7 of {@link FullNodeMain#run}: feed the live stake distribution to the header monitor,
 * wire and arm the live governance validation, and build the recurring-RATIFY monitor with its
 * Leios parameter sink.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}. The logger keeps {@code
 * FullNodeMain}'s name so the log lines are unchanged.
 */
final class ValidationStage {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private ValidationStage() {}

  /** The context this stage hands to the stages after it. */
  record ArmedValidation(RatifyMonitor ratifyMonitor) {}

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order, the
   * threads they start and the lines they log are unchanged.
   */
  static ArmedValidation arm(
      BootConfigStage.BootConfig bootConfig,
      StorageStage.BootStorage bootStorage,
      LedgerStage.LedgerContext ledgerContext,
      LocalServicesStage.LocalServices localServices)
      throws Exception {
    final BlockValidator blockValidator = bootStorage.blockValidator();
    final BlockValidator blockValidatorForEnact = ledgerContext.blockValidatorForEnact();
    final GovernanceEnactor govEnactor = ledgerContext.govEnactor();
    final GovernanceWiring govWiring = ledgerContext.govWiring();
    final GovernanceTracker governanceTracker = ledgerContext.governanceTracker();
    final HeaderMonitor headerMonitor = bootStorage.headerMonitor();
    final LedgerStateTracker ledgerStateTracker = ledgerContext.ledgerStateTracker();
    final com.zw3rk.bean.node.leios.LeiosParamsSchedule leiosParamsSchedule =
        bootConfig.leiosParamsSchedule();
    final Mempool mempool = bootStorage.mempool();
    final Mempool mempoolForEnact = ledgerContext.mempoolForEnact();
    final SnapshotNodeQueryState snapshotQueryState = localServices.snapshotQueryState();
    // G1b: feed the live per-epoch stake distribution to the header monitor so leadership (σ) is
    // checked past the snapshot epoch (removing the monitor's epoch-boundary pause). The tracker
    // is a follow-loop BlockSink, so its distribution advances in lock-step with the headers the
    // monitor validates.
    if (headerMonitor != null) {
      headerMonitor.setLiveDistribution(ledgerStateTracker);
    }

    if (governanceTracker != null && ledgerStateTracker != null) {
      GovernanceBoot.followDRepMajor(governanceTracker, ledgerStateTracker);
    }
    StatefulValidationWiring.wireGovernanceValidation(
        mempool,
        blockValidator,
        governanceTracker,
        snapshotQueryState,
        bootStorage.sigmaResume(),
        bootStorage.fromGenesisMempoolBase() != null);

    // WS56: a from-genesis boot armed its monitor (and the updates sink) in LedgerStage, before the
    // rebuild folded the local chain through it; that monitor carries the rebuilt freezes, so it is
    // the one the follow uses. A second one would start at genesis.
    RatifyMonitor ratifyMonitor =
        ledgerContext.ratifyMonitorArmed()
            ? ledgerContext.ratifyMonitor()
            : buildRatifyMonitor(
                govWiring.ratifySeed(),
                governanceTracker,
                ledgerStateTracker,
                snapshotQueryState,
                blockValidatorForEnact,
                mempoolForEnact);
    if (!ledgerContext.ratifyMonitorArmed() && ratifyMonitor != null) {
      java.util.function.BiConsumer<Long, java.util.List<byte[]>> enactedUpdatesSink =
          enactedUpdatesSink(
              leiosParamsSchedule,
              bootConfig.refScriptCapSchedule(),
              mempool,
              bootStorage.fromGenesisMempoolBase());
      // L-GOVPARAM: the enacted ParameterChange updates, per entering epoch, into the schedule.
      installEnactedUpdatesSink(enactedUpdatesSink, ratifyMonitor::setEnactedParameterUpdatesSink);
      ratifyMonitor.setRolledBackToEpochSink(
          rolledBackSink(leiosParamsSchedule, bootConfig.refScriptCapSchedule()));
    }
    {
      // PARAM-RESTORE (phase 2): the enacted history goes into ledger-checkpoint.params beside
      // each checkpoint, cut at the settled point's epoch (those boundaries cannot roll back).
      var checkpointer = localServices.ledgerCheckpointerRef().get();
      var epochs = govWiring.govEpochs();
      var caps = bootConfig.refScriptCapSchedule();
      if (checkpointer != null && epochs != null && (leiosParamsSchedule != null || caps != null)) {
        checkpointer.setParamHistorySidecar(
            paramHistorySource(leiosParamsSchedule, caps, epochs, ratifyMonitor));
      }
    }
    if (ratifyMonitor != null) {
      var checkpointer = localServices.ledgerCheckpointerRef().get();
      if (checkpointer != null) {
        checkpointer.setPulserSidecar(ratifyMonitor::exportPulserSidecar);
      }
      if (bootStorage.sigmaResume() && bootStorage.ledgerResume().isPresent()) {
        com.zw3rk.bean.network.protocols.Point settled =
            bootStorage.ledgerResume().get().checkpoint().settledPoint();
        byte[] payload =
            com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore.load(
                    bootConfig.dbDir(), settled)
                .orElse(null);
        if (payload == null || !ratifyMonitor.installPulserSidecar(settled, payload)) {
          LOG.log(
              System.Logger.Level.WARNING,
              "↻ #157 TRUST resume has no usable pulser sidecar at slot "
                  + settled.slotNo()
                  + " — the monitor will not ratify until a boundary-taken freeze exists");
          // C5-PP B2: and nothing hands the validator what the boundaries since the snapshot
          // enacted, so from the resume point its parameters may not be the chain's.
          if (blockValidatorForEnact != null && govWiring.govEpochs() != null) {
            GovernanceBoot.markResumeWithoutSidecar(
                blockValidatorForEnact,
                govWiring.govEpochs().epochOf(settled.slotNo()),
                settled.slotNo());
          }
        } else if (snapshotQueryState != null) {
          // WS49 item 1 / WS76 F2: a never-restarted node serves what the monitor enacted at every
          // boundary since the snapshot; the installed freeze already carries it
          // (RatifyMonitor.installedPParams). GovernanceBoot.resumeFromFreeze hands it to the
          // served pparams/validator/mempool and stops the bootstrap one-shot's stale E+1 from
          // overwriting it at the first replayed block.
          long freezeEpoch = govWiring.govEpochs().epochOf(settled.slotNo());
          ratifyMonitor
              .installedPParams(freezeEpoch)
              .ifPresent(
                  pp ->
                      GovernanceBoot.resumeFromFreeze(
                          com.zw3rk.bean.ledger.conway.Enact.ratifyEnactConfigured(),
                          govEnactor,
                          bootStorage.ledgerResume().get().settledPoint(),
                          freezeEpoch,
                          blockValidatorForEnact,
                          mempoolForEnact,
                          snapshotQueryState::protocolParametersCbor,
                          snapshotQueryState::enact,
                          pp));
        }
      }
    }
    if (ratifyMonitor == null && blockValidatorForEnact != null) {
      // C5-PP: no monitor, so no enacted parameter change reaches the validator.
      byte[] snapshotState = bootStorage.snapshotStateBytes();
      GovernanceBoot.markNoRatifyMonitor(
          blockValidatorForEnact,
          snapshotState == null
              ? null
              : com.zw3rk.bean.ledger.conway.SnapshotLoader.loadEpoch(snapshotState));
    }
    if (ratifyMonitor == null && bootStorage.fromGenesisMempoolBase() != null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "no RATIFY monitor on this boot — the from-genesis mempool's protocol parameters and the"
              + " governed reference-script caps stay at their genesis values; an enacted change is"
              + " NOT followed (DIJKSTRA-PP31-FROMGENESIS, BEAN-AR-20260818-23)");
    }
    if (ratifyMonitor == null && leiosParamsSchedule != null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 [leios] no RATIFY monitor on this boot — the governed Leios parameters stay at"
              + " their dijkstra-genesis values; an enacted change is NOT followed (L-GOVPARAM)");
    }
    reportParamSchedules(bootConfig, bootStorage, ledgerContext, ratifyMonitor);
    // R2 (G1 follow-up): the monitor's health as metrics; its status line is logged per boundary.
    RatifyMonitor.exportHealth(ratifyMonitor);
    // B4 (count only): with B1 holding every update the refold enacted, the mempool's admission
    // verdicts are also counted against B1's parameters. Shadow only. Independent of the
    // parameter-schedule report above, which returns early on a boot without either schedule: the
    // attach logs "not armed: <reason>" on every path where it does not arm.
    MempoolParamShadow.attach(
        ledgerContext.genesisParams(),
        bootStorage.mempool(),
        bootStorage.fromGenesisMempoolBase(),
        bootStorage.networkId(),
        bootConfig.shelleyGenesis().map(g -> g.epochLength()).orElse(0L));
    // Count, then flip (owner 2026-11-02): the full enactment -Dcardano.bean.ratify.enact would
    // apply, recorded each boundary and checked against the chain. Shadow only.
    var shadowEpochs = govWiring == null ? null : govWiring.govEpochs();
    RatifyEnactShadow.attach(
        ratifyMonitor,
        snapshotQueryState == null ? null : snapshotQueryState::protocolParametersCbor,
        shadowEpochs == null ? null : shadowEpochs::epochOf,
        bootConfig.dbDir());
    return new ArmedValidation(ratifyMonitor);
  }

  /**
   * PARAM-RESTORE (phase 2): the source of the checkpoint's parameter-history sidecar. Once the
   * RATIFY candidate has failed at any boundary the schedules lack that boundary's enactment, and a
   * history written now would be restored later as if complete (and reported authoritative). So
   * from then on no sidecar is written: {@code validate} refuses the resume and the node folds
   * afresh, which counts the failure again. Logged once.
   */
  static java.util.function.Function<
          com.zw3rk.bean.network.protocols.Point, java.util.Optional<byte[]>>
      paramHistorySource(
          com.zw3rk.bean.node.leios.LeiosParamsSchedule leios,
          RefScriptCapSchedule caps,
          com.zw3rk.bean.consensus.runtime.EpochSchedule epochs,
          RatifyMonitor monitor) {
    var said = new java.util.concurrent.atomic.AtomicBoolean();
    return point -> {
      long failures = monitor == null ? 0L : monitor.enactCandidateFailures();
      if (failures > 0) {
        if (said.compareAndSet(false, true)) {
          LOG.log(
              System.Logger.Level.WARNING,
              "PARAM-RESTORE: the RATIFY candidate failed at "
                  + failures
                  + " boundary(ies) in this run, so the governed-parameter history is incomplete;"
                  + " ledger-checkpoint.params is NOT written from now on and a TRUST resume of"
                  + " these checkpoints is refused (the node folds afresh)");
        }
        return java.util.Optional.empty();
      }
      return java.util.Optional.of(
          ParamRestore.encodePayload(leios, caps, epochs.epochOf(point.slotNo())));
    };
  }

  /**
   * PARAM-RESTORE (phase 2): the RATIFY monitor's rollback hook for the governed schedules: a
   * rollback to a point in {@code epoch} drops the entries above it. {@code null} when there is no
   * schedule.
   */
  static java.util.function.LongConsumer rolledBackSink(
      com.zw3rk.bean.node.leios.LeiosParamsSchedule leios, RefScriptCapSchedule caps) {
    if (leios == null && caps == null) {
      return null;
    }
    return epoch -> {
      if (leios != null) {
        leios.discardAfter(epoch);
      }
      if (caps != null) {
        caps.discardAfter(epoch);
      }
    };
  }

  /**
   * PARAM-RESTORE: say, once per boot, whether the governed-parameter schedules were rebuilt from
   * the chain; see {@link ParamScheduleAuthority}. Throws {@link ParamScheduleAuthority.Refused}
   * for a producer on a genesis-fallback Leios schedule when {@code
   * -Dcardano.bean.param.refuseGenesisFallback=true} (default false: count first, then refuse).
   */
  private static void reportParamSchedules(
      BootConfigStage.BootConfig bootConfig,
      StorageStage.BootStorage bootStorage,
      LedgerStage.LedgerContext ledgerContext,
      RatifyMonitor ratifyMonitor) {
    var leios = bootConfig.leiosParamsSchedule();
    var caps = bootConfig.refScriptCapSchedule();
    if (leios == null && caps == null) {
      // C4: a node with no governed schedule (non-Leios) still counts candidate failures.
      ParamScheduleAuthority.exportCandidateFailures(ratifyMonitor);
      return;
    }
    boolean snapshotBoot = bootStorage.snapshotStateBytes() != null;
    ParamScheduleAuthority.Decision decision =
        ParamScheduleAuthority.decide(
            snapshotBoot,
            ratifyMonitor != null,
            ledgerContext.refoldComplete(),
            ledgerContext.refoldedBlocks(),
            ratifyMonitor == null ? 0L : ratifyMonitor.enactCandidateFailures(),
            ledgerContext.paramSeed(),
            ledgerContext.refoldAttempted());
    long tipEpoch = -1L;
    try {
      var tip = bootStorage.chainDb().tip();
      var epochs = ledgerContext.govWiring().govEpochs();
      if (tip.isPresent() && epochs != null) {
        tipEpoch = epochs.epochOf(tip.get().slotNo());
      }
    } catch (RuntimeException unknown) {
      // the line says "unknown"; the table is the point
    }
    ParamScheduleAuthority.report(
        leios,
        caps,
        decision,
        bootConfig.producerMode(),
        tipEpoch,
        ledgerContext.refoldedBlocks(),
        ratifyMonitor,
        Boolean.getBoolean(ParamScheduleAuthority.REFUSE_PROPERTY));
    if (ledgerContext.genesisParams() != null) {
      ledgerContext.genesisParams().report(decision); // B1: the boot table line, shadow only
    }
  }

  /**
   * The RATIFY monitor's enacted-updates sink, or {@code null} when nothing consumes the updates:
   * the governed Leios parameters (L-GOVPARAM, keys 40–48) and, on a from-genesis boot whose
   * mempool was armed from {@code fromGenesisMempoolBase}, the governed reference-script caps
   * (DIJKSTRA-PP31-FROMGENESIS, keys 34/35). A snapshot boot takes the caps from its served array
   * and its own enact sinks, so it passes {@code null} for the base.
   */
  static java.util.function.BiConsumer<Long, java.util.List<byte[]>> enactedUpdatesSink(
      com.zw3rk.bean.node.leios.LeiosParamsSchedule leiosParamsSchedule,
      RefScriptCapSchedule refScriptCapSchedule,
      Mempool mempool,
      com.zw3rk.bean.ledger.conway.ProtocolParams fromGenesisMempoolBase) {
    return enactedUpdatesSink(
        leiosParamsSchedule, refScriptCapSchedule, mempool, fromGenesisMempoolBase, null);
  }

  /**
   * As above, with the from-genesis mempool following the network's parameters through {@code
   * follower} (OWNER 2026-11-02). The follower hands the mempool every enacted key, the two caps
   * included, so the caps schedule is fed without its own mempool sink (two writers would hand the
   * mempool two different parameter sets), and the follower runs after both schedules. {@code null}
   * keeps the frozen posture above.
   */
  static java.util.function.BiConsumer<Long, java.util.List<byte[]>> enactedUpdatesSink(
      com.zw3rk.bean.node.leios.LeiosParamsSchedule leiosParamsSchedule,
      RefScriptCapSchedule refScriptCapSchedule,
      Mempool mempool,
      com.zw3rk.bean.ledger.conway.ProtocolParams fromGenesisMempoolBase,
      FromGenesisParamFollower follower) {
    java.util.function.BiConsumer<Long, java.util.List<byte[]>> caps =
        refScriptCapSchedule == null
            ? null
            : follower != null
                ? refScriptCapSchedule::enact
                : mempool != null && fromGenesisMempoolBase != null
                    ? refScriptCapSchedule.mempoolSink(mempool, fromGenesisMempoolBase)
                    : null;
    // Enact reports a skipped key in its own array copy; it names only followers whose consumer is
    // installed. Building the sink installs nothing, so the registration travels with the sink and
    // runs from installEnactedUpdatesSink, once a RATIFY monitor takes it.
    final boolean registerCaps = caps != null;
    final boolean registerLeios = leiosParamsSchedule != null;
    final boolean registerFollower = follower != null;
    final Runnable registration =
        () -> {
          if (registerCaps) {
            Enact.registerFollower(34, "RefScriptCapSchedule");
            Enact.registerFollower(35, "RefScriptCapSchedule");
          }
          if (registerFollower) {
            for (int key : FOLLOWED_BY_FROM_GENESIS_MEMPOOL) {
              Enact.registerFollower(key, "FromGenesisParamFollower (mempool)");
            }
          }
          if (registerLeios) {
            for (int key = 40; key <= 48; key++) {
              Enact.registerFollower(key, "LeiosParamsSchedule");
            }
          }
        };
    java.util.function.BiConsumer<Long, java.util.List<byte[]>> schedules =
        schedulesSink(leiosParamsSchedule, caps);
    if (follower == null) {
      return RegisteringSink.of(schedules, registration);
    }
    return RegisteringSink.of(
        composeWithFollower(schedules, follower), registration);
  }

  /** A sink plus the follower registration to run when it is installed on a RATIFY monitor. */
  static final class RegisteringSink
      implements java.util.function.BiConsumer<Long, java.util.List<byte[]>> {
    private final java.util.function.BiConsumer<Long, java.util.List<byte[]>> delegate;
    private final Runnable registration;

    private RegisteringSink(
        java.util.function.BiConsumer<Long, java.util.List<byte[]>> delegate,
        Runnable registration) {
      this.delegate = delegate;
      this.registration = registration;
    }

    static java.util.function.BiConsumer<Long, java.util.List<byte[]>> of(
        java.util.function.BiConsumer<Long, java.util.List<byte[]>> delegate,
        Runnable registration) {
      return delegate == null ? null : new RegisteringSink(delegate, registration);
    }

    @Override
    public void accept(Long epoch, java.util.List<byte[]> updates) {
      delegate.accept(epoch, updates);
    }
  }

  /**
   * {@code wrapped} (a decoration of {@code original}, e.g. the shadow tap) carrying {@code
   * original}'s registration, so installing the decoration still registers the followers.
   */
  static java.util.function.BiConsumer<Long, java.util.List<byte[]>> keepingRegistration(
      java.util.function.BiConsumer<Long, java.util.List<byte[]>> wrapped,
      java.util.function.BiConsumer<Long, java.util.List<byte[]>> original) {
    if (wrapped == original || !(original instanceof RegisteringSink r)) {
      return wrapped;
    }
    return RegisteringSink.of(wrapped, r.registration);
  }

  /**
   * Register the followers {@code sink} feeds, then hand it to a RATIFY monitor (through {@code
   * install}). The one place registration happens: a sink that is never installed names no
   * follower. Registration comes first so a skip that fires as the sink goes live finds its
   * followers. A {@code null} sink installs nothing.
   */
  static void installEnactedUpdatesSink(
      java.util.function.BiConsumer<Long, java.util.List<byte[]>> sink,
      java.util.function.Consumer<java.util.function.BiConsumer<Long, java.util.List<byte[]>>>
          install) {
    if (sink == null) {
      return;
    }
    // Register the follower keys BEFORE the sink goes live: a skip that fires between the two
    // steps must not log "nothing registered".
    if (sink instanceof RegisteringSink r) {
      r.registration.run();
    }
    install.accept(sink);
  }

  private static java.util.function.BiConsumer<Long, java.util.List<byte[]>> composeWithFollower(
      java.util.function.BiConsumer<Long, java.util.List<byte[]>> schedules,
      FromGenesisParamFollower follower) {
    return (epoch, updates) -> {
      RuntimeException failure = null;
      try {
        if (schedules != null) {
          schedules.accept(epoch, updates);
        }
      } catch (RuntimeException e) {
        failure = e;
      }
      try {
        follower.onEnacted(epoch, updates);
      } catch (RuntimeException e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
      if (failure != null) {
        throw failure;
      }
    };
  }

  /** The update keys the mempool's {@code ProtocolParams} decodes (B1's mempool comparison). */
  private static final int[] FOLLOWED_BY_FROM_GENESIS_MEMPOOL = {
    0, 1, 2, 3, 4, 5, 6, 7, 16, 17, 18, 19, 20, 21, 22, 23, 24, 30, 31, 33, 34, 35, 36, 37
  };

  private static java.util.function.BiConsumer<Long, java.util.List<byte[]>> schedulesSink(
      com.zw3rk.bean.node.leios.LeiosParamsSchedule leiosParamsSchedule,
      java.util.function.BiConsumer<Long, java.util.List<byte[]>> caps) {
    if (leiosParamsSchedule == null) {
      return caps;
    }
    if (caps == null) {
      return leiosParamsSchedule::enact;
    }
    return (epoch, updates) -> {
      RuntimeException failure = null;
      try {
        leiosParamsSchedule.enact(epoch, updates);
      } catch (RuntimeException e) {
        failure = e;
      }
      try {
        caps.accept(epoch, updates);
      } catch (RuntimeException e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
      if (failure != null) {
        throw failure;
      }
    };
  }
}
