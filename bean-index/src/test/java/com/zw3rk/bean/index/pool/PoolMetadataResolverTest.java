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
package com.zw3rk.bean.index.pool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** SMASH pool-metadata: parse + fetch with fail-closed hash verification (rules 4/8). */
final class PoolMetadataResolverTest {

  private static final String JSON =
      "{\"name\":\"BEAN"
          + " Pool\",\"ticker\":\"BEAN\",\"homepage\":\"https://bean.example\",\"description\":\"A"
          + " test pool\"}";

  @Test
  void parsesSmashJson() {
    PoolMetadata m = PoolMetadataResolver.parse(JSON);
    assertEquals("BEAN Pool", m.name());
    assertEquals("BEAN", m.ticker());
    assertEquals("https://bean.example", m.homepage());
    assertEquals("A test pool", m.description());
  }

  @Test
  void fetchVerifiesHashFailClosed() throws Exception {
    byte[] body = JSON.getBytes(StandardCharsets.UTF_8);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/meta.json",
        ex -> {
          ex.sendResponseHeaders(200, body.length);
          try (var os = ex.getResponseBody()) {
            os.write(body);
          }
        });
    server.start();
    try {
      String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/meta.json";
      PoolMetadataResolver resolver = new PoolMetadataResolver();

      // Correct on-chain hash → fetched, verified, parsed.
      PoolMetadata ok =
          resolver
              .resolve(new Cert.PoolRegister.MetadataRef(url, Blake2b.hash256(body)))
              .orElseThrow();
      assertEquals("BEAN", ok.ticker());

      // Wrong hash → rejected (fail-closed), not trusted.
      assertTrue(
          resolver.resolve(new Cert.PoolRegister.MetadataRef(url, new byte[32])).isEmpty(),
          "metadata whose hash does not match the registration is rejected");

      // Absent metadata (404) → empty.
      assertTrue(
          resolver
              .resolve(
                  new Cert.PoolRegister.MetadataRef(
                      "http://127.0.0.1:" + server.getAddress().getPort() + "/missing.json",
                      new byte[32]))
              .isEmpty());
    } finally {
      server.stop(0);
    }
  }
}
