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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Request;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Response;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Transport;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;

/**
 * Shared machinery for the HTTP-backed oracles: hash normalization, the bounded-retry / fail-soft
 * request loop, and the {@link Response} → {@link AdoptionStatus} funnel. Subclasses supply only
 * the two backend-specific pieces: how to build the request ({@link #buildRequest}) and how to read
 * an authoritative body ({@link #interpret}). Every path is exception-safe — anything that is not
 * an unambiguous, well-formed answer resolves to {@link AdoptionStatus#UNKNOWN}.
 */
abstract class HttpAdoptionOracle implements ForgeAdoptionOracle {

  private final Transport transport;
  private final int attempts;
  private final Duration backoff;

  HttpAdoptionOracle(Transport transport, int attempts, Duration backoff) {
    this.transport = transport;
    this.attempts = Math.max(1, attempts);
    this.backoff = backoff == null || backoff.isNegative() ? Duration.ZERO : backoff;
  }

  @Override
  public final AdoptionStatus verdict(long blockNo, String forgedHashHex) {
    String hash = normalizeHash(forgedHashHex);
    if (hash == null) {
      return AdoptionStatus.UNKNOWN; // no hash to match against — cannot decide
    }
    Request request;
    try {
      request = buildRequest(blockNo, hash);
    } catch (RuntimeException e) {
      return AdoptionStatus.UNKNOWN;
    }
    Optional<Response> resp = execute(request);
    if (resp.isEmpty()) {
      return AdoptionStatus.UNKNOWN; // all attempts errored — transient, not an orphan
    }
    Response r = resp.get();
    if (r.statusCode() != 200 || r.body() == null || r.body().isBlank()) {
      return AdoptionStatus.UNKNOWN; // 4xx/5xx/429/empty — not an authoritative answer
    }
    try {
      return interpret(r.body(), hash);
    } catch (RuntimeException e) {
      return AdoptionStatus.UNKNOWN; // malformed body — never guess ORPHANED
    }
  }

  /** Build the backend request for a forged block hash (already normalized to lowercase hex). */
  abstract Request buildRequest(long blockNo, String hash);

  /**
   * Interpret a well-formed 200 body: {@link AdoptionStatus#ADOPTED} if the chain confirms the
   * block, {@link AdoptionStatus#ORPHANED} if it authoritatively does not, {@link
   * AdoptionStatus#UNKNOWN} if the body is malformed / cannot be trusted.
   */
  abstract AdoptionStatus interpret(String body, String hash);

  /**
   * Send the request with a bounded retry budget, sleeping {@code backoff} between attempts.
   * Retries cover both thrown transport failures and retryable status codes (5xx / 429). Returns
   * the last {@link Response} seen (even a retryable one, so {@link #verdict} maps it to UNKNOWN),
   * or empty if every attempt threw.
   */
  private Optional<Response> execute(Request request) {
    Response last = null;
    for (int attempt = 0; attempt < attempts; attempt++) {
      if (attempt > 0) {
        sleepBackoff();
      }
      try {
        Response r = transport.send(request);
        last = r;
        if (r == null || isRetryable(r.statusCode())) {
          continue; // retry a transient server/rate-limit status
        }
        return Optional.of(r); // a definitive (2xx/4xx-non-429) status — stop
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return Optional.empty(); // do not keep retrying through an interrupt
      } catch (Exception e) {
        last = null; // a thrown failure carries no usable response
      }
    }
    return Optional.ofNullable(last);
  }

  /** 429 (rate-limit) and 5xx are transient — worth a retry; everything else is definitive. */
  private static boolean isRetryable(int statusCode) {
    return statusCode == 429 || statusCode >= 500;
  }

  private void sleepBackoff() {
    if (backoff.isZero()) {
      return;
    }
    try {
      Thread.sleep(backoff.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Normalize a caller-supplied hash to bare lowercase hex: trims, drops a {@code 0x} prefix, and
   * requires an even-length, non-empty run of hex digits. Returns {@code null} for {@code
   * null}/blank/non-hex input so {@link #verdict} can fail soft.
   */
  static String normalizeHash(String forgedHashHex) {
    if (forgedHashHex == null) {
      return null;
    }
    String h = forgedHashHex.trim();
    if (h.startsWith("0x") || h.startsWith("0X")) {
      h = h.substring(2);
    }
    if (h.isEmpty() || (h.length() & 1) == 1) {
      return null;
    }
    for (int i = 0; i < h.length(); i++) {
      char c = h.charAt(i);
      boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
      if (!hex) {
        return null;
      }
    }
    return h.toLowerCase(Locale.ROOT);
  }
}
