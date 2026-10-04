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
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * The live HTTP {@link SignerAggregatorClient}, over the JDK {@code java.net.http.HttpClient} — no
 * new dependency (the same choice as {@link MithrilAggregatorClient}). Reads {@code
 * /epoch-settings} and {@code /} and POSTs the two registration bodies as {@code application/json}.
 * Every non-success status is a fail-closed {@link IOException} carrying the aggregator's error
 * body, so the signer loop can log-and-retry without ever treating a rejection as success.
 *
 * <p>This client is intentionally thin: it does not follow cross-host redirects (an aggregator base
 * URL is a fixed, operator-configured endpoint), and it caps response bodies so a hostile
 * aggregator cannot OOM the node with an unbounded reply.
 */
final class HttpSignerAggregatorClient implements SignerAggregatorClient {

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
  private static final int MAX_BODY = 8 * 1024 * 1024;

  private final String base;
  private final HttpClient http;

  HttpSignerAggregatorClient(String aggregatorBaseUrl) {
    this.base = aggregatorBaseUrl.replaceAll("/+$", "");
    this.http =
        HttpClient.newBuilder()
            // BEAN-AR-20260818-31: NEVER, matching this class's own javadoc. It said "it does not
            // follow cross-host redirects (an aggregator base URL is a fixed, operator-configured
            // endpoint)" while building the client with Redirect.NORMAL, which follows them — so a
            // compromised or misconfigured aggregator could bounce the signer to any other host,
            // and the operator's pinned base URL stopped meaning anything.
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(CONNECT_TIMEOUT)
            .build();
  }

  @Override
  public EpochSettings epochSettings() throws IOException {
    return EpochSettings.parse(getJson("/epoch-settings"));
  }

  @Override
  public AggregatorFeatures features() throws IOException {
    return AggregatorFeatures.parse(getJson("/"));
  }

  @Override
  public RegistrationRound registeredSigners(long epoch) throws IOException {
    return RegistrationRound.parse(getJson("/signers/registered/" + epoch));
  }

  @Override
  public void registerSigner(String jsonBody) throws IOException {
    HttpResponse<String> r = post("/register-signer", jsonBody);
    if (r.statusCode() != 201) {
      throw new AggregatorHttpException(
          "register-signer -> HTTP " + r.statusCode() + " : " + snippet(r.body()), r.statusCode());
    }
  }

  @Override
  public SignatureOutcome registerSignatures(String jsonBody) throws IOException {
    HttpResponse<String> r = post("/register-signatures", jsonBody);
    return switch (r.statusCode()) {
      case 201 -> SignatureOutcome.ACCEPTED;
      case 202 -> SignatureOutcome.QUEUED;
      default ->
          throw new AggregatorHttpException(
              "register-signatures -> HTTP " + r.statusCode() + " : " + snippet(r.body()),
              r.statusCode());
    };
  }

  @Override
  public java.util.Optional<SignerAggregatorClient.ProtocolConfiguration> protocolConfiguration(
      long epoch) throws IOException {
    // Built directly (not via getJson()), matching certificate(String)'s 404-is-empty shape:
    // upstream openapi.yaml declares 404 "protocol configuration not found" for this endpoint, and
    // the live aggregator answers 404 for an epoch it has no configuration for (e.g. too far in the
    // future) — getJson() throws IOException on every non-200, which would turn that into a tick
    // ERROR instead of the clean "not available" branch this interface promises (SignerAggregator-
    // Client#protocolConfiguration Javadoc).
    HttpRequest req =
        HttpRequest.newBuilder(URI.create(base + "/protocol-configuration/" + epoch))
            .timeout(REQUEST_TIMEOUT)
            .header("Accept", "application/json")
            .GET()
            .build();
    HttpResponse<String> r = send(req);
    if (r.statusCode() == 404) {
      return java.util.Optional.empty();
    }
    if (r.statusCode() != 200) {
      throw new IOException(
          "GET /protocol-configuration/"
              + epoch
              + " -> HTTP "
              + r.statusCode()
              + " : "
              + snippet(r.body()));
    }
    if (r.body().length() > MAX_BODY) {
      throw new IOException(
          "GET /protocol-configuration/" + epoch + " response exceeds " + MAX_BODY + " bytes");
    }
    return java.util.Optional.of(
        SignerAggregatorClient.ProtocolConfiguration.parse(DiagnosticsJson.parse(r.body())));
  }

  @Override
  public java.util.List<SignerAggregatorClient.CertificateEntry> certificates() throws IOException {
    Object json = getJson("/certificates");
    if (!(json instanceof java.util.List<?> list)) {
      return java.util.List.of();
    }
    java.util.List<SignerAggregatorClient.CertificateEntry> out =
        new java.util.ArrayList<>(list.size());
    for (Object item : list) {
      try {
        out.add(
            new SignerAggregatorClient.CertificateEntry(
                MithrilCertificate.fromJson(item), beaconOf(item)));
      } catch (RuntimeException skip) {
        // a malformed/other-shaped list entry — skip it, never fail the whole listing for one bad
        // item
      }
    }
    return java.util.List.copyOf(out);
  }

  @Override
  public java.util.Optional<SignerAggregatorClient.CertificateEntry> certificate(String hash)
      throws IOException {
    HttpRequest req =
        HttpRequest.newBuilder(URI.create(base + "/certificate/" + hash))
            .timeout(REQUEST_TIMEOUT)
            .header("Accept", "application/json")
            .GET()
            .build();
    HttpResponse<String> r = send(req);
    if (r.statusCode() == 404) {
      return java.util.Optional.empty();
    }
    if (r.statusCode() != 200) {
      throw new IOException(
          "GET /certificate/" + hash + " -> HTTP " + r.statusCode() + " : " + snippet(r.body()));
    }
    if (r.body().length() > MAX_BODY) {
      throw new IOException(
          "GET /certificate/" + hash + " response exceeds " + MAX_BODY + " bytes");
    }
    Object json = DiagnosticsJson.parse(r.body());
    return java.util.Optional.of(
        new SignerAggregatorClient.CertificateEntry(
            MithrilCertificate.fromJson(json), beaconOf(json)));
  }

  /**
   * {@link Beacon#parse} over a certificate JSON item's {@code signed_entity_type} field — {@link
   * MithrilCertificate} itself retains only the {@code CardanoDatabase} beacon (it predates this
   * interface freeze), so {@link #certificates()}/{@link #certificate(String)} recover the beacon
   * here, from the same parsed JSON, rather than forcing {@link
   * SignerAggregatorClient.CertificateEntry}'s caller (the shadow comparator, MW1) to re-derive
   * one.
   */
  private static java.util.Optional<Beacon> beaconOf(Object certificateJson) {
    if (certificateJson instanceof java.util.Map<?, ?> m) {
      return Beacon.parse(m.get("signed_entity_type"));
    }
    return java.util.Optional.empty();
  }

  @Override
  public java.util.Optional<ProtocolMessage> latestCertificateMessage(long epoch)
      throws IOException {
    // GET /certificates returns full certificates, newest first, each carrying its protocol_message
    // (verified live against release-preprod: every list item includes message_parts with the seed
    // parts). Take the newest whose epoch matches — its seed parts are the ones this epoch's
    // message
    // must carry. A parse failure on a single entry is skipped (never fatal to signing).
    Object json = getJson("/certificates");
    if (!(json instanceof java.util.List<?> list)) {
      return java.util.Optional.empty();
    }
    for (Object item : list) {
      try {
        MithrilCertificate cert = MithrilCertificate.fromJson(item);
        if (cert.epoch() == epoch) {
          return java.util.Optional.of(cert.protocolMessage());
        }
      } catch (RuntimeException skip) {
        // a malformed/other-shaped list entry — keep scanning for a usable one
      }
    }
    return java.util.Optional.empty();
  }

  // --- HTTP -----------------------------------------------------------------------------------

  private Object getJson(String path) throws IOException {
    HttpRequest req =
        HttpRequest.newBuilder(URI.create(base + path))
            .timeout(REQUEST_TIMEOUT)
            .header("Accept", "application/json")
            .GET()
            .build();
    HttpResponse<String> r = send(req);
    if (r.statusCode() != 200) {
      throw new IOException(
          "GET " + path + " -> HTTP " + r.statusCode() + " : " + snippet(r.body()));
    }
    if (r.body().length() > MAX_BODY) {
      throw new IOException("GET " + path + " response exceeds " + MAX_BODY + " bytes");
    }
    return DiagnosticsJson.parse(r.body());
  }

  private HttpResponse<String> post(String path, String jsonBody) throws IOException {
    HttpRequest req =
        HttpRequest.newBuilder(URI.create(base + path))
            .timeout(REQUEST_TIMEOUT)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
            .build();
    return send(req);
  }

  /**
   * BEAN-AR-20260818-31 — the body cap has to bound what is BUFFERED, not what has already been
   * buffered.
   *
   * <p>This class's javadoc says it "caps response bodies so a hostile aggregator cannot OOM the
   * node with an unbounded reply". The implementation used {@code BodyHandlers.ofString}, which
   * reads the entire response into memory, and only then compared its length to {@link #MAX_BODY} —
   * so by the time the cap was consulted the allocation it was meant to prevent had already
   * happened. Against a hostile aggregator the check could not fire before the damage.
   *
   * <p>{@code BodySubscribers.limiting} enforces the bound during delivery: the subscription is
   * cancelled and the exchange fails once the cap is exceeded, so the node never holds more than
   * {@code MAX_BODY} of a hostile reply. The post-hoc length check is kept as well — it is now
   * genuinely unreachable, which is the point.
   */
  private HttpResponse<String> send(HttpRequest req) throws IOException {
    try {
      return http.send(
          req,
          info ->
              HttpResponse.BodySubscribers.limiting(
                  HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8), MAX_BODY));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted calling " + req.uri(), e);
    }
  }

  private static String snippet(String body) {
    if (body == null) {
      return "(no body)";
    }
    return body.length() <= 512 ? body : body.substring(0, 512) + "…";
  }
}
