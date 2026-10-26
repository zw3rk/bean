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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosVotingKeys;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * W42-8-N1 re-check. Tag 40 reports the live {@code bksRegisteredIn}. Tag 41's current committee
 * expires from {@link LedgerState#leiosKeyStampFor}. After the snapshot that froze the adopted key
 * has rotated into the set, both are that epoch. An unknown stamp still refuses tag 40 and is still
 * honoured by the committee lookup.
 */
final class W42PoolReapStampQueryTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] NOTHING = new byte[] {(byte) 0x80};
  private static final byte[] POOL = filled(28, 0x07);
  private static final String POOL_HEX = HEX.formatHex(POOL);
  private static final long MAX_AGE = 374L;

  @Test
  void tag40AndTheCommitteeUseTheOriginalEpochAfterASameKeyReRegistration() {
    LedgerState ledger = armed();
    register(ledger, key(0x01));
    ledger.tickEpoch();
    ledger.tickEpoch();
    register(ledger, key(0x01));
    ledger.tickEpoch();
    ledger.tickEpoch();
    assertEquals(BigInteger.valueOf(10L), tag40Epoch(ledger));
    assertEquals(Optional.of(10L), ledger.leiosKeyStampFor(POOL_HEX, ledger.currentEpoch()));
    assertTrue(
        LeiosLedgerCertVerifier.frozenKeyLookup(ledger, ledger.currentEpoch(), MAX_AGE)
            .apply(POOL_HEX)
            .orElseThrow()
            .rawLeiosKey()
            .isPresent());
    LeiosVotingKeys keys =
        new LeiosVotingKeys(
            Map.of(
                POOL_HEX, new LedgerState.LeiosKeyState(filled(96, 0x01), filled(48, 0x01), 10L)),
            MAX_AGE);
    assertTrue(keys.activeFor(POOL_HEX, 10L + MAX_AGE - 1).isPresent());
    assertTrue(keys.activeFor(POOL_HEX, 10L + MAX_AGE).isEmpty());
  }

  @Test
  void tag40ReportsTheAdoptionEpochOnceTheRotatedKeyIsSeated() {
    LedgerState ledger = armed();
    register(ledger, key(0x01));
    ledger.tickEpoch();
    ledger.tickEpoch();
    register(ledger, key(0x02));
    ledger.tickEpoch();
    assertEquals(BigInteger.valueOf(13L), tag40Epoch(ledger));
    assertEquals(Optional.of(10L), ledger.leiosKeyStampFor(POOL_HEX, 13L));
    ledger.tickEpoch();
    assertEquals(BigInteger.valueOf(13L), tag40Epoch(ledger));
    assertEquals(Optional.of(13L), ledger.leiosKeyStampFor(POOL_HEX, ledger.currentEpoch()));
    assertTrue(
        LeiosLedgerCertVerifier.frozenKeyLookup(ledger, ledger.currentEpoch(), MAX_AGE)
            .apply(POOL_HEX)
            .orElseThrow()
            .rawLeiosKey()
            .isPresent());
  }

  @Test
  void anUnknownStampStillRefusesTag40AndIsHonouredByTheCommitteeLookup() {
    LedgerState ledger = new LedgerState();
    ledger.setLeiosPrototype(LeiosPrototype.W42);
    PoolParameters params = key(0x01);
    StakeSnapshot set = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of(POOL_HEX, params));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    ledger.seedSnapshots(empty, set, empty, 5L);
    register(ledger, key(0x01).withLeiosKey(Optional.empty()));
    ledger.seedPoolLeiosKeys(
        Map.of(POOL_HEX, new LedgerState.LeiosKeyState(filled(96, 0x01), filled(48, 0x01), -1L)));
    assertNull(W42LedgerQueries.stakePoolRows(ledger, NOTHING, false, 1));
    assertTrue(
        LeiosLedgerCertVerifier.frozenKeyLookup(ledger, 5L, MAX_AGE)
            .apply(POOL_HEX)
            .orElseThrow()
            .rawLeiosKey()
            .isPresent());
    assertFalse(ledger.w42BlsStamp(POOL_HEX).isPresent());
  }

  @Test
  void upperHalfUnsignedPledgeAndCostProjectAndEncodeAsNonNegativeWord64() {
    LedgerState ledger = armed();
    long minBit63 = Long.MIN_VALUE; // 2^63
    long maxUint64 = -1L; // 2^64 - 1
    PoolParameters current =
        new PoolParameters(
                minBit63,
                maxUint64,
                Ratio.of(1, 50),
                Credential.keyHash(filled(28, 0x55)),
                List.of())
            .withLeiosKey(
                Optional.of(PoolParameters.encodeLeiosKey(filled(96, 0x01), filled(48, 0x01))));
    PoolParameters future =
        new PoolParameters(
                maxUint64,
                minBit63,
                Ratio.of(1, 50),
                Credential.keyHash(filled(28, 0x55)),
                List.of())
            .withLeiosKey(
                Optional.of(PoolParameters.encodeLeiosKey(filled(96, 0x02), filled(48, 0x02))));
    register(ledger, current);
    register(ledger, future);

    List<W42StakingQueries.StakePoolRow> rows =
        W42LedgerQueries.stakePoolRows(ledger, NOTHING, false, 1);
    assertEquals(1, rows.size());
    W42StakingQueries.StakePoolState state = rows.get(0).state();
    BigInteger twoPow63 = BigInteger.ONE.shiftLeft(63);
    BigInteger maxWord64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    assertEquals(twoPow63, state.pledge());
    assertEquals(maxWord64, state.cost());
    assertEquals(maxWord64, state.future().pledge());
    assertEquals(twoPow63, state.future().cost());

    byte[] encoded = W42StakingQueries.encodeStakePoolState(rows);
    List<W42StakingQueries.StakePoolRow> decoded = W42StakingQueries.decodeStakePoolState(encoded);
    assertEquals(twoPow63, decoded.get(0).state().pledge());
    assertEquals(maxWord64, decoded.get(0).state().cost());
    assertEquals(maxWord64, decoded.get(0).state().future().pledge());
    assertEquals(twoPow63, decoded.get(0).state().future().cost());
  }

  private static BigInteger tag40Epoch(LedgerState ledger) {
    List<W42StakingQueries.StakePoolRow> rows =
        W42LedgerQueries.stakePoolRows(ledger, NOTHING, false, 1);
    assertEquals(1, rows.size());
    return rows.get(0).state().bls().epoch();
  }

  private static LedgerState armed() {
    LedgerState ledger = new LedgerState();
    ledger.setLeiosPrototype(LeiosPrototype.W42);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 10L);
    return ledger;
  }

  private static void register(LedgerState ledger, PoolParameters params) {
    ledger.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(POOL, filled(32, 0x99), params)),
            List.of()));
  }

  private static PoolParameters key(int b) {
    return new PoolParameters(
            1_000L, 340L, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x55)), List.of())
        .withLeiosKey(Optional.of(PoolParameters.encodeLeiosKey(filled(96, b), filled(48, b))));
  }

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }
}
