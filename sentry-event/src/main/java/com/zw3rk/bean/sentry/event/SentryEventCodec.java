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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.sentry.event.SentryPayload.VerifyStatus;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Definite-length CBOR codec for {@link SentryEvent} and its {@link SentryPayload} variants
 * (lode/plan/bean-sentry-design.md §6). The envelope is a 15-element array (14 scalar fields then
 * the payload); each payload is a {@code [kind, …fields]} array whose leading discriminator pins
 * the layout. Self-describing and stable: the central pipeline decodes the same bytes.
 *
 * <p>Decoding is strict on the wire shape (a malformed envelope throws), which is correct here —
 * the spool's own per-record checksum gates whether bytes ever reach {@link #decode}. This is
 * distinct from the capture path's decode-tolerance, which concerns untrusted <em>Cardano</em>
 * tx/block bytes (those are spooled raw, never decoded at the edge).
 */
public final class SentryEventCodec {

  private SentryEventCodec() {}

  /** Number of leading scalar fields before the payload in the envelope array. */
  private static final int ENVELOPE_SCALARS = 15;

  public static byte[] encode(SentryEvent e) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(ENVELOPE_SCALARS + 1);
    w.writeUInt(e.schemaVersion());
    w.writeText(e.eventId());
    w.writeText(e.sensorId());
    w.writeText(e.sensorBootId());
    w.writeUInt(e.eventSeq());
    w.writeUInt(e.observedAtUnixNanos());
    w.writeUInt(e.observedAtMonotonicNanos());
    w.writeUInt(e.clockErrorBoundMicros());
    w.writeText(e.connectionId());
    w.writeText(e.peerIdHmac());
    w.writeText(e.peerHmacKeyId());
    w.writeText(e.network());
    w.writeUInt(e.networkMagic());
    w.writeText(e.captureProfile());
    w.writeText(e.agentVersion());
    encodePayload(w, e.payload());
    return w.toByteArray();
  }

  public static SentryEvent decode(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    long n = r.readArrayHeader();
    if (n != ENVELOPE_SCALARS + 1) {
      throw new IllegalArgumentException(
          "SentryEvent: expected " + (ENVELOPE_SCALARS + 1) + " elements, got " + n);
    }
    int schemaVersion = (int) r.readUInt();
    String eventId = r.readTextString();
    String sensorId = r.readTextString();
    String sensorBootId = r.readTextString();
    long eventSeq = r.readUInt();
    long observedAtUnixNanos = r.readUInt();
    long observedAtMonotonicNanos = r.readUInt();
    long clockErrorBoundMicros = r.readUInt();
    String connectionId = r.readTextString();
    String peerIdHmac = r.readTextString();
    String peerHmacKeyId = r.readTextString();
    String network = r.readTextString();
    long networkMagic = r.readUInt();
    String captureProfile = r.readTextString();
    String agentVersion = r.readTextString();
    SentryPayload payload = decodePayload(r);
    return new SentryEvent(
        schemaVersion,
        eventId,
        sensorId,
        sensorBootId,
        eventSeq,
        observedAtUnixNanos,
        observedAtMonotonicNanos,
        clockErrorBoundMicros,
        connectionId,
        peerIdHmac,
        peerHmacKeyId,
        network,
        networkMagic,
        captureProfile,
        agentVersion,
        payload);
  }

  // ── payloads ────────────────────────────────────────────────────────────────

  private static void encodePayload(CborWriter w, SentryPayload p) {
    switch (p) {
      case SentryPayload.TxIdSeen t -> {
        w.writeArrayHeader(5);
        w.writeUInt(t.kind());
        w.writeBytes(t.txId());
        w.writeUInt(t.txSizeBytes());
        w.writeText(t.sourceProtocol());
        w.writeBool(t.bodyRequested());
      }
      case SentryPayload.TxBodySeen t -> {
        w.writeArrayHeader(7);
        w.writeUInt(t.kind());
        w.writeBytes(t.txId());
        w.writeBytes(t.txCborSha256());
        w.writeUInt(t.txSizeBytes());
        w.writeUInt(t.hashVerified().wire());
        w.writeText(t.rawObjectKey());
        w.writeText(t.decodeStatus());
      }
      case SentryPayload.BlockHeaderSeen b -> {
        // Append-only (no SCHEMA_VERSION bump): arity 7 → 8 (bodySize) → 10 (protocolMajor,
        // protocolMinor). Old arity-8 readers drop the two trailing fields silently. Old arity-7
        // readers are incompatible with arity-8 too — the ingest-before-edges rollout discipline
        // covers both steps. Task #69: protocolMinor is the node-impl fingerprint (0=cardano-node,
        // 67=bean, 69=dingo).
        w.writeArrayHeader(10);
        w.writeUInt(b.kind());
        w.writeBytes(b.blockHash());
        w.writeBytes(b.prevHash());
        w.writeUInt(b.slotNo());
        w.writeUInt(b.blockNo());
        w.writeBytes(b.bodyHash());
        w.writeBytes(b.issuerVkeyHash());
        w.writeUInt(b.bodySize());
        w.writeUInt(b.protocolMajor());
        w.writeUInt(b.protocolMinor());
      }
      case SentryPayload.BlockBodySeen b -> {
        w.writeArrayHeader(8);
        w.writeUInt(b.kind());
        w.writeBytes(b.blockHash());
        w.writeBytes(b.blockCborSha256());
        w.writeUInt(b.slotNo());
        w.writeUInt(b.blockNo());
        w.writeUInt(b.txCount());
        w.writeText(b.rawObjectKey());
        w.writeUInt(b.bodyHashVerified().wire());
      }
      case SentryPayload.ChainRollback c -> {
        w.writeArrayHeader(5);
        w.writeUInt(c.kind());
        w.writeBytes(c.rollbackToHash());
        w.writeUInt(c.rollbackToSlot());
        w.writeBytes(c.previousTipHash());
        w.writeUInt(c.previousTipSlot());
      }
      case SentryPayload.PeerEvent pe -> {
        // Append-only: the 4 trailing geo/region fields (Workstream B) extend the historical 7-elem
        // layout to 11. No SCHEMA_VERSION bump — decode reads the array arity, so an old arity-7
        // sensor and a new arity-11 sensor both decode against the same ingest (the new fields
        // default when absent). See decodePayload case 5.
        w.writeArrayHeader(11);
        w.writeUInt(pe.kind());
        w.writeText(pe.peerEventKind());
        w.writeText(pe.direction());
        w.writeText(pe.negotiatedVersion());
        w.writeUInt(pe.bytesIn());
        w.writeUInt(pe.bytesOut());
        w.writeText(pe.closeReason());
        w.writeUInt(pe.peerAsn());
        w.writeText(pe.peerAsnOrg());
        w.writeText(pe.peerCountry());
        w.writeText(pe.sensorRegion());
      }
      case SentryPayload.SensorHealth h -> {
        w.writeArrayHeader(11);
        w.writeUInt(h.kind());
        w.writeUInt(h.activePeerCount());
        w.writeUInt(h.txIdsSeen1m());
        w.writeUInt(h.txBodiesSeen1m());
        w.writeUInt(h.headersSeen1m());
        w.writeUInt(h.blockBodiesSeen1m());
        w.writeUInt(h.spoolBytesUsed());
        w.writeUInt(h.spoolMaxBytes());
        w.writeUInt(h.uploadLagEvents());
        w.writeInt(h.ntpOffsetMicros()); // signed: NTP offset may be negative
        w.writeUInt(h.ntpErrorBoundMicros());
      }
    }
  }

  private static SentryPayload decodePayload(CborReader r) {
    long arity = r.readArrayHeader();
    int kind = (int) r.readUInt();
    return switch (kind) {
      case 0 -> {
        requireArity(arity, 5, "tx_id_seen");
        yield new SentryPayload.TxIdSeen(bytes(r), r.readUInt(), r.readTextString(), r.readBool());
      }
      case 1 -> {
        requireArity(arity, 7, "tx_body_seen");
        yield new SentryPayload.TxBodySeen(
            bytes(r),
            bytes(r),
            r.readUInt(),
            VerifyStatus.fromWire(r.readUInt()),
            r.readTextString(),
            r.readTextString());
      }
      case 2 -> {
        // Append-only (version-tolerant): arity 7 (historical) → 8 (+bodySize) → 10 (+protocolMajor,
        // +protocolMinor). Read each field only when the array is long enough, so an old arity-7 or
        // arity-8 event decodes cleanly with later fields defaulted to 0. Task #69: protocolMinor is
        // the node-implementation fingerprint (0=cardano-node, 67=bean, 69=dingo).
        requireMinArity(arity, 7, "block_header_seen");
        byte[] blockHash = bytes(r);
        byte[] prevHash = bytes(r);
        long slotNo = r.readUInt();
        long blockNo = r.readUInt();
        byte[] bodyHash = bytes(r);
        byte[] issuerVkeyHash = bytes(r);
        long bodySize = arity >= 8 ? r.readUInt() : 0L;
        // protocolMajor / protocolMinor are always appended together (they are a natural [major,minor]
        // pair from the header_body); read both when arity >= 10, else default to 0 (old sensor).
        int protocolMajor = 0;
        int protocolMinor = 0;
        if (arity >= 10) {
          protocolMajor = (int) r.readUInt();
          protocolMinor = (int) r.readUInt();
        }
        yield new SentryPayload.BlockHeaderSeen(
            blockHash, prevHash, slotNo, blockNo, bodyHash, issuerVkeyHash, bodySize,
            protocolMajor, protocolMinor);
      }
      case 3 -> {
        requireArity(arity, 8, "block_body_seen");
        yield new SentryPayload.BlockBodySeen(
            bytes(r),
            bytes(r),
            r.readUInt(),
            r.readUInt(),
            r.readUInt(),
            r.readTextString(),
            VerifyStatus.fromWire(r.readUInt()));
      }
      case 4 -> {
        requireArity(arity, 5, "peer_chain_rollback");
        yield new SentryPayload.ChainRollback(bytes(r), r.readUInt(), bytes(r), r.readUInt());
      }
      case 5 -> {
        // Version-tolerant (append-only, no SCHEMA_VERSION bump): the historical layout is 7 elems
        // (kind + 6 fields); the geo/region enrichment (Workstream B) appends 4 → arity 11. Read
        // the
        // shared head, then read the 4 geo fields only when the array actually carries them, so an
        // old arity-7 event decodes with the geo fields defaulted.
        requireMinArity(arity, 7, "peer_event");
        String peerEventKind = r.readTextString();
        String direction = r.readTextString();
        String negotiatedVersion = r.readTextString();
        long bytesIn = r.readUInt();
        long bytesOut = r.readUInt();
        String closeReason = r.readTextString();
        long peerAsn = 0L;
        String peerAsnOrg = "";
        String peerCountry = "";
        String sensorRegion = "";
        // The 4 geo fields were appended together (7 → 11), so they are read all-or-nothing. If a
        // future revision appends fields incrementally (e.g. arity 9), read each guarded by its own
        // position (arity >= 8/9/10/11) instead — a single >= 11 gate would default the present
        // ones.
        // An arity > 11 (a still-newer sensor) is fine: the payload is the envelope's last element,
        // so the unread tail is simply ignored (the append-only contract: old readers drop new
        // trailing fields).
        if (arity >= 11) {
          peerAsn = r.readUInt();
          peerAsnOrg = r.readTextString();
          peerCountry = r.readTextString();
          sensorRegion = r.readTextString();
        }
        yield new SentryPayload.PeerEvent(
            peerEventKind,
            direction,
            negotiatedVersion,
            bytesIn,
            bytesOut,
            closeReason,
            peerAsn,
            peerAsnOrg,
            peerCountry,
            sensorRegion);
      }
      case 6 -> {
        requireArity(arity, 11, "sensor_health");
        yield new SentryPayload.SensorHealth(
            r.readUInt(),
            r.readUInt(),
            r.readUInt(),
            r.readUInt(),
            r.readUInt(),
            r.readUInt(),
            r.readUInt(),
            r.readUInt(),
            r.readInt(),
            r.readUInt());
      }
      default -> throw new IllegalArgumentException("unknown SentryPayload kind " + kind);
    };
  }

  private static void requireArity(long actual, int expected, String what) {
    if (actual != expected) {
      throw new IllegalArgumentException(what + ": expected arity " + expected + ", got " + actual);
    }
  }

  /**
   * Assert a payload array carries <em>at least</em> {@code minExpected} elements. Used by
   * append-only (version-tolerant) payloads where a newer sensor may add trailing fields: the
   * decoder reads the shared head and any present extensions, so a longer array is valid and a
   * shorter (truncated) one still fails loudly.
   */
  private static void requireMinArity(long actual, int minExpected, String what) {
    if (actual < minExpected) {
      throw new IllegalArgumentException(
          what + ": expected arity >= " + minExpected + ", got " + actual);
    }
  }

  private static byte[] bytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }
}
