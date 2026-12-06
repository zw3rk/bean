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

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.node.mithril.SignerAggregatorClient.ProtocolConfiguration.SigningConfig;
import org.junit.jupiter.api.Test;

/**
 * AD65: a {@code {security_parameter, step}} pair is two upstream {@code u64}s; a negative value
 * (which serde refuses) must not silently yield a beacon the aggregator never certifies. Zero is
 * valid upstream (the step is clamped to the block-range length) and stays accepted.
 */
final class Regression_ad65_signing_config_refuses_negative {

  private static SigningConfig parse(String json) {
    return SigningConfig.parse(DiagnosticsJson.parse(json), "cardano_transactions_signing_config");
  }

  @Test
  void validPairParses() {
    SigningConfig c = parse("{\"security_parameter\": 100, \"step\": 30}");
    assertEquals(100L, c.securityParameter());
    assertEquals(30L, c.step());
  }

  @Test
  void zeroIsStillAccepted() {
    SigningConfig c = parse("{\"security_parameter\": 0, \"step\": 0}");
    assertEquals(0L, c.step());
  }

  @Test
  void negativeValuesAreRefused() {
    assertThrows(
        IllegalArgumentException.class, () -> parse("{\"security_parameter\": -1, \"step\": 30}"));
    assertThrows(
        IllegalArgumentException.class, () -> parse("{\"security_parameter\": 100, \"step\": -15}"));
  }
}
