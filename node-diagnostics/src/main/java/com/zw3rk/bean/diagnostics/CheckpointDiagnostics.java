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
import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Stable, JDK-only access to the node's persisted ledger checkpoint.
 *
 * <p>The checkpoint implementation deliberately remains behind this boundary: operator tools do
 * not need to depend on chain-database, ledger-state, or storage-engine types merely to inspect or
 * copy a checkpoint.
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

  private static Optional<Snapshot> toSnapshot(LedgerCheckpoint checkpoint) {
    try {
      Point point = checkpoint.settledPoint();
      return Optional.of(
          new Snapshot(
              point.slotNo(), point.hash(), checkpoint.sigma(), checkpoint.governance()));
    } catch (RuntimeException malformed) {
      return Optional.empty();
    }
  }
}
