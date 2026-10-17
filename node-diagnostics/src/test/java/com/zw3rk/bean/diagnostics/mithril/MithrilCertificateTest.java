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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilCertificate} parsing + {@link ProtocolMessage#computeHash()} (the {@code
 * signed_message} the STM multi-signature signs). Anchored to a vendored REAL pre-release-preview
 * certificate ({@code src/test/resources/mithril/real-preview-certificate.json}): the computed hash
 * must equal the certificate's own {@code signed_message}. Upstream {@code
 * ProtocolMessage::compute_hash} = SHA-256 over each part's {@code key.to_string() ‖ value}
 * iterated in {@code BTreeMap<ProtocolMessagePartKey>} (enum-declaration) order.
 */
final class MithrilCertificateTest {

  private static byte[] resource(String name) throws IOException {
    try (var in = MithrilCertificateTest.class.getResourceAsStream("/mithril/" + name)) {
      if (in == null) {
        throw new IOException("missing test resource: /mithril/" + name);
      }
      return in.readAllBytes();
    }
  }

  @Test
  void computesSignedMessageOfRealCertificate() throws IOException {
    MithrilCertificate cert = MithrilCertificate.parse(resource("real-preview-certificate.json"));
    assertEquals(
        cert.signedMessage(),
        cert.protocolMessage().computeHash(),
        "computed protocol-message hash must equal the certificate's signed_message");
  }

  @Test
  void parsesRealCertificateFields() throws IOException {
    MithrilCertificate cert = MithrilCertificate.parse(resource("real-preview-certificate.json"));
    assertEquals(1329, cert.epoch());
    assertEquals(5, cert.parameters().k());
    assertEquals(100, cert.parameters().m());
    assertEquals(0.7, cert.parameters().phiF(), 1e-12);
    assertTrue(
        cert.genesisSignatureHex().isEmpty(), "a standard (non-genesis) cert has no genesis sig");
    assertEquals(
        "8dc132940654fff604cb181aea127196a523ddbf4a423d86d6d7fd4077533ea3", cert.previousHash());
    // The aggregate verification key + multi-signature are carried verbatim (hex) for Tier-2
    // verify.
    assertTrue(cert.aggregateVerificationKeyHex().length() > 0);
    assertTrue(cert.multiSignatureHex().length() > 0);
  }

  @Test
  void verifiesRealCertificateMultiSignature() throws IOException {
    // The end-to-end anchor: a real pre-release-preview certificate's STM multi-signature must
    // verify against its protocol message — exercising the whole pipeline (lottery, BLS eval +
    // aggregate, AVK Merkle batch path, the codec) on genuine aggregator output.
    MithrilCertificate cert = MithrilCertificate.parse(resource("real-preview-certificate.json"));
    assertTrue(
        MithrilStmVerifier.verify(cert),
        "the real certificate's STM multi-signature must verify end-to-end");
  }

  @Test
  void verifiesRealMainnetMultiSignerCertificate() throws IOException {
    // Differential: a real MAINNET cert — 58 signers, a 237-leaf AVK with a 49-value Merkle batch
    // path, params k=1944/m=16948/phi_f=0.2 — exercises the multi-signer batched-BLS scalar
    // weighting + MSM, the multi-leaf Merkle batch path (sibling-pair + padding), and non-preview
    // parameters, none of which the single-signer preview cert touched.
    MithrilCertificate cert = MithrilCertificate.parse(resource("real-mainnet-certificate.json"));
    assertTrue(
        MithrilStmVerifier.verify(cert),
        "the real mainnet multi-signer certificate must verify end-to-end");
  }

  @Test
  void protocolParametersComputeHashMatchesUpstream() throws IOException {
    // Real-data anchor for ProtocolParameters::compute_hash (k_be64 ‖ m_be64 ‖ phi_f_U8F24_be32):
    // the params are stable across this boundary, so computeHash(current params) equals the cert's
    // own signed next_protocol_parameters — the value the next epoch's certs chain against.
    MithrilCertificate cert = MithrilCertificate.parse(resource("real-preview-certificate.json"));
    String nextParams =
        cert.protocolMessage().part(ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS).orElseThrow();
    assertEquals(
        nextParams,
        cert.parameters().computeHash(),
        "computeHash must match upstream's next_protocol_parameters on real data");
  }

  @Test
  void rejectsTamperedSignedMessage() throws IOException {
    // Adversarial: flip a nibble in signed_message → the multi-signature is over a different
    // message, so the STM verify (lottery eval + BLS aggregate over msgp) must reject it.
    String json =
        new String(resource("real-preview-certificate.json"), StandardCharsets.UTF_8)
            .replace("\"signed_message\":\"0a2b8981", "\"signed_message\":\"0a2b8982");
    MithrilCertificate tampered = MithrilCertificate.parse(json.getBytes(StandardCharsets.UTF_8));
    assertFalse(MithrilStmVerifier.verify(tampered), "a tampered signed_message must not verify");
  }

  @Test
  void parsesCardanoDatabaseBeaconForBinding() throws IOException {
    // The beacon (epoch + immutable_file_number) bean binds the verified cert to the loaded
    // snapshot with. Parsed from signed_entity_type.CardanoDatabase, confirmed on real data.
    MithrilCertificate.CardanoDatabaseBeacon preview =
        MithrilCertificate.parse(resource("real-preview-certificate.json")).cardanoDatabaseBeacon();
    assertNotNull(preview, "a Cardano-database cert carries a beacon");
    assertEquals(1329, preview.epoch());
    assertEquals(26577, preview.immutableFileNumber());

    MithrilCertificate.CardanoDatabaseBeacon mainnet =
        MithrilCertificate.parse(resource("real-mainnet-certificate.json")).cardanoDatabaseBeacon();
    assertNotNull(mainnet);
    assertEquals(637, mainnet.epoch());
    assertEquals(8789, mainnet.immutableFileNumber());
  }

  @Test
  void partOrderingFollowsEnumNotInsertionOrder() {
    // current_epoch (ordinal 5) must hash before cardano_database_merkle_root (ordinal 10),
    // regardless of insertion order — the BTreeMap order upstream uses.
    ProtocolMessage a =
        ProtocolMessage.of(
            new Object[][] {
              {ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT, "root"},
              {ProtocolMessage.PartKey.CURRENT_EPOCH, "42"}
            });
    ProtocolMessage b =
        ProtocolMessage.of(
            new Object[][] {
              {ProtocolMessage.PartKey.CURRENT_EPOCH, "42"},
              {ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT, "root"}
            });
    assertEquals(a.computeHash(), b.computeHash(), "iteration must be canonical (enum order)");
  }

  @Test
  void rejectsInvalidStmParametersAndInvalidTotalStake() throws IOException {
    MithrilCertificate valid = MithrilCertificate.parse(resource("real-preview-certificate.json"));
    // Non-positive quorum k or lottery bound m or out-of-range phiF must be rejected.
    for (MithrilCertificate.Parameters badParams :
        java.util.List.of(
            new MithrilCertificate.Parameters(0, 100, 0.7),
            new MithrilCertificate.Parameters(-1, 100, 0.7),
            new MithrilCertificate.Parameters(5, 0, 0.7),
            new MithrilCertificate.Parameters(5, 100, 0.0),
            new MithrilCertificate.Parameters(5, 100, -0.5),
            new MithrilCertificate.Parameters(5, 100, 1.5))) {
      MithrilCertificate withBadParams =
          new MithrilCertificate(
              valid.hash(),
              valid.previousHash(),
              valid.epoch(),
              valid.protocolMessage(),
              valid.signedMessage(),
              valid.aggregateVerificationKeyHex(),
              valid.multiSignatureHex(),
              valid.genesisSignatureHex(),
              badParams,
              valid.cardanoDatabaseBeacon());
      assertFalse(
          MithrilStmVerifier.verify(withBadParams),
          "must reject invalid STM parameters: " + badParams);
    }

    // Tamper total_stake in the AVK JSON to 1 (less than the signer's stake) without changing the
    // Merkle root (so msgp and the BLS signature remain valid).
    String avkJson =
        new String(
            java.util.HexFormat.of().parseHex(valid.aggregateVerificationKeyHex()),
            StandardCharsets.UTF_8);
    String tamperedAvkJson = avkJson.replaceAll("\"total_stake\":\\d+", "\"total_stake\":1");
    String tamperedAvkHex =
        java.util.HexFormat.of().formatHex(tamperedAvkJson.getBytes(StandardCharsets.UTF_8));
    MithrilCertificate withSmallTotalStake =
        new MithrilCertificate(
            valid.hash(),
            valid.previousHash(),
            valid.epoch(),
            valid.protocolMessage(),
            valid.signedMessage(),
            tamperedAvkHex,
            valid.multiSignatureHex(),
            valid.genesisSignatureHex(),
            valid.parameters(),
            valid.cardanoDatabaseBeacon());
    assertFalse(
        MithrilStmVerifier.verify(withSmallTotalStake),
        "must reject AVK where signer stake exceeds totalStake");
  }

  @Test
  void rejectsDuplicateIndicesExcessIndicesMalformedLengthsAndBadMerkleProofBeforeLottery()
      throws IOException {
    MithrilCertificate valid = MithrilCertificate.parse(resource("real-preview-certificate.json"));
    String multiSigJson =
        new String(
            java.util.HexFormat.of().parseHex(valid.multiSignatureHex()), StandardCharsets.UTF_8);

    // 1. Duplicate lottery index within a single SingleSignature.indexes() array rejected before
    // lottery evaluation.
    String dupIndexHex =
        java.util.HexFormat.of()
            .formatHex(
                multiSigJson
                    .replace("\"indexes\":[1,17,21,23,73]", "\"indexes\":[1,1,17,21,23,73]")
                    .getBytes(StandardCharsets.UTF_8));
    MithrilStmVerifier.LOTTERY_CALLS.set(0);
    assertFalse(
        MithrilStmVerifier.verify(
            new MithrilCertificate(
                valid.hash(),
                valid.previousHash(),
                valid.epoch(),
                valid.protocolMessage(),
                valid.signedMessage(),
                valid.aggregateVerificationKeyHex(),
                dupIndexHex,
                valid.genesisSignatureHex(),
                valid.parameters(),
                valid.cardanoDatabaseBeacon())));
    assertEquals(
        0L,
        MithrilStmVerifier.LOTTERY_CALLS.get(),
        "duplicate lottery index must be rejected before lottery evaluation");

    // 2. indexes().length > m + 1 rejected before lottery evaluation (5 indices > m+1 = 4).
    MithrilStmVerifier.LOTTERY_CALLS.set(0);
    assertFalse(
        MithrilStmVerifier.verify(
            new MithrilCertificate(
                valid.hash(),
                valid.previousHash(),
                valid.epoch(),
                valid.protocolMessage(),
                valid.signedMessage(),
                valid.aggregateVerificationKeyHex(),
                valid.multiSignatureHex(),
                valid.genesisSignatureHex(),
                new MithrilCertificate.Parameters(2, 3, 0.7),
                valid.cardanoDatabaseBeacon())));
    assertEquals(
        0L,
        MithrilStmVerifier.LOTTERY_CALLS.get(),
        "indexes().length > m + 1 must be rejected before lottery evaluation");

    // 3a. Malformed sigma byte length (49 bytes instead of 48) rejected before lottery evaluation.
    String badSigmaHex =
        java.util.HexFormat.of()
            .formatHex(
                multiSigJson
                    .replace("\"sigma\":[", "\"sigma\":[0,")
                    .getBytes(StandardCharsets.UTF_8));
    MithrilStmVerifier.LOTTERY_CALLS.set(0);
    assertFalse(
        MithrilStmVerifier.verify(
            new MithrilCertificate(
                valid.hash(),
                valid.previousHash(),
                valid.epoch(),
                valid.protocolMessage(),
                valid.signedMessage(),
                valid.aggregateVerificationKeyHex(),
                badSigmaHex,
                valid.genesisSignatureHex(),
                valid.parameters(),
                valid.cardanoDatabaseBeacon())));
    assertEquals(
        0L,
        MithrilStmVerifier.LOTTERY_CALLS.get(),
        "malformed sigma length must be rejected before lottery evaluation");

    // 3b. Malformed pk byte length (97 bytes instead of 96) rejected before lottery evaluation.
    String badPkHex =
        java.util.HexFormat.of()
            .formatHex(
                multiSigJson.replace(",[[167,77,", ",[[0,167,77,").getBytes(StandardCharsets.UTF_8));
    MithrilStmVerifier.LOTTERY_CALLS.set(0);
    assertFalse(
        MithrilStmVerifier.verify(
            new MithrilCertificate(
                valid.hash(),
                valid.previousHash(),
                valid.epoch(),
                valid.protocolMessage(),
                valid.signedMessage(),
                valid.aggregateVerificationKeyHex(),
                badPkHex,
                valid.genesisSignatureHex(),
                valid.parameters(),
                valid.cardanoDatabaseBeacon())));
    assertEquals(
        0L,
        MithrilStmVerifier.LOTTERY_CALLS.get(),
        "malformed pk length must be rejected before lottery evaluation");

    // 4. verifyBatchMembership failure short-circuits before lottery evaluation.
    String badMerkleHex =
        java.util.HexFormat.of()
            .formatHex(
                multiSigJson
                    .replace("\"batch_proof\":{\"values\":[[38,7,", "\"batch_proof\":{\"values\":[[39,7,")
                    .getBytes(StandardCharsets.UTF_8));
    MithrilStmVerifier.LOTTERY_CALLS.set(0);
    assertFalse(
        MithrilStmVerifier.verify(
            new MithrilCertificate(
                valid.hash(),
                valid.previousHash(),
                valid.epoch(),
                valid.protocolMessage(),
                valid.signedMessage(),
                valid.aggregateVerificationKeyHex(),
                badMerkleHex,
                valid.genesisSignatureHex(),
                valid.parameters(),
                valid.cardanoDatabaseBeacon())));
    assertEquals(
        0L,
        MithrilStmVerifier.LOTTERY_CALLS.get(),
        "batch Merkle membership failure must short-circuit before lottery evaluation");
  }
}
