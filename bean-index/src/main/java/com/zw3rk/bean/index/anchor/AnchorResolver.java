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
package com.zw3rk.bean.index.anchor;

import com.zw3rk.bean.crypto.Blake2b;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Fetches an off-chain document pinned on-chain by an anchor — a URL plus a Blake2b-256 hash — and
 * <b>fail-closed verifies</b> {@code Blake2b-256(body) == hash} (Workstream E;
 * lode/plan/bean-sentry-enrichment-design.md §E). Generalises {@code PoolMetadataResolver} to any
 * anchor kind (pool / DRep / governance / constitution / vote) and adds the hardening that fetching
 * attacker-controlled URLs at fleet scale demands:
 *
 * <ul>
 *   <li><b>SSRF</b> — every resolved address is checked against an {@link AddressPolicy} (default:
 *       block private/loopback/link-local) before connecting — <b>on every hop</b> (see redirects);
 *   <li><b>scheme allow-list</b> — only {@code http}/{@code https} for a direct fetch ({@code
 *       file://} etc. are BLOCKED). {@code ipfs://<CID>[/path]} anchors (mostly CIP-100 governance
 *       metadata) are <b>rewritten</b> to an ordered list of HTTP gateways ({@code
 *       <gateway>/ipfs/<CID>[/path]}) and fetched through the identical redirect + SSRF path — the
 *       CID is strictly validated first so nothing injectable enters the gateway URL (see {@link
 *       #resolveIpfs}). {@code ipns://} stays BLOCKED: an IPNS name is <b>mutable</b> (it resolves
 *       to a changing CID), so the fixed on-chain Blake2b hash could never be pinned to a stable
 *       document — out of scope for the first cut;
 *   <li><b>bounded, SSRF-checked redirects</b> — the underlying {@link HttpClient} must be built
 *       {@code Redirect.NEVER}; this resolver follows 3xx <b>itself</b>, up to {@value
 *       #MAX_REDIRECTS} hops, re-running the scheme + host + {@link AddressPolicy} SSRF check
 *       against each {@code Location} <em>before</em> connecting to it. So a URL-shortener anchor
 *       ({@code tinyurl}/{@code bit.ly}/{@code git.io} → 301/302) resolves to its 200
 *       (task&nbsp;#71), while a redirect that bounces to an internal address is still {@link
 *       Verdict#BLOCKED}; a relative {@code Location} resolves against the prior URL; a loop or an
 *       over-long chain reads as {@link Verdict#UNFETCHABLE}. Delegating redirect-following to a
 *       redirect-following {@code HttpClient} would bypass the per-hop SSRF re-check — hence {@code
 *       Redirect.NEVER} is required;
 *   <li><b>size cap</b> — at most {@code maxBytes} are read; an oversize body is rejected, never
 *       truncated-and-verified.
 * </ul>
 *
 * <p>The verdict is never silently dropped: a {@link Verdict#MISMATCH} (published bytes ≠ the
 * registered hash) and a {@link Verdict#UNFETCHABLE} are themselves intelligence.
 *
 * <p><b>Residual risk:</b> a DNS-rebinding attacker could return a public address for the SSRF
 * check then a private one to the HTTP client; pinning the checked address is a follow-up. The size
 * cap + no-redirects + private-range block cover the common vectors.
 */
public final class AnchorResolver implements AnchorFetcher {

  /** The outcome of resolving one anchor. */
  public enum Verdict {
    /** Fetched and {@code Blake2b-256(body) == hash}. */
    OK,
    /** Fetched but the bytes' hash did not match the on-chain hash. */
    MISMATCH,
    /** Not fetchable (DNS failure, non-200, I/O error, oversize). */
    UNFETCHABLE,
    /** Refused before fetching (bad scheme or an SSRF-blocked address). */
    BLOCKED
  }

  /**
   * The precise sub-cause of a non-OK outcome (ADR-0036). {@link Verdict} collapses the failure
   * space into three buckets ({@code MISMATCH}/{@code UNFETCHABLE}/{@code BLOCKED}); {@code
   * FailReason} preserves what the resolver actually knew at the failure site — DNS failure vs an
   * SSRF block vs a timeout vs a 404 vs a redirect loop — so the merged UNFETCHABLE row becomes a
   * triage surface. Mapped 1:1 to the resolver's return sites; persisted on {@code
   * sentry.metadata_anchor.reason} beneath the unchanged {@code hash_verified} axis.
   */
  public enum FailReason {
    /** OK path — fetched and verified. */
    NONE,
    /**
     * A scheme we cannot resolve (file://, ftp://, ipns://, …). ipfs:// is handled, not blocked.
     */
    BAD_SCHEME,
    /** Unparseable URI or a null host. */
    BAD_URL,
    /** DNS resolution failed (unknown host / no addresses). */
    DNS_FAILURE,
    /** An address the SSRF {@link AddressPolicy} rejects (private/loopback/link-local). */
    SSRF_BLOCKED,
    /** The request timed out. */
    TIMEOUT,
    /** An I/O error or interruption during the exchange. */
    IO_ERROR,
    /** A redirect loop or an over-long (&gt;5-hop) chain. */
    TOO_MANY_REDIRECTS,
    /** A 3xx with no {@code Location} header. */
    REDIRECT_NO_LOCATION,
    /** A 3xx whose {@code Location} is not a followable URI. */
    BAD_REDIRECT_LOCATION,
    /** A non-200 4xx/5xx terminal status (carried in {@code httpStatus}). */
    HTTP_ERROR,
    /** The body exceeded {@code maxBytes}. */
    OVERSIZE,
    /** Fetched, but {@code Blake2b-256(body) != hash}. */
    HASH_MISMATCH,
    /**
     * An {@code ipfs://} anchor whose CID + path were valid but <b>every</b> configured gateway
     * failed (non-200 / timeout / I/O / DNS). Distinct from {@code BAD_SCHEME} so the 2,812
     * formerly mis-bucketed {@code ipfs://} anchors become a real, retriable triage class rather
     * than a permanent "unsupported scheme".
     */
    IPFS_UNREACHABLE
  }

  /**
   * Resolution result. {@code bytes} is the verified document on {@link Verdict#OK}, else {@code
   * null}. The array is defensively copied in; the accessor returns the internal reference — do not
   * mutate it. {@code reason} is the precise sub-cause (ADR-0036); {@code httpStatus} is the
   * terminal HTTP status (2xx on OK, the 4xx/5xx on {@code HTTP_ERROR}, else 0); {@code finalUrl}
   * is the last URL reached after any redirects ({@code ""} when unknown).
   */
  public record Result(
      Verdict verdict, byte[] bytes, FailReason reason, int httpStatus, String finalUrl) {
    public Result {
      bytes = bytes == null ? null : bytes.clone();
      reason = reason == null ? FailReason.NONE : reason;
      finalUrl = finalUrl == null ? "" : finalUrl;
    }

    /**
     * Convenience for callers/tests that carry only a verdict + bytes (e.g. a fake fetcher). The
     * reason defaults to the verdict's generic sub-cause; the real {@link #resolve} path always
     * constructs the precise reason/status/URL.
     */
    public Result(Verdict verdict, byte[] bytes) {
      this(verdict, bytes, defaultReason(verdict), 0, "");
    }

    private static FailReason defaultReason(Verdict verdict) {
      return switch (verdict) {
        case OK -> FailReason.NONE;
        case MISMATCH -> FailReason.HASH_MISMATCH;
        case BLOCKED -> FailReason.SSRF_BLOCKED;
        case UNFETCHABLE -> FailReason.IO_ERROR;
      };
    }
  }

  /** Maximum number of 3xx hops followed before bailing (loop / over-long chain ⇒ UNFETCHABLE). */
  static final int MAX_REDIRECTS = 5;

  /**
   * The primary IPFS gateway tried before the public fallbacks: the <b>co-located kubo</b> on
   * {@code idx} at {@code http://127.0.0.1:8080} — a localhost hop, not a public dial. ({@code
   * https://ipfs.kalxas.net} is the external caddy vhost that fronts this same kubo for
   * <em>other</em> clients, so the resolver should not round-trip through it.) Because {@code
   * 127.0.0.1} is private, the default {@link AddressPolicy#blockPrivate()} would reject it — so
   * {@link #guard} whitelists the <b>exact configured gateway endpoint</b> (host+port) on the
   * <b>initial hop only</b> (see {@link GatewayEndpoint}); every redirect stays strictly guarded.
   */
  static final String DEFAULT_IPFS_GATEWAY = "http://127.0.0.1:8080";

  /** Public gateway fallbacks, tried in order after the primary. */
  static final List<String> DEFAULT_IPFS_FALLBACKS =
      List.of("https://dweb.link", "https://w3s.link", "https://ipfs.io");

  /** IPFS fetches are slower (a gateway may do a DHT lookup) — a longer default than plain http. */
  static final Duration DEFAULT_IPFS_TIMEOUT = Duration.ofSeconds(25);

  /**
   * IPFS gateway configuration: an <b>ordered</b> gateway list (primary first, then fallbacks) and
   * the per-gateway fetch timeout. All gateways are HTTP(S) base URLs; {@link #resolveIpfs}
   * composes {@code <gateway>/ipfs/<CID>[/path]} against each in turn until one verifies.
   */
  public record IpfsConfig(List<String> gateways, Duration timeout) {
    public IpfsConfig {
      gateways = List.copyOf(gateways); // immutable + ordering-preserving
      if (gateways.isEmpty()) {
        throw new IllegalArgumentException("at least one IPFS gateway is required");
      }
      Objects.requireNonNull(timeout, "timeout");
      if (timeout.isZero() || timeout.isNegative()) {
        throw new IllegalArgumentException("IPFS timeout must be > 0");
      }
    }

    /** The local kubo primary + the public fallbacks + the 25s default timeout. */
    public static IpfsConfig defaults() {
      List<String> all = new ArrayList<>();
      all.add(DEFAULT_IPFS_GATEWAY);
      all.addAll(DEFAULT_IPFS_FALLBACKS);
      return new IpfsConfig(all, DEFAULT_IPFS_TIMEOUT);
    }

    /**
     * Build from the {@code --anchor-ipfs-*} CLI options (same {@code Map<String,String>}
     * convention as {@code BeanIndexMain.parse}). Missing keys fall back to {@link #defaults()}:
     *
     * <ul>
     *   <li>{@code --anchor-ipfs-gateway=<url>} — the primary gateway (default {@value
     *       #DEFAULT_IPFS_GATEWAY});
     *   <li>{@code --anchor-ipfs-fallback-gateways=<csv>} — ordered public fallbacks;
     *   <li>{@code --anchor-ipfs-timeout-sec=<n>} — per-gateway timeout (default 25s).
     * </ul>
     */
    public static IpfsConfig fromOptions(Map<String, String> opts) {
      String primary = opts.getOrDefault("--anchor-ipfs-gateway", DEFAULT_IPFS_GATEWAY);
      String fallbacks =
          opts.getOrDefault(
              "--anchor-ipfs-fallback-gateways", String.join(",", DEFAULT_IPFS_FALLBACKS));
      List<String> gateways = new ArrayList<>();
      gateways.add(primary.trim());
      for (String gw : fallbacks.split(",")) {
        String trimmed = gw.trim();
        if (!trimmed.isEmpty()) {
          gateways.add(trimmed);
        }
      }
      long timeoutSec = 25;
      String t = opts.get("--anchor-ipfs-timeout-sec");
      if (t != null && !t.isBlank()) {
        timeoutSec = Long.parseLong(t.trim());
      }
      return new IpfsConfig(gateways, Duration.ofSeconds(timeoutSec));
    }
  }

  private final HttpClient http;
  private final AddressPolicy policy;
  private final long maxBytes;
  private final Duration requestTimeout;
  private final IpfsConfig ipfs;

  /**
   * Production defaults: manual (SSRF-checked) redirects, 10s connect, block private, 4 MiB cap,
   * and the default IPFS gateway config ({@link IpfsConfig#defaults()}).
   */
  public AnchorResolver() {
    this(IpfsConfig.defaults());
  }

  /**
   * Production HTTP defaults with an explicit IPFS gateway config — the wiring path from {@code
   * BeanIndexMain}, which parses {@code --anchor-ipfs-*} into an {@link IpfsConfig}.
   */
  public AnchorResolver(IpfsConfig ipfs) {
    this(
        HttpClient.newBuilder()
            // MUST be NEVER: this resolver follows redirects itself so it can re-apply the SSRF
            // AddressPolicy to every Location. A redirect-following client would bypass that guard.
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10))
            .build(),
        AddressPolicy.blockPrivate(),
        4L << 20,
        Duration.ofSeconds(20),
        ipfs);
  }

  public AnchorResolver(HttpClient http, AddressPolicy policy, long maxBytes) {
    this(http, policy, maxBytes, Duration.ofSeconds(20), IpfsConfig.defaults());
  }

  public AnchorResolver(
      HttpClient http, AddressPolicy policy, long maxBytes, Duration requestTimeout) {
    this(http, policy, maxBytes, requestTimeout, IpfsConfig.defaults());
  }

  /**
   * @param http the HTTP client; it <b>must</b> be built {@code followRedirects(Redirect.NEVER)} —
   *     this resolver follows 3xx manually so it can re-apply {@code policy} to each {@code
   *     Location}, and a redirect-following client would silently bypass that per-hop SSRF check.
   * @param ipfs the ordered gateway list + timeout used for {@code ipfs://} anchors.
   */
  public AnchorResolver(
      HttpClient http,
      AddressPolicy policy,
      long maxBytes,
      Duration requestTimeout,
      IpfsConfig ipfs) {
    this.http = Objects.requireNonNull(http, "http");
    this.policy = Objects.requireNonNull(policy, "policy");
    if (maxBytes <= 0) {
      throw new IllegalArgumentException("maxBytes must be > 0");
    }
    this.maxBytes = maxBytes;
    this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
    if (requestTimeout.isZero() || requestTimeout.isNegative()) {
      throw new IllegalArgumentException("requestTimeout must be > 0");
    }
    this.ipfs = Objects.requireNonNull(ipfs, "ipfs");
  }

  /**
   * Fetch {@code url}, verify its bytes against {@code expectedHash}, and return the verdict.
   * Follows up to {@value #MAX_REDIRECTS} redirects, re-running the SSRF {@link AddressPolicy}
   * check on each {@code Location} before connecting to it (see the class doc).
   */
  public Result resolve(String url, byte[] expectedHash) {
    if (url == null) {
      return new Result(Verdict.BLOCKED, null, FailReason.BAD_URL, 0, "");
    }
    // ipns:// is MUTABLE: an IPNS name resolves (via a signed DHT record) to a *changing* CID, so
    // the fixed on-chain Blake2b hash could never be pinned to a stable document. Reject it — a
    // clear BAD_SCHEME, distinct from the ipfs:// path — until a first cut can safely handle it.
    if (startsWithIgnoreCase(url, "ipns://")) {
      return new Result(Verdict.BLOCKED, null, FailReason.BAD_SCHEME, 0, url);
    }
    // ipfs:// is IMMUTABLE (content-addressed): validate the CID, rewrite to the gateway list, and
    // fetch through the identical redirect + per-hop SSRF path as an https anchor.
    if (startsWithIgnoreCase(url, "ipfs://")) {
      return resolveIpfs(url, expectedHash);
    }
    URI uri;
    try {
      uri = URI.create(url);
    } catch (RuntimeException e) {
      // Unparseable input — we never reached a URL, so final_url is unknown.
      return new Result(Verdict.BLOCKED, null, FailReason.BAD_URL, 0, "");
    }
    // A direct http/https anchor gets NO initial-hop exception — the strict policy applies to every
    // hop, including the first (only the local IPFS gateway earns the narrow exception).
    return resolveHttp(uri, expectedHash, requestTimeout, null);
  }

  /**
   * The shared redirect-following + fail-closed-verify loop for one HTTP(S) URL. Used both for a
   * direct http/https anchor ({@code requestTimeout}, {@code allowInitial == null}) and for each
   * rewritten IPFS gateway URL ({@code ipfs.timeout()}, {@code allowInitial} = the gateway
   * endpoint). Re-runs the scheme + host + {@link AddressPolicy} SSRF guard on <b>every</b> hop
   * before connecting, so neither a direct redirect nor a gateway redirect can bounce the fetch
   * onto an internal address.
   *
   * @param allowInitial when non-null, the exact gateway endpoint (host+port) permitted past the
   *     SSRF address check on the <b>initial hop only</b> — so a co-located kubo on {@code
   *     127.0.0.1:8080} is reachable while any redirect it emits to a <em>different</em> private IP
   *     is still {@link Verdict#BLOCKED}.
   */
  private Result resolveHttp(
      URI start, byte[] expectedHash, Duration timeout, GatewayEndpoint allowInitial) {
    URI uri = start;
    int hops = 0;
    while (true) {
      String at =
          uri.toString(); // the URL currently being tried — reported as final_url on failure
      // SSRF/scheme guard — re-applied to EVERY hop, so a redirect can't bounce us to an internal
      // address after the first URL passed. The initial-hop gateway exception applies ONLY on hop 0
      // (a redirect, hops >= 1, is always guarded strictly). Present ⇒ a terminal verdict.
      Optional<Result> blocked = guard(uri, hops == 0 ? allowInitial : null);
      if (blocked.isPresent()) {
        return blocked.get();
      }

      Fetch fetch = send(uri, timeout);
      if (fetch.response() == null) {
        return new Result(Verdict.UNFETCHABLE, null, fetch.failure(), 0, at); // timeout / I/O
      }
      HttpResponse<byte[]> response = fetch.response();
      int status = response.statusCode();

      if (isRedirect(status)) {
        if (++hops > MAX_REDIRECTS) {
          // loop or over-long chain — bail, don't hang
          return new Result(Verdict.UNFETCHABLE, null, FailReason.TOO_MANY_REDIRECTS, 0, at);
        }
        Optional<String> location = response.headers().firstValue("Location");
        if (location.isEmpty()) {
          // a 3xx with nothing to follow
          return new Result(Verdict.UNFETCHABLE, null, FailReason.REDIRECT_NO_LOCATION, 0, at);
        }
        try {
          uri = uri.resolve(location.get()); // relative Location resolves against the prior URL
        } catch (RuntimeException e) {
          // a malformed Location is not followable
          return new Result(Verdict.BLOCKED, null, FailReason.BAD_REDIRECT_LOCATION, 0, at);
        }
        continue; // loop: the new target is guarded (scheme + SSRF) before the next fetch
      }

      if (status != 200) {
        // 4xx / 5xx / unhandled 3xx — carry the terminal status for triage
        return new Result(Verdict.UNFETCHABLE, null, FailReason.HTTP_ERROR, status, at);
      }
      byte[] body = response.body();
      if (body.length > maxBytes) {
        // oversize — reject, don't verify (we did get a 200)
        return new Result(Verdict.UNFETCHABLE, null, FailReason.OVERSIZE, 200, at);
      }
      return Arrays.equals(Blake2b.hash256(body), expectedHash)
          ? new Result(Verdict.OK, body, FailReason.NONE, 200, at)
          : new Result(Verdict.MISMATCH, null, FailReason.HASH_MISMATCH, 200, at);
    }
  }

  /** The redirect status codes we follow (moved-permanently / found / see-other / temporary). */
  private static boolean isRedirect(int status) {
    return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
  }

  /**
   * The scheme + host + SSRF pre-flight for one URL. Returns a terminal {@link Result} to short out
   * with (BLOCKED for a bad scheme/host or an SSRF-policy-rejected address; UNFETCHABLE for a DNS
   * failure), or {@link Optional#empty()} when the URL is safe to fetch.
   *
   * @param allowInitial when non-null and it matches {@code uri} exactly (host+port), the {@link
   *     AddressPolicy} address check is bypassed — the narrow initial-hop exception for a
   *     co-located private gateway. The scheme + host + DNS checks are still enforced; the
   *     exception <b>only</b> relaxes the private-address rejection, and only the caller (hop 0)
   *     ever passes it.
   */
  private Optional<Result> guard(URI uri, GatewayEndpoint allowInitial) {
    String at = uri.toString();
    String scheme = uri.getScheme();
    if (scheme == null || !(scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))) {
      // file://, ftp://, … — ipfs:// is rewritten to a gateway before it ever reaches this guard.
      return Optional.of(new Result(Verdict.BLOCKED, null, FailReason.BAD_SCHEME, 0, at));
    }
    String host = uri.getHost();
    if (host == null) {
      return Optional.of(new Result(Verdict.BLOCKED, null, FailReason.BAD_URL, 0, at));
    }
    // Narrow SSRF exception: the EXACT configured gateway endpoint (host+port) is trusted on the
    // initial hop even when it is a private/loopback address — this is how the co-located kubo
    // (127.0.0.1:8080) is reachable under blockPrivate(). It is safe because the gateway host is
    // fixed by config, never attacker-controlled (the CID only shapes the path), and redirects
    // never carry the exception. We still confirm the host resolves before trusting it.
    boolean whitelistedGateway = allowInitial != null && allowInitial.matches(uri);
    InetAddress[] addresses;
    try {
      addresses = InetAddress.getAllByName(host);
    } catch (UnknownHostException e) {
      return Optional.of(new Result(Verdict.UNFETCHABLE, null, FailReason.DNS_FAILURE, 0, at));
    }
    if (addresses.length == 0) {
      return Optional.of(new Result(Verdict.UNFETCHABLE, null, FailReason.DNS_FAILURE, 0, at));
    }
    if (!whitelistedGateway) {
      for (InetAddress address : addresses) {
        if (!policy.allows(address)) {
          // SSRF guard — re-checked per hop (and never bypassed on a redirect)
          return Optional.of(new Result(Verdict.BLOCKED, null, FailReason.SSRF_BLOCKED, 0, at));
        }
      }
    }
    return Optional.empty(); // safe to fetch
  }

  /**
   * A gateway endpoint (host + effective port) that {@link #guard} permits past the SSRF address
   * check on the initial hop only. Port-precise on purpose: an {@link AddressPolicy} sees only an
   * {@link InetAddress} (no port), so this exact-endpoint match is a <b>narrower</b> whitelist than
   * an address-only policy — it trusts {@code 127.0.0.1:8080} but not {@code 127.0.0.1:9999}.
   */
  private record GatewayEndpoint(String host, int port) {

    /** The endpoint of a gateway base/URL — its host and effective (scheme-defaulted) port. */
    static GatewayEndpoint of(URI gatewayUri) {
      return new GatewayEndpoint(gatewayUri.getHost(), effectivePort(gatewayUri));
    }

    /** Whether {@code uri} is this exact endpoint (case-insensitive host, same effective port). */
    boolean matches(URI uri) {
      return host != null && host.equalsIgnoreCase(uri.getHost()) && port == effectivePort(uri);
    }

    private static int effectivePort(URI uri) {
      if (uri.getPort() != -1) {
        return uri.getPort();
      }
      return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
  }

  // ── IPFS ────────────────────────────────────────────────────────────────────────────────────

  /**
   * CIDv0 — {@code Qm} + 44 base58btc chars (a 34-byte sha2-256 multihash). base58btc omits {@code
   * 0 O I l}, so the alphabet is {@code [1-9A-HJ-NP-Za-km-z]}; total length is exactly 46.
   */
  private static final Pattern CIDV0 = Pattern.compile("Qm[1-9A-HJ-NP-Za-km-z]{44}");

  /**
   * CIDv1, base32 lowercase multibase ({@code b}...): {@code b} + base32 alphabet {@code [a-z2-7]}.
   * Length varies with the hash; a generous but bounded window rejects both the trivially short and
   * the absurdly long.
   */
  private static final Pattern CIDV1_BASE32 = Pattern.compile("b[a-z2-7]{20,110}");

  /** CIDv1, base58btc multibase ({@code z}...) — the same base58 alphabet as CIDv0, bounded. */
  private static final Pattern CIDV1_BASE58 = Pattern.compile("z[1-9A-HJ-NP-Za-km-z]{20,110}");

  /**
   * Resolve an {@code ipfs://<CID>[/path]} anchor. Strictly validates the CID + path (nothing
   * injectable enters the gateway URL), rewrites to {@code <gateway>/ipfs/<CID>[/path]} for each
   * configured gateway in order, and fetches each through {@link #resolveHttp} (the shared redirect
   * + per-hop SSRF path) with the longer IPFS timeout. Returns on the first {@link Verdict#OK}.
   *
   * <p>When no gateway verifies, the outcome is chosen for triage value: an {@link Verdict#BLOCKED}
   * (a gateway tried to redirect us to an SSRF-blocked address) is surfaced ahead of a {@link
   * Verdict#MISMATCH} (some gateway served bytes whose hash differs) ahead of {@link
   * FailReason#IPFS_UNREACHABLE} (every gateway failed/timed out).
   */
  private Result resolveIpfs(String url, byte[] expectedHash) {
    String rest = url.substring("ipfs://".length());
    int slash = rest.indexOf('/');
    String cid = slash < 0 ? rest : rest.substring(0, slash);
    String path = slash < 0 ? "" : rest.substring(slash); // includes the leading '/'
    if (!isValidCid(cid) || !isValidPath(path)) {
      // Anything injectable (bad CID charset, a path with .., spaces or control chars) never
      // fetches.
      return new Result(Verdict.BLOCKED, null, FailReason.BAD_URL, 0, url);
    }

    Result blocked = null;
    Result mismatch = null;
    Result unreachable = null;
    for (String gateway : ipfs.gateways()) {
      String gwUrl = stripTrailingSlash(gateway) + "/ipfs/" + cid + path;
      URI uri;
      try {
        uri = URI.create(gwUrl);
      } catch (RuntimeException e) {
        continue; // a malformed *gateway* base — skip it, try the next
      }
      // The configured gateway's own endpoint is whitelisted on the INITIAL hop only (so a local
      // kubo on 127.0.0.1:8080 is reachable under blockPrivate); a public fallback is a public IP,
      // so the exception is a harmless no-op there. Redirects are always strictly guarded.
      Result r = resolveHttp(uri, expectedHash, ipfs.timeout(), GatewayEndpoint.of(uri));
      switch (r.verdict()) {
        case OK -> {
          return r; // verified against the on-chain hash — done
        }
        case MISMATCH -> mismatch = mismatch == null ? r : mismatch;
        case BLOCKED -> blocked = blocked == null ? r : blocked;
        case UNFETCHABLE ->
            unreachable = r; // keep the freshest (its final_url is most informative)
      }
    }
    if (blocked != null) {
      return blocked; // SSRF (or a bad redirect) — preserve the security signal
    }
    if (mismatch != null) {
      return mismatch; // content was served but its hash didn't match — real intelligence
    }
    // every gateway failed to even serve a 200 — a distinct, retriable class.
    int status = unreachable != null ? unreachable.httpStatus() : 0;
    String at = unreachable != null ? unreachable.finalUrl() : url;
    return new Result(Verdict.UNFETCHABLE, null, FailReason.IPFS_UNREACHABLE, status, at);
  }

  /**
   * A CID is one of CIDv0 ({@code Qm…}), CIDv1 base32 ({@code b…}) or CIDv1 base58btc ({@code z…}).
   */
  static boolean isValidCid(String cid) {
    return cid != null
        && (CIDV0.matcher(cid).matches()
            || CIDV1_BASE32.matcher(cid).matches()
            || CIDV1_BASE58.matcher(cid).matches());
  }

  /**
   * A gateway sub-path is safe when it is empty, or starts with {@code /}, contains no {@code ..}
   * segment, and is drawn only from an unreserved-plus-slash charset — so no spaces, control chars,
   * {@code %}-encoding, query/fragment or backslash can smuggle anything into the gateway URL.
   */
  static boolean isValidPath(String path) {
    if (path.isEmpty()) {
      return true;
    }
    if (!path.startsWith("/") || path.contains("..")) {
      return false;
    }
    for (int i = 0; i < path.length(); i++) {
      char c = path.charAt(i);
      boolean ok =
          (c >= 'A' && c <= 'Z')
              || (c >= 'a' && c <= 'z')
              || (c >= '0' && c <= '9')
              || c == '/'
              || c == '-'
              || c == '.'
              || c == '_'
              || c == '~';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  private static String stripTrailingSlash(String gateway) {
    return gateway.endsWith("/") ? gateway.substring(0, gateway.length() - 1) : gateway;
  }

  private static boolean startsWithIgnoreCase(String s, String prefix) {
    return s.regionMatches(true, 0, prefix, 0, prefix.length());
  }

  /**
   * The outcome of one HTTP exchange: exactly one of {@code response} (2xx-or-otherwise received)
   * or {@code failure} (the sub-cause of a timeout / I/O error) is non-null.
   */
  private record Fetch(HttpResponse<byte[]> response, FailReason failure) {}

  /** Issue the GET for {@code uri}, bounded by {@code timeout}. */
  private Fetch send(URI uri, Duration timeout) {
    HttpRequest request = HttpRequest.newBuilder(uri).timeout(timeout).GET().build();
    CompletableFuture<HttpResponse<byte[]>> exchange =
        http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
    try {
      return new Fetch(exchange.get(timeout.toMillis(), TimeUnit.MILLISECONDS), null);
    } catch (TimeoutException e) {
      exchange.cancel(true);
      return new Fetch(null, FailReason.TIMEOUT);
    } catch (InterruptedException e) {
      exchange.cancel(true);
      Thread.currentThread().interrupt();
      return new Fetch(null, FailReason.IO_ERROR);
    } catch (ExecutionException e) {
      return new Fetch(null, FailReason.IO_ERROR);
    }
  }
}
