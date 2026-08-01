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
package com.zw3rk.bean.index.rollback;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.BeanIndexMain;
import com.zw3rk.bean.index.ingest.N2nBlockSource;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.api.SettledBlockWriter;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/**
 * Builds a tiny deterministic LSM base and matching driver ImmutableDB for local rollback drills.
 *
 * <p>The LSM base contains one Conway fixture block at a synthetic base point. The driver store
 * contains the same base block plus one real-header forward block from the fixture, so {@link
 * N2nBlockSource} can decode the header, BlockFetch the body by its real header hash, apply it
 * live, and then roll back to the synthetic base point.
 */
public final class SyntheticRollbackFixtureMain {

  private static final HexFormat HEX = HexFormat.of();

  private SyntheticRollbackFixtureMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parseArgs(args);
    if (opts.containsKey("--help")) {
      usage();
      return;
    }
    Path outDir = requiredPath(opts, "--out-dir");
    Path blockFixture = requiredPath(opts, "--block-fixture");
    String network = opts.getOrDefault("--network", "preview");
    long baseBlockNo = Long.parseLong(opts.getOrDefault("--base-block-no", "1"));
    long baseSlot = Long.parseLong(opts.getOrDefault("--base-slot", "1000"));
    byte[] baseHash =
        opts.containsKey("--base-hash") ? HEX.parseHex(opts.get("--base-hash")) : filledHash(0x5A);
    if (baseHash.length != 32) {
      throw new IllegalArgumentException("--base-hash must be 32 bytes hex");
    }
    prepareOutputDirectory(outDir, opts.containsKey("--force"));

    byte[] blockBytes = Files.readAllBytes(blockFixture);
    BlockView view = BlockView.decode(blockBytes);
    if (!view.isConway()) {
      throw new IllegalArgumentException("fixture is not a Conway block: " + blockFixture);
    }
    BlockHeader forwardHeader = view.header();
    byte[] ns8Header = ns8ConwayHeader(view.headerCbor());
    byte[] forwardHash = view.headerHash();

    Path baseImmutable = outDir.resolve("base-immutable");
    Path driverImmutable = outDir.resolve("driver-immutable");
    Path lsmDir = outDir.resolve("lsm");

    try (SettledBlockWriter db = SettledBlockWriter.create(baseImmutable)) {
      db.append(baseBlockNo, baseSlot, baseHash, new byte[] {0}, blockBytes);
    }
    try (SettledBlockWriter db = SettledBlockWriter.create(driverImmutable)) {
      db.append(baseBlockNo, baseSlot, baseHash, new byte[] {0}, blockBytes);
      db.append(baseBlockNo + 1, forwardHeader.slot(), forwardHash, ns8Header, blockBytes);
    }

    BeanIndexMain.main(
        new String[] {
          "--backend=lsm",
          "--build",
          "--lsm-dir=" + lsmDir,
          "--immutabledb=" + baseImmutable,
          "--network=" + network
        });

    Properties evidence = new Properties();
    evidence.setProperty("network", network);
    evidence.setProperty("baseImmutable", baseImmutable.toString());
    evidence.setProperty("driverImmutable", driverImmutable.toString());
    evidence.setProperty("lsmDir", lsmDir.toString());
    evidence.setProperty("baseBlockNo", Long.toString(baseBlockNo));
    evidence.setProperty("baseSlot", Long.toString(baseSlot));
    evidence.setProperty("baseHash", HEX.formatHex(baseHash));
    evidence.setProperty("forwardStoredBlockNo", Long.toString(baseBlockNo + 1));
    evidence.setProperty("forwardHeaderBlockNo", Long.toString(forwardHeader.blockNo()));
    evidence.setProperty("forwardSlot", Long.toString(forwardHeader.slot()));
    evidence.setProperty("forwardHash", HEX.formatHex(forwardHash));
    evidence.setProperty("blockFixture", blockFixture.toString());
    try (var out = Files.newOutputStream(outDir.resolve("synthetic-rollback-fixture.properties"))) {
      evidence.store(out, "bean-index synthetic rollback fixture");
    }

    System.out.println("[rollback-fixture] outDir=" + outDir);
    System.out.println("[rollback-fixture] lsmDir=" + lsmDir);
    System.out.println("[rollback-fixture] driverImmutable=" + driverImmutable);
    System.out.println("[rollback-fixture] baseSlot=" + baseSlot);
    System.out.println("[rollback-fixture] forwardSlot=" + forwardHeader.slot());
  }

  private static byte[] ns8ConwayHeader(byte[] conwayHeaderCbor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex())
        .writeCborInCbor(conwayHeaderCbor)
        .toByteArray();
  }

  private static byte[] filledHash(int value) {
    byte[] hash = new byte[32];
    java.util.Arrays.fill(hash, (byte) value);
    return hash;
  }

  private static void prepareOutputDirectory(Path outDir, boolean force) throws IOException {
    if (Files.exists(outDir) && !force && !isEmpty(outDir)) {
      throw new IllegalArgumentException("output directory is not empty: " + outDir);
    }
    if (force && Files.exists(outDir)) {
      try (var walk = Files.walk(outDir)) {
        for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
          if (!path.equals(outDir)) {
            Files.delete(path);
          }
        }
      }
    }
    Files.createDirectories(outDir);
  }

  private static boolean isEmpty(Path dir) throws IOException {
    if (!Files.isDirectory(dir)) {
      return false;
    }
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
      return !stream.iterator().hasNext();
    }
  }

  private static Path requiredPath(Map<String, String> opts, String name) {
    String value = opts.get(name);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("missing required argument " + name);
    }
    return Path.of(value).toAbsolutePath();
  }

  private static Map<String, String> parseArgs(String[] args) {
    Map<String, String> opts = new TreeMap<>();
    for (int i = 0; i < args.length; i++) {
      String arg = args[i];
      if (!arg.startsWith("--")) {
        throw new IllegalArgumentException("unexpected positional argument: " + arg);
      }
      int eq = arg.indexOf('=');
      if (eq >= 0) {
        opts.put(arg.substring(0, eq), arg.substring(eq + 1));
      } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
        opts.put(arg, args[++i]);
      } else {
        opts.put(arg, "true");
      }
    }
    return opts;
  }

  private static void usage() {
    System.out.println(
        """
        Usage: rollbackFixture --out-dir=<dir> --block-fixture=<conway-block.cbor> [options]

        Options:
          --network=<network>          network name for the generated LSM manifest, default preview
          --base-block-no=<n>          stored base block number, default 1
          --base-slot=<slot>           synthetic base slot, default 1000
          --base-hash=<hex>            synthetic 32-byte base hash, default test hash
          --force                      clear an existing output directory first
        """);
  }
}
