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
package com.zw3rk.bean.diagnostics.mithril;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * A Mithril certificate (the fields Tier-2 chain verification needs), decoded from the aggregator's
 * JSON. A certificate carries the {@link ProtocolMessage} + its {@code signed_message}, the
 * aggregate verification key (AVK) and the STM {@code multi_signature} that signs the message, the
 * chain link ({@code previous_hash} + the next-AVK part of the message), and — for the chain root —
 * a {@code genesis_signature}.
 *
 * <p>This is the data model (ADR-0013 Tier 2, increment 1). The AVK and multi-signature remain in
 * their upstream hex-of-JSON wire form and are decoded and cryptographically verified by {@link
 * MithrilStmVerifier}.
 *
 * @param hash certificate hash
 * @param previousHash predecessor certificate hash
 * @param epoch certificate epoch
 * @param protocolMessage signed protocol-message parts
 * @param signedMessage upstream hash of the protocol message
 * @param aggregateVerificationKeyHex the AVK, hex-of-JSON ({@code {mt_commitment:{root,nr_leaves},
 *     total_stake}})
 * @param multiSignatureHex the serialized concatenation {@code StmAggrSig}, hex
 * @param genesisSignatureHex the genesis signature over the AVK (non-empty only for the chain root)
 * @param parameters STM security parameters
 * @param cardanoDatabaseBeacon certified database beacon, or {@code null} for another entity type
 */
public record MithrilCertificate(
    String hash,
    String previousHash,
    long epoch,
    ProtocolMessage protocolMessage,
    String signedMessage,
    String aggregateVerificationKeyHex,
    String multiSignatureHex,
    String genesisSignatureHex,
    Parameters parameters,
    CardanoDatabaseBeacon cardanoDatabaseBeacon) {

  /**
   * The Cardano-database beacon a cert attests ({@code signed_entity_type.CardanoDatabase}): the
   * epoch and the immutable-file number. {@code null} for certificates of other entity types (e.g.
   * the genesis / stake-distribution certs). Used to bind a verified cert to the loaded snapshot.
   *
   * @param epoch certified epoch
   * @param immutableFileNumber certified immutable-file number
   */
  public record CardanoDatabaseBeacon(long epoch, long immutableFileNumber) {}

  /**
   * The STM security parameters: quorum {@code k}, security {@code m}, lottery {@code phi_f}.
   *
   * @param k quorum threshold
   * @param m lottery index bound
   * @param phiF lottery activation probability
   */
  public record Parameters(int k, int m, double phiF) {

    /**
     * {@code phi_f} as the {@code U8F24} fixed-point value upstream stores/compares — {@code
     * round(phi_f · 2^24)} (round-to-nearest, ties to even), 8 integer + 24 fractional bits.
     */
    int fixedPhiF() {
      return (int) Math.rint(phiF * (1 << 24));
    }

    /**
     * Upstream {@code ProtocolParameters::compute_hash}: {@code hex(SHA-256(k_be64 ‖ m_be64 ‖
     * phi_f_U8F24_be32))} — the value committed as {@code next_protocol_parameters}.
     */
    public String computeHash() {
      MessageDigest md = sha256();
      md.update(beU64(k));
      md.update(beU64(m));
      md.update(beU32(fixedPhiF()));
      return HexFormat.of().formatHex(md.digest());
    }

    /**
     * Equality as upstream compares parameters: {@code k}, {@code m}, and the fixed-point phi_f.
     */
    public boolean chainedEquals(Parameters other) {
      return k == other.k && m == other.m && fixedPhiF() == other.fixedPhiF();
    }

    private static byte[] beU64(long v) {
      byte[] b = new byte[8];
      for (int i = 0; i < 8; i++) {
        b[7 - i] = (byte) (v >>> (8 * i));
      }
      return b;
    }

    private static byte[] beU32(int v) {
      return new byte[] {(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }
  }

  /** True for the chain root (a genesis certificate carries a genesis signature, no multi-sig). */
  public boolean isGenesis() {
    return !genesisSignatureHex.isEmpty();
  }

  public static MithrilCertificate parse(byte[] json) {
    return fromJson(DiagnosticsJson.parse(new String(json, StandardCharsets.UTF_8)));
  }

  /**
   * Build from an already-parsed JSON value (a certificate object), e.g. one element of a chain.
   */
  @SuppressWarnings("unchecked")
  public static MithrilCertificate fromJson(Object root) {
    if (!(root instanceof Map<?, ?> obj)) {
      throw new IllegalArgumentException("certificate is not a JSON object");
    }
    Map<String, Object> c = (Map<String, Object>) obj;
    ProtocolMessage protocolMessage = ProtocolMessage.parse(c.get("protocol_message"));
    Map<String, Object> metadata = asObject(c.get("metadata"), "metadata");
    Map<String, Object> params = asObject(metadata.get("parameters"), "metadata.parameters");
    Parameters parameters =
        new Parameters(
            intOf(params.get("k"), "k"),
            intOf(params.get("m"), "m"),
            ((Number) params.get("phi_f")).doubleValue());
    return new MithrilCertificate(
        str(c.get("hash"), "hash"),
        str(c.get("previous_hash"), "previous_hash"),
        longOf(c.get("epoch"), "epoch"),
        protocolMessage,
        str(c.get("signed_message"), "signed_message"),
        str(c.get("aggregate_verification_key"), "aggregate_verification_key"),
        str(c.get("multi_signature"), "multi_signature"),
        c.get("genesis_signature") instanceof String g ? g : "",
        parameters,
        cardanoDatabaseBeacon(c.get("signed_entity_type")));
  }

  /** Extract the {@code CardanoDatabase} beacon from {@code signed_entity_type}, if present. */
  @SuppressWarnings("unchecked")
  private static CardanoDatabaseBeacon cardanoDatabaseBeacon(Object signedEntityType) {
    if (signedEntityType instanceof Map<?, ?> set
        && ((Map<String, Object>) set).get("CardanoDatabase") instanceof Map<?, ?> cdb) {
      Map<String, Object> b = (Map<String, Object>) cdb;
      return new CardanoDatabaseBeacon(
          longOf(b.get("epoch"), "signed_entity_type.CardanoDatabase.epoch"),
          longOf(
              b.get("immutable_file_number"),
              "signed_entity_type.CardanoDatabase.immutable_file_number"));
    }
    return null;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asObject(Object v, String name) {
    if (!(v instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("certificate " + name + " is not an object");
    }
    return (Map<String, Object>) m;
  }

  private static String str(Object v, String name) {
    if (!(v instanceof String s)) {
      throw new IllegalArgumentException("certificate " + name + " is not a string");
    }
    return s;
  }

  /**
   * CON8-1: parameters are integral JSON numbers ({@link Long}). A fractional {@link Double} used
   * to truncate via {@code doubleValue()}, so {@code "k": 5.9} parsed as {@code 5}.
   */
  private static int intOf(Object v, String name) {
    if (!(v instanceof Long l)) {
      throw new IllegalArgumentException(
          "certificate parameter " + name + " is not an integral number");
    }
    return Math.toIntExact(l);
  }

  /** CON8-1: as {@link #intOf}, for 64-bit fields (epoch, immutable file number). */
  private static long longOf(Object v, String name) {
    if (!(v instanceof Long l)) {
      throw new IllegalArgumentException("certificate " + name + " is not an integral number");
    }
    return l;
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
