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
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * DEBUG-EPOCHSTATE gate 10 (R2): {@code conway-genesis.json}'s constitution is parsed — the
 * anchor as its canonical {@code [url, hash]} bytes plus the guardrails hash — so a
 * from-genesis boot seeds the monitor with the genesis value instead of starting unknown.
 *
 * <p>Before, the carrier ignored the constitution entirely, so the from-genesis seed passed
 * null/null and the monitor stayed unknown until the first {@code NewConstitution} enactment.
 * Now a document that carries one seeds it; a document without one still boots unknown; a
 * present-but-malformed one is refused (fail-closed, never a guessed constitution).
 */
final class Regression_gate10_r2_genesis_constitution_parsed {

  private static final String URL = "ipfs://bafkreiazhhawe7sjwuthcfgl3mmv2swec7sukvclu3oli7qdyz4uhhuvmy";
  private static final String HASH =
      "2a61e2f4b63442978140c77a70daab3961b22b12b63b13949a390c097214d1c5";
  private static final String SCRIPT = "e3172285605e502bde008a7efe2b2eec516958b7bae911947a5c9373";

  /**
   * (+) the live mainnet-shaped fixture parses to the exact anchor bytes and guardrails.
   * Fails before R2 (no constitution component).
   */
  @Test
  void liveGenesisConstitutionParsesExactly() throws Exception {
    String json =
        Files.readString(
            Path.of("src/test/resources/genesis/live-d68984be/conway-genesis.json"));

    ConwayGenesis genesis = ConwayGenesis.parse(json);

    byte[] expectedAnchor =
        new CborWriter()
            .writeArrayHeader(2)
            .writeText(URL)
            .writeBytes(HexFormat.of().parseHex(HASH))
            .toByteArray();
    assertArrayEquals(
        expectedAnchor, genesis.constitution().anchor(), "canonical [url, hash] anchor bytes");
    assertEquals(
        SCRIPT,
        HexFormat.of().formatHex(genesis.constitution().guardrails().orElseThrow()),
        "28-byte guardrails hash");
  }

  /**
   * (+) a document without a constitution still parses and boots unknown. Passes before R2
   * too (null then as now); pins the no-change half of the contract.
   */
  @Test
  void absentConstitutionStaysUnknown() {
    // The narrower sibling (govActionLifetime only, no committee, no thresholds).
    ConwayGenesis genesis = ConwayGenesis.parse("{\"govActionLifetime\": 5}");

    assertNull(genesis.constitution(), "no constitution key: unknown, as before");
  }

  /**
   * (-) a present-but-malformed constitution is refused. Fails before R2 (silently ignored).
   */
  @Test
  void malformedConstitutionIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ConwayGenesis.parse(
                "{\"govActionLifetime\": 5, \"constitution\": {\"anchor\": {\"url\": \"x\", "
                    + "\"dataHash\": \"ab\"}}}"),
        "a 1-byte anchor hash is not a 32-byte digest");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ConwayGenesis.parse(
                "{\"govActionLifetime\": 5, \"constitution\": {\"anchor\": {\"url\": \""
                    + URL
                    + "\", \"dataHash\": \""
                    + HASH
                    + "\"}, \"script\": \"ab\"}}"),
        "a 1-byte script hash is not a 28-byte hash");
  }

}
