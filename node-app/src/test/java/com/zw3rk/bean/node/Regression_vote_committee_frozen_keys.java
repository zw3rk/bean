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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * VOTE-COMMITTEE-LIVE-KEYS: the producer's Leios VOTE committee is keyed from the pool parameters
 * frozen into the {@code set} snapshot, with {@code maxKeyAge} expiry — the SAME derivation as the
 * certificate committee (L-CERT C2, {@code LeiosLedgerCertVerifier.frozenKeyLookup}).
 *
 * <p>Upstream has ONE committee: {@code getLeiosCommittee} reads {@code
 * esSnapshots.ssStakeSet.ssLeiosCommittee} both to cast a vote ({@code LeiosVoting.goVote} → {@code
 * getLeiosSeatId vk committee}) and to tally votes and check certificates ({@code
 * NodeKernel.newLeiosVoteState}, {@code Forker.applyBlock}) — ouroboros-consensus {@code 27fa649f}.
 * bean joined its vote committee against the LIVE registration map, so across a key rotation, a key
 * added to a keyless pool, or an expired key, bean seated a key the network does not hold: it
 * signed votes the network cannot verify, and judged incoming votes against the wrong key.
 *
 * <p>The scenario: pool {@code A} (bean's own) registered {@code K1} in epoch 300; the ledger is in
 * epoch 302, whose committee the {@code set} snapshot seats with {@code K1}. In 302 {@code A}
 * rotates to {@code K2} (a re-registration, effective 303, seated by the network in 304). Pool
 * {@code B} is seated keyless in 302 and registers {@code KB} in 302 (also seated in 304).
 */
final class Regression_vote_committee_frozen_keys {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] A = filled(28, 0xA1);
  private static final byte[] B = filled(28, 0xB2);
  private static final String A_HEX = HEX.formatHex(A);
  private static final String B_HEX = HEX.formatHex(B);
  private static final byte[] VRF_A = filled(32, 0xEA);
  private static final byte[] VRF_B = filled(32, 0xEB);
  private static final Credential CRED_A = Credential.keyHash(filled(28, 0x0A));
  private static final Credential CRED_B = Credential.keyHash(filled(28, 0x0B));

  private static final BigInteger K1 = sk(1);
  private static final BigInteger K2 = sk(2);
  private static final BigInteger KB = sk(3);

  /** magic-164's maxKeyAge: nothing expires in this scenario. */
  private static final long NO_EXPIRY = 374;

  /** Registered 300, committee epoch 302: with maxKeyAge 2, {@code K1} has just aged out. */
  private static final long EXPIRES_AT_302 = 2;

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 13 + 7);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  private static PoolParameters params(Optional<BigInteger> key) {
    return new PoolParameters(
            1_000L, 340L, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x95)), List.of())
        .withLeiosKey(
            key.map(
                k ->
                    PoolParameters.encodeLeiosKey(
                        BlsVote.publicKey(k), BlsVote.possessionProof(k, BlsVote.PopDst.SIGNING_SUITE))));
  }

  private static TxStakeCerts register(byte[] pool, byte[] vrf, Optional<BigInteger> key) {
    return new TxStakeCerts(
        List.of(),
        List.of(),
        List.of(),
        List.of(new PoolRegistration(pool, vrf, params(key))),
        List.of());
  }

  /**
   * The ledger in 302. {@code A} is stamped 300 (a new registration in 300); the {@code set}
   * snapshot seating 302 froze {@code A} with {@code K1} and {@code B} keyless; then, in 302,
   * {@code A} re-registers with {@code K2} and {@code B} with {@code KB} (live now, stamped 303).
   */
  private static LedgerStateTracker inEpoch302() {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.NONE);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300);
    s.applyStakeCerts(register(A, VRF_A, Optional.of(K1)));
    s.applyStakeCerts(register(B, VRF_B, Optional.empty()));
    s.tickEpoch();
    s.tickEpoch();
    StakeSnapshot set =
        new StakeSnapshot(
            Map.of(CRED_A, 100L, CRED_B, 300L),
            Map.of(CRED_A, A, CRED_B, B),
            Map.of(A_HEX, VRF_A, B_HEX, VRF_B),
            Map.of(A_HEX, params(Optional.of(K1)), B_HEX, params(Optional.empty())));
    s.seedSnapshots(set, set, set, 302);
    s.applyStakeCerts(register(A, VRF_A, Optional.of(K2)));
    s.applyStakeCerts(register(B, VRF_B, Optional.of(KB)));
    return new LedgerStateTracker(s);
  }

  private static LeiosBlsStakeDistribution voteCommittee(LedgerStateTracker t, long maxKeyAge) {
    PoolDistribution pd = t.poolDistributionForEpoch(302).orElseThrow();
    return LeiosBootWiring.leiosW32Distribution(t, pd, 302, maxKeyAge, null).orElseThrow();
  }

  private static LeiosBlsStake entry(LeiosBlsStakeDistribution d, byte[] pool) {
    return d.entries().stream()
        .filter(e -> Arrays.equals(e.poolId(), pool))
        .findFirst()
        .orElseThrow();
  }

  private static LeiosProducerService producer(List<BigInteger> operatorKeysForA) {
    return LeiosProducerService.build(
            302,
            slot -> 302,
            voteCommittee(inEpoch302(), NO_EXPIRY),
            Map.of(A_HEX, operatorKeysForA),
            List.of(A),
            PARAMS,
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /** (+) Rotation: the seat holds the frozen {@code K1}, not the live {@code K2}. */
  @Test
  void aRotatedPoolIsSeatedWithTheFrozenKeyUntilTheNetworkSeatsTheNewOne() {
    LeiosBlsStake a = entry(voteCommittee(inEpoch302(), NO_EXPIRY), A);
    assertTrue(a.hasRegisteredKey(), "A is keyed");
    assertArrayEquals(
        BlsVote.publicKey(K1),
        a.blsPublicKey(),
        "302's seat for A is keyed K1 (frozen), not K2 (registered in 302, seated from 304)");
  }

  /** (−) A key registered on a keyless pool is not seated before the network seats it. */
  @Test
  void aKeyAddedToAKeylessPoolIsNotSeatedEarly() {
    assertFalse(
        entry(voteCommittee(inEpoch302(), NO_EXPIRY), B).hasRegisteredKey(),
        "B was frozen keyless; its KB is live but not seated until 304");
  }

  /** (−) Expiry: {@code K1} stamped 300, maxKeyAge 2 → dropped in 302; the seat stays, keyless. */
  @Test
  void anExpiredKeyLeavesTheVoteSeatKeyless() {
    LeiosBlsStakeDistribution d = voteCommittee(inEpoch302(), EXPIRES_AT_302);
    assertEquals(2, d.entries().size(), "no seat is dropped: seat indices must not shift");
    assertFalse(entry(d, A).hasRegisteredKey(), "302 >= 300 + 2: K1 aged out, and K2 is unseated");
  }

  /** (+) One committee: the vote committee is the certificate committee, entry for entry. */
  @Test
  void theVoteCommitteeIsTheCertificateCommittee() {
    LedgerStateTracker t = inEpoch302();
    PoolDistribution pd = t.poolDistributionForEpoch(302).orElseThrow();
    for (long maxKeyAge : new long[] {NO_EXPIRY, EXPIRES_AT_302}) {
      assertEquals(
          LeiosBootWiring.leiosCertCommitteeDistribution(t, pd, 302, maxKeyAge, null)
              .orElseThrow(),
          LeiosBootWiring.leiosW32Distribution(t, pd, 302, maxKeyAge, null).orElseThrow(),
          "maxKeyAge " + maxKeyAge);
    }
  }

  /**
   * (−) bean's own pool, operator holding ONLY the new key {@code K2}: the network seats {@code
   * K1}, so bean must not vote for A at all. Before the fix it signed with {@code K2} at A's seat
   * index — votes no peer can verify, which bean also counted in its own tally.
   */
  @Test
  void beanDoesNotSignWithAKeyTheNetworkHasNotSeated() {
    assertEquals(
        0,
        producer(List.of(K2)).localCommitteeCount(),
        "K2 is not the seated key: A must stay mute");
  }

  /** (+) An operator holding the rotation pair keeps voting, with the seated key. */
  @Test
  void theRotationPairKeepsVotingAcrossTheActivationWindow() {
    assertEquals(1, producer(List.of(K2, K1)).localCommitteeCount());
  }

  /** (+) An operator still holding only the old key {@code K1} keeps voting until 304. */
  @Test
  void theOldKeyAloneKeepsVotingUntilTheNewOneIsSeated() {
    assertEquals(1, producer(List.of(K1)).localCommitteeCount());
  }
}
