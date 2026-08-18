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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-31 — the signer's aggregator client made two claims in its javadoc that its code
 * did not keep.
 *
 * <p>It said it "caps response bodies so a hostile aggregator cannot OOM the node with an unbounded
 * reply", while using {@code BodyHandlers.ofString} and only comparing the length <em>after</em> the
 * whole body was in memory — the cap could not fire before the allocation it existed to prevent. And
 * it said it "does not follow cross-host redirects", while building the client with {@code
 * Redirect.NORMAL}, which follows them.
 *
 * <p>Both are asserted here against a real local aggregator, because both were the kind of claim that
 * reads as true until someone runs it.
 */
final class Regression_ar31_signer_client_body_cap_and_redirects {

  private HttpServer server;
  private HttpServer elsewhere;
  private String base;
  private final AtomicBoolean redirectFollowed = new AtomicBoolean(false);

  /** ~25 MiB, comfortably above the client's 8 MiB cap. */
  private static final int TOTAL_CHUNKS = 400;

  private static final int CHUNK = 64 * 1024;
  private final AtomicLong bytesServed = new AtomicLong();

  @BeforeEach
  void start() throws IOException {
    // The host a redirect would send us to. Reaching it at all is the failure.
    elsewhere = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    elsewhere.createContext(
        "/",
        ex -> {
          redirectFollowed.set(true);
          byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(200, body.length);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
          }
        });
    elsewhere.start();
    int otherPort = elsewhere.getAddress().getPort();

    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    // A reply far above the 8 MiB cap. Chunked (length -1) so the client cannot short-circuit on a
    // Content-Length header — the bound has to hold while bytes are arriving.
    server.createContext(
        "/epoch-settings",
        ex -> {
          ex.sendResponseHeaders(200, 0);
          byte[] chunk = new byte[64 * 1024];
          java.util.Arrays.fill(chunk, (byte) 'x');
          try (OutputStream os = ex.getResponseBody()) {
            for (int i = 0; i < TOTAL_CHUNKS; i++) { // ~25 MiB
              os.write(chunk);
              os.flush();
              bytesServed.addAndGet(chunk.length);
            }
          } catch (IOException expected) {
            // The client cancelling mid-body is exactly what this test is looking for.
          }
        });
    server.createContext(
        "/redirecting",
        ex -> {
          ex.getResponseHeaders().add("Location", "http://127.0.0.1:" + otherPort + "/");
          ex.sendResponseHeaders(302, -1);
          ex.close();
        });
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterEach
  void stop() {
    server.stop(0);
    elsewhere.stop(0);
  }

  @Test
  void anOversizedBodyIsRefusedWhileItStreamsRatherThanAfterItIsBuffered() {
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    assertThrows(
        IOException.class,
        client::epochSettings,
        "a reply above the cap must fail the request");

    // The discriminating assertion. "It threw" proves nothing here: the PRE-FIX code also threw —
    // after buffering all ~25 MiB and only then comparing lengths, which is precisely the defect.
    // What separates the two is whether the node ever accepted the whole body, and that is visible
    // from the SERVER side: a bounded subscriber cancels the exchange, so the server's write loop
    // fails partway and cannot serve every chunk.
    long served = bytesServed.get();
    long total = (long) TOTAL_CHUNKS * CHUNK;
    assertTrue(
        served < total,
        "the client absorbed the entire "
            + total
            + "-byte reply ("
            + served
            + " served) — the cap fired only after buffering, which cannot prevent the OOM its"
            + " javadoc promises to prevent");
  }

  @Test
  void aRedirectIsNotFollowedToAnotherHost() throws Exception {
    // The base URL is operator-configured and pinned; following a redirect silently repoints the
    // signer at whatever a compromised aggregator names.
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base + "/redirecting");
    try {
      client.epochSettings();
    } catch (RuntimeException | IOException expected) {
      // A 302 that is not followed surfaces as a non-200; either way the next assertion is the test.
    }
    assertTrue(
        !redirectFollowed.get(),
        "the client followed a redirect to another host — its javadoc says it does not, and the"
            + " operator's pinned aggregator URL stops meaning anything if it does");
  }
}
