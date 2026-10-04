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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import org.junit.jupiter.api.Test;

/**
 * {@link SignerAggregatorClient.ProtocolConfiguration}'s parser, pinned to the real {@code GET
 * /protocol-configuration/{epoch}} wire shape (interface freeze S0, plan §4 I4; {@code
 * data/mithril/mainnet-protocol-configuration_659.json}, scratchpad, fetched 2026-10-04). This is
 * the fix M2 (REVIEW) asks for: these are the parameters for signing at {@code epoch + 1}, distinct
 * from {@code /epoch-settings.signer_registration_protocol} (the registration parameters for {@code
 * epoch + 2}) — bean's current fallback.
 */
final class SignerAggregatorClientProtocolConfigurationTest {

  // data/mithril/mainnet-protocol-configuration_659.json, verbatim.
  private static final String REAL_659 =
      "{\"protocol_parameters\":{\"k\":1944,\"m\":16948,\"phi_f\":0.2},"
          + "\"cardano_transactions_signing_config\":{\"security_parameter\":100,\"step\":30},"
          + "\"cardano_blocks_transactions_signing_config\":{\"security_parameter\":5,\"step\":15},"
          + "\"available_signed_entity_types\":[\"MithrilStakeDistribution\",\"CardanoStakeDistribution\","
          + "\"CardanoDatabase\",\"CardanoTransactions\"]}";

  @Test
  void parsesTheRealMainnet659Shape() {
    SignerAggregatorClient.ProtocolConfiguration pc =
        SignerAggregatorClient.ProtocolConfiguration.parse(DiagnosticsJson.parse(REAL_659));
    assertEquals(1944L, pc.protocolParameters().k());
    assertEquals(16948L, pc.protocolParameters().m());
    assertEquals(0.2, pc.protocolParameters().phiF(), 1e-12);
    assertTrue(pc.cardanoTransactionsSigningConfig().isPresent());
    assertEquals(100L, pc.cardanoTransactionsSigningConfig().get().securityParameter());
    assertEquals(30L, pc.cardanoTransactionsSigningConfig().get().step());
    assertTrue(pc.cardanoBlocksTransactionsSigningConfig().isPresent());
    assertEquals(5L, pc.cardanoBlocksTransactionsSigningConfig().get().securityParameter());
    assertEquals(15L, pc.cardanoBlocksTransactionsSigningConfig().get().step());
    assertEquals(
        java.util.List.of(
            "MithrilStakeDistribution",
            "CardanoStakeDistribution",
            "CardanoDatabase",
            "CardanoTransactions"),
        pc.availableSignedEntityTypes());
    assertTrue(pc.allows("CardanoTransactions"));
    assertFalse(pc.allows("CardanoBlocksTransactions"));
  }

  @Test
  void cardanoBlocksTransactionsSigningConfigIsAbsentWhenTheFieldIsMissing() {
    String json =
        "{\"protocol_parameters\":{\"k\":1,\"m\":2,\"phi_f\":0.5},"
            + "\"cardano_transactions_signing_config\":{\"security_parameter\":10,\"step\":5},"
            + "\"available_signed_entity_types\":[\"MithrilStakeDistribution\"]}";
    SignerAggregatorClient.ProtocolConfiguration pc =
        SignerAggregatorClient.ProtocolConfiguration.parse(DiagnosticsJson.parse(json));
    assertTrue(pc.cardanoBlocksTransactionsSigningConfig().isEmpty());
  }

  @Test
  void cardanoTransactionsSigningConfigIsAbsentWhenTheFieldIsMissing() {
    // REVIEW M9/M2: upstream declares this field Optional (#[serde(skip_serializing_if =
    // "Option::is_none")] pub cardano_transactions_signing_config: Option<...>,
    // mithril-common/src/messages/protocol_configuration.rs:17-18 @ 3f6cb73f) — the pre-REVIEW
    // parser wrongly required it and threw IllegalArgumentException when an aggregator omitted it,
    // which would have surfaced as an unchecked tick ERROR on every call to
    // protocolConfiguration().
    String json =
        "{\"protocol_parameters\":{\"k\":1,\"m\":2,\"phi_f\":0.5},"
            + "\"available_signed_entity_types\":[\"MithrilStakeDistribution\"]}";
    SignerAggregatorClient.ProtocolConfiguration pc =
        SignerAggregatorClient.ProtocolConfiguration.parse(DiagnosticsJson.parse(json));
    assertTrue(pc.cardanoTransactionsSigningConfig().isEmpty());
  }

  @Test
  void parseThrowsWhenAvailableSignedEntityTypesIsMissing() {
    // REVIEW M9: upstream marks this field required (minItems 1; openapi.yaml:1137-1139 lists only
    // protocol_parameters + available_signed_entity_types as required) — the pre-REVIEW parser
    // silently defaulted a missing/malformed field to an empty list, so allows() answered false for
    // EVERY entity with no signal why. A missing required gate must be loud.
    String json =
        "{\"protocol_parameters\":{\"k\":1,\"m\":2,\"phi_f\":0.5},"
            + "\"cardano_transactions_signing_config\":{\"security_parameter\":10,\"step\":5}}";
    assertThrows(
        IllegalArgumentException.class,
        () -> SignerAggregatorClient.ProtocolConfiguration.parse(DiagnosticsJson.parse(json)));
  }

  @Test
  void parseThrowsWhenAvailableSignedEntityTypesIsEmptyOrNonString() {
    // REVIEW round-4: the round-3 fix above closed the MISSING-field case but left two siblings
    // that fail the exact same way (allows() silently false for every entity, no signal why) —
    // upstream declares this array minItems:1 (openapi.yaml:1150 @ 3f6cb73f) and every element a
    // SignedEntityTypes string (openapi.yaml:1148-1149 @ 3f6cb73f).
    String emptyList =
        "{\"protocol_parameters\":{\"k\":1,\"m\":2,\"phi_f\":0.5},"
            + "\"available_signed_entity_types\":[]}";
    assertThrows(
        IllegalArgumentException.class,
        () -> SignerAggregatorClient.ProtocolConfiguration.parse(DiagnosticsJson.parse(emptyList)));

    String nonStringElement =
        "{\"protocol_parameters\":{\"k\":1,\"m\":2,\"phi_f\":0.5},"
            + "\"available_signed_entity_types\":[\"MithrilStakeDistribution\",1]}";
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SignerAggregatorClient.ProtocolConfiguration.parse(
                DiagnosticsJson.parse(nonStringElement)));
  }

  @Test
  void artifactsDefaultsToEmptyUnlessOverridden() throws Exception {
    // REVIEW round-4 gap fix (plan §4 I4): artifacts(SignedEntityKind) joins the other three I4
    // additions as a default interface method — same compile-time guarantee as
    // defaultInterfaceMethodsAreEmptyUnlessOverridden below, kept as a separate test rather than
    // editing that one.
    SignerAggregatorClient minimal =
        new SignerAggregatorClient() {
          @Override
          public EpochSettings epochSettings() {
            throw new UnsupportedOperationException();
          }

          @Override
          public AggregatorFeatures features() {
            throw new UnsupportedOperationException();
          }

          @Override
          public void registerSigner(String jsonBody) {
            throw new UnsupportedOperationException();
          }

          @Override
          public SignatureOutcome registerSignatures(String jsonBody) {
            throw new UnsupportedOperationException();
          }

          @Override
          public RegistrationRound registeredSigners(long epoch) {
            throw new UnsupportedOperationException();
          }
        };
    for (SignedEntityKind kind : SignedEntityKind.values()) {
      assertTrue(minimal.artifacts(kind).isEmpty());
    }
  }

  @Test
  void defaultInterfaceMethodsAreEmptyUnlessOverridden() throws Exception {
    // Any pre-existing test double implementing SignerAggregatorClient (none of which this S0
    // change may edit) must keep compiling untouched — these three methods MUST be default.
    SignerAggregatorClient minimal =
        new SignerAggregatorClient() {
          @Override
          public EpochSettings epochSettings() {
            throw new UnsupportedOperationException();
          }

          @Override
          public AggregatorFeatures features() {
            throw new UnsupportedOperationException();
          }

          @Override
          public void registerSigner(String jsonBody) {
            throw new UnsupportedOperationException();
          }

          @Override
          public SignatureOutcome registerSignatures(String jsonBody) {
            throw new UnsupportedOperationException();
          }

          @Override
          public RegistrationRound registeredSigners(long epoch) {
            throw new UnsupportedOperationException();
          }
        };
    assertTrue(minimal.protocolConfiguration(659).isEmpty());
    assertTrue(minimal.certificates().isEmpty());
    assertTrue(minimal.certificate("deadbeef").isEmpty());
  }
}
