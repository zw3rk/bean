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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Parsing the initial constitutional committee from {@code conway-genesis.json} (#48): the
 * committee SOURCE the from-genesis RATIFY best-effort inputs need. Uses inline JSON literals (the
 * exact shape of the Preview/Preprod genesis) so the test has no filesystem dependency.
 */
final class ConwayGenesisCommitteeTest {

  // The single script-hash committee member + 2/3 threshold of the real Preview
  // conway-genesis.json.
  @Test
  void parsesScriptHashMemberAndRationalThreshold() {
    String json =
        """
        { "committee": {
            "members": {
              "scriptHash-ff9babf23fef3f54ec29132c07a8e23807d7b395b143ecd8ff79f4c7": 1000
            },
            "threshold": { "numerator": 2, "denominator": 3 } } }
        """;

    ConwayGenesisCommittee c = ConwayGenesisCommittee.parse(json);

    assertEquals(Ratio.of(2, 3), c.threshold());
    assertEquals(1, c.members().size());
    Credential member =
        Credential.scriptHash(
            HexFormat.of().parseHex("ff9babf23fef3f54ec29132c07a8e23807d7b395b143ecd8ff79f4c7"));
    assertEquals(1000L, c.members().get(member), "cold credential → term-expiry epoch");
  }

  @Test
  void parsesKeyHashMembers() {
    byte[] hash = new byte[28];
    java.util.Arrays.fill(hash, (byte) 0x11);
    String json =
        """
        { "committee": {
            "members": { "keyHash-11111111111111111111111111111111111111111111111111111111": 42 },
            "threshold": { "numerator": 1, "denominator": 2 } } }
        """;

    ConwayGenesisCommittee c = ConwayGenesisCommittee.parse(json);

    assertEquals(Ratio.of(1, 2), c.threshold());
    assertEquals(42L, c.members().get(Credential.keyHash(hash)), "key-hash committee member");
  }

  @Test
  void emptyWhenNoCommittee() {
    ConwayGenesisCommittee c = ConwayGenesisCommittee.parse("{ \"foo\": 1 }");
    assertTrue(c.members().isEmpty());
    assertEquals(Ratio.ZERO, c.threshold());
  }

  /**
   * Q29. A present committee without a threshold is refused: cardano-ledger a8202cd7f3
   * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:654 ({@code o .:
   * "threshold"}); the same read is at :588 in conway-1.22.1.0.
   */
  @Test
  void committeeWithoutThresholdIsRefused() {
    String json =
        """
        { "committee": {
            "members": { "keyHash-11111111111111111111111111111111111111111111111111111111": 42 } } }
        """;
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> ConwayGenesisCommittee.parse(json));
  }

  /**
   * Q29. A decimal threshold is the exact rational the node parser reads ({@code
   * ConwayGenesis.rational}), not a value rounded to six places.
   */
  @Test
  void decimalThresholdIsExact() {
    String json =
        """
        { "committee": { "members": {}, "threshold": 0.6666666666666666 } }
        """;
    assertEquals(
        Ratio.of(6666666666666666L, 10_000_000_000_000_000L),
        ConwayGenesisCommittee.parse(json).threshold());
  }

  /** Q29 neighbour: a short decimal still parses. */
  @Test
  void shortDecimalThresholdParses() {
    String json = "{ \"committee\": { \"members\": {}, \"threshold\": 0.5 } }";
    assertEquals(Ratio.of(5, 10), ConwayGenesisCommittee.parse(json).threshold());
  }
}
