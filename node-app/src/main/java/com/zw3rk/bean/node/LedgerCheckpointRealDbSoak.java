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

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine.RestoredTrackers;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The runnable <b>offline real-ImmutableDb VERIFY soak</b> for #157 (the reusable engine lives in
 * {@link LedgerCheckpointSoakEngine}; this is the production wiring around it). It opens a real
 * settled {@link ImmutableDb}, seeds σ + governance from a Mithril snapshot exactly as {@code
 * FullNodeMain} boots, and replays {@code (snapshot → immutable-tip]} through the <b>production</b>
 * σ+gov fold, driving the #157 checkpoint machinery so that at every settled epoch boundary it:
 *
 * <ul>
 *   <li>writes the fresh fold's σ+gov through the real {@link LedgerCheckpointStore}, loads it
 *       back, runs the four-predicate {@link LedgerCheckpointResume#validate boot gate}, then
 *       <b>restores σ and re-derives the incremental UTxO stake from the overlay via the exact
 *       production TRUST-resume path</b> ({@link FullNodeMain#buildLedgerStateTracker}) — the path
 *       a live VERIFY run never exercises — and asserts it re-encodes byte-exact vs the fresh fold;
 *       and
 *   <li>keeps a restored tracker folding {@code (boundary, tip]} forward, asserting byte-exact
 *       σ+gov vs the fresh fold across every later boundary and at the tip.
 * </ul>
 *
 * <p>It additionally drives the real {@link SettledLedgerCheckpointer} — the production settled-tip
 * writer — over the whole chain and confirms its independent σ+gov fold matches the main fold at
 * the settled tip (the write side, mirroring {@code Synthetic157VerifySoakTest} "Attack 1" over
 * real data).
 *
 * <p><b>Package placement.</b> The class lives in {@code com.zw3rk.bean.node} (not the {@code
 * .checkpoint} sub-package) solely so it can call the package-private production seeding helpers
 * ({@link FullNodeMain#buildLedgerStateTracker}, {@code NodeBootstrap.loadSnapshotBundle}, {@code
 * StorageWiring.buildLiveUtxo}) verbatim — so the soak's fold is byte-identical to a real boot, not
 * a re-implementation.
 *
 * <p><b>OFFLINE.</b> No network, no {@code --ledger-peers}: it reads only the on-disk {@link
 * ImmutableDb} + the Mithril snapshot. Invocation:
 *
 * <pre>
 *   --immutable-db &lt;path to db/&lt;net&gt;/immutable&gt;   (or -Dsoak.immutabledb=)
 *   --snapshot     &lt;Mithril snapshot dir with state+tables&gt;  (or -Dsoak.snapshot=)
 *   --network      preprod|preview|mainnet                (or -Dsoak.network=, default preprod)
 *   --work-dir     &lt;scratch dir&gt;   (optional; default a fresh temp dir — overlay + checkpoints)
 *   --k            &lt;volatile depth&gt; (optional; default 2160 — only affects the ChainDb reader)
 *   -Dsoak.boundary.stride=N  -Dsoak.shadow.max=M  -Dsoak.settled-checkpointer=true|false
 * </pre>
 *
 * Exit code is 0 on {@code 0 divergence}, 1 on any DIVERGENCE (so a CI wrapper / operator sees the
 * gate result directly).
 */
public final class LedgerCheckpointRealDbSoak {

  private LedgerCheckpointRealDbSoak() {}

  private static final LedgerPoint GENESIS_POINT = new LedgerPoint(0, new byte[32]);

  public static void main(String[] args) throws Exception {
    System.exit(run(Args.parse(args)));
  }

  /**
   * Run the soak from {@code -Dsoak.*} system properties (no argv) — the entrypoint the gated
   * integration test calls. Returns the same exit code as {@link #run(Args)} (0 clean, 1
   * divergence, 2 setup error / missing inputs).
   */
  public static int runFromProperties() throws Exception {
    return run(Args.parse(new String[0]));
  }

  /**
   * The soak proper. Returns an exit code: 0 = clean (0 divergence), 1 = at least one DIVERGENCE, 2
   * = usage / setup error (missing inputs, empty db, unseedable tracker). Never calls {@code
   * System.exit} so it is callable from a test.
   */
  static int run(Args a) throws Exception {
    if (a.immutableDb == null || a.snapshot == null) {
      System.err.println(
          "usage: LedgerCheckpointRealDbSoak --immutable-db <path> --snapshot <dir>"
              + " [--network preprod|preview|mainnet] [--work-dir <dir>] [--k <int>]");
      System.err.println(
          "   or: -Dsoak.immutabledb=<path> -Dsoak.snapshot=<dir> [-Dsoak.network=preprod]");
      return 2;
    }

    String network = a.network;
    long magic = magicOf(network);
    int networkId = magic == 764824073L ? 1 : 0;
    EpochSchedule epochs = EpochSchedule.forNetwork(network);

    System.out.printf(
        "🫘 #157 real-db VERIFY soak%n  network=%s (magic %d)%n  immutable-db=%s%n  snapshot=%s%n",
        network, magic, a.immutableDb, a.snapshot);

    // (1) Load the Mithril snapshot exactly as a boot does (WARN_ONLY: this is an offline analysis
    // of
    // a db the operator vouches for, not a public-producer boot).
    com.zw3rk.bean.diagnostics.internal.SnapshotBundleLoader.Bundle snap =
        NodeBootstrap.loadSnapshotBundle(a.snapshot, null, /* insecureSnapshot= */ false);
    byte[] snapshotStateBytes = snap.stateBytes();
    LedgerPoint basePoint = snap.basePoint();
    Path tablesFile = snap.tablesFile();
    if (snapshotStateBytes == null || basePoint == null || tablesFile == null) {
      System.err.printf(
          "✗ snapshot at %s did not yield state+tables+chain-point (state=%b, base=%b,"
              + " tables=%b)%n",
          a.snapshot, snapshotStateBytes != null, basePoint != null, tablesFile != null);
      return 2;
    }
    System.out.printf(
        "  snapshot base: slot %d (epoch %d), tables=%s%n",
        basePoint.slot(), epochs.epochOf(basePoint.slot()), tablesFile);

    // (2) Scratch dir for the off-heap overlay + the on-disk checkpoint/nonce sidecars. Start the
    // overlay FRESH at the snapshot base each run — remove any prior overlay/checkpoint state so a
    // rerun cannot resume a stale overlay ahead of the base (the base index cache under utxo/ is
    // kept
    // to skip the expensive tables rebuild).
    Path workDir = a.workDir != null ? a.workDir : Files.createTempDirectory("bean-157-soak-");
    Files.createDirectories(workDir);
    cleanOverlayState(workDir);
    System.out.printf("  work-dir: %s%n", workDir);

    ImmutableDb immutable = new ImmutableDb(a.immutableDb);
    ChainDb chainDb = new ChainDb(immutable, a.k);
    try {
      Optional<StoredBlock> tip = chainDb.settledTip();
      if (tip.isEmpty()) {
        System.err.printf("✗ the ImmutableDb at %s is empty (no settled blocks)%n", a.immutableDb);
        return 2;
      }
      Optional<StoredBlock> first = chainDb.next(null);
      System.out.printf(
          "  immutable: %d block(s), earliest slot %s, settled tip slot %d (epoch %d)%n",
          chainDb.size(),
          first.map(b -> Long.toString(b.slotNo())).orElse("?"),
          tip.get().slotNo(),
          epochs.epochOf(tip.get().slotNo()));
      if (first.isPresent() && first.get().slotNo() <= basePoint.slot()) {
        System.err.printf(
            "⚠ the ImmutableDb's earliest block (slot %d) is at or below the snapshot base (slot"
                + " %d). The off-heap overlay's resume-slot guard skips blocks at/below the base,"
                + " so the incremental-stake re-derivation would see no post-base outputs. Point"
                + " --snapshot at a snapshot STRICTLY BELOW the db's first block.%n",
            first.get().slotNo(), basePoint.slot());
      }

      // (3) Build the off-heap live UTxO (base index over the snapshot tables + a fresh LSM overlay
      // at the base) exactly as boot does.
      com.zw3rk.bean.diagnostics.internal.SnapshotUtxoStores.Stores stores =
          StorageWiring.buildLiveUtxo(
              workDir, tablesFile, networkId, null, basePoint, GENESIS_POINT);
      LiveUtxo overlay = stores.snapshotUtxo();
      if (overlay == null) {
        System.err.println("✗ could not build the off-heap live UTxO from the snapshot tables");
        return 2;
      }

      // (4) Seed the FRESH σ + gov trackers at the snapshot base — the exact production seed
      // (σ scans the overlay-at-base for its one-time incremental stake; do this BEFORE folding).
      LedgerStateTracker freshSigma =
          FullNodeMain.buildLedgerStateTracker(
              snapshotStateBytes, overlay, network, magic, Optional.empty(), null);
      if (freshSigma == null) {
        System.err.println(
            "✗ could not seed the ledger-state tracker from the snapshot (unsupported network /"
                + " missing system start?)");
        return 2;
      }
      final long lifetime =
          SnapshotLoader.loadGovActionLifetime(
              SnapshotLoader.rawProtocolParams(snapshotStateBytes));
      GovernanceTracker freshGov = seedGov(snapshotStateBytes, epochs, lifetime);

      // Seed the INDEPENDENT settled-checkpointer trackers NOW (overlay still at the base) so their
      // one-time incremental-stake scan matches the fresh σ's; the SettledLedgerCheckpointer then
      // folds them forward from tx bodies only (no overlay). Built here (not after the fold)
      // because
      // the fresh fold advances the overlay to the tip, after which a base-anchored σ seed is
      // impossible. Skipped when -Dsoak.settled-checkpointer=false (a second σ+gov seed + fold).
      boolean ranSettled =
          Boolean.parseBoolean(System.getProperty("soak.settled-checkpointer", "true"));
      LedgerStateTracker settledSigma =
          ranSettled
              ? FullNodeMain.buildLedgerStateTracker(
                  snapshotStateBytes, overlay, network, magic, Optional.empty(), null)
              : null;
      GovernanceTracker settledGov =
          ranSettled ? seedGov(snapshotStateBytes, epochs, lifetime) : null;

      // (5) The production restore factory — the EXACT TRUST-resume path: restore σ from the blob +
      // re-derive incremental stake from the overlay-at-boundary, and restore gov from the blob.
      LedgerCheckpointSoakEngine.RestoredTrackersFactory restoredFactory =
          (validated, overlayAtBoundary) -> {
            LedgerStateTracker rSigma =
                FullNodeMain.buildLedgerStateTracker(
                    snapshotStateBytes,
                    overlayAtBoundary,
                    network,
                    magic,
                    Optional.empty(),
                    null,
                    Optional.of(validated));
            GovStateCheckpointCodec.GovStateCheckpoint gc =
                LedgerCheckpointResume.restoreGovernance(validated);
            GovernanceTracker rGov =
                new GovernanceTracker(
                    gc.gov(), gc.voteDelegation(), epochs::epochOf, () -> lifetime);
            return new RestoredTrackers(rSigma, rGov);
          };

      LedgerCheckpointSoakEngine.Config config = LedgerCheckpointSoakEngine.configFromProperties();
      System.out.printf(
          "  config: boundary-stride=%d, shadow-max=%d%n",
          config.boundaryStride(), config.shadowMax());

      long t0 = System.nanoTime();
      LedgerCheckpointSoakEngine.SoakReport report =
          LedgerCheckpointSoakEngine.run(
              chainDb,
              overlay,
              freshSigma,
              freshGov,
              epochs,
              basePoint,
              workDir,
              restoredFactory,
              config,
              System.out);
      double secs = (System.nanoTime() - t0) / 1e9;

      // (6) Drive the REAL production SettledLedgerCheckpointer over the whole chain (its
      // independent
      // settled-tip σ+gov fold) and confirm it matches the fresh fold at the settled tip.
      boolean settledOk = true;
      if (ranSettled && settledSigma != null) {
        settledOk =
            runSettledCheckpointer(
                chainDb,
                workDir,
                settledSigma,
                settledGov,
                freshSigma,
                freshGov,
                epochs,
                basePoint);
      }

      printSummary(report, secs, settledOk);
      return report.clean() && settledOk ? 0 : 1;
    } finally {
      chainDb.close();
    }
  }

  /**
   * Seed a governance tracker from the snapshot's ConwayGovState + vote delegations (boot path).
   */
  private static GovernanceTracker seedGov(
      byte[] snapshotStateBytes, EpochSchedule epochs, long lifetime) {
    var govSeed =
        SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(snapshotStateBytes));
    VoteDelegationState voteDeleg;
    try {
      voteDeleg =
          VoteDelegationState.ofDelegations(SnapshotLoader.loadVoteDelegations(snapshotStateBytes));
    } catch (RuntimeException e) {
      System.err.println("  vote delegations unavailable (seeding empty): " + e);
      voteDeleg = VoteDelegationState.EMPTY;
    }
    return new GovernanceTracker(govSeed.govState(), voteDeleg, epochs::epochOf, () -> lifetime);
  }

  /**
   * Drive the REAL production {@link SettledLedgerCheckpointer} (seeded at the snapshot base, folds
   * tx bodies only) over the whole settled chain, then load the {@link LedgerCheckpoint} it wrote
   * at the settled tip and confirm its σ+gov match the fresh fold's state at the tip ("Attack 1"
   * over real data). A separate scratch dir isolates it from the engine's per-boundary sidecars; a
   * matching #78 η checkpoint at the settled tip lets {@code advance()}'s consistency gate fire.
   *
   * @param freshSigma the fresh fold's σ tracker, now at the settled/immutable tip
   * @param freshGov the fresh fold's gov tracker, now at the tip
   * @return true when the written σ+gov are byte-exact vs the fresh fold at the tip (or the write
   *     was legitimately skipped); false on a byte divergence
   */
  private static boolean runSettledCheckpointer(
      ChainDb chainDb,
      Path workDir,
      LedgerStateTracker settledSigma,
      GovernanceTracker settledGov,
      LedgerStateTracker freshSigma,
      GovernanceTracker freshGov,
      EpochSchedule epochs,
      LedgerPoint basePoint)
      throws Exception {
    Path settledDir = workDir.resolve("settled-checkpointer");
    Files.createDirectories(settledDir);
    StoredBlock tip = chainDb.settledTip().orElseThrow();
    // The #78 η sidecar keyed to the settled tip — advance() only writes when η aligns (never a
    // torn
    // set). Neutral nonces suffice; only the point is cross-checked.
    new PraosNonceCheckpoint(
            tip.slotNo(),
            tip.hash(),
            epochs.epochOf(tip.slotNo()),
            new PraosNonces(
                Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL),
            Map.of())
        .writeTo(PraosNonceCheckpoint.defaultPath(settledDir));

    SettledLedgerCheckpointer ck =
        new SettledLedgerCheckpointer(settledSigma, settledGov, settledDir, basePoint);
    Optional<Long> wrote = ck.advance(chainDb);
    if (wrote.isEmpty()) {
      System.out.println(
          "  settled-checkpointer: did not write (fold gap or η not aligned) — no divergence, but"
              + " no tip cross-check either");
      return true;
    }

    LedgerCheckpoint loaded = LedgerCheckpointStore.load(settledDir).orElseThrow();
    byte[] freshTipSigma = LedgerStateCheckpointCodec.encode(freshSigma.ledgerState().snapshot());
    byte[] freshTipGov =
        GovStateCheckpointCodec.encode(freshGov.govState(), freshGov.delegationState());
    boolean sigOk = Arrays.equals(loaded.sigma(), freshTipSigma);
    boolean govOk = Arrays.equals(loaded.governance(), freshTipGov);
    if (sigOk && govOk) {
      System.out.printf(
          "  settled-checkpointer: independent σ+gov fold BYTE-EXACT vs the main fold at settled"
              + " slot %d ✅%n",
          wrote.get());
    } else {
      if (!sigOk) {
        System.out.printf(
            "🚨 settled-checkpointer σ diverged @slot %d: %s%n",
            wrote.get(), LedgerCheckpointSoakEngine.describeDiff(freshTipSigma, loaded.sigma()));
      }
      if (!govOk) {
        System.out.printf(
            "🚨 settled-checkpointer gov diverged @slot %d: %s%n",
            wrote.get(), LedgerCheckpointSoakEngine.describeDiff(freshTipGov, loaded.governance()));
      }
    }
    return sigOk && govOk;
  }

  private static void printSummary(
      LedgerCheckpointSoakEngine.SoakReport r, double secs, boolean settledOk) {
    System.out.println();
    System.out.println("━━━━━━━━━━━━━━━ #157 REAL-DB VERIFY SOAK RESULT ━━━━━━━━━━━━━━━");
    System.out.printf(
        "  snapshot base : slot %d (epoch %d)%n", r.snapshotBaseSlot(), r.snapshotBaseEpoch());
    System.out.printf("  immutable tip : slot %d%n", r.immutableTipSlot());
    System.out.printf(
        "  blocks folded : %d (%.1fs, %.0f blk/s)%n",
        r.blocksFolded(), secs, secs > 0 ? r.blocksFolded() / secs : 0.0);
    System.out.printf("  boundaries    : %d crossed%n", r.boundariesCrossed());
    System.out.printf(
        "  re-derive gate: %d check(s), %d divergence(s)%n",
        r.rederiveChecks(), r.rederiveDivergences());
    System.out.printf(
        "  tail-fold gate: %d shadow-boundary crossing(s), %d divergence(s), tip %s%n",
        r.shadowCrossings(), r.shadowDivergences(), r.tipShadowMatch() ? "MATCH" : "DIVERGED");
    if (!settledOk) {
      System.out.println("  settled-checkpointer: DIVERGED at the settled tip");
    }
    System.out.println("  ────────────────────────────────────────────────────────");
    if (r.clean() && settledOk) {
      System.out.printf("  ✅ RESULT: %d boundaries, 0 divergence%n", r.boundariesCrossed());
    } else {
      System.out.printf(
          "  🚨 RESULT: %d boundaries, %d DIVERGENCE(S) — DO NOT flip TRUST%n",
          r.boundariesCrossed(), r.totalDivergences() + (settledOk ? 0 : 1));
    }
    System.out.println("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━");
  }

  private static long magicOf(String network) {
    return switch (network) {
      case "preprod" -> 1L;
      case "preview" -> 2L;
      case "mainnet" -> 764824073L;
      case "leios" -> 164L;
      default -> throw new IllegalArgumentException("unknown network: " + network);
    };
  }

  /**
   * Remove the overlay + checkpoint sidecars so the overlay starts fresh at the base (keeps utxo/).
   */
  private static void cleanOverlayState(Path workDir) throws Exception {
    for (String name :
        new String[] {
          "utxo-overlay-lsm",
          "utxo-overlay-lsm-point",
          LedgerCheckpointStore.FILE_NAME,
          "praos-nonce"
        }) {
      deleteRecursively(workDir.resolve(name));
    }
  }

  private static void deleteRecursively(Path p) throws Exception {
    if (!Files.exists(p)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(p)) {
      walk.sorted(Comparator.reverseOrder()).forEach(LedgerCheckpointRealDbSoak::deleteQuiet);
    }
  }

  private static void deleteQuiet(Path p) {
    try {
      Files.deleteIfExists(p);
    } catch (Exception ignore) {
      // best-effort scratch cleanup
    }
  }

  /** Minimal arg holder. */
  private record Args(Path immutableDb, Path snapshot, String network, Path workDir, int k) {
    static Args parse(String[] argv) {
      Path immutableDb = pathProp("soak.immutabledb");
      Path snapshot = pathProp("soak.snapshot");
      String network = System.getProperty("soak.network", "preprod");
      Path workDir = pathProp("soak.workdir");
      int k = Integer.getInteger("soak.k", 2160);
      for (int i = 0; i < argv.length; i++) {
        switch (argv[i]) {
          case "--immutable-db" -> immutableDb = Path.of(argv[++i]);
          case "--snapshot" -> snapshot = Path.of(argv[++i]);
          case "--network" -> network = argv[++i];
          case "--work-dir" -> workDir = Path.of(argv[++i]);
          case "--k" -> k = Integer.parseInt(argv[++i]);
          default -> System.err.println("ignoring unknown arg: " + argv[i]);
        }
      }
      return new Args(immutableDb, snapshot, network, workDir, k);
    }

    private static Path pathProp(String key) {
      String v = System.getProperty(key);
      return v == null || v.isBlank() ? null : Path.of(v);
    }
  }
}
