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

import java.util.HexFormat;

/**
 * A tiny, dependency-free JSON renderer for {@link SentryEvent} — one object per line for the local
 * uploader's {@code events.jsonl}. Byte arrays render as lower-case hex; the payload's
 * kind-specific fields nest under {@code "payload"}.
 */
public final class SentryEventJson {

  private SentryEventJson() {}

  public static String toJson(SentryEvent e) {
    StringBuilder b = new StringBuilder(256);
    b.append('{');
    firstNum(b, "schema_version", e.schemaVersion());
    str(b, "event_id", e.eventId());
    str(b, "sensor_id", e.sensorId());
    str(b, "sensor_boot_id", e.sensorBootId());
    num(b, "event_seq", e.eventSeq());
    str(b, "event_kind", e.eventKind());
    num(b, "observed_at_unix_nanos", e.observedAtUnixNanos());
    num(b, "observed_at_monotonic_nanos", e.observedAtMonotonicNanos());
    num(b, "clock_error_bound_micros", e.clockErrorBoundMicros());
    str(b, "connection_id", e.connectionId());
    str(b, "peer_id_hmac", e.peerIdHmac());
    str(b, "peer_hmac_key_id", e.peerHmacKeyId());
    str(b, "network", e.network());
    num(b, "network_magic", e.networkMagic());
    str(b, "capture_profile", e.captureProfile());
    str(b, "agent_version", e.agentVersion());
    b.append(",\"payload\":");
    payload(b, e.payload());
    b.append('}');
    return b.toString();
  }

  private static void payload(StringBuilder b, SentryPayload p) {
    b.append('{');
    switch (p) {
      case SentryPayload.TxIdSeen t -> {
        firstHex(b, "tx_id", t.txId());
        num(b, "tx_size_bytes", t.txSizeBytes());
        str(b, "source_protocol", t.sourceProtocol());
        bool(b, "body_requested", t.bodyRequested());
      }
      case SentryPayload.TxBodySeen t -> {
        firstHex(b, "tx_id", t.txId());
        hex(b, "tx_cbor_sha256", t.txCborSha256());
        num(b, "tx_size_bytes", t.txSizeBytes());
        str(b, "hash_verified", t.hashVerified().name());
        str(b, "raw_object_key", t.rawObjectKey());
        str(b, "decode_status", t.decodeStatus());
      }
      case SentryPayload.BlockHeaderSeen h -> {
        firstHex(b, "block_hash", h.blockHash());
        hex(b, "prev_hash", h.prevHash());
        num(b, "slot_no", h.slotNo());
        num(b, "block_no", h.blockNo());
        hex(b, "body_hash", h.bodyHash());
        hex(b, "issuer_vkey_hash", h.issuerVkeyHash());
        num(b, "block_body_size", h.bodySize()); // → fullness; 0 for sensors that predate the field
        // Task #69: protocol_major/minor from header_body[9]=[major,minor]. Used to attribute blocks
        // to node implementations: minor 0=cardano-node, 67=bean, 69=dingo. Both 0 for old sensors
        // (those predating #69); the backfill (#70) will populate historical events.
        num(b, "protocol_major", h.protocolMajor());
        num(b, "protocol_minor", h.protocolMinor());
      }
      case SentryPayload.BlockBodySeen h -> {
        firstHex(b, "block_hash", h.blockHash());
        hex(b, "block_cbor_sha256", h.blockCborSha256());
        num(b, "slot_no", h.slotNo());
        num(b, "block_no", h.blockNo());
        num(b, "tx_count", h.txCount());
        str(b, "raw_object_key", h.rawObjectKey());
        str(b, "body_hash_verified", h.bodyHashVerified().name());
      }
      case SentryPayload.ChainRollback c -> {
        firstHex(b, "rollback_to_hash", c.rollbackToHash());
        num(b, "rollback_to_slot", c.rollbackToSlot());
        hex(b, "previous_tip_hash", c.previousTipHash());
        num(b, "previous_tip_slot", c.previousTipSlot());
      }
      case SentryPayload.PeerEvent pe -> {
        b.append("\"peer_event_kind\":").append(quote(pe.peerEventKind()));
        str(b, "direction", pe.direction());
        str(b, "negotiated_version", pe.negotiatedVersion());
        num(b, "bytes_in", pe.bytesIn());
        num(b, "bytes_out", pe.bytesOut());
        str(b, "close_reason", pe.closeReason());
        // Coarse, privacy-safe geo/ASN labels (Workstream B) — snake_case keys match the
        // sentry.peer_dim ClickHouse columns. Defaulted (0/"") on non-handshake peer events.
        num(b, "peer_asn", pe.peerAsn());
        str(b, "peer_asn_org", pe.peerAsnOrg());
        str(b, "peer_country", pe.peerCountry());
        str(b, "sensor_region", pe.sensorRegion());
      }
      case SentryPayload.SensorHealth h -> {
        b.append("\"active_peer_count\":").append(h.activePeerCount());
        num(b, "tx_ids_seen_1m", h.txIdsSeen1m());
        num(b, "tx_bodies_seen_1m", h.txBodiesSeen1m());
        num(b, "headers_seen_1m", h.headersSeen1m());
        num(b, "block_bodies_seen_1m", h.blockBodiesSeen1m());
        num(b, "spool_bytes_used", h.spoolBytesUsed());
        num(b, "spool_max_bytes", h.spoolMaxBytes());
        num(b, "upload_lag_events", h.uploadLagEvents());
        num(b, "ntp_offset_micros", h.ntpOffsetMicros());
        num(b, "ntp_error_bound_micros", h.ntpErrorBoundMicros());
      }
    }
    b.append('}');
  }

  // First field of an object (no leading comma); the rest use the comma-prefixed helpers.
  private static void firstHex(StringBuilder b, String key, byte[] v) {
    b.append('"').append(key).append("\":").append(quote(HexFormat.of().formatHex(v)));
  }

  private static void firstNum(StringBuilder b, String key, long v) {
    b.append('"').append(key).append("\":").append(v);
  }

  private static void str(StringBuilder b, String key, String v) {
    b.append(",\"").append(key).append("\":").append(quote(v));
  }

  private static void hex(StringBuilder b, String key, byte[] v) {
    b.append(",\"").append(key).append("\":").append(quote(HexFormat.of().formatHex(v)));
  }

  private static void num(StringBuilder b, String key, long v) {
    b.append(",\"").append(key).append("\":").append(v);
  }

  private static void bool(StringBuilder b, String key, boolean v) {
    b.append(",\"").append(key).append("\":").append(v);
  }

  private static String quote(String s) {
    StringBuilder b = new StringBuilder(s.length() + 2);
    b.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20) {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
        }
      }
    }
    return b.append('"').toString();
  }
}
