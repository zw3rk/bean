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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.sentry.event.BloomFilter;
import com.zw3rk.bean.sentry.event.ClaimCodec;
import com.zw3rk.bean.sentry.event.ClaimRequest;
import com.zw3rk.bean.sentry.event.ClaimResponse;
import com.zw3rk.bean.sentry.event.ClaimResponse.ClaimResult;
import com.zw3rk.bean.sentry.event.ClaimResponse.Decision;
import com.zw3rk.bean.sentry.event.RawObject;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
final class HttpCoordinatorClientTest {

  private HttpServer server;
  private String base;
  private final Map<String, byte[]> puts = new ConcurrentHashMap<>(); // path -> body

  private static byte[] id(int b) {
    byte[] x = new byte[32];
    Arrays.fill(x, (byte) b);
    return x;
  }

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    base = "http://127.0.0.1:" + server.getAddress().getPort();

    server.createContext(
        "/v1/known.bloom",
        ex -> {
          byte[] bloom = BloomFilter.builder(1 << 16, 7, 5L).add(id(0xAA)).build().toBytes();
          ex.sendResponseHeaders(200, bloom.length);
          ex.getResponseBody().write(bloom);
          ex.close();
        });

    server.createContext(
        "/v1/bodies/claim",
        ex -> {
          ClaimRequest req = ClaimCodec.decodeRequest(ex.getRequestBody().readAllBytes());
          List<ClaimResult> results = new ArrayList<>();
          for (ClaimRequest.ClaimItem item : req.items()) {
            String url = base + "/put/" + HexFormat.of().formatHex(item.id());
            results.add(new ClaimResult(item.id(), Decision.UPLOAD, url, 9_999_999_999L));
          }
          byte[] body = ClaimCodec.encodeResponse(new ClaimResponse(results));
          ex.sendResponseHeaders(200, body.length);
          ex.getResponseBody().write(body);
          ex.close();
        });

    server.createContext(
        "/put/",
        ex -> {
          puts.put(ex.getRequestURI().getPath(), ex.getRequestBody().readAllBytes());
          ex.sendResponseHeaders(200, -1);
          ex.close();
        });

    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  @Test
  void fetchBloomClaimAndPutOverHttp() {
    HttpCoordinatorClient client = new HttpCoordinatorClient(base, "");

    Optional<BloomFilter> bloom = client.fetchBloom("preview", 0);
    assertTrue(bloom.isPresent());
    assertEquals(5L, bloom.get().generation());
    assertTrue(bloom.get().mightContain(id(0xAA)));

    ClaimResponse resp =
        client.claim(
            new ClaimRequest(
                "preview", List.of(new ClaimRequest.ClaimItem(RawObject.Kind.TX, id(0xCC)))));
    assertEquals(1, resp.results().size());
    assertEquals(Decision.UPLOAD, resp.results().get(0).decision());

    String url = resp.results().get(0).putUrl();
    byte[] body = {1, 2, 3, 4};
    client.putBody(url, body);
    assertArrayEquals(
        body, puts.get("/put/" + HexFormat.of().formatHex(id(0xCC))), "body PUT to R2");
  }

  @Test
  void bodyCaptureCoordinatorUploadsThroughTheRealClient() {
    HttpCoordinatorClient client = new HttpCoordinatorClient(base, "");
    try (BodyCaptureCoordinator c = new BodyCaptureCoordinator(client, 256, 64)) {
      c.submit("preview", RawObject.Kind.TX, id(0xDD), new byte[] {9, 9});
      assertEquals(1, c.drainBatch());
      assertEquals(1, c.uploadedCount());
      assertTrue(puts.containsKey("/put/" + HexFormat.of().formatHex(id(0xDD))));
    }
  }
}
