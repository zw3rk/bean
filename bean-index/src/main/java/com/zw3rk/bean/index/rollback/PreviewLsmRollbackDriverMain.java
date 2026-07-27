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

import com.zw3rk.bean.index.backend.LsmBackendFactory;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.function.Consumer;

/** Operator entrypoint for preview LSM rollback-window evidence. */
public final class PreviewLsmRollbackDriverMain {

  private static final HexFormat HEX = HexFormat.of();

  private PreviewLsmRollbackDriverMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parseArgs(args);
    if (opts.containsKey("--help")) {
      usage();
      return;
    }
    Path lsmDir = requiredPath(opts, "--lsm-dir");
    Path immutableDbDir = requiredPath(opts, "--immutabledb");
    int port = Integer.parseInt(opts.getOrDefault("--port", "0"));
    long networkMagic = Long.parseLong(opts.getOrDefault("--relay-magic", "2"));
    int forwardCount = Integer.parseInt(opts.getOrDefault("--forward-count", "1"));
    if (forwardCount < 1) {
      throw new IllegalArgumentException("forwardCount must be at least 1");
    }
    long rollbackDelayMillis = Long.parseLong(opts.getOrDefault("--rollback-delay-ms", "5000"));
    Path eventLog =
        opts.containsKey("--event-log") ? Path.of(opts.get("--event-log")).toAbsolutePath() : null;

    Properties manifest = loadManifest(lsmDir);
    long baseSlot = Long.parseLong(manifest.getProperty("tipSlot", "-1"));
    byte[] baseHash = HEX.parseHex(manifest.getProperty("tipHash", ""));

    try (SettledBlockReader settledBlocks = SettledBlockReader.open(immutableDbDir)) {
      SettledBlockReader.Block base =
          settledBlocks
              .find(baseHash)
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "LSM tip hash from "
                              + lsmDir.resolve(LsmBackendFactory.MANIFEST)
                              + " is not present in "
                              + immutableDbDir));
      if (base.point().slot() != baseSlot) {
        throw new IllegalStateException(
            "LSM manifest tip slot "
                + baseSlot
                + " does not match ImmutableDB block slot "
                + base.point().slot());
      }
      List<SettledBlockReader.Block> blocks = new ArrayList<>();
      blocks.add(base);
      for (int i = 1; i <= forwardCount; i++) {
        long blockNo = base.blockNumber() + i;
        blocks.add(
            settledBlocks
                .read(blockNo)
                .orElseThrow(
                    () ->
                        new IllegalStateException(
                            "ImmutableDB does not contain block "
                                + blockNo
                                + " required by --forward-count="
                                + forwardCount)));
      }

      RollbackWindowChainReader reader = RollbackWindowChainReader.fromSettledBlocks(blocks);
      try (EventLog events = EventLog.open(eventLog);
          ScriptedRollbackPeer peer =
              new ScriptedRollbackPeer(
                  port,
                  networkMagic,
                  reader,
                  reader.firstPoint(),
                  forwardCount,
                  rollbackDelayMillis,
                  events)) {
        peer.start();
        System.out.println("[rollback-driver] listening on port " + peer.port());
        System.out.println("[rollback-driver] rollback point slot " + reader.firstPoint().slotNo());
        System.out.println("[rollback-driver] forward count " + forwardCount);
        Thread.currentThread().join();
      }
    }
  }

  private static Properties loadManifest(Path lsmDir) throws IOException {
    Path manifest = lsmDir.resolve(LsmBackendFactory.MANIFEST);
    Properties properties = new Properties();
    try (InputStream in = Files.newInputStream(manifest)) {
      properties.load(in);
    }
    return properties;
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
        Usage: rollbackDriver --lsm-dir=<dir> --immutabledb=<dir> [options]

        Options:
          --port=<port>                TCP port to listen on, default 0
          --relay-magic=<magic>        network magic, default 2 for preview
          --forward-count=<n>          live blocks to roll forward before rollback, default 1
          --rollback-delay-ms=<ms>     delay before the real rollback, default 5000
          --event-log=<path>           append structured event log lines
        """);
  }

  private static final class EventLog implements Consumer<String>, AutoCloseable {
    private final BufferedWriter writer;

    private EventLog(BufferedWriter writer) {
      this.writer = writer;
    }

    static EventLog open(Path path) throws IOException {
      if (path == null) {
        return new EventLog(null);
      }
      Path parent = path.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      return new EventLog(
          Files.newBufferedWriter(
              path,
              StandardOpenOption.CREATE,
              StandardOpenOption.APPEND,
              StandardOpenOption.WRITE));
    }

    @Override
    public synchronized void accept(String event) {
      System.out.println("[rollback-driver] " + event);
      if (writer == null) {
        return;
      }
      try {
        writer.write(event);
        writer.newLine();
        writer.flush();
      } catch (IOException e) {
        throw new IllegalStateException("failed to write rollback event log", e);
      }
    }

    @Override
    public void close() throws IOException {
      if (writer != null) {
        writer.close();
      }
    }
  }
}
