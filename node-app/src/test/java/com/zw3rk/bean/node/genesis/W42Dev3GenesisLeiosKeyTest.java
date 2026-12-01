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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeLoader;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosSeatCommittee;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * W42-DEV-3, retargeted by W42-DEV-13. A proto-devnet shelley genesis carries each genesis pool's
 * BLS key in {@code staking.pools.&lt;id&gt;.blsKey}, the object {@code {"blsPubKey",
 * "blsPossessionProof"}} from {@code instance ToJSON BlsKey} at cardano-ledger {@code 9df9f98c}
 * {@code StakePool.hs:505-515}. The same object is in ouroboros-leios {@code
 * demo/proto-devnet/config/genesis/shelley-genesis.json} at {@code 1ec0d368} and {@code 49f7c4a2}.
 * Seeding it stores the registration slot. JSON {@code null} stays empty, and a present object with
 * the wrong shape throws.
 *
 * <p>This class originally spelled that field {@code leiosKey} with {@code leiosPubKey} and {@code
 * leiosPossessionProof}. Those names were bean's (9616f7cff): the pubkey bytes were copied from the
 * proto-devnet file, whose real field is {@code blsKey}. No pinned revision emits {@code leiosKey}.
 * {@code POP_A} is the older signing-suite proof this test copied, not the proof now in that file.
 * The fixture {@code leios-164-shelley-genesis.json} still carries the historical {@code
 * "leiosKey": null}. {@code leios-164-shelley-genesis-2026-09-07.json} has {@code "blsKey": null}.
 *
 * <p>The three proofs below verify under {@link BlsVote.PopDst#SIGNING_SUITE} and not under {@link
 * BlsVote.PopDst#POP_SUITE}. W36 and W42 seating use the PoP tag, so those seats stay keyless after
 * the bytes are stored. A genesis proof made under the PoP tag is seated keyed.
 */
final class W42Dev3GenesisLeiosKeyTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final String POOL_A = "169ff24fd5db8ccf3b2a97dfeb583fd1c5fcefba2389ce3a1a48ae82";
  private static final String VRF_A =
      "757124837642b979540d94d3e43f81ec35d4bb8754e608d0467306ecf4168688";
  private static final String REWARD_A = "eacb1c2d8b7ee194c67ffb6ff23177b4dbcf2f5fde174dd5b783f718";
  private static final String CRED_A = "b9fa485ab33acd079d3553f42dac2ce5e12f1e1120fd1158d506e50b";
  private static final String PUB_A =
      "99786f625a1c9973d15990047f23120c0c1f9fa801b31ce241440935d224a79f"
          + "39be5ce7fa9158964b99d66d8d2376cc0825294de6eca720541716ca8794e549"
          + "8e916c97a50bcab26708a4024a640e64718b6098b159498288b72512555ba38c";
  private static final String POP_A =
      "98f08ec21b63e8f7cbf042dd4df9c1527f1d14cc973cc2fd7367289ca552cef3"
          + "7a099b05bd7d3dc056df193a816e4229";

  private static final String POOL_B = "901059533982d22aab41d27686024dc0f0d156cfa32b409578b54087";
  private static final String VRF_B =
      "5d5b26f71119e1c7ae6b134d72829418f99a6f61fb71ccc5b1b75448d966ea9a";
  private static final String REWARD_B = "c044c912736379b939beae6728bacccaddd443b7bb4b73cec840d23a";
  private static final String CRED_B = "95936e06ca168da5788019e78625166a2ea47bea1f2537ffd88ab426";
  private static final String PUB_B =
      "948a726e70c21af0535f0c5b58b7b1bac46e94300d348b8c65abf4ed86998714"
          + "192674ef612d52de5647c5eb4bc3a5db0f44f1f02a61628805000f0719428578"
          + "c36569318dd8a03c2ca3d41e318f6bcd8c0b8cb6e3c6fae99f389a0b465a9921";
  private static final String POP_B =
      "b5ec54340ad8d7d168e03cf6cfc9d0f90fc92bfa2de52f82fea9565c1c3c1895"
          + "f6aaf7b6b226c33072f8cf6bc2d73df0";

  private static final String POOL_C = "eb8865c72876f93e07d3db55c14c03a542afa1ab8ad83065723a3204";
  private static final String VRF_C =
      "aa68ef148b1f702c6d6be3c8ab3d39f7543396a32f122c2f0657eb0cadc531b3";
  private static final String REWARD_C = "b61a5b4d65f90e29aeb02489ec65d18ba8d443e39237f070f9c6eb07";
  private static final String CRED_C = "f8980f8134623b0799aad76616474a9574ef4616a2c945d4ea8ebf23";
  private static final String PUB_C =
      "ae23eff571532a2e0542b2f7a4e8ae59c1dc40aafdec0ce3a3e2d36d0240e1bb"
          + "b02d417f56388cd44bd553679e6c6dc40173b5c7dcb94ba6f08a1ba20796d0c2"
          + "43ea2a5e913a8dd0dfce27822405b2daa53c60557645d9320908690e888eefcf";
  private static final String POP_C =
      "ad0e32e6e2e0ef3744e19738493771dbf1076061b4dc46ba7fef6c9ed2d91a0b"
          + "1d790845306e741aa24296a3c9da818d";

  /** A pool with no key, so a present {@code null} stays empty next to the real registrations. */
  private static final String POOL_NULL = "aa".repeat(28);

  private static final String VRF_NULL = "33".repeat(32);
  private static final String REWARD_NULL = "44".repeat(28);
  private static final String CRED_NULL = "55".repeat(28);

  private static final long STAKE_A = 4_000_000L;
  private static final long STAKE_B = 3_000_000L;
  private static final long STAKE_C = 2_000_000L;
  private static final long STAKE_NULL = 1_000_000L;

  @Test
  void protoDevnetKeysRoundTripAndVerifyUnderTheSigningSuite() {
    Map<String, PoolParameters> pools = ShelleyGenesisInjection.stakePoolParameters(genesis());
    assertSigningSuiteProof(pools.get(POOL_A), PUB_A, POP_A);
    assertSigningSuiteProof(pools.get(POOL_B), PUB_B, POP_B);
    assertSigningSuiteProof(pools.get(POOL_C), PUB_C, POP_C);
    assertTrue(pools.get(POOL_NULL).rawLeiosKey().isEmpty(), "JSON null stays empty");
    assertTrue(pools.get(POOL_NULL).blsKey().isEmpty());

    ShelleyGenesisInjection parsed = ShelleyGenesisInjection.parse(genesis());
    assertEquals(VRF_A, parsed.stakePoolVrfKeyHashes().get(POOL_A));
    assertEquals(VRF_B, parsed.stakePoolVrfKeyHashes().get(POOL_B));
  }

  @Test
  void absentLeiosKeyStaysEmpty() {
    String json = document(poolWithoutLeiosKey(POOL_NULL, VRF_NULL, REWARD_NULL));
    PoolParameters pp = ShelleyGenesisInjection.stakePoolParameters(json).get(POOL_NULL);
    assertTrue(pp.rawLeiosKey().isEmpty());
    assertTrue(pp.blsKey().isEmpty());
  }

  @Test
  void malformedLeiosKeyThrows() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ShelleyGenesisInjection.stakePoolParameters(
                document(poolWithRawLeios(POOL_A, "\"x\""))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ShelleyGenesisInjection.stakePoolParameters(
                document(poolWithRawLeios(POOL_A, "{\"blsPubKey\": \"" + PUB_A + "\"}"))));
    IllegalArgumentException cip =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                ShelleyGenesisInjection.stakePoolParameters(
                    document(poolWithRawLeios(POOL_A, keyObject(PUB_A, POP_A + POP_A)))));
    assertTrue(
        cip.getMessage().contains("96-byte") || cip.getMessage().contains("KEYLESS"),
        cip.getMessage());
  }

  @Test
  void injectionLayoutReadsTheSameKey() {
    String json =
        "{\"staking\": {\"pools\": {}, \"stake\": {}}, \"extraConfig\": {\"stakePools\": {\"data\":"
            + " {"
            + poolWithKey(POOL_A, VRF_A, REWARD_A, PUB_A, POP_A)
            + "}}}}";
    PoolParameters pp = ShelleyGenesisInjection.stakePoolParameters(json).get(POOL_A);
    assertArrayEquals(HEX.parseHex(PUB_A), pp.blsKey().orElseThrow().publicKey());
    assertArrayEquals(HEX.parseHex(POP_A), pp.blsKey().orElseThrow().possessionProof());
  }

  /**
   * The producer path: seed the genesis and join the epoch-0 distribution. The bytes are on the
   * pools. W42 still seats the two highest-stake pools keyless, because their proofs are the
   * signing-suite tag and {@link LeiosSeatCommittee#select} verifies under the PoP tag.
   */
  @Test
  void seededGenesisKeepsTheProtoDevnetSeatsKeylessUnderW42() {
    LedgerState ledger = new LedgerState();
    GenesisStakeDistribution.seedInto(ledger, ShelleyGenesisInjection.parse(genesis()));

    assertEquals(STAKE_A, ledger.liveDelegatedStake(POOL_A));
    assertEquals(STAKE_B, ledger.liveDelegatedStake(POOL_B));
    assertSigningSuiteProof(ledger.currentPoolParametersOf(POOL_A).orElseThrow(), PUB_A, POP_A);
    assertSigningSuiteProof(ledger.currentPoolParametersOf(POOL_B).orElseThrow(), PUB_B, POP_B);
    assertSigningSuiteProof(ledger.currentPoolParametersOf(POOL_C).orElseThrow(), PUB_C, POP_C);
    assertTrue(ledger.currentPoolParametersOf(POOL_NULL).orElseThrow().rawLeiosKey().isEmpty());

    PoolDistribution distribution = ledger.poolDistributionForEpoch(0L).orElseThrow();
    List<LeiosBlsStake> entries =
        LeiosBlsStakeLoader.join(distribution, ledger::currentPoolParametersOf).entries();
    assertTrue(entry(entries, POOL_A).hasRegisteredKey());
    assertTrue(entry(entries, POOL_B).hasRegisteredKey());
    assertTrue(entry(entries, POOL_C).hasRegisteredKey());
    assertFalse(entry(entries, POOL_NULL).hasRegisteredKey());

    LeiosSeatCommittee topTwo = LeiosSeatCommittee.select(entries, params(2), LeiosPrototype.W42);
    assertEquals(2, topTwo.size());
    assertFalse(
        seat(topTwo, POOL_A).keyed(), "a signing-suite proof stays keyless under the W42 PoP tag");
    assertFalse(seat(topTwo, POOL_B).keyed());

    LeiosSeatCommittee all = LeiosSeatCommittee.select(entries, params(4), LeiosPrototype.W42);
    assertEquals(4, all.size());
    assertFalse(seat(all, POOL_C).keyed());
    assertFalse(seat(all, POOL_NULL).keyed(), "a null blsKey stays a keyless seat");
  }

  /** The same seed path seats a pool when its genesis proof was made under the W42 PoP tag. */
  @Test
  void aPopSuiteGenesisKeyIsSeatedKeyedUnderW42() {
    byte[] ikm = new byte[32];
    ikm[0] = 0x19;
    BigInteger secret = BlsVote.secretKeyFromIetfKeygen(ikm);
    byte[] pub = BlsVote.publicKey(secret);
    byte[] pop = BlsVote.possessionProof(secret, BlsVote.PopDst.POP_SUITE);
    String id = "bb".repeat(28);
    String cred = "88".repeat(28);
    String json =
        "{\"initialFunds\": {\""
            + base(cred)
            + "\": 5000000}, \"staking\": {\"pools\": {"
            + poolWithKey(
                id, "66".repeat(32), "77".repeat(28), HEX.formatHex(pub), HEX.formatHex(pop))
            + "}, \"stake\": {\""
            + cred
            + "\": \""
            + id
            + "\"}}}";
    LedgerState ledger = new LedgerState();
    GenesisStakeDistribution.seedInto(ledger, ShelleyGenesisInjection.parse(json));
    PoolParameters.BlsKey stored =
        ledger.currentPoolParametersOf(id).orElseThrow().blsKey().orElseThrow();
    assertArrayEquals(pub, stored.publicKey());
    assertArrayEquals(pop, stored.possessionProof());
    assertTrue(BlsVote.verifyPossessionProof(pub, pop, BlsVote.PopDst.POP_SUITE));

    List<LeiosBlsStake> entries =
        LeiosBlsStakeLoader.join(
                ledger.poolDistributionForEpoch(0L).orElseThrow(), ledger::currentPoolParametersOf)
            .entries();
    assertTrue(entry(entries, id).hasRegisteredKey());
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(entries, params(1), LeiosPrototype.W42);
    assertEquals(1, committee.size());
    assertTrue(seat(committee, id).keyed());
    assertArrayEquals(pub, seat(committee, id).verificationKey());
  }

  private static void assertSigningSuiteProof(PoolParameters params, String pubHex, String popHex) {
    PoolParameters.BlsKey key = params.blsKey().orElseThrow();
    byte[] pub = HEX.parseHex(pubHex);
    byte[] pop = HEX.parseHex(popHex);
    assertEquals(PoolParameters.LEIOS_PUBKEY_SIZE, pub.length);
    assertEquals(PoolParameters.LEIOS_POSSESSION_PROOF_SIZE, pop.length);
    assertArrayEquals(pub, key.publicKey());
    assertArrayEquals(pop, key.possessionProof());
    assertFalse(BlsVote.verifyPossessionProof(pub, pop, BlsVote.PopDst.POP_SUITE));
    assertTrue(BlsVote.verifyPossessionProof(pub, pop, BlsVote.PopDst.SIGNING_SUITE));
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

  private static String genesis() {
    return "{"
        + "\"initialFunds\": {"
        + "\""
        + base(CRED_A)
        + "\": "
        + STAKE_A
        + ", \""
        + base(CRED_B)
        + "\": "
        + STAKE_B
        + ", \""
        + base(CRED_C)
        + "\": "
        + STAKE_C
        + ", \""
        + base(CRED_NULL)
        + "\": "
        + STAKE_NULL
        + "}, \"staking\": {\"pools\": {"
        + poolWithKey(POOL_A, VRF_A, REWARD_A, PUB_A, POP_A)
        + ", "
        + poolWithKey(POOL_B, VRF_B, REWARD_B, PUB_B, POP_B)
        + ", "
        + poolWithKey(POOL_C, VRF_C, REWARD_C, PUB_C, POP_C)
        + ", "
        + poolWithRawLeios(POOL_NULL, VRF_NULL, REWARD_NULL, "null")
        + "}, \"stake\": {"
        + "\""
        + CRED_A
        + "\": \""
        + POOL_A
        + "\", \""
        + CRED_B
        + "\": \""
        + POOL_B
        + "\", \""
        + CRED_C
        + "\": \""
        + POOL_C
        + "\", \""
        + CRED_NULL
        + "\": \""
        + POOL_NULL
        + "\"}}}";
  }

  /** Header {@code 0x00} base address: 1 + 28-byte payment + 28-byte stake credential. */
  private static String base(String credential) {
    return "00" + "11".repeat(28) + credential;
  }

  private static String document(String poolEntry) {
    return "{\"staking\": {\"pools\": {" + poolEntry + "}, \"stake\": {}}}";
  }

  private static String poolWithKey(
      String id, String vrf, String reward, String pubHex, String popHex) {
    return poolWithRawLeios(id, vrf, reward, keyObject(pubHex, popHex));
  }

  private static String poolWithoutLeiosKey(String id, String vrf, String reward) {
    return "\""
        + id
        + "\": {\"cost\": 0, \"margin\": 0, \"pledge\": 0, \"owners\": [], \"relays\": [],"
        + " \"metadata\": null, \"vrf\": \""
        + vrf
        + "\", \"rewardAccount\": {\"credential\": {\"keyHash\": \""
        + reward
        + "\"}, \"network\": \"Testnet\"}}";
  }

  private static String poolWithRawLeios(String id, String blsKeyJson) {
    return poolWithRawLeios(id, VRF_A, REWARD_A, blsKeyJson);
  }

  private static String poolWithRawLeios(String id, String vrf, String reward, String blsKeyJson) {
    return "\""
        + id
        + "\": {\"cost\": 0, \"margin\": 0, \"pledge\": 0, \"owners\": [], \"relays\": [],"
        + " \"metadata\": null, \"vrf\": \""
        + vrf
        + "\", \"rewardAccount\": {\"credential\": {\"keyHash\": \""
        + reward
        + "\"}, \"network\": \"Testnet\"}, \"blsKey\": "
        + blsKeyJson
        + "}";
  }

  private static String keyObject(String pubHex, String popHex) {
    return "{\"blsPubKey\": \"" + pubHex + "\", \"blsPossessionProof\": \"" + popHex + "\"}";
  }
}
