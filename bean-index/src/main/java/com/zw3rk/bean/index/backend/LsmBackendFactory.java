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
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

/** Builds the production LSM backend: read-only base plus live rollback-aware overlay. */
public final class LsmBackendFactory implements BackendFactory {

  public static final String MANIFEST = "bean-index-lsm.properties";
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
      return new SimpleIndexBackend(
          live, null, BackendCapabilities.lsm(), baseTip, seed, live);
    } catch (Exception e) {
      base.close();
      throw e;
    }
  }

  public static void writeManifest(Path dir, String network, String immutableDb, IndexPoint tip)
      throws IOException {
    Files.createDirectories(dir.resolve(PROJECTIONS_DIR));
    Properties p = new Properties();
    p.setProperty("schemaVersion", Integer.toString(SCHEMA_VERSION));
    p.setProperty("gitSha", System.getProperty("bean.gitSha", "unknown"));
    p.setProperty("network", network);
    p.setProperty("immutableDb", immutableDb == null ? "" : immutableDb);
    p.setProperty("tipSlot", Long.toString(tip.slot()));
    p.setProperty("tipHash", tip.hashHex());
    p.setProperty("projection.handle.version", "1");
    p.setProperty("projection.dexPools.version", "1");
    p.setProperty("projection.dexTrades.version", "1");
    p.setProperty("projection.ledger.version", "1");
    try (OutputStream out = Files.newOutputStream(dir.resolve(MANIFEST))) {
      p.store(out, "bean-index LSM backend manifest");
    }
    try (OutputStream out = Files.newOutputStream(dir.resolve(PROJECTIONS_DIR).resolve(MANIFEST))) {
      p.store(out, "bean-index LSM projection bundle manifest");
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
    return new ProjectionSeed(true);
  }

  private static Path lsmDir(Map<String, String> opts) {
    String dir = opts.get("--lsm-dir");
    if (dir == null) {
      throw new IllegalArgumentException("--backend=lsm requires --lsm-dir=<dir>");
    }
    return Path.of(dir);
  }
}
