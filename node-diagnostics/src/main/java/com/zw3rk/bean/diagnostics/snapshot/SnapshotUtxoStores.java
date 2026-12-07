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
package com.zw3rk.bean.diagnostics.snapshot;

import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Shared off-heap live-UTxO composition for snapshot and snapshot-less node boots.
 *
 * <p>The node supplies only the raw-base decoders. This class owns the cache freshness decision,
 * durable LSM reopen/create decision, base point, point file, base-store attachment, and returned
 * resume flag, keeping every caller on one storage path.
 */
public final class SnapshotUtxoStores {

  private static final System.Logger LOG =
      System.getLogger(SnapshotUtxoStores.class.getName());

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
   * <p>This seam lets bounded diagnostic runs (the monitored soak, the gate-latency harness)
   * discard all per-run overlay and checkpoint state without rebuilding a multi-gigabyte snapshot
   * base on every invocation.
   */
  public static Stores build(
      Path dbDir,
      Path rawBaseDirectory,
      Path tablesFile,
      int networkId,
      Path shelleyGenesisFile,
      LedgerPoint basePoint,
      LedgerPoint genesisPoint,
      RawBaseFactory rawBaseFactory)
      throws IOException {
    return build(
        dbDir,
        rawBaseDirectory,
        tablesFile,
        networkId,
        shelleyGenesisFile,
        basePoint,
        genesisPoint,
        rawBaseFactory,
        ignored -> {},
        false);
  }

  /**
   * As {@link #build(Path, Path, int, Path, LedgerPoint, LedgerPoint, RawBaseFactory)} with the F2
   * live-count gate ({@code false} is the trace-off boot: no seed walk, no per-block counting,
   * master-approximate sizes).
   */
  public static Stores build(
      Path dbDir,
      Path tablesFile,
      int networkId,
      Path shelleyGenesisFile,
      LedgerPoint basePoint,
      LedgerPoint genesisPoint,
      RawBaseFactory rawBaseFactory,
      boolean countLive)
      throws IOException {
    return build(
        dbDir,
        dbDir.resolve("utxo"),
        tablesFile,
        networkId,
        shelleyGenesisFile,
        basePoint,
        genesisPoint,
        rawBaseFactory,
        ignored -> {},
        countLive);
  }

  static Stores build(
      Path dbDir,
      Path rawBaseDirectory,
      Path tablesFile,
      int networkId,
      Path shelleyGenesisFile,
      LedgerPoint basePoint,
      LedgerPoint genesisPoint,
      RawBaseFactory rawBaseFactory,
      Consumer<SnapshotGeneration.FaultPoint> generationFaults)
      throws IOException {
    return build(
        dbDir,
        rawBaseDirectory,
        tablesFile,
        networkId,
        shelleyGenesisFile,
        basePoint,
        genesisPoint,
        rawBaseFactory,
        generationFaults,
        false);
  }

  /**
   * The Byron genesis beside a {@code shelley-genesis.json}: the workbench {@code
   * genesis.byron.json} first (what the pinned workbench's {@code ByronGenesisFile} names), then
   * cardano-node's {@code byron-genesis.json}. Links are followed, like {@code
   * ConwayGenesis.readSibling}; a link that dangles (or points at a directory) throws instead of
   * seeding silently without the carry-over. Empty when neither name exists — a fund-less or
   * Byron-free net seeds Shelley funds alone.
   */
  public static Optional<Path> byronGenesisSibling(Path shelleyGenesisFile) throws IOException {
    if (shelleyGenesisFile == null) {
      return Optional.empty();
    }
    Path dir = shelleyGenesisFile.toAbsolutePath().getParent();
    if (dir == null) {
      return Optional.empty();
    }
    for (String name : List.of("genesis.byron.json", "byron-genesis.json")) {
      Path file = dir.resolve(name);
      if (Files.isRegularFile(file)) {
        return Optional.of(file);
      }
      if (Files.isSymbolicLink(file)) {
        throw new IOException("byron genesis sibling is a dangling link: " + file);
      }
    }
    return Optional.empty();
  }

  static Stores build(
      Path dbDir,
      Path rawBaseDirectory,
      Path tablesFile,
      int networkId,
      Path shelleyGenesisFile,
      LedgerPoint basePoint,
      LedgerPoint genesisPoint,
      RawBaseFactory rawBaseFactory,
      Consumer<SnapshotGeneration.FaultPoint> generationFaults,
      boolean countLive)
      throws IOException {
    final RawUtxoStore rawUtxo;
    Path utxoDir = rawBaseDirectory;
    prepareRawBaseDirectory(utxoDir);
    final String generationIdentity;
    if (tablesFile != null) {
      SnapshotGeneration.Opened generation =
          SnapshotGeneration.openOrBuild(
              utxoDir,
              tablesFile,
              /* auxiliaryFile= */ null,
              SnapshotGeneration.SOURCE_KIND_TABLES,
              networkId,
              basePoint,
              rawBaseFactory,
              true,
              generationFaults);
      rawUtxo = generation.store();
      generationIdentity = generation.identity();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "%s off-heap UTxO: %d entries (%s)",
              generation.reused() ? "opened" : "built", rawUtxo.size(), utxoDir));
    } else if (shelleyGenesisFile != null) {
      // The Byron sibling joins the generation key: a Byron edit (or its appearance or removal)
      // under unchanged Shelley bytes must re-seed, not reuse a stale base (WB-27).
      Path byronSibling = byronGenesisSibling(shelleyGenesisFile).orElse(null);
      SnapshotGeneration.Opened generation =
          SnapshotGeneration.openOrBuild(
              utxoDir,
              shelleyGenesisFile,
              byronSibling,
              // A reader-semantics token, NOT the literal "shelley-genesis": the genesis bytes are
              // already in the key via their digest, but a change in what bean reads out of
              // unchanged bytes is invisible to it. See SnapshotGeneration.SOURCE_KIND_GENESIS.
              SnapshotGeneration.SOURCE_KIND_GENESIS,
              networkId,
              genesisPoint,
              rawBaseFactory,
              false,
              generationFaults);
      rawUtxo = generation.store();
      generationIdentity = generation.identity();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌱 seeded off-heap UTxO from genesis: %d output(s)"
                  + " (Shelley initialFunds plus any Byron carry-over)",
              rawUtxo.size()));
    } else {
      rawUtxo = null;
      generationIdentity = null;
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
        boolean matchingIdentity =
            SnapshotGeneration.overlayIdentityMatches(dbDir, generationIdentity);
        overlayResumed =
            matchingIdentity
                && Files.isRegularFile(lsmPointFile, LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(overlayDir, LinkOption.NOFOLLOW_LINKS);
        if (overlayResumed) {
          lsmOverlay = LsmUtxoStore.open(overlayDir, BloomFilter.DEFAULT_BITS_PER_KEY);
        } else {
          SnapshotGeneration.removeCheckpoint(dbDir, lsmPointFile);
          lsmOverlay = LsmUtxoStore.create(overlayDir, BloomFilter.DEFAULT_BITS_PER_KEY);
          SnapshotGeneration.writeOverlayIdentity(dbDir, generationIdentity);
        }
        LedgerPoint lsmBase = tablesFile != null ? basePoint : genesisPoint;
        liveUtxo =
            new SnapshotUtxoLsm(
                tablesFile, networkId, rawUtxo, lsmOverlay, lsmBase, lsmPointFile, countLive);
        LOG.log(
            System.Logger.Level.INFO,
            "live UTxO: off-heap LSM (ADR-0022)" + (tablesFile == null ? " from genesis" : ""));
      }
      if (liveUtxo != null && rawUtxo != null) {
        liveUtxo.attachBaseStore(rawUtxo);
      }
      return new Stores(rawUtxo, liveUtxo, lsmOverlay, overlayResumed);
    } catch (IOException | RuntimeException failure) {
      // AD158: an IOException from LsmUtxoStore.open/create must also release the raw base.
      try {
        new Stores(rawUtxo, null, lsmOverlay, overlayResumed).close();
      } catch (RuntimeException cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      }
      throw failure;
    }
  }

  private static void prepareRawBaseDirectory(Path rawBaseDirectory) throws IOException {
    Path normalized = rawBaseDirectory.toAbsolutePath().normalize();
    if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
      if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)
          || Files.isSymbolicLink(normalized)) {
        throw new IllegalArgumentException(
            "raw UTxO base cache is a symbolic link or non-directory: " + rawBaseDirectory);
      }
    } else {
      Files.createDirectories(normalized);
    }
    if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException(
          "raw UTxO base cache is a symbolic link or non-directory: " + rawBaseDirectory);
    }

    Path realDirectory = normalized.toRealPath();
    Path realParent = normalized.getParent().toRealPath();
    if (!realDirectory.getParent().equals(realParent)) {
      throw new IllegalArgumentException(
          "raw UTxO base cache escapes its declared parent: " + rawBaseDirectory);
    }
    SnapshotGeneration.discardInterruptedSelectionWrites(normalized);
    Set<String> expected =
        Set.of("utxo.idx", "utxo.dat", SnapshotGeneration.CURRENT, SnapshotGeneration.GENERATIONS);
    try (var entries = Files.list(normalized)) {
      var iterator = entries.iterator();
      while (iterator.hasNext()) {
        Path entry = iterator.next();
        String name = entry.getFileName().toString();
        boolean generations = name.equals(SnapshotGeneration.GENERATIONS);
        boolean safeType =
            generations
                ? Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)
                : Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS);
        if (!expected.contains(name)
            || !safeType
            || Files.isSymbolicLink(entry)
            || !entry.toRealPath().getParent().equals(realDirectory)) {
          throw new IllegalArgumentException(
              "raw UTxO base cache contains an unsafe entry: " + entry);
        }
      }
    }
    Path generations = normalized.resolve(SnapshotGeneration.GENERATIONS);
    if (!Files.exists(generations, LinkOption.NOFOLLOW_LINKS)) {
      Files.createDirectory(generations);
      try (FileChannel directory = FileChannel.open(normalized, StandardOpenOption.READ)) {
        directory.force(true);
      }
    }
  }
}
