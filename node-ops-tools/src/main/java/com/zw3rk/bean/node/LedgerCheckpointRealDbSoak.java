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

import com.zw3rk.bean.diagnostics.CheckpointDiagnostics;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.FoldCompleted;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.ImmutableFrontier;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakEvent;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakObserver;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakRequest;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakResult;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakStatus;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.SettledWriter;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.SnapshotLoaded;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.SoakConfiguration;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Offline real-ImmutableDb VERIFY soak for #157, implemented only through the supported checkpoint
 * diagnostics boundary.
 *
 * <p>The command retains its historical {@code -Dsoak.*} and argv forms and its 0/1/2 exit
 * contract: clean, divergence, and setup/usage error respectively.
 */
public final class LedgerCheckpointRealDbSoak {

  private static final long MAX_SNAPSHOT_BYTES = Integer.MAX_VALUE - 1L;
  private static final long MAX_ON_DISK_BYTES = 16L * 1024L * 1024L * 1024L * 1024L;
  private static final long MAX_BLOCKS_SCANNED = 1_000_000_000L;
  private static final long MAX_IMMUTABLE_ENTRIES = 100_000_000L;

  private LedgerCheckpointRealDbSoak() {}

  public static void main(String[] args) throws Exception {
    System.exit(run(Args.parse(args), System.out, System.err));
  }

  /**
   * Run from {@code -Dsoak.*} system properties, preserving the integration soak's callable entry
   * point without exiting the JVM.
   */
  public static int runFromProperties() throws Exception {
    return run(Args.parse(new String[0]), System.out, System.err);
  }

  static int run(Args args, PrintStream out, PrintStream err) throws Exception {
    if (args.immutableDb() == null || args.snapshot() == null) {
      err.println(
          "usage: LedgerCheckpointRealDbSoak --immutable-db <path> --snapshot <dir>"
              + " [--network preprod|preview|mainnet] [--work-dir <dir>] [--k <int>]");
      err.println(
          "   or: -Dsoak.immutabledb=<path> -Dsoak.snapshot=<dir> [-Dsoak.network=preprod]");
      return 2;
    }

    long magic = magicOf(args.network());
    Path workDirectory =
        args.workDirectory() != null
            ? args.workDirectory()
            : Files.createTempDirectory("bean-157-soak-");
    out.printf(
        "🫘 #157 real-db VERIFY soak%n  network=%s (magic %d)%n  immutable-db=%s%n  snapshot=%s%n",
        args.network(), magic, args.immutableDb(), args.snapshot());

    var request =
        new RealDbSoakRequest(
            args.immutableDb(),
            args.snapshot(),
            args.network(),
            workDirectory,
            args.volatileDepth(),
            MAX_SNAPSHOT_BYTES,
            MAX_ON_DISK_BYTES,
            MAX_BLOCKS_SCANNED,
            MAX_ON_DISK_BYTES,
            MAX_IMMUTABLE_ENTRIES,
            Long.getLong("soak.boundary.stride", 1L),
            Integer.getInteger("soak.shadow.max", 6),
            Integer.getInteger("soak.shadow.retire-after", 3),
            Boolean.parseBoolean(System.getProperty("soak.settled-checkpointer", "true")));
    LegacyProgress legacy = new LegacyProgress(out, err, workDirectory);
    RealDbSoakResult result = CheckpointDiagnostics.runRealDbSoak(request, out, legacy);
    if (result.status() == RealDbSoakStatus.SETUP_ERROR) {
      err.println("✗ " + result.detail());
      return result.legacyExitCode();
    }
    printSummary(result, legacy.snapshotBaseEpoch, legacy.foldNanos, out);
    return result.legacyExitCode();
  }

  private static void printSummary(
      RealDbSoakResult result, long snapshotBaseEpoch, long foldNanos, PrintStream out) {
    double seconds = foldNanos / 1e9;
    out.println();
    out.println("━━━━━━━━━━━━━━━ #157 REAL-DB VERIFY SOAK RESULT ━━━━━━━━━━━━━━━");
    out.printf(
        "  snapshot base : slot %d (epoch %d)%n", result.snapshotBaseSlot(), snapshotBaseEpoch);
    out.printf("  immutable tip : slot %d%n", result.immutableTipSlot());
    out.printf(
        "  blocks folded : %d (%.1fs, %.0f blk/s)%n",
        result.blocksFolded(), seconds, seconds > 0 ? result.blocksFolded() / seconds : 0.0);
    out.printf("  boundaries    : %d crossed%n", result.boundariesCrossed());
    out.printf(
        "  re-derive gate: %d check(s), %d divergence(s)%n",
        result.rederiveChecks(), result.rederiveDivergences());
    out.printf(
        "  tail-fold gate: %d shadow-boundary crossing(s), %d divergence(s), tip %s%n",
        result.shadowCrossings(),
        result.shadowDivergences(),
        result.tipShadowMatch() ? "MATCH" : "DIVERGED");
    if (!result.settledWriterMatch()) {
      out.println("  settled-checkpointer: DIVERGED at the settled tip");
    }
    out.println("  ────────────────────────────────────────────────────────");
    if (result.clean()) {
      out.printf("  ✅ RESULT: %d boundaries, 0 divergence%n", result.boundariesCrossed());
    } else {
      int divergences =
          result.rederiveDivergences()
              + result.shadowDivergences()
              + (result.settledWriterMatch() ? 0 : 1);
      out.printf(
          "  🚨 RESULT: %d boundaries, %d DIVERGENCE(S) — DO NOT flip TRUST%n",
          result.boundariesCrossed(), divergences);
    }
    out.println("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━");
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

  private static final class LegacyProgress implements RealDbSoakObserver {
    private final PrintStream out;
    private final PrintStream err;
    private final Path workDirectory;
    private long snapshotBaseSlot = -1;
    private long snapshotBaseEpoch = -1;
    private long foldNanos;

    private LegacyProgress(PrintStream out, PrintStream err, Path workDirectory) {
      this.out = out;
      this.err = err;
      this.workDirectory = workDirectory;
    }

    @Override
    public void onEvent(RealDbSoakEvent event) {
      switch (event) {
        case SnapshotLoaded snapshot -> {
          snapshotBaseSlot = snapshot.baseSlot();
          snapshotBaseEpoch = snapshot.baseEpoch();
          out.printf(
              "  snapshot base: slot %d (epoch %d), tables=%s%n",
              snapshot.baseSlot(), snapshot.baseEpoch(), snapshot.tablesFile());
          out.printf("  work-dir: %s%n", workDirectory);
        }
        case ImmutableFrontier immutable -> {
          out.printf(
              "  immutable: %d block(s), earliest slot %s, settled tip slot %d (epoch %d)%n",
              immutable.blocks(),
              immutable.earliestSlot().isPresent()
                  ? Long.toString(immutable.earliestSlot().orElseThrow())
                  : "?",
              immutable.tipSlot(),
              immutable.tipEpoch());
          if (immutable.earliestSlot().isPresent()
              && immutable.earliestSlot().orElseThrow() <= snapshotBaseSlot) {
            printEarliestImmutableWarning(
                err, immutable.earliestSlot().orElseThrow(), snapshotBaseSlot);
          }
        }
        case SoakConfiguration config ->
            out.printf(
                "  config: boundary-stride=%d, shadow-max=%d%n",
                config.boundaryStride(), config.maxShadows());
        case FoldCompleted completed -> foldNanos = completed.elapsedNanos();
        case SettledWriter settled -> printSettledWriter(settled);
        default -> throw new IllegalArgumentException("unknown real-db soak event: " + event);
      }
    }

    private void printSettledWriter(SettledWriter settled) {
      if (settled.writtenSlot().isEmpty()) {
        out.println(
            "  settled-checkpointer: did not write (fold gap or η not aligned) — no divergence,"
                + " but no tip cross-check either");
        return;
      }
      long slot = settled.writtenSlot().orElseThrow();
      if (settled.sigmaMatch() && settled.governanceMatch()) {
        out.printf(
            "  settled-checkpointer: independent σ+gov fold BYTE-EXACT vs the main fold at settled"
                + " slot %d ✅%n",
            slot);
        return;
      }
      if (!settled.sigmaMatch()) {
        out.printf(
            "🚨 settled-checkpointer σ diverged @slot %d: %s%n", slot, settled.sigmaDifference());
      }
      if (!settled.governanceMatch()) {
        out.printf(
            "🚨 settled-checkpointer gov diverged @slot %d: %s%n",
            slot, settled.governanceDifference());
      }
    }
  }

  static void printEarliestImmutableWarning(
      PrintStream err, long earliestImmutableSlot, long snapshotBaseSlot) {
    err.printf(
        "⚠ the ImmutableDb's earliest block (slot %d) is at or below the snapshot base"
            + " (slot %d). The off-heap overlay's resume-slot guard skips blocks at/below"
            + " the base, so the incremental-stake re-derivation would see no post-base"
            + " outputs. Point --snapshot at a snapshot STRICTLY BELOW the db's first"
            + " block.%n",
        earliestImmutableSlot, snapshotBaseSlot);
  }

  private record Args(
      Path immutableDb, Path snapshot, String network, Path workDirectory, int volatileDepth) {

    private static Args parse(String[] argv) {
      Path immutableDb = pathProperty("soak.immutabledb");
      Path snapshot = pathProperty("soak.snapshot");
      String network = System.getProperty("soak.network", "preprod");
      Path workDirectory = pathProperty("soak.workdir");
      int volatileDepth = Integer.getInteger("soak.k", 2160);
      for (int index = 0; index < argv.length; index++) {
        switch (argv[index]) {
          case "--immutable-db" -> immutableDb = Path.of(argv[++index]);
          case "--snapshot" -> snapshot = Path.of(argv[++index]);
          case "--network" -> network = argv[++index];
          case "--work-dir" -> workDirectory = Path.of(argv[++index]);
          case "--k" -> volatileDepth = Integer.parseInt(argv[++index]);
          default -> System.err.println("ignoring unknown arg: " + argv[index]);
        }
      }
      return new Args(immutableDb, snapshot, network, workDirectory, volatileDepth);
    }

    private static Path pathProperty(String key) {
      String value = System.getProperty(key);
      return value == null || value.isBlank() ? null : Path.of(value);
    }
  }
}
