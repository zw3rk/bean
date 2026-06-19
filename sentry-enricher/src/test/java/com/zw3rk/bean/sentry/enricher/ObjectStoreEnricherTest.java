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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ObjectStoreEnricherTest {

  private static byte[] fixtureBlock() {
    try (var in =
        ObjectStoreEnricherTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] minimalTx() {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static void writeObject(Path dataDir, String kind, String sha, byte[] bytes)
      throws IOException {
    Path dir = dataDir.resolve("raw").resolve(kind);
    Files.createDirectories(dir);
    Files.write(dir.resolve(sha + ".cbor"), bytes);
  }

  @Test
  void enrichesBlocksAndTxsThenIsIdempotent(@TempDir Path dataDir, @TempDir Path outDir)
      throws IOException {
    writeObject(dataDir, "block", "aa".repeat(32), fixtureBlock());
    writeObject(dataDir, "tx", "bb".repeat(32), minimalTx());

    ObjectStoreEnricher enricher = new ObjectStoreEnricher(dataDir, outDir);
    assertEquals(2, enricher.enrichOnce(), "one block + one tx enriched");

    List<String> blocks = Files.readAllLines(outDir.resolve("block_contents.jsonl"));
    assertEquals(1, blocks.size());
    assertTrue(blocks.get(0).contains("\"block_hash\""), blocks.get(0));
    assertTrue(blocks.get(0).contains("\"tx_ids\":["), blocks.get(0));

    List<String> txs = Files.readAllLines(outDir.resolve("tx_identity.jsonl"));
    assertEquals(1, txs.size());
    assertTrue(txs.get(0).contains("\"decoded\":true"), txs.get(0));

    // Idempotent within a run.
    assertEquals(0, enricher.enrichOnce(), "already-processed objects are skipped");

    // Idempotent across restarts (processed.txt is the durable ledger).
    ObjectStoreEnricher restarted = new ObjectStoreEnricher(dataDir, outDir);
    assertEquals(0, restarted.enrichOnce(), "a fresh enricher reloads the processed ledger");
    assertEquals(
        1, Files.readAllLines(outDir.resolve("block_contents.jsonl")).size(), "no dup lines");
  }
}
