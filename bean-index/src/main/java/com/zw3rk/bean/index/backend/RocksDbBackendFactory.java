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
package com.zw3rk.bean.index.backend;

import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.ProjectionBootstrapCatchup;
import com.zw3rk.bean.index.RocksDbIndex;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoder;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoders;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

/** Factory for the production-supported RocksDB backend. */
public final class RocksDbBackendFactory implements BackendFactory {

  public static final String PROJECTIONS_DIR = "projections";
  public static final String PROJECTIONS_MANIFEST = "bean-index-projections.properties";
  private static final int PROJECTION_SCHEMA_VERSION = 1;
  private static final HexFormat HEX = HexFormat.of();

  @Override
  public String name() {
    return "rocksdb";
  }

  @Override
  public IndexBackend open(Map<String, String> opts) throws Exception {
    return open(opts, catchupDecoder(opts));
  }

  /**
   * As {@link #open(Map)} but with an injectable projection-catch-up block decoder (an advanced /
   * test seam, mirroring {@code BeanIndexMain.catchUpAccounting}'s decoder overloads). The plain
   * {@link #open(Map)} selects the production era decoder from {@code --from-genesis}; tests drive
   * a synthetic settled store with a hand-mapped decoder.
   */
  public IndexBackend open(
      Map<String, String> opts, ImmutableDbBackfill.BlockDecoder catchupDecoder) throws Exception {
    Path dir = rocksDbDir(opts);
    RocksDbIndex index = RocksDbIndex.open(dir, maxRollbackDepth(opts), tuning(opts));
    ProjectionSeed projections;
    try {
      // Reconciles a lagging bundle by rolling the index back to it (may mutate the index), so it
      // takes the live index — not just a captured tip. index.tip() below re-reads the tip after
      // any such reconcile so the backend's settled tip stays consistent with the seed.
      projections = loadProjectionBundle(dir, index, opts, catchupDecoder);
    } catch (Exception e) {
      index.close();
      throw e;
    }
    return new SimpleIndexBackend(
        index, null, BackendCapabilities.rocksdb(), index.tip(), projections, index);
  }

  /** The production projection-catch-up decoder: multi-era for from-genesis, else Conway-only. */
  private static ImmutableDbBackfill.BlockDecoder catchupDecoder(Map<String, String> opts) {
    return opts.containsKey("--from-genesis")
        ? MultiEraBlockDecoder.allEras()
        : ImmutableDbBackfill.conway();
  }

  public static List<ProjectionSnapshot> writeProjectionBundle(
      Path rocksDbDir,
      String network,
      String immutableDb,
      IndexPoint tip,
      ProjectionBundleStore.Bundle bundle)
      throws IOException {
    if (!tip.equals(bundle.tip())) {
      throw new IllegalStateException(
          "cannot write RocksDB projection bundle: index tip "
              + tip
              + " does not match projection tip "
              + bundle.tip());
    }
    Path projections = rocksDbDir.resolve(PROJECTIONS_DIR);
    List<ProjectionSnapshot> snapshots = ProjectionBundleStore.writeBundle(projections, bundle);
    writeProjectionManifest(
        projections.resolve(PROJECTIONS_MANIFEST), network, immutableDb, tip, snapshots);
    return snapshots;
  }

  private static Path rocksDbDir(Map<String, String> opts) {
    String dir = opts.get("--rocksdb-dir");
    if (dir == null) {
      throw new IllegalArgumentException("--backend=rocksdb requires --rocksdb-dir=<dir>");
    }
    return Path.of(dir);
  }

  private static RocksDbIndex.Tuning tuning(Map<String, String> opts) {
    String blockCacheMb = opts.get("--rocksdb-block-cache-mb");
    return blockCacheMb == null || blockCacheMb.isBlank()
        ? RocksDbIndex.Tuning.defaults()
        : RocksDbIndex.Tuning.blockCacheMb(Long.parseLong(blockCacheMb));
  }

  private static int maxRollbackDepth(Map<String, String> opts) {
    String depth = opts.get("--rocksdb-max-rollback-depth");
    return depth == null || depth.isBlank()
        ? InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH
        : Integer.parseInt(depth.trim());
  }

  private static ProjectionSeed loadProjectionBundle(
      Path dir,
      RocksDbIndex index,
      Map<String, String> opts,
      ImmutableDbBackfill.BlockDecoder catchupDecoder)
      throws IOException {
    boolean allowMissing = opts.containsKey("--allow-missing-projections");
    Optional<IndexPoint> indexTip = index.tip();
    Path projections = dir.resolve(PROJECTIONS_DIR);
    Path manifest = projections.resolve(PROJECTIONS_MANIFEST);
    if (!Files.isRegularFile(manifest) || !Files.isDirectory(projections)) {
      if (indexTip.isEmpty()) {
        return ProjectionSeed.EMPTY;
      }
      if (allowMissing) {
        System.out.println(
            "[bean-index] WARNING: RocksDB projection bundle missing; continuing due to"
                + " --allow-missing-projections");
        return ProjectionSeed.EMPTY;
      }
      throw new IllegalStateException(
          "RocksDB backend "
              + dir
              + " has tip "
              + indexTip.get()
              + " but is missing "
              + projections.resolve(PROJECTIONS_MANIFEST)
              + "; rebuild projections or pass --allow-missing-projections for Tier-1-only"
              + " serving");
    }
    Properties p = new Properties();
    try (InputStream in = Files.newInputStream(manifest)) {
      p.load(in);
    }
    if (Integer.parseInt(p.getProperty("schemaVersion", "0")) != PROJECTION_SCHEMA_VERSION) {
      throw new IllegalStateException(
          "unsupported RocksDB projection schemaVersion in " + manifest);
    }
    String backend = p.getProperty("backend", "");
    if (!backend.isBlank() && !"rocksdb".equals(backend)) {
      throw new IllegalStateException(
          "projection manifest " + manifest + " is for backend " + backend);
    }
    IndexPoint manifestTip = manifestTip(p, manifest);
    List<ProjectionSnapshot> snapshots = readProjectionSnapshots(p);
    if (indexTip.isEmpty() && !snapshots.isEmpty()) {
      throw new IllegalStateException(
          "RocksDB projection manifest tip " + manifestTip + " exists but index has no tip");
    }
    if (snapshots.isEmpty()) {
      if (indexTip.isEmpty()) {
        return ProjectionSeed.EMPTY;
      }
      if (allowMissing) {
        System.out.println(
            "[bean-index] WARNING: RocksDB projection bundle empty; continuing due to"
                + " --allow-missing-projections");
        return ProjectionSeed.EMPTY;
      }
      throw new IllegalStateException("RocksDB projection bundle is empty in " + manifest);
    }
    // Reconcile a persisted index tip that has drifted from the bundle tip. The index tip is
    // persisted continuously (META_TIP on each apply) while the bundle is only checkpointed at
    // settled points, so an unclean shutdown (SIGKILL / a shutdown hook past TimeoutStopSec)
    // routinely leaves the bundle lagging the index — that is the *normal* case, not a fault, and
    // must NOT crash-loop the reopen. (Part A of the RocksDB projection-bundle crash-loop fix.)
    String network = opts.getOrDefault("--network", "preview");
    if (indexTip.isPresent() && !indexTip.get().equals(manifestTip)) {
      IndexPoint idxTip = indexTip.get();
      if (manifestTip.compareTo(idxTip) > 0) {
        // The bundle is AHEAD of the index (a bundle can never be newer than the index that drives
        // it); refuse to bind it rather than serve state the index has not reached.
        throw new IllegalStateException(
            "RocksDB projection bundle tip "
                + manifestTip
                + " is ahead of index tip "
                + idxTip
                + "; refusing to bind a bundle newer than the index");
      }
      if (index.canRollbackTo(manifestTip)) {
        // The normal unclean-shutdown lag, still within the retained rollback window: roll the index
        // back to the bundle tip (cheap) so both restart from one contiguous, settled point, then
        // restore the bundle on top of it. (Fast path — unchanged.)
        index.rollbackTo(manifestTip);
        System.out.println(
            "[bean-index] reconciled RocksDB index "
                + idxTip
                + " back to lagging projection bundle tip "
                + manifestTip
                + " (unclean-shutdown gap, in-window); restoring bundle");
      } else {
        // The bundle predates the retained rollback window (a long-uptime unclean shutdown). Rather
        // than discard the whole persisted index (reset + re-fold from genesis), first try a
        // projection-only catch-up: keep the index at its tip and re-fold ONLY the four projections
        // over the settled store from the bundle tip to the index tip (plan Option A, Phase 1/3).
        Optional<ProjectionSeed> caughtUp =
            attemptProjectionCatchup(
                dir, index, opts, network, snapshots, manifestTip, idxTip, catchupDecoder);
        if (caughtUp.isPresent()) {
          return caughtUp.get(); // index preserved at idxTip; a fresh bundle was folded + repaired
        }
        // No covering settled store (or the fold could not reach the index tip): fall back to the
        // existing self-heal (reset to empty, or degrade with --allow-missing-projections).
        if (reconcileTooStale(index, idxTip, manifestTip, allowMissing) == Reconcile.SEED_EMPTY) {
          return ProjectionSeed.EMPTY;
        }
        // Reconcile.RESTORE (defensive; unreachable when canRollbackTo was false): the index is at
        // manifestTip, so fall through and restore the bundle on top of it.
      }
    }
    return new ProjectionSeed(
        true, snapshots, Optional.of(readValidatedBundle(projections, snapshots, manifestTip)));
  }

  /** Validate each snapshot against {@code tip} (+ its content hash) and read the bundle back. */
  private static ProjectionBundleStore.Bundle readValidatedBundle(
      Path projections, List<ProjectionSnapshot> snapshots, IndexPoint tip) throws IOException {
    for (ProjectionSnapshot snapshot : snapshots) {
      if (!tip.equals(snapshot.tip())) {
        throw new IllegalStateException(
            "projection snapshot "
                + snapshot.name()
                + " tip "
                + snapshot.tip()
                + " does not match manifest tip "
                + tip);
      }
      snapshot.validateFile(projections);
    }
    return ProjectionBundleStore.readBundle(projections, snapshots);
  }

  /**
   * The projection-only catch-up (plan Option A, Phase 1/3): when the persisted bundle has fallen
   * below the retained rollback window, keep the index at its tip {@code T} and re-fold ONLY the
   * four projections over a co-located settled store from the bundle tip {@code S} to {@code T},
   * preserving the index (never {@code resetToEmpty}). Returns the fresh, complete seed at {@code
   * T} — and repairs the on-disk bundle to {@code T} so the next reopen is a no-op reconcile — or
   * {@link Optional#empty()} when there is no covering {@code --immutabledb} (so the caller falls
   * back to the reset/degrade recovery). Analogous to {@link
   * com.zw3rk.bean.index.AccountingBootstrapCatchup} for the accounting projection.
   */
  private static Optional<ProjectionSeed> attemptProjectionCatchup(
      Path dir,
      RocksDbIndex index,
      Map<String, String> opts,
      String network,
      List<ProjectionSnapshot> oldSnapshots,
      IndexPoint manifestTip,
      IndexPoint indexTip,
      ImmutableDbBackfill.BlockDecoder decoder)
      throws IOException {
    String dbPath = opts.get("--immutabledb");
    if (dbPath == null) {
      // No settled store to fold from; the caller falls back to reset/degrade.
      return Optional.empty();
    }
    Path projections = dir.resolve(PROJECTIONS_DIR);
    // Validate + read the (old) bundle at manifestTip — the seed the catch-up folds forward from.
    ProjectionBundleStore.Bundle seed = readValidatedBundle(projections, oldSnapshots, manifestTip);
    List<DexTransactionContextTradeDecoder> contextDecoders =
        opts.containsKey("--experimental-sundae-v3-context-trades")
            ? DexTransactionContextTradeDecoders.sundaeSwapV3()
            : DexTransactionContextTradeDecoders.none();
    ProjectionBootstrapCatchup.Result result;
    try (ImmutableDb db = new ImmutableDb(Path.of(dbPath))) {
      result =
          ProjectionBootstrapCatchup.run(
              db,
              seed,
              decoder,
              indexTip,
              manifestTip,
              DexRegistry.forNetwork(network),
              index,
              InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
              contextDecoders);
    }
    if (result.bundle().isEmpty()) {
      System.out.println(
          "[bean-index] projection bundle tip "
              + manifestTip
              + " predates the rollback window and the settled store "
              + dbPath
              + " does not cover ("
              + manifestTip
              + ", "
              + indexTip
              + "]; falling back to re-fold from genesis");
      return Optional.empty();
    }
    ProjectionBundleStore.Bundle fresh = result.bundle().get();
    // Repair the on-disk bundle at the index tip so the index and projections agree, and the next
    // reopen is a no-op reconcile (the catch-up is paid once).
    List<ProjectionSnapshot> snapshots =
        writeProjectionBundle(dir, network, dbPath, indexTip, fresh);
    System.out.println(
        "[bean-index] projection-only catch-up folded "
            + result.folded()
            + " settled blocks from "
            + manifestTip
            + " to index tip "
            + indexTip
            + "; index preserved, bundle repaired at "
            + indexTip);
    return Optional.of(new ProjectionSeed(true, snapshots, Optional.of(fresh)));
  }

  /** Outcome of reconciling a drifted index tip against the persisted projection-bundle tip. */
  private enum Reconcile {
    /** The index now sits exactly at the bundle tip; restore the bundle on top of it. */
    RESTORE,
    /** The bundle is unusable; seed EMPTY so the projections re-fold from backfill/genesis. */
    SEED_EMPTY
  }

  /**
   * The deep-recovery fallback when the projection bundle predates the retained rollback window
   * <em>and</em> the projection-only catch-up ({@link #attemptProjectionCatchup}) could not run (no
   * covering settled store). Never crash-loops the reopen (Part A of the projection-bundle
   * crash-loop fix).
   *
   * <p>Only reached when {@link RocksDbIndex#canRollbackTo} was false, so {@link
   * RocksDbIndex#rollbackTo} is expected to throw after unwinding as far as the retained window: by
   * default reset the index to empty and seed EMPTY so it re-folds from genesis (a self-healing
   * fresh bootstrap; expensive — a full re-fold — but correct). With {@code
   * --allow-missing-projections}, degrade instead: keep the (still valid, partially-unwound) index
   * for Tier-1 serving and seed EMPTY.
   */
  private static Reconcile reconcileTooStale(
      RocksDbIndex index, IndexPoint indexTip, IndexPoint manifestTip, boolean allowMissing) {
    try {
      index.rollbackTo(manifestTip);
      // Defensive: unreachable because canRollbackTo was false. The index is at manifestTip; let
      // the
      // caller restore the bundle on top of it.
      return Reconcile.RESTORE;
    } catch (IllegalArgumentException tooFar) {
      // The bundle predates the retained rollback window: the index cannot be rolled back to it.
      if (allowMissing) {
        System.out.println(
            "[bean-index] WARNING: RocksDB projection bundle tip "
                + manifestTip
                + " is older than the retained rollback window (index tip "
                + indexTip
                + ") and no covering --immutabledb is set; --allow-missing-projections set, keeping"
                + " the (partially-unwound) index and serving Tier-1 only");
        return Reconcile.SEED_EMPTY;
      }
      index.resetToEmpty();
      System.out.println(
          "[bean-index] WARNING: RocksDB projection bundle tip "
              + manifestTip
              + " is older than the retained rollback window (index tip "
              + indexTip
              + ") and no covering --immutabledb is set; reset the index to empty and will re-fold"
              + " from genesis (self-healing, but a full re-fold — set --immutabledb to catch up"
              + " the projections cheaply instead)");
      return Reconcile.SEED_EMPTY;
    }
  }

  private static void writeProjectionManifest(
      Path manifest,
      String network,
      String immutableDb,
      IndexPoint tip,
      List<ProjectionSnapshot> snapshots)
      throws IOException {
    Files.createDirectories(manifest.getParent());
    Properties p = new Properties();
    p.setProperty("schemaVersion", Integer.toString(PROJECTION_SCHEMA_VERSION));
    p.setProperty("backend", "rocksdb");
    p.setProperty("gitSha", System.getProperty("bean.gitSha", "unknown"));
    p.setProperty("network", network == null ? "" : network);
    p.setProperty("immutableDb", immutableDb == null ? "" : immutableDb);
    p.setProperty("tipSlot", Long.toString(tip.slot()));
    p.setProperty("tipHash", tip.hashHex());
    writeProjectionSnapshots(p, snapshots);
    writePropertiesAtomically(manifest, p, "bean-index RocksDB projection bundle manifest");
  }

  private static void writeProjectionSnapshots(Properties p, List<ProjectionSnapshot> snapshots) {
    p.setProperty("projection.count", Integer.toString(snapshots.size()));
    for (int i = 0; i < snapshots.size(); i++) {
      ProjectionSnapshot s = snapshots.get(i);
      String prefix = "projection." + i + ".";
      p.setProperty(prefix + "name", s.name());
      p.setProperty(prefix + "version", Integer.toString(s.version()));
      p.setProperty(prefix + "tipSlot", Long.toString(s.tip().slot()));
      p.setProperty(prefix + "tipHash", s.tip().hashHex());
      p.setProperty(prefix + "sha256", s.contentHash());
      p.setProperty(prefix + "path", s.path());
    }
  }

  private static void writePropertiesAtomically(Path target, Properties properties, String comment)
      throws IOException {
    Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
    try (OutputStream out = Files.newOutputStream(tmp)) {
      properties.store(out, comment);
    }
    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  private static IndexPoint manifestTip(Properties p, Path manifest) {
    long slot = Long.parseLong(required(p, "tipSlot", manifest));
    byte[] hash = HEX.parseHex(required(p, "tipHash", manifest));
    return new IndexPoint(slot, hash);
  }

  private static List<ProjectionSnapshot> readProjectionSnapshots(Properties p) {
    int count = Integer.parseInt(p.getProperty("projection.count", "0"));
    List<ProjectionSnapshot> snapshots = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      String prefix = "projection." + i + ".";
      long slot = Long.parseLong(required(p, prefix + "tipSlot", null));
      byte[] hash = HEX.parseHex(required(p, prefix + "tipHash", null));
      snapshots.add(
          new ProjectionSnapshot(
              required(p, prefix + "name", null),
              Integer.parseInt(required(p, prefix + "version", null)),
              new IndexPoint(slot, hash),
              required(p, prefix + "sha256", null),
              required(p, prefix + "path", null)));
    }
    return List.copyOf(snapshots);
  }

  private static String required(Properties p, String key, Path manifest) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(
          "missing RocksDB projection manifest property "
              + key
              + (manifest == null ? "" : " in " + manifest));
    }
    return value;
  }
}
