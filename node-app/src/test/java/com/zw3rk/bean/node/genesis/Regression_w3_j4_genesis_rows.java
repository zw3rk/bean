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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** Wave 3 batch J4 genesis rows: AD138 (whole-number scalars) and AD139 (pool margin contract). */
final class Regression_w3_j4_genesis_rows {

  private static String preview() throws IOException {
    try (InputStream in =
        Regression_w3_j4_genesis_rows.class.getResourceAsStream(
            "/genesis/preview-shelley-genesis.json")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  // AD138 (+): the unmodified genesis, and an integral value written with a zero fraction, parse.
  @Test
  void ad138IntegralScalarsStillParse() throws IOException {
    assertEquals(86_400, ShelleyGenesis.parse(preview()).epochLength());
    String json = preview().replace("\"epochLength\": 86400", "\"epochLength\": 86400.0");
    assertEquals(86_400, ShelleyGenesis.parse(json).epochLength());
  }

  // AD138 (-): a fractional epochLength / securityParam / optional eMax is refused, not truncated.
  @Test
  void ad138FractionalScalarIsRefused() throws IOException {
    String p = preview();
    assertThrows(
        IllegalArgumentException.class,
        () -> ShelleyGenesis.parse(p.replace("\"epochLength\": 86400", "\"epochLength\": 86400.5")));
    assertThrows(
        IllegalArgumentException.class,
        () -> ShelleyGenesis.parse(p.replace("\"securityParam\": 432", "\"securityParam\": 432.25")));
    assertThrows(
        IllegalArgumentException.class,
        () -> ShelleyGenesis.parse(p.replace("\"eMax\": 18", "\"eMax\": 18.5")));
  }

  private static final String POOL = "747aca09f322d2dfc56243b839e2d573ab92287684e5e37d66ec0f87";
  private static final String ACCT = "5e81366cb6f3c0d14837614afcea669d51b8be9519eaec4a237504f8";

  private static String poolGenesis(String margin) {
    return "{\"initialFunds\": {}, \"staking\": {\"pools\": {\""
        + POOL
        + "\": {\"pledge\": 0, \"cost\": 0, \"margin\": "
        + margin
        + ", \"accountAddress\": {\"credential\": {\"keyHash\": \""
        + ACCT
        + "\"}}}}, \"stake\": {}}}";
  }

  // AD139 (+): an ordinary fractional margin still converts.
  @Test
  void ad139OrdinaryMarginParses() {
    assertEquals(1, ShelleyGenesisInjection.stakePoolParameters(poolGenesis("0.25")).size());
  }

  // AD139 (-/regression): a scale-19+ in-range margin is an IllegalArgumentException, not a raw
  // ArithmeticException.
  @Test
  void ad139HighScaleMarginKeepsTheIllegalArgumentContract() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ShelleyGenesisInjection.stakePoolParameters(poolGenesis("0.1000000000000000001")));
  }
}
