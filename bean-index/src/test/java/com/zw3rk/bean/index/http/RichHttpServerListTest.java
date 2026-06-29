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
import com.zw3rk.bean.index.cnt.CardanoAddress;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Koios-parity list routes ({@code /addresses} = address_list, {@code /accounts} = account_list) —
 * increment B. Seeds three base addresses (distinct payment + stake parts), then exercises cursor
 * paging (no overlap/gap, last page {@code next_cursor: null}), the account list, a malformed-cursor
 * 400, and an InMemory↔OffHeap distinct-key equivalence.
 */
final class RichHttpServerListTest {

  private static final HexFormat HEX = HexFormat.of();

  // Base addresses (header 0x01 = base, mainnet): [0x01][payment 28][stake 28] — sorted by payment.
  private static final byte[] addrA = baseAddr(0xAA, 0x11);
  private static final byte[] addrB = baseAddr(0xBB, 0x22);
  private static final byte[] addrC = baseAddr(0xCC, 0x33);

  private InMemoryIndex index;
  private RichHttpServer server;
  private String base;
  private HttpClient client;

  private static byte[] baseAddr(int payFill, int stakeFill) {
    byte[] a = new byte[57];
    a[0] = 0x01;
    Arrays.fill(a, 1, 29, (byte) payFill);
    Arrays.fill(a, 29, 57, (byte) stakeFill);
    return a;
  }

  private static void seed(java.util.function.Consumer<IngestBlock> apply) {
    apply.accept(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L)))),
                Fixtures.btx(
                    Fixtures.tx(0x11, List.of(), List.of(Fixtures.adaOut(addrB, 1_000_000L)))))));
    apply.accept(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(0x20, List.of(), List.of(Fixtures.adaOut(addrC, 1_000_000L)))))));
  }

  @BeforeEach
  void setUp() throws Exception {
    index = new InMemoryIndex();
    seed(index::apply);
    server = new RichHttpServer(index);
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
  void addressListPagesWithoutOverlapOrGap() throws Exception {
    // Page 1 of 2: addrA, addrB (lexicographic by raw address). next_cursor = addrB.
    HttpResponse<String> p1 = get("/addresses?limit=2");
    assertEquals(200, p1.statusCode());
    assertTrue(p1.body().contains(CardanoAddress.toBech32(addrA)), p1.body());
    assertTrue(p1.body().contains(CardanoAddress.toBech32(addrB)), p1.body());
    assertFalse(p1.body().contains(CardanoAddress.toBech32(addrC)), p1.body());
    assertTrue(p1.body().contains("\"next_cursor\":\"" + HEX.formatHex(addrB) + "\""), p1.body());

    // Page 2: addrC, last page (next_cursor null), no overlap with page 1.
    HttpResponse<String> p2 = get("/addresses?limit=2&after=" + HEX.formatHex(addrB));
    assertTrue(p2.body().contains(CardanoAddress.toBech32(addrC)), p2.body());
    assertFalse(p2.body().contains(CardanoAddress.toBech32(addrA)), p2.body());
    assertTrue(p2.body().contains("\"next_cursor\":null"), p2.body());
  }

  @Test
  void accountListHasDistinctStakeAccounts() throws Exception {
    String b = get("/accounts").body();
    // Three distinct stake credentials (0x11/0x22/0x33), as bech32 stake addresses + raw credential.
    assertTrue(b.contains("\"stake_address\":\"stake1"), b);
    assertTrue(b.contains("11".repeat(28)), b);
    assertTrue(b.contains("22".repeat(28)), b);
    assertTrue(b.contains("33".repeat(28)), b);
    assertTrue(b.contains("\"is_script\":false"), b);
  }

  @Test
  void malformedCursorIs400() throws Exception {
    assertEquals(400, get("/addresses?after=zznothex").statusCode());
  }

  @Test
  void inMemoryAndOffHeapPageIdentically(@TempDir Path dir) throws Exception {
    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      seed(off::apply);
      List<byte[]> memAddrs = index.pageDistinctAddresses(null, 100);
      List<byte[]> offAddrs = off.pageDistinctAddresses(null, 100);
      assertEquals(3, memAddrs.size());
      assertEquals(memAddrs.size(), offAddrs.size(), "same address count");
      for (int i = 0; i < memAddrs.size(); i++) {
        assertTrue(Arrays.equals(memAddrs.get(i), offAddrs.get(i)), "address " + i + " matches + same order");
      }
      // Stake credentials too.
      List<byte[]> memCreds = index.pageDistinctStakeCredKeys(null, 100);
      List<byte[]> offCreds = off.pageDistinctStakeCredKeys(null, 100);
      assertEquals(3, memCreds.size());
      for (int i = 0; i < memCreds.size(); i++) {
        assertTrue(Arrays.equals(memCreds.get(i), offCreds.get(i)), "cred " + i + " matches + same order");
      }
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }
}
