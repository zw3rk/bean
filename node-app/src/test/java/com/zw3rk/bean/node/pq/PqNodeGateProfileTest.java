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
package com.zw3rk.bean.node.pq;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqProfile;
import com.zw3rk.bean.ledger.conway.PqGenesis;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Boot-gate resolution across genesis and CLI: {@code --pq-profile iog} enables PQ without a
 * {@code pqCrypto} block; {@code dingo} (or omitted) keeps the exact genesis gate; a genesis
 * {@code "profile": "iog"} selects IOG from the genesis itself.
 */
final class PqNodeGateProfileTest {

  @AfterEach
  void resetGate() {
    PqNodeGate.reset();
  }

  private static byte[] seed32(byte fill) {
    byte[] s = new byte[32];
    Arrays.fill(s, fill);
    return s;
  }

  private static String dingoGenesisJson() {
    return "{\"networkMagic\": 4242, \"pqCrypto\": {\"enabled\": true, \"vrfParamsSeed\": \""
        + HexFormat.of().formatHex(seed32((byte) 0x51))
        + "\", \"kes\": \"sum6-fn-dsa-512\", \"opcertReuse\": true}}";
  }

  @Test
  void dingoGenesisGateUnchangedByDefault() {
    PqGenesis resolved = PqNodeGate.resolve(dingoGenesisJson(), PqProfile.DINGO, 0);
    assertTrue(resolved.config().enabled);
    assertEquals(PqProfile.DINGO, resolved.config().profile());
    assertEquals(PqAlgId.SUM6_KES_FN_DSA_512, resolved.config().kesAlgorithm());
    assertTrue(resolved.config().opCertReuse);
    assertEquals(0, resolved.config().vrfPaddingBytes());
    assertArrayEquals(seed32((byte) 0x51), resolved.config().vrfSeed);
  }

  @Test
  void classicalGenesisStaysDisabledUnderDingo() {
    PqGenesis resolved = PqNodeGate.resolve("{\"networkMagic\": 1}", PqProfile.DINGO, 0);
    assertFalse(resolved.config().enabled);
    PqGenesis explicitFalse =
        PqNodeGate.resolve("{\"pqCrypto\": {\"enabled\": false}}", PqProfile.DINGO, 0);
    assertFalse(explicitFalse.config().enabled);
  }

  @Test
  void cliIogEnablesPqWithoutGenesisBlock() {
    PqGenesis resolved = PqNodeGate.resolve("{\"networkMagic\": 4242}", PqProfile.IOG, 6000);
    assertTrue(resolved.config().enabled);
    assertEquals(PqProfile.IOG, resolved.config().profile());
    assertEquals(6000, resolved.config().vrfPaddingBytes());
    assertEquals(PqAlgId.HASHED_COMPACT_SUM6_KES_ML_DSA_44, resolved.config().kesAlgorithm());
    assertArrayEquals(new byte[32], resolved.config().vrfSeed);

    // A null genesis text behaves identically.
    PqGenesis fromNull = PqNodeGate.resolve(null, PqProfile.IOG, 0);
    assertTrue(fromNull.config().enabled);
    assertEquals(PqProfile.IOG, fromNull.config().profile());
  }

  @Test
  void cliIogOverridesDingoGenesisButCarriesItsSeed() {
    PqGenesis resolved = PqNodeGate.resolve(dingoGenesisJson(), PqProfile.IOG, 0);
    assertTrue(resolved.config().enabled);
    assertEquals(PqProfile.IOG, resolved.config().profile());
    assertArrayEquals(seed32((byte) 0x51), resolved.config().vrfSeed);
  }

  @Test
  void genesisProfileFieldSelectsIog() {
    String json =
        "{\"pqCrypto\": {\"enabled\": true, \"profile\": \"iog\", \"vrfPaddingBytes\": 6000,"
            + " \"vrfParamsSeed\": \""
            + HexFormat.of().formatHex(seed32((byte) 0x52))
            + "\"}}";
    PqGenesis parsed = PqGenesis.parse(json);
    assertTrue(parsed.config().enabled);
    assertEquals(PqProfile.IOG, parsed.config().profile());
    assertEquals(6000, parsed.config().vrfPaddingBytes());
    assertEquals(PqAlgId.HASHED_COMPACT_SUM6_KES_ML_DSA_44, parsed.config().kesAlgorithm());

    // CLI padding overrides the genesis padding when given.
    PqGenesis resolved = PqNodeGate.resolve(json, PqProfile.DINGO, 42);
    assertEquals(PqProfile.IOG, resolved.config().profile());
    assertEquals(42, resolved.config().vrfPaddingBytes());
  }

  @Test
  void genesisProfileRejectsUnknownValues() {
    String json =
        "{\"pqCrypto\": {\"enabled\": true, \"profile\": \"blink\", \"vrfParamsSeed\": \""
            + HexFormat.of().formatHex(seed32((byte) 0x53))
            + "\"}}";
    assertThrows(IllegalArgumentException.class, () -> PqGenesis.parse(json));
    String badPadding =
        "{\"pqCrypto\": {\"enabled\": true, \"profile\": \"iog\", \"vrfPaddingBytes\": -3,"
            + " \"vrfParamsSeed\": \""
            + HexFormat.of().formatHex(seed32((byte) 0x53))
            + "\"}}";
    assertThrows(IllegalArgumentException.class, () -> PqGenesis.parse(badPadding));
  }

  @Test
  void installedGateReportsProfile() {
    PqNodeGate.install(PqNodeGate.resolve("{\"networkMagic\": 1}", PqProfile.IOG, 6000));
    assertTrue(PqNodeGate.enabled());
    assertEquals(PqProfile.IOG, PqNodeGate.profile());
    assertTrue(PqNodeGate.iogProfile());
  }
}
