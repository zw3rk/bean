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

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A minimal REST client for a Mithril aggregator (ADR-0014), over the JDK {@code
 * java.net.http.HttpClient} — no new dependency. Fetches the cardano-database artifact (with its
 * archive locations), walks the certificate chain to genesis, and opens archive streams for
 * download. Responses are parsed with the existing {@link MithrilJson}.
 *
 * <p>Everything fetched here is <b>untrusted</b>: bean re-verifies the certificate chain + the
 * IOG-signed ancillary manifest + the cardano-database Merkle root fail-closed, so a hostile or
 * buggy aggregator degrades to a failed boot, never to trusting bad state.
 */
public final class MithrilAggregatorClient {

  private final String aggregator;
  private final HttpClient http;

  public MithrilAggregatorClient(String aggregatorBaseUrl) {
    this.aggregator = aggregatorBaseUrl.replaceAll("/+$", "");
    this.http =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(30))
            .build();
  }

  /** The newest cardano-database artifact, fully resolved (beacon, certificate_hash, locations). */
  @SuppressWarnings("unchecked")
  public Map<String, Object> latestCardanoDatabaseArtifact() throws IOException {
    Object list = getJson(aggregator + "/artifact/cardano-database");
    if (!(list instanceof List<?> arr) || arr.isEmpty()) {
      throw new IOException("aggregator returned no cardano-database artifacts");
    }
    Object hash = ((Map<?, ?>) arr.get(0)).get("hash");
    if (!(hash instanceof String h)) {
      throw new IOException("cardano-database artifact has no hash");
    }
    return (Map<String, Object>) getJson(aggregator + "/artifact/cardano-database/" + h);
  }

  /**
   * Walk the certificate chain from {@code tipHash} via {@code previous_hash} to the genesis cert,
   * returning each certificate's <b>raw JSON bytes</b> tip→genesis — so the caller can persist them
   * verbatim (a {@code certificate-chain.json} array) for the boot path to re-parse + verify. Each
   * is parsed only to navigate ({@code previous_hash}) and detect the genesis terminator.
   */
  public List<byte[]> certificateChainRaw(String tipHash) throws IOException {
    List<byte[]> chain = new ArrayList<>();
    String hash = tipHash;
    while (hash != null && !hash.isEmpty()) {
      if (chain.size() >= 20_000) {
        throw new IOException("certificate chain exceeds 20000 — refusing to walk further");
      }
      byte[] raw = certificateRaw(hash);
      chain.add(raw);
      MithrilCertificate cert = MithrilCertificate.parse(raw);
      if (cert.isGenesis()) {
        return chain;
      }
      hash = cert.previousHash();
    }
    throw new IOException("certificate chain did not terminate at a genesis certificate");
  }

  /** Fetch a single certificate's raw JSON bytes by hash. */
  public byte[] certificateRaw(String hash) throws IOException {
    return getBytes(aggregator + "/certificate/" + hash);
  }

  /** Fetch + parse a single certificate by hash. */
  public MithrilCertificate certificate(String hash) throws IOException {
    return MithrilCertificate.parse(certificateRaw(hash));
  }

  /**
   * Open a stream to the archive at the preferred location ({@code cloud_storage} first, then the
   * aggregator mirror). The caller owns closing the stream.
   */
  public InputStream openArchive(List<?> locations) throws IOException {
    String uri = preferredUri(locations);
    if (uri == null) {
      throw new IOException("no usable archive location");
    }
    return getStream(uri);
  }

  /**
   * Pick a location URI: prefer {@code cloud_storage} (the beacon-specific CDN object), else the
   * first entry that carries a URI. Static + pure for unit testing.
   */
  static String preferredUri(List<?> locations) {
    if (locations == null) {
      return null;
    }
    String fallback = null;
    for (Object o : locations) {
      if (!(o instanceof Map<?, ?> loc)) {
        continue;
      }
      Object uri = loc.get("uri");
      if (!(uri instanceof String u) || u.isBlank()) {
        continue;
      }
      if ("cloud_storage".equals(loc.get("type"))) {
        return u;
      }
      if (fallback == null) {
        fallback = u;
      }
    }
    return fallback;
  }

  // --- HTTP -------------------------------------------------------------------------------------

  Object getJson(String url) throws IOException {
    return MithrilJson.parse(new String(getBytes(url), java.nio.charset.StandardCharsets.UTF_8));
  }

  byte[] getBytes(String url) throws IOException {
    try {
      HttpResponse<byte[]> r =
          http.send(
              HttpRequest.newBuilder(URI.create(url)).GET().timeout(Duration.ofMinutes(2)).build(),
              HttpResponse.BodyHandlers.ofByteArray());
      if (r.statusCode() != 200) {
        throw new IOException("GET " + url + " -> HTTP " + r.statusCode());
      }
      return r.body();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted fetching " + url, e);
    }
  }

  InputStream getStream(String url) throws IOException {
    try {
      HttpResponse<InputStream> r =
          http.send(
              HttpRequest.newBuilder(URI.create(url)).GET().build(),
              HttpResponse.BodyHandlers.ofInputStream());
      if (r.statusCode() != 200) {
        r.body().close();
        throw new IOException("GET " + url + " -> HTTP " + r.statusCode());
      }
      return r.body();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted streaming " + url, e);
    }
  }
}
