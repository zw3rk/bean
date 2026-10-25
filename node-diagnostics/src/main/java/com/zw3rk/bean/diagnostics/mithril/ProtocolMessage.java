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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * The Mithril {@code ProtocolMessage} — the set of message parts the STM multi-signature signs (the
 * certificate's {@code signed_message}). Mirrors upstream {@code ProtocolMessage}: a {@code
 * BTreeMap<ProtocolMessagePartKey, String>}, hashed via {@link #computeHash()} = {@code
 * hex(SHA-256(Σ key.wire ‖ value))} iterated in {@code BTreeMap} order — which for the upstream
 * enum is its <em>declaration</em> order, NOT alphabetical and NOT JSON-insertion order.
 *
 * <p>Tier-2 relevance: the parts carry the chain link ({@link
 * PartKey#NEXT_AGGREGATE_VERIFICATION_KEY} — this epoch's signature authorizes the next epoch's
 * AVK) and the snapshot binding ({@link PartKey#CARDANO_DATABASE_MERKLE_ROOT}). The signed message
 * is what the aggregate signature must verify against.
 *
 * @param parts message parts keyed in upstream declaration order
 */
public record ProtocolMessage(EnumMap<PartKey, String> parts) {

  /**
   * The protocol-message part keys, declared in the SAME order as upstream {@code
   * ProtocolMessagePartKey} so a Java {@link EnumMap} (ordinal iteration) reproduces the upstream
   * {@code BTreeMap} (derived-{@code Ord}) iteration order that {@code compute_hash} depends on.
   */
  public enum PartKey {
    SNAPSHOT_DIGEST("snapshot_digest"),
    CARDANO_TRANSACTIONS_MERKLE_ROOT("cardano_transactions_merkle_root"),
    CARDANO_BLOCKS_TRANSACTIONS_MERKLE_ROOT("cardano_blocks_transactions_merkle_root"),
    NEXT_AGGREGATE_VERIFICATION_KEY("next_aggregate_verification_key"),
    NEXT_PROTOCOL_PARAMETERS("next_protocol_parameters"),
    CURRENT_EPOCH("current_epoch"),
    LATEST_BLOCK_NUMBER("latest_block_number"),
    CARDANO_BLOCKS_TRANSACTIONS_BLOCK_NUMBER_OFFSET(
        "cardano_blocks_transactions_block_number_offset"),
    CARDANO_STAKE_DISTRIBUTION_EPOCH("cardano_stake_distribution_epoch"),
    CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT("cardano_stake_distribution_merkle_root"),
    CARDANO_DATABASE_MERKLE_ROOT("cardano_database_merkle_root"),
    NEXT_SNARK_AGGREGATE_VERIFICATION_KEY("next_aggregate_verification_key_snark");

    private final String wire;

    PartKey(String wire) {
      this.wire = wire;
    }

    /** The JSON / hash key string ({@code key.to_string()} upstream). */
    public String wire() {
      return wire;
    }

    /**
     * The wire strings to keys, built once: {@link #fromWire} is on the certificate-parse path and
     * must not rescan the enum per part.
     */
    private static final Map<String, PartKey> BY_WIRE;

    static {
      Map<String, PartKey> byWire = new HashMap<>();
      for (PartKey k : values()) {
        byWire.put(k.wire, k);
      }
      BY_WIRE = Map.copyOf(byWire);
    }

    static Optional<PartKey> fromWire(String wire) {
      if (wire == null) {
        return Optional.empty();
      }
      return Optional.ofNullable(BY_WIRE.get(wire));
    }
  }

  public ProtocolMessage {
    parts = new EnumMap<>(parts); // defensive copy; EnumMap preserves enum-ordinal iteration order
  }

  /** Build from {@code {PartKey, value}} pairs (test/helper). */
  static ProtocolMessage of(Object[][] pairs) {
    EnumMap<PartKey, String> m = new EnumMap<>(PartKey.class);
    for (Object[] p : pairs) {
      m.put((PartKey) p[0], (String) p[1]);
    }
    return new ProtocolMessage(m);
  }

  /**
   * Parse a {@code protocol_message} JSON object: {@code {"message_parts": {wire: value, ...}}}.
   */
  @SuppressWarnings("unchecked")
  public static ProtocolMessage parse(Object protocolMessageJson) {
    if (!(protocolMessageJson instanceof Map<?, ?> obj)) {
      throw new IllegalArgumentException("protocol_message is not a JSON object");
    }
    Object messageParts = obj.get("message_parts");
    if (!(messageParts instanceof Map<?, ?> mp)) {
      throw new IllegalArgumentException("protocol_message has no message_parts object");
    }
    EnumMap<PartKey, String> parts = new EnumMap<>(PartKey.class);
    for (Map.Entry<String, Object> e : ((Map<String, Object>) mp).entrySet()) {
      PartKey key =
          PartKey.fromWire(e.getKey())
              .orElseThrow(
                  () ->
                      new IllegalArgumentException("unknown protocol-message part: " + e.getKey()));
      if (!(e.getValue() instanceof String v)) {
        throw new IllegalArgumentException(
            "protocol-message value for " + e.getKey() + " not a string");
      }
      parts.put(key, v);
    }
    return new ProtocolMessage(parts);
  }

  /**
   * The {@code signed_message} the multi-signature signs: {@code hex(SHA-256(Σ key.wire ‖ value))},
   * the parts iterated in enum-ordinal (= upstream {@code BTreeMap}) order.
   */
  public String computeHash() {
    MessageDigest md = sha256();
    for (Map.Entry<PartKey, String> e : parts.entrySet()) { // EnumMap → ordinal order
      md.update(e.getKey().wire().getBytes(StandardCharsets.UTF_8));
      md.update(e.getValue().getBytes(StandardCharsets.UTF_8));
    }
    return HexFormat.of().formatHex(md.digest());
  }

  /** The value of a part, if present. */
  public Optional<String> part(PartKey key) {
    return Optional.ofNullable(parts.get(key));
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
