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
import com.zw3rk.bean.index.RocksDbIndex;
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
    Path dir = rocksDbDir(opts);
    RocksDbIndex index = RocksDbIndex.open(dir, maxRollbackDepth(opts), tuning(opts));
    ProjectionSeed projections;
    try {
      // Reconciles a lagging bundle by rolling the index back to it (may mutate the index), so it
      // takes the live index — not just a captured tip. index.tip() below re-reads the tip after
      // any such reconcile so the backend's settled tip stays consistent with the seed.
      projections = loadProjectionBundle(dir, index, opts);
    } catch (Exception e) {
      index.close();
      throw e;
    }
    return new SimpleIndexBackend(
        index, null, BackendCapabilities.rocksdb(), index.tip(), projections, index);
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
      Path dir, RocksDbIndex index, Map<String, String> opts) throws IOException {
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
    if (indexTip.isPresent() && !indexTip.get().equals(manifestTip)) {
      if (reconcileIndexToBundle(index, indexTip.get(), manifestTip, allowMissing)
          == Reconcile.SEED_EMPTY) {
        return ProjectionSeed.EMPTY;
      }
      // Reconcile.RESTORE: index.tip() now equals manifestTip; fall through and restore the bundle.
    }
    for (ProjectionSnapshot snapshot : snapshots) {
      if (!manifestTip.equals(snapshot.tip())) {
        throw new IllegalStateException(
            "projection snapshot "
                + snapshot.name()
                + " tip "
                + snapshot.tip()
                + " does not match manifest tip "
                + manifestTip);
      }
      snapshot.validateFile(projections);
    }
    ProjectionBundleStore.Bundle bundle = ProjectionBundleStore.readBundle(projections, snapshots);
    return new ProjectionSeed(true, snapshots, Optional.of(bundle));
  }

  /** Outcome of reconciling a drifted index tip against the persisted projection-bundle tip. */
  private enum Reconcile {
    /** The index now sits exactly at the bundle tip; restore the bundle on top of it. */
    RESTORE,
    /** The bundle is unusable; seed EMPTY so the projections re-fold from backfill/genesis. */
    SEED_EMPTY
  }

  /**
   * Bring a persisted RocksDB index and its lagging/ahead projection bundle back into agreement,
   * without ever crash-looping the reopen (Part A of the projection-bundle crash-loop fix).
   *
   * <ul>
   *   <li><b>{@code manifestTip < indexTip}</b> — the normal unclean-shutdown lag. Roll the index
   *       back to the bundle tip so both restart from one contiguous, settled point (the bundle is
   *       a snapshot at a tip ≤ index; the live follow then re-advances both). If the bundle is
   *       within the retained rollback window (the common case, and the norm once the periodic
   *       checkpoint of Part B keeps the gap small) the roll-back succeeds → {@code RESTORE}.
   *   <li><b>bundle older than the retained rollback window</b> — a long-uptime unclean shutdown.
   *       {@link RocksDbIndex#rollbackTo} unwinds as far as the retained window before failing, so
   *       the index is left at that boundary. Never crash: by default reset the index to empty and
   *       seed EMPTY so it re-folds from genesis (a self-healing fresh bootstrap; expensive — a full
   *       re-fold — but correct). With {@code --allow-missing-projections}, degrade instead: keep
   *       the (still valid, partially-unwound) index for Tier-1 serving and seed EMPTY.
   *   <li><b>{@code manifestTip > indexTip}</b> — the bundle is AHEAD of the index. Genuinely
   *       inconsistent (a bundle can never be newer than the index that drives it); refuse to bind
   *       it rather than serve state the index has not reached.
   * </ul>
   */
  private static Reconcile reconcileIndexToBundle(
      RocksDbIndex index, IndexPoint indexTip, IndexPoint manifestTip, boolean allowMissing) {
    if (manifestTip.compareTo(indexTip) > 0) {
      throw new IllegalStateException(
          "RocksDB projection bundle tip "
              + manifestTip
              + " is ahead of index tip "
              + indexTip
              + "; refusing to bind a bundle newer than the index");
    }
    try {
      index.rollbackTo(manifestTip);
      System.out.println(
          "[bean-index] reconciled RocksDB index "
              + indexTip
              + " back to lagging projection bundle tip "
              + manifestTip
              + " (unclean-shutdown gap); restoring bundle");
      return Reconcile.RESTORE;
    } catch (IllegalArgumentException tooFar) {
      // The bundle predates the retained rollback window: the index cannot be rolled back to it.
      if (allowMissing) {
        System.out.println(
            "[bean-index] WARNING: RocksDB projection bundle tip "
                + manifestTip
                + " is older than the retained rollback window (index tip "
                + indexTip
                + "); --allow-missing-projections set, keeping the (partially-unwound) index and"
                + " serving Tier-1 only");
        return Reconcile.SEED_EMPTY;
      }
      index.resetToEmpty();
      System.out.println(
          "[bean-index] WARNING: RocksDB projection bundle tip "
              + manifestTip
              + " is older than the retained rollback window (index tip "
              + indexTip
              + "); reset the index to empty and will re-fold from genesis (self-healing, but a"
              + " full re-fold — the periodic projection checkpoint keeps this path unreached)");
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
