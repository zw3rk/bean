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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * The Shelley genesis {@code "pqCrypto"} gate (dingo {@code config/cardano/pq.go}):
 * absent or disabled reads as classical; enabled carries the LaV seed, the KES
 * algorithm selection, the OpCert-reuse selector and the Leios vote scheme.
 */
final class PqGenesisTest {

  private static final String SEED_HEX = "11".repeat(32);

  private static String genesis(String pqCryptoObject) {
    return "{\"activeSlotsCoeff\":0.05,\"maxLovelaceSupply\":45000000000000000,"
        + "\"protocolParams\":{\"decentralisationParam\":0.3},\"pqCrypto\":"
        + pqCryptoObject
        + "}";
  }

  @Test
  void absentPqCryptoIsDisabled() {
    PqGenesis parsed = PqGenesis.parse("{\"activeSlotsCoeff\":0.05}");
    assertFalse(parsed.config().active());
    assertEquals(PqConfig.disabled(), parsed.config());
    assertNull(parsed.leiosVoteAlg());
  }

  @Test
  void disabledPqCryptoIsDisabled() {
    PqGenesis parsed =
        PqGenesis.parse(genesis("{\"enabled\":false,\"vrfParamsSeed\":\"" + SEED_HEX + "\"}"));
    assertFalse(parsed.config().active());
    assertEquals(PqConfig.disabled(), parsed.config());
    assertNull(parsed.leiosVoteAlg());
  }

  @Test
  void enabledDefaultsToPlainSum6KesWithoutReuse() {
    PqGenesis parsed = PqGenesis.parse(genesis("{\"enabled\":true,\"vrfParamsSeed\":\"" + SEED_HEX + "\"}"));
    assertTrue(parsed.config().active());
    assertEquals(PqAlgId.SUM6_KES_FN_DSA_512, parsed.config().kesAlgorithm());
    assertEquals(PqAlgId.SUM6_KES_FN_DSA_512, parsed.config().kesAlg);
    assertFalse(parsed.config().opCertReuseActive());
    assertNull(parsed.leiosVoteAlg());
    byte[] want = new byte[32];
    Arrays.fill(want, (byte) 0x11);
    assertTrue(Arrays.equals(want, parsed.config().vrfSeed));
  }

  @Test
  void enabledHashedCompactKesAndReuseAndFnLeiosVotes() {
    PqGenesis parsed =
        PqGenesis.parse(
            genesis(
                "{\"enabled\":true,\"vrfParamsSeed\":\""
                    + SEED_HEX
                    + "\",\"kes\":\"hashed-compact-sum6-fn-dsa-512\","
                    + "\"opcertReuse\":true,\"leiosVotes\":\"fn-dsa-512\"}"));
    assertTrue(parsed.config().active());
    assertEquals(
        PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512, parsed.config().kesAlgorithm());
    assertTrue(parsed.config().opCertReuseActive());
    assertEquals(PqAlgId.FN_DSA_512, parsed.leiosVoteAlg());
  }

  @Test
  void explicitPlainKesNameSelectsPlainSum6Kes() {
    PqGenesis parsed =
        PqGenesis.parse(
            genesis(
                "{\"enabled\":true,\"vrfParamsSeed\":\""
                    + SEED_HEX
                    + "\",\"kes\":\"sum6-fn-dsa-512\"}"));
    assertEquals(PqAlgId.SUM6_KES_FN_DSA_512, parsed.config().kesAlgorithm());
    assertFalse(parsed.config().opCertReuse);
  }

  @Test
  void shortSeedIsRefused() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> PqGenesis.parse(genesis("{\"enabled\":true,\"vrfParamsSeed\":\"aabb\"}")));
    assertEquals("pqCrypto vrfParamsSeed must be 32 hex-encoded bytes", e.getMessage());
  }

  @Test
  void nonHexSeedIsRefused() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PqGenesis.parse(
                    genesis("{\"enabled\":true,\"vrfParamsSeed\":\"zz\"}")));
    assertEquals("pqCrypto vrfParamsSeed must be 32 hex-encoded bytes", e.getMessage());
  }

  @Test
  void unsupportedKesIsRefused() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PqGenesis.parse(
                    genesis(
                        "{\"enabled\":true,\"vrfParamsSeed\":\""
                            + SEED_HEX
                            + "\",\"kes\":\"sum6-ed25519\"}")));
    assertEquals(
        "pqCrypto kes \"sum6-ed25519\" is not supported, want \"sum6-fn-dsa-512\""
            + " or \"hashed-compact-sum6-fn-dsa-512\"",
        e.getMessage());
  }

  @Test
  void unsupportedLeiosVotesIsRefused() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PqGenesis.parse(
                    genesis(
                        "{\"enabled\":true,\"vrfParamsSeed\":\""
                            + SEED_HEX
                            + "\",\"leiosVotes\":\"bls12-381\"}")));
    assertEquals(
        "pqCrypto leiosVotes \"bls12-381\" is not supported, want \"fn-dsa-512\"",
        e.getMessage());
  }

  @Test
  void disabledObjectIgnoresUnsupportedValues() {
    // The reference reads the vote scheme and the gate only while enabled.
    PqGenesis parsed =
        PqGenesis.parse(
            genesis("{\"enabled\":false,\"kes\":\"bogus\",\"leiosVotes\":\"bogus\"}"));
    assertFalse(parsed.config().active());
    assertNull(parsed.leiosVoteAlg());
  }
}
