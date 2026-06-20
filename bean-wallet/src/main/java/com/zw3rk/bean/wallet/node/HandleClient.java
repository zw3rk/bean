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
package com.zw3rk.bean.wallet.node;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Resolves ADA Handles ({@code $alice}) to addresses via a {@code bean-index} over its HTTP API
 * (ADR-0011 — bean-wide handle support; the index is the resolver). Lets the wallet's send flow
 * accept a {@code $handle} recipient instead of a bech32 address: {@link #addressOf} returns a
 * bech32 string the caller decodes as before. Coupling is over the wire only — {@code bean-wallet}
 * cannot compile-depend on {@code bean-index} (an upward module edge).
 */
public final class HandleClient {

  private final HttpClient http;
  private final String baseUrl;

  public HandleClient(String baseUrl) {
    this(baseUrl, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
  }

  HandleClient(String baseUrl, HttpClient http) {
    String b = Objects.requireNonNull(baseUrl, "baseUrl");
    this.baseUrl = b.endsWith("/") ? b.substring(0, b.length() - 1) : b;
    this.http = http;
  }

  /**
   * Resolve {@code handle} (the {@code $} prefix is optional) to the bech32 address currently
   * holding it, or empty if it is unregistered (the index returns 404).
   */
  public Optional<String> resolve(String handle) throws IOException, InterruptedException {
    String name = URLEncoder.encode(handle.trim(), StandardCharsets.UTF_8);
    HttpRequest req =
        HttpRequest.newBuilder(URI.create(baseUrl + "/handle/" + name))
            .header("Accept", "application/json")
            .GET()
            .build();
    HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
    if (resp.statusCode() == 404) {
      return Optional.empty();
    }
    if (resp.statusCode() != 200) {
      throw new IOException("bean-index returned HTTP " + resp.statusCode() + " for " + handle);
    }
    if (IndexJson.parse(resp.body()) instanceof Map<?, ?> m
        && m.get("address") instanceof String addr) {
      return Optional.of(addr);
    }
    return Optional.empty();
  }

  /**
   * The bech32 address for a send recipient: a {@code $handle} resolved via the index, or the input
   * unchanged when it is already an address. Throws if a {@code $handle} is unregistered.
   */
  public String addressOf(String recipient) throws IOException, InterruptedException {
    String r = recipient.trim();
    if (!r.startsWith("$")) {
      return r;
    }
    return resolve(r)
        .orElseThrow(() -> new IllegalArgumentException("handle not registered: " + r));
  }
}
