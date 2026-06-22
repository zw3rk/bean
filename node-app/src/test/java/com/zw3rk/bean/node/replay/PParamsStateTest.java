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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** P1 of the self-contained from-genesis served-pparams derivation (#47/#49): the Shelley seed. */
final class PParamsStateTest {

  private static String fixture(String path) throws IOException {
    try (InputStream in = PParamsStateTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  void seedsScalarsFromShelleyGenesis() throws IOException {
    ShelleyGenesis g = ShelleyGenesis.parse(fixture("/genesis/preview-shelley-genesis.json"));
    PParamsState s = PParamsState.fromShelley(g);

    assertEquals(44L, s.scalar("txFeePerByte").orElseThrow(), "minFeeA");
    assertEquals(155381L, s.scalar("txFeeFixed").orElseThrow(), "minFeeB");
    assertEquals(65536L, s.scalar("maxBlockBodySize").orElseThrow());
    assertEquals(16384L, s.scalar("maxTxSize").orElseThrow());
    assertEquals(2_000_000L, s.scalar("stakeAddressDeposit").orElseThrow(), "keyDeposit");
    assertEquals(500_000_000L, s.scalar("stakePoolDeposit").orElseThrow(), "poolDeposit");
    assertEquals(340_000_000L, s.scalar("minPoolCost").orElseThrow());
    assertEquals(6L, s.protocolMajor(), "Preview's Shelley-HF protocol version");
    assertTrue(
        s.scalar("govActionDeposit").isEmpty(), "Conway scalars are absent at the Shelley seed");
  }

  @Test
  void withScalarsMergesImmutably() {
    PParamsState s = new PParamsState(Map.of("txFeePerByte", 44L), 6, 0);
    PParamsState s2 = s.withScalars(Map.of("txFeePerByte", 50L, "govActionDeposit", 1_000_000_000L));

    assertEquals(44L, s.scalar("txFeePerByte").orElseThrow(), "original is unchanged");
    assertEquals(50L, s2.scalar("txFeePerByte").orElseThrow(), "existing key overwritten");
    assertEquals(1_000_000_000L, s2.scalar("govActionDeposit").orElseThrow(), "new key added");
  }

  @Test
  void withProtocolVersionBumpsTheVersion() {
    PParamsState s = new PParamsState(Map.of(), 6, 0).withProtocolVersion(9, 0);
    assertEquals(9L, s.protocolMajor());
    assertEquals(0L, s.protocolMinor());
  }
}
