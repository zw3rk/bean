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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code Z-FOLDLOCK}: {@link SnapshotNodeQueryState#stakeDelegDepositsCbor},
 * {@link SnapshotNodeQueryState#poolStateCbor}, and {@link
 * SnapshotNodeQueryState#stakeSnapshotsCbor} extract only the in-memory projections inside {@link
 * LedgerReadGate#read} and perform CBOR response encoding (and query argument decoding) outside the
 * ledger monitor while preserving byte-for-byte identical CBOR replies.
 */
final class Regression_z_foldlock_query_outside_gate {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] h32(int b) {
    byte[] out = new byte[32];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i < 15; i++) {
      if (i == 5) {
        w.writeUInt(KEY_DEPOSIT);
      } else if (i == 6) {
        w.writeUInt(POOL_DEPOSIT);
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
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

  private static LedgerState populatedLedger() {
    LedgerState ls = new LedgerState();
    PoolParameters params =
        new PoolParameters(
            1_000_000L,
            340L,
            new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
            Credential.keyHash(h28(0x55)),
            List.of(Credential.keyHash(h28(0xaa))),
            List.of(new Relay.Host("relay.bean", 3001)));
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(new StakeDelegationCerts.PoolDelegation(Credential.keyHash(h28(0xaa)), h28(7))),
            List.of(Credential.keyHash(h28(0xaa))),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(h28(7), h32(0x99), params)),
            List.of(new StakeDelegationCerts.PoolRetirement(h28(7), 99L))));
    var stake = Map.of(Credential.keyHash(h28(0xaa)), 100L);
    var deleg = Map.of(Credential.keyHash(h28(0xaa)), h28(7));
    var snap = new StakeSnapshot(stake, deleg);
    ls.seedSnapshots(snap, snap, snap, 42L);
    ls.seedDelegations(deleg);
    ls.seedIncrementalStakeByCredential(Map.of(Credential.keyHash(h28(0xaa)), 90L));
    ls.seedRewards(Map.of(Credential.keyHash(h28(0xaa)), 10L));
    ls.seedPots(new Pots(0L, MAX_SUPPLY - 1000L, 0L));
    return ls;
  }

  private static byte[] credSet(Credential... creds) {
    CborWriter w = new CborWriter().writeArrayHeader(creds.length);
    for (Credential c : creds) {
      StakingQueryCodec.writeCredential(w, c);
    }
    return w.toByteArray();
  }

  @Test
  void stakingQueriesEncodeCborOutsideGateAndPreserveByteExactOutput() {
    LedgerState ledger = populatedLedger();
    Object monitor = new Object();
    SnapshotNodeQueryState state = new SnapshotNodeQueryState(pparams(), null, stubReader(), true);
    state.setNetworkId(0);
    state.setMaxLovelaceSupply(MAX_SUPPLY);
    state.bindLedgerState(LedgerReadGate.over(monitor, () -> ledger));

    Credential cred = Credential.keyHash(h28(0xaa));
    byte[] depositsReply = state.stakeDelegDepositsCbor(credSet(cred));
    byte[] expectedDeposits = StakingQueryCodec.encodeDeposits(Map.of(cred, KEY_DEPOSIT));
    assertArrayEquals(expectedDeposits, depositsReply);

    byte[] poolStateReply = state.poolStateCbor(null);
    List<StakingQueryCodec.StakePoolParam> registered =
        LedgerStakeQueries.collectPoolParams(ledger, ledger.registeredPoolIds(), 0);
    List<StakingQueryCodec.StakePoolParam> future =
        LedgerStakeQueries.collectFutureStakePoolParams(ledger, ledger.registeredPoolIds(), 0);
    Map<byte[], Long> retiring = new LinkedHashMap<>();
    Map<byte[], Long> poolDeposits = new LinkedHashMap<>();
    retiring.put(h28(7), 99L);
    poolDeposits.put(h28(7), POOL_DEPOSIT);
    byte[] expectedPoolState =
        StakingQueryCodec.wrapCbor(
            StakingQueryCodec.encodePoolState(registered, future, retiring, poolDeposits));
    assertArrayEquals(expectedPoolState, poolStateReply);

    byte[] snapshotsReply = state.stakeSnapshotsCbor(null);
    Map<byte[], long[]> perPool = new LinkedHashMap<>();
    perPool.put(h28(7), new long[] {100L, 100L, 100L});
    byte[] expectedSnapshots =
        StakingQueryCodec.wrapCbor(
            StakingQueryCodec.encodeStakeSnapshots(perPool, 100L, 100L, 100L));
    assertArrayEquals(expectedSnapshots, snapshotsReply);

    // Every projection helper called inside gate.read must return an unencoded projection (never a
    // pre-encoded byte[] CBOR blob), matching stakeDistribution's StakeDistribution record.
    for (String helperName : List.of("deposits", "poolState", "stakeSnapshots")) {
      Method helper =
          Arrays.stream(SnapshotNodeQueryState.class.getDeclaredMethods())
              .filter(m -> m.getName().equals(helperName))
              .findFirst()
              .orElseThrow(() -> new AssertionError("Missing projection helper: " + helperName));
      assertNotEquals(
          byte[].class,
          helper.getReturnType(),
          helperName
              + " runs inside LedgerReadGate.read and must return raw domain data, not encoded"
              + " CBOR byte[]");
    }
  }

  @Test
  void poolStateAndStakeSnapshotsDecodeQueryArgumentsBeforeEnteringLedgerReadGate() {
    LedgerState ledger = populatedLedger();
    AtomicInteger gateReads = new AtomicInteger();
    SnapshotNodeQueryState state = new SnapshotNodeQueryState(pparams(), null, stubReader(), true);
    state.setNetworkId(0);
    state.bindLedgerState(
        LedgerReadGate.confined(
            () -> {
              gateReads.incrementAndGet();
              return ledger;
            }));

    // Malformed Maybe(Set PoolId): 2-element array [1] truncated before second element.
    byte[] malformedMaybePoolIdSet = new byte[] {(byte) 0x82, 0x01};
    assertThrows(CborException.class, () -> state.poolStateCbor(malformedMaybePoolIdSet));
    assertEquals(
        0,
        gateReads.get(),
        "poolStateCbor must decode maybePoolIdSetCbor before acquiring LedgerReadGate");

    assertThrows(CborException.class, () -> state.stakeSnapshotsCbor(malformedMaybePoolIdSet));
    assertEquals(
        0,
        gateReads.get(),
        "stakeSnapshotsCbor must decode maybePoolIdSetCbor before acquiring LedgerReadGate");
    assertTrue(gateReads.get() == 0);
  }
}
