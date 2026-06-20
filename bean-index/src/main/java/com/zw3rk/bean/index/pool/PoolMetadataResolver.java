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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.http.JsonParser;
import com.zw3rk.bean.ledger.conway.Cert;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Resolves a stake pool's off-chain metadata — the SMASH role (ADR-0011) — from the metadata anchor
 * a pool-registration cert carries ({@link Cert.PoolRegister.MetadataRef}: a URL + a Blake2b-256
 * hash). It fetches the URL, <b>verifies {@code Blake2b-256(body) == hash} fail-closed</b> (SMASH
 * must reject metadata that does not match the on-chain registration), and parses the JSON {@code
 * {name, ticker, homepage, description}} into a {@link PoolMetadata}. Mirrors the CIP-26 registry
 * fetcher; verification is the same on-chain-hash-vs-fetched-bytes check the chain pins.
 */
public final class PoolMetadataResolver {

  private final HttpClient http;

  public PoolMetadataResolver() {
    this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
  }

  public PoolMetadataResolver(HttpClient http) {
    this.http = Objects.requireNonNull(http, "http");
  }

  /**
   * Fetch + verify + parse the metadata at {@code ref}. Empty when the URL 404s, or when the
   * fetched bytes' hash does not match {@code ref.hash()} (rejected, not trusted). Other non-200s
   * throw.
   */
  public Optional<PoolMetadata> resolve(Cert.PoolRegister.MetadataRef ref)
      throws IOException, InterruptedException {
    HttpResponse<byte[]> resp =
        http.send(
            HttpRequest.newBuilder(URI.create(ref.url())).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());
    if (resp.statusCode() == 404) {
      return Optional.empty();
    }
    if (resp.statusCode() != 200) {
      throw new IOException(
          "pool metadata fetch failed: HTTP " + resp.statusCode() + " for " + ref.url());
    }
    byte[] body = resp.body();
    if (!Arrays.equals(Blake2b.hash256(body), ref.hash())) {
      return Optional
          .empty(); // fetched bytes do not match the on-chain hash — reject (fail-closed)
    }
    return Optional.of(parse(new String(body, StandardCharsets.UTF_8)));
  }

  /** Parse the SMASH metadata JSON object {@code {name, ticker, homepage, description}}. */
  static PoolMetadata parse(String json) {
    if (!(JsonParser.parse(json) instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("pool metadata must be a JSON object");
    }
    return new PoolMetadata(
        str(m, "name"), str(m, "ticker"), str(m, "homepage"), str(m, "description"));
  }

  private static String str(Map<?, ?> m, String key) {
    return m.get(key) instanceof String s ? s : null;
  }
}
