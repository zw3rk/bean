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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.sentry.event.SentryPayload.VerifyStatus;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Round-trip (positive) and malformed-input (negative) tests for the sentry event CBOR codec. */
final class SentryEventCodecTest {

  private static byte[] hash(int b, int n) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static SentryEvent env(SentryPayload payload) {
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "01J-event-uuid",
        "fra-light-02",
        "01J-boot",
        9_918_273L,
        1_780_000_000_000_000_000L,
        991_827_362_100L,
        250L,
        "01J-conn",
        "hmac-abc",
        "2026-06-19",
        "preview",
        2L,
        "light-body",
        "bean-sentry/0.1",
        payload);
  }

  /** encode→decode→encode must be byte-identical (record equals can't compare byte[] arrays). */
  private static void assertRoundTrips(SentryEvent e) {
    byte[] bytes = SentryEventCodec.encode(e);
    SentryEvent decoded = SentryEventCodec.decode(bytes);
    assertArrayEquals(bytes, SentryEventCodec.encode(decoded), "round-trip not byte-identical");
    assertEquals(e.payload().kind(), decoded.payload().kind());
    assertEquals(e.eventKind(), decoded.eventKind());
    assertEquals(e.eventSeq(), decoded.eventSeq());
    assertEquals(e.sensorId(), decoded.sensorId());
  }

  @Test
  void txIdSeenRoundTrips() {
    assertRoundTrips(
        env(new SentryPayload.TxIdSeen(hash(0xAB, 32), 1440, "n2n_tx_submission", true)));
  }

  @Test
  void txBodySeenRoundTrips() {
    SentryEvent e =
        env(
            new SentryPayload.TxBodySeen(
                hash(0x11, 32), hash(0x22, 32), 1440, VerifyStatus.UNKNOWN, "tx/aa.cbor", "ok"));
    assertRoundTrips(e);
    SentryPayload.TxBodySeen p =
        (SentryPayload.TxBodySeen) SentryEventCodec.decode(SentryEventCodec.encode(e)).payload();
    assertArrayEquals(hash(0x11, 32), p.txId());
    assertEquals(VerifyStatus.UNKNOWN, p.hashVerified());
  }

  @Test
  void blockHeaderSeenRoundTrips() {
    assertRoundTrips(
        env(
            new SentryPayload.BlockHeaderSeen(
                hash(1, 32), hash(2, 32), 123456789L, 9876543L, hash(3, 32), hash(4, 28), 54321L,
                10, 0)));
  }

  /** Protocol-version fields survive encode → decode (task #69: node-impl fingerprinting). */
  @Test
  void blockHeaderSeenWithProtocolVersionRoundTrips() {
    SentryEvent e =
        env(
            new SentryPayload.BlockHeaderSeen(
                hash(1, 32), hash(2, 32), 115_652_992L, 4_413_248L, hash(3, 32), hash(4, 28),
                16427L, 9, 67 /* bean */));
    assertRoundTrips(e);
    SentryPayload.BlockHeaderSeen p =
        (SentryPayload.BlockHeaderSeen) SentryEventCodec.decode(SentryEventCodec.encode(e)).payload();
    assertEquals(9, p.protocolMajor());
    assertEquals(67, p.protocolMinor());
  }

  /**
   * Version-tolerant backward compat: a bytes stream from an OLD sensor (arity 8, no protocol
   * version) must decode with protocolMajor/Minor defaulted to 0. Task #69 is a forward-only
   * enrichment — historical events remain protocol_major=0, protocol_minor=0 until the backfill
   * (#70) lands.
   */
  @Test
  void oldArity8BlockHeaderSeenDecodesWithDefaultedProtocolVersion() {
    var w = new com.zw3rk.bean.cbor.CborWriter();
    w.writeArrayHeader(16); // envelope: 15 scalars + payload
    w.writeUInt(SentryEvent.SCHEMA_VERSION);
    w.writeText("e");
    w.writeText("s");
    w.writeText("b");
    w.writeUInt(1);
    w.writeUInt(1);
    w.writeUInt(1);
    w.writeUInt(0);
    w.writeText("c");
    w.writeText("h");
    w.writeText("k");
    w.writeText("preview");
    w.writeUInt(2);
    w.writeText("light-body");
    w.writeText("bean-sentry/0.1");
    // Historical arity-8 block_header_seen: kind=2 + 7 fields (no protocol_major / protocol_minor).
    w.writeArrayHeader(8);
    w.writeUInt(2); // kind
    w.writeBytes(hash(1, 32)); // blockHash
    w.writeBytes(hash(2, 32)); // prevHash
    w.writeUInt(123456789L); // slotNo
    w.writeUInt(9876543L);   // blockNo
    w.writeBytes(hash(3, 32)); // bodyHash
    w.writeBytes(hash(4, 28)); // issuerVkeyHash
    w.writeUInt(54321L);     // bodySize
    byte[] oldBytes = w.toByteArray();

    SentryEvent decoded = SentryEventCodec.decode(oldBytes);
    SentryPayload.BlockHeaderSeen p = (SentryPayload.BlockHeaderSeen) decoded.payload();
    assertEquals(54321L, p.bodySize(), "bodySize still decoded from the 8th slot");
    assertEquals(0, p.protocolMajor(), "protocolMajor defaults to 0 for old sensors");
    assertEquals(0, p.protocolMinor(), "protocolMinor defaults to 0 for old sensors");
  }

  @Test
  void blockBodySeenRoundTrips() {
    assertRoundTrips(
        env(
            new SentryPayload.BlockBodySeen(
                hash(5, 32),
                hash(6, 32),
                123456789L,
                9876543L,
                42,
                "block/cc.cbor",
                VerifyStatus.OK)));
  }

  @Test
  void chainRollbackRoundTrips() {
    assertRoundTrips(
        env(new SentryPayload.ChainRollback(hash(7, 32), 123456700L, hash(8, 32), 123456789L)));
  }

  @Test
  void peerEventRoundTrips() {
    assertRoundTrips(
        env(new SentryPayload.PeerEvent("peer_handshake_complete", "outbound", "14", 0, 0, "")));
  }

  /** A 6-arg PeerEvent defaults the 4 geo/region fields (0/""/""/"") and round-trips. */
  @Test
  void peerEventLegacySixArgDefaultsGeoFields() {
    SentryPayload.PeerEvent pe =
        new SentryPayload.PeerEvent("peer_handshake_complete", "outbound", "14", 1, 2, "");
    assertEquals(0L, pe.peerAsn());
    assertEquals("", pe.peerAsnOrg());
    assertEquals("", pe.peerCountry());
    assertEquals("", pe.sensorRegion());
    SentryEvent e = env(pe);
    assertRoundTrips(e);
    SentryPayload.PeerEvent decoded =
        (SentryPayload.PeerEvent) SentryEventCodec.decode(SentryEventCodec.encode(e)).payload();
    assertEquals(0L, decoded.peerAsn());
    assertEquals("", decoded.peerCountry());
  }

  /** A geo-enriched (10-field) PeerEvent preserves its ASN/org/country/region across the codec. */
  @Test
  void peerEventGeoEnrichedRoundTripsAndPreservesLabels() {
    SentryEvent e =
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
                "fra"));
    assertRoundTrips(e);
    SentryPayload.PeerEvent p =
        (SentryPayload.PeerEvent) SentryEventCodec.decode(SentryEventCodec.encode(e)).payload();
    assertEquals(24940L, p.peerAsn());
    assertEquals("Hetzner Online GmbH", p.peerAsnOrg());
    assertEquals("DE", p.peerCountry());
    assertEquals("fra", p.sensorRegion());
  }

  /**
   * Append-only / version-tolerant: bytes written by an OLD (arity-7) sensor must still decode on a
   * NEW ingest, defaulting the 4 geo fields. We hand-encode the historical 7-element PeerEvent.
   */
  @Test
  void oldArity7PeerEventDecodesWithDefaultedGeoFields() {
    var w = new com.zw3rk.bean.cbor.CborWriter();
    w.writeArrayHeader(16); // envelope: 15 scalars + payload
    w.writeUInt(SentryEvent.SCHEMA_VERSION);
    w.writeText("e"); // eventId
    w.writeText("s"); // sensorId
    w.writeText("b"); // sensorBootId
    w.writeUInt(1); // eventSeq
    w.writeUInt(1); // unix
    w.writeUInt(1); // mono
    w.writeUInt(0); // clockErr
    w.writeText("c"); // connectionId
    w.writeText("h"); // peerIdHmac
    w.writeText("k"); // peerHmacKeyId
    w.writeText("preview"); // network
    w.writeUInt(2); // networkMagic
    w.writeText("light-body"); // captureProfile
    w.writeText("bean-sentry/0.1"); // agentVersion
    // The historical 7-element peer-event payload (kind 5 + 6 fields, NO geo).
    w.writeArrayHeader(7);
    w.writeUInt(5); // kind
    w.writeText("peer_handshake_complete");
    w.writeText("outbound");
    w.writeText("14");
    w.writeUInt(0); // bytesIn
    w.writeUInt(0); // bytesOut
    w.writeText(""); // closeReason
    byte[] oldBytes = w.toByteArray();

    SentryEvent decoded = SentryEventCodec.decode(oldBytes); // must not throw
    SentryPayload.PeerEvent p = (SentryPayload.PeerEvent) decoded.payload();
    assertEquals("peer_handshake_complete", p.peerEventKind());
    assertEquals(0L, p.peerAsn());
    assertEquals("", p.peerAsnOrg());
    assertEquals("", p.peerCountry());
    assertEquals("", p.sensorRegion());
  }

  @Test
  void sensorHealthRoundTripsWithNegativeNtpOffset() {
    // NTP offset is signed; assert it survives the int (not uint) path.
    SentryEvent e =
        env(
            new SentryPayload.SensorHealth(
                8, 100, 40, 12, 3, 1_000_000, 8_000_000_000L, 0, -37, 120));
    assertRoundTrips(e);
    SentryPayload.SensorHealth h =
        (SentryPayload.SensorHealth) SentryEventCodec.decode(SentryEventCodec.encode(e)).payload();
    assertEquals(-37, h.ntpOffsetMicros());
  }

  // ── negative ──────────────────────────────────────────────────────────────

  @Test
  void truncatedBytesThrow() {
    byte[] bytes =
        SentryEventCodec.encode(env(new SentryPayload.TxIdSeen(hash(1, 32), 10, "x", false)));
    byte[] truncated = Arrays.copyOf(bytes, bytes.length / 2);
    assertThrows(RuntimeException.class, () -> SentryEventCodec.decode(truncated));
  }

  @Test
  void emptyInputThrows() {
    assertThrows(RuntimeException.class, () -> SentryEventCodec.decode(new byte[0]));
  }

  @Test
  void wrongEnvelopeArityThrows() {
    // A 2-element top-level array is not a valid envelope.
    byte[] bad =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(2)
            .toByteArray();
    assertThrows(IllegalArgumentException.class, () -> SentryEventCodec.decode(bad));
  }

  @Test
  void unknownPayloadKindThrows() {
    // A well-formed envelope (15 scalar fields then payload) whose payload kind is 99.
    var w2 = new com.zw3rk.bean.cbor.CborWriter();
    w2.writeArrayHeader(16);
    w2.writeUInt(1); // schemaVersion
    w2.writeText("e"); // eventId
    w2.writeText("s"); // sensorId
    w2.writeText("b"); // sensorBootId
    w2.writeUInt(1); // eventSeq
    w2.writeUInt(1); // unix
    w2.writeUInt(1); // mono
    w2.writeUInt(0); // clockErr
    w2.writeText("c"); // connectionId
    w2.writeText("h"); // peerIdHmac
    w2.writeText("k"); // peerHmacKeyId
    w2.writeText("n"); // network
    w2.writeUInt(2); // networkMagic
    w2.writeText("p"); // captureProfile
    w2.writeText("v"); // agentVersion
    w2.writeArrayHeader(2).writeUInt(99).writeUInt(0); // payload [99, 0]
    byte[] bad = w2.toByteArray();
    assertThrows(IllegalArgumentException.class, () -> SentryEventCodec.decode(bad));
  }
}
