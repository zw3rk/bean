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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * HC84: a pool's {@code owners} is a {@code Set (KeyHash Staking)} encoded with {@code encCBOR}
 * ({@code State/StakePool.hs:686} at cardano-ledger {@code a8202cd7f3}), i.e. {@code encodeSet}:
 * tag 258, a definite array up to 23 elements and an indefinite one above ({@code
 * Binary/Encoding/Encoder.hs:479-490}). {@code GetStakePoolParams} and {@code GetPoolState} are
 * {@code LC.toEraCBOR @era} (ouroboros-consensus {@code 0ce94ef21} {@code
 * Shelley/Ledger/Query.hs:1025, :1027}), so the era's version (≥ 9) applies. The W42 {@code
 * GetStakePoolState} owners and delegators are {@code encCBOR} of a {@code Set} too ({@code
 * 9df9f98c} {@code Api/State/Query.hs:570-585}). {@code GetStakePools} is {@code toCBOR} ({@code
 * Query.hs:1024}), definite at every size: unchanged.
 */
final class Regression_hc84_pool_owner_sets_are_variable_length {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] h28(int i) {
    byte[] h = new byte[28];
    h[27] = (byte) i;
    return h;
  }

  private static List<Credential> owners(int n) {
    List<Credential> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(Credential.keyHash(h28(i)));
    }
    return out;
  }

  private static String stakePool(int owners) {
    PoolParameters pp =
        new PoolParameters(
            0L,
            340L,
            new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
            Credential.keyHash(h28(0x55)),
            owners(owners),
            List.of());
    CborWriter w = new CborWriter();
    StakingQueryCodec.writeStakePool(
        w, new StakingQueryCodec.StakePoolParam(h28(7), new byte[32], pp, 0));
    return HEX.formatHex(w.toByteArray());
  }

  /** (−) 24 owners: {@code 258(9f … ff)}; (+) 23: {@code 258(97 …)}. */
  @Test
  void stakePoolParamsOwnersFollowEncodeSet() {
    assertTrue(stakePool(24).contains("d901029f"), stakePool(24));
    assertTrue(stakePool(24).endsWith("ff80f6"), stakePool(24));
    assertTrue(stakePool(23).contains("d9010297"), stakePool(23));
  }

  /** (+) The {@code GetStakePools} id set stays definite above 23 (cardano-binary toCBOR). */
  @Test
  void getStakePoolsStaysDefinite() {
    Set<byte[]> ids = new java.util.HashSet<>();
    for (int i = 0; i < 24; i++) {
      ids.add(h28(i));
    }
    assertTrue(HEX.formatHex(StakingQueryCodec.encodePoolKeyHashSet(ids)).startsWith("d901029818"));
  }

  private static W42StakingQueries.StakePoolState w42State(int owners, int delegators) {
    List<byte[]> ownerHashes = new ArrayList<>();
    for (int i = 0; i < owners; i++) {
      ownerHashes.add(h28(i));
    }
    return new W42StakingQueries.StakePoolState(
        new byte[32],
        null,
        BigInteger.ZERO,
        BigInteger.valueOf(340),
        new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
        Credential.keyHash(h28(0x55)),
        ownerHashes,
        List.of(),
        null,
        BigInteger.ZERO,
        BigInteger.valueOf(delegators),
        owners(delegators),
        null,
        null);
  }

  private static String w42(int owners, int delegators) {
    return HEX.formatHex(
        W42StakingQueries.encodeStakePoolState(
            List.of(new W42StakingQueries.StakePoolRow(h28(7), w42State(owners, delegators)))));
  }

  /** (−) W42: 24 owners and 24 delegators are indefinite sets; (+) 23 are definite. */
  @Test
  void w42OwnersAndDelegatorsFollowEncodeSet() {
    String big = w42(24, 24);
    assertTrue(big.contains("d901029f581c"), "owners: " + big);
    assertTrue(big.contains("d901029f8200581c"), "delegators: " + big);
    String small = w42(23, 23);
    assertTrue(small.contains("d9010297581c"), "owners: " + small);
    assertTrue(small.contains("d90102978200581c"), "delegators: " + small);
  }

  /** (+) The W42 codec reads back what it writes, at either size. */
  @Test
  void w42RoundTrips() {
    for (int n : new int[] {23, 24}) {
      byte[] enc = HEX.parseHex(w42(n, n));
      assertEquals(
          HEX.formatHex(enc),
          HEX.formatHex(
              W42StakingQueries.encodeStakePoolState(W42StakingQueries.decodeStakePoolState(enc))));
    }
  }
}
