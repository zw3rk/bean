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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * JSON rendering of the geo-enriched {@link SentryPayload.PeerEvent} (Workstream B). The snake_case
 * keys must match the {@code sentry.peer_dim} ClickHouse columns exactly.
 */
final class SentryEventJsonTest {

  private static SentryEvent env(SentryPayload payload) {
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "evt",
        "fra-light-02",
        "boot",
        1L,
        1_780_000_000_000_000_000L,
        1L,
        0L,
        "conn",
        "hmac-abc",
        "2026-06-22",
        "preview",
        2L,
        "light-body",
        "bean-sentry/0.1",
        payload);
  }

  @Test
  void rendersWellFormedJsonWithoutLeadingComma() {
    // Regression: the first field (schema_version) used the comma-prefixed `num` helper, emitting
    // `{,"schema_version":…` — invalid JSON that ClickHouse's JSONEachRow rejected on load
    // (CANNOT_PARSE_INPUT_ASSERTION_FAILED), so events.jsonl never reached the analytics store.
    String json =
        SentryEventJson.toJson(
            env(new SentryPayload.PeerEvent("peer_handshake_complete", "outbound", "", 0, 0, "")));
    assertTrue(json.startsWith("{\"schema_version\":"), json);
    assertFalse(json.startsWith("{,"), "stray leading comma: " + json);
    assertFalse(json.contains("{,"), json);
    assertFalse(json.contains(",,"), json);
    assertTrue(json.endsWith("}"), json);
  }

  @Test
  void peerEventRendersGeoFieldsAsSnakeCase() {
    String json =
        SentryEventJson.toJson(
            env(
                new SentryPayload.PeerEvent(
                    "peer_handshake_complete",
                    "outbound",
                    "14",
                    0,
                    0,
                    "peer-sharing=enabled",
                    24940L,
                    "Hetzner Online GmbH",
                    "DE",
                    "fra")));
    assertTrue(json.contains("\"peer_asn\":24940"), json);
    assertTrue(json.contains("\"peer_asn_org\":\"Hetzner Online GmbH\""), json);
    assertTrue(json.contains("\"peer_country\":\"DE\""), json);
    assertTrue(json.contains("\"sensor_region\":\"fra\""), json);
  }

  @Test
  void legacyPeerEventRendersDefaultedGeoFields() {
    String json =
        SentryEventJson.toJson(
            env(new SentryPayload.PeerEvent("peer_disconnected", "outbound", "", 0, 0, "reset")));
    assertTrue(json.contains("\"peer_asn\":0"), json);
    assertTrue(json.contains("\"peer_asn_org\":\"\""), json);
    assertTrue(json.contains("\"peer_country\":\"\""), json);
    assertTrue(json.contains("\"sensor_region\":\"\""), json);
    // Privacy: the rendered event must never carry a raw IP / hostname key.
    assertFalse(json.contains("\"host\""), json);
    assertFalse(json.contains("\"ip\""), json);
  }

  @Test
  void blockHeaderSeenRendersBlockBodySize() {
    // block_body_size feeds the observatory's per-block fullness; the snake_case key must match the
    // sentry.block_header_seen view's JSONExtract.
    String json =
        SentryEventJson.toJson(
            env(
                new SentryPayload.BlockHeaderSeen(
                    new byte[32], new byte[32], 115_652_992L, 4_413_248L, new byte[32], new byte[28],
                    16427L, 10, 0)));
    assertTrue(json.contains("\"block_body_size\":16427"), json);
    assertTrue(json.contains("\"slot_no\":115652992"), json);
  }

  /**
   * Protocol-version fields must appear in the JSON payload so the sentry.block_header_seen view's
   * JSONExtractUInt('protocol_major') / JSONExtractUInt('protocol_minor') can resolve them (task #69:
   * node-impl fingerprinting). Minor 67=bean, 0=cardano-node, 69=dingo.
   */
  @Test
  void blockHeaderSeenRendersProtocolVersionFields() {
    String json =
        SentryEventJson.toJson(
            env(
                new SentryPayload.BlockHeaderSeen(
                    new byte[32], new byte[32], 115_652_992L, 4_413_248L, new byte[32], new byte[28],
                    16427L, 9, 67)));
    assertTrue(json.contains("\"protocol_major\":9"), json);
    assertTrue(json.contains("\"protocol_minor\":67"), json);
  }
}
