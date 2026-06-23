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
package com.zw3rk.bean.sentry.enricher;

import com.zw3rk.bean.sentry.event.RawObject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Walks the ingest's content-addressed object store ({@code <dataDir>/raw/block} and {@code
 * .../raw/tx}, the {@link RawObject} layout) and enriches each captured object exactly once: blocks
 * → tx-ids ({@code block_contents.jsonl}), txs → real Cardano txids ({@code tx_identity.jsonl}). A
 * {@code processed.txt} ledger makes runs incremental and idempotent — re-scans skip what is
 * already done, so the service can poll the growing store. No Kafka needed for the MVP (infra §5
 * lean path).
 */
public final class ObjectStoreEnricher implements Enricher {

  private final Path rawBlockDir;
  private final Path rawTxDir;
  private final Path blockOut;
  private final Path txOut;
  private final Path processedFile;
  private final Set<String> processed = new HashSet<>();

  public ObjectStoreEnricher(Path dataDir, Path outDir) {
    this.rawBlockDir = dataDir.resolve("raw").resolve(RawObject.Kind.BLOCK.name().toLowerCase());
    this.rawTxDir = dataDir.resolve("raw").resolve(RawObject.Kind.TX.name().toLowerCase());
    try {
      Files.createDirectories(outDir);
    } catch (IOException e) {
      throw new UncheckedIOException("creating enricher out dir " + outDir, e);
    }
    this.blockOut = outDir.resolve("block_contents.jsonl");
    this.txOut = outDir.resolve("tx_identity.jsonl");
    this.processedFile = outDir.resolve("processed.txt");
    loadProcessed();
  }

  /** Process every not-yet-seen object; returns how many were enriched this pass. */
  public synchronized int enrichOnce() {
    int n = 0;
    n += scan(rawBlockDir, "block");
    n += scan(rawTxDir, "tx");
    return n;
  }

  private int scan(Path dir, String kind) {
    if (!Files.isDirectory(dir)) {
      return 0;
    }
    int n = 0;
    try (Stream<Path> walk = Files.walk(dir)) {
      for (Path path :
          (Iterable<Path>) walk.filter(p -> p.toString().endsWith(".cbor"))::iterator) {
        String sha = stripCbor(path.getFileName().toString());
        String key = kind + "/" + sha;
        if (processed.contains(key)) {
          continue;
        }
        if (enrich(kind, sha, Files.readAllBytes(path))) {
          markProcessed(
              key); // mark only after a successful write — a crash re-processes, never skips
          n++;
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("scanning " + dir, e);
    }
    return n;
  }

  private boolean enrich(String kind, String sha, byte[] bytes) {
    if (kind.equals("block")) {
      Optional<BlockContents> contents = BlockEnricher.enrich(sha, bytes);
      contents.ifPresent(c -> appendLine(blockOut, c.toJson()));
      return contents.isPresent(); // a non-Conway/garbage block is left unmarked to retry later
    }
    appendLine(
        txOut, TxEnricher.enrich(sha, bytes).toJson()); // tx identity always records (decoded flag)
    return true;
  }

  private void loadProcessed() {
    if (Files.exists(processedFile)) {
      try {
        processed.addAll(Files.readAllLines(processedFile));
      } catch (IOException e) {
        throw new UncheckedIOException("reading " + processedFile, e);
      }
    }
  }

  private void markProcessed(String key) {
    processed.add(key);
    appendLine(processedFile, key);
  }

  private static void appendLine(Path file, String line) {
    try {
      Files.write(
          file,
          (line + "\n").getBytes(StandardCharsets.UTF_8),
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("appending to " + file, e);
    }
  }

  private static String stripCbor(String name) {
    return name.endsWith(".cbor") ? name.substring(0, name.length() - ".cbor".length()) : name;
  }

  /** The number of objects this enricher has processed (for the service log). */
  public synchronized int processedCount() {
    return processed.size();
  }

  /** Convenience for tests/ops: the output JSONL files. */
  public List<Path> outputs() {
    return List.of(blockOut, txOut);
  }
}
