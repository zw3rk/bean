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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.InMemoryIndex;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Koios-parity tx-metadata label routes ({@code /tx/metalabels} = tx_metalabels, {@code
 * /tx/by-metalabel/{label}} = tx_by_metalabel) — WS-4. Indexes two txs whose aux-data carries labels
 * {721, 674} and {674}, then asserts the distinct ascending label set and the per-label tx lists.
 * Negative: an unused label yields an empty list, a non-numeric label is a 400.
 */
final class RichHttpServerMetadataLabelTest {

  private static final HexFormat HEX = HexFormat.of();

  private final byte[] addr = Fixtures.bytes(57, 0x01);

  private InMemoryIndex index;
  private RichHttpServer server;
  private String base;
  private HttpClient client;

  /** Alonzo+ aux-data {@code #6.259({0 => {label => "v", …}})} carrying the given labels. */
  private static byte[] aux(long... labels) {
    CborWriter w = new CborWriter().writeTag(259).writeMapHeader(1).writeInt(0).writeMapHeader(labels.length);
    for (long l : labels) {
      w.writeInt(l).writeText("v");
    }
    return w.toByteArray();
  }

  private void indexApply(long slot, int hashFill, int txFill, long... labels) {
    index.apply(
        new IngestBlock(
            Fixtures.point(slot, hashFill),
            slot,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(txFill, List.of(), List.of(Fixtures.adaOut(addr, 1_000_000L))),
                    Fixtures.emptyWits(),
                    aux(labels),
                    true))));
  }

  @BeforeEach
  void setUp() throws Exception {
    index = new InMemoryIndex();
    indexApply(100, 0xA1, 0x10, 721, 674); // tx 0x10: CIP-25 + CIP-20
    indexApply(200, 0xB2, 0x20, 674); // tx 0x20: CIP-20 only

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
  void metalabelsAreDistinctAndAscending() throws Exception {
    HttpResponse<String> r = get("/tx/metalabels");
    assertEquals(200, r.statusCode());
    assertEquals("[674,721]", r.body());
  }

  @Test
  void byMetalabelFiltersToCarryingTxs() throws Exception {
    String tx10 = HEX.formatHex(Fixtures.txId(0x10));
    String tx20 = HEX.formatHex(Fixtures.txId(0x20));

    String l721 = get("/tx/by-metalabel/721").body();
    assertTrue(l721.contains(tx10), l721);
    assertFalse(l721.contains(tx20), l721); // tx 0x20 has no 721

    String l674 = get("/tx/by-metalabel/674").body();
    assertTrue(l674.contains(tx10), l674);
    assertTrue(l674.contains(tx20), l674); // both carry 674
  }

  @Test
  void unusedLabelIsEmpty() throws Exception {
    assertEquals("[]", get("/tx/by-metalabel/999").body());
  }

  @Test
  void nonNumericLabelIs400() throws Exception {
    assertEquals(400, get("/tx/by-metalabel/notalabel").statusCode());
  }
}
