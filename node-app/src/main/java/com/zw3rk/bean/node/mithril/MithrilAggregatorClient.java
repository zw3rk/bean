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

import com.zw3rk.bean.diagnostics.internal.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import java.io.ByteArrayOutputStream;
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
 * download. Responses are parsed with the existing {@link DiagnosticsJson}.
 *
 * <p>Everything fetched here is <b>untrusted</b>: bean re-verifies the certificate chain + the
 * IOG-signed ancillary manifest + the cardano-database Merkle root fail-closed, so a hostile or
 * buggy aggregator degrades to a failed boot, never to trusting bad state.
 */
public final class MithrilAggregatorClient {

  // Deadlines + response caps (BOOT-01). All overridable with -Dcardano.bean.mithril.http.* so an
  // operator can loosen a bound without a code change; the defaults suit the live Mithril network.
  private static final Duration CONNECT_TIMEOUT =
      Duration.ofSeconds(longProp("cardano.bean.mithril.http.connectTimeoutSeconds", 30));
  private static final Duration META_REQUEST_TIMEOUT =
      Duration.ofSeconds(longProp("cardano.bean.mithril.http.metaTimeoutSeconds", 120));
  private static final Duration ARCHIVE_RESPONSE_TIMEOUT =
      Duration.ofSeconds(longProp("cardano.bean.mithril.http.archiveResponseTimeoutSeconds", 300));
  // Metadata/cert JSON bodies are small; cap the buffered read so a hostile aggregator cannot OOM
  // us with an unbounded ofByteArray response.
  private static final long META_MAX_BYTES =
      longProp("cardano.bean.mithril.http.metaMaxBytes", 64L * 1024 * 1024);
  private static final int MAX_REDIRECTS =
      (int) longProp("cardano.bean.mithril.http.maxRedirects", 5);

  private final String aggregator;
  private final HttpClient http;

  public MithrilAggregatorClient(String aggregatorBaseUrl) {
    this.aggregator = aggregatorBaseUrl.replaceAll("/+$", "");
    // Follow redirects MANUALLY (NEVER here) so the outbound-fetch policy validates every hop —
    // an auto-followed redirect could land on an internal address (SSRF).
    this.http =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(CONNECT_TIMEOUT)
            .build();
  }

  private static long longProp(String key, long fallback) {
    String v = System.getProperty(key);
    if (v == null || v.isBlank()) {
      return fallback;
    }
    try {
      return Long.parseLong(v.trim());
    } catch (NumberFormatException e) {
      return fallback;
    }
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
    return DiagnosticsJson.parse(new String(getBytes(url), java.nio.charset.StandardCharsets.UTF_8));
  }

  /** Fetch a small metadata/cert body, bounded to {@link #META_MAX_BYTES} (no unbounded buffer). */
  byte[] getBytes(String url) throws IOException {
    try (InputStream body = getStream(url, META_REQUEST_TIMEOUT)) {
      return readBounded(body, META_MAX_BYTES, url);
    }
  }

  /** Open the (large, streamed) archive body — the extractor bounds it byte/entry/ratio-wise. */
  InputStream getStream(String url) throws IOException {
    return getStream(url, ARCHIVE_RESPONSE_TIMEOUT);
  }

  /**
   * GET {@code url}, following redirects manually and validating each hop against {@link
   * MithrilFetchPolicy} (HTTPS-only + no loopback/private/link-local resolved address — SSRF). The
   * {@code responseTimeout} bounds time-to-response-headers; the caller owns closing the stream.
   */
  private InputStream getStream(String url, Duration responseTimeout) throws IOException {
    URI uri = URI.create(url);
    int hops = 0;
    while (true) {
      MithrilFetchPolicy.checkUri(uri); // per-hop: the initial URL and every redirect target
      HttpResponse<InputStream> r;
      try {
        HttpRequest.Builder req = HttpRequest.newBuilder(uri).GET();
        if (responseTimeout != null) {
          req.timeout(responseTimeout);
        }
        r = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted fetching " + uri, e);
      }
      int sc = r.statusCode();
      if (sc == 200) {
        return r.body();
      }
      // Manual redirect handling (3xx with a Location): validate the next hop before dialing it.
      if (sc == 301 || sc == 302 || sc == 303 || sc == 307 || sc == 308) {
        r.body().close();
        String location = r.headers().firstValue("location").orElse(null);
        if (location == null || location.isBlank()) {
          throw new IOException("redirect (HTTP " + sc + ") without a Location from " + uri);
        }
        if (++hops > MAX_REDIRECTS) {
          throw new IOException("too many redirects (>" + MAX_REDIRECTS + ") fetching " + url);
        }
        uri = uri.resolve(location);
        continue;
      }
      r.body().close();
      throw new IOException("GET " + uri + " -> HTTP " + sc);
    }
  }

  /** Read {@code in} fully into a byte[], failing closed if it exceeds {@code max} bytes. */
  private static byte[] readBounded(InputStream in, long max, String url) throws IOException {
    var bos = new ByteArrayOutputStream();
    byte[] buf = new byte[64 * 1024];
    long total = 0;
    int n;
    while ((n = in.read(buf)) != -1) {
      total += n;
      if (total > max) {
        throw new IOException(
            "response from " + url + " exceeds the " + max + "-byte cap — refusing to buffer");
      }
      bos.write(buf, 0, n);
    }
    return bos.toByteArray();
  }
}
