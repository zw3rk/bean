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
import java.util.List;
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
 * @param computedHash the {@code hash} recomputed from the fields ({@code try_compute_hash}), or
 *     {@code null} when built programmatically (a programmatic record never matches)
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
    CardanoDatabaseBeacon cardanoDatabaseBeacon,
    String computedHash) {

  /**
   * Programmatic construction (tests, harnesses): no parsed JSON, so no recomputed hash — {@link
   * #matchesComputedHash()} is false and chain verification rejects it, fail closed.
   */
  public MithrilCertificate(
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
    this(
        hash,
        previousHash,
        epoch,
        protocolMessage,
        signedMessage,
        aggregateVerificationKeyHex,
        multiSignatureHex,
        genesisSignatureHex,
        parameters,
        cardanoDatabaseBeacon,
        null);
  }

  /**
   * Whether the recorded {@code hash} reproduces from the certificate's own fields (upstream {@code
   * Certificate::try_compute_hash}). A {@code null} {@link #computedHash} (programmatic
   * construction) never matches.
   */
  public boolean matchesComputedHash() {
    return computedHash != null && computedHash.equals(hash);
  }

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
            doubleOf(params.get("phi_f"), "phi_f"));
    String hash = str(c.get("hash"), "hash");
    String previousHash = str(c.get("previous_hash"), "previous_hash");
    long epoch = longOf(c.get("epoch"), "epoch");
    String signedMessage = str(c.get("signed_message"), "signed_message");
    String avkHex = str(c.get("aggregate_verification_key"), "aggregate_verification_key");
    String multiSigHex = str(c.get("multi_signature"), "multi_signature");
    String genesisSig = c.get("genesis_signature") instanceof String g ? g : "";
    String computedHash =
        tryComputeCertificateHash(
            previousHash,
            epoch,
            metadata,
            parameters,
            protocolMessage,
            signedMessage,
            avkHex,
            multiSigHex,
            genesisSig,
            c.get("signed_entity_type"));
    return new MithrilCertificate(
        hash,
        previousHash,
        epoch,
        protocolMessage,
        signedMessage,
        avkHex,
        multiSigHex,
        genesisSig,
        parameters,
        cardanoDatabaseBeacon(c.get("signed_entity_type")),
        computedHash);
  }

  /**
   * Upstream Mithril ({@code 3f6cb73f}) {@code Certificate::try_compute_hash}: {@code
   * sha256_hex(previous_hash ‖ be64(epoch) ‖ metadata_hash ‖ protocol_message_hash ‖ signed_message
   * ‖ aggregate_verification_key ‖ (genesis_signature | signed_entity_type.feed_hash ‖
   * multi_signature))} — every operand the ASCII bytes of the hex/string form, except the epoch
   * (8-byte big-endian) and the entity feed (raw bytes).
   */
  /**
   * Best-effort certificate hash: summary listing items ({@code CertificateListItemMessage}) omit
   * the full metadata/feed fields the hash needs, so a missing input yields {@code null} instead of
   * throwing. Full verification still fails closed: {@link #matchesComputedHash()} requires a
   * non-null {@code computedHash} equal to {@code hash}.
   */
  private static String tryComputeCertificateHash(
      String previousHash,
      long epoch,
      Map<String, Object> metadata,
      Parameters parameters,
      ProtocolMessage protocolMessage,
      String signedMessage,
      String avkHex,
      String multiSigHex,
      String genesisSig,
      Object signedEntityType) {
    try {
      return computeCertificateHash(
          previousHash,
          epoch,
          metadataHash(metadata, parameters),
          protocolMessage.computeHash(),
          signedMessage,
          avkHex,
          multiSigHex,
          genesisSig,
          signedEntityType);
    } catch (RuntimeException missingInputs) {
      return null;
    }
  }

  private static String computeCertificateHash(
      String previousHash,
      long epoch,
      String metadataHashHex,
      String protocolMessageHashHex,
      String signedMessage,
      String avkHex,
      String multiSigHex,
      String genesisSig,
      Object signedEntityType) {
    MessageDigest md = sha256();
    md.update(previousHash.getBytes(StandardCharsets.UTF_8));
    md.update(beU64(epoch));
    md.update(metadataHashHex.getBytes(StandardCharsets.UTF_8));
    md.update(protocolMessageHashHex.getBytes(StandardCharsets.UTF_8));
    md.update(signedMessage.getBytes(StandardCharsets.UTF_8));
    md.update(avkHex.getBytes(StandardCharsets.UTF_8));
    if (!genesisSig.isEmpty()) {
      md.update(genesisSig.getBytes(StandardCharsets.UTF_8));
    } else {
      md.update(feedHash(signedEntityType));
      md.update(multiSigHex.getBytes(StandardCharsets.UTF_8));
    }
    return HexFormat.of().formatHex(md.digest());
  }

  /**
   * Upstream {@code CertificateMetadata::compute_hash}: {@code sha256_hex(network ‖ version ‖
   * parameters_hash ‖ be64(initiated_at_nanos) ‖ be64(sealed_at_nanos) ‖ Σ party_hash)}.
   */
  private static String metadataHash(Map<String, Object> metadata, Parameters parameters) {
    MessageDigest md = sha256();
    md.update(str(metadata.get("network"), "metadata.network").getBytes(StandardCharsets.UTF_8));
    md.update(str(metadata.get("version"), "metadata.version").getBytes(StandardCharsets.UTF_8));
    md.update(parameters.computeHash().getBytes(StandardCharsets.UTF_8));
    md.update(beI64(epochNanos(str(metadata.get("initiated_at"), "metadata.initiated_at"))));
    md.update(beI64(epochNanos(str(metadata.get("sealed_at"), "metadata.sealed_at"))));
    updateSignersHash(md, metadata.get("signers"));
    return HexFormat.of().formatHex(md.digest());
  }

  /**
   * Feed the metadata signers' party hashes into {@code md} directly from the parsed JSON list —
   * upstream {@code StakeDistributionParty::compute_hash} per signer ({@code sha256_hex(party_id ‖
   * beU64(stake))}), with one reused party digest and no intermediate record list.
   */
  @SuppressWarnings("unchecked")
  private static void updateSignersHash(MessageDigest md, Object signers) {
    if (signers == null) {
      return;
    }
    if (!(signers instanceof List<?> list)) {
      throw new IllegalArgumentException("certificate metadata.signers is not an array");
    }
    MessageDigest partyMd = sha256();
    for (Object entry : list) {
      if (!(entry instanceof Map<?, ?> m)) {
        throw new IllegalArgumentException("certificate metadata.signers entry is not an object");
      }
      Map<String, Object> s = (Map<String, Object>) m;
      partyMd.update(
          str(s.get("party_id"), "metadata.signers.party_id").getBytes(StandardCharsets.UTF_8));
      partyMd.update(beU64(longOf(s.get("stake"), "metadata.signers.stake")));
      // digest() resets the party digest; the outer hash takes the hex, exactly as before.
      md.update(HexFormat.of().formatHex(partyMd.digest()).getBytes(StandardCharsets.UTF_8));
    }
  }

  /**
   * Upstream {@code SignedEntityType::feed_hash} (raw bytes fed into the certificate hash): the
   * epoch (8B) for stake-distribution entities; epoch ‖ file number (16B) for database entities;
   * epoch ‖ block number (16B) for transaction entities; the entity's database index as a
   * big-endian {@code u16} ({@code 5}) ‖ epoch ‖ block number ‖ offset (26B) for
   * blocks-transactions entities ({@code signed_entity_type.rs:156-186}, {@code SignedEntityTypeId
   * = u16}, {@code ENTITY_TYPE_CARDANO_BLOCKS_TRANSACTIONS = 5} at mithril {@code 3f6cb73f}).
   * Unknown shapes feed nothing — the surrounding fields still bind the certificate.
   */
  @SuppressWarnings("unchecked")
  private static byte[] feedHash(Object signedEntityType) {
    if (signedEntityType instanceof Map<?, ?> set && ((Map<?, ?>) set).size() == 1) {
      Map.Entry<?, ?> entry = ((Map<?, ?>) set).entrySet().iterator().next();
      if (entry.getKey() instanceof String kind) {
        Object v = entry.getValue();
        return switch (kind) {
          case "MithrilStakeDistribution", "CardanoStakeDistribution" ->
              beU64(longOf(v, "signed_entity_type epoch"));
          case "CardanoDatabase", "CardanoImmutableFilesFull" -> {
            Map<String, Object> b = (Map<String, Object>) v;
            yield concat(
                beU64(longOf(b.get("epoch"), "signed_entity_type epoch")),
                beU64(longOf(b.get("immutable_file_number"), "signed_entity_type immutable")));
          }
          // Tuple variants: upstream serialises them as JSON arrays ({"CardanoTransactions":
          // [epoch, block_number]}); the object form is kept for hand-built inputs.
          case "CardanoTransactions" ->
              v instanceof List<?> t
                  ? concat(
                      beU64(longOf(element(t, 0, 2), "signed_entity_type epoch")),
                      beU64(longOf(element(t, 1, 2), "signed_entity_type block_number")))
                  : concat(
                      beU64(
                          longOf(
                              ((Map<String, Object>) v).get("epoch"), "signed_entity_type epoch")),
                      beU64(
                          longOf(
                              ((Map<String, Object>) v).get("block_number"),
                              "signed_entity_type block_number")));
          case "CardanoBlocksTransactions" ->
              v instanceof List<?> t
                  ? concat(
                      CARDANO_BLOCKS_TRANSACTIONS_INDEX.clone(),
                      beU64(longOf(element(t, 0, 3), "signed_entity_type epoch")),
                      beU64(longOf(element(t, 1, 3), "signed_entity_type block_number")),
                      beU64(longOf(element(t, 2, 3), "signed_entity_type block_number_offset")))
                  : concat(
                      CARDANO_BLOCKS_TRANSACTIONS_INDEX.clone(),
                      beU64(
                          longOf(
                              ((Map<String, Object>) v).get("epoch"), "signed_entity_type epoch")),
                      beU64(
                          longOf(
                              ((Map<String, Object>) v).get("block_number"),
                              "signed_entity_type block_number")),
                      beU64(
                          longOf(
                              ((Map<String, Object>) v).get("block_number_offset"),
                              "signed_entity_type block_number_offset")));
          default -> new byte[0];
        };
      }
    }
    return new byte[0];
  }

  /** {@code ENTITY_TYPE_CARDANO_BLOCKS_TRANSACTIONS.to_be_bytes()}: the {@code u16} index 5. */
  private static final byte[] CARDANO_BLOCKS_TRANSACTIONS_INDEX = {0, 5};

  /** Element {@code i} of a tuple-variant array that must have exactly {@code arity} elements. */
  private static Object element(List<?> tuple, int i, int arity) {
    if (tuple.size() != arity) {
      throw new IllegalArgumentException(
          "signed_entity_type tuple has " + tuple.size() + " elements, expected " + arity);
    }
    return tuple.get(i);
  }

  /** The epoch nanoseconds of an RFC-3339 timestamp (upstream {@code timestamp_nanos_opt}). */
  private static long epochNanos(String timestamp) {
    try {
      java.time.Instant instant = java.time.Instant.parse(timestamp);
      return Math.addExact(
          Math.multiplyExact(instant.getEpochSecond(), 1_000_000_000L), instant.getNano());
    } catch (RuntimeException malformed) {
      throw new IllegalArgumentException("certificate timestamp is not RFC-3339: " + timestamp);
    }
  }

  private static byte[] beU64(long v) {
    byte[] b = new byte[8];
    for (int i = 0; i < 8; i++) {
      b[7 - i] = (byte) (v >>> (8 * i));
    }
    return b;
  }

  private static byte[] beI64(long v) {
    return beU64(v);
  }

  private static byte[] concat(byte[]... parts) {
    int total = 0;
    for (byte[] p : parts) {
      total += p.length;
    }
    byte[] out = new byte[total];
    int at = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, at, p.length);
      at += p.length;
    }
    return out;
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

  /**
   * ZD218: {@code phi_f} is the one fractional parameter. A missing or non-numeric value is an
   * {@link IllegalArgumentException}, like every sibling, never a raw NPE/ClassCastException.
   */
  private static double doubleOf(Object v, String name) {
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException("certificate parameter " + name + " is not a number");
    }
    return n.doubleValue();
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
