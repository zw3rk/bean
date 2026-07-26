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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.internal.json.DiagnosticsJson;
import org.junit.jupiter.api.Test;

/**
 * {@link SignerAggregatorClient} response parsers pinned to the real mithril wire shapes: the
 * {@code /epoch-settings} golden ({@code epoch_settings.rs} @ {@code e5f3c86b}, {@code
 * signer_registration_protocol = {k,m,phi_f}}, signer entries with {@code party_id} + {@code
 * verification_key}) and the {@code GET /} aggregator-features shape ({@code open_api_version} +
 * {@code capabilities.{signed_entity_types, aggregate_signature_type}}).
 */
final class SignerAggregatorClientTest {

  // The mithril epoch_settings.rs golden CURRENT_JSON (shape-faithful).
  private static final String EPOCH_SETTINGS_JSON =
      """
      {
        "epoch": 10,
        "signer_registration_protocol":  { "k": 500, "m": 10000, "phi_f": 0.65 },
        "current_signers":[{
            "party_id":"123",
            "verification_key":"key_123",
            "verification_key_signature":"signature_123",
            "operational_certificate":"certificate_123",
            "kes_period":12
        }],
        "next_signers": [{
            "party_id":"456",
            "verification_key":"key_456",
            "verification_key_signature":"signature_456",
            "operational_certificate":"certificate_456",
            "kes_period":45
        }],
        "cardano_transactions_signing_config": { "security_parameter": 70, "step": 20 }
      }
      """;

  private static final String FEATURES_JSON =
      """
      {
        "open_api_version": "0.1.61",
        "documentation_url": "https://mithril.network/doc",
        "capabilities": {
          "signed_entity_types": ["CardanoDatabase", "MithrilStakeDistribution", "CardanoTransactions"],
          "aggregate_signature_type": "Concatenation"
        }
      }
      """;

  @Test
  void parsesEpochSettingsParamsAndSignerEntries() {
    SignerAggregatorClient.EpochSettings es =
        SignerAggregatorClient.EpochSettings.parse(DiagnosticsJson.parse(EPOCH_SETTINGS_JSON));
    assertEquals(10L, es.epoch());
    assertEquals(500L, es.params().k());
    assertEquals(10_000L, es.params().m());
    assertEquals(0.65, es.params().phiF(), 1e-12);

    assertEquals(1, es.currentSigners().size());
    assertEquals("123", es.currentSigners().get(0).partyId());
    assertEquals("key_123", es.currentSigners().get(0).verificationKeyHex());
    assertEquals(1, es.nextSigners().size());
    assertEquals("456", es.nextSigners().get(0).partyId());
  }

  @Test
  void parsesAggregatorCapabilities() {
    SignerAggregatorClient.AggregatorFeatures f =
        SignerAggregatorClient.AggregatorFeatures.parse(DiagnosticsJson.parse(FEATURES_JSON));
    assertEquals("0.1.61", f.openApiVersion());
    assertEquals("Concatenation", f.aggregateSignatureType());
    assertTrue(f.signs("CardanoDatabase"), "CardanoDatabase is advertised");
    assertTrue(f.signs("MithrilStakeDistribution"));
    assertFalse(f.signs("CardanoStakeDistribution"), "not advertised here");
  }
}
