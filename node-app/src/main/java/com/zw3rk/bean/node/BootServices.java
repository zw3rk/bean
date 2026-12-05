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

import static com.zw3rk.bean.node.FullNodeMain.networkSystemStart;

import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.UtxoDiagnostics;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.StrictWireValidation;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.PoolKeys;
import com.zw3rk.bean.node.forge.ProducerService;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosCertObservation;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import com.zw3rk.bean.node.mithril.MithrilSignerLoop;
import com.zw3rk.bean.node.mithril.MithrilSignerService;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.RelayHealthCheck;
import com.zw3rk.bean.observability.tip.TipEventSinkContextV1;
import com.zw3rk.bean.observability.tip.TipEventSinkProviderV1;
import com.zw3rk.bean.observability.tip.TipEventSinkV1;
import com.zw3rk.bean.storage.ChainDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Background services that {@link FullNodeMain} starts during boot: the memory report and overlay
 * checkpoint loops, the Mithril signer, the stake consistency check, tip event sinks, the
 * leadership schedule emitter, the relay self check, forge-run provenance, peer discovery, and the
 * enforcement posture banner.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain} (a pure move; no behaviour change). The
 * logger keeps {@code FullNodeMain}'s name so the log lines are unchanged.
 */
final class BootServices {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private BootServices() {}

  /**
   * Boot stage: the #75 startup health check for the no-gap invariant (overlay point never past the
   * durable chain-store tip). Extracted verbatim from {@link FullNodeMain#run}.
   */
  static void logUtxoOverlayHealth(LiveUtxo snapshotUtxo, ChainDb chainDb) {
    // #75 — startup health check for the no-gap invariant: the UTxO overlay point must never exceed
    // the durable chain-store tip. After the alignment above this should hold; if it does NOT (the
    // chain store lost the volatile blocks the overlay had persisted past), LOUDLY warn the
    // operator
    // — query utxo may be gapped until the follower realigns + re-applies the window (which
    // NodeFollower now does, #74). Cheap: two slot reads, no scan.
    if (snapshotUtxo != null) {
      UtxoDiagnostics health =
          UtxoDiagnostics.check(
              snapshotUtxo.currentPoint() != null
                  ? java.util.OptionalLong.of(snapshotUtxo.currentPoint().slot())
                  : java.util.OptionalLong.empty(),
              chainDb
                  .tip()
                  .map(b -> java.util.OptionalLong.of(b.slotNo()))
                  .orElse(java.util.OptionalLong.empty()));
      if (health.verdict() != UtxoDiagnostics.Verdict.OK) {
        LOG.log(System.Logger.Level.WARNING, health.message());
      } else {
        LOG.log(System.Logger.Level.INFO, health.message());
      }
    }
  }

  /**
   * Boot stage: the GetSystemStart millis the N2C dispatcher replies with — the genesis instant for
   * exactly the magics SlotTime's table does not name. Extracted verbatim from {@link
   * FullNodeMain#run}.
   */
  static Long n2cSystemStartMillis(NetworkTarget target, Optional<ShelleyGenesis> shelleyGenesis) {
    // N2C GetSystemStart: SlotTime's magic table names only preprod/mainnet/preview and falls back
    // to preview for anything else, so magic-164 (leios "musashi") used to report preview's
    // 2022-10-25 while the node's own slot clock ran on the genesis instant. Hand the genesis
    // systemStart to the dispatcher for exactly the magics that table does NOT name.
    //
    // Do NOT reuse networkSystemStart(magic, genesis) here: for the named networks it returns a
    // VIRTUAL anchor back-dated by the Byron prefix for the 1s linear slot clock (mainnet
    // 2020-06-07, not the true 2017-09-23 genesis). Correct for slot arithmetic, wrong for this
    // reply, which must carry the real genesis instant a cardano-cli builds syncProgress from.
    Long n2cSystemStartMs =
        switch ((int) target.magic()) {
          case 1, 2, 764_824_073 -> null;
          default -> shelleyGenesis.map(g -> g.systemStartInstant().toEpochMilli()).orElse(null);
        };
    return n2cSystemStartMs;
  }

  /**
   * WS91: the N2C dispatcher's {@code EpochSchedule} override for exactly the magics {@link
   * EpochSchedule#forMagic} does not name — the same gap {@link #n2cSystemStartMillis} already
   * closed for {@code GetSystemStart}, applied to {@code GetEpochNo} / {@code GetGenesisConfig}'s
   * {@code sgEpochLength} / {@code GetEraHistory}'s era {@code epochSize}. {@code forMagic} →
   * {@code networkName} names only preprod(1)/mainnet(764824073)/preview(2) and silently falls back
   * to <b>preview</b>'s {@code epochLength 86400} for every other magic, so a from-genesis devnet
   * (magic-164 "leios"/musashi, which respins roughly every two weeks with a new {@code
   * epochLength}) was served a schedule that disagreed with the node's own σ/follow schedule the
   * moment it diverged from 86400 — the WS90 {@code GovernanceBoot} bug class, here on the N2C
   * reply path. {@code null} for the named public networks (table authoritative) and for a caller
   * with no genesis to offer (the historical fallback).
   */
  static EpochSchedule n2cEpochSchedule(
      NetworkTarget target, Optional<ShelleyGenesis> shelleyGenesis) {
    return switch ((int) target.magic()) {
      case 1, 2, 764_824_073 -> null;
      default -> shelleyGenesis.map(g -> EpochSchedule.fromGenesis(g.epochLength())).orElse(null);
    };
  }

  /**
   * The N2C era-history {@code safeFromTip} for a magic the named tables do not cover: {@code
   * ceiling(3k/f)} from the loaded genesis. {@code null} for the named public networks, where
   * {@link com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher} keeps its historical preview
   * constant.
   */
  static Long n2cSafeFromTip(NetworkTarget target, Optional<ShelleyGenesis> shelleyGenesis) {
    return switch ((int) target.magic()) {
      case 1, 2, 764_824_073 -> null;
      default ->
          shelleyGenesis.map(g -> FullNodeMain.eraParamsFromGenesis(g).safeFromTip()).orElse(null);
    };
  }

  /**
   * The N2C Shelley slot length in milliseconds for a magic the named tables do not cover, from the
   * genesis {@code slotLength}. {@code null} keeps the dispatcher's {@code 1_000} ms constant.
   */
  static Long n2cShelleySlotLengthMs(
      NetworkTarget target, Optional<ShelleyGenesis> shelleyGenesis) {
    return switch ((int) target.magic()) {
      case 1, 2, 764_824_073 -> null;
      default -> shelleyGenesis.map(ShelleyGenesis::slotLengthMillis).orElse(null);
    };
  }

  /**
   * Boot stage: the always-on 30s memory self-report, which also re-prints the σ-fold census alarm
   * once a tracker is published. Extracted verbatim from {@link FullNodeMain#run}.
   */
  static void startMemoryReportLoop(
      AtomicBoolean running,
      java.util.concurrent.atomic.AtomicReference<LedgerStateTracker> sigmaFoldReport,
      java.util.concurrent.atomic.AtomicReference<LeiosCertObservation> certObservationReport,
      java.util.concurrent.atomic.AtomicReference<Runnable> certCommitteeWarmer,
      java.util.concurrent.atomic.AtomicReference<java.util.function.Supplier<String>>
          committeeStatus) {
    // Periodic memory self-report for the off-heap-UTxO footprint soak (ADR-0013): a process can
    // always read its own RSS/heap, even where `ps -o rss`/`jcmd` are blocked. The soak greps these
    // `📊 mem:` lines (scripts/mem-csv.sh) — heap_used is the figure the off-heap design keeps flat
    // while the mmap'd UTxO (in rss) grows.
    Thread.ofVirtual()
        .name("mem-report")
        // WS78: node-wide: an unhandled failure halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              while (running.get()) {
                LOG.log(System.Logger.Level.INFO, "📊 mem: " + ProcessMemory.snapshot());
                LedgerStateTracker sigmaTracker = sigmaFoldReport.get();
                if (sigmaTracker != null) {
                  String alarm = sigmaTracker.sigmaFoldCensus().alarmLine();
                  if (alarm != null) {
                    LOG.log(System.Logger.Level.INFO, alarm);
                  }
                }
                Runnable warm = certCommitteeWarmer.get();
                if (warm != null) {
                  try {
                    warm.run();
                  } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "🌿 Leios cert: committee warm-up: " + e);
                  }
                }
                LeiosCertObservation certs = certObservationReport.get();
                if (certs != null) {
                  LOG.log(System.Logger.Level.INFO, "🌿 " + certs.statusLine());
                }
                // NDC fix5 (R5): committee pending/fallback/skip counters, once the seam is built.
                java.util.function.Supplier<String> committee = committeeStatus.get();
                if (committee != null) {
                  LOG.log(System.Logger.Level.INFO, "🏛️  " + committee.get());
                }
                try {
                  Thread.sleep(30_000);
                } catch (InterruptedException e) {
                  return;
                }
              }
            });
  }

  /**
   * Boot stage: the 60s periodic UTxO-overlay + #157 settled-ledger checkpoint loop. Extracted
   * verbatim from {@link FullNodeMain#run}; skipped when there is no overlay.
   */
  static void startOverlayCheckpointLoop(
      LiveUtxo snapshotUtxo,
      ChainDb chainDb,
      java.util.concurrent.atomic.AtomicReference<MultiForkUtxoSink> multiForkSinkRef,
      java.util.concurrent.atomic.AtomicReference<SettledLedgerCheckpointer> ledgerCheckpointerRef,
      AtomicBoolean running,
      com.zw3rk.bean.node.sync.SyncTimers syncTimers) {
    final LiveUtxo overlayForCheckpoint = snapshotUtxo;
    if (overlayForCheckpoint != null) {
      Thread.ofVirtual()
          .name("overlay-checkpoint")
          // WS78: node-wide (the checkpointer): a RuntimeException is retried next tick; anything
          // else halts.
          .uncaughtExceptionHandler(NodeFatal.HANDLER)
          .start(
              () -> {
                while (running.get()) {
                  try {
                    Thread.sleep(60_000);
                  } catch (InterruptedException e) {
                    return;
                  }
                  if (!running.get()) {
                    return; // a shutdown raced in; the shutdown hook does the final persist
                  }
                  try {
                    // Option C: bound the durable checkpoint to the chain store's DURABLE
                    // (immutable) tip, never the live tip. The ChainDb volatile fragment (< k) is
                    // in-memory only, so its durable tip is structurally live_tip − k; persisting
                    // the overlay at the live tip left the checkpoint ~k blocks AHEAD of the
                    // recoverable chain tip and forced a deep REALIGN_TO_TIP on every restart
                    // (#131).
                    long durableSlot = chainDb.immutable().tipSlot().orElse(Long.MIN_VALUE);
                    MultiForkUtxoSink sink = multiForkSinkRef.get();
                    // Fast-sync plan W0: the two writes of a tick are timed under
                    // -Dcardano.bean.sync.timers; off, time() only runs the body.
                    syncTimers.time(
                        com.zw3rk.bean.node.sync.SyncTimers.Phase.CHECKPOINT_UTXO,
                        () -> {
                          if (sink != null) {
                            sink.persistUpTo(durableSlot);
                          } else {
                            overlayForCheckpoint.persistUpTo(durableSlot);
                          }
                        });
                    // #157 WP-D: the UTxO overlay is now flushed to the settled tip — advance the
                    // settled σ+gov checkpointer and (re)write the LedgerCheckpoint at that same
                    // settled tip (it self-gates on the #78 η checkpoint keying to the same point,
                    // so the set is always consistent, never torn). Best-effort inside the sink.
                    // H1: no further than the overlay's durable frontier — the checkpoint can only
                    // resume there, and a fold past it (the store leads the overlay in a catch-up)
                    // left nothing the shutdown could align.
                    SettledLedgerCheckpointer ledgerCk = ledgerCheckpointerRef.get();
                    if (ledgerCk != null) {
                      long frontier =
                          ShutdownCheckpointAlignment.overlayFrontierBlockNo(
                              overlayForCheckpoint, chainDb);
                      syncTimers.time(
                          com.zw3rk.bean.node.sync.SyncTimers.Phase.CHECKPOINT_LEDGER,
                          () -> ledgerCk.advanceTo(chainDb, frontier));
                    }
                  } catch (RuntimeException e) {
                    // Defensive: a transient flush failure must never kill the follow — log + retry
                    // on the next tick. The shutdown hook persists again on exit as a backstop.
                    LOG.log(
                        System.Logger.Level.WARNING,
                        "periodic UTxO-overlay checkpoint failed: " + e);
                  }
                }
              });
    }
  }

  /**
   * Boot stage: #119 — rebuild the real network epoch nonce η from η₀ + the local chain when
   * producing from genesis. Extracted verbatim from {@link FullNodeMain#run}; null off that path.
   */
  static FromGenesisEpochNonce buildFromGenesisEpochNonce(
      boolean producerMode,
      byte[] snapshotStateBytes,
      Optional<ShelleyGenesis> shelleyGenesis,
      Path shelleyGenesisFile,
      ChainDb chainDb)
      throws IOException {
    // #119 from-genesis network epoch nonce η. Without a snapshot there is no HeaderMonitor, so a
    // from-genesis PRODUCER used to forge with the genesis NEUTRAL nonce (and the leadership
    // schedule used the same neutral seed via SeedEpochNonceView). But the network's epoch-N η is
    // the accumulated Praos chain nonce — η₀ evolved each epoch from the blocks' VRF outputs —
    // which is not neutral past epoch 0, so a block forged over the wrong η is REJECTED (the last
    // blocker for ADOPTED magic-164 production). This engine reconstructs the real η by folding
    // η₀
    // + the local chain (the proven GenesisVrfReplay fold, fold-only over the trusted store).
    // Like
    // #117's CertState replay it must rebuild on boot, because the durable UTxO overlay makes the
    // live follow resume from the tip (so without the rebuild the nonce would miss all historical
    // VRF contributions). Built only when PRODUCING from genesis (the rebuild scans the chain).
    // It
    // is added to the follow sink below (stays current) and feeds both the producer + the
    // emitter.
    FromGenesisEpochNonce fromGenesisEpochNonce = null;
    if (producerMode && snapshotStateBytes == null && shelleyGenesis.isPresent()) {
      ShelleyGenesis sg = shelleyGenesis.get();
      byte[] eta0 = TPraosVrf.initialNonce(Files.readAllBytes(shelleyGenesisFile));
      fromGenesisEpochNonce =
          new FromGenesisEpochNonce(
              eta0,
              EpochSchedule.fromGenesis(sg.epochLength()),
              sg.securityParam(),
              sg.activeSlotsCoeff(),
              () -> chainDb.tip().map(b -> b.slotNo()).orElse(-1L));
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🎲 from-genesis: deriving the network epoch nonce η from the local chain (η₀=%s…,"
                  + " k=%d, f=%s) — the producer + leadership schedule forge with the real Praos"
                  + " nonce, not the genesis neutral seed (#119)",
              HexFormat.of().formatHex(eta0).substring(0, 16),
              sg.securityParam(),
              sg.activeSlotsCoeff()));
      fromGenesisEpochNonce.rebuild(chainDb);
    }
    return fromGenesisEpochNonce;
  }

  /**
   * Boot stage: the bean-native Mithril signer (--mithril-sign, default OFF), started once the σ
   * source and the settled store are ready. Extracted verbatim from {@link FullNodeMain#run}.
   */
  static void startMithrilSigner(
      NodeConfig cfg,
      NetworkTarget target,
      Optional<ShelleyGenesis> shelleyGenesis,
      ChainDb chainDb,
      LedgerStateTracker ledgerStateTracker,
      List<Path> poolKeysDirs,
      Path dbDir,
      java.util.concurrent.atomic.AtomicReference<Runnable> mithrilSignerStop,
      // S4c (fold-l0 §1.1: BootServices:432 → readCore): the LiveLedger once FollowSinkStage
      // builds it (null-safe supplier). Null keeps today's tracker gate.
      java.util.function.Supplier<com.zw3rk.bean.consensus.ledger.LiveLedger> liveLedger) {
    // ── Bean-native Mithril signer (--mithril-sign, default OFF;
    // lode/plan/bean-native-mithril.md)
    // ─ Retires the external mithril-signer binary: reuses the forge KES/opcert (never a separate
    // key), bean's own σ, and the settled ImmutableDb to register the pool's per-epoch BLS key
    // and
    // sign CardanoDatabase beacons. The durable per-epoch keystore lives under <db-dir>/mithril-
    // signer so the two-epoch warm-up survives restarts. A σ-equivalence gate refuses
    // registration
    // when bean's stake distribution does not credit the pool. Fail-safe by construction: any
    // startup/config problem logs and skips (the node runs normally), and the loop runs on its
    // own
    // virtual thread so a signer error never disturbs forging/follow. Started here, once the σ
    // source (LedgerStateTracker) and the settled store are ready.
    {
      java.util.function.LongSupplier mithrilCurrentSlot;
      Optional<Instant> mithrilStart = networkSystemStart(target.magic(), shelleyGenesis);
      if (mithrilStart.isPresent()) {
        SlotClock mithrilClock = new SlotClock(mithrilStart.get(), Duration.ofSeconds(1));
        mithrilCurrentSlot = () -> mithrilClock.currentSlot(Clock.systemUTC());
      } else {
        mithrilCurrentSlot = () -> chainDb.immutable().tipSlot().orElse(-1L);
      }
      // ZD164: publish a stop that works BEFORE the loop exists. The shutdown hook was registered
      // stages ago; a shutdown landing between the loop's start and the publication below used to
      // find an empty ref, skip the stop, and close the stores under a live signer.
      LateBoundStop lateStop = new LateBoundStop();
      mithrilSignerStop.set(lateStop.stop());
      // Start AND bind under LateBoundStop's monitor: a stop requested before this skips the
      // start, one requested during it waits and then stops the new loop (ZD164).
      // A-MED-22: the signer's stop runs from the ORDERED node-shutdown hook (not a second
      // hook), so it stops before any store is touched. stopAndJoin, not a bare interrupt, so an
      // in-flight tick cannot keep reading the ImmutableDb; bounded by SHUTDOWN_JOIN_TIMEOUT.
      lateStop.startAndBind(
          () ->
              MithrilSignerService.startIfEnabled(
                      cfg.mithrilSign(),
                      cfg.mithrilAggregator(),
                      cfg.mithrilPartyId(),
                      ledgerStateTracker,
                      chainDb.immutable(),
                      target.magic(),
                      poolKeysDirs,
                      mithrilCurrentSlot,
                      dbDir,
                      // S2b: the volatile tip and the live ledger, read-only, for the opt-in
                      // entities.
                      // S4c (fold-l0 §1.1: BootServices:432 → readCore): the entity inputs read the
                      // adopted tip through the LiveLedger — same tracker state, same monitor (M1).
                      new MithrilSignerService.EntityInputs(
                          chainDb,
                          ledgerStateTracker == null
                              ? null
                              : LedgerReadGate.overLive(
                                  liveLedger == null ? () -> null : liveLedger,
                                  LedgerReadGate.over(
                                      ledgerStateTracker, ledgerStateTracker::ledgerState))),
                      com.zw3rk.bean.node.mithril.MithrilEntityFlags.fromSystemProperties())
                  .map(loop -> () -> loop.stopAndJoin(MithrilSignerLoop.SHUTDOWN_JOIN_TIMEOUT)));
    }
  }

  /**
   * Boot stage: the #159 σ-exactness diagnostic loop (off by default). Extracted verbatim from
   * {@link FullNodeMain#run}.
   */
  static void startStakeConsistencyCheck(
      LedgerStateTracker ledgerStateTracker, LiveUtxo snapshotUtxo, AtomicBoolean running) {
    // #159 σ-exactness diagnostic (-Dcardano.bean.stake.check=true): every 60s, diff the live
    // incremental per-credential UTxO stake against a fresh UTxO re-scan and log any divergence —
    // the σ residual that false-rejects razor-thin marginal leadership blocks (#158). Read-only
    // (a defensive copy under the fold monitor), off by default, never touches the forge path.
    if (ledgerStateTracker != null
        && snapshotUtxo != null
        && Boolean.getBoolean("cardano.bean.stake.check")) {
      final LedgerStateTracker lstForCheck = ledgerStateTracker;
      final LiveUtxo utxoForCheck = snapshotUtxo;
      Thread.ofVirtual()
          .name("stake-consistency-check")
          // WS78: node-wide: an unhandled failure halts.
          .uncaughtExceptionHandler(NodeFatal.HANDLER)
          .start(
              () -> {
                // Also keyed on the shutdown flag (TRANCHE-3 note): nothing ever interrupts this
                // detached diagnostic vthread, so isInterrupted() alone kept it alive past
                // shutdown; now it exits within one sleep of running.set(false).
                while (running.get() && !Thread.currentThread().isInterrupted()) {
                  try {
                    Thread.sleep(java.time.Duration.ofSeconds(60));
                    // WS94: compare only when σ and the UTxO stand at one block. A boot replay of
                    // the UTxO overlay behind an already-rebuilt σ otherwise logs every output
                    // between the two blocks as DRIFT (WS92's key:42b60e04… Δ=12000000000000).
                    var aligned = StakeConsistencyCheck.checkAligned(utxoForCheck, lstForCheck);
                    long epoch = lstForCheck.currentEpoch();
                    if (aligned.result().isEmpty()) {
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "[stake-check] epoch %d: not compared — UTxO at %s, σ at %s (not one"
                                  + " block; a replay or the follow is between them)",
                              epoch, aligned.utxoPoint(), aligned.sigmaPoint()));
                      continue;
                    }
                    var result = aligned.result().get();
                    if (result.exact()) {
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "[stake-check] epoch %d: σ UTxO-stake EXACT (incremental == UTxO"
                                  + " re-scan)",
                              epoch));
                    } else {
                      String top =
                          result.divergences().stream()
                              .sorted(
                                  (a, b) -> Long.compare(Math.abs(b.delta()), Math.abs(a.delta())))
                              .limit(8)
                              .map(d -> d.credential() + " Δ=" + d.delta())
                              .collect(java.util.stream.Collectors.joining(", "));
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "[stake-check] epoch %d: σ UTxO-stake DRIFT netDelta=%d absDelta=%d"
                                  + " over %d credential(s); top: %s",
                              epoch,
                              result.netDelta(),
                              result.absDelta(),
                              result.divergences().size(),
                              top));
                    }
                    // #166: when a credential is watched, diff its incremental-tracked outRefs
                    // against the off-heap UTxO's. off-heap-only = a missing produce (σ under);
                    // incremental-only = a stale/extra consume (σ over). Names the exact output.
                    String watch = System.getProperty("cardano.bean.stake.watchcred", "");
                    if (!watch.isEmpty()) {
                      java.util.Map<String, Long> off = new java.util.HashMap<>();
                      utxoForCheck.forEachLiveOutput(
                          (in, addr, coin) -> {
                            var c = com.zw3rk.bean.ledger.conway.Addresses.stakeCredentialOf(addr);
                            if (c != null
                                && java.util.HexFormat.of().formatHex(c.hash()).equals(watch)) {
                              off.put(
                                  java.util.HexFormat.of().formatHex(in.txId()) + "#" + in.index(),
                                  coin);
                            }
                          });
                      java.util.Map<String, Long> inc = new java.util.HashMap<>();
                      lstForCheck
                          .incrementalStakeIndex()
                          .forEach(
                              (in, ref) -> {
                                if (java.util.HexFormat.of()
                                    .formatHex(ref.credential().hash())
                                    .equals(watch)) {
                                  inc.put(
                                      java.util.HexFormat.of().formatHex(in.txId())
                                          + "#"
                                          + in.index(),
                                      ref.coin());
                                }
                              });
                      var missing =
                          off.entrySet().stream()
                              .filter(e -> !inc.containsKey(e.getKey()))
                              .toList();
                      var extra =
                          inc.entrySet().stream()
                              .filter(e -> !off.containsKey(e.getKey()))
                              .toList();
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "[outref-diff] epoch %d cred %s: offheap=%d incr=%d MISSING=%d"
                                  + " EXTRA=%d",
                              epoch, watch, off.size(), inc.size(), missing.size(), extra.size()));
                      missing.stream()
                          .limit(12)
                          .forEach(
                              e ->
                                  LOG.log(
                                      System.Logger.Level.INFO,
                                      String.format(
                                          "[outref-diff]   MISSING %s coin=%d",
                                          e.getKey(), e.getValue())));
                      extra.stream()
                          .limit(12)
                          .forEach(
                              e ->
                                  LOG.log(
                                      System.Logger.Level.INFO,
                                      String.format(
                                          "[outref-diff]   EXTRA %s coin=%d",
                                          e.getKey(), e.getValue())));
                    }
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "[stake-check] error: " + e);
                  }
                }
              });
      LOG.log(
          System.Logger.Level.INFO,
          "🔬 σ-exactness check armed (-Dcardano.bean.stake.check): incremental stake vs UTxO"
              + " re-scan every 60s");
    }
  }

  /**
   * Boot stage: --tip-sink-api-key discovery of the optional external tip-event sinks. Extracted
   * verbatim from {@link FullNodeMain#run}.
   */
  static void startTipEventSinks(
      NodeConfig cfg,
      boolean producerMode,
      List<Path> poolKeysDirs,
      String network,
      TipEvents tipEvents,
      AtomicBoolean running) {
    // --tip-sink-api-key: ask an optional, separately distributed tip-event provider for sinks.
    // The retained node knows only this versioned seam (TipEventSinkProviderV1); no sink
    // implementation is a declared production dependency. Producer-only, best-effort, and off by
    // default (no flag means no discovery and no traffic).
    if (cfg.tipSinkApiKey() != null && !cfg.tipSinkApiKey().isBlank()) {
      if (!producerMode) {
        LOG.log(
            System.Logger.Level.WARNING,
            "--tip-sink-api-key ignored: requires --producer (no pool id to report)");
      } else {
        java.util.Set<String> poolIds = NodeBootstrap.ownPoolIds(poolKeysDirs, network);
        if (poolIds.isEmpty()) {
          LOG.log(
              System.Logger.Level.WARNING,
              "--tip-sink-api-key: no loadable pool id found — reporting disabled");
        } else {
          TipEventSinkContextV1 context =
              new TipEventSinkContextV1(
                  Map.of(
                      "tip-sink.api-key",
                      cfg.tipSinkApiKey(),
                      "tip-sink.node-id",
                      cfg.tipSinkNodeId() == null ? "" : cfg.tipSinkNodeId(),
                      "tip-sink.platform",
                      cfg.tipSinkPlatform() == null ? "bean" : cfg.tipSinkPlatform()),
                  List.copyOf(poolIds),
                  BuildVersion.gitShort());
          List<TipEventSinkV1> sinks = loadTipEventSinks("tip-sink", context);
          TipEventSinkWiring.start(tipEvents, sinks, running::get);
          if (sinks.isEmpty()) {
            LOG.log(
                System.Logger.Level.WARNING,
                "--tip-sink-api-key: no tip-event sink provider found — reporting disabled");
          } else {
            LOG.log(
                System.Logger.Level.INFO,
                String.format(
                    "📡 tip-sink: reporting tip health through %d external sink(s)", sinks.size()));
          }
        }
      }
    }
  }

  /**
   * Boot stage: WP1 run provenance — record which bundle/protocol/era/flags actually forged.
   * Extracted verbatim from {@link FullNodeMain#run}.
   */
  static void recordForgeRunProvenance(
      NodeConfig cfg,
      boolean producerMode,
      String network,
      byte[] snapshotStateBytes,
      List<Path> poolKeysDirs,
      int listenPort,
      List<String> peers,
      // WB-11: the loaded shelley genesis (empty on a snapshot net), so the provenance row
      // reports the same forge major startBlockProducer resolves (the genesis major on a
      // from-genesis boot, not the devnet default).
      java.util.Optional<com.zw3rk.bean.node.genesis.ShelleyGenesis> shelleyGenesis,
      // WB-11: the schedule's birth era (empty when the boot is not fork-scheduled): the
      // provenance row names the era the forge actually forges, not the era the stamped major
      // alone would name (a Conway-born chain at ledger major 8 forges Conway).
      java.util.Optional<com.zw3rk.bean.network.protocols.era.Era> birthEra) {
    // WP1: record this run's provenance to forge-run-<network>.csv (a NEW sibling of
    // forge-metrics — never widening it), so the forge PDF is self-describing about which
    // bundle/protocol/era/flags actually forged (e.g. Leios major 11, Conway, no
    // --leios-produce).
    // Resolve the forge major exactly as startBlockProducer does; the era + forge-dijkstra flag
    // follow from it. Gated on producer mode inside recordRun; best effort (never breaks
    // startup).
    if (producerMode) {
      int runMajor =
          ProducerWiring.resolveForgeProtocolMajor(
              cfg.producerProtocolMajor(), snapshotStateBytes, shelleyGenesis);
      // A birth era is a floor: a resolved major whose era is newer (governance hard fork past
      // the schedule) lifts the forged era at the forge, so the provenance row shows the lift.
      // An explicit --protocol-major is a stamp, not a ledger fact, so it never lifts the era.
      Optional<Era> majorEra =
          cfg.producerProtocolMajor() >= 0 ? Optional.empty() : Era.forProtocolMajor(runMajor);
      Optional<Era> runEra =
          birthEra.isPresent()
              ? birthEra.map(
                  b -> majorEra.filter(m -> m.compareTo(b) > 0 && m.forgeImplemented()).orElse(b))
              : majorEra;
      ProducerService.recordRun(
          producerMode,
          network,
          BuildVersion.bundleSha(),
          BuildVersion.gitShort(),
          runMajor,
          runEra.map(Era::displayName).orElse("unknown"),
          cfg.leiosWire().name().toLowerCase(java.util.Locale.ROOT),
          cfg.leiosProduce(),
          runEra.map(e -> e == Era.DIJKSTRA).orElse(false),
          cfg.forgeVetoMode().name().toLowerCase(java.util.Locale.ROOT),
          poolKeysDirs.isEmpty() ? 1 : poolKeysDirs.size(),
          listenPort,
          ProducerService.peerMode(
              !cfg.relays().isEmpty(), !peers.isEmpty() || cfg.ledgerPeerTarget() > 0),
          cfg.peerRank().name().toLowerCase(java.util.Locale.ROOT),
          cfg.followPipelineDepth());
    }
  }

  /**
   * Boot stage: pick the η source the leadership-schedule emitter reads, by follow topology.
   * Extracted verbatim from {@link FullNodeMain#run}; see the comment at the call site for the
   * ordering.
   */
  static EpochNonceView resolveEpochNonceView(
      FromGenesisEpochNonce fromGenesisEpochNonce,
      LiveEpochNonce liveEpochNonce,
      HeaderMonitor headerMonitor,
      boolean fromGenesisSeed,
      boolean producerMode,
      Optional<ShelleyGenesis> shelleyGenesis,
      ChainDbChainReader reader) {
    EpochNonceView nonceView = null;
    if (fromGenesisEpochNonce != null) {
      nonceView = fromGenesisEpochNonce; // #119: the folded network η, shared with the producer
    } else if (liveEpochNonce != null) {
      nonceView = liveEpochNonce;
    } else if (headerMonitor != null) {
      nonceView =
          new HeaderMonitorEpochNonceView(headerMonitor, () -> reader.tip().point().slotNo());
    } else if (fromGenesisSeed && producerMode) {
      nonceView =
          new SeedEpochNonceView(
              com.zw3rk.bean.ledger.conway.Nonce.NEUTRAL.value(),
              EpochSchedule.fromGenesis(shelleyGenesis.get().epochLength()),
              () -> reader.tip().point().slotNo());
    }
    return nonceView;
  }

  /**
   * WS91: the leadership emitter's own epoch schedule, routed through the ONE genesis-derived seam
   * ({@link FullNodeMain#followEpochSchedule}) the follow path, the Leios producer and the forge
   * schedule ({@link ProducerWiring#forgeEpochsFor}) already use, instead of reimplementing its
   * fromGenesis/forNetwork guard inline without the Byron-prefix fail-closed check
   * (BEAN-ADR-20260817-18): before this fix a from-genesis boot on a Byron-prefixed named network
   * (preprod/mainnet) silently computed {@code EpochSchedule.fromGenesis(epochLength)} instead of
   * refusing — the same class of wrong-epoch-boundary bug WS90 found at {@code GovernanceBoot}.
   */
  static EpochSchedule scheduleEpochsFor(
      boolean fromGenesisSeed, Optional<ShelleyGenesis> shelleyGenesis, String network) {
    return FullNodeMain.followEpochSchedule(fromGenesisSeed, shelleyGenesis, network);
  }

  /**
   * Boot stage: the --leadership-ical per-epoch schedule emitter. Extracted verbatim from {@link
   * FullNodeMain#run}; the η source it runs on is resolved by the caller.
   */
  static void startLeadershipScheduleEmitter(
      Path leadershipIcal,
      boolean producerMode,
      EpochNonceView nonceView,
      NetworkTarget target,
      String network,
      Optional<ShelleyGenesis> shelleyGenesis,
      PraosParams praos,
      LedgerStateTracker ledgerStateTracker,
      List<Path> poolKeysDirs,
      boolean fromGenesisSeed,
      AtomicBoolean running) {
    if (leadershipIcal != null && producerMode && nonceView != null) {
      Optional<Instant> sysStart = networkSystemStart(target.magic(), shelleyGenesis);
      if (sysStart.isEmpty()) {
        LOG.log(
            System.Logger.Level.WARNING,
            "--leadership-ical disabled: no system start configured for " + network);
      } else {
        final Path icalOut = leadershipIcal;
        final EpochNonceView nonces = nonceView;
        final LedgerStateTracker tracker = ledgerStateTracker;
        final java.util.List<Path> keyDirs =
            poolKeysDirs.isEmpty() ? List.of(Path.of("wallet", network)) : poolKeysDirs;
        // From-genesis: derive the schedule from the shelley-genesis — the SAME value
        // ProducerWiring's from-genesis seed uses; a named network uses the per-magic table. f and
        // the randomness window are the node's one PraosParams (K-FPARAM), the instance the forge
        // uses, so the emitter's leader test is bit-identical to the producer's forge.
        final EpochSchedule scheduleEpochs =
            scheduleEpochsFor(fromGenesisSeed, shelleyGenesis, network);
        final Ratio asc = praos.activeSlotCoeff();
        final Instant start = sysStart.get();
        // The next epoch's η is not final until the chain passes the randomness-stabilisation
        // window (⌈4k/f⌉ slots before the boundary); gate the next-epoch emit on it (#110).
        final long stabilityWindow = praos.randomnessStabilisationWindow();
        // The emit() calls below run the full-epoch VRF sweep (~690 s on preprod for 20 pools) —
        // a CPU-bound loop with no yield point, so it must live on a platform thread; on the old
        // virtual thread it pinned a carrier for the whole sweep (measured freezing block
        // adoption 693 s during the epoch-302 emission, preprod 2026-07-18).
        LeadershipScheduleEmitter.emitterLoopThread(
                () -> {
                  long emittedCur = Long.MIN_VALUE; // last epoch whose CURRENT schedule was written
                  long emittedNext =
                      Long.MIN_VALUE; // last epoch whose NEXT (cur+1) schedule went out
                  long withheldNext = Long.MIN_VALUE; // last epoch we logged a "next withheld" for
                  while (running.get()) {
                    long cur = nonces.currentEpoch();
                    byte[] curEta = cur != Long.MIN_VALUE ? nonces.forEpoch(cur) : null;
                    byte[] nextEta = nonces.nextEpochNonce();
                    long liveSlot = nonces.networkTipSlot();
                    // emit() itself refuses to generate a schedule whose η is not yet frozen
                    // (#111), so we just hand it the live slot + window and react to the result —
                    // the current epoch always emits; the next one is withheld until it freezes.
                    if (cur != Long.MIN_VALUE
                        && curEta != null
                        && cur != emittedCur
                        && tracker.poolDistributionForEpoch(cur).isPresent()) {
                      // Report the exact inputs so the schedule can be diffed against an
                      // independent computation (cross-check): η, f, the epoch's slot range, tip.
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "📅 epoch %d leadership inputs: η=%s f=%s slots [%d,%d)"
                                  + " liveSlot=%d",
                              cur,
                              curEta.length == 0 ? "neutral" : HexFormat.of().formatHex(curEta),
                              asc,
                              scheduleEpochs.firstSlotOf(cur),
                              scheduleEpochs.firstSlotOf(cur + 1),
                              liveSlot));
                      try {
                        LeadershipScheduleEmitter.emit(
                            icalOut.resolveSibling("leadership-" + cur + ".ics"),
                            cur,
                            curEta,
                            keyDirs,
                            tracker,
                            scheduleEpochs,
                            start,
                            asc,
                            liveSlot,
                            stabilityWindow);
                        emittedCur = cur;
                      } catch (Exception e) {
                        LOG.log(
                            System.Logger.Level.WARNING,
                            "⚠ leadership-ical emit failed: " + e.getMessage());
                      }
                    }
                    if (cur != Long.MIN_VALUE
                        && nextEta != null
                        && cur != emittedNext
                        && tracker.poolDistributionForEpoch(cur + 1).isPresent()) {
                      try {
                        LeadershipScheduleEmitter.Result r =
                            LeadershipScheduleEmitter.emit(
                                icalOut.resolveSibling("leadership-" + (cur + 1) + ".ics"),
                                cur + 1,
                                nextEta,
                                keyDirs,
                                tracker,
                                scheduleEpochs,
                                start,
                                asc,
                                liveSlot,
                                stabilityWindow);
                        if (r == LeadershipScheduleEmitter.Result.EMITTED) {
                          emittedNext = cur;
                        } else if (cur != withheldNext) {
                          withheldNext = cur; // log the withholding once per epoch, not every poll
                          LOG.log(
                              System.Logger.Level.INFO,
                              String.format(
                                  "📅 next-epoch (%d) leadership schedule withheld: η not yet"
                                      + " stable (live slot %d < freeze slot %d) — will emit once"
                                      + " frozen (#110/#111)",
                                  cur + 1,
                                  liveSlot,
                                  LeadershipScheduleEmitter.epochNonceStableFrom(
                                      scheduleEpochs.firstSlotOf(cur + 1), stabilityWindow)));
                        }
                      } catch (Exception e) {
                        LOG.log(
                            System.Logger.Level.WARNING,
                            "⚠ leadership-ical emit failed: " + e.getMessage());
                      }
                    }
                    try {
                      Thread.sleep(30_000);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return;
                    }
                  }
                })
            .start();
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "📅 --leadership-ical: emitting one schedule per epoch to"
                    + " %s/leadership-<epoch>.ics (current + next, once caught up)",
                icalOut.toAbsolutePath().getParent()));
      }
    }
  }

  /**
   * Boot stage: the producer's periodic registered-relay self-health probe. Extracted verbatim from
   * {@link FullNodeMain#run}.
   */
  static void startRelaySelfCheck(
      boolean producerMode,
      LedgerStateTracker ledgerStateTracker,
      ChainDbChainReader reader,
      NetworkTarget target,
      List<Path> poolKeysDirs,
      String network,
      AtomicBoolean running) {
    // Relay self-health check (producer only): periodically probe each forged pool's REGISTERED
    // relays (from the live ledger) — reachable? carries our chain? N2N is pull-based, so if the
    // address a pool advertises on-chain is unreachable or the inbound path doesn't terminate at
    // this node, every forged block orphans silently. Dialing our own registered address round-
    // trips the public relay back to our RelayServer, so a found intersect is an end-to-end proof
    // the inbound path reaches us. Runs on a virtual thread once caught up, then every ~10 min.
    if (producerMode && ledgerStateTracker != null) {
      final LedgerStateTracker selfCheckTracker = ledgerStateTracker;
      final ChainDbChainReader selfCheckReader = reader;
      final long selfCheckMagic = target.magic();
      final List<Path> selfCheckDirs =
          poolKeysDirs.isEmpty() ? List.of(Path.of("wallet", network)) : poolKeysDirs;
      Thread.ofVirtual()
          .name("relay-selfcheck")
          // WS78: node-wide: an unhandled failure halts.
          .uncaughtExceptionHandler(NodeFatal.HANDLER)
          .start(
              () -> {
                try {
                  Thread.sleep(60_000); // let the initial catch-up settle
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                while (running.get()) {
                  Point tip = selfCheckReader.tip().point();
                  if (!tip.isOrigin()) {
                    for (Path dir : selfCheckDirs) {
                      if (!Files.isDirectory(dir)) {
                        continue;
                      }
                      String pool = dir.getFileName().toString();
                      String poolId;
                      try {
                        poolId =
                            HexFormat.of()
                                .formatHex(
                                    Blake2b.hash224(PoolKeys.loadFrom(dir).coldVerificationKey()));
                      } catch (Exception e) {
                        continue; // not a pool-key dir
                      }
                      List<Relay> relays = selfCheckTracker.relaysOf(poolId);
                      if (relays.isEmpty()) {
                        LOG.log(
                            System.Logger.Level.INFO,
                            String.format(
                                "🩺 [relay] %s — no registered relay known yet (id %s…)",
                                pool, poolId.substring(0, 12)));
                        continue;
                      }
                      for (Relay poolRelay : relays) {
                        LOG.log(
                            System.Logger.Level.INFO,
                            RelayHealthCheck.probe(
                                    pool,
                                    poolId,
                                    relayHealthEndpoint(poolRelay),
                                    selfCheckMagic,
                                    tip,
                                    Duration.ofSeconds(8))
                                .describe());
                      }
                    }
                  }
                  try {
                    Thread.sleep(600_000); // re-check every ~10 minutes
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                }
              });
    }
  }

  /**
   * Boot stage: the pre-follow enforcement-posture banner (HE-A3 / HE-E2) and the deferred-rule
   * list. Extracted verbatim from {@link FullNodeMain#run}.
   */
  static void printEnforcementPosture(
      boolean enforceValidation,
      List<String> peers,
      HeaderMonitor headerMonitor,
      BlockValidator blockValidator,
      boolean enforceBootstrapWitnesses,
      boolean enforceExactChainExtensions,
      String snapshotPostureRow) {
    // HE-A3 / HE-E2: print the honest per-layer × per-path enforcement posture before following,
    // so an operator sees exactly what the node enforces vs only monitors (never an overclaim).
    // A-HIGH-14: the posture is derived from the WIRED objects, never from the flag alone — a
    // null HeaderMonitor / BlockValidator means that layer validates nothing, and the banner
    // says so.
    // L-A1: the same discipline for the multi-peer branch ledger gate. Its mode is a configured
    // value, so the banner gets it rather than assuming one; and an explicit enforce request that
    // cannot be installed (no BlockValidator) aborts the boot HERE, before any network I/O,
    // instead of being dropped inside followMultiPeer.
    MultiPeerBranchLedgerGate.Mode ledgerGateMode = MultiPeerBranchLedgerGate.configuredMode();
    if (!peers.isEmpty()) {
      // C5: only an explicit enforce request aborts; the default (enforce too) degrades loudly.
      MultiPeerBranchLedgerGate.requireValidatorUnderEnforce(
          MultiPeerBranchLedgerGate.requestedMode(), blockValidator != null);
    }
    EnforcementPosture.print(
        enforceValidation,
        !peers.isEmpty(),
        peers.size(),
        EnforcementPosture.resolvePhase2Enforce(
            enforceValidation, System.getProperty("cardano.bean.phase2.enforce")),
        headerMonitor != null,
        blockValidator != null,
        ledgerGateMode,
        snapshotPostureRow);
    if (!peers.isEmpty()) {
      // Never silent: the "no validator ⇒ no gate" and "off ⇒ no gate" outcomes used to produce no
      // log line at all, which is the same defect class as a monitor that reads as enforce.
      LOG.log(
          blockValidator == null || ledgerGateMode == MultiPeerBranchLedgerGate.Mode.OFF
              ? System.Logger.Level.WARNING
              : System.Logger.Level.INFO,
          " " + MultiPeerBranchLedgerGate.installReport(ledgerGateMode, blockValidator != null));
    }
    LOG.log(
        System.Logger.Level.INFO,
        " raw-wire: "
            + (StrictWireValidation.enforcementConfigured()
                ? "ENFORCE (owner-gated Conway admission/follow checks)"
                : "OFF (set -D"
                    + StrictWireValidation.ENFORCE_PROPERTY
                    + "=true only after reject-differential clearance)"));
    LOG.log(
        System.Logger.Level.INFO,
        " bootstrap-witness: "
            + (enforceBootstrapWitnesses
                ? "ENFORCE (global + owner-gated Byron input authorization)"
                : "OFF (requires global enforce and"
                    + " -Dcardano.bean.bootstrap-witness.enforce=true)"));
    LOG.log(
        System.Logger.Level.INFO,
        " chain-extension: "
            + (enforceExactChainExtensions
                ? "ENFORCE (owner-gated exact parent/slot/block-number succession)"
                : "OFF (set -Dcardano.bean.chain-extension.enforce=true under enforce mode)"));
    LOG.log(
        System.Logger.Level.INFO,
        " script-plan: " + scriptPlanPosture(enforceValidation, blockValidator));
    // HE-B5: and the honest list of rules bean decodes but does not yet enforce.
    // F-DEFERRED: report the node's OWN posture, not a hand-maintained constant. The gov-state
    // and CertState wiring already ran (wireLedgerStateIntoMempool + requireGovState), so a rule
    // this node actually enforces no longer appears in its own honesty banner.
    DeferredRules.print(DeferredRules.Posture.observe(blockValidator));
  }

  /**
   * E2: the banner's script-plan row, read from the wired block validator, never from the property
   * alone. The plan refuses a followed block only under enforce mode with the validator's switch on
   * (its default; {@code -Dcardano.bean.script-plan.enforce=false} is the kill-switch).
   */
  static String scriptPlanPosture(boolean enforceValidation, BlockValidator blockValidator) {
    if (blockValidator == null) {
      return "OFF (no block validator: followed blocks are not judged)";
    }
    if (enforceValidation && blockValidator.scriptPlanEnforce()) {
      return "ENFORCE (a followed block missing a redeemer, datum or script is refused; -D"
          + ScriptPurposePlan.ENFORCE_PROPERTY
          + "=false only counts)";
    }
    String why =
        enforceValidation
            ? "-D" + ScriptPurposePlan.ENFORCE_PROPERTY + "=false"
            : "monitor posture";
    return ScriptPurposePlan.countConfigured()
        ? "COUNT (" + why + ": a failure is counted, the block is adopted)"
        : "OFF ("
            + why
            + " and -D"
            + ScriptPurposePlan.COUNT_PROPERTY
            + "=false: a failure is neither counted nor refused)";
  }

  static RelayHealthCheck.Endpoint relayHealthEndpoint(Relay relay) {
    return switch (relay) {
      case Relay.Host host -> new RelayHealthCheck.Host(host.dnsName(), host.port());
      case Relay.Address address -> new RelayHealthCheck.Address(address.ip(), address.port());
      case Relay.Srv srv -> new RelayHealthCheck.Srv(srv.dnsName());
    };
  }

  /** Discover one optional destination without coupling this node artifact to its provider. */
  static List<TipEventSinkV1> loadTipEventSinks(String providerId, TipEventSinkContextV1 context) {
    List<TipEventSinkV1> sinks = new java.util.ArrayList<>();
    try {
      for (TipEventSinkProviderV1 provider : ServiceLoader.load(TipEventSinkProviderV1.class)) {
        if (providerId.equals(provider.id())) {
          List<TipEventSinkV1> opened = provider.open(context);
          if (opened != null) {
            sinks.addAll(opened);
          }
        }
      }
    } catch (ServiceConfigurationError | RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "tip-event provider failed softly: " + e);
      return List.of();
    }
    return List.copyOf(sinks);
  }
}
