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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeLoader;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosSeatCommittee;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * W42-DEV-13: the respin shelley genesis (iohk-nix {@code d68984be9f}) puts the pool under {@code
 * extraConfig.stakePools.data} and names its BLS key {@code blsKey}. That object is {@code instance
 * ToJSON BlsKey} at cardano-ledger {@code 9df9f98c} {@code StakePool.hs:505-515}: {@code
 * {"blsPubKey": hex, "blsPossessionProof": hex}}. The same instance is at the w41 pin {@code
 * 505fa722} {@code StakePool.hs:490-500}, and {@code StakePoolParams} writes it as {@code "blsKey"}
 * ({@code 9df9f98c} {@code :594}, {@code FromJSON} {@code obj .:? "blsKey" .!= SNothing} at {@code
 * :612}; w41 {@code :579} and {@code :597}). ouroboros-leios proto-devnet {@code
 * shelley-genesis.json} at {@code 1ec0d368} and {@code 49f7c4a2} uses the same {@code blsKey}
 * object. None of those revisions emit {@code leiosKey}.
 *
 * <p>A non-null {@code blsKey} whose proof was made under the W42 PoP tag seats keyed. JSON {@code
 * null} or an absent field stays keyless, and the pool stays seeded. A present value that is not
 * that object throws: dropping it would seat the pool with no key.
 *
 * <p>The {@code leiosKey} / {@code leiosPubKey} / {@code leiosPossessionProof} names were bean's.
 * {@code W42Dev3GenesisLeiosKeyTest} (9616f7cff) invented them while copying pubkey bytes from the
 * proto-devnet file, whose real field is {@code blsKey}. The differential run then mirrored
 * Haskell's {@code blsKey} into a sibling {@code leiosKey} on the genesis that run loaded. This
 * reader does not accept that sibling.
 */
final class W42Dev13GenesisBlsKeyTest {

  private static final HexFormat HEX = HexFormat.of();

  /** Respin pool {@code 6f1b0794} and its VRF hash, reward account, and delegated stake key. */
  private static final String POOL = "6f1b079433f84acb8e4cc5faebae582d2e3fd7eeb13ee7111be91c9b";

  private static final String VRF =
      "df8f61e2b7e0793ccbc58463a1849fe89470a2c52a406345c4da4bac5585407a";
  private static final String REWARD = "3fee4e5565080db996687d2f57c4b44e8ffe0870c4cbb2251fe26e15";
  private static final String CRED = "229c1ef7ee70091be326d0ffc140d054a028864bd4a860aafd3a1b25";
  private static final String ADDRESS =
      "001c82bd289a68eadfcb0e6cb181aa84ea8eff7ab9155a2c4193f3906c" + CRED;
  private static final long STAKE = 900_000_000L;

  @Test
  void respinShapeWithNonNullBlsKeySeatsKeyed() {
    byte[] ikm = new byte[32];
    ikm[0] = 0x13;
    BigInteger secret = BlsVote.secretKeyFromIetfKeygen(ikm);
    byte[] pub = BlsVote.publicKey(secret);
    byte[] pop = BlsVote.possessionProof(secret, BlsVote.PopDst.POP_SUITE);
    String json = respin(Optional.of(keyObject(HEX.formatHex(pub), HEX.formatHex(pop))));

    PoolParameters.BlsKey parsed =
        ShelleyGenesisInjection.stakePoolParameters(json).get(POOL).blsKey().orElseThrow();
    assertArrayEquals(pub, parsed.publicKey());
    assertArrayEquals(pop, parsed.possessionProof());

    LedgerState ledger = new LedgerState();
    GenesisStakeDistribution.seedInto(ledger, ShelleyGenesisInjection.parse(json));
    PoolParameters.BlsKey stored =
        ledger.currentPoolParametersOf(POOL).orElseThrow().blsKey().orElseThrow();
    assertArrayEquals(pub, stored.publicKey());
    assertArrayEquals(pop, stored.possessionProof());
    assertTrue(BlsVote.verifyPossessionProof(pub, pop, BlsVote.PopDst.POP_SUITE));

    List<LeiosBlsStake> entries = entries(ledger);
    assertTrue(entry(entries, POOL).hasRegisteredKey());
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(entries, params(1), LeiosPrototype.W42);
    assertEquals(1, committee.size());
    assertTrue(seat(committee, POOL).keyed(), "a non-null blsKey seats keyed");
    assertArrayEquals(pub, seat(committee, POOL).verificationKey());
  }

  @Test
  void respinShapeWithNullBlsKeyStaysKeyless() {
    assertKeyless(respin(Optional.of("null")));
  }

  @Test
  void respinShapeWithAbsentBlsKeyStaysKeyless() {
    assertKeyless(respin(Optional.empty()));
  }

  /**
   * A present {@code blsKey} that is not the upstream object must throw. Ignoring it would seat the
   * pool keyless.
   */
  @Test
  void respinShapeWithMalformedBlsKeyThrows() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ShelleyGenesisInjection.stakePoolParameters(respin(Optional.of("\"x\""))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ShelleyGenesisInjection.stakePoolParameters(
                respin(Optional.of("{\"blsPubKey\": \"" + "ab".repeat(96) + "\"}"))));
    IllegalArgumentException lengths =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                ShelleyGenesisInjection.stakePoolParameters(
                    respin(Optional.of(keyObject("ab".repeat(96), "cd".repeat(96))))));
    assertTrue(
        lengths.getMessage().contains("96-byte") || lengths.getMessage().contains("KEYLESS"),
        lengths.getMessage());
  }

  /** The invented sibling field does not seat a key. No pinned revision emits it. */
  @Test
  void respinShapeIgnoresInventedLeiosKey() {
    byte[] ikm = new byte[32];
    ikm[0] = 0x13;
    BigInteger secret = BlsVote.secretKeyFromIetfKeygen(ikm);
    byte[] pub = BlsVote.publicKey(secret);
    byte[] pop = BlsVote.possessionProof(secret, BlsVote.PopDst.POP_SUITE);
    String json =
        respin(Optional.of("null"))
            .replace(
                "\"blsKey\": null",
                "\"blsKey\": null, \"leiosKey\": {\"leiosPubKey\": \""
                    + HEX.formatHex(pub)
                    + "\", \"leiosPossessionProof\": \""
                    + HEX.formatHex(pop)
                    + "\"}");
    PoolParameters parsed = ShelleyGenesisInjection.stakePoolParameters(json).get(POOL);
    assertTrue(parsed.blsKey().isEmpty(), "an invented leiosKey is not the upstream blsKey");
    assertTrue(parsed.rawLeiosKey().isEmpty());
    assertFalse(seededSeat(json).keyed(), "an invented leiosKey stays a keyless seat");
  }

  private static void assertKeyless(String json) {
    PoolParameters parsed = ShelleyGenesisInjection.stakePoolParameters(json).get(POOL);
    assertNotNull(parsed, "a null or absent blsKey still registers the pool");
    assertTrue(parsed.rawLeiosKey().isEmpty());
    assertTrue(parsed.blsKey().isEmpty());
    assertEquals(VRF, ShelleyGenesisInjection.parse(json).stakePoolVrfKeyHashes().get(POOL));

    LedgerState ledger = new LedgerState();
    GenesisStakeDistribution.seedInto(ledger, ShelleyGenesisInjection.parse(json));
    assertEquals(STAKE, ledger.liveDelegatedStake(POOL));
    assertTrue(ledger.currentPoolParametersOf(POOL).orElseThrow().rawLeiosKey().isEmpty());

    List<LeiosBlsStake> entries = entries(ledger);
    assertFalse(entry(entries, POOL).hasRegisteredKey());
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(entries, params(1), LeiosPrototype.W42);
    assertEquals(1, committee.size());
    assertFalse(seat(committee, POOL).keyed(), "a null or absent blsKey stays a keyless seat");
  }

  private static LeiosSeatCommittee.Seat seededSeat(String json) {
    LedgerState ledger = new LedgerState();
    GenesisStakeDistribution.seedInto(ledger, ShelleyGenesisInjection.parse(json));
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(entries(ledger), params(1), LeiosPrototype.W42);
    return seat(committee, POOL);
  }

  private static List<LeiosBlsStake> entries(LedgerState ledger) {
    return LeiosBlsStakeLoader.join(
            ledger.poolDistributionForEpoch(0L).orElseThrow(), ledger::currentPoolParametersOf)
        .entries();
  }

  private static LeiosParams params(long committeeSize) {
    return LeiosParams.fromDijkstraGenesis(
        1_000, 1_000, 1_000, committeeSize, 1, 2, 1_024, 1_024, 90_112, 1_000);
  }

  private static LeiosBlsStake entry(List<LeiosBlsStake> entries, String poolHex) {
    byte[] id = HEX.parseHex(poolHex);
    for (LeiosBlsStake entry : entries) {
      if (Arrays.equals(entry.poolId(), id)) {
        return entry;
      }
    }
    throw new AssertionError("missing from the distribution: " + poolHex);
  }

  private static LeiosSeatCommittee.Seat seat(LeiosSeatCommittee committee, String poolHex) {
    byte[] id = HEX.parseHex(poolHex);
    for (LeiosSeatCommittee.Seat seat : committee.seats()) {
      if (Arrays.equals(seat.poolId(), id)) {
        return seat;
      }
    }
    throw new AssertionError("not seated: " + poolHex);
  }

  /**
   * The respin document: empty legacy blocks, the pool under {@code extraConfig.stakePools.data},
   * {@code accountAddress} rather than {@code rewardAccount}. {@code blsKeyJson} empty omits the
   * field; {@code "null"} is the respin file's value.
   */
  private static String respin(Optional<String> blsKeyJson) {
    String blsField = blsKeyJson.map(json -> "\"blsKey\": " + json + ", ").orElse("");
    return "{"
        + "\"initialFunds\": {}, \"staking\": {\"pools\": {}, \"stake\": {}},"
        + " \"extraConfig\": {\"initialFunds\": {\"data\": {\""
        + ADDRESS
        + "\": "
        + STAKE
        + "}}, \"stakeCredentials\": {\"data\": {\""
        + CRED
        + "\": \""
        + POOL
        + "\"}}, \"stakePools\": {\"data\": {\""
        + POOL
        + "\": {\"accountAddress\": {\"credential\": {\"keyHash\": \""
        + REWARD
        + "\"}, \"network\": \"Testnet\"}, "
        + blsField
        + "\"cost\": 0, \"margin\": 0, \"metadata\": null, \"owners\": [], \"pledge\": 0,"
        + " \"poolId\": \""
        + POOL
        + "\", \"relays\": [], \"vrf\": \""
        + VRF
        + "\"}}}}}";
  }

  /**
   * {@code instance ToJSON BlsKey}: hex strings {@code blsPubKey} and {@code blsPossessionProof}.
   */
  private static String keyObject(String pubHex, String popHex) {
    return "{\"blsPubKey\": \"" + pubHex + "\", \"blsPossessionProof\": \"" + popHex + "\"}";
  }
}
