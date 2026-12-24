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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeLoader;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosSeatCommittee;
import com.zw3rk.bean.consensus.leios.LeiosVotingKeys;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * W42-8-R1. Tag 41 answers the committee {@link LeiosSeatCommittee} seats from the ledger. Tag 40
 * answers the registered pool, including its registration epoch and its delegators. A missing
 * ledger, a missing snapshot, or a Leios key with no known epoch is a refusal, not an empty map and
 * not {@code 82 80 81 80}.
 */
final class SnapshotNodeQueryStateW42AnswersTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, 1, 1);
  private static final byte[] NOTHING = new byte[] {(byte) 0x80};

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static ChainReader stubReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static SnapshotNodeQueryState state(LedgerState ledger) {
    SnapshotNodeQueryState state = new SnapshotNodeQueryState(null, stubReader());
    if (ledger != null) {
      state.bindLedgerState(() -> ledger);
    }
    return state;
  }

  private static PoolParameters plainParams() {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x55)), List.of());
  }

  /**
   * One pool, stake 100/100, frozen into the set snapshot at epoch 5. The mark snapshot is empty.
   */
  private static LedgerState seatedAtEpoch5() {
    byte[] pool = filled(28, 0x11);
    String hex = HEX.formatHex(pool);
    Credential delegator = Credential.keyHash(filled(28, 0xaa));
    PoolParameters params =
        plainParams()
            .withLeiosKey(
                Optional.of(PoolParameters.encodeLeiosKey(filled(96, 0x01), filled(48, 0x02))));
    StakeSnapshot set =
        new StakeSnapshot(
            Map.of(delegator, 100L),
            Map.of(delegator, pool),
            Map.of(hex, filled(32, 0x22)),
            Map.of(hex, params));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    LedgerState ledger = new LedgerState();
    ledger.setLeiosPrototype(LeiosPrototype.W42);
    ledger.seedSnapshots(empty, set, empty, 5);
    return ledger;
  }

  private static LedgerState registeredPool(long blsEpoch) {
    byte[] pool = filled(28, 0x07);
    LedgerState ledger = new LedgerState();
    ledger.seedPoolDeposit(500L);
    ledger.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(pool, filled(32, 0x99), plainParams())),
            List.of()));
    ledger.seedPoolLeiosKeys(
        Map.of(
            HEX.formatHex(pool),
            new LedgerState.LeiosKeyState(filled(96, 0x03), filled(48, 0x04), blsEpoch)));
    ledger.seedDelegations(Map.of(Credential.keyHash(filled(28, 0xaa)), pool));
    return ledger;
  }

  /** (+) Tag 41 returns the committee the W42 seat rule builds from the set snapshot. */
  @Test
  void tag41ReturnsTheSeatedCommittee() {
    LedgerState ledger = seatedAtEpoch5();
    SnapshotNodeQueryState state = state(ledger);
    state.bindLeiosCommittee(epoch -> PARAMS, 374);
    PoolDistribution distribution = ledger.leiosCommitteeDistributionForEpoch(5).orElseThrow();
    LeiosSeatCommittee selected =
        LeiosSeatCommittee.select(
            LeiosBlsStakeLoader.join(
                    distribution,
                    LeiosLedgerCertVerifier.frozenKeyLookup(ledger, 5, 374),
                    LeiosVotingKeys.NONE,
                    -1)
                .entries(),
            PARAMS,
            LeiosPrototype.W42);
    assertEquals(1, selected.size(), "the one pool is seated");
    assertEquals(100, selected.seats().get(0).weightNumerator());
    assertEquals(100, selected.seats().get(0).weightDenominator());
    List<W42StakingQueries.Seat> seats = new ArrayList<>();
    for (LeiosSeatCommittee.Seat seat : selected.seats()) {
      seats.add(
          new W42StakingQueries.Seat(
              Ratio.of(seat.weightNumerator(), seat.weightDenominator()),
              seat.verificationKey(),
              seat.poolId()));
    }
    byte[] expected =
        W42StakingQueries.encodeCommittee(
            new W42StakingQueries.Committee(seats, Optional.of(List.of())), LeiosPrototype.W42);
    assertFalse(Arrays.equals(W42StakingQueries.EMPTY_COMMITTEE, expected));
    byte[] answered = state.leiosCommitteeCbor();
    assertArrayEquals(expected, answered);
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(
            2, state, () -> Era.DIJKSTRA, null, null, () -> LeiosPrototype.W42);
    byte[] query = HEX.parseHex("820082008207811829");
    byte[] envelope = dispatcher.answer(query);
    assertEquals(0x81, envelope[0] & 0xff);
    assertArrayEquals(answered, Arrays.copyOfRange(envelope, 1, envelope.length));
  }

  /**
   * W42-8-R2. Three candidates. Size 2 in E−1, size 1 in E, size 3 in E+1. The current committee
   * has the two seats captured with the mark (E−1). The future committee has the one seat of E, not
   * the three of E+1. That current committee is the one {@link LeiosLedgerCertVerifier#fromLedger}
   * builds for E. On {@code 7d5f7fac2} the current committee had one seat.
   */
  @Test
  void tag41SeatsWithTheSizeCapturedAtTheMark() {
    long epoch = 5L;
    LedgerState ledger = threeCandidates(epoch);
    LongFunction<LeiosParams> schedule =
        e -> {
          if (e == epoch - 1) {
            return sized(2);
          }
          if (e == epoch) {
            return sized(1);
          }
          if (e == epoch + 1) {
            return sized(3);
          }
          return null;
        };
    SnapshotNodeQueryState state = state(ledger);
    state.bindLeiosCommittee(schedule, 374);
    byte[] answered = state.leiosCommitteeCbor();
    assertNotNull(answered);
    W42StakingQueries.Committee committee = W42StakingQueries.decodeCommittee(answered);
    assertEquals(2, committee.current().size(), "current committee uses the size in force in E-1");
    assertTrue(committee.future().isPresent());
    assertEquals(
        1, committee.future().orElseThrow().size(), "future committee uses the size in force in E");
    assertEquals(3, schedule.apply(epoch + 1).committeeSize());

    LeiosLedgerCertVerifier.EpochCommittee cert =
        LeiosLedgerCertVerifier.fromLedger(
                () -> epoch, e -> joinedSet(ledger, e, epoch), schedule, LeiosPrototype.W42)
            .apply(epoch)
            .orElseThrow();
    assertSeatsMatch(committee.current(), cert);
    assertEquals(
        committee.current().get(0).weight(), committee.future().orElseThrow().get(0).weight());
  }

  /**
   * (−) A schedule that cannot answer epoch + 1 refuses, including when the mark snapshot exists.
   */
  @Test
  void tag41RefusesWhenTheNextEpochHasNoParameters() {
    long epoch = 5L;
    SnapshotNodeQueryState state = state(threeCandidates(epoch));
    state.bindLeiosCommittee(e -> e == epoch || e == epoch - 1 ? sized(1) : null, 374);
    assertNull(state.leiosCommitteeCbor());
  }

  /**
   * (−) The size of the current committee is captured in E−1. A schedule that cannot answer E−1
   * refuses, rather than seating E with E's own size. The mark is absent, so this is not the
   * epoch+1 refusal.
   */
  @Test
  void tag41RefusesWhenTheCapturedSizeEpochHasNoParameters() {
    long epoch = 5L;
    LedgerState ledger = new LedgerState();
    ledger.seedSnapshots(null, candidateSnapshot(), emptySnapshot(), epoch);
    SnapshotNodeQueryState state = state(ledger);
    state.bindLeiosCommittee(e -> e == epoch || e == epoch + 1 ? sized(1) : null, 374);
    assertNull(state.leiosCommitteeCbor());
  }

  /** (−) No snapshots, or no governed size: refuse. Do not answer the empty committee. */
  @Test
  void tag41RefusesWhenTheCommitteeCannotBeBuilt() {
    SnapshotNodeQueryState unbound = state(seatedAtEpoch5());
    assertNull(unbound.leiosCommitteeCbor());
    SnapshotNodeQueryState noSnapshots = state(new LedgerState());
    noSnapshots.bindLeiosCommittee(epoch -> PARAMS, 374);
    assertNull(noSnapshots.leiosCommitteeCbor());
    SnapshotNodeQueryState noLedger = state(null);
    noLedger.bindLeiosCommittee(epoch -> PARAMS, 374);
    assertNull(noLedger.leiosCommitteeCbor());
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(
            2, noLedger, () -> Era.DIJKSTRA, null, null, () -> LeiosPrototype.W42);
    UnsupportedOperationException refused =
        assertThrows(
            UnsupportedOperationException.class,
            () -> dispatcher.answer(HEX.parseHex("820082008207811829")));
    assertTrue(refused.getMessage().contains("tag 41"), refused.getMessage());
  }

  /** (+) Tag 40 returns the pool, its registration epoch, and its delegator when asked. */
  @Test
  void tag40ReturnsThePoolItsEpochAndItsDelegators() {
    SnapshotNodeQueryState state = state(registeredPool(4));
    List<W42StakingQueries.StakePoolRow> omitted =
        W42StakingQueries.decodeStakePoolState(state.stakePoolStateCbor(NOTHING, false));
    assertEquals(1, omitted.size());
    W42StakingQueries.StakePoolState row = omitted.get(0).state();
    assertEquals(BigInteger.valueOf(4), row.bls().epoch());
    assertEquals(BigInteger.ONE, row.numDelegators());
    assertNull(
        row.delegators(),
        "the flag omits the set; it does not claim there are none by lying about the count");
    List<W42StakingQueries.StakePoolRow> included =
        W42StakingQueries.decodeStakePoolState(state.stakePoolStateCbor(NOTHING, true));
    assertEquals(1, included.get(0).state().delegators().size());
    assertEquals(Credential.keyHash(filled(28, 0xaa)), included.get(0).state().delegators().get(0));
    assertEquals(BigInteger.valueOf(500), included.get(0).state().deposit());
  }

  /** (−) A Leios key with no registration epoch refuses the query. */
  @Test
  void tag40RefusesWhenTheRegistrationEpochIsUnknown() {
    SnapshotNodeQueryState state = state(registeredPool(-1));
    assertNull(state.stakePoolStateCbor(NOTHING, false));
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(
            2, state, () -> Era.DIJKSTRA, null, null, () -> LeiosPrototype.W42);
    UnsupportedOperationException refused =
        assertThrows(
            UnsupportedOperationException.class,
            () -> dispatcher.answer(HEX.parseHex("82008200820783182880f4")));
    assertTrue(refused.getMessage().contains("tag 40"), refused.getMessage());
  }

  /** (+) A ledger that really has no pools answers an empty map, after the read. */
  @Test
  void tag40AnswersAnEmptyMapWhenTheLedgerHasNoPools() {
    SnapshotNodeQueryState state = state(new LedgerState());
    assertArrayEquals(new byte[] {(byte) 0xa0}, state.stakePoolStateCbor(NOTHING, false));
  }

  /** (−) No ledger at all is a refusal, including for tag 40. */
  @Test
  void tag40RefusesWhenNoLedgerIsBound() {
    assertNull(state(null).stakePoolStateCbor(NOTHING, true));
  }

  private static LeiosParams sized(int committeeSize) {
    return new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, committeeSize, 1);
  }

  /** Three registered pools, stakes 300, 200 and 100, frozen into both the set and the mark. */
  private static LedgerState threeCandidates(long epoch) {
    LedgerState ledger = new LedgerState();
    ledger.seedSnapshots(candidateSnapshot(), candidateSnapshot(), emptySnapshot(), epoch);
    return ledger;
  }

  private static StakeSnapshot candidateSnapshot() {
    int[] ids = {0x11, 0x22, 0x33};
    long[] stakes = {300L, 200L, 100L};
    Map<Credential, Long> stake = new HashMap<>();
    Map<Credential, byte[]> delegations = new HashMap<>();
    Map<String, byte[]> vrfs = new HashMap<>();
    Map<String, PoolParameters> params = new HashMap<>();
    for (int i = 0; i < ids.length; i++) {
      byte[] pool = filled(28, ids[i]);
      String hex = HEX.formatHex(pool);
      Credential delegator = Credential.keyHash(filled(28, 0xa0 + i));
      stake.put(delegator, stakes[i]);
      delegations.put(delegator, pool);
      vrfs.put(hex, filled(32, ids[i]));
      params.put(
          hex,
          plainParams()
              .withLeiosKey(
                  Optional.of(
                      PoolParameters.encodeLeiosKey(filled(96, ids[i]), filled(48, ids[i])))));
    }
    return new StakeSnapshot(stake, delegations, vrfs, params);
  }

  private static StakeSnapshot emptySnapshot() {
    return new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
  }

  private static Optional<LeiosBlsStakeDistribution> joinedSet(
      LedgerState ledger, long asked, long epoch) {
    if (asked != epoch) {
      return Optional.empty();
    }
    return ledger
        .leiosCommitteeDistributionForEpoch(epoch)
        .map(
            distribution ->
                LeiosBlsStakeLoader.join(
                    distribution, LeiosLedgerCertVerifier.frozenKeyLookup(ledger, epoch, 374)));
  }

  /**
   * The query seat is keyless ({@code null}) where the certificate committee stores the 96-zero
   * placeholder. Stake order and weight are the membership.
   */
  private static void assertSeatsMatch(
      List<W42StakingQueries.Seat> seats, LeiosLedgerCertVerifier.EpochCommittee cert) {
    List<LeiosCommittee.Member> members = cert.committee().members();
    assertEquals(members.size(), seats.size());
    long total = cert.committee().totalActiveStake();
    for (int i = 0; i < members.size(); i++) {
      assertEquals(Ratio.of(members.get(i).stake(), total), seats.get(i).weight());
      byte[] queryKey = seats.get(i).verificationKey();
      byte[] certKey = cert.keys().get(i);
      if (queryKey == null) {
        assertArrayEquals(new byte[96], certKey);
      } else {
        assertArrayEquals(queryKey, certKey);
      }
    }
  }
}
