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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression for LED10-1: {@code GetStakeSnapshots} (20) ignored the protocol version. Upstream
 * ({@code Cardano.Ledger.Api.State.Query}, {@code getStakeSnapshots}) answers an explicit filter
 * verbatim before protocol version 11 — requested pools absent from every snapshot are served with
 * {@code [0, 0, 0]} — and keeps only pools with positive stake from version 11 on.
 *
 * <p>(+) pre-11 behaviour is preserved (filter is the output domain, totals are full-map sums, and
 * an unparsable pparams array falls back to pre-11). (-) from version 11 on, pools with no stake in
 * any snapshot are dropped — a zero-stake entry the pre-fix code served.
 */
final class Regression_led10_1_stake_snapshots_protocol_version_membership {

  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /** A 30-field Conway PParams array whose protocol version is {@code [major, 0]}. */
  private static byte[] pparamsWithMajor(long major) {
    CborWriter w = new CborWriter().writeArrayHeader(30);
    for (int i = 0; i < 30; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
  }

  /** {@code Just <set>} pool-id filter in the list-encoded Maybe form the codec accepts. */
  private static byte[] poolIdSet(byte[]... pools) {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(pools.length);
    for (byte[] p : pools) {
      w.writeBytes(p);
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

  /**
   * mark = {poolA: 100, poolB: 50, poolC: 0}, set = go = {poolB: 50}. poolC is delegated but holds
   * no stake anywhere; absent pools appear in no snapshot at all.
   */
  private static LedgerState ledgerWithSnapshots() {
    byte[] poolA = h28(1);
    byte[] poolB = h28(2);
    byte[] poolC = h28(3);
    Credential alice = Credential.keyHash(h28(0xaa));
    Credential bob = Credential.keyHash(h28(0xbb));
    Credential carol = Credential.keyHash(h28(0xcc));
    StakeSnapshot mark =
        new StakeSnapshot(
            Map.of(alice, 100L, bob, 50L, carol, 0L),
            Map.of(alice, poolA, bob, poolB, carol, poolC));
    StakeSnapshot set = new StakeSnapshot(Map.of(bob, 50L), Map.of(bob, poolB));
    StakeSnapshot go = new StakeSnapshot(Map.of(bob, 50L), Map.of(bob, poolB));
    LedgerState ls = new LedgerState();
    ls.seedSnapshots(mark, set, go, 42L);
    return ls;
  }

  private static byte[] query(byte[] rawPParams, LedgerState ledger, byte[] filter) {
    SnapshotNodeQueryState state = new SnapshotNodeQueryState(rawPParams, null, stubReader(), true);
    state.bindLedgerState(LedgerReadGate.confined(() -> ledger));
    return state.stakeSnapshotsCbor(filter);
  }

  private static byte[] expected(Map<byte[], long[]> perPool) {
    return StakingQueryCodec.wrapCbor(
        StakingQueryCodec.encodeStakeSnapshots(perPool, 150L, 50L, 50L));
  }

  @Test
  void pre11FilterIsTheOutputDomain() {
    byte[] absent = h28(9);
    Map<byte[], long[]> perPool = new LinkedHashMap<>();
    perPool.put(h28(1), new long[] {100L, 0L, 0L});
    perPool.put(absent, new long[] {0L, 0L, 0L});
    assertArrayEquals(
        expected(perPool),
        query(pparamsWithMajor(10), ledgerWithSnapshots(), poolIdSet(h28(1), absent)),
        "pre-11: explicitly requested pools are answered even at zero stake");
  }

  @Test
  void pre11NullFilterServesZeroStakePools() {
    Map<byte[], long[]> perPool = new LinkedHashMap<>();
    perPool.put(h28(1), new long[] {100L, 0L, 0L});
    perPool.put(h28(2), new long[] {50L, 50L, 50L});
    perPool.put(h28(3), new long[] {0L, 0L, 0L});
    assertArrayEquals(
        expected(perPool),
        query(pparamsWithMajor(10), ledgerWithSnapshots(), null),
        "pre-11: the full union is served, including the zero-stake pool");
  }

  @Test
  void unparsablePparamsFallsBackToPre11() {
    // The 15-field test-seed array carries no protocol version: pre-11 behaviour applies.
    byte[] absent = h28(9);
    Map<byte[], long[]> perPool = new LinkedHashMap<>();
    perPool.put(absent, new long[] {0L, 0L, 0L});
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i < 15; i++) {
      w.writeUInt(0);
    }
    assertArrayEquals(
        expected(perPool),
        query(w.toByteArray(), ledgerWithSnapshots(), poolIdSet(absent)),
        "unparsable pparams: absent filtered pools are still answered with [0,0,0]");
  }

  @Test
  void post11FilterDropsPoolsWithoutStake() {
    byte[] absent = h28(9);
    Map<byte[], long[]> perPool = new LinkedHashMap<>();
    perPool.put(h28(1), new long[] {100L, 0L, 0L});
    assertArrayEquals(
        expected(perPool),
        query(pparamsWithMajor(11), ledgerWithSnapshots(), poolIdSet(h28(1), absent)),
        "from PV 11 on: requested pools with no stake in any snapshot are dropped");
  }

  @Test
  void post11NullFilterDropsZeroStakePoolsButKeepsTotals() {
    Map<byte[], long[]> perPool = new LinkedHashMap<>();
    perPool.put(h28(1), new long[] {100L, 0L, 0L});
    perPool.put(h28(2), new long[] {50L, 50L, 50L});
    assertArrayEquals(
        expected(perPool),
        query(pparamsWithMajor(11), ledgerWithSnapshots(), null),
        "from PV 11 on: only positive-stake pools are retained, totals stay full-map sums");
  }

  @Test
  void twoArgOverloadKeepsPre11RuleForReflectiveCallers() throws Exception {
    // The 2-argument overload stays (delegating with PV 10) so reflective callers keep working.
    Method m =
        SnapshotNodeQueryState.class.getDeclaredMethod(
            "stakeSnapshots", LedgerState.class, Set.class);
    m.setAccessible(true);
    Object view = m.invoke(null, ledgerWithSnapshots(), Set.of(HexFormat.of().formatHex(h28(9))));
    Method perPool = view.getClass().getDeclaredMethod("perPool");
    perPool.setAccessible(true);
    @SuppressWarnings("unchecked")
    Map<byte[], long[]> pools = (Map<byte[], long[]>) perPool.invoke(view);
    boolean found = false;
    for (byte[] key : pools.keySet()) {
      if (Arrays.equals(key, h28(9))) {
        found = true;
        assertTrue(Arrays.equals(new long[] {0L, 0L, 0L}, pools.get(key)));
      }
    }
    assertTrue(found, "the 2-arg overload answers absent pools with [0,0,0] (PV 10 rule)");
  }
}
