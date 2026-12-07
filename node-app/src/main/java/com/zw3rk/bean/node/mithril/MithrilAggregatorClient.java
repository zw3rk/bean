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

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.node.mithril.MithrilFetchPolicy.HostResolver;
import com.zw3rk.bean.node.mithril.MithrilFetchPolicy.ValidatedFetch;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A minimal REST client for a Mithril aggregator (ADR-0014) — no new dependency. Fetches the
 * cardano-database artifact (with its archive locations), walks the certificate chain to genesis,
 * and opens archive streams for download. Responses are parsed with the existing {@link
 * DiagnosticsJson}.
 *
 * <p>Everything fetched here is <b>untrusted</b>: bean re-verifies the certificate chain + the
 * IOG-signed ancillary manifest + the cardano-database Merkle root fail-closed, so a hostile or
 * buggy aggregator degrades to a failed boot, never to trusting bad state.
 *
 * <p>Each hop is validated against {@link MithrilFetchPolicy} (HTTPS-only + no loopback/private/
 * link-local resolved address — SSRF) and then dialled pinned to a validated address, so a low-TTL
 * DNS flip between the check and the connect cannot steer the socket (CON-19). Every body
 * additionally carries byte caps (CON-21): metadata/cert bodies are buffered bounded, the chain
 * walk is bounded per certificate and in total, and archive streams abort after a stall budget
 * without progress.
 */
public final class MithrilAggregatorClient {

  // Deadlines + response caps (BOOT-01). All overridable with -Dcardano.bean.mithril.http.* so an
  // operator can loosen a bound without a code change; the defaults suit the live Mithril network.
  private static final Duration CONNECT_TIMEOUT =
      Duration.ofSeconds(longProp("cardano.bean.mithril.http.connectTimeoutSeconds", 30));
  private static final Duration META_STALL =
      Duration.ofSeconds(longProp("cardano.bean.mithril.http.metaTimeoutSeconds", 120));
  private static final Duration ARCHIVE_STALL =
      Duration.ofSeconds(longProp("cardano.bean.mithril.http.archiveStallSeconds", 120));
  // Metadata/cert JSON bodies are small; cap the buffered read so a hostile aggregator cannot OOM
  // us with an unbounded response.
  private static final long META_MAX_BYTES =
      longProp("cardano.bean.mithril.http.metaMaxBytes", 64L * 1024 * 1024);
  // Certificates are ~100 KiB on mainnet; 8 MiB (CON-21) leaves ~65x headroom while bounding the
  // per-link download of the chain walk.
  static final long CERT_MAX_BYTES =
      longProp("cardano.bean.mithril.http.certMaxBytes", 8L * 1024 * 1024);
  // The boot path re-verifies the persisted chain from a file capped at the same 64 MiB
  // (MithrilSnapshotVerification.maxMetadataBytes): a longer download could never boot, so refuse
  // it during the walk instead of after ~1 TiB (20,000 links x 64 MiB).
  static final long CHAIN_MAX_BYTES =
      longProp("cardano.bean.mithril.http.chainMaxBytes", 64L * 1024 * 1024);
  private static final int MAX_REDIRECTS =
      (int) longProp("cardano.bean.mithril.http.maxRedirects", 5);

  private final String aggregator;
  private final PinnedTransport transport;
  private final HostResolver resolver;

  public MithrilAggregatorClient(String aggregatorBaseUrl) {
    this(aggregatorBaseUrl, new PinnedHttpsTransport(), MithrilFetchPolicy.systemResolver());
  }

  /** Tests: a fake transport and resolver to drive redirect/rebinding/cap cases hermetically. */
  MithrilAggregatorClient(
      String aggregatorBaseUrl, PinnedTransport transport, HostResolver resolver) {
    this.aggregator = aggregatorBaseUrl.replaceAll("/+$", "");
    this.transport = transport;
    this.resolver = resolver;
  }

  private static long longProp(String key, long fallback) {
    String v = System.getProperty(key);
    if (v == null || v.isBlank()) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(v.trim());
      return parsed > 0 ? parsed : fallback;
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  /**
   * The {@code hash} of the first (newest) row of a cardano-database listing. AD61: a hostile
   * answer (a non-list, an empty list, a non-object row) is an IOException, never a
   * ClassCastException.
   */
  static String newestArtifactHash(Object list) throws IOException {
    if (!(list instanceof List<?> arr) || arr.isEmpty()) {
      throw new IOException("aggregator returned no cardano-database artifacts");
    }
    if (!(arr.get(0) instanceof Map<?, ?> first)) {
      throw new IOException("cardano-database artifact listing row is not an object");
    }
    if (!(first.get("hash") instanceof String h)) {
      throw new IOException("cardano-database artifact has no hash");
    }
    return h;
  }

  /** The newest cardano-database artifact, fully resolved (beacon, certificate_hash, locations). */
  @SuppressWarnings("unchecked")
  public Map<String, Object> latestCardanoDatabaseArtifact() throws IOException {
    String h = newestArtifactHash(getJson(aggregator + "/artifact/cardano-database"));
    return (Map<String, Object>) getJson(aggregator + "/artifact/cardano-database/" + h);
  }

  /**
   * One cardano-database artifact by its hash (an older beacon the CDN still serves, for a boot
   * that must start before a given point, e.g. an epoch boundary). The hash must be 64 hex
   * characters.
   */
  @SuppressWarnings("unchecked")
  public Map<String, Object> cardanoDatabaseArtifact(String hash) throws IOException {
    if (!isArtifactHash(hash)) {
      throw new IOException("not a cardano-database artifact hash (64 hex characters): " + hash);
    }
    return (Map<String, Object>) getJson(aggregator + "/artifact/cardano-database/" + hash);
  }

  /** Whether {@code hash} is 64 lower- or upper-case hex characters (safe in a URL path). */
  static boolean isArtifactHash(String hash) {
    return hash != null
        && hash.length() == 64
        && hash.chars().allMatch(c -> Character.digit(c, 16) >= 0);
  }

  /**
   * Walk the certificate chain from {@code tipHash} via {@code previous_hash} to the genesis cert,
   * returning each certificate's <b>raw JSON bytes</b> tip→genesis — so the caller can persist them
   * verbatim (a {@code certificate-chain.json} array) for the boot path to re-parse + verify. Each
   * is parsed only to navigate ({@code previous_hash}) and detect the genesis terminator.
   */
  public List<byte[]> certificateChainRaw(String tipHash) throws IOException {
    List<byte[]> chain = new ArrayList<>();
    long chainBytes = 0;
    String hash = tipHash;
    while (hash != null && !hash.isEmpty()) {
      if (chain.size() >= 20_000) {
        throw new IOException("certificate chain exceeds 20000 — refusing to walk further");
      }
      byte[] raw = certificateRaw(hash);
      chainBytes += raw.length;
      if (chainBytes > CHAIN_MAX_BYTES) {
        throw new IOException(
            "certificate chain exceeds the "
                + CHAIN_MAX_BYTES
                + "-byte download budget — refusing to walk further");
      }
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
    return getBytes(aggregator + "/certificate/" + hash, CERT_MAX_BYTES);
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
    return DiagnosticsJson.parse(
        new String(getBytes(url), java.nio.charset.StandardCharsets.UTF_8));
  }

  /** Fetch a small metadata body, bounded to {@link #META_MAX_BYTES} (no unbounded buffer). */
  byte[] getBytes(String url) throws IOException {
    return getBytes(url, META_MAX_BYTES);
  }

  /** Fetch a small body, bounded to {@code max} bytes (CON-21 per-kind caps). */
  byte[] getBytes(String url, long max) throws IOException {
    try (InputStream body = getStream(url, META_STALL)) {
      return readBounded(body, max, url);
    }
  }

  /** Open the (large, streamed) archive body — the extractor bounds it byte/entry/ratio-wise. */
  InputStream getStream(String url) throws IOException {
    return getStream(url, ARCHIVE_STALL);
  }

  /**
   * GET {@code url}, following redirects manually and validating each hop against {@link
   * MithrilFetchPolicy} (HTTPS-only + no loopback/private/link-local resolved address — SSRF), then
   * dialling a validated address literally (CON-19: no re-resolution at connect). {@code stall}
   * bounds each hop's connect plus the body's no-progress budget (CON-21); the caller owns closing
   * the stream.
   */
  private InputStream getStream(String url, Duration stall) throws IOException {
    URI uri = URI.create(url);
    int hops = 0;
    while (true) {
      // Per-hop, single resolution: validate and dial the SAME addresses — never resolve again
      // at connect, or a DNS flip between the two lookups re-opens the rebinding window.
      ValidatedFetch target = MithrilFetchPolicy.validate(uri, resolver);
      PinnedTransport.Response response = openPinned(target, stall);
      int sc = response.statusCode();
      if (sc == 200) {
        return new StallTimeoutInputStream(response.body(), stall.toMillis());
      }
      // Manual redirect handling (3xx with a Location): validate the next hop before dialing it.
      if (sc == 301 || sc == 302 || sc == 303 || sc == 307 || sc == 308) {
        response.body().close();
        String location = firstHeader(response.headers(), "location");
        if (location == null || location.isBlank()) {
          throw new IOException("redirect (HTTP " + sc + ") without a Location from " + uri);
        }
        if (++hops > MAX_REDIRECTS) {
          throw new IOException("too many redirects (>" + MAX_REDIRECTS + ") fetching " + url);
        }
        uri = uri.resolve(location);
        continue;
      }
      response.body().close();
      throw new IOException("GET " + uri + " -> HTTP " + sc);
    }
  }

  /** Open one validated hop, trying its addresses in order (each was policy-checked). */
  private PinnedTransport.Response openPinned(ValidatedFetch target, Duration stall)
      throws IOException {
    IOException last = null;
    for (InetAddress dial : target.addresses()) {
      try {
        // The socket read timeout backs the stall wrapper below it: the wrapper checks before
        // each read, so a read blocked forever needs the socket itself to time out first.
        return transport.open(target, dial, CONNECT_TIMEOUT, stall);
      } catch (IOException e) {
        last = e;
      }
    }
    throw new IOException(
        "all "
            + target.addresses().size()
            + " address(es) "
            + target.addresses()
            + " refused "
            + target.uri(),
        last);
  }

  private static String firstHeader(Map<String, List<String>> headers, String name) {
    if (headers == null) {
      return null;
    }
    for (Map.Entry<String, List<String>> e : headers.entrySet()) {
      if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
        List<String> values = e.getValue();
        return values == null || values.isEmpty() ? null : values.get(0);
      }
    }
    return null;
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
