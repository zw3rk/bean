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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeLoader;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.LeiosVotingKeys;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.node.genesis.GenesisStakeDistribution;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * BF-1 (LEIOS-W51 N8): Leios voting-key expiry.
 *
 * <p>Upstream, cardano-ledger {@code 5c12db1f} (the cardano-node 11.3.0.164 pin):
 *
 * <ul>
 *   <li>{@code State/Leios.hs:116-120}: a seat keeps its key only while {@code epochNo <
 *       bksRegisteredIn + maxKeyAge}, judged against the epoch the committee governs ({@code
 *       State/SnapShots.hs:460-466}: the mark taken in {@code e} seats the committee of {@code
 *       e+1}). An aged-out key leaves the pool seated, keyless.
 *   <li>{@code Dijkstra/Rules/Snap.hs:177-179}: {@code maxKeyAge = ceiling (maxKESEvo *
 *       slotsPerKESPeriod % slotsPerEpoch) + 2}.
 *   <li>{@code Shelley/Transition.hs:541-543,567-569}: a genesis pool's key is registered in the
 *       genesis epoch ({@code mkStakePoolState (nes ^. nesELL)}).
 *   <li>{@code State/StakePool.hs:344-351}: re-registering the same key keeps its original epoch;
 *       {@code Dijkstra/Rules/PoolUpdate.hs:79-80} stamps a new key {@code succ e}.
 * </ul>
 *
 * <p>N8 ({@code epochLength=60}, {@code slotsPerKESPeriod=30}, {@code maxKESEvolutions=2}, one
 * genesis pool): {@code maxKeyAge = 3}, so the genesis key is honoured for epochs 0-2 and seat 0
 * is keyless from epoch 3. bean kept it keyed in epochs 3 and 4: the genesis seed left the key
 * without a registration stamp, which the committee key lookup reads as "not expired".
 */
final class Regression_bf1_leios_key_expiry {

  private static final HexFormat HEX = HexFormat.of();

  // N8's genesis timing.
  private static final long MAX_KES_EVOLUTIONS = 2;
  private static final long SLOTS_PER_KES_PERIOD = 30;
  private static final long EPOCH_LENGTH = 60;
  private static final long MAX_KEY_AGE =
      LeiosVotingKeys.maxKeyAgeEpochs(MAX_KES_EVOLUTIONS, SLOTS_PER_KES_PERIOD, EPOCH_LENGTH);

  private static final String POOL = "6f1b079433f84acb8e4cc5faebae582d2e3fd7eeb13ee7111be91c9b";
  private static final byte[] POOL_ID = HEX.parseHex(POOL);
  private static final String VRF =
      "df8f61e2b7e0793ccbc58463a1849fe89470a2c52a406345c4da4bac5585407a";
  private static final String REWARD = "3fee4e5565080db996687d2f57c4b44e8ffe0870c4cbb2251fe26e15";
  private static final String CRED = "229c1ef7ee70091be326d0ffc140d054a028864bd4a860aafd3a1b25";
  private static final String ADDRESS =
      "001c82bd289a68eadfcb0e6cb181aa84ea8eff7ab9155a2c4193f3906c" + CRED;
  private static final long STAKE = 900_000_000L;

  /** The genesis pool's voting key (upstream's GoldenSpec key from 32 zero bytes). */
  private static final BigInteger SK = BlsVote.secretKeyFromIetfKeygen(new byte[32]);

  @BeforeEach
  void armW49() {
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W49);
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  /** (+) {@code ceil((2 * 30) / 60) + 2 = 3}, N8's bound (and musashi's 374 as a control). */
  @Test
  void maxKeyAgeIsDerivedFromTheKesLifetime() {
    assertEquals(3L, MAX_KEY_AGE);
    assertEquals(374L, LeiosVotingKeys.maxKeyAgeEpochs(62, 129_600, 21_600));
    // ceiling, not floor: 61 KES slots over 60-slot epochs round up to 2 epochs.
    assertEquals(4L, LeiosVotingKeys.maxKeyAgeEpochs(1, 61, 60));
  }

  /** (+) A genesis pool's key is registered in the genesis epoch ({@code nesELL} = 0). */
  @Test
  void aGenesisKeyIsStampedWithTheGenesisEpoch() {
    LedgerState ledger = genesisLedger(Optional.of(blsKeyObject()));
    for (long committeeEpoch = 1; committeeEpoch <= 5; committeeEpoch++) {
      assertEquals(Optional.of(0L), ledger.leiosKeyStampFor(POOL, committeeEpoch));
    }
  }

  /** (-) A genesis pool with no voting key gets no registration stamp ({@code SNothing}). */
  @Test
  void aKeylessGenesisPoolIsNotStamped() {
    LedgerState ledger = genesisLedger(Optional.empty());
    assertEquals(Optional.empty(), ledger.leiosKeyStampFor(POOL, 1));
  }

  /**
   * (+/-) The N8 timeline through the production composition (the set snapshot's frozen key,
   * judged by {@link LeiosLedgerCertVerifier#frozenKeyLookup}, seated by {@link
   * LeiosProducerService#buildCommitteeState}): seat 0 keyed with the genesis key in epochs 0-2,
   * seated KEYLESS in epochs 3 and 4, and bean's own pool abstains there.
   */
  @Test
  void n8TheGenesisSeatGoesKeylessAtEpochThree() {
    LedgerState ledger = genesisLedger(Optional.of(blsKeyObject()));
    byte[] seatedKey = BlsVote.compressedPublicKeyW49(BlsVote.publicKeyW49(SK));
    for (long epoch = 0; epoch <= 4; epoch++) {
      if (epoch > 0) {
        ledger.tickEpoch();
      }
      assertEquals(epoch, ledger.currentEpoch());
      LeiosProducerService.CommitteeState committee = committeeFor(ledger, epoch);
      assertEquals(1, committee.committee().size(), "epoch " + epoch + ": the pool stays seated");
      byte[] key = committee.committeeKeys().get(0);
      if (epoch < 3) {
        assertArrayEquals(seatedKey, key, "epoch " + epoch + ": the genesis key is honoured");
        assertEquals(1, committee.localPools().size(), "epoch " + epoch + ": bean votes");
      } else {
        assertTrue(
            LeiosVoteTally.isKeylessSeatKey(key),
            "epoch " + epoch + ": 0 + maxKeyAge(3) <= epoch, so seat 0 is keyless");
        assertTrue(committee.localPools().isEmpty(), "epoch " + epoch + ": bean abstains");
      }
    }
  }

  /**
   * (+/-) A peer's vote for seat 0: counted in epoch 2 (key honoured), not counted in epoch 3 —
   * the keyless seat's placeholder verifies no signature, so the tally drops it uncounted and no
   * quorum forms.
   */
  @Test
  void n8APeerVoteForTheExpiredSeatIsNotCounted() {
    LedgerState ledger = genesisLedger(Optional.of(blsKeyObject()));
    ledger.tickEpoch();
    ledger.tickEpoch();
    byte[] rb = filled(32, 0x3C);
    byte[] signature = BlsVote.signDemoVote(SK, LeiosVoteTally.signableMessage(rb));

    LeiosVoteTally epoch2 = tally(committeeFor(ledger, 2), rb);
    assertEquals(LeiosVoteTally.Judgement.ACCEPTED, epoch2.judge(rb, 0, signature));
    assertTrue(epoch2.hasQuorum());

    ledger.tickEpoch();
    LeiosVoteTally epoch3 = tally(committeeFor(ledger, 3), rb);
    assertEquals(LeiosVoteTally.Judgement.INVALID_SIGNATURE, epoch3.judge(rb, 0, signature));
    assertEquals(0, epoch3.collectedCount());
    assertFalse(epoch3.hasQuorum());
  }

  /**
   * (+) Same-key re-registration keeps the original epoch ({@code StakePool.hs:344-351}), so the
   * key expires on its original schedule: registered in 300, re-registered unchanged in 301, keyed
   * for the committee of 302, keyless from 303 = 300 + maxKeyAge.
   */
  @Test
  void aSameKeyReRegistrationKeepsTheOriginalEpochAndExpiresOnIt() {
    LedgerState s = armed();
    register(s, withKey(0x01));
    s.tickEpoch(); // 301
    register(s, withKey(0x01, 999L));
    s.tickEpoch(); // 302: POOLUPDATE adopts the row, same key
    assertEquals(300L, s.w42BlsStamp(POOL).orElseThrow().registeredIn());
    assertEquals(Optional.of(300L), s.leiosKeyStampFor(POOL, 303L));
    assertTrue(honouredKey(s, 302).isPresent(), "302 < 300 + 3");
    s.tickEpoch(); // 303
    assertEquals(Optional.empty(), honouredKey(s, 303), "303 >= 300 + 3: keyless");
    s.tickEpoch(); // 304
    assertEquals(Optional.empty(), honouredKey(s, 304), "the same key never gets a new lifetime");
  }

  /**
   * (-) Control: a NEW key starts a fresh lifetime stamped {@code succ e} (303, POOLUPDATE at the
   * boundary into 302). The committee of 303 still holds the old key, frozen before POOLUPDATE, and
   * that key has aged out; the committee of 304 holds the new key, honoured until 306.
   */
  @Test
  void aRotatedKeyStartsAFreshLifetime() {
    LedgerState s = armed();
    register(s, withKey(0x01));
    s.tickEpoch(); // 301
    register(s, withKey(0x02));
    s.tickEpoch(); // 302
    assertEquals(303L, s.w42BlsStamp(POOL).orElseThrow().registeredIn());
    assertArrayEquals(leiosKey(0x01), honouredKey(s, 302).orElseThrow());
    s.tickEpoch(); // 303
    assertEquals(Optional.empty(), honouredKey(s, 303), "the frozen old key aged out");
    s.tickEpoch(); // 304
    assertArrayEquals(leiosKey(0x02), honouredKey(s, 304).orElseThrow());
    s.tickEpoch(); // 305
    s.tickEpoch(); // 306
    assertEquals(Optional.empty(), honouredKey(s, 306), "306 >= 303 + 3");
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  private static LedgerState genesisLedger(Optional<String> blsKeyJson) {
    LedgerState ledger = new LedgerState();
    ledger.setLeiosPrototype(LeiosPrototype.W49);
    GenesisStakeDistribution.seedInto(ledger, ShelleyGenesisInjection.parse(genesis(blsKeyJson)));
    return ledger;
  }

  /** The committee of {@code epoch} exactly as the vote and certificate paths build it. */
  private static LeiosProducerService.CommitteeState committeeFor(LedgerState ledger, long epoch) {
    LeiosBlsStakeDistribution distribution =
        LeiosBlsStakeLoader.join(
            ledger.leiosCommitteeDistributionForEpoch(epoch).orElseThrow(),
            LeiosLedgerCertVerifier.frozenKeyLookup(ledger, epoch, MAX_KEY_AGE),
            LeiosVotingKeys.NONE,
            -1);
    return LeiosProducerService.buildCommitteeState(
            epoch,
            distribution,
            Map.of(POOL, List.of(SK)),
            List.of(POOL_ID),
            params(),
            LeiosPrototype.W49)
        .orElseThrow();
  }

  private static LeiosVoteTally tally(LeiosProducerService.CommitteeState committee, byte[] rb) {
    return new LeiosVoteTally(committee.committee(), committee.committeeKeys(), rb, 3, 4);
  }

  /** N8's dijkstra genesis: 1000/4000/7000 ms periods, committee size 3, τ = 3/4. */
  private static LeiosParams params() {
    return LeiosParams.fromDijkstraGenesis(
        1_000, 4_000, 7_000, 3, 3, 4, 40_000, 260_000, 524_288, 1_000);
  }

  private static String blsKeyObject() {
    return "{\"blsPubKey\": \""
        + HEX.formatHex(BlsVote.publicKeyW49(SK))
        + "\", \"blsPossessionProof\": \""
        + HEX.formatHex(BlsVote.possessionProofW49(SK, BlsVote.PopDst.POP_SUITE))
        + "\"}";
  }

  /** One genesis pool under {@code extraConfig.stakePools.data}, with all the stake. */
  private static String genesis(Optional<String> blsKeyJson) {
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

  private static LedgerState armed() {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.W49);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    return s;
  }

  private static void register(LedgerState s, PoolParameters params) {
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(POOL_ID, filled(32, 0xEA), params)),
            List.of()));
  }

  /** The raw key the committee lookup leaves on the pool for {@code epoch}, or empty if keyless. */
  private static Optional<byte[]> honouredKey(LedgerState s, long epoch) {
    assertEquals(epoch, s.currentEpoch());
    return LeiosLedgerCertVerifier.frozenKeyLookup(s, epoch, MAX_KEY_AGE)
        .apply(POOL)
        .orElseThrow()
        .rawLeiosKey();
  }

  private static PoolParameters withKey(int b) {
    return withKey(b, 340L);
  }

  private static PoolParameters withKey(int b, long cost) {
    return new PoolParameters(
            1_000L, cost, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x95)), List.of())
        .withLeiosKey(Optional.of(leiosKey(b)));
  }

  private static byte[] leiosKey(int b) {
    return PoolParameters.encodeBlsKeyW49(filled(192, b), filled(96, b));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
