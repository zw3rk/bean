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
package com.zw3rk.bean.sentry.event;

/**
 * One immutable, timestamped observation a bean-sentry edge agent emits — the common envelope that
 * wraps a {@link SentryPayload} (lode/plan/bean-sentry-design.md §6).
 *
 * <p>Two clocks travel with every event: {@code observedAtUnixNanos} for cross-sensor comparison
 * (interpreted within {@code clockErrorBoundMicros}) and {@code observedAtMonotonicNanos} + {@code
 * eventSeq} for same-sensor ordering. {@code peerIdHmac} is an HMAC of the peer's address — never a
 * raw IP — so the wire carries no peer-identifying data by default (§8 privacy).
 *
 * @param schemaVersion wire schema version (bump on a breaking layout change)
 * @param eventId idempotency key (uuid string); the central side dedups on it
 * @param sensorId stable sensor identity
 * @param sensorBootId changes on every process start (so {@code eventSeq} gaps are detectable)
 * @param eventSeq per-sensor monotonic sequence number
 * @param observedAtUnixNanos wall-clock capture time (UTC nanos)
 * @param observedAtMonotonicNanos monotonic capture time (same-sensor ordering only)
 * @param clockErrorBoundMicros the sensor's estimated wall-clock error bound
 * @param connectionId per-connection id (groups events on one peer link)
 * @param peerIdHmac rotating HMAC of the peer address (never a raw IP)
 * @param peerHmacKeyId which daily HMAC key produced {@code peerIdHmac}
 * @param network the network tag (analytics partition key), e.g. "mainnet" / "preview" / "leios"
 * @param networkMagic the network's handshake magic (the protocol id)
 * @param captureProfile e.g. "light-body"
 * @param agentVersion the emitting agent's version
 * @param payload the observation body
 */
public record SentryEvent(
    int schemaVersion,
    String eventId,
    String sensorId,
    String sensorBootId,
    long eventSeq,
    long observedAtUnixNanos,
    long observedAtMonotonicNanos,
    long clockErrorBoundMicros,
    String connectionId,
    String peerIdHmac,
    String peerHmacKeyId,
    String network,
    long networkMagic,
    String captureProfile,
    String agentVersion,
    SentryPayload payload) {

  /** The current wire schema version (2: added {@code networkMagic}). */
  public static final int SCHEMA_VERSION = 2;

  public SentryEvent {
    if (payload == null) {
      throw new IllegalArgumentException("SentryEvent payload must not be null");
    }
  }

  /** The {@code event_kind} string, derived from the payload. */
  public String eventKind() {
    return payload.eventKind();
  }
}
