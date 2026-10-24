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

import com.zw3rk.bean.diagnostics.mithril.MithrilStmVerifier;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.List;
import java.util.Optional;

/**
 * The Mithril STM <b>single-signature</b> produce pipeline (design phase S4, {@code
 * lode/plan/bean-native-mithril.md} §4). Pure and side-effect-free — it takes the entity's {@code
 * entity_type} beacon, the protocol message, the epoch's registered signer set and this signer's
 * key, and returns the {@code /register-signatures} body if the lottery is won (or empty if lost).
 * This is the offline closed loop's core: everything it produces is verifiable by bean's own {@link
 * MithrilBls#verify} + {@link Lottery} at the exact preimage the aggregator would use.
 *
 * <p><b>Entity-agnostic.</b> The lottery, AVK, single signature and {@code signer_index} are
 * identical for every signed entity; entities differ only in (a) their {@link ProtocolMessage}
 * content and (b) their {@code entity_type} beacon. Two message builders cover bean's targets:
 * {@link #cardanoDatabaseMessage} (seed parts + the {@code cardano_database_merkle_root} — needs a
 * from-genesis immutable digest, S2) and {@link #mithrilStakeDistributionMessage} (the seed parts
 * <b>only</b> — no digest, so it works on a snapshot-bootstrapped store).
 *
 * <p>The signed preimage is {@code protocolMessage.computeHash()} (an ASCII hex string, the
 * certificate's {@code signed_message}) concatenated with the AVK Merkle {@code root} — exactly the
 * {@code msgp = signed_message ‖ avk_root} that the proven verify side ({@link MithrilStmVerifier})
 * rebuilds. The lottery runs over {@code i ∈ [0, m)} with the epoch's {@code phi_f}, this signer's
 * stake, and the AVK's total stake.
 */
final class MithrilSingleSignature {

  private MithrilSingleSignature() {}

  /**
   * Build the {@code CardanoDatabase} protocol message from its parts: the entity-specific {@code
   * cardano_database_merkle_root} (from {@link MithrilImmutableDigester}) plus the seed parts every
   * message carries (the next epoch's AVK, next protocol parameters JSON, and current epoch) that
   * the aggregator's open message publishes. Iterated in {@link ProtocolMessage.PartKey} order by
   * {@link ProtocolMessage#computeHash()}.
   */
  static ProtocolMessage cardanoDatabaseMessage(
      long currentEpoch,
      String cardanoDatabaseMerkleRoot,
      String nextAggregateVerificationKey,
      String nextProtocolParametersJson) {
    EnumMap<ProtocolMessage.PartKey, String> parts =
        seedParts(currentEpoch, nextAggregateVerificationKey, nextProtocolParametersJson);
    parts.put(ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT, cardanoDatabaseMerkleRoot);
    return new ProtocolMessage(parts);
  }

  /**
   * Build the {@code MithrilStakeDistribution} protocol message. Upstream {@code
   * MithrilStakeDistributionSignableBuilder::compute_protocol_message} returns {@code
   * ProtocolMessage::new()} — an <b>empty</b> entity part ({@code
   * signable_builder/mithril_stake_distribution.rs} @ {@code e5f3c86b}) — so the whole message is
   * exactly the seed parts the seed builder injects into every message ({@code
   * signable_seed_builder.rs}): {@code next_aggregate_verification_key}, {@code
   * next_protocol_parameters}, {@code current_epoch}. There is <b>no immutable-file digest</b>,
   * which is precisely why a Mithril-snapshot-bootstrapped node can sign this entity (it has σ —
   * hence the AVK — but not a from-genesis {@code ImmutableDb} to fold into a {@code
   * CardanoDatabase} root).
   */
  static ProtocolMessage mithrilStakeDistributionMessage(
      long currentEpoch, String nextAggregateVerificationKey, String nextProtocolParametersJson) {
    return new ProtocolMessage(
        seedParts(currentEpoch, nextAggregateVerificationKey, nextProtocolParametersJson));
  }

  /** The three common seed parts every message carries (the seed builder's output). */
  private static EnumMap<ProtocolMessage.PartKey, String> seedParts(
      long currentEpoch, String nextAggregateVerificationKey, String nextProtocolParametersJson) {
    EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
    parts.put(
        ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY, nextAggregateVerificationKey);
    parts.put(ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS, nextProtocolParametersJson);
    parts.put(ProtocolMessage.PartKey.CURRENT_EPOCH, Long.toString(currentEpoch));
    return parts;
  }

  /**
   * Run the STM lottery for {@code protocolMessage} and, if won, produce the {@code
   * /register-signatures} body for the given {@code entityTypeJson} beacon (see {@link
   * MithrilSignerWire#entityTypeCardanoDatabaseJson}/{@link
   * MithrilSignerWire#entityTypeMithrilStakeDistributionJson}). Returns empty on {@code
   * LotteryLost} (this signer won no index this round — the normal case for a minority-stake signer
   * on a given beacon).
   *
   * @param entityTypeJson the {@code entity_type} beacon JSON this signature is for
   * @param signerSet the epoch's full registered signer set (each party's {@code vk96} + stake),
   *     including this signer — the AVK is built over it and the signer's index/stake read from it.
   * @param ownVk96 this signer's 96-byte concatenation verification key (locates it in the set)
   * @param blsSecretKey this signer's 32-byte Mithril BLS secret key for the epoch
   */
  static Optional<String> build(
      String entityTypeJson,
      ProtocolMessage protocolMessage,
      List<MithrilAvk.Party> signerSet,
      byte[] ownVk96,
      byte[] blsSecretKey,
      SignerAggregatorClient.ProtocolParams params,
      String partyId) {
    MithrilAvk.Avk avk = MithrilAvk.build(signerSet);
    int signerIndex = MithrilAvk.signerIndex(avk, ownVk96);
    return build(entityTypeJson, protocolMessage, blsSecretKey, params, partyId, avk, signerIndex);
  }

  /**
   * {@link #build(String, ProtocolMessage, List, byte[], byte[],
   * SignerAggregatorClient.ProtocolParams, String)} over a precomputed aggregate verification key
   * and signer index — for callers that already hold the epoch's cached AVK (the AVK build walks
   * the whole signer set, so rebuilding it every signing tick is pure overhead).
   */
  static Optional<String> build(
      String entityTypeJson,
      ProtocolMessage protocolMessage,
      byte[] blsSecretKey,
      SignerAggregatorClient.ProtocolParams params,
      String partyId,
      MithrilAvk.Avk avk,
      int signerIndex) {
    long ownStake = avk.ordered().get(signerIndex).stake();

    String signedMessageHex = protocolMessage.computeHash();
    byte[] msg = signedMessageHex.getBytes(StandardCharsets.US_ASCII);

    Optional<MithrilBls.SingleSignature> maybe =
        MithrilBls.createSingleSignature(
            blsSecretKey, msg, avk.root(), params.m(), params.phiF(), ownStake, avk.totalStake());
    if (maybe.isEmpty()) {
      return Optional.empty(); // LotteryLost — nothing to submit this round
    }
    MithrilBls.SingleSignature signature = maybe.get();
    String body =
        MithrilSignerWire.registerSignatureBody(
            entityTypeJson,
            partyId,
            signature.sigma(),
            signature.wonIndexes(),
            signerIndex,
            signedMessageHex);
    return Optional.of(body);
  }
}
