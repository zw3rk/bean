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

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * A Mithril certificate (the fields Tier-2 chain verification needs), decoded from the aggregator's
 * JSON. A certificate carries the {@link ProtocolMessage} + its {@code signed_message}, the
 * aggregate verification key (AVK) and the STM {@code multi_signature} that signs the message, the
 * chain link ({@code previous_hash} + the next-AVK part of the message), and — for the chain root —
 * a {@code genesis_signature}.
 *
 * <p>This is the data model (ADR-0013 Tier 2, increment 1). The AVK and multi-signature are kept as
 * hex for now and structurally decoded + cryptographically verified by the forthcoming STM verifier
 * (Merkle commitment + BLS multi-signature over {@link ProtocolMessage#computeHash()}).
 *
 * @param aggregateVerificationKeyHex the AVK, hex-of-JSON ({@code {mt_commitment:{root,nr_leaves},
 *     total_stake}})
 * @param multiSignatureHex the serialized concatenation {@code StmAggrSig}, hex
 * @param genesisSignatureHex the genesis signature over the AVK (non-empty only for the chain root)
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
    Parameters parameters) {

  /** The STM security parameters: quorum {@code k}, security {@code m}, lottery {@code phi_f}. */
  public record Parameters(int k, int m, double phiF) {}

  /** True for the chain root (a genesis certificate carries a genesis signature, no multi-sig). */
  public boolean isGenesis() {
    return !genesisSignatureHex.isEmpty();
  }

  public static MithrilCertificate parse(byte[] json) {
    return fromJson(MithrilJson.parse(new String(json, StandardCharsets.UTF_8)));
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
        (long) ((Number) c.get("epoch")).doubleValue(),
        protocolMessage,
        str(c.get("signed_message"), "signed_message"),
        str(c.get("aggregate_verification_key"), "aggregate_verification_key"),
        str(c.get("multi_signature"), "multi_signature"),
        c.get("genesis_signature") instanceof String g ? g : "",
        parameters);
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

  private static int intOf(Object v, String name) {
    if (!(v instanceof Number n)) {
      throw new IllegalArgumentException("certificate parameter " + name + " is not a number");
    }
    return (int) n.doubleValue();
  }
}
