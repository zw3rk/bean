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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * ZD134: {@code readPoolStake} read the {@code nesPd} relative-stake rational with the signed
 * {@code readUInt}, so a Word64-legal term at or above 2^63 became a negative long; {@code Ratio}
 * then negated both terms and the pool's sigma flipped sign. The term cannot be held in the signed
 * long the model uses, so the loader refuses it rather than wrapping it.
 */
final class Regression_zd134_pool_stake_term_beyond_signed_range {

  /** A one-pool {@code nesPd} snapshot whose relative stake is {@code num / den}. */
  private static byte[] snapshot(BigInteger num, BigInteger den) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(1);
    w.writeArrayHeader(2);
    w.writeArrayHeader(1);
    w.writeArrayHeader(2).writeUInt(0);
    w.writeArrayHeader(2).writeUInt(2);
    w.writeArrayHeader(2).writeUInt(0); // [tip, NewEpochState]
    w.writeArrayHeader(6);
    for (int i = 0; i < 5; i++) {
      w.writeUInt(0); // nesEL, nesBprev, nesBcur, nesEs, nesRu
    }
    w.writeArrayHeader(2); // PoolDistr
    w.writeMapHeader(1);
    w.writeBytes(filled(28, 0x07));
    w.writeArrayHeader(3);
    w.writeTag(30).writeArrayHeader(2);
    w.writeInteger(num).writeInteger(den);
    w.writeUInt(1_000).writeBytes(filled(32, 0x08)); // totalStake, vrf
    w.writeUInt(5_000); // totalActiveStake
    return w.toByteArray();
  }

  @Test
  void aTermAtOrAbove2Pow63IsRefusedNotWrapped() {
    BigInteger big = BigInteger.ONE.shiftLeft(63); // smallest uint64 that reads negative
    for (BigInteger[] terms :
        new BigInteger[][] {
          {BigInteger.ONE, big},
          {big, BigInteger.TWO.shiftLeft(63).subtract(BigInteger.ONE)},
          {BigInteger.ONE, BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)}
        }) {
      IllegalStateException refusal =
          assertThrows(
              IllegalStateException.class,
              () -> SnapshotLoader.loadPoolDistr(snapshot(terms[0], terms[1])),
              Arrays.toString(terms));
      assertTrue(refusal.getMessage().contains("signed 64-bit"), refusal.getMessage());
    }
  }

  @Test
  void anOrdinaryRationalStillLoadsWithAPositiveSigma() {
    PoolDistribution pd =
        SnapshotLoader.loadPoolDistr(snapshot(BigInteger.valueOf(1), BigInteger.valueOf(3)));
    assertEquals(1, pd.pools().size());
    PoolDistribution.PoolStake stake = pd.pools().get(0);
    assertEquals(1, stake.stakeNumerator());
    assertEquals(3, stake.stakeDenominator());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
