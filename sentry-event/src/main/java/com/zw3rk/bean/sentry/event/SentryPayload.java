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
 * The body of a {@link SentryEvent} — a sealed sum over the observation kinds the edge agent emits.
 * Mirrors the design's event model (lode/plan/bean-sentry-design.md §6). Each variant is an
 * immutable record; the wire discriminator {@link #kind()} pins the CBOR layout in {@link
 * SentryEventCodec}.
 *
 * <p>Absence is represented by sentinels, not {@code null}: an absent text is the empty string and
 * an absent hash is a zero-length array (the central side interprets them as "not present"). This
 * keeps the wire records and the codec free of {@link java.util.Optional} ceremony at this I/O
 * boundary. <b>Note:</b> the {@code byte[]} accessors of these records return the internal array by
 * reference (defensively copied on construction); callers must not mutate it.
 */
public sealed interface SentryPayload
    permits SentryPayload.TxIdSeen,
        SentryPayload.TxBodySeen,
        SentryPayload.BlockHeaderSeen,
        SentryPayload.BlockBodySeen,
        SentryPayload.PeerEvent,
        SentryPayload.ChainRollback,
        SentryPayload.SensorHealth {

  /** The stable wire discriminator for this payload (the leading CBOR array element). */
  int kind();

  /** The {@code event_kind} string carried in the envelope, for human/SQL convenience. */
  String eventKind();

  /**
   * Whether the edge verified a body hashed to its announced id; UNKNOWN at the lightweight edge.
   */
  enum VerifyStatus {
    UNKNOWN,
    OK,
    MISMATCH;

    /** Encode as a small uint for the wire. */
    public int wire() {
      return ordinal();
    }

    /** Decode from the wire uint (out-of-range → UNKNOWN, fail-open: a label is never a gate). */
    public static VerifyStatus fromWire(long w) {
      VerifyStatus[] v = values();
      return (w >= 0 && w < v.length) ? v[(int) w] : UNKNOWN;
    }
  }

  // ── tx-submission plane ─────────────────────────────────────────────────────

  /** A peer announced a transaction id (ReplyTxIds) — emitted for <em>every</em> announcement. */
  record TxIdSeen(byte[] txId, long txSizeBytes, String sourceProtocol, boolean bodyRequested)
      implements SentryPayload {
    public TxIdSeen {
      txId = txId.clone();
    }

    @Override
    public int kind() {
      return 0;
    }

    @Override
    public String eventKind() {
      return "tx_id_seen";
    }
  }

  /** A peer supplied a full transaction body (ReplyTxs); the raw CBOR is spooled by reference. */
  record TxBodySeen(
      byte[] txId,
      byte[] txCborSha256,
      long txSizeBytes,
      VerifyStatus hashVerified,
      String rawObjectKey,
      String decodeStatus)
      implements SentryPayload {
    public TxBodySeen {
      txId = txId.clone();
      txCborSha256 = txCborSha256.clone();
    }

    @Override
    public int kind() {
      return 1;
    }

    @Override
    public String eventKind() {
      return "tx_body_seen";
    }
  }

  // ── chain plane ─────────────────────────────────────────────────────────────

  /**
   * A peer rolled forward to a header (chain-sync). {@code bodySize} is the header's declared
   * {@code block_body_size} (bytes) — surfaced as block fullness in the observatory. It is appended
   * (the codec/JSON treat it as an append-only field), so a sensor that predates it reports 0.
   *
   * <p>{@code protocolMajor} and {@code protocolMinor} come from the block's {@code
   * header_body[9] = [major, minor]} field (Praos wire format). The minor version is a node-implementation
   * fingerprint: 0 = cardano-node, 67 = bean, 69 = dingo. Both default to 0 for events captured by
   * sensors predating task #69; the historical backfill (task #70) will retroactively populate them.
   * These two fields are appended after {@code bodySize} (arity 7→8→10); old arity-8 readers that
   * do not know them simply ignore the tail (append-only contract).
   */
  record BlockHeaderSeen(
      byte[] blockHash,
      byte[] prevHash,
      long slotNo,
      long blockNo,
      byte[] bodyHash,
      byte[] issuerVkeyHash,
      long bodySize,
      int protocolMajor,
      int protocolMinor)
      implements SentryPayload {
    public BlockHeaderSeen {
      blockHash = blockHash.clone();
      prevHash = prevHash.clone();
      bodyHash = bodyHash.clone();
      issuerVkeyHash = issuerVkeyHash.clone();
    }

    @Override
    public int kind() {
      return 2;
    }

    @Override
    public String eventKind() {
      return "block_header_seen";
    }
  }

  /** A fetched block body; the raw block CBOR is spooled by reference. */
  record BlockBodySeen(
      byte[] blockHash,
      byte[] blockCborSha256,
      long slotNo,
      long blockNo,
      long txCount,
      String rawObjectKey,
      VerifyStatus bodyHashVerified)
      implements SentryPayload {
    public BlockBodySeen {
      blockHash = blockHash.clone();
      blockCborSha256 = blockCborSha256.clone();
    }

    @Override
    public int kind() {
      return 3;
    }

    @Override
    public String eventKind() {
      return "block_body_seen";
    }
  }

  /** A peer rolled its chain back (chain-sync RollBackward). */
  record ChainRollback(
      byte[] rollbackToHash, long rollbackToSlot, byte[] previousTipHash, long previousTipSlot)
      implements SentryPayload {
    public ChainRollback {
      rollbackToHash = rollbackToHash.clone();
      previousTipHash = previousTipHash.clone();
    }

    @Override
    public int kind() {
      return 4;
    }

    @Override
    public String eventKind() {
      return "peer_chain_rollback";
    }
  }

  // ── peer + health planes ────────────────────────────────────────────────────

  /**
   * A peer connection lifecycle event (connect / handshake / disconnect).
   *
   * <p>On a {@code peer_handshake_complete} event the four trailing fields carry the coarse,
   * privacy-safe geo/ASN labels resolved in-process at handshake — <b>before</b> the raw host is
   * discarded (Workstream B; lode/plan/bean-sentry-enrichment-design.md §B). They are emitted
   * <em>once per connection</em>; on every other peer-event kind they default to {@code
   * 0/""/""/""}. The labels are deliberately coarse: ASN, ASN org, and a 2-letter country code only
   * (plus the sensor's own region) — <b>never</b> a raw IP, hostname, city, or lat/long (privacy
   * design §8). The raw host never leaves the sensor process; only the HMAC'd peer id and these
   * labels travel.
   *
   * @param peerAsn the peer's autonomous-system number (0 when unknown / not a handshake event)
   * @param peerAsnOrg the ASN's organisation name ("" when unknown)
   * @param peerCountry ISO-3166 2-letter country code ("" unknown; "ZZ" for private/reserved
   *     ranges)
   * @param sensorRegion the sensor's own coarse region label (e.g. a fly.io region), "" if unset
   */
  record PeerEvent(
      String peerEventKind,
      String direction,
      String negotiatedVersion,
      long bytesIn,
      long bytesOut,
      String closeReason,
      long peerAsn,
      String peerAsnOrg,
      String peerCountry,
      String sensorRegion)
      implements SentryPayload {

    /**
     * The historical 6-arg shape — no geo enrichment. Defaults the four geo/region fields to {@code
     * 0/""/""/""} so every existing construction site compiles unchanged. New emit points that have
     * resolved geo use the full 10-arg canonical constructor.
     */
    public PeerEvent(
        String peerEventKind,
        String direction,
        String negotiatedVersion,
        long bytesIn,
        long bytesOut,
        String closeReason) {
      this(
          peerEventKind,
          direction,
          negotiatedVersion,
          bytesIn,
          bytesOut,
          closeReason,
          0L,
          "",
          "",
          "");
    }

    @Override
    public int kind() {
      return 5;
    }

    @Override
    public String eventKind() {
      return peerEventKind;
    }
  }

  /** Periodic sensor self-report (clock + throughput + spool pressure). */
  record SensorHealth(
      long activePeerCount,
      long txIdsSeen1m,
      long txBodiesSeen1m,
      long headersSeen1m,
      long blockBodiesSeen1m,
      long spoolBytesUsed,
      long spoolMaxBytes,
      long uploadLagEvents,
      long ntpOffsetMicros,
      long ntpErrorBoundMicros)
      implements SentryPayload {
    @Override
    public int kind() {
      return 6;
    }

    @Override
    public String eventKind() {
      return "sensor_health";
    }
  }
}
