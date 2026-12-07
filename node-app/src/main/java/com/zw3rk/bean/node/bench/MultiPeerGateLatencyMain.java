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
package com.zw3rk.bean.node.bench;

import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.node.ChainDbReorgExecutor;
import com.zw3rk.bean.node.MultiPeerBranchLedgerGate;
import com.zw3rk.bean.node.MultiPeerGateTiming;
import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.NetworkTarget;
import com.zw3rk.bean.node.NodeFollower;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.node.ReplayGovernance;
import com.zw3rk.bean.node.SecurityParam;
import com.zw3rk.bean.node.localclient.RawUtxoBootstrap;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Times the real {@link MultiPeerBranchLedgerGate} on settled blocks.
 *
 * <p>MONITOR adoption is the production hand-off: pin the parent, then enqueue. That is what is
 * compared with OFF. A synchronous {@code validate} still runs first, against the live tip, and its
 * verdict is compared with the worker's verdict after {@code adopt} has moved the tip. The
 * synchronous judge is not part of the adoption time. OFF remains the executor's null check.
 *
 * <pre>
 *   --snapshot &lt;dir&gt;  --chunks &lt;dir&gt;  --network preview|preprod|mainnet  --out &lt;file&gt;
 *   --work &lt;dir&gt;       private UTxO directory (do not pass a store another process has open)
 *   --from-chunk N     first chunk whose blocks are timed (earlier chunks are folded, not timed)
 *   --to-chunk N       last chunk timed, inclusive
 *   --warmup N         timed blocks dropped from the percentiles (still folded)
 *   --max-blocks N     cap on blocks that enter the percentiles (or, under --follow-at-tip, adopted)
 *   --scan             decode only: redeemer counts per chunk, no gate and no UTxO
 *   --follow-at-tip    WS33 stale-pin review: adopt the window one block at a time WITHOUT waiting
 *                      on the monitor worker between blocks (the real unthrottled hand-off, unlike
 *                      the default mode's per-block await), draining only once at the end, then
 *                      report monitorJudged/monitorStale/monitorDropped — the scenario a queue
 *                      backlog and a mid-window settled-store flush can actually arise in
 * </pre>
 */
public final class MultiPeerGateLatencyMain {

  private static final System.Logger LOG =
      System.getLogger(MultiPeerGateLatencyMain.class.getName());
  private static final long MAX_LOVELACE = 45_000_000_000_000_000L;
  private static final int FORWARD_UNDO = 8;

  private MultiPeerGateLatencyMain() {}

  private static void usage() {
    LOG.log(
        System.Logger.Level.WARNING,
        "usage: gateLatency --snapshot <dir> --chunks <dir> --network <net> --out <file>"
            + " --work <dir> [--from-chunk N --to-chunk N --warmup N --max-blocks N]"
            + " | --scan | --follow-at-tip");
    System.exit(2);
  }

  public static void main(String[] args) throws Exception {
    Path snapshot = null;
    Path chunks = null;
    Path out = null;
    Path work = null;
    String network = "preview";
    Integer fromChunk = null;
    Integer toChunk = null;
    int warmup = 50;
    int maxBlocks = 0;
    boolean scan = false;
    boolean followAtTip = false;
    try {
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--scan" -> scan = true;
          case "--follow-at-tip" -> followAtTip = true;
          case "--snapshot" -> snapshot = Path.of(CliArgs.value(args, ++i));
          case "--chunks" -> chunks = Path.of(CliArgs.value(args, ++i));
          case "--out" -> out = Path.of(CliArgs.value(args, ++i));
          case "--work" -> work = Path.of(CliArgs.value(args, ++i));
          case "--network" -> network = CliArgs.value(args, ++i);
          case "--from-chunk" -> fromChunk = Integer.valueOf(CliArgs.value(args, ++i));
          case "--to-chunk" -> toChunk = Integer.valueOf(CliArgs.value(args, ++i));
          case "--warmup" -> warmup = Integer.parseInt(CliArgs.value(args, ++i));
          case "--max-blocks" -> maxBlocks = Integer.parseInt(CliArgs.value(args, ++i));
          default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
        }
      }
    } catch (IllegalArgumentException e) {
      // AD38: a trailing flag, a bad number or an unknown flag is the usage error (exit 2).
      LOG.log(System.Logger.Level.WARNING, "error: " + e.getMessage());
      usage();
      return;
    }
    if (snapshot == null || chunks == null || out == null || (!scan && work == null)) {
      usage();
      return;
    }
    if (!scan) {
      System.setProperty(MultiPeerGateTiming.PROPERTY, "true");
      NativeCrypto.requireLibsodiumEd25519();
      NativeCrypto.installLibsodiumBlake2b();
    }
    int code =
        scan
            ? scan(snapshot, chunks, network, out)
            : followAtTip
                ? followAtTip(snapshot, chunks, network, out, work, fromChunk, toChunk, maxBlocks)
                : measure(
                    snapshot, chunks, network, out, work, fromChunk, toChunk, warmup, maxBlocks);
    System.exit(code);
  }

  private static int scan(Path snapshot, Path chunks, String network, Path out) throws IOException {
    List<Path> files = chunkFiles(chunks);
    List<Object> rows = new ArrayList<>();
    long blocks = 0;
    long redeemers = 0;
    for (Path file : files) {
      int number = chunkNumber(file);
      long chunkBlocks = 0;
      long chunkRedeemers = 0;
      long plutusTxs = 0;
      byte[] bytes = Files.readAllBytes(file);
      for (ImmutableChunk.Block block : ImmutableChunk.blocks(bytes)) {
        BlockView view;
        try {
          view = BlockView.decode(block.raw());
        } catch (RuntimeException undecodable) {
          continue;
        }
        if (!view.isConway() && !view.isDijkstra()) {
          continue;
        }
        ConwayBlockBody body = ConwayShapedBody.of(view, false);
        chunkBlocks++;
        for (ConwayBlockBody.BlockTransaction tx : body.transactions()) {
          if (!tx.decoded() || tx.witnessSet() == null) {
            continue;
          }
          if (tx.witnessSet().hasPlutus()) {
            plutusTxs++;
          }
          if (tx.witnessSet().redeemers() != null) {
            chunkRedeemers += tx.witnessSet().redeemers().size();
          }
        }
      }
      blocks += chunkBlocks;
      redeemers += chunkRedeemers;
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("chunk", number);
      row.put("blocks", chunkBlocks);
      row.put("redeemers", chunkRedeemers);
      row.put("plutusTxs", plutusTxs);
      rows.add(row);
      LOG.log(
          System.Logger.Level.INFO,
          "scan chunk " + number + " blocks " + chunkBlocks + " redeemers " + chunkRedeemers);
    }
    Map<String, Object> root = new LinkedHashMap<>();
    root.put("network", network);
    root.put("snapshot", snapshot.toString());
    root.put("blocks", blocks);
    root.put("redeemers", redeemers);
    root.put("chunks", rows);
    write(out, root);
    return 0;
  }

  private static int measure(
      Path snapshot,
      Path chunks,
      String network,
      Path out,
      Path work,
      Integer fromChunk,
      Integer toChunk,
      int warmup,
      int maxBlocks)
      throws IOException {
    Path ledgerDir = ledgerDir(snapshot);
    byte[] stateBytes = Files.readAllBytes(ledgerDir.resolve("state"));
    Path tables = ledgerDir.resolve("tables");
    LedgerPoint point = SnapshotLoader.loadChainPoint(stateBytes);
    if (point == null) {
      throw new IllegalArgumentException("snapshot has no chain point: " + ledgerDir);
    }
    EpochSchedule epochs = EpochSchedule.forNetwork(network);
    int networkId = NetworkTarget.resolve(network).magic() == 764824073L ? 1 : 0;
    int securityParamK = resolveSecurityParamK(network);
    ProtocolParams pparams = SnapshotLoader.loadProtocolParams(stateBytes);
    int major = enactedMajor(stateBytes);
    List<Path> files = chunkFiles(chunks);
    double loadStart = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
    int cpus = Runtime.getRuntime().availableProcessors();
    LOG.log(
        System.Logger.Level.INFO,
        "latency snapshot slot "
            + point.slot()
            + " epoch "
            + epochs.epochOf(point.slot())
            + " major "
            + major
            + " k "
            + securityParamK
            + " chunks "
            + files.size()
            + " load "
            + loadStart
            + " cpus "
            + cpus);

    Files.createDirectories(work);
    Path chainTmp = Files.createTempDirectory(work, "chain-");
    List<Row> warmupRows = new ArrayList<>();
    List<Row> rows = new ArrayList<>();
    List<String> mismatchSamples = new ArrayList<>();
    long foldedBefore = 0;
    long unavailable = 0;
    long mismatches = 0;
    long monitorDropped = 0;
    long monitorStale = 0;
    long monitorJudged = 0;
    int enactedMajorAtEnd = major;
    boolean started = false;
    boolean stop = false;
    try (MonitoredRuleSoakMain.TablesBase tablesBase =
            MonitoredRuleSoakMain.openTablesBase(work, tables, networkId, point, tablesFactory());
        ChainDb chainDb = new ChainDb(new ImmutableDb(chainTmp.resolve("immutable")), 2160)) {
      var utxo = tablesBase.live();
      LedgerStateTracker ledger =
          SnapshotLedgerStateFactory.build(
              stateBytes,
              utxo,
              network,
              true,
              Optional.<SnapshotLedgerStateFactory.GenesisBootstrap>empty(),
              Optional.<LedgerCheckpointResume.Validated>empty(),
              20L,
              MAX_LOVELACE,
              FORWARD_UNDO);
      if (ledger == null) {
        throw new IllegalStateException("snapshot did not produce a ledger-state tracker");
      }
      // V3CM: the validator is built BEFORE the governance and handed to it, as the node's is
      // (LedgerStage/ValidationStage), so it follows the parameters each boundary enacts and the
      // served protocol major. A governance tracker alone enacts nothing: every block past the
      // snapshot's epoch was judged under the snapshot's array and major.
      BlockValidator validator = new BlockValidator(utxo.liveView(), pparams, networkId, false);
      validator.setSlotTime(SlotTime.forNetwork(network));
      validator.setEpochOfSlot(epochs::epochOf);
      validator.setTreasury(ledger::treasuryInEpoch);
      validator.setRewardAccounts(ledger);
      validator.setRewardHistory(ledger::lookupAt);
      validator.setRewardHistoryClock(ledger::historyPinStale);
      ReplayGovernance.Wiring governed =
          ReplayGovernance.snapshotBoot(
              stateBytes, utxo, chainDb, network, point, ledger, validator);
      GovernanceTracker governance = governed.governance();
      validator.setDRepDelegations(
          staker -> governance.delegationState().delegationOf(staker).isPresent());
      validator.setDrepStateSource(governance::delegationState);
      validator.setGovStateSource(governance::govState);
      if (utxo instanceof SnapshotUtxoLsm lsm) {
        validator.setParentUtxoPin(lsm::pinnedLiveView);
        validator.setParentPinClock(lsm::parentPinStale);
      }
      MultiPeerBranchLedgerGate gate =
          MultiPeerBranchLedgerGate.configure(
              validator, MultiPeerBranchLedgerGate.Mode.MONITOR, false, null, securityParamK);
      if (gate == null || gate.timing() == null) {
        throw new IllegalStateException("timing flag did not install a recorder");
      }
      MultiPeerGateTiming timing = gate.timing();
      ConcurrentLinkedQueue<ChainDbReorgExecutor.BranchLedgerValidator.Verdict> asyncVerdicts =
          new ConcurrentLinkedQueue<>();
      gate.setAsyncVerdictSink(asyncVerdicts::add);
      BlockSink sink = governed.sink(); // the follower's composition, enactors included
      byte[] pointHash = point.hash();

      for (Path file : files) {
        if (stop) {
          break;
        }
        int number = chunkNumber(file);
        boolean inWindow =
            (fromChunk == null || number >= fromChunk) && (toChunk == null || number <= toChunk);
        if (toChunk != null && number > toChunk && started) {
          break;
        }
        byte[] bytes = Files.readAllBytes(file);
        for (ImmutableChunk.Block block : ImmutableChunk.blocks(bytes)) {
          BlockView view = BlockView.decode(block.raw());
          if (!view.isConway() && !view.isDijkstra()) {
            if (started) {
              throw new IllegalStateException(
                  "non-Conway block after the snapshot point in " + file.getFileName());
            }
            continue;
          }
          byte[] hash = view.headerHash();
          if (!started) {
            if (Arrays.equals(hash, pointHash)) {
              continue;
            }
            if (!Arrays.equals(view.header().prevHash(), pointHash)) {
              continue;
            }
            started = true;
          }
          if (!inWindow) {
            adopt(chainDb, sink, view);
            foldedBefore++;
            if (foldedBefore % 2000 == 0) {
              LOG.log(System.Logger.Level.INFO, "folded " + foldedBefore + " before the window");
            }
            continue;
          }
          if (maxBlocks > 0 && rows.size() >= maxBlocks) {
            stop = true;
            break;
          }
          LedgerPoint parent = ledger.appliedPoint().orElse(point);
          Row row = timeOne(gate, timing, chainDb, sink, view, block.raw(), parent, asyncVerdicts);
          if (row.unavailable()) {
            unavailable++;
          }
          if (!row.matched()) {
            mismatches++;
            if (mismatchSamples.size() < 8) {
              mismatchSamples.add(Long.toString(row.slot()));
            }
          }
          if (warmupRows.size() < warmup) {
            warmupRows.add(row);
          } else {
            rows.add(row);
          }
          int seen = warmupRows.size() + rows.size();
          if (seen % 100 == 0) {
            LOG.log(
                System.Logger.Level.INFO,
                "timed " + seen + " warmup " + warmupRows.size() + " measured " + rows.size());
          }
        }
      }
      monitorDropped = gate.monitorDropped();
      monitorStale = gate.monitorStale();
      monitorJudged = gate.monitorJudged();
      enactedMajorAtEnd = servedMajor(governed, major);
      gate.close();
    } finally {
      deleteRecursively(chainTmp);
    }

    double loadEnd = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
    Map<String, Object> root = new LinkedHashMap<>();
    root.put("network", network);
    root.put("securityParamK", securityParamK);
    root.put("snapshotSlot", point.slot());
    root.put("snapshotProtocolMajor", major);
    root.put("enactedProtocolMajor", enactedMajorAtEnd); // served at the end of the replay
    root.put("fromChunk", fromChunk);
    root.put("toChunk", toChunk);
    root.put("warmupRequested", warmup);
    root.put("warmupBlocks", warmupRows.size());
    root.put("measuredBlocks", rows.size());
    root.put("foldedBeforeWindow", foldedBefore);
    root.put("unavailable", unavailable);
    root.put("divergenceSetMatched", mismatches == 0);
    root.put("divergenceMismatches", mismatches);
    root.put("divergenceMismatchSamples", mismatchSamples);
    root.put("monitorDropped", monitorDropped);
    root.put("monitorStale", monitorStale);
    root.put("monitorJudged", monitorJudged);
    root.put("loadStart", loadStart);
    root.put("loadEnd", loadEnd);
    root.put("cpus", cpus);
    root.put("off", percentiles(rows, Row::offNanos));
    root.put("adoption", percentiles(rows, Row::adoptionNanos));
    root.put("adoptionWithRedeemers", percentiles(filter(rows, true), Row::adoptionNanos));
    root.put("adoptionWithoutRedeemers", percentiles(filter(rows, false), Row::adoptionNanos));
    root.put("gateTotal", percentiles(rows, Row::gateNanos));
    root.put("phase1", percentiles(rows, Row::phase1Nanos));
    root.put("phase2", percentiles(rows, Row::phase2Nanos));
    root.put("reconstruct", percentiles(rows, Row::reconstructNanos));
    root.put("withRedeemers", percentiles(filter(rows, true), Row::gateNanos));
    root.put("withoutRedeemers", percentiles(filter(rows, false), Row::gateNanos));
    root.put("phase2WithRedeemers", percentiles(filter(rows, true), Row::phase2Nanos));
    root.put("worst10", worst(rows, 10));
    root.put("warmupGate", percentiles(warmupRows, Row::gateNanos));
    write(out, root);
    LOG.log(
        System.Logger.Level.INFO,
        "wrote " + out + " measured " + rows.size() + " load " + loadStart + " -> " + loadEnd);
    return rows.isEmpty() ? 2 : 0;
  }

  /**
   * The network's k for the harness's {@code --network preview|preprod|mainnet} (K-KPARAM; see
   * {@link SecurityParam#published}), since the harness runs off chunk files, not a genesis. Falls
   * back to mainnet's k for any other magic, so an unrecognised network is never under-bounded.
   */
  private static int resolveSecurityParamK(String network) {
    return SecurityParam.published(NetworkTarget.resolve(network).magic())
        .orElse(ConsensusConstants.MAINNET_SECURITY_PARAM_K);
  }

  /**
   * WS33 stale-pin review: the default {@link #measure} times each block with {@link #timeOne},
   * which calls {@link MultiPeerBranchLedgerGate#awaitMonitor} — draining the queue — before
   * adopting the next block. That can never build a backlog, so it cannot exercise the scenario the
   * review asked about: a follow thread that races ahead of the worker across a settled-store flush
   * (see {@code SnapshotUtxoLsm.noteFlush}, called from every {@code flushEvery}-block settle fold
   * — {@code SnapshotUtxoLsm.applyDiff}). This mode reproduces the real, unthrottled {@code
   * ChainDbReorgExecutor} hand-off instead: capture the parent pin, adopt, enqueue — one block at a
   * time, with NO wait in between — and drains only once, after the whole window has been adopted.
   * {@code monitorJudged}/{@code monitorStale}/{@code monitorDropped} are read off the gate
   * afterward, exactly as production would expose them.
   */
  private static int followAtTip(
      Path snapshot,
      Path chunks,
      String network,
      Path out,
      Path work,
      Integer fromChunk,
      Integer toChunk,
      int maxBlocks)
      throws IOException {
    Path ledgerDir = ledgerDir(snapshot);
    byte[] stateBytes = Files.readAllBytes(ledgerDir.resolve("state"));
    Path tables = ledgerDir.resolve("tables");
    LedgerPoint point = SnapshotLoader.loadChainPoint(stateBytes);
    if (point == null) {
      throw new IllegalArgumentException("snapshot has no chain point: " + ledgerDir);
    }
    EpochSchedule epochs = EpochSchedule.forNetwork(network);
    int networkId = NetworkTarget.resolve(network).magic() == 764824073L ? 1 : 0;
    int securityParamK = resolveSecurityParamK(network);
    ProtocolParams pparams = SnapshotLoader.loadProtocolParams(stateBytes);
    List<Path> files = chunkFiles(chunks);
    double loadStart = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
    int cpus = Runtime.getRuntime().availableProcessors();
    LOG.log(
        System.Logger.Level.INFO,
        "follow-at-tip snapshot slot "
            + point.slot()
            + " network "
            + network
            + " k "
            + securityParamK
            + " chunks "
            + files.size()
            + " load "
            + loadStart
            + " cpus "
            + cpus);

    Files.createDirectories(work);
    Path chainTmp = Files.createTempDirectory(work, "chain-");
    long foldedBefore = 0;
    long measured = 0;
    boolean started = false;
    boolean stop = false;
    boolean drained;
    long queueBlockBudget;
    long monitorJudged;
    long monitorStale;
    long monitorDropped;
    long adoptWallNanos;
    try (MonitoredRuleSoakMain.TablesBase tablesBase =
            MonitoredRuleSoakMain.openTablesBase(work, tables, networkId, point, tablesFactory());
        ChainDb chainDb = new ChainDb(new ImmutableDb(chainTmp.resolve("immutable")), 2160)) {
      var utxo = tablesBase.live();
      LedgerStateTracker ledger =
          SnapshotLedgerStateFactory.build(
              stateBytes,
              utxo,
              network,
              true,
              Optional.<SnapshotLedgerStateFactory.GenesisBootstrap>empty(),
              Optional.<LedgerCheckpointResume.Validated>empty(),
              20L,
              MAX_LOVELACE,
              FORWARD_UNDO);
      if (ledger == null) {
        throw new IllegalStateException("snapshot did not produce a ledger-state tracker");
      }
      // V3CM: the validator is built BEFORE the governance and handed to it, as the node's is
      // (LedgerStage/ValidationStage), so it follows the parameters each boundary enacts and the
      // served protocol major. A governance tracker alone enacts nothing: every block past the
      // snapshot's epoch was judged under the snapshot's array and major.
      BlockValidator validator = new BlockValidator(utxo.liveView(), pparams, networkId, false);
      validator.setSlotTime(SlotTime.forNetwork(network));
      validator.setEpochOfSlot(epochs::epochOf);
      validator.setTreasury(ledger::treasuryInEpoch);
      validator.setRewardAccounts(ledger);
      validator.setRewardHistory(ledger::lookupAt);
      validator.setRewardHistoryClock(ledger::historyPinStale);
      ReplayGovernance.Wiring governed =
          ReplayGovernance.snapshotBoot(
              stateBytes, utxo, chainDb, network, point, ledger, validator);
      GovernanceTracker governance = governed.governance();
      validator.setDRepDelegations(
          staker -> governance.delegationState().delegationOf(staker).isPresent());
      validator.setDrepStateSource(governance::delegationState);
      validator.setGovStateSource(governance::govState);
      if (utxo instanceof SnapshotUtxoLsm lsm) {
        validator.setParentUtxoPin(lsm::pinnedLiveView);
        validator.setParentPinClock(lsm::parentPinStale);
      }
      MultiPeerBranchLedgerGate gate =
          MultiPeerBranchLedgerGate.configure(
              validator, MultiPeerBranchLedgerGate.Mode.MONITOR, false, null, securityParamK);
      if (gate == null) {
        throw new IllegalStateException("MONITOR gate did not install");
      }
      BlockSink sink = governed.sink(); // the follower's composition, enactors included
      byte[] pointHash = point.hash();

      long start = System.nanoTime();
      for (Path file : files) {
        if (stop) {
          break;
        }
        int number = chunkNumber(file);
        boolean inWindow =
            (fromChunk == null || number >= fromChunk) && (toChunk == null || number <= toChunk);
        if (toChunk != null && number > toChunk && started) {
          break;
        }
        byte[] bytes = Files.readAllBytes(file);
        for (ImmutableChunk.Block block : ImmutableChunk.blocks(bytes)) {
          BlockView view = BlockView.decode(block.raw());
          if (!view.isConway() && !view.isDijkstra()) {
            if (started) {
              throw new IllegalStateException(
                  "non-Conway block after the snapshot point in " + file.getFileName());
            }
            continue;
          }
          byte[] hash = view.headerHash();
          if (!started) {
            if (Arrays.equals(hash, pointHash)) {
              continue;
            }
            if (!Arrays.equals(view.header().prevHash(), pointHash)) {
              continue;
            }
            started = true;
          }
          if (!inWindow) {
            adopt(chainDb, sink, view);
            foldedBefore++;
            if (foldedBefore % 2000 == 0) {
              LOG.log(System.Logger.Level.INFO, "folded " + foldedBefore + " before the window");
            }
            continue;
          }
          if (maxBlocks > 0 && measured >= maxBlocks) {
            stop = true;
            break;
          }
          // The real production hand-off (ChainDbReorgExecutor): pin the parent, adopt, enqueue.
          // No synchronous judge (MONITOR never calls one on this thread) and no wait — the follow
          // thread must never block on the worker, so neither does this loop.
          LedgerPoint parent = ledger.appliedPoint().orElse(point);
          ReorgCoordinator.ForkBlock fork = fork(view, block.raw());
          Object handoff = gate.captureForMonitor(parent, true, List.of(fork));
          adopt(chainDb, sink, view);
          gate.enqueueMonitor(handoff);
          measured++;
          if (measured % 100 == 0) {
            LOG.log(System.Logger.Level.INFO, "follow-at-tip adopted " + measured);
          }
        }
      }
      adoptWallNanos = System.nanoTime() - start;
      try {
        drained = gate.awaitMonitor(Duration.ofMinutes(10));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        drained = false;
      }
      queueBlockBudget = gate.monitorQueueBlockBudget();
      monitorJudged = gate.monitorJudged();
      monitorStale = gate.monitorStale();
      monitorDropped = gate.monitorDropped();
      gate.close();
    } finally {
      deleteRecursively(chainTmp);
    }

    double loadEnd = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
    Map<String, Object> root = new LinkedHashMap<>();
    root.put("mode", "follow-at-tip");
    root.put("network", network);
    root.put("securityParamK", securityParamK);
    root.put("queueBlockBudget", queueBlockBudget);
    root.put("snapshotSlot", point.slot());
    root.put("fromChunk", fromChunk);
    root.put("toChunk", toChunk);
    root.put("foldedBeforeWindow", foldedBefore);
    root.put("measuredBlocks", measured);
    root.put("drainedWithinTimeout", drained);
    root.put("monitorJudged", monitorJudged);
    root.put("monitorStale", monitorStale);
    root.put("monitorDropped", monitorDropped);
    root.put("adoptWallMs", Math.round(adoptWallNanos / 1_000.0) / 1_000.0);
    root.put("loadStart", loadStart);
    root.put("loadEnd", loadEnd);
    root.put("cpus", cpus);
    write(out, root);
    LOG.log(
        System.Logger.Level.INFO,
        "wrote "
            + out
            + " follow-at-tip measured "
            + measured
            + " judged "
            + monitorJudged
            + " stale "
            + monitorStale
            + " dropped "
            + monitorDropped
            + " drained "
            + drained
            + " load "
            + loadStart
            + " -> "
            + loadEnd);
    return measured == 0 ? 2 : 0;
  }

  private static Row timeOne(
      MultiPeerBranchLedgerGate gate,
      MultiPeerGateTiming timing,
      ChainDb chainDb,
      BlockSink sink,
      BlockView view,
      byte[] raw,
      LedgerPoint parent,
      ConcurrentLinkedQueue<ChainDbReorgExecutor.BranchLedgerValidator.Verdict> asyncVerdicts) {
    ReorgCoordinator.ForkBlock fork = fork(view, raw);
    long off = timeOffBranch();
    // Synchronous verdict against the live tip, before it moves. Not part of adoption time.
    int before = timing.blockCount();
    var sync = gate.validate(true, List.of(fork));
    boolean unavailable =
        sync.decision() == ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE;
    int mid = timing.blockCount();
    long gateAtMid = timing.gateTotalNanos();
    long reconAtMid = timing.reconstructNanos();
    long phase1AtMid = timing.phase1Nanos();
    long phase2AtMid = timing.phase2Nanos();
    int redeemers = 0;
    if (mid > before) {
      redeemers = timing.blockAt(mid - 1).redeemers();
    }
    long captureStart = System.nanoTime();
    Object handoff = gate.captureForMonitor(parent, true, List.of(fork));
    long captureNanos = System.nanoTime() - captureStart;
    adopt(chainDb, sink, view);
    long enqueueStart = System.nanoTime();
    gate.enqueueMonitor(handoff);
    long adoptionNanos = captureNanos + (System.nanoTime() - enqueueStart);
    boolean drained = false;
    try {
      drained = gate.awaitMonitor(Duration.ofMinutes(5));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
    var async = asyncVerdicts.poll();
    boolean matched =
        drained
            && async != null
            && async.decision() == sync.decision()
            && async.detail().equals(sync.detail());
    if (timing.blockCount() > mid) {
      redeemers = timing.blockAt(timing.blockCount() - 1).redeemers();
    }
    return new Row(
        view.header().slot(),
        redeemers,
        off,
        adoptionNanos,
        timing.gateTotalNanos() - gateAtMid,
        timing.phase1Nanos() - phase1AtMid,
        timing.phase2Nanos() - phase2AtMid,
        timing.reconstructNanos() - reconAtMid,
        unavailable,
        matched);
  }

  /**
   * The production OFF path: the executor reads a null gate and does not call {@code validate}. The
   * holder cell stays null. The load is real, so the null check is not a compile-time constant.
   */
  private static long timeOffBranch() {
    ChainDbReorgExecutor.BranchLedgerValidator ledgerGate = OFF_HOLDER[0];
    long started = System.nanoTime();
    if (ledgerGate != null) {
      ledgerGate.validate(true, List.of());
    }
    return System.nanoTime() - started;
  }

  private static final ChainDbReorgExecutor.BranchLedgerValidator[] OFF_HOLDER =
      new ChainDbReorgExecutor.BranchLedgerValidator[1];

  private static void adopt(ChainDb chainDb, BlockSink sink, BlockView view) {
    ConwayBlockBody body = ConwayShapedBody.of(view, false);
    NodeFollower.adoptDecodedBlock(
        chainDb,
        sink,
        null,
        null,
        view.headerCbor(),
        new NodeFollower.DecodedBlock(view, body),
        StageTimer.NOOP);
  }

  private static ReorgCoordinator.ForkBlock fork(BlockView view, byte[] raw) {
    BlockHeader header = view.header();
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            header.rawHeader(),
            raw),
        new LedgerPoint(header.slot(), header.headerHash()),
        raw);
  }

  private record Row(
      long slot,
      int redeemers,
      long offNanos,
      long adoptionNanos,
      long gateNanos,
      long phase1Nanos,
      long phase2Nanos,
      long reconstructNanos,
      boolean unavailable,
      boolean matched) {}

  private interface Nanos {
    long of(Row row);
  }

  private static List<Row> filter(List<Row> rows, boolean withRedeemers) {
    List<Row> out = new ArrayList<>();
    for (Row row : rows) {
      if ((row.redeemers > 0) == withRedeemers) {
        out.add(row);
      }
    }
    return out;
  }

  private static Map<String, Object> percentiles(List<Row> rows, Nanos pick) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("n", rows.size());
    if (rows.isEmpty()) {
      return out;
    }
    long[] values = new long[rows.size()];
    long sum = 0L;
    for (int i = 0; i < rows.size(); i++) {
      values[i] = pick.of(rows.get(i));
      sum += values[i];
    }
    Arrays.sort(values);
    out.put("p50Ms", ms(values[rank(values.length, 0.50)]));
    out.put("p90Ms", ms(values[rank(values.length, 0.90)]));
    out.put("p99Ms", ms(values[rank(values.length, 0.99)]));
    out.put("maxMs", ms(values[values.length - 1]));
    out.put("meanMs", ms(sum / values.length));
    return out;
  }

  private static int rank(int n, double p) {
    int index = (int) Math.ceil(p * n) - 1;
    if (index < 0) {
      return 0;
    }
    return Math.min(index, n - 1);
  }

  private static double ms(long nanos) {
    return Math.round(nanos / 1_000.0) / 1_000.0;
  }

  private static List<Object> worst(List<Row> rows, int limit) {
    List<Row> ordered = new ArrayList<>(rows);
    ordered.sort(Comparator.comparingLong(Row::adoptionNanos).reversed());
    List<Object> out = new ArrayList<>();
    int n = Math.min(limit, ordered.size());
    for (int i = 0; i < n; i++) {
      Row row = ordered.get(i);
      Map<String, Object> one = new LinkedHashMap<>();
      one.put("slot", row.slot);
      one.put("redeemers", row.redeemers);
      one.put("adoptionMs", ms(row.adoptionNanos));
      one.put("matched", row.matched);
      one.put("gateMs", ms(row.gateNanos));
      one.put("phase1Ms", ms(row.phase1Nanos));
      one.put("phase2Ms", ms(row.phase2Nanos));
      one.put("reconstructMs", ms(row.reconstructNanos));
      one.put("offMs", ms(row.offNanos));
      out.add(one);
    }
    return out;
  }

  private static void write(Path out, Map<String, Object> root) throws IOException {
    if (out.getParent() != null) {
      Files.createDirectories(out.getParent());
    }
    Files.writeString(out, Json.write(root) + "\n");
  }

  /** The protocol major the replay's governance serves now, or {@code fallback} if unreadable. */
  private static int servedMajor(ReplayGovernance.Wiring governed, int fallback) {
    try {
      return (int) Enact.protocolVersionOf(governed.served().protocolParametersCbor()).major();
    } catch (RuntimeException unreadable) {
      return fallback;
    }
  }

  private static int enactedMajor(byte[] stateBytes) {
    try {
      return (int) Enact.protocolVersionOf(SnapshotLoader.rawProtocolParams(stateBytes)).major();
    } catch (RuntimeException noVersion) {
      LOG.log(
          System.Logger.Level.WARNING,
          "snapshot protocol version unreadable, using the compiled-in major: " + noVersion);
      return com.zw3rk.bean.ledger.conway.Phase2Validator.DEFAULT_PROTOCOL_MAJOR;
    }
  }

  private static Path ledgerDir(Path snapshot) throws IOException {
    return CatchUpParityMain.ledgerDir(snapshot);
  }

  static List<Path> chunkFiles(Path dir) throws IOException {
    try (var stream = Files.list(dir)) {
      List<Path> files =
          stream
              .filter(path -> ParityBlocks.isChunkName(path.getFileName().toString())) // AD37
              .sorted(Comparator.comparingInt(MultiPeerGateLatencyMain::chunkNumber))
              .toList();
      if (files.isEmpty()) {
        throw new IllegalArgumentException("no .chunk files in " + dir);
      }
      return files;
    }
  }

  private static int chunkNumber(Path path) {
    String name = path.getFileName().toString();
    return Integer.parseInt(name.substring(0, name.length() - ".chunk".length()));
  }

  private static SnapshotUtxoStores.RawBaseFactory tablesFactory() {
    return new SnapshotUtxoStores.RawBaseFactory() {
      @Override
      public RawUtxoStore fromTables(Path tablesFile, int id, Path dir) throws IOException {
        return RawUtxoBootstrap.fromTables(tablesFile, id, dir);
      }

      @Override
      public RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path dir) {
        throw new UnsupportedOperationException("gate latency is tables-backed");
      }
    };
  }

  private static void deleteRecursively(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var paths = Files.walk(dir)) {
      paths
          .sorted((a, b) -> b.getNameCount() - a.getNameCount())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  // best-effort temp cleanup
                }
              });
    } catch (IOException ignored) {
      // best-effort temp cleanup
    }
  }
}
