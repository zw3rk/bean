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
package com.zw3rk.bean.sentry.protocol.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.sentry.event.BloomFilter;
import com.zw3rk.bean.sentry.protocol.HttpCoordinatorClient;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Optional;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * SENTRY-10 (2026-07-13 deep review §E): the (first-party, bearer-authenticated) coordinator is
 * still not trusted to size our memory or pick our PUT target. {@code fetchBloom}/{@code claim}
 * buffered the whole response with no cap ({@code BloomFilter.fromBytes} allocates from a
 * wire-supplied {@code m}), and {@code putBody} PUT to whatever URL the coordinator returned. The
 * fix caps the response read (bounded transient) and constrains the presigned PUT origin to https.
 */
final class Regression_sentry10_coordinator_response_bounds {

  @Test
  @Timeout(30)
  void fetchBloomRejectsAResponseLargerThanTheCap() throws IOException {
    // A genuine, valid bloom whose serialized size exceeds the response cap. Before the fix the whole
    // body is buffered and parsed → returned present; after, the capped read truncates it → rejected.
    int m = HttpCoordinatorClient.MAX_BLOOM_RESPONSE_BYTES * 8 + 64;
    byte[] oversized = BloomFilter.builder(m, 7, 5L).add(new byte[32]).build(5L).toBytes();
    assertTrue(
        oversized.length > HttpCoordinatorClient.MAX_BLOOM_RESPONSE_BYTES, "test bloom exceeds cap");

    HttpServer stub = stub(200, oversized);
    try {
      HttpCoordinatorClient client =
          new HttpCoordinatorClient("http://127.0.0.1:" + stub.getAddress().getPort(), "");
      assertTrue(
          client.fetchBloom("preview", 0).isEmpty(),
          "an over-cap bloom must be rejected, not buffered whole into memory");
    } finally {
      stub.stop(0);
    }
  }

  @Test
  @Timeout(30)
  void fetchBloomAcceptsAWithinCapBloom() throws IOException {
    byte[] wire = BloomFilter.builder(1 << 16, 7, 9L).add(new byte[32]).build(9L).toBytes();
    HttpServer stub = stub(200, wire);
    try {
      HttpCoordinatorClient client =
          new HttpCoordinatorClient("http://127.0.0.1:" + stub.getAddress().getPort(), "");
      Optional<BloomFilter> got = client.fetchBloom("preview", 0);
      assertTrue(got.isPresent(), "a normally-sized bloom still parses");
      assertEquals(9L, got.get().generation());
    } finally {
      stub.stop(0);
    }
  }

  @Test
  @Timeout(30)
  void putBodyRefusesANonHttpsExternalPresignedUrl() {
    HttpCoordinatorClient client = new HttpCoordinatorClient("http://127.0.0.1:1", "");
    // A valid http URL to a non-loopback host (so it passes HttpRequest.newBuilder and would
    // otherwise be dialed): the origin constraint must reject it up front (SSRF / exfiltration
    // pivot), distinct from a connection failure. The internal metadata endpoint is also refused.
    assertThrows(
        IllegalArgumentException.class,
        () -> client.putBody("http://evil.example.com/raw/preview/tx/deadbeef", new byte[] {1, 2}),
        "an external http PUT target must be refused");
    assertThrows(
        IllegalArgumentException.class,
        () -> client.putBody("http://169.254.169.254/latest/meta-data", new byte[] {1, 2}),
        "an internal (metadata) http PUT target must be refused");
  }

  private static HttpServer stub(int status, byte[] body) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/known.bloom",
        ex -> {
          ex.sendResponseHeaders(status, body.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
          }
        });
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    return server;
  }
}
