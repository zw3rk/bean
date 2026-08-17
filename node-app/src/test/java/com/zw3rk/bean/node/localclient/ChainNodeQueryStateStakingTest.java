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
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * P1-a — the snapshot-less (from-genesis / magic-164) {@link ChainNodeQueryState} staking-read
 * glue: once the live {@link LedgerState} (the same {@code LedgerStateTracker} the σ path uses) is
 * bound, {@code query stake-address-info} (tag 10) and {@code query stake-pools} (tag 16) / {@code
 * query pool-params} (tag 17) read the <em>real</em> reward / delegation / pool state instead of
 * the empty default they used to fall through to. Before this fix a reward query on magic-164 read
 * unregistered/0 even though the tracker held the true balance.
 *
 * <p>Positive (bound → real balance / pool set / pool params), and the degrade-to-empty guard (no
 * ledger bound → null → the dispatcher answers empty, exactly as an unsynced node did — the UTxO /
 * tip path must never regress). The byte-exact wire shapes are pinned by {@link
 * StakingQueryCodecTest} and re-used verbatim via {@link LedgerStakeQueries}; here we assert the
 * <em>contents</em> by decoding.
 */
final class ChainNodeQueryStateStakingTest {

  /** A 28-byte hash whose bytes are all {@code b}. */
  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /** A 32-byte hash whose bytes are all {@code b}. */
  private static byte[] h32(int b) {
    byte[] out = new byte[32];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /** A ChainReader whose tip is origin — the staking queries never read it. */
  private static ChainReader originReader() {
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
   * A snapshot-less query-state bound to {@code ledger} (or to none when {@code ledger} is null).
   */
  private static ChainNodeQueryState queryState(LedgerState ledger) {
    ChainNodeQueryState s = new ChainNodeQueryState(originReader(), null);
    s.setNetworkId(0); // testnet — magic-164 is a testnet
    if (ledger != null) {
      s.bindLedgerState(() -> ledger);
    }
    return s;
  }

  /** A ledger with pool h28(0x07) registered and keyHash(0xaa) registered+delegated to it. */
  private static LedgerState populatedLedger() {
    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(
                new StakeDelegationCerts.PoolDelegation(Credential.keyHash(h28(0xaa)), h28(0x07))),
            List.of(Credential.keyHash(h28(0xaa))), // stake registrations
            List.of(), // deregistrations
            List.of(
                new StakeDelegationCerts.PoolRegistration(
                    h28(0x07), h32(0x99), poolParams())), // pool registration
            List.of())); // retirements
    ls.seedRewards(Map.of(Credential.keyHash(h28(0xaa)), 1_000_000L));
    return ls;
  }

  private static PoolParameters poolParams() {
    return new PoolParameters(
        0, // pledge
        0, // cost
        new Ratio(BigInteger.ZERO, BigInteger.ONE), // margin
        Credential.keyHash(h28(0x55)), // rewardAccount
        List.of()); // owners
  }

  // ---- tag 10 — GetFilteredDelegationsAndRewardAccounts ---------------------------------------

  @Test
  void delegationsAndRewardsNullWhenNoLedgerBound() {
    // Degrade exactly as the pre-change snapshot-less path did: null → the dispatcher emits [{},
    // {}].
    assertNull(queryState(null).delegationsAndRewardsCbor(credSet(Credential.keyHash(h28(0xaa)))));
  }

  @Test
  void delegationsAndRewardsServesRealRewardBalanceOnSnapshotlessPath() {
    // The gap this fixes: a bound tracker holds a 1_000_000 reward balance for a registered,
    // delegated credential, and the snapshot-less query path must serve it (was: 0/unregistered).
    byte[] cbor =
        queryState(populatedLedger())
            .delegationsAndRewardsCbor(credSet(Credential.keyHash(h28(0xaa))));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(2, r.readArrayHeader()); // [delegations, rewards]
    // delegations: { keyHash(0xaa) -> pool h28(0x07) }
    assertEquals(1, r.readMapHeader());
    readCredential(r);
    assertArrayEquals(h28(0x07), readBytes(r));
    // rewards: { keyHash(0xaa) -> 1_000_000 }  — the real balance, not 0.
    assertEquals(1, r.readMapHeader());
    readCredential(r);
    assertEquals(1_000_000L, r.readUInt());
  }

  @Test
  void delegationsAndRewardsOmitsUnregisteredCred() {
    byte[] cbor =
        queryState(populatedLedger())
            .delegationsAndRewardsCbor(credSet(Credential.keyHash(h28(0xbb))));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(2, r.readArrayHeader());
    assertEquals(0, r.readMapHeader()); // no delegations
    assertEquals(0, r.readMapHeader()); // no rewards
  }

  // ---- tag 16 — GetStakePools -----------------------------------------------------------------

  @Test
  void stakePoolsNullWhenNoLedgerBound() {
    assertNull(queryState(null).stakePoolsCbor());
  }

  @Test
  void stakePoolsReturnsRegisteredPoolOnSnapshotlessPath() {
    byte[] cbor = queryState(populatedLedger()).stakePoolsCbor();
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(258, r.readTag(), "encodeSet 258 tag");
    assertEquals(1, r.readArrayHeader());
    assertArrayEquals(h28(0x07), r.readByteString().toArray(ValueLayout.JAVA_BYTE));
  }

  // ---- tag 17 — GetStakePoolParams ------------------------------------------------------------

  @Test
  void poolParamsNullWhenNoLedgerBound() {
    assertNull(queryState(null).poolParamsCbor(poolIdSet(h28(0x07))));
  }

  @Test
  void poolParamsReturnsRegisteredPoolParamsOnSnapshotlessPath() {
    byte[] cbor = queryState(populatedLedger()).poolParamsCbor(poolIdSet(h28(0x07)));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readMapHeader());
    assertArrayEquals(h28(0x07), readBytes(r), "map key = pool id");
    assertEquals(9, r.readArrayHeader(), "value is a 9-element StakePoolParams array");
    assertArrayEquals(h28(0x07), readBytes(r), "field 0 poolId");
    assertArrayEquals(h32(0x99), readBytes(r), "field 1 vrf");
  }

  // ---- degrade / no-regression guards ---------------------------------------------------------

  @Test
  void tipStaysAtOriginEmptyRegardlessOfLedgerBinding() {
    // The tip path is untouched by the staking wiring: an origin reader still reports no tip.
    assertNull(queryState(populatedLedger()).tip().orElse(null));
  }

  @Test
  void utxoStaysEmptyWhenNoOverlaySupplied() {
    // The UTxO path is untouched: no overlay ⇒ null (dispatcher empties), even with a ledger bound.
    ChainNodeQueryState s = queryState(populatedLedger());
    assertNull(s.utxoByAddressCbor(new CborWriter().writeArrayHeader(0).toByteArray()));
    assertNull(s.utxoByTxInCbor(new CborWriter().writeArrayHeader(0).toByteArray()));
  }

  // ---- helpers --------------------------------------------------------------------------------

  private static byte[] poolIdSet(byte[]... ids) {
    CborWriter w = new CborWriter().writeArrayHeader(ids.length);
    for (byte[] id : ids) {
      w.writeBytes(id);
    }
    return w.toByteArray();
  }

  private static byte[] credSet(Credential... creds) {
    CborWriter w = new CborWriter().writeArrayHeader(creds.length);
    for (Credential c : creds) {
      StakingQueryCodec.writeCredential(w, c);
    }
    return w.toByteArray();
  }

  private static byte[] readBytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static void readCredential(CborReader r) {
    r.readArrayHeader();
    r.readUInt();
    r.readByteString();
  }
}
