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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import org.junit.jupiter.api.Test;

/**
 * ZD89 / ZD90 / ZD91: a present-but-malformed aggregator answer is loud (IllegalArgumentException,
 * which the tick logs) instead of being folded into "absent", "no rows" or "nothing advertised".
 */
final class Regression_zd89_zd90_zd91_malformed_responses {

  private static Object json(String s) {
    return DiagnosticsJson.parse(s);
  }

  private static final String PC_HEAD =
      "{\"protocol_parameters\":{\"k\":5,\"m\":10,\"phi_f\":0.5},"
          + "\"available_signed_entity_types\":[\"CardanoTransactions\"]";

  @Test
  void zd89_absentOrNullSigningConfigIsEmpty() {
    var pc = SignerAggregatorClient.ProtocolConfiguration.parse(json(PC_HEAD + "}"));
    assertTrue(pc.cardanoTransactionsSigningConfig().isEmpty());
    var pcNull =
        SignerAggregatorClient.ProtocolConfiguration.parse(
            json(PC_HEAD + ",\"cardano_transactions_signing_config\":null}"));
    assertTrue(pcNull.cardanoTransactionsSigningConfig().isEmpty());
  }

  @Test
  void zd89_presentButNonObjectSigningConfigIsLoud() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SignerAggregatorClient.ProtocolConfiguration.parse(
                json(PC_HEAD + ",\"cardano_transactions_signing_config\":\"junk\"}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SignerAggregatorClient.ProtocolConfiguration.parse(
                json(PC_HEAD + ",\"cardano_blocks_transactions_signing_config\":[1]}")));
  }

  private static final String ES_HEAD =
      "{\"epoch\":10,\"signer_registration_protocol\":{\"k\":5,\"m\":10,\"phi_f\":0.5}";

  @Test
  void zd90_wellFormedSignersParse() {
    var es =
        SignerAggregatorClient.EpochSettings.parse(
            json(
                ES_HEAD
                    + ",\"current_signers\":[{\"party_id\":\"a\",\"verification_key\":\"k\"}],"
                    + "\"next_signers\":[{\"party_id\":\"b\",\"verification_key\":\"k2\"}]}"));
    assertEquals(1, es.currentSigners().size());
    assertEquals("b", es.nextSigners().get(0).partyId());
  }

  @Test
  void zd90_malformedNextSignerRowIsLoud() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SignerAggregatorClient.EpochSettings.parse(
                json(
                    ES_HEAD
                        + ",\"current_signers\":[],"
                        + "\"next_signers\":[{\"party_id\":\"b\"}]}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SignerAggregatorClient.EpochSettings.parse(
                json(ES_HEAD + ",\"current_signers\":[\"x\"],\"next_signers\":[]}")));
  }

  @Test
  void zd90_malformedRegistrationRowIsLoud() {
    var ok =
        SignerAggregatorClient.RegistrationRound.parse(
            json(
                "{\"registered_at\":1,\"signing_at\":3,"
                    + "\"registrations\":[{\"party_id\":\"a\",\"stake\":5}]}"));
    assertEquals(1, ok.registrations().size());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SignerAggregatorClient.RegistrationRound.parse(
                json(
                    "{\"registered_at\":1,\"signing_at\":3,"
                        + "\"registrations\":[{\"party_id\":\"a\"}]}")));
  }

  @Test
  void zd91_malformedFeaturesAreLoud() {
    var ok =
        SignerAggregatorClient.AggregatorFeatures.parse(
            json("{\"capabilities\":{\"signed_entity_types\":[\"CardanoDatabase\"]}}"));
    assertTrue(ok.signs("CardanoDatabase"));
    assertThrows(
        IllegalArgumentException.class,
        () -> SignerAggregatorClient.AggregatorFeatures.parse(json("{}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SignerAggregatorClient.AggregatorFeatures.parse(
                json("{\"capabilities\":{\"signed_entity_types\":\"CardanoDatabase\"}}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SignerAggregatorClient.AggregatorFeatures.parse(
                json("{\"capabilities\":{\"signed_entity_types\":[1]}}")));
  }
}
