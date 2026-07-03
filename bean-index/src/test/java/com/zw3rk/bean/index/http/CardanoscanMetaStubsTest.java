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

import com.zw3rk.bean.index.EpochSlots;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.LedgerProjection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End-to-end coverage of the opt-in per-response stub annotation over the live cardanoscan server
 * (task&nbsp;#74). {@code ?meta=stubs} injects a namespaced {@code _meta.stubbed} object of the
 * fields THIS response emitted as null (with their reasons); its absence leaves the response
 * byte-identical to the cardanoscan default shape (no {@code _meta}). Exercised on the epoch route,
 * which is always wired and — with no accounting projection — null-stubs its aggregates + times.
 */
final class CardanoscanMetaStubsTest {

  private CardanoscanHttpServer server;
  private String base;
  private HttpClient client;

  @BeforeEach
  void setUp() {
    server =
        new CardanoscanHttpServer(
            new InMemoryIndex(),
            null,
            new LedgerProjection(),
            null,
            null,
            0,
            EpochSlots.epochOfNetwork("preview"),
            100);
    base = "http://127.0.0.1:" + server.start(0);
    client = HttpClient.newHttpClient();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.close();
    }
  }

  private String get(String path) throws Exception {
    return client
        .send(
            HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString())
        .body();
  }

  @Test
  void withoutMetaTheResponseIsByteIdenticalAndHasNoMeta() throws Exception {
    String body = get("/api/v1/epoch?epoch=1");
    assertFalse(body.contains("_meta"), body);
    // An unrelated ?meta value is ignored — still the default shape.
    assertEquals(body, get("/api/v1/epoch?epoch=1&meta=off"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void metaStubsListsExactlyThisResponsesNullStubbedFields() throws Exception {
    String plain = get("/api/v1/epoch?epoch=1");
    String annotated = get("/api/v1/epoch?epoch=1&meta=stubs");

    // The default body is preserved verbatim as the prefix — only _meta is appended.
    assertTrue(annotated.contains("_meta"), annotated);
    assertTrue(
        annotated.startsWith(plain.substring(0, plain.length() - 1)),
        "the annotated body must extend the default shape: " + annotated);

    Map<String, Object> root = (Map<String, Object>) JsonParser.parse(annotated);
    Map<String, Object> stubbed =
        (Map<String, Object>) ((Map<String, Object>) root.get("_meta")).get("stubbed");

    // The epoch aggregates + genesis-clock times are null-stubbed here (no accounting projection),
    // each mapped to its reason; the served fields (epoch, isCurrent) are NOT listed.
    for (String field :
        new String[] {
          "blockCount",
          "txCount",
          "fees",
          "rewards",
          "activeStake",
          "poolCount",
          "startTime",
          "endTime"
        }) {
      assertTrue(stubbed.containsKey(field), "expected " + field + " in " + stubbed);
      assertTrue(root.containsKey(field) && root.get(field) == null, field + " should be null");
    }
    assertFalse(stubbed.containsKey("epoch"), stubbed.toString());
    assertFalse(stubbed.containsKey("isCurrent"), stubbed.toString());
    // The aggregates share the one epoch.aggregates reason.
    assertTrue(
        ((String) stubbed.get("blockCount")).contains("LedgerAccountingHistory"),
        stubbed.toString());
  }
}
