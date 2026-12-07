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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.NetworkTarget;
import com.zw3rk.bean.node.NodeFollower;
import com.zw3rk.bean.node.ReplayGovernance;
import com.zw3rk.bean.node.localclient.RawUtxoBootstrap;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Replay settled immutable chunks through the production {@link BlockValidator} path and report
 * every monitored rule in count mode.
 *
 * <p>Reuses the snapshot UTxO bootstrap from {@link ReplayBenchmarkMain} and the same {@link
 * NodeFollower#adoptDecodedBlock} the benchmark drives. Treasury and DRep delegation come from a
 * snapshot-seeded {@link LedgerStateTracker} and {@link GovernanceTracker}, folded as the sink
 * after each check, which is the order the follower uses. The governance tracker and the RATIFY
 * monitor are the snapshot boot's own ({@link ReplayGovernance}), so each boundary returns the
 * deposits the follower returns (WS45). No {@code *.blockEnforce} flag is set. This process turns
 * script-plan <em>counting</em> on when the operator did not already; that flag does not reject.
 *
 * <pre>
 *   --snapshot &lt;dir&gt;   ledger directory (state + tables), or an ancillary extract
 *   --chunks &lt;dir&gt;     immutable {@code NNNNN.chunk} files, in chain order by file number
 *   --network &lt;name&gt;   preview | preprod | mainnet
 *   --out &lt;file&gt;       JSON report
 *   --work &lt;dir&gt;       optional UTxO cache (a legacy utxo.idx pair is rebuilt, not reopened)
 *   --sigma-out &lt;file&gt; optional per-boundary sigma dump ({@link SigmaOracleCapture})
 *   --sigma-watch &lt;file&gt; optional credentials ({@code key:<hex>} / {@code script:<hex>}, one
 *                       per line) whose credit and balance each sigma row records
 *   --csd-vector &lt;file&gt; optional published CardanoStakeDistribution(E) ({@code
 *                       csd-E-stake-distribution.json}): when the replay crosses the boundary into
 *                       E+1, bean's mark and its Mithril root are asserted against it (H1, {@link
 *                       CsdBoundaryCheck}); a mismatch makes the soak exit 1
 *   --csd-root &lt;hex&gt;    optional certificate root the vector's root must also equal
 * </pre>
 */
public final class MonitoredRuleSoakMain {

  private static final System.Logger LOG = System.getLogger(MonitoredRuleSoakMain.class.getName());
  private static final long MAX_LOVELACE = 45_000_000_000_000_000L;
  private static final int FORWARD_UNDO = 8;

  private MonitoredRuleSoakMain() {}

  public static void main(String[] args) throws Exception {
    Path snapshot = null;
    Path chunks = null;
    Path out = null;
    Path work = null;
    Path sigmaOut = null;
    Path sigmaWatch = null;
    Path csdVector = null;
    String csdRoot = null;
    String network = "preview";
    CliArgs.requirePairs(args);
    for (int i = 0; i + 1 < args.length; i += 2) {
      switch (args[i]) {
        case "--snapshot" -> snapshot = Path.of(args[i + 1]);
        case "--chunks" -> chunks = Path.of(args[i + 1]);
        case "--out" -> out = Path.of(args[i + 1]);
        case "--work" -> work = Path.of(args[i + 1]);
        case "--network" -> network = args[i + 1];
        case "--sigma-out" -> sigmaOut = Path.of(args[i + 1]);
        case "--sigma-watch" -> sigmaWatch = Path.of(args[i + 1]);
        case "--csd-vector" -> csdVector = Path.of(args[i + 1]);
        case "--csd-root" -> csdRoot = args[i + 1];
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (snapshot == null || chunks == null || out == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "usage: monitoredSoak --snapshot <dir> --chunks <dir> --network <net> --out <report.json>"
              + " [--work <dir>] [--sigma-out <sigma.json>] [--sigma-watch <credentials>]"
              + " [--csd-vector <csd-E.json> [--csd-root <hex>]]");
      System.exit(2);
      return;
    }
    // Count mode for this soak process only. Absent means off everywhere else, including the node.
    if (System.getProperty(ScriptPurposePlan.COUNT_PROPERTY) == null) {
      System.setProperty(ScriptPurposePlan.COUNT_PROPERTY, "true");
    }
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();
    List<Credential> watch = sigmaWatch == null ? List.of() : watchList(sigmaWatch);
    int code = run(snapshot, chunks, network, out, work, sigmaOut, watch, csdVector, csdRoot);
    System.exit(code);
  }

  static int run(Path snapshot, Path chunks, String network, Path out, Path work)
      throws IOException {
    return run(snapshot, chunks, network, out, work, null);
  }

  static int run(Path snapshot, Path chunks, String network, Path out, Path work, Path sigmaOut)
      throws IOException {
    return run(snapshot, chunks, network, out, work, sigmaOut, List.of());
  }

  /** The {@code --sigma-watch} file: one credential per line, blank lines and {@code #} skipped. */
  static List<Credential> watchList(Path file) throws IOException {
    List<Credential> watch = new ArrayList<>();
    for (String line : Files.readAllLines(file)) {
      if (!line.isBlank() && !line.strip().startsWith("#")) {
        watch.add(SigmaOracleCapture.parseCredential(line));
      }
    }
    return watch;
  }

  static int run(
      Path snapshot,
      Path chunks,
      String network,
      Path out,
      Path work,
      Path sigmaOut,
      List<Credential> sigmaWatch)
      throws IOException {
    return run(snapshot, chunks, network, out, work, sigmaOut, sigmaWatch, null, null);
  }

  static int run(
      Path snapshot,
      Path chunks,
      String network,
      Path out,
      Path work,
      Path sigmaOut,
      List<Credential> sigmaWatch,
      Path csdVector,
      String csdRoot)
      throws IOException {
    Path ledgerDir = ledgerDir(snapshot);
    byte[] stateBytes = Files.readAllBytes(ledgerDir.resolve("state"));
    Path tables = ledgerDir.resolve("tables");
    LedgerPoint point = SnapshotLoader.loadChainPoint(stateBytes);
    if (point == null) {
      throw new IllegalArgumentException("snapshot has no chain point: " + ledgerDir);
    }
    EpochSchedule epochs = EpochSchedule.forNetwork(network);
    long epochLength = epochs.shelleyEpochLength();
    int networkId = NetworkTarget.resolve(network).magic() == 764824073L ? 1 : 0;
    ProtocolParams pparams = SnapshotLoader.loadProtocolParams(stateBytes);
    int major = enactedMajor(stateBytes);

    boolean deleteWork = work == null;
    Path workDir = work != null ? work : Files.createTempDirectory("monitored-soak");
    Files.createDirectories(workDir);
    List<Path> chunkFiles = chunkFiles(chunks);

    LOG.log(
        System.Logger.Level.INFO,
        "soak snapshot slot "
            + point.slot()
            + " epoch "
            + epochs.epochOf(point.slot())
            + " major "
            + major
            + " chunks "
            + chunkFiles.size());

    Path chainTmp = Files.createTempDirectory(workDir, "chain-");
    try (TablesBase tablesBase =
            openTablesBase(workDir, tables, networkId, point, tablesFactory());
        ChainDb chainDb = new ChainDb(new ImmutableDb(chainTmp.resolve("immutable")), 2160)) {
      LiveUtxo utxo = tablesBase.live();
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
      // The snapshot's pending treasury donation (utxosDonation): the donating transactions are in
      // blocks before the snapshot point, which the soak does not fold. The node seeds it at boot
      // (FullNodeMain.seedSnapshotDonation); without it the soak's treasury stays short by that
      // amount from the first boundary on and every current_treasury_value tx reads as a
      // ConwayTreasuryValueMismatch (preprod epoch 318 snapshot: 11,000,000 lovelace).
      ledger
          .ledgerState()
          .seedPendingTreasuryDonation(SnapshotGovStateLoader.loadUtxosDonation(stateBytes));
      SigmaOracleCapture.Recorder sigma = null;
      if (sigmaOut != null) {
        sigma = new SigmaOracleCapture.Recorder(ledger);
        sigma.watchCredentials(sigmaWatch);
      }
      // H1 on the soak cadence: assert the mark at the boundary a supplied CSD vector is for.
      CsdBoundaryCheck csdCheck =
          csdVector == null ? null : CsdBoundaryCheck.load(csdVector, csdRoot, ledger);
      if (sigma != null || csdCheck != null) {
        LedgerStateTracker.EpochBoundaryObserver first = sigma;
        LedgerStateTracker.EpochBoundaryObserver second = csdCheck;
        ledger.setEpochBoundaryObserver(
            (entered, slot, update) -> {
              if (first != null) {
                first.onBoundary(entered, slot, update);
              }
              if (second != null) {
                second.onBoundary(entered, slot, update);
              }
            });
      }
      // WS44: the production shape — the UTxO slot records each phase-2-invalid transaction's
      // forfeited collateral (resolved in the UTxO at the parent) and σ reads it for the block.
      com.zw3rk.bean.storage.CollateralFeeStore collateralFees =
          com.zw3rk.bean.storage.CollateralFeeStore.inMemory();
      // V3CM: the validator exists BEFORE the governance, which then keeps it current as the node's
      // is kept (LedgerStage/ValidationStage): the parameters each boundary enacts, the snapshot's
      // decided next epoch, the frozen pulser for the epoch a crossing block enters, and the served
      // protocol major (GovernanceBoot.wireServedProtocolMajor). Built after, it judged every epoch
      // under the snapshot's array and the snapshot's major: from preview's epoch-736 PlutusV3
      // cost-model growth (251 -> 297 values) on, every V3 language view hashed the stale vector.
      BlockValidator validator = new BlockValidator(utxo.liveView(), pparams, networkId, false);
      validator.setSlotTime(SlotTime.forNetwork(network));
      validator.setEpochOfSlot(epochs::epochOf);
      validator.setTreasury(ledger::treasuryInEpoch);
      validator.setRewardAccounts(ledger);
      // SOAK-WIRE (PLAN 4/6.7): the production targeted cert-state source
      // (StatefulValidationWiring wires the same method). Without it the NDC-4 DELEG/POOL block
      // rules read no state, report judged == 0 and a vacuous pass. Wiring it also lets the
      // earlier cert-state rules judge, as they do on the node.
      validator.setValidationCertStateSource(ledger::certStateForValidation);
      // SOAK-WIRE: the live VRF-key-hash ownership source (StatefulValidationWiring wires the same
      // method). Without it POOL_VRF_DUPLICATE is inert and reports judged == 0, a vacuous pass.
      validator.setPoolVrfKeyHashSource(ledger::poolVrfKeyHashOwner);
      // SOAK-WIRE: the live BLS-key ownership source (StatefulValidationWiring wires the same
      // method). Without it POOL_BLS_DUPLICATE is inert and reports judged == 0 — and a
      // canonicalisation perf regression in the duplicate rule would be invisible.
      validator.setPoolBlsKeyHashSource(ledger.poolBlsKeyHashSource());
      // SOAK-WIRE (FS-J2): the ticked ledger StatefulValidationWiring wires. Without it
      // BlockValidator.legInStateEpoch is false for every leg, so setEnactedGovView(null) and
      // setHardForkBase(beforeBoundary()) reach the validator: GOV_PREV_ACTION's roots half and
      // GOV_GUARDRAILS judge nothing (judged == 0, a vacuous pass even in a window full of
      // proposals), and the first block of an epoch is judged before the boundary transition.
      validator.setTickedLedger(ledger);
      ReplayGovernance.Wiring governed =
          ReplayGovernance.snapshotBoot(
              stateBytes, utxo, chainDb, network, point, ledger, collateralFees, validator);
      GovernanceTracker governance = governed.governance();
      // SOAK-WIRE (NDC-4 committee): the committee view the node composes from the governance
      // tracker's hot keys and the RATIFY monitor's enacted committee, so COMMITTEE_CERTS and
      // COMMITTEE_VOTERS judge here as they do on the node. Null (no seed) leaves them silent.
      validator.setCommitteeSource(governed.committeeSource());
      validator.setDRepDelegations(
          staker -> governance.delegationState().delegationOf(staker).isPresent());
      validator.setGovStateSource(governance::govState);
      // The enacted roots and guardrails (GOV_PREV_ACTION roots half, GOV_GUARDRAILS) and the
      // hard-fork base are wired by the RATIFY monitor snapshotBoot built over this validator, with
      // the node's staleness test and boot relation (GovernanceBoot.buildRatifyMonitor).

      BlockSink sink = governed.sink();
      ReplayCursor cursor = replay(chainDb, sink, validator, chunkFiles, point.hash());
      Map<String, Object> report =
          report(
              network,
              point,
              epochs,
              epochLength,
              major,
              servedMajor(governed, major),
              cursor,
              validator);
      // WS44: whether σ folded every transaction (a missing collateral-fee record counts here),
      // and how many blocks carried a recorded forfeited collateral.
      report.put("sigmaFoldCensusDropped", ledger.sigmaFoldCensus().dropped());
      report.put("sigmaFoldCensusPartial", ledger.sigmaFoldCensus().partial());
      report.put("collateralFeeBlocks", collateralFees.blockCount());
      if (csdCheck != null) {
        report.put("csdH1", csdCheck.asserted() ? csdCheck.result() : "boundary not crossed");
        if (!csdCheck.asserted()) {
          LOG.log(
              System.Logger.Level.INFO,
              "H1 not asserted: the replay did not cross the boundary the CSD vector is for");
        }
      }
      if (out.getParent() != null) {
        Files.createDirectories(out.getParent());
      }
      Files.writeString(out, Json.write(report) + "\n");
      LOG.log(System.Logger.Level.INFO, "wrote " + out);
      if (sigma != null) {
        if (sigmaOut.getParent() != null) {
          Files.createDirectories(sigmaOut.getParent());
        }
        Files.writeString(sigmaOut, Json.write(sigma.document()) + "\n");
        LOG.log(
            System.Logger.Level.INFO, "wrote " + sigmaOut + " boundaries " + sigma.rows().size());
      }
      return cursor.started
              && cursor.slotSpan(point.slot()) >= epochLength
              && cursor.clean(validator)
              && (csdCheck == null || !csdCheck.failed())
          ? 0
          : 1;
    } finally {
      if (deleteWork) {
        deleteRecursively(workDir);
      } else {
        deleteRecursively(chainTmp);
      }
    }
  }

  /**
   * Open the snapshot UTxO through {@link SnapshotUtxoStores}, which is the production boot path. A
   * legacy {@code utxo.idx} pair (the pre-{@code tables-v2} store the soak used to reopen) does not
   * match {@code SOURCE_KIND_TABLES}, so it is rebuilt from {@code tables} and then deleted.
   */
  static TablesBase openTablesBase(
      Path workDir,
      Path tables,
      int networkId,
      LedgerPoint point,
      SnapshotUtxoStores.RawBaseFactory factory)
      throws IOException {
    // The raw base is the reusable cache (workDir/utxo); the LSM overlay and its resume checkpoint
    // are per-run state, so they live in a fresh directory that TablesBase deletes on close. A
    // later run against the same --work must never resume the UTxO at this run's flushed frontier
    // while replaying the snapshot's blocks again (ZD13).
    Path overlayDir = Files.createTempDirectory(workDir, "overlay-");
    try {
      return new TablesBase(
          SnapshotUtxoStores.build(
              overlayDir, workDir.resolve("utxo"), tables, networkId, null, point, point, factory),
          overlayDir);
    } catch (IOException | RuntimeException e) {
      deleteRecursively(overlayDir);
      throw e;
    }
  }

  private static SnapshotUtxoStores.RawBaseFactory tablesFactory() {
    return new SnapshotUtxoStores.RawBaseFactory() {
      @Override
      public RawUtxoStore fromTables(Path tablesFile, int id, Path dir) throws IOException {
        return RawUtxoBootstrap.fromTables(tablesFile, id, dir);
      }

      @Override
      public RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path dir) {
        throw new UnsupportedOperationException("monitored soak is tables-backed");
      }
    };
  }

  /** The production raw base and its live overlay. */
  static final class TablesBase implements AutoCloseable {
    private final SnapshotUtxoStores.Stores stores;
    private final Path overlayDir;

    private TablesBase(SnapshotUtxoStores.Stores stores, Path overlayDir) {
      this.stores = stores;
      this.overlayDir = overlayDir;
    }

    RawUtxoStore raw() {
      return stores.rawUtxo();
    }

    LiveUtxo live() {
      return stores.snapshotUtxo();
    }

    @Override
    public void close() {
      try {
        stores.close();
      } finally {
        deleteRecursively(overlayDir);
      }
    }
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

  private static ReplayCursor replay(
      ChainDb chainDb,
      BlockSink sink,
      BlockValidator validator,
      List<Path> chunkFiles,
      byte[] pointHash)
      throws IOException {
    ReplayCursor cursor = new ReplayCursor();
    for (Path chunk : chunkFiles) {
      byte[] bytes = Files.readAllBytes(chunk);
      for (ImmutableChunk.Block block : ImmutableChunk.blocks(bytes)) {
        BlockView view = BlockView.decode(block.raw());
        if (!view.isConway()) {
          if (cursor.started) {
            throw new IllegalStateException(
                "non-Conway block after the snapshot point in "
                    + chunk.getFileName()
                    + " era "
                    + view.eraIndex());
          }
          cursor.skippedNonConway++;
          continue;
        }
        byte[] hash = view.headerHash();
        if (!cursor.started) {
          if (Arrays.equals(hash, pointHash)) {
            cursor.sawSnapshotPoint = true;
            continue;
          }
          if (!Arrays.equals(view.header().prevHash(), pointHash)) {
            continue;
          }
          cursor.started = true;
          cursor.firstSlot = view.header().slot();
        }
        // D-BSIZE: the per-block body-size judge runs at the follow's fetch boundary
        // (NodeFollower.validateFetchedBlock), not inside adoptDecodedBlock, so the soak calls it
        // here; without it BLOCK_BODY_SIZE reports judged == 0, a vacuous pass.
        validator.judgeBlockBodySize(view, new Point(view.header().slot(), hash));
        ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
        NodeFollower.adoptDecodedBlock(
            chainDb,
            sink,
            null,
            validator,
            view.headerCbor(),
            new NodeFollower.DecodedBlock(view, body),
            StageTimer.NOOP);
        cursor.blocks++;
        cursor.lastSlot = view.header().slot();
        if (cursor.blocks % 500 == 0) {
          LOG.log(
              System.Logger.Level.INFO,
              "soak blocks " + cursor.blocks + " slot " + cursor.lastSlot);
        }
      }
    }
    return cursor;
  }

  private static Map<String, Object> report(
      String network,
      LedgerPoint point,
      EpochSchedule epochs,
      long epochLength,
      int snapshotMajor,
      int enactedMajor,
      ReplayCursor cursor,
      BlockValidator validator) {
    Map<String, Object> root = new LinkedHashMap<>();
    root.put("network", network);
    root.put("snapshotSlot", point.slot());
    root.put("snapshotEpoch", epochs.epochOf(point.slot()));
    root.put("snapshotHash", HexFormat.of().formatHex(point.hash()));
    root.put("snapshotProtocolMajor", snapshotMajor);
    root.put("enactedProtocolMajor", enactedMajor); // served at the end of the replay
    root.put("epochLength", epochLength);
    root.put("firstSlot", cursor.firstSlot);
    root.put("lastSlot", cursor.lastSlot);
    root.put("slotSpanAfterSnapshot", cursor.slotSpan(point.slot()));
    root.put("coversFullEpoch", cursor.slotSpan(point.slot()) >= epochLength);
    root.put("sawSnapshotPoint", cursor.sawSnapshotPoint);
    root.put("blocks", cursor.blocks);
    root.put("transactions", validator.transactionsChecked());
    root.put("skippedNonConway", cursor.skippedNonConway);
    root.put("phase1Divergences", validator.phase1DivergenceCount());
    root.put("scriptPlanCount", ScriptPurposePlan.countConfigured());
    List<Object> rules = new ArrayList<>();
    for (MonitoredRule rule : MonitoredRule.values()) {
      if (rule == MonitoredRule.LEIOS_CERT_CROSS_EPOCH) {
        rules.add(
            ruleRow(
                rule.name(),
                "header",
                0,
                0,
                java.util.List.of(
                    "not judged by this ledger soak; HeaderMonitor.leiosCertCrossEpochCount"
                        + " and PeerHeaderValidator.leiosCertCrossEpochObservations, published as"
                        + " bean_leios_cert_cross_epoch_total")));
        continue;
      }
      rules.add(
          ruleRow(
              rule.name(),
              rule == MonitoredRule.REF_SCRIPT_BLOCK_CAP ? "block" : "transaction",
              validator.monitoredJudged(rule),
              validator.monitoredDivergenceCount(rule),
              validator.monitoredDivergenceDetails(rule)));
    }
    rules.add(
        ruleRow(
            "SCRIPT_INTEGRITY",
            "transaction",
            validator.scriptIntegrityJudged(),
            validator.scriptIntegrityDivergenceCount(),
            validator.scriptIntegrityDivergenceDetails()));
    rules.add(
        ruleRow(
            "SCRIPT_PLAN",
            "transaction",
            validator.scriptPlanJudged(),
            validator.scriptPlanDivergenceCount(),
            validator.scriptPlanDivergenceDetails()));
    root.put("rules", rules);
    return root;
  }

  private static Map<String, Object> ruleRow(
      String name, String unit, long judged, long divergences, List<String> details) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("rule", name);
    row.put("unit", unit);
    row.put("judged", judged);
    row.put("divergences", divergences);
    row.put("details", details);
    return row;
  }

  private static Path ledgerDir(Path snapshot) throws IOException {
    return CatchUpParityMain.ledgerDir(snapshot);
  }

  static List<Path> chunkFiles(Path dir) throws IOException {
    try (var stream = Files.list(dir)) {
      List<Path> files =
          stream
              .filter(path -> ParityBlocks.isChunkName(path.getFileName().toString())) // AD37
              .sorted(Comparator.comparingInt(MonitoredRuleSoakMain::chunkNumber))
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

  private static final class ReplayCursor {
    boolean started;
    boolean sawSnapshotPoint;
    long blocks;
    long skippedNonConway;
    long firstSlot = -1;
    long lastSlot = -1;

    long slotSpan(long snapshotSlot) {
      return lastSlot < 0 ? 0 : lastSlot - snapshotSlot;
    }

    boolean clean(BlockValidator validator) {
      if (!started) {
        return false;
      }
      for (MonitoredRule rule : MonitoredRule.values()) {
        if (validator.monitoredDivergenceCount(rule) != 0) {
          return false;
        }
      }
      return validator.scriptIntegrityDivergenceCount() == 0
          && validator.scriptPlanDivergenceCount() == 0
          && validator.phase1DivergenceCount() == 0;
    }
  }
}
