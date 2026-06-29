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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.QueryIndex;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Koios-parity epoch-block-protocols route ({@code /epoch/{e}/block-protocols} =
 * epoch_block_protocols) — increment D. A uniform epoch→slot map (epochLength 100) puts epoch 1 =
 * [100,200). Seeds blocks carrying captured header protocol versions (the live-follow path), then
 * asserts the per-(major,minor) aggregation, the epoch filter, a rollback regression, and an
 * InMemory↔OffHeap equivalence. Blocks with no captured version (from-genesis) contribute nothing.
 */
final class RichHttpServerBlockProtocolsTest {

  private static final LongUnaryOperator EPOCHS = e -> e * 100;

  private InMemoryIndex index;
  private RichHttpServer server;
  private String base;
  private HttpClient client;

  private static IngestBlock protoBlock(long slot, int hashFill, int major, int minor) {
    return new IngestBlock(Fixtures.point(slot, hashFill), slot, List.of(), major, minor);
  }

  private static void seed(Consumer<IngestBlock> apply) {
    apply.accept(protoBlock(150, 0x15, 9, 0)); // epoch 1, Conway
    apply.accept(protoBlock(160, 0x16, 9, 0)); // epoch 1, Conway
    apply.accept(protoBlock(170, 0x17, 10, 0)); // epoch 1, next major (a "hard fork" block)
    apply.accept(protoBlock(250, 0x25, 10, 0)); // epoch 2
  }

  @BeforeEach
  void setUp() throws Exception {
    index = new InMemoryIndex();
    seed(index::apply);
    server = new RichHttpServer(index, null, null, null, 1, EPOCHS);
    base = "http://127.0.0.1:" + server.start(0);
    client = HttpClient.newHttpClient();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.close();
    }
  }

  private HttpResponse<String> get(String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void aggregatesProtocolCountsForTheEpoch() throws Exception {
    String b = get("/epoch/1/block-protocols").body();
    // Epoch 1: two (9,0) blocks + one (10,0); epoch 2's (10,0) excluded.
    assertTrue(b.contains("\"proto_major\":9,\"proto_minor\":0,\"blocks\":2"), b);
    assertTrue(b.contains("\"proto_major\":10,\"proto_minor\":0,\"blocks\":1"), b);
  }

  @Test
  void emptyEpochIsEmptyArray() throws Exception {
    assertEquals("[]", get("/epoch/3/block-protocols").body());
  }

  @Test
  void rollbackUndoesBlockProtocolCounts() throws Exception {
    index.rollbackTo(Fixtures.point(160, 0x16)); // drop slot 170 (the (10,0) block) and slot 250
    String b = get("/epoch/1/block-protocols").body();
    assertTrue(b.contains("\"proto_major\":9,\"proto_minor\":0,\"blocks\":2"), b);
    assertFalse(b.contains("\"proto_major\":10"), b);
  }

  @Test
  void inMemoryAndOffHeapAggregateIdentically(@TempDir Path dir) throws Exception {
    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      seed(off::apply);
      List<QueryIndex.BlockProtoCount> mem = index.blockProtocols(100, 200);
      List<QueryIndex.BlockProtoCount> offCounts = off.blockProtocols(100, 200);
      assertEquals(2, mem.size(), "two distinct versions in epoch 1");
      assertEquals(mem, offCounts, "same per-version counts + order");
    }
  }
}
