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
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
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
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * HC21 Phase A measurement: what retaining queryable ledger states for the last k blocks would cost
 * on real data. Offline, no network. It boots the soak's production composition from a snapshot
 * (the same set-up as {@link MonitoredRuleSoakMain}), replays the chunks after it, and records:
 *
 * <ul>
 *   <li>the retained heap of the non-UTxO ledger state, the undo journal, the governance tracker
 *       and its delta history, per top-level field (a reflective graph walk, sizes estimated from
 *       the compressed-oops layout: 12-byte header, 4-byte references, 8-byte alignment);
 *   <li>per block: the fold time, the size of the block's undo frame (inverse closures, typed
 *       first-touch priors) and of the governance delta;
 *   <li>at the end, the cost of answering at a point d blocks back under each option: a
 *       non-mutating delta reconstruction ({@code govStateAt}, {@code lookupAt}), a mutating undo
 *       ({@code rollbackTo}), an anchor restore (checkpoint encode/decode/restore) plus the
 *       recorded forward fold time, and a full state copy ({@code snapshot()}).
 * </ul>
 *
 * <p>Diagnostic only: nothing in the node calls this. Run it with {@code gradle
 * :node-app:kStateMeasure -PkStateArgs="..."}; {@code -PkStateJava=<java>} picks the JVM.
 */
public final class KStateMeasureMain {

  private static final System.Logger LOG = System.getLogger(KStateMeasureMain.class.getName());
  private static final long MAX_LOVELACE = 45_000_000_000_000_000L;

  private KStateMeasureMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opt = new LinkedHashMap<>();
    CliArgs.requirePairs(args);
    for (int i = 0; i + 1 < args.length; i += 2) {
      opt.put(args[i], args[i + 1]);
    }
    Path snapshot = Path.of(required(opt, "--snapshot"));
    Path chunks = Path.of(required(opt, "--chunks"));
    Path out = Path.of(required(opt, "--out"));
    Path work = Path.of(required(opt, "--work"));
    String network = opt.getOrDefault("--network", "preview");
    int journalK = Integer.parseInt(opt.getOrDefault("--journal-k", "2160"));
    long maxBlocks = Long.parseLong(opt.getOrDefault("--blocks", "6000"));
    long sampleEvery = Long.parseLong(opt.getOrDefault("--sample", "1000"));
    boolean typedPriors = onOff(opt, "--typed-priors", true);
    boolean light = onOff(opt, "--light", false);
    int pins = Integer.parseInt(opt.getOrDefault("--pins", "0"));
    int sessions = Integer.parseInt(opt.getOrDefault("--sessions", "0"));
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();
    run(
        snapshot,
        chunks,
        network,
        out,
        work,
        journalK,
        maxBlocks,
        sampleEvery,
        typedPriors,
        light,
        pins,
        sessions);
    System.exit(0);
  }

  private static boolean onOff(Map<String, String> opt, String key, boolean dflt) {
    String v = opt.get(key);
    if (v == null) {
      return dflt;
    }
    return switch (v) {
      case "on" -> true;
      case "off" -> false;
      default -> throw new IllegalArgumentException(key + " takes on or off, not " + v);
    };
  }

  private static String required(Map<String, String> opt, String key) {
    String v = opt.get(key);
    if (v == null) {
      throw new IllegalArgumentException(
          "usage: kStateMeasure --snapshot <dir> --chunks <dir> --network <net> --out <prefix>"
              + " --work <dir> [--journal-k 2160] [--blocks 6000] [--sample 1000]"
              + " [--typed-priors on|off] [--light on|off] [--pins N] [--sessions N]; missing "
              + key);
    }
    return v;
  }

  static void run(
      Path snapshot,
      Path chunks,
      String network,
      Path out,
      Path work,
      int journalK,
      long maxBlocks,
      long sampleEvery,
      boolean typedPriors,
      boolean light,
      int pins,
      int sessions)
      throws Exception {
    Path ledgerDir = CatchUpParityMain.ledgerDir(snapshot);
    byte[] stateBytes = Files.readAllBytes(ledgerDir.resolve("state"));
    Path tables = ledgerDir.resolve("tables");
    LedgerPoint point = SnapshotLoader.loadChainPoint(stateBytes);
    EpochSchedule epochs = EpochSchedule.forNetwork(network);
    int networkId = NetworkTarget.resolve(network).magic() == 764824073L ? 1 : 0;
    ProtocolParams pparams = SnapshotLoader.loadProtocolParams(stateBytes);
    Files.createDirectories(work);
    List<Path> chunkFiles = chunkFiles(chunks);
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("network", network);
    report.put(
        "jvm", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
    report.put("snapshotSlot", point.slot());
    report.put("snapshotEpoch", epochs.epochOf(point.slot()));
    report.put("snapshotStateFileBytes", stateBytes.length);
    report.put("journalK", journalK);
    report.put("maxHeap", Runtime.getRuntime().maxMemory());
    report.put("typedPriors", typedPriors);
    report.put("light", light);
    report.put("pins", pins);
    report.put("sessions", sessions);
    Path chainTmp = Files.createTempDirectory(work, "chain-");
    try (MonitoredRuleSoakMain.TablesBase tablesBase =
            MonitoredRuleSoakMain.openTablesBase(work, tables, networkId, point, tablesFactory());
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
              journalK);
      ledger
          .ledgerState()
          .seedPendingTreasuryDonation(SnapshotGovStateLoader.loadUtxosDonation(stateBytes));
      if (!typedPriors) {
        // HC21 flag-off: what PastPointWiring does when past points are neither served nor
        // shadowed (the node's default).
        ledger.disableTypedPriors();
      }
      com.zw3rk.bean.storage.CollateralFeeStore collateralFees =
          com.zw3rk.bean.storage.CollateralFeeStore.inMemory();
      BlockValidator validator = new BlockValidator(utxo.liveView(), pparams, networkId, false);
      validator.setSlotTime(SlotTime.forNetwork(network));
      validator.setEpochOfSlot(epochs::epochOf);
      validator.setTreasury(ledger::treasuryInEpoch);
      validator.setRewardAccounts(ledger);
      validator.setValidationCertStateSource(ledger::certStateForValidation);
      validator.setPoolVrfKeyHashSource(ledger::poolVrfKeyHashOwner);
      // SOAK-WIRE twin: the live BLS-key ownership source, so POOL_BLS_DUPLICATE judges here
      // as it does on the node (see MonitoredRuleSoakMain).
      validator.setPoolBlsKeyHashSource(ledger.poolBlsKeyHashSource());
      validator.setTickedLedger(ledger);
      ReplayGovernance.Wiring governed =
          ReplayGovernance.snapshotBoot(
              stateBytes, utxo, chainDb, network, point, ledger, collateralFees, validator);
      GovernanceTracker governance = governed.governance();
      validator.setCommitteeSource(governed.committeeSource());
      validator.setDRepDelegations(
          staker -> governance.delegationState().delegationOf(staker).isPresent());
      validator.setGovStateSource(governance::govState);
      TimedSink sink = new TimedSink(governed.sink());
      LedgerState state = ledger.ledgerState();

      List<Object> samples = new ArrayList<>();
      samples.add(sample("boot", 0, point.slot(), ledger, state, governance, light));
      List<LedgerPoint> points = new ArrayList<>();
      List<long[]> rows = new ArrayList<>();
      Path csv = Path.of(out + ".blocks.csv");
      long blocks = 0;
      boolean started = false;
      long prevEpoch = epochs.epochOf(point.slot());
      long prevTx = 0;
      long boundaryAt = -1;
      List<LedgerState.Pin> sessionPins = new ArrayList<>();
      List<Object> sessionRows = new ArrayList<>();
      try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(csv))) {
        w.println(
            "block,slot,epoch,boundary,txs,adopt_ns,sink_ns,undo_closures,prior_accounts,"
                + "prior_pools,prior_dreps,gov_delta_entries,typed_notes,typed_keyed,typed_whole");
        outer:
        for (Path chunk : chunkFiles) {
          byte[] bytes = Files.readAllBytes(chunk);
          for (ImmutableChunk.Block block : ImmutableChunk.blocks(bytes)) {
            BlockView view = BlockView.decode(block.raw());
            if (!view.isConway()) {
              continue;
            }
            byte[] hash = view.headerHash();
            if (!started) {
              if (!Arrays.equals(view.header().prevHash(), point.hash())) {
                continue;
              }
              started = true;
            }
            long slot = view.header().slot();
            long epoch = epochs.epochOf(slot);
            boolean boundary = epoch != prevEpoch;
            prevEpoch = epoch;
            validator.judgeBlockBodySize(view, new Point(slot, hash));
            ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
            sink.reset();
            long t0 = System.nanoTime();
            NodeFollower.adoptDecodedBlock(
                chainDb,
                sink,
                null,
                validator,
                view.headerCbor(),
                new NodeFollower.DecodedBlock(view, body),
                StageTimer.NOOP);
            long adopt = System.nanoTime() - t0;
            blocks++;
            points.add(new LedgerPoint(slot, hash));
            long txNow = validator.transactionsChecked();
            long[] frame = lastFrame(state);
            long gov = lastGovDelta(governance);
            long[] row = {
              blocks,
              slot,
              epoch,
              boundary ? 1 : 0,
              txNow - prevTx,
              adopt,
              sink.ns,
              frame[0],
              frame[1],
              frame[2],
              frame[3],
              gov,
              frame[4],
              frame[5],
              frame[6]
            };
            prevTx = txNow;
            rows.add(row);
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < row.length; i++) {
              line.append(i == 0 ? "" : ",").append(row[i]);
            }
            w.println(line);
            if (boundary) {
              boundaryAt = blocks;
              Map<String, Object> s =
                  sample("after-boundary", blocks, slot, ledger, state, governance, light);
              s.put("boundaryFrame", boundaryFrame(state));
              samples.add(s);
            } else if (boundaryAt > 0 && blocks == boundaryAt + 1) {
              Map<String, Object> s =
                  sample("boundary+1", blocks, slot, ledger, state, governance, light);
              if (pins > 0 && typedPriors && boundaryAt >= 2) {
                s.put(
                    "pinsBelowTheBoundary",
                    pinCost(ledger, state, points.get((int) boundaryAt - 2), pins));
              }
              samples.add(s);
            } else if (blocks % sampleEvery == 0) {
              samples.add(sample("periodic", blocks, slot, ledger, state, governance, light));
            }
            if (sessions > 0 && typedPriors && boundaryAt > 0 && blocks > boundaryAt) {
              // HC21 R3-4: one ImmutableTip session per block after the boundary, each at that
              // block's window anchor (k back, below the boundary), all held.
              sessionCost(ledger, state, points, journalK, sessionPins, sessionRows);
              if (sessionPins.size() == sessions) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("n", sessions);
                m.put("perSession", new ArrayList<>(sessionRows));
                m.put("heapWithSessions", heapAfterGc());
                synchronized (ledger) {
                  for (LedgerState.Pin pin : sessionPins) {
                    state.releasePin(pin);
                  }
                }
                m.put("overlayEntriesAfterRelease", state.pinOverlayEntries());
                m.put("heapAfterRelease", heapAfterGc());
                LOG.log(System.Logger.Level.INFO, "kstate sessions " + Json.write(m));
                report.put("immutableTipSessionsAfterTheBoundary", m);
                sessionPins.clear();
                sessions = 0; // once
              }
            }
            if (blocks % 500 == 0) {
              LOG.log(System.Logger.Level.INFO, "kstate blocks " + blocks + " slot " + slot);
              w.flush();
            }
            if (blocks >= maxBlocks) {
              break outer;
            }
          }
        }
      }
      report.put("blocks", blocks);
      report.put("samples", samples);
      if (!points.isEmpty()) {
        // No block after the snapshot (a boot-only run, e.g. an ancillary without its chunks):
        // the boot sample is the whole measurement.
        LedgerPoint tip = points.get(points.size() - 1);
        samples.add(sample("end", blocks, tip.slot(), ledger, state, governance, light));
        report.put("foldStats", foldStats(rows));
        if (!light) {
          report.put("reconstruct", reconstruct(state, governance, points, rows, journalK));
        }
      }
      Files.writeString(Path.of(out + ".json"), Json.write(report) + "\n");
      LOG.log(System.Logger.Level.INFO, "wrote " + out + ".json and " + csv);
    } finally {
      deleteRecursively(chainTmp);
    }
  }

  // ---- per-block probes -------------------------------------------------------------------------

  /**
   * The newest committed undo frame: {closures, priorAccounts, priorPools, priorDReps, HC21 typed
   * notes, typed keyed entries, typed whole-field entries}.
   */
  private static long[] lastFrame(LedgerState state) throws ReflectiveOperationException {
    Deque<?> history = (Deque<?>) field(LedgerState.class, "history").get(state);
    Object frame = history.peekLast();
    if (frame == null) {
      return new long[] {-1, -1, -1, -1, -1, -1, -1};
    }
    Class<?> c = frame.getClass();
    return new long[] {
      ((List<?>) field(c, "undos").get(frame)).size(),
      ((Map<?, ?>) field(c, "priorAccounts").get(frame)).size(),
      ((Map<?, ?>) field(c, "priorRegisteredPools").get(frame)).size(),
      ((Map<?, ?>) field(c, "priorDRepDeposits").get(frame)).size(),
      field(c, "notes").getInt(frame),
      entries((Map<?, ?>) field(c, "priors").get(frame)),
      entries((Map<?, ?>) field(c, "wholes").get(frame))
    };
  }

  private static long entries(Map<?, ?> byField) {
    long n = 0;
    for (Object m : byField.values()) {
      n += ((Map<?, ?>) m).size();
    }
    return n;
  }

  /**
   * HC21: the newest frame's typed priors, at the boundary: entry counts and their size walked on
   * their own (a fresh walk, so keys shared with the live state are counted too: an upper bound;
   * the heap-after-GC difference against a {@code --typed-priors off} run is the marginal cost).
   */
  private static Map<String, Object> boundaryFrame(LedgerState state) throws Exception {
    Deque<?> history = (Deque<?>) field(LedgerState.class, "history").get(state);
    Object frame = history.peekLast();
    Map<String, Object> m = new LinkedHashMap<>();
    if (frame == null) {
      return m;
    }
    Class<?> c = frame.getClass();
    Object priors = field(c, "priors").get(frame);
    Object wholes = field(c, "wholes").get(frame);
    m.put("notes", field(c, "notes").getInt(frame));
    m.put("keyedEntries", entries((Map<?, ?>) priors));
    m.put("wholeEntries", entries((Map<?, ?>) wholes));
    Map<String, Object> perField = new LinkedHashMap<>();
    for (Map.Entry<?, ?> e : ((Map<?, ?>) priors).entrySet()) {
      perField.put(String.valueOf(e.getKey()), ((Map<?, ?>) e.getValue()).size());
    }
    m.put("keyedByField", perField);
    long t0 = System.nanoTime();
    Walker w = new Walker();
    w.exclude(state); // never enter the live state through a prior that references it
    m.put("keyedPriorBytesStandalone", w.walk(priors));
    // Whole-field priors (e.g. the rotated stake snapshots) share structure with the live state,
    // so this one overstates most.
    m.put("wholePriorBytesStandalone", w.walk(wholes));
    m.put("walkNs", System.nanoTime() - t0);
    LOG.log(System.Logger.Level.INFO, "kstate boundaryFrame " + Json.write(m));
    return m;
  }

  /** Total entries over the newest governance checkpoint's delta maps and sets. */
  private static long lastGovDelta(GovernanceTracker governance)
      throws ReflectiveOperationException {
    Deque<?> history;
    synchronized (governance) {
      history = (Deque<?>) field(GovernanceTracker.class, "history").get(governance);
    }
    Object cp = history.peekLast();
    if (cp == null) {
      return -1;
    }
    long n = 0;
    for (java.lang.reflect.RecordComponent rc : cp.getClass().getRecordComponents()) {
      java.lang.reflect.Method accessor = rc.getAccessor();
      accessor.setAccessible(true);
      Object v = accessor.invoke(cp);
      if (v instanceof Map<?, ?> m) {
        n += m.size();
      } else if (v instanceof Collection<?> s) {
        n += s.size();
      }
    }
    return n;
  }

  /**
   * HC21 F6: {@code n} ledger pins at {@code p} (the block before the boundary, so every view
   * merges the boundary frame's priors), one view each: per-view time, the overlay entries the pins
   * copied ({@code bean_lsq_ledger_pin_overlay_entries}) and the heap after GC with them held and
   * after their release.
   */
  private static Map<String, Object> pinCost(
      LedgerStateTracker tracker, LedgerState state, LedgerPoint p, int n) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("point", p.slot());
    m.put("n", n);
    long heapBefore = heapAfterGc();
    List<LedgerState.Pin> held = new ArrayList<>();
    List<Long> viewNs = new ArrayList<>();
    List<Long> overlay = new ArrayList<>();
    synchronized (tracker) {
      for (int i = 0; i < n; i++) {
        LedgerState.Pin pin = state.pinAt(p).orElseThrow();
        held.add(pin);
        long t0 = System.nanoTime();
        state.viewOf(pin); // builds (or, F6, shares) the merged overlay
        viewNs.add(System.nanoTime() - t0);
        overlay.add(state.pinOverlayEntries());
      }
    }
    m.put("viewNs", viewNs);
    m.put("overlayEntriesAfterEach", overlay);
    m.put("heapBefore", heapBefore);
    m.put("heapWithPins", heapAfterGc());
    synchronized (tracker) {
      for (LedgerState.Pin pin : held) {
        state.releasePin(pin);
      }
    }
    m.put("overlayEntriesAfterRelease", state.pinOverlayEntries());
    m.put("heapAfterRelease", heapAfterGc());
    LOG.log(System.Logger.Level.INFO, "kstate pins " + Json.write(m));
    return m;
  }

  /**
   * HC21 R3-4: pin the current window anchor (the {@code k+1}-th newest point, what {@code
   * ImmutableTip} acquires) and build its view; record the view time and the overlay entries all
   * held sessions copied. Pins at different points share nothing (F6 shares one base only).
   */
  private static void sessionCost(
      LedgerStateTracker tracker,
      LedgerState state,
      List<LedgerPoint> points,
      int k,
      List<LedgerState.Pin> held,
      List<Object> rows) {
    LedgerPoint anchor = points.get(points.size() - 1 - k);
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("anchorSlot", anchor.slot());
    synchronized (tracker) {
      LedgerState.Pin pin = state.pinAt(anchor).orElseThrow();
      held.add(pin);
      long t0 = System.nanoTime();
      state.viewOf(pin);
      row.put("viewNs", System.nanoTime() - t0);
      row.put("overlayEntriesHeld", state.pinOverlayEntries());
    }
    rows.add(row);
  }

  // ---- samples: retained heap, checkpoint size, copy cost ---------------------------------------

  private static Map<String, Object> sample(
      String label,
      long block,
      long slot,
      LedgerStateTracker tracker,
      LedgerState state,
      GovernanceTracker governance,
      boolean light)
      throws Exception {
    long t0 = System.nanoTime();
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("label", label);
    s.put("block", block);
    s.put("slot", slot);
    s.put("heapUsedAfterGc", heapAfterGc());
    if (light) {
      // Heap after GC and the journal only: a full walk and copy take minutes on mainnet.
      // (No journal walk here: its closures capture the live state, which only the full walk
      // excludes correctly.)
      s.put("journalFrames", ((Deque<?>) field(LedgerState.class, "history").get(state)).size());
      s.put("sampleWallNs", System.nanoTime() - t0);
      LOG.log(System.Logger.Level.INFO, "kstate sample " + Json.write(s));
      return s;
    }
    Walker walker = new Walker();
    Object history = field(LedgerState.class, "history").get(state);
    Object govHistory = field(GovernanceTracker.class, "history").get(governance);
    walker.exclude(history);
    walker.exclude(govHistory);
    walker.exclude(tracker);
    walker.exclude(governance);
    // The two big composite fields first, broken down by their own fields.
    Object stake = field(LedgerState.class, "stake").get(state);
    Map<String, Object> stakeFields = walker.walkFields(stake, stake.getClass());
    s.put("stakeFields", stakeFields);
    Object snaps = field(LedgerState.class, "snapshots").get(state);
    if (snaps != null) {
      s.put("snapshotsFields", walker.walkFields(snaps, snaps.getClass()));
    }
    Map<String, Object> stateFields = walker.walkFields(state, LedgerState.class);
    s.put(
        "ledgerStateBytes",
        sum(stateFields)
            + sum(stakeFields)
            + (snaps == null ? 0 : sum(castMap(s.get("snapshotsFields")))));
    s.put("ledgerStateFields", stateFields);
    walker.unexclude(history);
    s.put("journalBytes", walker.walk(history));
    s.put("journalFrames", ((Deque<?>) history).size());
    synchronized (governance) {
      walker.unexclude(governance);
      Map<String, Object> govFields = walker.walkFields(governance, GovernanceTracker.class);
      s.put("governanceBytes", sum(govFields));
      s.put("governanceFields", govFields);
      walker.unexclude(govHistory);
      s.put("govHistoryBytes", walker.walk(govHistory));
      s.put("govHistoryFrames", ((Deque<?>) govHistory).size());
    }
    walker.unexclude(tracker);
    Map<String, Object> trackerFields = walker.walkFields(tracker, LedgerStateTracker.class);
    s.put("trackerExtraBytes", sum(trackerFields));
    s.put("trackerFields", trackerFields);
    s.put("objectsWalked", walker.objects);
    // A full copy of the non-UTxO ledger state: the defensive-copy snapshot and its checkpoint.
    long c0 = System.nanoTime();
    LedgerState.Snapshot snap = state.snapshot();
    long c1 = System.nanoTime();
    byte[] enc = LedgerStateCheckpointCodec.encode(snap);
    long c2 = System.nanoTime();
    LedgerState.Snapshot dec = LedgerStateCheckpointCodec.decode(enc);
    long c3 = System.nanoTime();
    LedgerState fresh = new LedgerState();
    fresh.restore(dec);
    long c4 = System.nanoTime();
    s.put("snapshotCopyNs", c1 - c0);
    s.put("checkpointBytes", enc.length);
    s.put("checkpointEncodeNs", c2 - c1);
    s.put("checkpointDecodeNs", c3 - c2);
    s.put("restoreNs", c4 - c3);
    s.put("snapshotCopyBytes", new Walker().walk(snap));
    s.put("sampleWallNs", System.nanoTime() - t0);
    LOG.log(System.Logger.Level.INFO, "kstate sample " + Json.write(s));
    return s;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> castMap(Object o) {
    return (Map<String, Object>) o;
  }

  private static long sum(Map<String, Object> fields) {
    long n = 0;
    for (Object v : fields.values()) {
      if (v instanceof Map<?, ?> m && m.get("bytes") instanceof Long b) {
        n += b;
      }
    }
    return n;
  }

  private static long heapAfterGc() {
    for (int i = 0; i < 2; i++) {
      System.gc();
    }
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  // ---- end of run: cost of a past state d blocks back ------------------------------------------

  private static Map<String, Object> reconstruct(
      LedgerState state,
      GovernanceTracker governance,
      List<LedgerPoint> points,
      List<long[]> rows,
      int journalK)
      throws Exception {
    Map<String, Object> r = new LinkedHashMap<>();
    int n = points.size();
    List<Integer> depths = new ArrayList<>();
    for (int d : new int[] {1, 10, 100, 432, 1000, 2160}) {
      if (d < n && d < journalK) {
        depths.add(d);
      }
    }
    @SuppressWarnings("unchecked")
    Map<Credential, Long> balances =
        (Map<Credential, Long>) field(LedgerState.class, "rewardBalances").get(state);
    List<Credential> probe = balances.keySet().stream().limit(1000).toList();
    List<Object> nonMutating = new ArrayList<>();
    for (int d : depths) {
      LedgerPoint p = points.get(n - 1 - d);
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("depth", d);
      row.put("govStateAtNs", median(() -> governance.govStateAt(p).orElseThrow()));
      row.put("lookupAt1000Ns", median(() -> state.lookupAt(p, probe).orElseThrow()));
      long fold = 0;
      long adopt = 0;
      for (int i = n - d; i < n; i++) {
        fold += rows.get(i)[6];
        adopt += rows.get(i)[5];
      }
      row.put("forwardSinkNsOverDepth", fold);
      row.put("forwardAdoptNsOverDepth", adopt);
      nonMutating.add(row);
    }
    r.put("byDepth", nonMutating);
    // The anchor half of option (c): copy, encode, decode and restore one state (median of 3).
    r.put("anchorSnapshotNs", median(state::snapshot));
    LedgerState.Snapshot snap = state.snapshot();
    byte[] enc = LedgerStateCheckpointCodec.encode(snap);
    r.put("anchorEncodeNs", median(() -> LedgerStateCheckpointCodec.encode(snap)));
    r.put("anchorDecodeNs", median(() -> LedgerStateCheckpointCodec.decode(enc)));
    r.put(
        "anchorRestoreNs",
        median(
            () -> {
              LedgerState fresh = new LedgerState();
              fresh.restore(LedgerStateCheckpointCodec.decode(enc));
              return fresh;
            }));
    // Option (b) on the live state: undo step-wise from the tip (destructive, so last).
    List<Object> undo = new ArrayList<>();
    long cumulative = 0;
    for (int d : depths) {
      LedgerPoint p = points.get(n - 1 - d);
      long t0 = System.nanoTime();
      state.rollbackTo(p);
      long t1 = System.nanoTime();
      governance.rollbackTo(p);
      long t2 = System.nanoTime();
      cumulative += t1 - t0;
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("depth", d);
      row.put("ledgerUndoStepNs", t1 - t0);
      row.put("ledgerUndoCumulativeNs", cumulative);
      row.put("govRollbackNs", t2 - t1);
      undo.add(row);
    }
    r.put("mutatingUndo", undo);
    return r;
  }

  private static long median(java.util.function.Supplier<?> op) {
    long[] t = new long[3];
    for (int i = 0; i < t.length; i++) {
      long t0 = System.nanoTime();
      Object keep = op.get();
      t[i] = System.nanoTime() - t0;
      if (keep == null) {
        throw new IllegalStateException("probe returned null");
      }
    }
    Arrays.sort(t);
    return t[1];
  }

  /** The {@code blocks.csv} columns {@link #foldStats} summarises, by index. */
  private static final String[] STAT_NAMES = {
    "",
    "",
    "",
    "",
    "",
    "adoptNs",
    "sinkNs",
    "undoClosures",
    "priorAccounts",
    "",
    "",
    "govDeltaEntries",
    "typedNotes"
  };

  private static Map<String, Object> foldStats(List<long[]> rows) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int col : new int[] {5, 6, 7, 8, 11, 12}) {
      long[] v = rows.stream().mapToLong(r -> r[col]).sorted().toArray();
      if (v.length == 0) {
        continue;
      }
      Map<String, Object> s = new LinkedHashMap<>();
      s.put("p50", v[v.length / 2]);
      s.put("p90", v[(int) (v.length * 0.9)]);
      s.put("p99", v[Math.min(v.length - 1, (int) (v.length * 0.99))]);
      s.put("max", v[v.length - 1]);
      s.put("sum", Arrays.stream(v).sum());
      m.put(STAT_NAMES[col], s);
    }
    return m;
  }

  // ---- reflection helpers -----------------------------------------------------------------------

  private static final Map<String, Field> FIELDS = new java.util.concurrent.ConcurrentHashMap<>();

  private static Field field(Class<?> c, String name) throws NoSuchFieldException {
    String key = c.getName() + "#" + name;
    Field f = FIELDS.get(key);
    if (f == null) {
      f = c.getDeclaredField(name);
      f.setAccessible(true);
      FIELDS.put(key, f);
    }
    return f;
  }

  private static com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.RawBaseFactory
      tablesFactory() {
    return new com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores.RawBaseFactory() {
      @Override
      public com.zw3rk.bean.storage.RawUtxoStore fromTables(Path tablesFile, int id, Path dir)
          throws IOException {
        return com.zw3rk.bean.node.localclient.RawUtxoBootstrap.fromTables(tablesFile, id, dir);
      }

      @Override
      public com.zw3rk.bean.storage.RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path dir) {
        throw new UnsupportedOperationException("kStateMeasure is tables-backed");
      }
    };
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var paths = Files.walk(dir)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static List<Path> chunkFiles(Path dir) throws IOException {
    try (var stream = Files.list(dir)) {
      return stream
          .filter(p -> p.getFileName().toString().endsWith(".chunk"))
          .sorted(
              Comparator.comparingInt(
                  p -> {
                    String s = p.getFileName().toString();
                    return Integer.parseInt(s.substring(0, s.length() - ".chunk".length()));
                  }))
          .toList();
    }
  }

  /** Times the whole follow sink of one block. */
  private static final class TimedSink implements BlockSink {
    private final BlockSink d;
    long ns;

    TimedSink(BlockSink d) {
      this.d = d;
    }

    void reset() {
      ns = 0;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      long t = System.nanoTime();
      try {
        d.applyBlock(point, rawBlock);
      } finally {
        ns += System.nanoTime() - t;
      }
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> eb) {
      long t = System.nanoTime();
      try {
        d.applyBlock(point, rawBlock, eb);
      } finally {
        ns += System.nanoTime() - t;
      }
    }

    @Override
    public void applyCertifiedBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> closure) {
      long t = System.nanoTime();
      try {
        d.applyCertifiedBlock(point, rawBlock, closure);
      } finally {
        ns += System.nanoTime() - t;
      }
    }

    @Override
    public void applyDecoded(PreDecodedBlock pre) {
      long t = System.nanoTime();
      try {
        d.applyDecoded(pre);
      } finally {
        ns += System.nanoTime() - t;
      }
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      d.rollbackTo(point);
    }

    @Override
    public void beginReorgBatch() {
      d.beginReorgBatch();
    }

    @Override
    public void endReorgBatch() {
      d.endReorgBatch();
    }

    @Override
    public AdoptionScope adoptionScope() {
      return d.adoptionScope();
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return d.appliedPoint();
    }

    @Override
    public boolean realignTo(LedgerPoint resumePoint) {
      return d.realignTo(resumePoint);
    }
  }

  /**
   * Retained-size walker over the object graph. Each object is counted once per walker, so walking
   * roots in order gives each root's marginal size. Sizes are the compressed-oops layout estimate:
   * {@code align8(12 + fields)} for instances, {@code align8(16 + length * element)} for arrays.
   * Class metadata, class loaders, threads, loggers, reflection/invoke objects, foreign memory and
   * the off-heap UTxO (LSM) objects are not entered.
   */
  static final class Walker {
    private final IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
    private final Map<Class<?>, Layout> layouts = new java.util.HashMap<>();
    long objects;

    private record Layout(long size, Field[] refs, boolean stop) {}

    void exclude(Object o) {
      if (o != null) {
        seen.put(o, Boolean.TRUE);
      }
    }

    void unexclude(Object o) {
      if (o != null) {
        seen.remove(o);
      }
    }

    /**
     * Marginal size of each declared instance field of {@code owner} (as declared in {@code c}).
     */
    Map<String, Object> walkFields(Object owner, Class<?> c) throws IllegalAccessException {
      Map<String, Object> out = new LinkedHashMap<>();
      seen.put(owner, Boolean.TRUE);
      List<Object[]> rows = new ArrayList<>();
      for (Field f : c.getDeclaredFields()) {
        if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
          continue;
        }
        f.setAccessible(true);
        Object v = f.get(owner);
        long bytes = walk(v);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("bytes", bytes);
        if (v instanceof Map<?, ?> m) {
          row.put("entries", (long) m.size());
        } else if (v instanceof Collection<?> col) {
          row.put("entries", (long) col.size());
        }
        rows.add(new Object[] {f.getName(), row, bytes});
      }
      rows.sort((a, b) -> Long.compare((Long) b[2], (Long) a[2]));
      for (Object[] row : rows) {
        out.put((String) row[0], row[1]);
      }
      return out;
    }

    long walk(Object root) throws IllegalAccessException {
      if (root == null || seen.containsKey(root)) {
        return 0;
      }
      long total = 0;
      ArrayDeque<Object> stack = new ArrayDeque<>();
      seen.put(root, Boolean.TRUE);
      stack.push(root);
      while (!stack.isEmpty()) {
        Object o = stack.pop();
        Class<?> c = o.getClass();
        if (c.isArray()) {
          int len = Array.getLength(o);
          Class<?> e = c.getComponentType();
          total += align(16 + (long) len * (e.isPrimitive() ? primSize(e) : 4));
          objects++;
          if (!e.isPrimitive()) {
            for (Object x : (Object[]) o) {
              push(stack, x);
            }
          }
          continue;
        }
        Layout l = layout(c);
        total += l.size;
        objects++;
        if (l.stop) {
          continue;
        }
        for (Field f : l.refs) {
          push(stack, f.get(o));
        }
      }
      return total;
    }

    private void push(ArrayDeque<Object> stack, Object x) {
      if (x != null && !seen.containsKey(x)) {
        seen.put(x, Boolean.TRUE);
        if (!stopClass(x.getClass())) {
          stack.push(x);
        } else {
          objects++;
        }
      }
    }

    private Layout layout(Class<?> c) {
      Layout l = layouts.get(c);
      if (l != null) {
        return l;
      }
      long size = 12;
      List<Field> refs = new ArrayList<>();
      for (Class<?> k = c; k != null; k = k.getSuperclass()) {
        for (Field f : k.getDeclaredFields()) {
          if (Modifier.isStatic(f.getModifiers())) {
            continue;
          }
          Class<?> t = f.getType();
          size += t.isPrimitive() ? primSize(t) : 4;
          if (!t.isPrimitive()) {
            try {
              f.setAccessible(true);
              refs.add(f);
            } catch (RuntimeException inaccessible) {
              // a JDK-internal field this run did not open: its target is not entered
            }
          }
        }
      }
      l = new Layout(align(size), refs.toArray(Field[]::new), stopClass(c));
      layouts.put(c, l);
      return l;
    }

    private static boolean stopClass(Class<?> c) {
      String n = c.getName();
      return c == Class.class
          || ClassLoader.class.isAssignableFrom(c)
          || Thread.class.isAssignableFrom(c)
          || System.Logger.class.isAssignableFrom(c)
          || n.startsWith("java.lang.reflect.")
          || n.startsWith("java.lang.invoke.")
          || n.startsWith("java.lang.foreign.")
          || n.startsWith("jdk.internal.foreign.")
          || n.startsWith("java.util.concurrent.ThreadPoolExecutor")
          || n.startsWith("java.util.concurrent.ScheduledThreadPoolExecutor")
          || n.startsWith("java.util.concurrent.ForkJoinPool")
          || n.startsWith("java.util.logging.")
          || n.startsWith("java.lang.Module")
          || n.startsWith("com.zw3rk.bean.consensus.utxo.")
          || n.startsWith("com.zw3rk.bean.storage.")
          || n.startsWith("com.zw3rk.bean.node.BlockValidator");
    }

    private static long primSize(Class<?> t) {
      if (t == long.class || t == double.class) {
        return 8;
      }
      if (t == int.class || t == float.class) {
        return 4;
      }
      if (t == short.class || t == char.class) {
        return 2;
      }
      return 1;
    }

    private static long align(long n) {
      return (n + 7) & ~7L;
    }
  }
}
