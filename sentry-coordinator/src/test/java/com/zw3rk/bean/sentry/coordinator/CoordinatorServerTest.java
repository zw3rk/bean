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
package com.zw3rk.bean.sentry.coordinator;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.BloomFilter;
import com.zw3rk.bean.sentry.event.ClaimCodec;
import com.zw3rk.bean.sentry.event.ClaimRequest;
import com.zw3rk.bean.sentry.event.ClaimResponse;
import com.zw3rk.bean.sentry.event.ClaimResponse.Decision;
import com.zw3rk.bean.sentry.event.RawObject;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
final class CoordinatorServerTest {

  private static byte[] id(int b) {
    byte[] x = new byte[32];
    Arrays.fill(x, (byte) b);
    return x;
  }

  private static String idHex(int b) {
    return "%02x".formatted(b).repeat(32);
  }

  private static ClaimResponse claim(HttpClient http, int port, String token, byte[] id)
      throws IOException, InterruptedException {
    byte[] body =
        ClaimCodec.encodeRequest(
            new ClaimRequest(
                "preview", List.of(new ClaimRequest.ClaimItem(RawObject.Kind.TX, id))));
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/bodies/claim"))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
    if (!token.isEmpty()) {
      b.header("Authorization", "Bearer " + token);
    }
    HttpResponse<byte[]> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(200, resp.statusCode());
    return ClaimCodec.decodeResponse(resp.body());
  }

  @Test
  void publicBodyGetReturnsStoredBytesWithoutBearer(@TempDir Path dir) throws Exception {
    BodyStore store = new LocalFsBodyStore(dir);
    KnownBloomCache blooms = new KnownBloomCache(store, 1 << 16, 7);
    CoordinatorConfig config =
        new CoordinatorConfig("127.0.0.1", 0, dir, "s3cr3t", "", 1 << 16, 7, 60_000, 90, 16L << 20);
    byte[] body = new byte[] {1, 2, 3, 4};
    store.put("raw/preview/tx/" + idHex(0x11), body);
    try (CoordinatorServer server = new CoordinatorServer(config, store, blooms)) {
      server.start();

      HttpResponse<byte[]> resp =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(
                          URI.create(
                              "http://127.0.0.1:"
                                  + server.port()
                                  + "/v1/bodies/preview/tx/"
                                  + idHex(0x11)))
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofByteArray());

      assertEquals(200, resp.statusCode());
      assertArrayEquals(body, resp.body());
      assertEquals(
          "application/octet-stream", resp.headers().firstValue("Content-Type").orElse(""));
      assertEquals(
          "public, max-age=31536000, immutable",
          resp.headers().firstValue("Cache-Control").orElse(""));
    }
  }

  @Test
  void publicBodyGetReturnsNotFoundForMissingBody(@TempDir Path dir) throws Exception {
    BodyStore store = new LocalFsBodyStore(dir);
    KnownBloomCache blooms = new KnownBloomCache(store, 1 << 16, 7);
    CoordinatorConfig config =
        new CoordinatorConfig("127.0.0.1", 0, dir, "s3cr3t", "", 1 << 16, 7, 60_000, 90, 16L << 20);
    try (CoordinatorServer server = new CoordinatorServer(config, store, blooms)) {
      server.start();

      HttpResponse<Void> resp =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(
                          URI.create(
                              "http://127.0.0.1:"
                                  + server.port()
                                  + "/v1/bodies/preview/tx/"
                                  + idHex(0x22)))
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.discarding());

      assertEquals(404, resp.statusCode());
    }
  }

  @Test
  void publicBodyGetRejectsMalformedPathSegments(@TempDir Path dir) throws Exception {
    BodyStore store = new LocalFsBodyStore(dir);
    KnownBloomCache blooms = new KnownBloomCache(store, 1 << 16, 7);
    CoordinatorConfig config =
        new CoordinatorConfig("127.0.0.1", 0, dir, "s3cr3t", "", 1 << 16, 7, 60_000, 90, 16L << 20);
    List<String> paths =
        List.of(
            "/v1/bodies/pre-view/tx/" + idHex(0x33),
            "/v1/bodies/Preview/tx/" + idHex(0x33),
            "/v1/bodies/preview/swap/" + idHex(0x33),
            "/v1/bodies/preview/tx/" + "zz".repeat(32),
            "/v1/bodies/preview/tx/" + "33".repeat(31),
            "/v1/bodies/preview/tx/" + idHex(0x33) + "/extra",
            "/v1/bodies/preview//" + idHex(0x33),
            "/v1/bodies//tx/" + idHex(0x33));
    try (CoordinatorServer server = new CoordinatorServer(config, store, blooms)) {
      server.start();
      HttpClient http = HttpClient.newHttpClient();

      for (String path : paths) {
        HttpResponse<Void> resp =
            http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(400, resp.statusCode(), path);
      }
    }
  }

  @Test
  void capturedOnceSkippedOnRepeat_andBloomReflectsIt(@TempDir Path dir) throws Exception {
    BodyStore store = new LocalFsBodyStore(dir);
    KnownBloomCache blooms = new KnownBloomCache(store, 1 << 16, 7);
    CoordinatorConfig config =
        new CoordinatorConfig("127.0.0.1", 0, dir, "s3cr3t", "", 1 << 16, 7, 60_000, 90, 16L << 20);
    try (CoordinatorServer server = new CoordinatorServer(config, store, blooms)) {
      server.start();
      int port = server.port();
      HttpClient http = HttpClient.newHttpClient();

      // First claim → UPLOAD with a presigned PUT URL.
      ClaimResponse first = claim(http, port, "s3cr3t", id(0xAA));
      assertEquals(Decision.UPLOAD, first.results().get(0).decision());
      String putUrl = first.results().get(0).putUrl();

      // PUT the body to the capability URL (no bearer needed — the URL is the capability).
      HttpResponse<Void> put =
          http.send(
              HttpRequest.newBuilder(URI.create(putUrl))
                  .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[] {1, 2, 3}))
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      assertEquals(200, put.statusCode());
      assertTrue(store.has("raw/preview/tx/" + "aa".repeat(32)), "body stored once");

      // Second claim of the same id → SKIP (already in the store).
      assertEquals(
          Decision.SKIP, claim(http, port, "s3cr3t", id(0xAA)).results().get(0).decision());

      // After a rebuild the bloom carries it (the sentry would then skip without a claim).
      blooms.rebuild();
      HttpResponse<byte[]> bloomResp =
          http.send(
              HttpRequest.newBuilder(
                      URI.create(
                          "http://127.0.0.1:" + port + "/v1/known.bloom?network=preview&have=0"))
                  .header("Authorization", "Bearer s3cr3t")
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(200, bloomResp.statusCode());
      assertTrue(BloomFilter.fromBytes(bloomResp.body()).mightContain(id(0xAA)));
    }
  }

  @Test
  void tamperedPutCapabilityIsRejected(@TempDir Path dir) throws Exception {
    BodyStore store = new LocalFsBodyStore(dir);
    KnownBloomCache blooms = new KnownBloomCache(store, 1 << 16, 7);
    CoordinatorConfig config =
        new CoordinatorConfig("127.0.0.1", 0, dir, "s3cr3t", "", 1 << 16, 7, 60_000, 90, 16L << 20);
    try (CoordinatorServer server = new CoordinatorServer(config, store, blooms)) {
      server.start();
      int port = server.port();
      String tampered =
          "http://127.0.0.1:"
              + port
              + "/v1/bodies/put?key=raw/preview/tx/"
              + "bb".repeat(32)
              + "&exp=9999999999&sig=deadbeef";
      HttpResponse<Void> put =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(URI.create(tampered))
                      .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[] {9}))
                      .build(),
                  HttpResponse.BodyHandlers.discarding());
      assertEquals(403, put.statusCode(), "a forged capability is rejected");
    }
  }

  @Test
  void oversizedBodyIsRejected(@TempDir Path dir) throws Exception {
    BodyStore store = new LocalFsBodyStore(dir);
    KnownBloomCache blooms = new KnownBloomCache(store, 1 << 16, 7);
    CoordinatorConfig config =
        new CoordinatorConfig("127.0.0.1", 0, dir, "s3cr3t", "", 1 << 16, 7, 60_000, 90, 64);
    try (CoordinatorServer server = new CoordinatorServer(config, store, blooms)) {
      server.start();
      int port = server.port();
      HttpClient http = HttpClient.newHttpClient();
      String putUrl = claim(http, port, "s3cr3t", id(0xCC)).results().get(0).putUrl();
      HttpResponse<Void> put =
          http.send(
              HttpRequest.newBuilder(URI.create(putUrl))
                  .PUT(
                      HttpRequest.BodyPublishers.ofByteArray(new byte[128])) // over the 64-byte cap
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      assertEquals(413, put.statusCode(), "a body over maxBodyBytes is rejected (R2)");
      assertFalse(store.has("raw/preview/tx/" + "cc".repeat(32)), "nothing stored");
    }
  }

  @Test
  void refusesToStartUnauthenticatedOnNonLoopback(@TempDir Path dir) {
    BodyStore store = new LocalFsBodyStore(dir);
    KnownBloomCache blooms = new KnownBloomCache(store, 1 << 16, 7);
    // S2: a non-loopback bind with no token must refuse to start.
    CoordinatorConfig open =
        new CoordinatorConfig("0.0.0.0", 0, dir, "", "", 1 << 16, 7, 60_000, 90, 16L << 20);
    try (CoordinatorServer server = new CoordinatorServer(open, store, blooms)) {
      assertThrows(IllegalStateException.class, server::start);
    }
    // …but loopback with no token is fine (local / behind a TLS proxy).
    CoordinatorConfig loopback =
        new CoordinatorConfig("127.0.0.1", 0, dir, "", "", 1 << 16, 7, 60_000, 90, 16L << 20);
    try (CoordinatorServer server = new CoordinatorServer(loopback, store, blooms)) {
      server.start();
    }
  }

  @Test
  void putUpdatesTheBloomIncrementallyWithoutRebuild(@TempDir Path dir) throws Exception {
    BodyStore store = new LocalFsBodyStore(dir);
    KnownBloomCache blooms = new KnownBloomCache(store, 1 << 16, 7);
    CoordinatorConfig config =
        new CoordinatorConfig("127.0.0.1", 0, dir, "s3cr3t", "", 1 << 16, 7, 60_000, 90, 16L << 20);
    try (CoordinatorServer server = new CoordinatorServer(config, store, blooms)) {
      server.start();
      int port = server.port();
      HttpClient http = HttpClient.newHttpClient();
      String putUrl = claim(http, port, "s3cr3t", id(0xDD)).results().get(0).putUrl();
      HttpResponse<Void> put =
          http.send(
              HttpRequest.newBuilder(URI.create(putUrl))
                  .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[] {7}))
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      assertEquals(200, put.statusCode());
      // C2: the live bloom already carries the id — with NO blooms.rebuild() call.
      assertTrue(
          blooms.get("preview").orElseThrow().mightContain(id(0xDD)),
          "a PUT updates the bloom incrementally (no full re-walk)");
    }
  }
}
