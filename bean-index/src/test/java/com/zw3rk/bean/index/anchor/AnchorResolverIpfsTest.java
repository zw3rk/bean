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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.crypto.Blake2b;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@link AnchorResolver} IPFS-gateway support: {@code ipfs://<CID>[/path]} anchors (previously
 * {@code BAD_SCHEME}) are strictly parsed, rewritten path-style to an ordered gateway list, fetched
 * through the <b>same</b> redirect-following + per-hop SSRF path as an https anchor, and verified
 * against the on-chain Blake2b-256 hash. {@code ipns://} stays rejected (mutable ⇒ the fixed
 * on-chain hash can never be pinned). Loopback gateways drive the functional cases; the SSRF case
 * uses a policy that allows the loopback gateway but blocks the private redirect target it emits.
 */
final class AnchorResolverIpfsTest {

  // Format-valid dummy CIDs. The authoritative check is Blake2b-256(bytes) == on-chain hash, NOT
  // the
  // CID's own multihash, so these need only satisfy the CID *syntax* — the gateway serves arbitrary
  // content whose Blake2b matches the expectedHash we pass.
  private static final String CIDV0 =
      "QmYwAPJzv5CZsnA625s3Xf2nemtYgPpHdWEz79ojWnPbdG"; // 46, base58btc
  private static final String CIDV1_B32 =
      "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi"; // base32-lower, leading 'b'

  private final List<HttpServer> servers = new ArrayList<>();

  @AfterEach
  void stopAll() {
    servers.forEach(s -> s.stop(0));
    servers.clear();
  }

  // ── helpers ─────────────────────────────────────────────────────────────────────────────────

  private HttpServer gateway(HttpHandler handler) throws IOException {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext("/", handler);
    s.start();
    servers.add(s);
    return s;
  }

  private static String base(HttpServer s) {
    return "http://127.0.0.1:" + s.getAddress().getPort();
  }

  /** A gateway that serves {@code body} (200) for any {@code /ipfs/...} path, counting requests. */
  private static HttpHandler serve(byte[] body, AtomicInteger hits) {
    return x -> {
      hits.incrementAndGet();
      respond(x, 200, body);
    };
  }

  /** A gateway that always fails with {@code status}, counting requests. */
  private static HttpHandler fail(int status, AtomicInteger hits) {
    return x -> {
      hits.incrementAndGet();
      respond(x, status, new byte[0]);
    };
  }

  private static void respond(HttpExchange x, int status, byte[] body) throws IOException {
    x.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    if (body.length > 0) {
      x.getResponseBody().write(body);
    }
    x.close();
  }

  private AnchorResolver resolver(
      com.zw3rk.bean.index.anchor.AddressPolicy policy, String... gateways) {
    return new AnchorResolver(
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
        policy,
        1 << 20,
        Duration.ofSeconds(20),
        new AnchorResolver.IpfsConfig(List.of(gateways), Duration.ofSeconds(5)));
  }

  // ── positive: rewrite → fetch → verify ──────────────────────────────────────────────────────

  @Test
  void ipfsResolvesViaPrimaryGatewayAndVerifies() throws IOException {
    byte[] content = "governance metadata document".getBytes(StandardCharsets.UTF_8);
    AtomicInteger hits = new AtomicInteger();
    HttpServer primary = gateway(serve(content, hits));

    AnchorResolver.Result r =
        resolver(addr -> true, base(primary)).resolve("ipfs://" + CIDV0, Blake2b.hash256(content));

    assertEquals(AnchorResolver.Verdict.OK, r.verdict());
    assertArrayEquals(content, r.bytes(), "verified bytes returned");
    assertEquals(AnchorResolver.FailReason.NONE, r.reason());
    assertEquals(
        base(primary) + "/ipfs/" + CIDV0,
        r.finalUrl(),
        "rewritten path-style to <gateway>/ipfs/<CID>");
    assertEquals(1, hits.get(), "primary hit exactly once");
  }

  @Test
  void ipfsCidV1Base32Accepted() throws IOException {
    byte[] content = "cidv1 content".getBytes(StandardCharsets.UTF_8);
    HttpServer primary = gateway(serve(content, new AtomicInteger()));

    AnchorResolver.Result r =
        resolver(addr -> true, base(primary))
            .resolve("ipfs://" + CIDV1_B32, Blake2b.hash256(content));

    assertEquals(AnchorResolver.Verdict.OK, r.verdict());
    assertEquals(base(primary) + "/ipfs/" + CIDV1_B32, r.finalUrl());
  }

  @Test
  void ipfsPathIsPassedThroughToGateway() throws IOException {
    byte[] content = "nested doc".getBytes(StandardCharsets.UTF_8);
    List<String> seenPaths = new ArrayList<>();
    HttpServer primary =
        gateway(
            x -> {
              seenPaths.add(x.getRequestURI().getPath());
              respond(x, 200, content);
            });

    AnchorResolver.Result r =
        resolver(addr -> true, base(primary))
            .resolve("ipfs://" + CIDV0 + "/dir/file.json", Blake2b.hash256(content));

    assertEquals(AnchorResolver.Verdict.OK, r.verdict());
    assertTrue(
        seenPaths.contains("/ipfs/" + CIDV0 + "/dir/file.json"),
        "the sub-path is forwarded verbatim: " + seenPaths);
  }

  // ── fallback ordering ───────────────────────────────────────────────────────────────────────

  @Test
  void ipfsFallsBackToSecondGatewayWhenPrimaryFails() throws IOException {
    byte[] content = "served by the fallback".getBytes(StandardCharsets.UTF_8);
    AtomicInteger primaryHits = new AtomicInteger();
    AtomicInteger fallbackHits = new AtomicInteger();
    HttpServer primary = gateway(fail(503, primaryHits));
    HttpServer fallback = gateway(serve(content, fallbackHits));

    AnchorResolver.Result r =
        resolver(addr -> true, base(primary), base(fallback))
            .resolve("ipfs://" + CIDV0, Blake2b.hash256(content));

    assertEquals(AnchorResolver.Verdict.OK, r.verdict());
    assertEquals(base(fallback) + "/ipfs/" + CIDV0, r.finalUrl(), "resolved via the fallback");
    assertEquals(1, primaryHits.get(), "primary tried first");
    assertEquals(1, fallbackHits.get(), "fallback tried after primary failed");
  }

  @Test
  void ipfsAllGatewaysFailYieldsIpfsUnreachable() throws IOException {
    HttpServer primary = gateway(fail(503, new AtomicInteger()));
    HttpServer fallback = gateway(fail(500, new AtomicInteger()));

    AnchorResolver.Result r =
        resolver(addr -> true, base(primary), base(fallback))
            .resolve("ipfs://" + CIDV0, new byte[32]);

    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict());
    assertEquals(
        AnchorResolver.FailReason.IPFS_UNREACHABLE,
        r.reason(),
        "all gateways failed ⇒ IPFS_UNREACHABLE, distinct from BAD_SCHEME");
  }

  @Test
  void ipfsMismatchAcrossAllGatewaysYieldsMismatch() throws IOException {
    byte[] served = "wrong bytes".getBytes(StandardCharsets.UTF_8);
    HttpServer primary = gateway(serve(served, new AtomicInteger()));
    HttpServer fallback = gateway(serve(served, new AtomicInteger()));
    byte[] onchain = Blake2b.hash256("the registered document".getBytes(StandardCharsets.UTF_8));

    AnchorResolver.Result r =
        resolver(addr -> true, base(primary), base(fallback)).resolve("ipfs://" + CIDV0, onchain);

    assertEquals(
        AnchorResolver.Verdict.MISMATCH,
        r.verdict(),
        "content fetched from a gateway but Blake2b != on-chain hash");
    assertEquals(AnchorResolver.FailReason.HASH_MISMATCH, r.reason());
  }

  // ── negative: strict CID / path validation (no fetch) ───────────────────────────────────────

  @Test
  void ipfsInvalidCidRejectedAsBadUrlWithoutFetch() throws IOException {
    AtomicInteger hits = new AtomicInteger();
    HttpServer primary = gateway(serve(new byte[0], hits));

    AnchorResolver.Result r =
        resolver(addr -> true, base(primary)).resolve("ipfs://Qm!!!not-a-cid", new byte[32]);

    assertEquals(AnchorResolver.Verdict.BLOCKED, r.verdict());
    assertEquals(AnchorResolver.FailReason.BAD_URL, r.reason());
    assertEquals(0, hits.get(), "an invalid CID must never reach a gateway");
  }

  @Test
  void ipfsTooShortCidRejectedAsBadUrl() throws IOException {
    HttpServer primary = gateway(serve(new byte[0], new AtomicInteger()));
    AnchorResolver.Result r =
        resolver(addr -> true, base(primary)).resolve("ipfs://QmShort", new byte[32]);
    assertEquals(AnchorResolver.Verdict.BLOCKED, r.verdict());
    assertEquals(AnchorResolver.FailReason.BAD_URL, r.reason());
  }

  @Test
  void ipfsInjectablePathRejectedAsBadUrl() throws IOException {
    AtomicInteger hits = new AtomicInteger();
    HttpServer primary = gateway(serve(new byte[0], hits));

    AnchorResolver.Result r =
        resolver(addr -> true, base(primary))
            .resolve("ipfs://" + CIDV0 + "/../../etc/passwd", new byte[32]);

    assertEquals(AnchorResolver.Verdict.BLOCKED, r.verdict());
    assertEquals(AnchorResolver.FailReason.BAD_URL, r.reason());
    assertEquals(0, hits.get(), "a path-traversal attempt must never reach a gateway");
  }

  @Test
  void ipfsPathWithSpaceRejectedAsBadUrl() throws IOException {
    HttpServer primary = gateway(serve(new byte[0], new AtomicInteger()));
    AnchorResolver.Result r =
        resolver(addr -> true, base(primary)).resolve("ipfs://" + CIDV0 + "/a b", new byte[32]);
    assertEquals(AnchorResolver.Verdict.BLOCKED, r.verdict());
    assertEquals(AnchorResolver.FailReason.BAD_URL, r.reason());
  }

  // ── SSRF preserved across the gateway hop ───────────────────────────────────────────────────

  @Test
  void ipfsGatewayRedirectToPrivateIpIsBlocked() throws IOException {
    // The loopback gateway passes the SSRF check (policy allows loopback) but 302-redirects to a
    // site-local address, which the policy blocks — the per-hop AddressPolicy re-check must fire so
    // a malicious/compromised gateway cannot bounce the fetcher onto an internal service.
    HttpServer primary =
        gateway(
            x -> {
              x.getResponseHeaders().set("Location", "http://10.0.0.1/internal");
              x.sendResponseHeaders(302, -1);
              x.close();
            });

    // allow loopback (the gateway) but block site-local (the redirect target).
    com.zw3rk.bean.index.anchor.AddressPolicy policy = addr -> !addr.isSiteLocalAddress();

    AnchorResolver.Result r =
        resolver(policy, base(primary)).resolve("ipfs://" + CIDV0, new byte[32]);

    assertEquals(AnchorResolver.Verdict.BLOCKED, r.verdict(), "SSRF preserved across the gateway");
    assertEquals(AnchorResolver.FailReason.SSRF_BLOCKED, r.reason());
  }

  @Test
  void ipfsInitialFetchToConfiguredLocalGatewayAllowedUnderBlockPrivate() throws IOException {
    // The co-located kubo lives on 127.0.0.1 — a private address the strict blockPrivate() policy
    // rejects. The narrow initial-hop endpoint exception must let the *configured* gateway through
    // so the local kubo default actually works; without it, the primary would always SSRF-block.
    byte[] content = "served by the local kubo".getBytes(StandardCharsets.UTF_8);
    HttpServer localGateway = gateway(serve(content, new AtomicInteger()));

    AnchorResolver.Result r =
        resolver(com.zw3rk.bean.index.anchor.AddressPolicy.blockPrivate(), base(localGateway))
            .resolve("ipfs://" + CIDV0, Blake2b.hash256(content));

    assertEquals(
        AnchorResolver.Verdict.OK,
        r.verdict(),
        "the exact configured local gateway is whitelisted on the initial hop");
    assertEquals(base(localGateway) + "/ipfs/" + CIDV0, r.finalUrl());
  }

  @Test
  void ipfsLocalGatewayRedirectToDifferentPrivateIpStillBlocked() throws IOException {
    // Even though the local gateway itself is whitelisted, its 3xx to a DIFFERENT private IP (the
    // classic 169.254.169.254 cloud-metadata target) is a redirect (hop >= 1) and carries NO
    // exception — the strict blockPrivate() guard must still fire. This keeps the exception narrow.
    HttpServer localGateway =
        gateway(
            x -> {
              x.getResponseHeaders().set("Location", "http://169.254.169.254/latest/meta-data/");
              x.sendResponseHeaders(302, -1);
              x.close();
            });

    AnchorResolver.Result r =
        resolver(com.zw3rk.bean.index.anchor.AddressPolicy.blockPrivate(), base(localGateway))
            .resolve("ipfs://" + CIDV0, new byte[32]);

    assertEquals(
        AnchorResolver.Verdict.BLOCKED,
        r.verdict(),
        "a whitelisted gateway cannot redirect the fetch onto another internal IP");
    assertEquals(AnchorResolver.FailReason.SSRF_BLOCKED, r.reason());
  }

  // ── ipns:// stays rejected (mutable) ────────────────────────────────────────────────────────

  @Test
  void ipnsSchemeStaysRejected() throws IOException {
    AtomicInteger hits = new AtomicInteger();
    HttpServer primary = gateway(serve(new byte[0], hits));

    AnchorResolver.Result r =
        resolver(addr -> true, base(primary))
            .resolve("ipns://k51qzi5uqu5dized-example-name/doc", new byte[32]);

    assertEquals(
        AnchorResolver.Verdict.BLOCKED, r.verdict(), "ipns is mutable ⇒ rejected in the first cut");
    assertEquals(AnchorResolver.FailReason.BAD_SCHEME, r.reason());
    assertEquals(0, hits.get(), "ipns never reaches a gateway");
  }

  // ── config parsing (--anchor-ipfs-*) ────────────────────────────────────────────────────────

  @Test
  void fromOptionsBuildsOrderedGatewayListWithDefaults() {
    AnchorResolver.IpfsConfig cfg = AnchorResolver.IpfsConfig.fromOptions(Map.of());
    assertEquals(
        List.of(
            "http://127.0.0.1:8080", // co-located kubo primary (localhost hop)
            "https://dweb.link",
            "https://w3s.link",
            "https://ipfs.io"),
        cfg.gateways(),
        "local kubo primary first, then the default public fallbacks");
    assertEquals(Duration.ofSeconds(25), cfg.timeout(), "default IPFS timeout ~25s");
  }

  @Test
  void fromOptionsRespectsOverrides() {
    AnchorResolver.IpfsConfig cfg =
        AnchorResolver.IpfsConfig.fromOptions(
            Map.of(
                "--anchor-ipfs-gateway", "https://gw.example",
                "--anchor-ipfs-fallback-gateways", "https://a.example, https://b.example",
                "--anchor-ipfs-timeout-sec", "40"));
    assertEquals(
        List.of("https://gw.example", "https://a.example", "https://b.example"), cfg.gateways());
    assertEquals(Duration.ofSeconds(40), cfg.timeout());
  }
}
