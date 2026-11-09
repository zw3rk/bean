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
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.node.NetworkTarget;
import com.zw3rk.bean.node.NodeFollower;
import com.zw3rk.bean.node.localclient.RawUtxoBootstrap;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Replay a fixed {@link BlockCorpus} against a snapshot with <b>no network</b> — the reproducible
 * macro benchmark of the block-adoption path (decode → CONS-2 → persist → apply → mempool). The
 * network, the single biggest non-reproducible variable in a live sync, is removed: blocks come
 * from local disk, so a before/after number reflects the code, not the peer (see {@code
 * lode/plan/sync-measurement-harness.md} §5).
 *
 * <p>Drives the very same {@link NodeFollower#adoptDecodedBlock} the live follower uses, decoding
 * each block exactly once. Toggles let each validation layer be priced independently. Every run is
 * gated on correctness: the replayed chain must reach the corpus's recorded tip, else the run is
 * void (a fast-but-wrong run is a bug, not a win). Emits machine-parseable metrics JSON consumed by
 * {@code scripts/bench-compare.sh}.
 */
public final class ReplayBenchmarkMain {

  private static final System.Logger LOG = System.getLogger(ReplayBenchmarkMain.class.getName());

  private ReplayBenchmarkMain() {}

  /** Which validation layers run during the replay. */
  public enum Validate {
    NONE,
    MONITOR,
    ENFORCE
  }

  /** The outcome of one replay pass. */
  public record ReplayResult(
      long blocks,
      long slots,
      long bytes,
      long wallNanos,
      Map<StageTimer.Stage, Long> stageNanos,
      boolean correct,
      long tipSlot,
      long tipBlockNo,
      long heapUsedBytes,
      long gcMillis,
      // G1 offline header gate (0 when header validation is off): bean's own header divergences
      // across the replayed range — should be zero across real epoch boundaries.
      long headerDivergences,
      long ocertViolations,
      long futureProtocolVersions,
      long leiosCertCrossEpoch,
      long leiosSubtxExUnits,
      long leiosInvalidArm) {

    /** A copy with {@code correct} replaced (the rest unchanged). */
    public ReplayResult withCorrect(boolean correct) {
      return new ReplayResult(
          blocks,
          slots,
          bytes,
          wallNanos,
          stageNanos,
          correct,
          tipSlot,
          tipBlockNo,
          heapUsedBytes,
          gcMillis,
          headerDivergences,
          ocertViolations,
          futureProtocolVersions,
          leiosCertCrossEpoch,
          leiosSubtxExUnits,
          leiosInvalidArm);
    }

    /** A copy with the heap/GC measurements filled in. */
    public ReplayResult withHeapGc(long heapUsedBytes, long gcMillis) {
      return new ReplayResult(
          blocks,
          slots,
          bytes,
          wallNanos,
          stageNanos,
          correct,
          tipSlot,
          tipBlockNo,
          heapUsedBytes,
          gcMillis,
          headerDivergences,
          ocertViolations,
          futureProtocolVersions,
          leiosCertCrossEpoch,
          leiosSubtxExUnits,
          leiosInvalidArm);
    }

    /** A copy with the header-monitor stats filled in. */
    public ReplayResult withHeaderStats(
        long headerDivergences,
        long ocertViolations,
        long futureProtocolVersions,
        long leiosCertCrossEpoch) {
      return new ReplayResult(
          blocks,
          slots,
          bytes,
          wallNanos,
          stageNanos,
          correct,
          tipSlot,
          tipBlockNo,
          heapUsedBytes,
          gcMillis,
          headerDivergences,
          ocertViolations,
          futureProtocolVersions,
          leiosCertCrossEpoch,
          leiosSubtxExUnits,
          leiosInvalidArm);
    }
  }

  // ── the driver (no snapshot dependency; unit-tested) ─────────────────────

  /**
   * Replay an opened corpus through the supplied chain store and ledger sink, decoding each block
   * once and adopting it via {@link NodeFollower#adoptDecodedBlock}. Per-stage wall-clock is
   * attributed to {@code timer}. The {@code correct} flag is set iff the chain reached the corpus's
   * recorded tip hash. Heap/GC fields are left zero here — {@link #run} fills them around a full
   * pass; this driver focuses on the work itself so it stays unit-testable.
   */
  public static ReplayResult replayOnce(
      BlockCorpus corpus,
      ChainDb chainDb,
      BlockSink sink,
      Mempool mempool,
      BlockValidator validator,
      HeaderMonitor headerMonitor,
      StageTimer timer)
      throws IOException {
    long bytes = 0;
    long t0 = System.nanoTime();
    for (int i = 0; i < corpus.size(); i++) {
      final byte[] raw = corpus.raw(i);
      bytes += raw.length;
      BlockView view = timer.<BlockView>time(StageTimer.Stage.DECODE, () -> BlockView.decode(raw));
      if (!view.isConway()) {
        continue; // a corpus should be all-Conway; skip defensively
      }
      ConwayBlockBody body =
          timer.<ConwayBlockBody>time(
              StageTimer.Stage.DECODE, () -> ConwayBlockBody.decode(view.bodySegments()));
      // G1 offline header gate: validate the Praos header (CONS-1 — nonce evolution across epoch
      // boundaries, KES/VRF/ocert, leadership where σ is known) in chain order, BEFORE adoption,
      // the
      // same point NodeFollower checks it. Monitor-only (never throws): it tallies divergences the
      // caller reads after the pass. headerCbor() is the unwrapped Conway header check() expects.
      if (headerMonitor != null) {
        headerMonitor.check(view.headerCbor());
      }
      // The replay stores the unwrapped Conway header as a stand-in for the ns8 header — it is
      // never served here, and addBlock links on hash/prev-hash, not on the header bytes.
      NodeFollower.adoptDecodedBlock(
          0L, // 0 = unattributed (offline replay bench)
          chainDb,
          sink,
          mempool,
          validator,
          view.headerCbor(),
          new NodeFollower.DecodedBlock(view, body),
          timer);
    }
    long wall = System.nanoTime() - t0;

    byte[] tip = chainDb.tip().map(b -> b.hash()).orElse(new byte[0]);
    boolean correct = Arrays.equals(tip, corpus.tipHash());
    long tipSlot = chainDb.tip().map(b -> b.slotNo()).orElse(-1L);
    long tipBlockNo = chainDb.tip().map(b -> b.blockNo()).orElse(-1L);
    long slots = corpus.endSlot() - corpus.startSlot();
    Map<StageTimer.Stage, Long> stages =
        timer instanceof RecordingStageTimer r ? r.totalsByStage() : Map.of();
    long subtxExUnits =
        validator == null
            ? 0L
            : validator.monitoredDivergenceCount(MonitoredRule.LEIOS_SUBTX_EXUNITS);
    long invalidArm =
        validator == null
            ? 0L
            : validator.monitoredDivergenceCount(MonitoredRule.LEIOS_INVALID_ARM);
    return new ReplayResult(
        corpus.size(),
        slots,
        bytes,
        wall,
        stages,
        correct,
        tipSlot,
        tipBlockNo,
        0,
        0,
        0,
        0,
        0,
        0,
        subtxExUnits,
        invalidArm);
  }

  // ── the full benchmark (real snapshot; exercised with real data) ─────────

  public static void main(String[] args) throws Exception {
    Path snapshot = null;
    Path corpusDir = null;
    Path out = null;
    Path utxoCache = null;
    Validate validate = Validate.NONE;
    boolean mempoolOn = false;
    int runs = 5;
    String network = null;
    CliArgs.requirePairs(args);
    for (int i = 0; i + 1 < args.length; i += 2) {
      switch (args[i]) {
        case "--snapshot" -> snapshot = Path.of(args[i + 1]);
        case "--corpus" -> corpusDir = Path.of(args[i + 1]);
        case "--out" -> out = Path.of(args[i + 1]);
        case "--utxo-cache" -> utxoCache = Path.of(args[i + 1]);
        case "--validate" -> validate = parseValidate(args[i + 1]);
        case "--mempool" -> mempoolOn = args[i + 1].equalsIgnoreCase("on");
        case "--runs" -> runs = parseRuns(args[i + 1]);
        case "--network" -> network = args[i + 1];
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (snapshot == null || corpusDir == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "usage: replayBench --snapshot <dir> --corpus <dir> [--validate none|monitor|enforce]"
              + " [--mempool on|off] [--runs N] [--network <net>] [--out <metrics.json>]"
              + " [--utxo-cache <dir>]");
      System.exit(2);
      return;
    }
    String json = run(snapshot, corpusDir, network, validate, mempoolOn, runs, utxoCache);
    if (out != null) {
      Files.writeString(out, json + "\n", StandardCharsets.UTF_8);
      LOG.log(System.Logger.Level.INFO, "📊 wrote metrics to " + out);
    } else {
      LOG.log(System.Logger.Level.INFO, json);
    }
  }

  /** The {@code --validate} value; locale-independent, so {@code monitor} parses under tr_TR. */
  static Validate parseValidate(String value) {
    return Validate.valueOf(value.toUpperCase(java.util.Locale.ROOT));
  }

  /** The {@code --runs} value: at least one pass, else the summary would be vacuously correct. */
  static int parseRuns(String value) {
    return requireRuns(Integer.parseInt(value));
  }

  static int requireRuns(int runs) {
    if (runs < 1) {
      throw new IllegalArgumentException("--runs must be at least 1, got " + runs);
    }
    return runs;
  }

  /**
   * The ledger network id for a corpus's network name: 1 for mainnet, else 0 — including a
   * synthetic or unrecognised network, which keeps the legacy raw-slot path (ZD175).
   */
  static int networkIdFor(String net) {
    try {
      return NetworkTarget.resolve(net).magic() == 764824073L ? 1 : 0;
    } catch (IllegalArgumentException unknownNetwork) {
      return 0;
    }
  }

  /**
   * Bootstrap the snapshot once (off-heap UTxO built/cached), then replay the corpus {@code runs}
   * times against a fresh ledger view each pass, and return the metrics JSON. Run 0 is treated as
   * warm-up (JIT + cold page cache) and excluded from the summary when {@code runs > 1}.
   */
  public static String run(
      Path snapshotDir,
      Path corpusDir,
      String network,
      Validate validate,
      boolean mempoolOn,
      int runs,
      Path utxoCache)
      throws IOException {
    requireRuns(runs); // before any work: zero passes would be a vacuously correct summary (ZD70)
    Path stateFile = Files.isDirectory(snapshotDir) ? snapshotDir.resolve("state") : snapshotDir;
    Path tablesFile =
        (Files.isDirectory(snapshotDir) ? snapshotDir : snapshotDir.getParent()).resolve("tables");
    byte[] stateBytes = Files.readAllBytes(stateFile);
    LedgerPoint basePoint = SnapshotLoader.loadChainPoint(stateBytes);
    if (basePoint == null) {
      throw new IllegalStateException("snapshot has no chain point: " + stateFile);
    }

    try (BlockCorpus corpus = BlockCorpus.load(corpusDir)) {
      if (!Arrays.equals(corpus.snapshotHash(), basePoint.hash())) {
        throw new IllegalStateException(
            "corpus does not follow this snapshot: corpus snapshot point != snapshot chain"
                + " point — replay the corpus against the snapshot it was captured from");
      }
      String net = network != null ? network : corpus.network();
      int networkId = networkIdFor(net);
      ProtocolParams pparams = SnapshotLoader.loadProtocolParams(stateBytes);
      // GOV verification: seed the governance state (tabled proposals) from the snapshot, so the
      // replay's CONS-2 monitor can resolve each voted action's type for the DisallowedVoters
      // check.
      // Defensive — a snapshot without a decodable gov-state just yields EMPTY (vote checks defer).
      GovState seedGovState;
      try {
        seedGovState =
            SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(stateBytes)).govState();
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "replay: no seed gov-state (vote checks will defer): " + e);
        seedGovState = GovState.EMPTY;
      }

      // Build the off-heap UTxO ONCE (expensive: a full scan of the snapshot tables); reuse it
      // read-only across runs. A fresh overlay is layered per run so each pass starts at base.
      // An auto-created cache is ours to delete; a caller's --utxo-cache is kept, but only reused
      // when it was built from this very snapshot (ZD14).
      final GovState seedGov = seedGovState; // the lambda below needs an effectively final
      List<ReplayResult> results =
          withUtxoDir(
              utxoCache,
              utxoDir -> {
                List<ReplayResult> passes = new ArrayList<>();
                try (RawUtxoStore rawUtxo =
                    openOrBuildUtxo(utxoDir, tablesFile, networkId, basePoint)) {
                  for (int run = 0; run < requireRuns(runs); run++) {
                    passes.add(
                        oneRun(
                            corpus,
                            tablesFile,
                            networkId,
                            basePoint,
                            rawUtxo,
                            pparams,
                            validate,
                            mempoolOn,
                            seedGov,
                            stateBytes,
                            net));
                  }
                }
                return passes;
              });
      return toJson(corpusDir.getFileName().toString(), corpus, validate, mempoolOn, results);
    }
  }

  /** A body run against the UTxO cache directory. */
  @FunctionalInterface
  interface UtxoBody<T> {
    T apply(Path utxoDir) throws IOException;
  }

  /**
   * Runs {@code body} against {@code utxoCache}, or against a fresh temp directory that is deleted
   * afterwards, whether the body returns or throws (ZD68, ZD176). A caller's cache is never deleted.
   */
  static <T> T withUtxoDir(Path utxoCache, UtxoBody<T> body) throws IOException {
    boolean ownsCache = utxoCache == null;
    Path utxoDir = ownsCache ? Files.createTempDirectory("replay-utxo") : utxoCache;
    try {
      return body.apply(utxoDir);
    } finally {
      if (ownsCache) {
        deleteRecursively(utxoDir);
      }
    }
  }

  /** Names the snapshot a {@code --utxo-cache} was built from; refuses a cache for another. */
  static final String CACHE_BINDING = "utxo.binding";

  /** The binding text: network id, snapshot point slot and hash. */
  static String cacheBinding(int networkId, LedgerPoint basePoint) {
    return "network="
        + networkId
        + " slot="
        + basePoint.slot()
        + " hash="
        + java.util.HexFormat.of().formatHex(basePoint.hash())
        + "\n";
  }

  /**
   * Opens {@code utxoDir} if it holds a cache bound to this snapshot, builds it if it is empty, and
   * refuses a populated cache that is unbound or bound to a different snapshot (ZD14): reusing it
   * would measure against the wrong UTxO while still reporting {@code correct=true}.
   */
  static RawUtxoStore openOrBuildUtxo(
      Path utxoDir, Path tablesFile, int networkId, LedgerPoint basePoint) throws IOException {
    Path binding = utxoDir.resolve(CACHE_BINDING);
    String expected = cacheBinding(networkId, basePoint);
    if (Files.isRegularFile(utxoDir.resolve("utxo.idx"))) {
      String actual = Files.isRegularFile(binding) ? Files.readString(binding) : null;
      if (!expected.equals(actual)) {
        throw new IllegalStateException(
            "--utxo-cache "
                + utxoDir
                + " was not built from this snapshot (expected "
                + expected.strip()
                + ", found "
                + (actual == null ? "no binding" : actual.strip())
                + "); delete it or point --utxo-cache at an empty directory");
      }
      return RawUtxoStore.open(utxoDir);
    }
    RawUtxoStore built = RawUtxoBootstrap.fromTables(tablesFile, networkId, utxoDir);
    Files.writeString(binding, expected);
    return built;
  }

  /**
   * The network {@link SlotTime} for a corpus's network name, or {@link Optional#empty()} for a
   * synthetic / unrecognized network (which keeps the legacy raw-slot path). The bench MUST apply
   * this to its validating {@code BlockValidator} so the phase-2 {@code txInfoValidRange} is built
   * in POSIX time — mirroring the production follow path ({@code FullNodeMain}). Without it, the
   * differential measures a non-production configuration: time-locked validators read raw slots and
   * spuriously diverge (the HE-C5 raw-slot artifact, see {@code Regression_bench_replay_slottime}).
   */
  static Optional<SlotTime> slotTimeForNetwork(String net) {
    try {
      return Optional.of(SlotTime.forNetwork(net));
    } catch (IllegalArgumentException unknownNetwork) {
      return Optional.empty();
    }
  }

  /** One fresh-state replay pass: new chain store, new snapshot overlay, new mempool/validator. */
  private static ReplayResult oneRun(
      BlockCorpus corpus,
      Path tablesFile,
      int networkId,
      LedgerPoint basePoint,
      RawUtxoStore rawUtxo,
      ProtocolParams pparams,
      Validate validate,
      boolean mempoolOn,
      GovState seedGovState,
      byte[] stateBytes,
      String net)
      throws IOException {
    Path tmp = Files.createTempDirectory("replay-run");
    // The overlay is closed with the pass (fds, mapped runs, single-writer dir lock; ZD69).
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(tmp.resolve("immutable")), 2160);
        LsmUtxoStore overlay =
            LsmUtxoStore.create(tmp.resolve("overlay-lsm"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(tablesFile, networkId, rawUtxo, overlay, basePoint, null);

      BlockValidator validator =
          validate == Validate.NONE
              ? null
              : new BlockValidator(
                  utxo.liveView(), pparams, networkId, validate == Validate.ENFORCE);

      // Phase-2: wire the network SlotTime so the ScriptContext validity interval is built in POSIX
      // time (the ledger's unit) — mirroring the production follow path (FullNodeMain). Without it,
      // the validator emits RAW SLOTS, and every time-locked validator (DEX deadline checks) reads
      // a
      // ~10^8 slot where the node sees a ~10^12 POSIX ms, diverging the script's branch and budget.
      // A benchmark replays the PRODUCTION code path. Unknown-network (synthetic) corpora keep the
      // legacy raw-slot path.
      if (validator != null) {
        slotTimeForNetwork(net).ifPresent(validator::setSlotTime);
      }

      // GOV: when validating, track the live gov-state (seeded from the snapshot, folded as blocks
      // replay) and wire it into the monitor so DisallowedVoters resolves each voted action. The
      // tracker joins the sink AFTER the UTxO; adoptDecodedBlock validates before feeding the sink,
      // so at check(N) the tracker holds the parent (N-1) state the block's votes reference.
      BlockSink sink = utxo;
      if (validator != null) {
        GovernanceTracker govTracker =
            new GovernanceTracker(seedGovState, VoteDelegationState.EMPTY);
        validator.setGovStateSource(govTracker::govState);
        sink = new CompositeBlockSink(List.of(utxo, govTracker));
      }

      Mempool mempool = null;
      if (mempoolOn) {
        mempool = new Mempool(utxo.liveView(), pparams, networkId, 1L << 24);
        mempool.setCurrentSlot(basePoint.slot());
      }

      // G1 offline header gate: when validating, also run the Praos header monitor (CONS-1), seeded
      // from the snapshot's PraosState exactly as FullNodeMain does — so replaying a corpus that
      // crosses real epoch boundaries proves bean's header validation (η evolution, KES/VRF/ocert)
      // is divergence-clean past a boundary, offline. Leadership σ is deferred past the snapshot
      // epoch (no live distribution wired here); σ is separately proven by LedgerStateCrossCheckIT.
      HeaderMonitor headerMonitor = null;
      if (validate != Validate.NONE && stateBytes != null) {
        long magic = NetworkTarget.resolve(net).magic();
        headerMonitor =
            new HeaderMonitor(
                SnapshotLoader.loadNonces(stateBytes),
                SnapshotLoader.loadEpoch(stateBytes),
                EpochSchedule.forNetwork(net),
                SnapshotLoader.loadPoolDistr(stateBytes),
                SnapshotLoader.loadOcertCounters(stateBytes),
                HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF,
                HeaderMonitor.randomnessStabilisationWindow(HeaderMonitor.securityParam(magic)),
                HeaderMonitor.SLOTS_PER_KES_PERIOD,
                HeaderMonitor.MAX_KES_EVOLUTIONS);
      }

      long gc0 = gcMillis();
      RecordingStageTimer timer = new RecordingStageTimer();
      ReplayResult r = replayOnce(corpus, chainDb, sink, mempool, validator, headerMonitor, timer);
      long gc = gcMillis() - gc0;
      long heap = heapUsedBytes(); // after the pass (a GC is forced inside)
      return r.withCorrect(r.correct() && utxo.currentPoint().slot() == corpus.tipSlot())
          .withHeapGc(heap, gc)
          .withHeaderStats(
              headerMonitor != null ? headerMonitor.divergenceCount() : 0,
              headerMonitor != null ? headerMonitor.ocertViolationCount() : 0,
              headerMonitor != null ? headerMonitor.futureProtocolVersionCount() : 0,
              headerMonitor != null ? headerMonitor.leiosCertCrossEpochCount() : 0);
    } finally {
      deleteRecursively(tmp);
    }
  }

  // ── metrics JSON ─────────────────────────────────────────────────────────

  private static String toJson(
      String corpusName,
      BlockCorpus corpus,
      Validate validate,
      boolean mempoolOn,
      List<ReplayResult> results) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("corpus", corpusName);
    m.put("network", corpus.network());
    m.put("blocks", corpus.size());
    m.put("slots", corpus.endSlot() - corpus.startSlot());
    m.put("bytes", corpus.totalBytes());

    Map<String, Object> config = new LinkedHashMap<>();
    config.put("validate", validate.name().toLowerCase());
    config.put("witness", "serial"); // parallel witness verification is a later increment (T2)
    config.put("mempool", mempoolOn ? "on" : "off");
    config.put("runs", results.size());
    m.put("config", config);

    Map<String, Object> env = new LinkedHashMap<>();
    env.put("jdk", System.getProperty("java.version"));
    env.put("cpuCores", Runtime.getRuntime().availableProcessors());
    env.put("os", System.getProperty("os.name"));
    m.put("env", env);

    List<Object> runArr = new ArrayList<>();
    double[] bps = new double[results.size()];
    for (int i = 0; i < results.size(); i++) {
      ReplayResult r = results.get(i);
      double secs = r.wallNanos() / 1e9;
      double blocksPerSec = secs > 0 ? r.blocks() / secs : 0;
      bps[i] = blocksPerSec;
      Map<String, Object> ro = new LinkedHashMap<>();
      ro.put("run", i);
      ro.put("wallMs", round(r.wallNanos() / 1e6));
      ro.put("blocksPerSec", round(blocksPerSec));
      ro.put("slotsPerSec", round(secs > 0 ? r.slots() / secs : 0));
      ro.put("mbPerSec", round(secs > 0 ? r.bytes() / 1e6 / secs : 0));
      Map<String, Object> stages = new LinkedHashMap<>();
      for (Map.Entry<StageTimer.Stage, Long> e : r.stageNanos().entrySet()) {
        stages.put(e.getKey().name().toLowerCase(), round(e.getValue() / 1e6));
      }
      ro.put("stageMs", stages);
      ro.put("heapMb", round(r.heapUsedBytes() / 1e6));
      ro.put("gcMs", r.gcMillis());
      ro.put("correct", r.correct());
      // G1 offline header gate: bean's own header divergences across the replayed range (0 when
      // header validation is off). Zero across real epoch boundaries is the gate.
      Map<String, Object> hdr = new LinkedHashMap<>();
      hdr.put("divergences", r.headerDivergences());
      hdr.put("ocertViolations", r.ocertViolations());
      hdr.put("futureProtocolVersions", r.futureProtocolVersions());
      hdr.put("leiosCertCrossEpoch", r.leiosCertCrossEpoch());
      ro.put("headerValidation", hdr);
      ro.put("leiosSubtxExUnits", r.leiosSubtxExUnits());
      ro.put("leiosInvalidArm", r.leiosInvalidArm());
      runArr.add(ro);
    }
    m.put("runs", runArr);

    // Summary excludes run 0 (warm-up) when there is more than one run.
    double[] measured = results.size() > 1 ? Arrays.copyOfRange(bps, 1, bps.length) : bps;
    double median = median(measured);
    Map<String, Object> summary = new LinkedHashMap<>();
    summary.put("measuredRuns", measured.length);
    summary.put("medianBlocksPerSec", round(median));
    summary.put("madBlocksPerSec", round(mad(measured, median)));
    summary.put("minBlocksPerSec", round(min(measured)));
    boolean allCorrect = results.stream().allMatch(ReplayResult::correct);
    summary.put("correct", allCorrect);
    m.put("summary", summary);
    return Json.write(m);
  }

  // ── small helpers ────────────────────────────────────────────────────────

  private static double median(double[] xs) {
    if (xs.length == 0) {
      return 0;
    }
    double[] s = xs.clone();
    Arrays.sort(s);
    int n = s.length;
    return n % 2 == 1 ? s[n / 2] : (s[n / 2 - 1] + s[n / 2]) / 2.0;
  }

  /** Median absolute deviation — a robust spread that is not skewed by one outlier run. */
  private static double mad(double[] xs, double median) {
    if (xs.length == 0) {
      return 0;
    }
    double[] dev = new double[xs.length];
    for (int i = 0; i < xs.length; i++) {
      dev[i] = Math.abs(xs[i] - median);
    }
    return median(dev);
  }

  private static double min(double[] xs) {
    double m = Double.MAX_VALUE;
    for (double x : xs) {
      m = Math.min(m, x);
    }
    return xs.length == 0 ? 0 : m;
  }

  private static double round(double v) {
    return Math.round(v * 1000.0) / 1000.0;
  }

  private static long gcMillis() {
    long t = 0;
    for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
      long c = b.getCollectionTime();
      if (c > 0) {
        t += c;
      }
    }
    return t;
  }

  private static long heapUsedBytes() {
    System.gc(); // settle the heap so the reading reflects live state, not transient garbage
    Runtime rt = Runtime.getRuntime();
    return rt.totalMemory() - rt.freeMemory();
  }

  private static void deleteRecursively(Path dir) {
    try (var paths = Files.walk(dir)) {
      paths
          .sorted((a, b) -> b.getNameCount() - a.getNameCount())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException ignored) {
                  // best-effort temp cleanup
                }
              });
    } catch (IOException ignored) {
      // best-effort temp cleanup
    }
  }
}
