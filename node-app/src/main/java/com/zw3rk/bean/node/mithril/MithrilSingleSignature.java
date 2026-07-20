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
import java.util.EnumMap;
import java.util.List;
import java.util.Optional;

/**
 * The Mithril STM <b>single-signature</b> produce pipeline for a {@code CardanoDatabase} beacon
 * (design phase S4, {@code lode/plan/bean-native-mithril.md} §4). Pure and side-effect-free — it
 * takes the beacon, the protocol message, the epoch's registered signer set and this signer's key,
 * and returns the {@code /register-signatures} body if the lottery is won (or empty if lost). This
 * is the offline closed loop's core: everything it produces is verifiable by bean's own {@link
 * MithrilBls#verify} + {@link Lottery} at the exact preimage the aggregator would use.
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
    EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
    parts.put(
        ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY, nextAggregateVerificationKey);
    parts.put(ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS, nextProtocolParametersJson);
    parts.put(ProtocolMessage.PartKey.CURRENT_EPOCH, Long.toString(currentEpoch));
    parts.put(ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT, cardanoDatabaseMerkleRoot);
    return new ProtocolMessage(parts);
  }

  /**
   * Run the STM lottery for {@code beacon}'s {@code protocolMessage} and, if won, produce the
   * {@code /register-signatures} body. Returns empty on {@code LotteryLost} (this signer won no
   * index this round — the normal case for a minority-stake signer on a given beacon).
   *
   * @param signerSet the epoch's full registered signer set (each party's {@code vk96} + stake),
   *     including this signer — the AVK is built over it and the signer's index/stake read from it.
   * @param ownVk96 this signer's 96-byte concatenation verification key (locates it in the set)
   * @param blsSecretKey this signer's 32-byte Mithril BLS secret key for the epoch
   */
  static Optional<String> build(
      MithrilBeacon beacon,
      ProtocolMessage protocolMessage,
      List<MithrilAvk.Party> signerSet,
      byte[] ownVk96,
      byte[] blsSecretKey,
      SignerAggregatorClient.ProtocolParams params,
      String partyId) {
    MithrilAvk.Avk avk = MithrilAvk.build(signerSet);
    int signerIndex = MithrilAvk.signerIndex(avk, ownVk96);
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
        MithrilSignerWire.registerCardanoDatabaseSignatureBody(
            beacon.epoch(),
            beacon.immutableFileNumber(),
            partyId,
            signature.sigma(),
            signature.wonIndexes(),
            signerIndex,
            signedMessageHex);
    return Optional.of(body);
  }
}
