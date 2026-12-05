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

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@code GetStakePoolState} ({@code [40, maybe-set, bool]}, cardano-cli stake-pool-state) reports
 * each pool's delegators as {@code spsDelegators :: Set (Credential Staking)}. cardano-ledger
 * {@code a8202cd7f3} encodes a {@code Set} in {@code Ord} order: {@code ScriptHashObj} before
 * {@code KeyHashObj} ({@code Credential.hs:98-100}), then hash bytes. {@code LedgerState
 * .stakeDelegatorsByPool} lists them in map iteration order, so the encoder alone must fix the
 * order; the reply must not depend on it.
 */
final class Regression_w42_pool_state_delegators_in_ledger_order {

  private static byte[] h28(int i) {
    byte[] h = new byte[28];
    h[27] = (byte) i;
    return h;
  }

  private static List<Credential> creds() {
    List<Credential> l = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      l.add(i % 2 == 0 ? Credential.keyHash(h28(i)) : Credential.scriptHash(h28(i)));
    }
    return l;
  }

  private static byte[] encode(List<Credential> delegators) {
    var state =
        new W42StakingQueries.StakePoolState(
            new byte[32],
            null,
            BigInteger.ZERO,
            BigInteger.valueOf(340),
            new Ratio(BigInteger.ONE, BigInteger.valueOf(50)),
            Credential.keyHash(h28(0x55)),
            List.of(),
            List.of(),
            null,
            BigInteger.ZERO,
            BigInteger.valueOf(delegators.size()),
            delegators,
            null,
            null);
    return W42StakingQueries.encodeStakePoolState(
        List.of(new W42StakingQueries.StakePoolRow(h28(7), state)));
  }

  /** Regression: the same set in two iteration orders encodes byte-identically. */
  @Test
  void iterationOrderDoesNotChangeTheReply() {
    List<Credential> forward = creds();
    List<Credential> shuffled = new ArrayList<>(forward);
    Collections.reverse(shuffled);
    assertNotEquals(forward, shuffled);
    assertArrayEquals(encode(forward), encode(shuffled));
  }

  /** (+) The wire order is the ledger's: scripts first, then keys, hash ascending. */
  @Test
  void wireOrderIsScriptsBeforeKeysThenHash() {
    List<Credential> shuffled = creds();
    Collections.reverse(shuffled);
    List<Credential> wire =
        W42StakingQueries.decodeStakePoolState(encode(shuffled)).get(0).state().delegators();
    List<Credential> expected = new ArrayList<>(creds());
    expected.sort(Credential.LEDGER_ORDER);
    assertEquals(expected, wire);
    assertEquals(Credential.scriptHash(h28(1)), wire.get(0));
    assertEquals(Credential.keyHash(h28(4)), wire.get(5));
  }

  /** (-) A different set does not collapse to the same bytes. */
  @Test
  void aDifferentSetEncodesDifferently() {
    List<Credential> fewer = creds().subList(0, 5);
    assertNotEquals(
        java.util.Arrays.toString(encode(creds())), java.util.Arrays.toString(encode(fewer)));
  }
}
