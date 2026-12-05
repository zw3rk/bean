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

import static com.zw3rk.bean.node.FullNodeMain.runBoundedShutdownSteps;
import static com.zw3rk.bean.node.FullNodeMain.runIsolatedShutdownSteps;

import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.FullNodeMain.ShutdownStep;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.node.perf.LiveMetrics;
import com.zw3rk.bean.node.perf.MetricsServer;
import com.zw3rk.bean.node.perf.PeersJson;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;

/**
 * Boot stage 4 of {@link FullNodeMain#run}, the first inside the listeners' try-with-resources:
 * start the N2C server and the inbound N2N relay, the live metrics surface, register the ordered
 * node-shutdown hook, and log the follow banner.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}. The logger keeps {@code
 * FullNodeMain}'s name so the log lines are unchanged.
 */
final class ServeStage {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private ServeStage() {}

  /**
   * Emits {@code Shutdown.Requesting} with the real trigger as the reason (the JVM shutdown
   * sequence — SIGTERM or an in-process {@code System.exit}). Called first in the shutdown hook,
   * while the trace sink is still open; a no-op when the locli trace is off. Package-visible so
   * the healthcheck predicate match (namespace plus {@code kind}) is pinned by test.
   */
  static void emitShutdownRequesting(String reason) {
    LocliTraceHookup.emit(
        () -> com.zw3rk.bean.observability.trace.TraceEvents.shutdownRequesting(reason));
  }

  /** The context this stage hands to the stages after it. */
  record Serving(java.util.concurrent.atomic.AtomicReference<Runnable> mithrilSignerStop) {}

  /**
   * The store-closing shutdown steps, in order. The demo-mirror observer drains BEFORE the EB tx
   * sidecar closes: the forge's own EB closure persist may still be queued, and a put against a
   * closed sidecar would be dropped, though the settled fold and the next boot rely on it.
   */
  static List<ShutdownStep> storeCloseSteps(
      Runnable drainDemoObserver,
      Runnable closeRawUtxo,
      Runnable closeEbTxSidecar,
      Runnable closeChainDb) {
    return List.of(
        new ShutdownStep("close raw UTxO store", closeRawUtxo),
        new ShutdownStep("drain demo-mirror observer", drainDemoObserver),
        new ShutdownStep("close EB tx sidecar", closeEbTxSidecar),
        new ShutdownStep("close chain db", closeChainDb));
  }

  /**
   * M3: the shutdown hook's non-blocking pre-steps, in the order the hook runs them.
   * Package-visible so the mempool-shutdown regression test drives the production order instead
   * of a mirror. The mempool step runs first: parked back-pressure submitters (N2N
   * TxSubmission2 and N2C submit threads) wake at once with a SHUT_DOWN reject instead of
   * waiting for a drain that never comes.
   *
   * @param mempool the node's mempool, or null on paths without one; a null mempool is a no-op
   */
  static List<ShutdownStep> shutdownPreSteps(
      java.util.concurrent.atomic.AtomicReference<Runnable> mithrilSignerStop,
      MetricsServer metricsServer,
      LiveMetrics liveMetrics,
      Mempool mempool) {
    return List.of(
        new ShutdownStep(
            "shut down mempool admission waits",
            () -> {
              if (mempool != null) {
                mempool.shutdown();
              }
            }),
        new ShutdownStep(
            "stop mithril signer",
            () -> {
              Runnable stop = mithrilSignerStop == null ? null : mithrilSignerStop.get();
              if (stop != null) {
                stop.run();
              }
            }),
        new ShutdownStep(
            "close metrics server",
            () -> {
              if (metricsServer != null) {
                metricsServer.close();
              }
            }),
        new ShutdownStep(
            "close live metrics",
            () -> {
              if (liveMetrics != null) {
                liveMetrics.close();
              }
            }));
  }

  /**
   * H1 + round-2 A: the shutdown hook's checkpoint-alignment trio (seal η, persist the UTxO
   * overlay, fold the settled ledger checkpoint), in the order the hook runs them. Package-visible
   * so the seal-timeout regression test drives the production order instead of a mirror.
   *
   * <p>{@code sealOutcome} receives the seal step's frozen outcome (attempted + sealed block,
   * or null while the seal worker is still parked). Steps 2–3 read that single ref instead of
   * re-reading the live seal state twice — a seal completing between step 2's check and step 3's
   * would otherwise fold σ at the sealed block while the overlay skipped, the exact
   * three-files-at-three-points shape the skip exists to prevent
   * ({@link ShutdownCheckpointAlignment#skipUnsealedShutdown},
   * {@link ShutdownCheckpointAlignment.SealOutcome}).
   */
  static List<ShutdownStep> shutdownAlignmentSteps(
      AtomicReference<LongFunction<Optional<StoredBlock>>> nonceSeal,
      AtomicReference<MultiForkUtxoSink> multiForkSinkRef,
      LiveUtxo snapshotUtxo,
      AtomicReference<SettledLedgerCheckpointer> ledgerCheckpointerRef,
      ChainDb chainDb,
      AtomicReference<ShutdownCheckpointAlignment.SealOutcome> sealOutcome) {
    return List.of(
        new ShutdownStep(
            "seal settled nonce checkpoint",
            () -> {
              // H1: η is written here for the last time; the next two steps
              // write the overlay and the ledger checkpoint at this block.
              LongFunction<Optional<StoredBlock>> seal =
                  nonceSeal == null ? null : nonceSeal.get();
              Optional<LedgerPoint> applied =
                  ShutdownCheckpointAlignment.overlayApplied(
                      multiForkSinkRef == null ? null : multiForkSinkRef.get(), snapshotUtxo);
              boolean attempted = seal != null && applied.isPresent();
              Optional<StoredBlock> sealed =
                  ShutdownCheckpointAlignment.sealNonceCheckpoint(seal, applied);
              // First publication wins; a late duplicate from an abandoned worker is dropped
              // (it can only repeat the skip — the interrupt guard already stopped its η write).
              sealOutcome.compareAndSet(
                  null, new ShutdownCheckpointAlignment.SealOutcome(attempted, sealed));
            }),
        new ShutdownStep(
            "final UTxO-overlay checkpoint",
            () -> {
              // Round-2 A: no sealed block after an attempted seal — the bundle on disk is the
              // aligned 60 s one; re-writing here would advance the overlay alone. The decision
              // is the seal step's frozen outcome (or the timeout case while it is still
              // parked), read once here and once in step 3 — never re-read live twice.
              ShutdownCheckpointAlignment.SealOutcome read = sealOutcome.get();
              ShutdownCheckpointAlignment.SealOutcome outcome =
                  read != null ? read : ShutdownCheckpointAlignment.SealOutcome.unsealed();
              if (ShutdownCheckpointAlignment.skipUnsealedShutdown(
                  outcome.attempted(), outcome.sealed())) {
                LOG.log(
                    System.Logger.Level.INFO,
                    "skipping final UTxO-overlay checkpoint: the seal produced no block, the"
                        + " on-disk bundle stays the last aligned one");
                return;
              }
              // Option C: bound the shutdown checkpoint to the chain store's
              // DURABLE (immutable) tip too — even a clean close leaves the
              // ChainDb's < k volatile fragment unflushed (ChainDb.settleLoop
              // close-drain settles only beyond k), so a live-tip checkpoint
              // here would also realign on the next start. Read the durable tip
              // before chainDb.close() below.
              long durableSlot =
                  ShutdownCheckpointAlignment.overlayBound(
                      chainDb.immutable().tipSlot().orElse(Long.MIN_VALUE), outcome.sealed());
              MultiForkUtxoSink finalSink =
                  multiForkSinkRef == null ? null : multiForkSinkRef.get();
              if (finalSink != null) {
                // ADR-0023 A1: fold + checkpoint via the multi-fork sink,
                // bounded to the tip.
                finalSink.persistUpTo(durableSlot);
              } else if (snapshotUtxo != null) {
                // checkpoint ≤ durable tip → RESUME
                snapshotUtxo.persistUpTo(durableSlot);
              }
            }),
        new ShutdownStep(
            "final settled ledger checkpoint",
            () -> {
              // Round-2 A: as above — the same frozen outcome, so step 3 cannot disagree
              // with step 2 about whether the seal produced a block.
              ShutdownCheckpointAlignment.SealOutcome outcome =
                  sealOutcome.get() != null
                      ? sealOutcome.get()
                      : ShutdownCheckpointAlignment.SealOutcome.unsealed();
              if (ShutdownCheckpointAlignment.skipUnsealedShutdown(
                  outcome.attempted(), outcome.sealed())) {
                LOG.log(
                    System.Logger.Level.INFO,
                    "skipping final settled ledger checkpoint: the seal produced no block, the"
                        + " on-disk bundle stays the last aligned one");
                return;
              }
              // #157 WP-D: final settled σ+gov checkpoint at the same durable
              // tip (best-effort; self-gated on the #78 η checkpoint, so
              // never a torn set). A SIGKILL/OOM that skips this hook just
              // leaves a stale/absent bundle ⇒ the next boot fresh-folds.
              // X13: waits (bounded) for a periodic pass that is still folding,
              // never folds alongside it.
              // H1: at the sealed block when there is one.
              ShutdownCheckpointAlignment.finalLedgerCheckpoint(
                  ledgerCheckpointerRef == null ? null : ledgerCheckpointerRef.get(),
                  chainDb,
                  outcome.sealed());
            }));
  }

  /**
   * Round-2 C discriminator, logged once at SIGINT before any step runs. Every read is lock-free
   * (an atomic fragment snapshot, volatile fields), so this never blocks behind the fold that may
   * hold the chain monitor: on a slow stop it shows whether the settler has a backlog (volatile
   * depth past k), how far the live tip is past the durable tip, and who last held the monitor.
   */
  private static void logShutdownBacklog(ChainDb chainDb) {
    try {
      int depth = chainDb.volatileDepth();
      long beyondK = Math.max(0, depth - chainDb.maxRollbackDepth());
      String liveTip =
          chainDb.tip().map(t -> "block " + t.blockNo() + " slot " + t.slotNo()).orElse("<none>");
      java.util.OptionalLong durableTip = chainDb.immutable().tipSlot();
      LOG.log(
          System.Logger.Level.INFO,
          "node-shutdown: SIGINT entered — volatile depth "
              + depth
              + " (beyond-k settler backlog "
              + beyondK
              + "), live tip "
              + liveTip
              + ", durable tip "
              + (durableTip.isPresent() ? "slot " + durableTip.getAsLong() : "<none>")
              + ", chain monitor holder: "
              + chainDb.monitorHolderDescription());
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "node-shutdown: backlog probe failed: " + e);
    }
  }

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order, the
   * threads they start and the lines they log are unchanged.
   */
  static Serving start(
      BootConfigStage.BootConfig bootConfig,
      StorageStage.BootStorage bootStorage,
      LocalServicesStage.LocalServices localServices,
      NodeToClientServer localClient,
      RelayServer relay)
      throws Exception {
    final NodeConfig cfg = bootConfig.cfg();
    final ChainDb chainDb = bootStorage.chainDb();
    final ConsumerRegistry consumers = bootStorage.consumers();
    final EbTxStore ebTxStore = bootStorage.ebTxStore();
    final java.util.concurrent.atomic.AtomicReference<Runnable> demoObserverDrain =
        localServices.demoObserverDrain();
    final TxIngestActivity ingest = localServices.ingest();
    final java.util.concurrent.atomic.AtomicReference<SettledLedgerCheckpointer>
        ledgerCheckpointerRef = localServices.ledgerCheckpointerRef();
    // WS57 L2d: empty until FollowStage (stage 12) builds the multi-peer gate; the /metrics
    // supplier below reads it lazily per scrape, exactly like the mempool/peers suppliers.
    final java.util.concurrent.atomic.AtomicReference<MultiPeerBranchLedgerGate> ledgerGateRef =
        localServices.ledgerGateRef();
    // WS64 item 4: empty until FollowStage (stage 12, single-peer --target path) builds the
    // follow's RejectedBlockForensics; the /metrics supplier below reads it lazily per scrape,
    // exactly like the gate above.
    final java.util.concurrent.atomic.AtomicReference<RejectedBlockForensics> forensicsRef =
        localServices.forensicsRef();
    final Mempool mempool = bootStorage.mempool();
    final int metricsPort = bootConfig.metricsPort();
    final java.util.concurrent.atomic.AtomicReference<MultiForkUtxoSink> multiForkSinkRef =
        localServices.multiForkSinkRef();
    final String network = bootConfig.network();
    final java.util.concurrent.atomic.AtomicReference<CandidateRegistry> peerCandidates =
        bootStorage.peerCandidates();
    final RawUtxoStore rawUtxo = bootStorage.rawUtxo();
    final AtomicBoolean running = localServices.running();
    final com.zw3rk.bean.network.protocols.keepalive.RttTracker sharedRtt =
        bootStorage.sharedRtt();
    final Point snapshotPoint = bootStorage.snapshotPoint();
    final LiveUtxo snapshotUtxo = bootStorage.snapshotUtxo();
    final Path socket = bootConfig.socket();
    final NetworkTarget target = bootConfig.target();
    localClient.start();
    if (relay != null) {
      // Wired BEFORE start(): accepting connections before the registry is set would race one
      // connection onto the default (harmless here, since both resolve to shared(), but the
      // ordering is the one that matters once a caller ever wires a non-default registry).
      relay.ingestActivity(ingest);
      relay.start();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "📡 N2N relay listening on port %d — inbound peers sync our chain (forged blocks"
                  + " diffuse to whoever dials us)",
              relay.port()));
    }
    // Live performance metrics surface (opt-in via --metrics-port; lode/plan/live-performance-
    // framework.md §4 C8). LiveMetrics opens its own RecordingStream over the bean.block events
    // and
    // aggregates the propagation/adoption CDFs; MetricsServer exposes them on /metrics; a
    // periodic
    // thread logs the one-line summary. All null (and zero overhead) when the port is 0. Declared
    // final here so the shutdown hook can close them.
    final LiveMetrics liveMetrics = metricsPort > 0 ? new LiveMetrics(2048) : null;
    // A-MED-19: bind LOOPBACK unless --metrics-bind/BEAN_METRICS_BIND names an interface. The
    // endpoint is unauthenticated producer telemetry; it used to bind the wildcard address while
    // this line advertised `localhost`, inviting the operator to skip the firewall rule.
    final MetricsServer metricsServer =
        liveMetrics != null
            ? new MetricsServer(
                metricsPort,
                cfg.metricsBind(),
                liveMetrics::snapshot,
                ingest,
                () -> MetricsServer.MempoolGauges.of(mempool),
                () -> PeersJson.render(consumers, sharedRtt, ingest, peerCandidates.get()),
                // O-PEERS: /peers does NOT inherit --metrics-bind. Off-box it is withheld
                // unless the operator opted in separately with --peers-expose.
                cfg.peersExpose(),
                // WS57 L2d: null (single-peer / OFF / not yet built) reads as GateGauges.EMPTY.
                () -> MetricsServer.GateGauges.of(ledgerGateRef.get()),
                // WS64 item 4: null (multi-peer / not yet built) reads as RejectionGauges.EMPTY.
                () -> {
                  RejectedBlockForensics f = forensicsRef.get();
                  return MetricsServer.RejectionGauges.of(
                      f == null ? null : f.rejectionCountsByCause());
                })
            : null;
    if (metricsServer != null) {
      // #202: the monitor-mode header VRF-key binding mismatches (0 in enforce/off).
      metricsServer.vrfBindingMonitorMismatches(bootConfig.vrfKeyBinding()::monitorMismatches);
      metricsServer.leiosCertCrossEpoch(
          () -> {
            HeaderMonitor monitor = bootStorage.headerMonitor();
            long fromMonitor = monitor == null ? 0L : monitor.leiosCertCrossEpochCount();
            return fromMonitor + PeerHeaderValidator.leiosCertCrossEpochObservations();
          });
      // The follower's validator. A forkFor copy keeps its own counters and is not added here.
      metricsServer.leiosSubtxExUnits(
          () -> {
            BlockValidator validator = bootStorage.blockValidator();
            return validator == null
                ? 0L
                : validator.monitoredDivergenceCount(MonitoredRule.LEIOS_SUBTX_EXUNITS);
          });
      metricsServer.leiosInvalidArm(
          () -> {
            BlockValidator validator = bootStorage.blockValidator();
            return validator == null
                ? 0L
                : validator.monitoredDivergenceCount(MonitoredRule.LEIOS_INVALID_ARM);
          });
    }
    if (liveMetrics != null) {
      liveMetrics.start();
      metricsServer.start();
      NodeBootstrap.startSummaryLoop(liveMetrics, running::get);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "📈 live metrics on http://%s/metrics (one-line summary every 10s)",
              metricsServer.endpoint()));
      if (metricsServer.exposedOffBox()) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠ metrics endpoint %s is UNAUTHENTICATED and reachable off-box (--metrics-bind)"
                    + " — firewall it to the scraper%s",
                metricsServer.endpoint(),
                metricsServer.peersServed()
                    // O-PEERS: say which of the two is published, never assume the operator
                    // knows /peers rode along with the metrics bind.
                    ? ", and --peers-expose PUBLISHES this producer's peer topology there"
                    : " (/peers is withheld; --peers-expose publishes it)"));
      }
    }
    Path servedSocket = socket;
    // The Mithril signer stops FIRST, from inside this hook, instead of registering a second
    // unordered hook of its own — unordered hooks run CONCURRENTLY, so the signer could read a
    // closing ImmutableDb (A-MED-22, related Low). Set by the signer start-up below; a node
    // without the signer leaves it null and the step is a no-op.
    final java.util.concurrent.atomic.AtomicReference<Runnable> mithrilSignerStop =
        new java.util.concurrent.atomic.AtomicReference<>();
    // H1 + round-2 A: the seal step's frozen outcome (ShutdownCheckpointAlignment.SealOutcome).
    // Steps 2-3 read this single ref — never the live seal state twice — so they cannot disagree
    // about whether the seal produced a block.
    final AtomicReference<ShutdownCheckpointAlignment.SealOutcome> sealOutcome =
        new AtomicReference<>();
    final AtomicReference<LongFunction<Optional<StoredBlock>>> nonceSeal =
        localServices.nonceCheckpointSeal();
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  running.set(false);
                  // The workbench healthcheck's last_shutdown_requesting reads
                  // Shutdown.Requesting/RequestingShutdown off stdout: emit first, while the
                  // trace sink is still open.
                  emitShutdownRequesting("JVM shutdown hook");
                  // Round-2 C discriminator, before any step runs (all reads lock-free).
                  logShutdownBacklog(chainDb);
                  // A-MED-22: every step is ISOLATED. These are all failure-capable (persistUpTo
                  // throws transiently — the periodic checkpoint loop above guards and retries it
                  // for exactly that reason), and an unguarded throw killed the hook thread, so
                  // chainDb.close()/ebTxStore.close()/rawUtxo.close() never ran: an unclean
                  // ImmutableDb close, an unflushed last-k sidecar and #193 EB sidecar, and a
                  // staler resume on the next boot. A failure now logs; the rest still run.
                  // SIGINT-after-fold: the checkpoint steps below are also TIME-BOUNDED. After a
                  // full ledger fold a periodic pass may still hold the sink/nonce monitor in a
                  // long fold, and an unbounded wait on it held SIGINT for minutes. A timed-out
                  // re-write is interrupted and abandoned (every checkpoint file is an atomic
                  // tmp+rename, so the bundle stays the last complete one); the store closes after
                  // it stay unbounded — those are durability and must complete.
                  // Round-2 C worst case against the 180 s grace: all seven bounded steps can
                  // each take the full 30 s bound — 7 × 30 s = 210 s in the pathological case
                  // where every step times out, before the unbounded store closes even start.
                  // In practice the mempool shutdown pre-step returns at once (it only takes
                  // spaceLock and wakes parked submitters), so the bound is rarely approached.
                  // In practice the three checkpoint re-writes (seal, overlay, ledger) are the
                  // ones that can take the full bound (90 s), while the signer/metrics pre-steps
                  // are non-blocking stop/close calls that return at once — so a SIGINT that
                  // hangs past 90 s with no "shutdown step timed out" WARN is in the close phase
                  // (its entry/exit lines name the stuck close), provided the pre-steps returned
                  // at once as usual.
                  List<ShutdownStep> checkpointSteps = new ArrayList<>();
                  checkpointSteps.addAll(
                      shutdownPreSteps(mithrilSignerStop, metricsServer, liveMetrics, mempool));
                  checkpointSteps.addAll(
                      shutdownAlignmentSteps(
                          nonceSeal,
                          multiForkSinkRef,
                          snapshotUtxo,
                          ledgerCheckpointerRef,
                          chainDb,
                          sealOutcome));
                  runBoundedShutdownSteps(checkpointSteps, FullNodeMain.SHUTDOWN_STEP_TIMEOUT);
                  // The store-closing steps run next, in storeCloseSteps' order.
                  runIsolatedShutdownSteps(
                      storeCloseSteps(
                          () -> {
                            Runnable drain = demoObserverDrain.get();
                            if (drain != null) {
                              drain.run();
                            }
                          },
                          () -> {
                            if (rawUtxo != null) {
                              rawUtxo.close(); // release the mmap'd off-heap UTxO segments
                            }
                          },
                          () -> {
                            if (ebTxStore != null) {
                              ebTxStore.close(); // #193: flush + close the EB tx-body sidecar
                            }
                          },
                          chainDb::close));
                },
                "node-shutdown"));
    // Peerless (magic-only, no upstream): no host:port to name — log the magic instead of a
    // null:-1 dial endpoint.
    String upstream =
        target.isPeerless()
            ? "peerless (magic " + target.magic() + ")"
            : target.host() + ":" + target.port();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🫘 cardano-bean full node: following %s (%s)%s, diffusing the mempool over N2N, "
                + "serving N2C on %s — point `cardano-cli ... --socket-path %s` here",
            network,
            upstream,
            snapshotPoint != null
                ? " from snapshot slot " + snapshotPoint.slotNo()
                : " from genesis",
            servedSocket.toAbsolutePath(),
            servedSocket));
    return new Serving(mithrilSignerStop);
  }
}
