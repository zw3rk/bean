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
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Koios-parity epoch-output route ({@code /epoch/{e}/tx-outs} = tx_outs_epoch) — increment E. A
 * uniform epoch→slot map (epochLength 100) puts epoch 1 = [100,200). Seeds two outputs in epoch 1 +
 * one in epoch 2, then asserts the epoch filter, cursor paging within the epoch, a rollback that
 * drops a later-epoch output (regression), and an InMemory↔OffHeap range equivalence.
 */
final class RichHttpServerTxOutsEpochTest {

  private static final LongUnaryOperator EPOCHS = e -> e * 100; // epochLength 100

  private static final byte[] A = baseAddr(0xAA);
  private static final byte[] B = baseAddr(0xBB);
  private static final byte[] C = baseAddr(0xCC);

  private InMemoryIndex index;
  private RichHttpServer server;
  private String base;
  private HttpClient client;

  private static byte[] baseAddr(int fill) {
    byte[] a = new byte[57];
    a[0] = 0x01;
    Arrays.fill(a, 1, 57, (byte) fill);
    return a;
  }

  private static void seed(Consumer<IngestBlock> apply) {
    // Epoch 1 (slot 150): one tx with two outputs (A, B).
    apply.accept(
        new IngestBlock(
            Fixtures.point(150, 0x15),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x10,
                        List.of(),
                        List.of(Fixtures.adaOut(A, 1_000_000L), Fixtures.adaOut(B, 2_000_000L)))))));
    // Epoch 2 (slot 250): one output (C).
    apply.accept(
        new IngestBlock(
            Fixtures.point(250, 0x25),
            2,
            List.of(Fixtures.btx(Fixtures.tx(0x20, List.of(), List.of(Fixtures.adaOut(C, 3_000_000L)))))));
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

  private static String cursor(String body) {
    int i = body.indexOf("\"next_cursor\":\"");
    if (i < 0) {
      return null;
    }
    int start = i + "\"next_cursor\":\"".length();
    return body.substring(start, body.indexOf('"', start));
  }

  @Test
  void epochFilterOnlyReturnsThatEpochsOutputs() throws Exception {
    String b = get("/epoch/1/tx-outs").body();
    assertTrue(b.contains(CardanoAddress.toBech32(A)), b);
    assertTrue(b.contains(CardanoAddress.toBech32(B)), b);
    assertFalse(b.contains(CardanoAddress.toBech32(C)), b); // C is epoch 2
    assertTrue(b.contains("\"value\":1000000"), b);
    assertTrue(b.contains("\"next_cursor\":null"), b); // both fit one page
  }

  @Test
  void pagesWithinTheEpochWithoutOverlap() throws Exception {
    // Sorted by (slot, ref): A (output index 0) precedes B (index 1).
    HttpResponse<String> p1 = get("/epoch/1/tx-outs?limit=1");
    assertEquals(200, p1.statusCode());
    assertTrue(p1.body().contains(CardanoAddress.toBech32(A)), p1.body());
    assertFalse(p1.body().contains(CardanoAddress.toBech32(B)), p1.body());
    String c1 = cursor(p1.body());
    assertTrue(c1 != null && !c1.equals("null"), "page 1 has a cursor: " + p1.body());

    HttpResponse<String> p2 = get("/epoch/1/tx-outs?limit=1&after=" + c1);
    assertTrue(p2.body().contains(CardanoAddress.toBech32(B)), p2.body());
    assertFalse(p2.body().contains(CardanoAddress.toBech32(A)), p2.body());
    String c2 = cursor(p2.body());

    // A page that returns exactly `limit` items still carries a cursor; the next page is empty/null.
    HttpResponse<String> p3 = get("/epoch/1/tx-outs?limit=1&after=" + c2);
    assertEquals("{\"items\":[],\"next_cursor\":null}", p3.body());
  }

  @Test
  void rollbackDropsLaterEpochOutputs() throws Exception {
    index.rollbackTo(Fixtures.point(150, 0x15)); // keep epoch 1 (slot 150), drop epoch 2 (slot 250)
    assertEquals("{\"items\":[],\"next_cursor\":null}", get("/epoch/2/tx-outs").body());
    assertTrue(get("/epoch/1/tx-outs").body().contains(CardanoAddress.toBech32(A)));
  }

  @Test
  void inMemoryAndOffHeapRangeMatch(@TempDir Path dir) throws Exception {
    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      seed(off::apply);
      List<Match> mem = index.outputsBySlotRange(100, 200, null, 100);
      List<Match> offRange = off.outputsBySlotRange(100, 200, null, 100);
      assertEquals(2, mem.size());
      assertEquals(mem.size(), offRange.size(), "same output count in epoch 1");
      for (int i = 0; i < mem.size(); i++) {
        assertEquals(mem.get(i).ref(), offRange.get(i).ref(), "output " + i + " ref + same order");
      }
    }
  }
}
