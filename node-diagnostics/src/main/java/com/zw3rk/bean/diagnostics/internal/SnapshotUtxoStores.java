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
package com.zw3rk.bean.diagnostics.internal;

import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Shared off-heap live-UTxO composition for snapshot and snapshot-less node boots.
 *
 * <p>The node supplies only the raw-base decoders. This class owns the cache freshness decision,
 * durable LSM reopen/create decision, base point, point file, base-store attachment, and returned
 * resume flag, keeping every caller on one storage path.
 */
public final class SnapshotUtxoStores {

  private SnapshotUtxoStores() {}

  /** The base store, live overlay, and whether pre-existing durable runs were reopened. */
  public static final class Stores implements AutoCloseable {
    private final RawUtxoStore rawUtxo;
    private final LiveUtxo snapshotUtxo;
    private final LsmUtxoStore overlayStore;
    private final boolean overlayResumed;
    private boolean closed;

    private Stores(
        RawUtxoStore rawUtxo,
        LiveUtxo snapshotUtxo,
        LsmUtxoStore overlayStore,
        boolean overlayResumed) {
      this.rawUtxo = rawUtxo;
      this.snapshotUtxo = snapshotUtxo;
      this.overlayStore = overlayStore;
      this.overlayResumed = overlayResumed;
    }

    public RawUtxoStore rawUtxo() {
      return rawUtxo;
    }

    public LiveUtxo snapshotUtxo() {
      return snapshotUtxo;
    }

    public boolean overlayResumed() {
      return overlayResumed;
    }

    /** Release the overlay's directory lock before unmapping the raw snapshot base. */
    @Override
    public synchronized void close() {
      if (closed) {
        return;
      }
      closed = true;
      RuntimeException failure = null;
      if (overlayStore != null) {
        try {
          overlayStore.close();
        } catch (RuntimeException closeFailure) {
          failure = closeFailure;
        }
      }
      if (rawUtxo != null) {
        try {
          rawUtxo.close();
        } catch (RuntimeException closeFailure) {
          if (failure == null) {
            failure = closeFailure;
          } else {
            failure.addSuppressed(closeFailure);
          }
        }
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  /** Node-side raw snapshot/genesis decoding used to construct a fresh base store. */
  public interface RawBaseFactory {
    RawUtxoStore fromTables(Path tablesFile, int networkId, Path utxoDir) throws IOException;

    RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path utxoDir) throws IOException;
  }

  /**
   * Build or reopen the raw base and durable live overlay.
   *
   * <p>Both stores are null for a pure relay (neither snapshot tables nor Shelley genesis).
   */
  public static Stores build(
      Path dbDir,
      Path tablesFile,
      int networkId,
      Path shelleyGenesisFile,
      LedgerPoint basePoint,
      LedgerPoint genesisPoint,
      RawBaseFactory rawBaseFactory)
      throws IOException {
    return build(
        dbDir,
        dbDir.resolve("utxo"),
        tablesFile,
        networkId,
        shelleyGenesisFile,
        basePoint,
        genesisPoint,
        rawBaseFactory);
  }

  /**
   * Build a fresh overlay in {@code dbDir} while retaining the immutable raw-base cache at an
   * independently owned location.
   *
   * <p>This package-local seam lets bounded diagnostic runs discard all per-run overlay and
   * checkpoint state without rebuilding a multi-gigabyte snapshot base on every invocation.
   */
  static Stores build(
      Path dbDir,
      Path rawBaseDirectory,
      Path tablesFile,
      int networkId,
      Path shelleyGenesisFile,
      LedgerPoint basePoint,
      LedgerPoint genesisPoint,
      RawBaseFactory rawBaseFactory)
      throws IOException {
    final RawUtxoStore rawUtxo;
    Path utxoDir = rawBaseDirectory;
    if (tablesFile != null) {
      Path idxFile = utxoDir.resolve("utxo.idx");
      boolean fresh =
          Files.isRegularFile(idxFile)
              && Files.getLastModifiedTime(idxFile).compareTo(Files.getLastModifiedTime(tablesFile))
                  >= 0;
      rawUtxo =
          fresh
              ? RawUtxoStore.open(utxoDir)
              : rawBaseFactory.fromTables(tablesFile, networkId, utxoDir);
      System.out.printf(
          "%s off-heap UTxO: %d entries (%s)%n",
          fresh ? "opened" : "built", rawUtxo.size(), utxoDir);
    } else if (shelleyGenesisFile != null) {
      rawUtxo = rawBaseFactory.fromGenesis(shelleyGenesisFile, utxoDir);
      System.out.printf(
          "🌱 seeded off-heap UTxO from shelley-genesis: %d initialFunds output(s)%n",
          rawUtxo.size());
    } else {
      rawUtxo = null;
    }

    final LiveUtxo liveUtxo;
    LsmUtxoStore lsmOverlay = null;
    boolean overlayResumed = false;
    try {
      if (rawUtxo == null) {
        liveUtxo = null;
      } else {
        Path overlayDir = dbDir.resolve("utxo-overlay-lsm");
        Path lsmPointFile = dbDir.resolve("utxo-overlay-lsm-point");
        overlayResumed = Files.isRegularFile(lsmPointFile);
        lsmOverlay =
            overlayResumed
                ? LsmUtxoStore.open(overlayDir, BloomFilter.DEFAULT_BITS_PER_KEY)
                : LsmUtxoStore.create(overlayDir, BloomFilter.DEFAULT_BITS_PER_KEY);
        LedgerPoint lsmBase = tablesFile != null ? basePoint : genesisPoint;
        liveUtxo =
            new SnapshotUtxoLsm(tablesFile, networkId, rawUtxo, lsmOverlay, lsmBase, lsmPointFile);
        System.out.println(
            "live UTxO: off-heap LSM (ADR-0022)" + (tablesFile == null ? " from genesis" : ""));
      }
      if (liveUtxo != null && rawUtxo != null) {
        liveUtxo.attachBaseStore(rawUtxo);
      }
      return new Stores(rawUtxo, liveUtxo, lsmOverlay, overlayResumed);
    } catch (RuntimeException failure) {
      try {
        new Stores(rawUtxo, null, lsmOverlay, overlayResumed).close();
      } catch (RuntimeException cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      }
      throw failure;
    }
  }
}
