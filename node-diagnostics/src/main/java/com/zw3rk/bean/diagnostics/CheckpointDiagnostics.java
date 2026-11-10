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
package com.zw3rk.bean.diagnostics;

import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.diagnostics.snapshot.RealDbSoakRunner;
import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Stable, JDK-only access to the node's persisted ledger checkpoint.
 *
 * <p>The checkpoint implementation deliberately remains behind this boundary: operator tools do not
 * need to depend on chain-database, ledger-state, or storage-engine types merely to inspect or copy
 * a checkpoint.
 */
public final class CheckpointDiagnostics {

  private static final int BLOCK_HASH_BYTES = 32;

  private CheckpointDiagnostics() {}

  /**
   * A checkpoint snapshot suitable for diagnostics and offline tooling.
   *
   * <p>All arrays are copied on construction and access.
   */
  public record Snapshot(long slot, byte[] hash, byte[] ledgerState, byte[] governance) {

    public Snapshot {
      if (slot < 0) {
        throw new IllegalArgumentException("slot must be non-negative");
      }
      Objects.requireNonNull(hash, "hash");
      Objects.requireNonNull(ledgerState, "ledgerState");
      Objects.requireNonNull(governance, "governance");
      if (hash.length != BLOCK_HASH_BYTES) {
        throw new IllegalArgumentException(
            "block hash must be exactly " + BLOCK_HASH_BYTES + " bytes");
      }
      hash = hash.clone();
      ledgerState = ledgerState.clone();
      governance = governance.clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public byte[] ledgerState() {
      return ledgerState.clone();
    }

    @Override
    public byte[] governance() {
      return governance.clone();
    }
  }

  /**
   * A compact byte-level comparison. {@code firstDifference} is {@code -1} when the inputs are
   * equal, otherwise it is the first differing index, or the common length when one is a prefix of
   * the other.
   */
  public record ByteDiff(
      boolean identical, int expectedBytes, int actualBytes, int firstDifference) {}

  /** Bounded, offline inputs for the real ImmutableDB checkpoint re-derivation soak. */
  public record RealDbSoakRequest(
      Path immutableDb,
      Path snapshot,
      String network,
      Path workDirectory,
      int volatileDepth,
      long maxSnapshotBytes,
      long maxTablesBytes,
      long maxBlocksScanned,
      long maxImmutableBytes,
      long maxImmutableEntries,
      long boundaryStride,
      int maxShadows,
      int shadowRetireAfter,
      boolean checkSettledWriter) {

    private static final long MAX_IN_MEMORY_BYTES = Integer.MAX_VALUE - 1L;
    private static final long MAX_ON_DISK_BYTES = 16L * 1024L * 1024L * 1024L * 1024L;
    private static final long MAX_SCAN_BLOCKS = 1_000_000_000L;
    private static final long MAX_IMMUTABLE_ENTRIES = 100_000_000L;
    private static final Set<String> NETWORKS = Set.of("preprod", "preview", "mainnet", "leios");

    public RealDbSoakRequest {
      immutableDb = normalizedPath(immutableDb, "immutableDb");
      snapshot = normalizedPath(snapshot, "snapshot");
      workDirectory = normalizedPath(workDirectory, "workDirectory");
      network = Objects.requireNonNull(network, "network").trim().toLowerCase(Locale.ROOT);
      if (!NETWORKS.contains(network)) {
        throw new IllegalArgumentException("network must be one of " + NETWORKS);
      }
      if (volatileDepth < 1 || volatileDepth > 100_000) {
        throw new IllegalArgumentException("volatileDepth must be in [1,100000]");
      }
      if (maxSnapshotBytes < 1 || maxSnapshotBytes > MAX_IN_MEMORY_BYTES) {
        throw new IllegalArgumentException(
            "maxSnapshotBytes must be in [1," + MAX_IN_MEMORY_BYTES + "]");
      }
      if (maxTablesBytes < 1 || maxTablesBytes > MAX_ON_DISK_BYTES) {
        throw new IllegalArgumentException(
            "maxTablesBytes must be in [1," + MAX_ON_DISK_BYTES + "]");
      }
      if (maxBlocksScanned < 1 || maxBlocksScanned > MAX_SCAN_BLOCKS) {
        throw new IllegalArgumentException(
            "maxBlocksScanned must be in [1," + MAX_SCAN_BLOCKS + "]");
      }
      if (maxImmutableBytes < 1 || maxImmutableBytes > MAX_ON_DISK_BYTES) {
        throw new IllegalArgumentException(
            "maxImmutableBytes must be in [1," + MAX_ON_DISK_BYTES + "]");
      }
      if (maxImmutableEntries < 1 || maxImmutableEntries > MAX_IMMUTABLE_ENTRIES) {
        throw new IllegalArgumentException(
            "maxImmutableEntries must be in [1," + MAX_IMMUTABLE_ENTRIES + "]");
      }
      if (boundaryStride < 1 || boundaryStride > 1_000_000) {
        throw new IllegalArgumentException("boundaryStride must be in [1,1000000]");
      }
      if (maxShadows < 0 || maxShadows > 1_024) {
        throw new IllegalArgumentException("maxShadows must be in [0,1024]");
      }
      if (shadowRetireAfter < 1 || shadowRetireAfter > 1_024) {
        throw new IllegalArgumentException("shadowRetireAfter must be in [1,1024]");
      }
      if (overlaps(workDirectory, immutableDb) || overlaps(workDirectory, snapshot)) {
        throw new IllegalArgumentException(
            "workDirectory and input paths must be separate non-containing trees");
      }
    }
  }

  /**
   * Stable outcome classification preserving the legacy command's 0/1/2 exit contract. {@code
   * INCONCLUSIVE} (3) is the settled-writer arm that could not compare: its scan budget was
   * exhausted or it wrote no checkpoint (ZD220/ZD221). It is neither a clean pass nor a
   * divergence, so a script branches on it: rerun with a larger budget or a longer immutable
   * range. A divergence found by the checkpoint arm still reports {@code DIVERGED}.
   */
  public enum RealDbSoakStatus {
    CLEAN(0),
    DIVERGED(1),
    SETUP_ERROR(2),
    INCONCLUSIVE(3);

    private final int legacyExitCode;

    RealDbSoakStatus(int legacyExitCode) {
      this.legacyExitCode = legacyExitCode;
    }
  }

  /**
   * JDK-only outcome of a real-db checkpoint soak. Zero counters and {@code -1} slots denote a
   * setup failure before the fold began.
   */
  public record RealDbSoakResult(
      RealDbSoakStatus status,
      String detail,
      long snapshotBaseSlot,
      long immutableTipSlot,
      long blocksFolded,
      long blocksScanned,
      long immutableBytesScanned,
      int boundariesCrossed,
      int rederiveChecks,
      int rederiveDivergences,
      int shadowCrossings,
      int shadowDivergences,
      boolean tipShadowMatch,
      boolean settledWriterMatch) {

    public RealDbSoakResult {
      Objects.requireNonNull(status, "status");
      Objects.requireNonNull(detail, "detail");
      if (snapshotBaseSlot < -1
          || immutableTipSlot < -1
          || blocksFolded < 0
          || blocksScanned < 0
          || immutableBytesScanned < 0
          || boundariesCrossed < 0
          || rederiveChecks < 0
          || rederiveDivergences < 0
          || shadowCrossings < 0
          || shadowDivergences < 0) {
        throw new IllegalArgumentException("invalid negative real-db soak result field");
      }
    }

    /** Whether every completed checkpoint comparison was clean. */
    public boolean clean() {
      return status == RealDbSoakStatus.CLEAN;
    }

    /**
     * The command exit code: 0 clean, 1 divergence, 2 setup/usage failure, 3 inconclusive (the
     * settled-writer cross-check could not compare; rerun with a larger budget).
     */
    public int legacyExitCode() {
      return status.legacyExitCode;
    }
  }

  /** Read-only progress event emitted while the production real-db soak is running. */
  public interface RealDbSoakEvent {}

  /** Snapshot frontier facts printed by the legacy operator command. */
  public record SnapshotLoaded(long baseSlot, long baseEpoch, Path tablesFile)
      implements RealDbSoakEvent {
    public SnapshotLoaded {
      if (baseSlot < 0 || baseEpoch < 0) {
        throw new IllegalArgumentException("snapshot slot and epoch must be non-negative");
      }
      tablesFile = normalizedPath(tablesFile, "tablesFile");
    }
  }

  /** Immutable-store frontier facts printed before the legacy fold begins. */
  public record ImmutableFrontier(
      long blocks, OptionalLong earliestSlot, long tipSlot, long tipEpoch)
      implements RealDbSoakEvent {
    public ImmutableFrontier {
      if (blocks < 1 || tipSlot < 0 || tipEpoch < 0) {
        throw new IllegalArgumentException("invalid immutable frontier");
      }
      Objects.requireNonNull(earliestSlot, "earliestSlot");
      if (earliestSlot.isPresent() && earliestSlot.orElseThrow() < 0) {
        throw new IllegalArgumentException("earliestSlot must be non-negative");
      }
    }
  }

  /** Effective legacy boundary/shadow configuration. */
  public record SoakConfiguration(long boundaryStride, int maxShadows) implements RealDbSoakEvent {
    public SoakConfiguration {
      if (boundaryStride < 1 || maxShadows < 0) {
        throw new IllegalArgumentException("invalid soak configuration");
      }
    }
  }

  /** Monotonic time spent in the main checkpoint fold, before the settled-writer cross-check. */
  public record FoldCompleted(long elapsedNanos) implements RealDbSoakEvent {
    public FoldCompleted {
      if (elapsedNanos < 0) {
        throw new IllegalArgumentException("elapsedNanos must be non-negative");
      }
    }
  }

  /** Settled-writer result needed for the legacy detailed operator rendering. */
  public record SettledWriter(
      OptionalLong writtenSlot,
      boolean sigmaMatch,
      boolean governanceMatch,
      String sigmaDifference,
      String governanceDifference)
      implements RealDbSoakEvent {
    public SettledWriter {
      Objects.requireNonNull(writtenSlot, "writtenSlot");
      Objects.requireNonNull(sigmaDifference, "sigmaDifference");
      Objects.requireNonNull(governanceDifference, "governanceDifference");
      if (writtenSlot.isPresent() && writtenSlot.orElseThrow() < 0) {
        throw new IllegalArgumentException("writtenSlot must be non-negative");
      }
      if (writtenSlot.isEmpty() && (!sigmaMatch || !governanceMatch)) {
        throw new IllegalArgumentException("an unwritten checkpoint cannot have a byte divergence");
      }
    }
  }

  /** JDK-only observer; callbacks are synchronous and receive immutable event values. */
  @FunctionalInterface
  public interface RealDbSoakObserver {
    void onEvent(RealDbSoakEvent event);
  }

  /**
   * Load a usable checkpoint from {@code dbDir}. Missing, corrupt, or structurally invalid data is
   * reported as empty.
   */
  public static Optional<Snapshot> load(Path dbDir) {
    Objects.requireNonNull(dbDir, "dbDir");
    return LedgerCheckpointStore.load(dbDir).flatMap(CheckpointDiagnostics::toSnapshot);
  }

  /** Persist a snapshot using the checkpoint store's atomic replacement protocol. */
  public static void write(Path dbDir, Snapshot snapshot) throws IOException {
    Objects.requireNonNull(dbDir, "dbDir");
    Objects.requireNonNull(snapshot, "snapshot");
    LedgerCheckpointStore.write(
        dbDir,
        new LedgerCheckpoint(
            Point.at(snapshot.slot(), snapshot.hash()),
            snapshot.ledgerState(),
            snapshot.governance()));
  }

  /** Compare two opaque checkpoint components without retaining either input. */
  public static ByteDiff compare(byte[] expected, byte[] actual) {
    Objects.requireNonNull(expected, "expected");
    Objects.requireNonNull(actual, "actual");
    if (Arrays.equals(expected, actual)) {
      return new ByteDiff(true, expected.length, actual.length, -1);
    }
    int common = Math.min(expected.length, actual.length);
    int first = 0;
    while (first < common && expected[first] == actual[first]) {
      first++;
    }
    return new ByteDiff(false, expected.length, actual.length, first);
  }

  /**
   * Run the production checkpoint soak against caller-vouched offline inputs. Setup and decode
   * failures return a non-clean result; the method never exits the JVM.
   */
  public static RealDbSoakResult runRealDbSoak(RealDbSoakRequest request, PrintStream progress) {
    return runRealDbSoak(request, progress, ignored -> {});
  }

  /**
   * Run the production checkpoint soak while synchronously observing its legacy progress facts. The
   * observer cannot mutate the fold and receives no ledger, storage, or network type.
   */
  public static RealDbSoakResult runRealDbSoak(
      RealDbSoakRequest request, PrintStream progress, RealDbSoakObserver observer) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(progress, "progress");
    Objects.requireNonNull(observer, "observer");
    return RealDbSoakRunner.run(request, progress, observer);
  }

  private static Optional<Snapshot> toSnapshot(LedgerCheckpoint checkpoint) {
    try {
      Point point = checkpoint.settledPoint();
      return Optional.of(
          new Snapshot(point.slotNo(), point.hash(), checkpoint.sigma(), checkpoint.governance()));
    } catch (RuntimeException malformed) {
      return Optional.empty();
    }
  }

  private static Path normalizedPath(Path path, String name) {
    return Objects.requireNonNull(path, name).toAbsolutePath().normalize();
  }

  private static boolean overlaps(Path first, Path second) {
    return first.startsWith(second) || second.startsWith(first);
  }
}
