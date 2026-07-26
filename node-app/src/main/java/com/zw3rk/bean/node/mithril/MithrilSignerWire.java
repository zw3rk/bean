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

import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.diagnostics.internal.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * The Mithril signer's <b>wire serialization</b> — the byte-exact hex-of-JSON encodings the
 * aggregator's {@code /register-signer} and {@code /register-signatures} bodies carry (design phase
 * S4, {@code lode/plan/bean-native-mithril.md} §4; OQ-4). Every shape is pinned against the real
 * golden vectors in the mithril source ({@code mithril-common/src/messages/register_signer.rs},
 * {@code register_signature.rs}, commit {@code e5f3c86b}); {@link MithrilSignerWireTest}
 * round-trips this codec against those goldens byte-for-byte, so bean produces a payload the
 * deployed aggregator accepts without an oracle.
 *
 * <h2>The three fiddly encodings</h2>
 *
 * <ul>
 *   <li><b>verification key</b> — the registration key material is {@code hex(ASCII(JSON))} where
 *       the JSON is {@code {"vk":[..96..],"pop":[..96..]}} (serde struct {@code
 *       VerificationKeyProofOfPossession}, fields in declaration order, unsigned-decimal byte
 *       arrays, no whitespace). The 192-byte binary {@code vk‖pop} is what the KES signature
 *       covers, but the wire value is this hex-of-JSON.
 *   <li><b>KES signature</b> — {@code hex(ASCII(JSON))} of the {@code Sum6Kes} signature, a
 *       6-level-nested {@code {"sigma":<inner>,"lhs_pk":[..32..],"rhs_pk":[..32..]}} whose
 *       innermost {@code sigma} is the 64-byte Ed25519 signature. bean's {@link
 *       com.zw3rk.bean.crypto.Sum6Kes#sign} produces the 448-byte cardano-base layout {@code
 *       ed25519(64) ‖ (vk0‖vk1)×6}; this maps it field-for-field to the nested JSON (innermost
 *       lhs/rhs = the first {@code vk0/vk1} pair after the Ed25519 sig, i.e. cardano-base's {@code
 *       raw sigma ‖ vk0 ‖ vk1} at each level).
 *   <li><b>operational certificate</b> — {@code hex(ASCII(JSON))} of the tuple {@code
 *       [[[kesVk..32..],counter,kesPeriod,[coldSig..64..]],[coldVk..32..]]} (the same structure
 *       {@code forge/PoolKeys} already parses from the CBOR {@code opcert.cert}, only
 *       JSON-arrayed).
 * </ul>
 *
 * <h2>The single-signature</h2>
 *
 * The {@code /register-signatures} body's {@code signature} field is {@code hex(ASCII(JSON))} of
 * {@code {"sigma":[..48..],"indexes":[..],"signer_index":N}} (serde {@code
 * SingleSignatureForConcatenation}). The outer body additionally repeats the won lottery indexes as
 * {@code indexes} and carries the {@code entity_type} beacon + the {@code signed_message} (the
 * {@link ProtocolMessage#computeHash()} hex).
 *
 * <p>All JSON here is emitted <b>compact</b> (no whitespace, keys in serde declaration order) to
 * match {@code serde_json}, and decoded via the shared {@link DiagnosticsJson} — no new dependency.
 */
final class MithrilSignerWire {

  private MithrilSignerWire() {}

  // ===========================================================================
  // Compact JSON emitters (serde_json-shaped: no whitespace, unsigned-decimal bytes)
  // ===========================================================================

  /** {@code [b0,b1,...]} with each byte as an unsigned decimal (0..255), no whitespace. */
  static String byteArrayJson(byte[] bytes) {
    StringBuilder sb = new StringBuilder(bytes.length * 4 + 2);
    sb.append('[');
    for (int i = 0; i < bytes.length; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(bytes[i] & 0xFF);
    }
    return sb.append(']').toString();
  }

  /** {@code [i0,i1,...]} of longs, no whitespace. */
  static String longArrayJson(long[] xs) {
    StringBuilder sb = new StringBuilder(xs.length * 4 + 2);
    sb.append('[');
    for (int i = 0; i < xs.length; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(xs[i]);
    }
    return sb.append(']').toString();
  }

  /** {@code hex(ASCII(json))} — the "hex-encoded JSON string" every registration field uses. */
  static String hexOfJson(String json) {
    return java.util.HexFormat.of().formatHex(json.getBytes(StandardCharsets.US_ASCII));
  }

  /** The ASCII JSON inside a hex-of-JSON wire field (inverse of {@link #hexOfJson}). */
  static Object parseHexJson(String hex) {
    byte[] json = java.util.HexFormat.of().parseHex(hex.trim());
    return DiagnosticsJson.parse(new String(json, StandardCharsets.US_ASCII));
  }

  // ===========================================================================
  // Verification key (vk ‖ pop)
  // ===========================================================================

  /** The 192-byte binary {@code vk(96) ‖ pop(96)} the KES signature covers at registration. */
  static byte[] vkPopBytes(byte[] vk96, byte[] pop96) {
    if (vk96.length != 96 || pop96.length != 96) {
      throw new IllegalArgumentException("vk and pop must each be 96 bytes");
    }
    byte[] out = new byte[192];
    System.arraycopy(vk96, 0, out, 0, 96);
    System.arraycopy(pop96, 0, out, 96, 96);
    return out;
  }

  /** {@code hex(ASCII({"vk":[..96..],"pop":[..96..]}))} — the wire {@code verification_key}. */
  static String verificationKeyHex(byte[] vk96, byte[] pop96) {
    if (vk96.length != 96 || pop96.length != 96) {
      throw new IllegalArgumentException("vk and pop must each be 96 bytes");
    }
    String json = "{\"vk\":" + byteArrayJson(vk96) + ",\"pop\":" + byteArrayJson(pop96) + "}";
    return hexOfJson(json);
  }

  /**
   * Decode a wire {@code verification_key} back to {@code [vk96, pop96]} (round-trip / mock side).
   */
  static byte[][] verificationKeyFromHex(String hex) {
    Object json = parseHexJson(hex);
    if (!(json instanceof Map<?, ?> obj)) {
      throw new IllegalArgumentException("verification_key JSON is not an object");
    }
    return new byte[][] {jsonBytes(obj.get("vk"), 96), jsonBytes(obj.get("pop"), 96)};
  }

  // ===========================================================================
  // KES signature (Sum6Kes 448-byte layout  <->  6-level nested JSON)
  // ===========================================================================

  private static final int ED25519_SIG = 64;
  private static final int KES_VK = 32;
  private static final int KES_LEVELS = 6;
  private static final int KES_SIG_SIZE = ED25519_SIG + KES_LEVELS * 2 * KES_VK; // 448

  /**
   * Encode bean's 448-byte {@code Sum6Kes} signature ({@code ed25519(64) ‖ (vk0‖vk1)×6}) as the
   * nested {@code Sum6KesSig} JSON, hex-of-ASCII. The innermost object wraps the Ed25519 sigma with
   * the first {@code (vk0,vk1)} pair; each outward level wraps the previous with the next pair.
   */
  static String kesSignatureHex(byte[] sig448) {
    if (sig448.length != KES_SIG_SIZE) {
      throw new IllegalArgumentException("Sum6Kes signature must be " + KES_SIG_SIZE + " bytes");
    }
    byte[] ed = slice(sig448, 0, ED25519_SIG);
    String node = null; // built innermost (level 0) first, then wrapped outward
    for (int level = 0; level < KES_LEVELS; level++) {
      int off = ED25519_SIG + level * 2 * KES_VK;
      byte[] lhs = slice(sig448, off, KES_VK);
      byte[] rhs = slice(sig448, off + KES_VK, KES_VK);
      String sigma = (level == 0) ? byteArrayJson(ed) : node;
      node =
          "{\"sigma\":"
              + sigma
              + ",\"lhs_pk\":"
              + byteArrayJson(lhs)
              + ",\"rhs_pk\":"
              + byteArrayJson(rhs)
              + "}";
    }
    return hexOfJson(node);
  }

  /** Decode a nested {@code Sum6KesSig} JSON (hex-of-ASCII) back to the 448-byte layout. */
  static byte[] kesSignatureFromHex(String hex) {
    Object json = parseHexJson(hex);
    byte[] out = new byte[KES_SIG_SIZE];
    // Walk from the outermost object inward, filling the vk pairs from the tail backward.
    Object node = json;
    for (int level = KES_LEVELS - 1; level >= 0; level--) {
      if (!(node instanceof Map<?, ?> obj)) {
        throw new IllegalArgumentException(
            "Sum6Kes JSON not nested deeply enough at level " + level);
      }
      int off = ED25519_SIG + level * 2 * KES_VK;
      System.arraycopy(jsonBytes(obj.get("lhs_pk"), KES_VK), 0, out, off, KES_VK);
      System.arraycopy(jsonBytes(obj.get("rhs_pk"), KES_VK), 0, out, off + KES_VK, KES_VK);
      node = obj.get("sigma");
    }
    System.arraycopy(jsonBytes(node, ED25519_SIG), 0, out, 0, ED25519_SIG);
    return out;
  }

  // ===========================================================================
  // Operational certificate
  // ===========================================================================

  /**
   * {@code hex(ASCII([[[kesVk..32..],counter,kesPeriod,[coldSig..64..]],[coldVk..32..]]))} — the
   * wire {@code operational_certificate}. Mirrors the CBOR {@code opcert.cert} structure {@code
   * forge/PoolKeys} loads, JSON-arrayed.
   */
  static String opcertHex(OperationalCert opcert, byte[] coldVerificationKey) {
    if (coldVerificationKey.length != 32) {
      throw new IllegalArgumentException("cold verification key must be 32 bytes");
    }
    String inner =
        "["
            + byteArrayJson(opcert.hotKesVKey())
            + ","
            + opcert.counter()
            + ","
            + opcert.kesPeriod()
            + ","
            + byteArrayJson(opcert.coldSignature())
            + "]";
    String json = "[" + inner + "," + byteArrayJson(coldVerificationKey) + "]";
    return hexOfJson(json);
  }

  // ===========================================================================
  // Single signature
  // ===========================================================================

  /**
   * {@code hex(ASCII({"sigma":[..48..],"indexes":[..],"signer_index":N}))} — the wire {@code
   * signature} field of a {@code /register-signatures} body.
   */
  static String singleSignatureHex(byte[] sigma48, long[] wonIndexes, long signerIndex) {
    if (sigma48.length != 48) {
      throw new IllegalArgumentException("STM single signature sigma must be 48 bytes");
    }
    String json =
        "{\"sigma\":"
            + byteArrayJson(sigma48)
            + ",\"indexes\":"
            + longArrayJson(wonIndexes)
            + ",\"signer_index\":"
            + signerIndex
            + "}";
    return hexOfJson(json);
  }

  // ===========================================================================
  // Request bodies (the JSON POSTed to the aggregator)
  // ===========================================================================

  /**
   * The {@code POST /register-signer} body ({@code RegisterSignerMessage}), fields in serde
   * declaration order: {@code epoch}, {@code party_id}, {@code verification_key}, {@code
   * verification_key_signature}, {@code operational_certificate}, {@code kes_period} (= {@code
   * kes_evolutions}).
   */
  static String registerSignerBody(
      long epoch,
      String partyId,
      String verificationKeyHex,
      String verificationKeySignatureHex,
      String operationalCertificateHex,
      long kesEvolutions) {
    return "{\"epoch\":"
        + epoch
        + ",\"party_id\":"
        + jsonString(partyId)
        + ",\"verification_key\":"
        + jsonString(verificationKeyHex)
        + ",\"verification_key_signature\":"
        + jsonString(verificationKeySignatureHex)
        + ",\"operational_certificate\":"
        + jsonString(operationalCertificateHex)
        + ",\"kes_period\":"
        + kesEvolutions
        + "}";
  }

  /**
   * The {@code entity_type} beacon of a {@code CardanoDatabase} signed entity: {@code
   * {"CardanoDatabase":{"epoch":E,"immutable_file_number":N}}} (serde externally-tagged enum arm
   * with the {@code CardanoDbBeacon} struct as its payload — {@code register_signature.rs} golden @
   * {@code e5f3c86b}).
   */
  static String entityTypeCardanoDatabaseJson(long epoch, long immutableFileNumber) {
    return "{\"CardanoDatabase\":{\"epoch\":"
        + epoch
        + ",\"immutable_file_number\":"
        + immutableFileNumber
        + "}}";
  }

  /**
   * The {@code entity_type} beacon of a {@code MithrilStakeDistribution} signed entity: {@code
   * {"MithrilStakeDistribution":E}} — the beacon is just the epoch (a <b>bare integer</b>, not an
   * object), because the entity's only coordinate is the epoch ({@code SignedEntityType::
   * MithrilStakeDistribution(Epoch)}; {@code Epoch} is a transparent {@code u64}, so serde emits
   * the number directly — {@code openapi.yaml} example {@code {"MithrilStakeDistribution": 246}} @
   * {@code e5f3c86b}). No {@code immutable_file_number}, so no S2 immutable digest is needed — this
   * is the snapshot-friendly path.
   */
  static String entityTypeMithrilStakeDistributionJson(long epoch) {
    return "{\"MithrilStakeDistribution\":" + epoch + "}";
  }

  /**
   * The {@code POST /register-signatures} body ({@code RegisterSignatureMessageHttp}) for an
   * arbitrary {@code entityTypeJson} beacon, fields in serde declaration order: {@code
   * entity_type}, {@code party_id}, {@code signature} (hex-of-JSON single-sig), {@code indexes}
   * (won lottery indexes), {@code signed_message} (the {@link ProtocolMessage#computeHash()} hex).
   * Shared by every signable entity — only the {@code entity_type} beacon differs (see {@link
   * #entityTypeCardanoDatabaseJson}/{@link #entityTypeMithrilStakeDistributionJson}).
   */
  static String registerSignatureBody(
      String entityTypeJson,
      String partyId,
      byte[] sigma48,
      long[] wonIndexes,
      long signerIndex,
      String signedMessageHex) {
    return "{\"entity_type\":"
        + entityTypeJson
        + ",\"party_id\":"
        + jsonString(partyId)
        + ",\"signature\":"
        + jsonString(singleSignatureHex(sigma48, wonIndexes, signerIndex))
        + ",\"indexes\":"
        + longArrayJson(wonIndexes)
        + ",\"signed_message\":"
        + jsonString(signedMessageHex)
        + "}";
  }

  /** The {@code /register-signatures} body for a {@code CardanoDatabase} beacon. */
  static String registerCardanoDatabaseSignatureBody(
      long epoch,
      long immutableFileNumber,
      String partyId,
      byte[] sigma48,
      long[] wonIndexes,
      long signerIndex,
      String signedMessageHex) {
    return registerSignatureBody(
        entityTypeCardanoDatabaseJson(epoch, immutableFileNumber),
        partyId,
        sigma48,
        wonIndexes,
        signerIndex,
        signedMessageHex);
  }

  /**
   * The {@code /register-signatures} body for a {@code MithrilStakeDistribution} beacon (epoch).
   */
  static String registerMithrilStakeDistributionSignatureBody(
      long epoch,
      String partyId,
      byte[] sigma48,
      long[] wonIndexes,
      long signerIndex,
      String signedMessageHex) {
    return registerSignatureBody(
        entityTypeMithrilStakeDistributionJson(epoch),
        partyId,
        sigma48,
        wonIndexes,
        signerIndex,
        signedMessageHex);
  }

  // ===========================================================================
  // Helpers
  // ===========================================================================

  /** Minimal JSON string literal: quote + escape the JSON-significant characters. */
  static String jsonString(String s) {
    StringBuilder sb = new StringBuilder(s.length() + 2);
    sb.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    return sb.append('"').toString();
  }

  private static byte[] slice(byte[] a, int off, int len) {
    byte[] out = new byte[len];
    System.arraycopy(a, off, out, 0, len);
    return out;
  }

  /** Convert a parsed JSON integer array (List of Long) into an {@code expected}-length byte[]. */
  private static byte[] jsonBytes(Object arr, int expected) {
    if (!(arr instanceof List<?> list)) {
      throw new IllegalArgumentException("expected a JSON byte array, got " + arr);
    }
    if (list.size() != expected) {
      throw new IllegalArgumentException(
          "byte array has " + list.size() + " elements, expected " + expected);
    }
    byte[] out = new byte[expected];
    for (int i = 0; i < expected; i++) {
      Object e = list.get(i);
      if (!(e instanceof Long v) || v < 0 || v > 255) {
        throw new IllegalArgumentException("byte array element out of range: " + e);
      }
      out[i] = (byte) (long) v;
    }
    return out;
  }
}
