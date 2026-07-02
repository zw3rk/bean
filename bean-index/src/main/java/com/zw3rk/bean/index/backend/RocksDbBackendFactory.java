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

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.RocksDbIndex;
import com.zw3rk.bean.index.RocksDbProjectionRepair;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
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
    RocksDbIndex index = RocksDbIndex.open(dir, tuning(opts));
    System.out.println("[bean-index] RocksDB open: " + index.startupTimings().format());
    ProjectionSeed projections;
    try {
      long projectionStarted = System.nanoTime();
      projections = loadProjectionBundle(dir, index, opts);
      System.out.printf(
          java.util.Locale.ROOT,
          "[bean-index] RocksDB projection load: %.1fms; state=%s%n",
          (System.nanoTime() - projectionStarted) / 1_000_000.0,
          projections.complete() ? "seeded" : "empty/degraded");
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

  public static void clearProjectionBundle(Path rocksDbDir) throws IOException {
    Path projections = rocksDbDir.resolve(PROJECTIONS_DIR);
    Path manifest = projections.resolve(PROJECTIONS_MANIFEST);
    Files.deleteIfExists(manifest);
    if (Files.isDirectory(projections)) {
      forceDirectory(projections);
    }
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

  private static ProjectionSeed loadProjectionBundle(
      Path dir, RocksDbIndex index, Map<String, String> opts)
      throws IOException {
    Optional<IndexPoint> indexTip = index.tip();
    boolean allowMissing = opts.containsKey("--allow-missing-projections");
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
    if (indexTip.isPresent() && !indexTip.get().equals(manifestTip)) {
      if (manifestTip.compareTo(indexTip.get()) < 0 && opts.containsKey("--immutabledb")) {
        return RocksDbProjectionRepair.repairStaleBundle(
            opts,
            dir,
            index,
            opts.getOrDefault("--network", p.getProperty("network", "")),
            bundle,
            manifestTip,
            indexTip.get());
      }
      throw new IllegalStateException(
          "RocksDB projection manifest tip "
              + manifestTip
              + " does not match index tip "
              + indexTip.get());
    }
    return new ProjectionSeed(true, snapshots, Optional.of(bundle));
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
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    properties.store(bytes, comment);
    try (FileChannel channel =
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
      channel.write(ByteBuffer.wrap(bytes.toByteArray()));
      channel.force(true);
    }
    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    forceDirectory(target.getParent());
  }

  private static void forceDirectory(Path dir) throws IOException {
    try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
      channel.force(true);
    } catch (IOException e) {
      if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
        return;
      }
      throw e;
    }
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
