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
import com.zw3rk.bean.index.LayeredLsmIndex;
import com.zw3rk.bean.index.OffHeapIndex;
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

/** Builds the production LSM backend: read-only base plus live rollback-aware overlay. */
public final class LsmBackendFactory implements BackendFactory {

  public static final String MANIFEST = "bean-index-lsm.properties";
  public static final String PROJECTIONS_MANIFEST = "bean-index-projections.properties";
  public static final String PROJECTIONS_DIR = "projections";
  private static final int SCHEMA_VERSION = 1;
  private static final HexFormat HEX = HexFormat.of();

  @Override
  public String name() {
    return "lsm";
  }

  @Override
  public IndexBackend open(Map<String, String> opts) throws Exception {
    Path dir = lsmDir(opts);
    OffHeapIndex base = OffHeapIndex.openExisting(dir);
    try {
      Optional<IndexPoint> baseTip = base.tip();
      ProjectionSeed seed = validateProjectionBundle(dir, baseTip, opts);
      LayeredLsmIndex live = new LayeredLsmIndex(base);
      System.out.println(
          "[bean-index] opened LSM backend "
              + dir
              + "; matches="
              + base.matchCount()
              + "; baseTip="
              + baseTip);
      return new SimpleIndexBackend(live, null, BackendCapabilities.lsm(), baseTip, seed, live);
    } catch (Exception e) {
      base.close();
      throw e;
    }
  }

  public static void writeManifest(Path dir, String network, String immutableDb, IndexPoint tip)
      throws IOException {
    writeManifest(dir, network, immutableDb, tip, List.of());
  }

  public static void writeManifest(
      Path dir,
      String network,
      String immutableDb,
      IndexPoint tip,
      List<ProjectionSnapshot> snapshots)
      throws IOException {
    Files.createDirectories(dir.resolve(PROJECTIONS_DIR));
    Properties p = new Properties();
    p.setProperty("schemaVersion", Integer.toString(SCHEMA_VERSION));
    p.setProperty("gitSha", System.getProperty("bean.gitSha", "unknown"));
    p.setProperty("network", network);
    p.setProperty("immutableDb", immutableDb == null ? "" : immutableDb);
    p.setProperty("tipSlot", Long.toString(tip.slot()));
    p.setProperty("tipHash", tip.hashHex());
    writeProjectionSnapshots(p, snapshots);
    writePropertiesAtomically(
        dir.resolve(PROJECTIONS_DIR).resolve(PROJECTIONS_MANIFEST),
        p,
        "bean-index LSM projection bundle manifest");
    writePropertiesAtomically(dir.resolve(MANIFEST), p, "bean-index LSM backend manifest");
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

  private static ProjectionSeed validateProjectionBundle(
      Path dir, Optional<IndexPoint> baseTip, Map<String, String> opts) throws IOException {
    boolean allowMissing = opts.containsKey("--allow-missing-projections");
    Path manifest = dir.resolve(MANIFEST);
    Path projections = dir.resolve(PROJECTIONS_DIR);
    if (!Files.isRegularFile(manifest) || !Files.isDirectory(projections)) {
      if (allowMissing) {
        System.out.println(
            "[bean-index] WARNING: LSM projection bundle missing; continuing due to"
                + " --allow-missing-projections");
        return ProjectionSeed.EMPTY;
      }
      throw new IllegalStateException(
          "LSM backend "
              + dir
              + " is missing "
              + MANIFEST
              + " or "
              + PROJECTIONS_DIR
              + "; rebuild it or pass --allow-missing-projections for development");
    }
    Properties p = new Properties();
    try (InputStream in = Files.newInputStream(manifest)) {
      p.load(in);
    }
    if (Integer.parseInt(p.getProperty("schemaVersion", "0")) != SCHEMA_VERSION) {
      throw new IllegalStateException("unsupported LSM schemaVersion in " + manifest);
    }
    if (baseTip.isPresent()) {
      long manifestSlot = Long.parseLong(p.getProperty("tipSlot", "-1"));
      byte[] manifestHash = HEX.parseHex(p.getProperty("tipHash", ""));
      IndexPoint manifestTip = new IndexPoint(manifestSlot, manifestHash);
      if (!baseTip.get().equals(manifestTip)) {
        throw new IllegalStateException(
            "LSM manifest tip " + manifestTip + " does not match base tip " + baseTip.get());
      }
    }
    List<ProjectionSnapshot> snapshots = readProjectionSnapshots(p);
    if (snapshots.isEmpty()) {
      if (allowMissing) {
        System.out.println(
            "[bean-index] WARNING: LSM projection bundle empty; continuing due to"
                + " --allow-missing-projections");
        return ProjectionSeed.EMPTY;
      }
      throw new IllegalStateException("LSM projection bundle is empty in " + manifest);
    }
    for (ProjectionSnapshot snapshot : snapshots) {
      if (baseTip.isPresent() && !baseTip.get().equals(snapshot.tip())) {
        throw new IllegalStateException(
            "projection snapshot "
                + snapshot.name()
                + " tip "
                + snapshot.tip()
                + " does not match base tip "
                + baseTip.get());
      }
      snapshot.validateFile(projections);
    }
    ProjectionBundleStore.Bundle bundle = ProjectionBundleStore.readBundle(projections, snapshots);
    return new ProjectionSeed(true, snapshots, Optional.of(bundle));
  }

  private static void writePropertiesAtomically(Path target, Properties properties, String comment)
      throws IOException {
    Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
    try (OutputStream out = Files.newOutputStream(tmp)) {
      properties.store(out, comment);
    }
    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  private static List<ProjectionSnapshot> readProjectionSnapshots(Properties p) {
    int count = Integer.parseInt(p.getProperty("projection.count", "0"));
    List<ProjectionSnapshot> snapshots = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      String prefix = "projection." + i + ".";
      long slot = Long.parseLong(p.getProperty(prefix + "tipSlot", "-1"));
      byte[] hash = HEX.parseHex(p.getProperty(prefix + "tipHash", ""));
      snapshots.add(
          new ProjectionSnapshot(
              required(p, prefix + "name"),
              Integer.parseInt(required(p, prefix + "version")),
              new IndexPoint(slot, hash),
              required(p, prefix + "sha256"),
              required(p, prefix + "path")));
    }
    return List.copyOf(snapshots);
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing LSM manifest property " + key);
    }
    return value;
  }

  private static Path lsmDir(Map<String, String> opts) {
    String dir = opts.get("--lsm-dir");
    if (dir == null) {
      throw new IllegalArgumentException("--backend=lsm requires --lsm-dir=<dir>");
    }
    return Path.of(dir);
  }
}
