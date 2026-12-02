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

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Mithril certificate-chain verification (mithril-common {@code certificate_verifier.rs}): the
 * chain-of-trust from a certificate back to the pinned genesis verification key. ADR-0013 Tier 2,
 * #12.
 *
 * <p>Soundness rests on three checks, all reusing the STM verifier:
 *
 * <ul>
 *   <li><b>each certificate is stake-certified</b> — its multi-signature verifies over its protocol
 *       message ({@link MithrilStmVerifier}), and {@code signed_message ==
 *       protocol_message.computeHash()};
 *   <li><b>consecutive certificates are cryptographically linked</b> via the AVK: within an epoch
 *       {@code cert.AVK == prev.AVK}; at an epoch boundary {@code cert.AVK ==
 *       prev.protocol_message.next_aggregate_verification_key} — and that next-AVK was itself
 *       signed in {@code prev}'s (stake-certified) message, so the link cannot be forged;
 *   <li><b>the chain root is the genesis certificate</b>, whose Ed25519 {@code genesis_signature}
 *       over {@code signed_message} verifies against the pinned genesis verification key.
 * </ul>
 *
 * The {@code previous_hash} pointer is used to fetch each predecessor; the cryptographic link is
 * the AVK chaining above.
 */
public final class MithrilCertificateChain {

  private MithrilCertificateChain() {}

  /**
   * The maximum number of certificates in a chain (CON-9). A persisted {@code
   * certificate-chain.json} is untrusted input bounded otherwise only by the 64 MiB file cap — tens
   * of thousands of small certificates would stall boot in Blake2b/STM/BLS work. 20,000 matches the
   * aggregator walk cap ({@code MithrilAggregatorClient}) and {@code CertifiedRoots.MAX_CHAIN},
   * orders above any legitimate chain (mainnet chains are ~1,000 certificates), and is overridable
   * with {@code -Dcardano.bean.mithril.verify.maxChainCertificates} for an emergency.
   */
  static int maxChainCertificates() {
    int configured = Integer.getInteger("cardano.bean.mithril.verify.maxChainCertificates", 20_000);
    return configured > 0 ? configured : 20_000;
  }

  /** Verify the genesis (chain-root) certificate against the pinned Ed25519 genesis vkey. */
  public static boolean verifyGenesis(MithrilCertificate genesis, byte[] genesisVerificationKey) {
    if (!genesis.isGenesis()) {
      return false;
    }
    if (!genesis.matchesComputedHash()) {
      return false; // SEC-F-1: the recorded hash must reproduce from the fields
    }
    if (!genesis.signedMessage().equals(genesis.protocolMessage().computeHash())) {
      return false;
    }
    if (!epochMatchesProtocolMessage(genesis)) {
      return false;
    }
    byte[] signature;
    try {
      signature = decodeProtocolKeyHex(genesis.genesisSignatureHex(), 64);
    } catch (RuntimeException malformed) {
      return false;
    }
    return Ed25519.verify(
        genesisVerificationKey,
        genesis.signedMessage().getBytes(StandardCharsets.US_ASCII),
        signature);
  }

  /** Verify a standard (multi-signature) certificate: signed-message consistency + STM. */
  public static boolean verifyStandard(MithrilCertificate cert) {
    return hasValidStandardStructure(cert) && MithrilStmVerifier.verify(cert);
  }

  /** Shared preflight for standalone and chain verification, before expensive STM work. */
  private static boolean hasValidStandardStructure(MithrilCertificate cert) {
    if (cert.isGenesis()) {
      return false;
    }
    if (!cert.matchesComputedHash()) {
      return false; // SEC-F-1: the recorded hash must reproduce from the fields
    }
    if (!cert.signedMessage().equals(cert.protocolMessage().computeHash())) {
      return false;
    }
    if (!epochMatchesProtocolMessage(cert)) {
      return false;
    }
    return true;
  }

  /**
   * Whether {@code cert} chains onto its immediate predecessor {@code prev}: the {@code
   * previous_hash} points at {@code prev}, and the AVK chains (same epoch ⇒ equal AVKs; the next
   * epoch ⇒ {@code cert.AVK} equals {@code prev}'s signed {@code next_aggregate_verification_key}).
   */
  public static boolean linksTo(MithrilCertificate cert, MithrilCertificate prev) {
    if (!cert.previousHash().equals(prev.hash())) {
      return false;
    }
    boolean sameEpoch = cert.epoch() == prev.epoch();
    boolean nextEpoch = cert.epoch() == prev.epoch() + 1;
    if (!sameEpoch && !nextEpoch) {
      return false; // epochs must be the same or adjacent (no gap)
    }
    // CON-5: a genesis certificate's own aggregate verification key and metadata parameters are
    // NOT covered by its Ed25519 genesis_signature (the signed protocol message binds only the
    // current epoch, the NEXT AVK and the NEXT protocol parameters). A same-epoch child chains
    // onto exactly those unsigned fields, so anyone holding the public genesis certificate could
    // substitute an attacker AVK with k=1/m=1/phi_f=1.0 and forge a stake-certified chain. A
    // child of a genesis certificate must therefore arrive via the signed next-epoch handoff
    // (cert.AVK == prev's signed next_aggregate_verification_key, params hashing to the signed
    // next_protocol_parameters), never same-epoch.
    if (prev.isGenesis() && sameEpoch) {
      return false;
    }
    // The AVK chains (the stake distribution hand-off) AND the protocol parameters chain (so an
    // adversarial cert cannot weaken k/m/phi_f to forge a quorum — both are committed in prev's
    // stake-certified message at an epoch boundary, or unchanged within an epoch).
    boolean avkChains =
        sameEpoch
            ? cert.aggregateVerificationKeyHex().equals(prev.aggregateVerificationKeyHex())
            : prev.protocolMessage()
                .part(ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY)
                .map(nextAvk -> nextAvk.equals(cert.aggregateVerificationKeyHex()))
                .orElse(false);
    boolean parametersChain =
        sameEpoch
            ? cert.parameters().chainedEquals(prev.parameters())
            : prev.protocolMessage()
                .part(ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS)
                .map(hash -> hash.equals(cert.parameters().computeHash()))
                .orElse(false);
    return avkChains && parametersChain;
  }

  /**
   * The certificate's {@code current_epoch} protocol-message part must be present and equal its
   * epoch (upstream {@code verify_epoch_matches_protocol_message}).
   */
  private static boolean epochMatchesProtocolMessage(MithrilCertificate cert) {
    return cert.protocolMessage()
        .part(ProtocolMessage.PartKey.CURRENT_EPOCH)
        .map(epoch -> epoch.equals(Long.toString(cert.epoch())))
        .orElse(false);
  }

  /**
   * Verify a full chain, ordered tip → … → genesis: every standard certificate is stake-certified
   * and links onto its successor in the list; the final certificate is the genesis, verified
   * against the pinned vkey.
   */
  public static boolean verifyChain(
      List<MithrilCertificate> tipToGenesis, byte[] genesisVerificationKey) {
    if (tipToGenesis.isEmpty()) {
      return false;
    }
    if (tipToGenesis.size() > maxChainCertificates()) {
      return false; // CON-9: bound boot-time verification work before any per-cert crypto
    }
    int last = tipToGenesis.size() - 1;
    // Pass 1: cheap structural and chain-linkage checks + Ed25519 genesis root verification before
    // any expensive BLS/STM multi-signature verification.
    for (int i = 0; i < last; i++) {
      MithrilCertificate cert = tipToGenesis.get(i);
      if (!hasValidStandardStructure(cert)) {
        return false;
      }
      if (!linksTo(cert, tipToGenesis.get(i + 1))) {
        return false; // a standard certificate must chain onto a present predecessor
      }
    }
    if (!verifyGenesis(tipToGenesis.get(last), genesisVerificationKey)) {
      return false;
    }
    // Pass 2: expensive STM multi-signature verification on each standard certificate.
    for (int i = 0; i < last; i++) {
      if (!MithrilStmVerifier.verify(tipToGenesis.get(i))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Verify a chain persisted as a JSON array of certificates (tip → … → genesis), as {@code make
   * snapshot} fetches it. Throws {@link IllegalArgumentException} on malformed JSON.
   */
  public static boolean verifyChainJson(byte[] chainJson, byte[] genesisVerificationKey) {
    return verifyChain(parseChain(chainJson), genesisVerificationKey);
  }

  /** Parse a persisted chain (JSON array of certificates, tip → … → genesis). */
  public static List<MithrilCertificate> parseChain(byte[] chainJson) {
    Object parsed = DiagnosticsJson.parse(new String(chainJson, StandardCharsets.UTF_8));
    if (!(parsed instanceof List<?> arr)) {
      throw new IllegalArgumentException("certificate chain is not a JSON array");
    }
    if (arr.size() > maxChainCertificates()) {
      throw new IllegalArgumentException(
          "certificate chain exceeds "
              + maxChainCertificates()
              + " certificates — refusing to verify");
    }
    List<MithrilCertificate> chain = new ArrayList<>(arr.size());
    for (Object element : arr) {
      chain.add(MithrilCertificate.fromJson(element));
    }
    return chain;
  }

  static byte[] decodeProtocolKeyHex(String hex, int expectedLength) {
    byte[] raw = HexFormat.of().parseHex(hex.trim());
    if (raw.length == expectedLength) {
      return raw;
    }
    Object parsed = DiagnosticsJson.parse(new String(raw, StandardCharsets.US_ASCII));
    if (!(parsed instanceof List<?> bytes) || bytes.size() != expectedLength) {
      throw new IllegalArgumentException(
          "protocol key hex has neither raw nor JSON-array length " + expectedLength);
    }
    byte[] decoded = new byte[expectedLength];
    for (int i = 0; i < decoded.length; i++) {
      Object elem = bytes.get(i);
      if (!(elem instanceof Long || elem instanceof Integer)) {
        throw new IllegalArgumentException("protocol key byte is not an integral number: " + elem);
      }
      long value = ((Number) elem).longValue();
      if (value < 0 || value > 255) {
        throw new IllegalArgumentException("protocol key byte out of range: " + value);
      }
      decoded[i] = (byte) value;
    }
    return decoded;
  }
}
